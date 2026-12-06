package com.myassistant.app

import android.accessibilityservice.AccessibilityService
import android.app.SearchManager
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.AlarmClock
import android.provider.MediaStore
import android.provider.Settings
import android.telephony.SmsManager
import android.view.KeyEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** What the command handler needs from the assistant service. */
interface Host {
    val ctx: Context
    fun say(text: String)
    /** Speaks [question], listens, and passes back what you said ("" if nothing). */
    fun ask(question: String, onAnswer: (String) -> Unit)
    suspend fun takePhoto(front: Boolean): Uri?
    suspend fun recordVideo(front: Boolean, seconds: Int): Uri?
    fun stopRecording(): Boolean
}

/** Turns what you said into actions on the phone. */
class CommandHandler(private val host: Host) {

    private val ctx = host.ctx
    private val prefs = Prefs(ctx)
    private val social = Social(ctx)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private var scrollJob: Job? = null
    private var lastMedia: Media? = null
    private var lastMediaAt = 0L
    private val acc get() = PhoneControlService.instance

    data class Media(val uri: Uri, val mime: String) {
        val isVideo get() = mime.startsWith("video")
    }

    private class Rule(val re: Regex, val action: suspend (List<String>) -> Unit)

    private fun r(pattern: String, action: suspend (List<String>) -> Unit) =
        Rule(Regex(pattern, RegexOption.IGNORE_CASE), action)

    // "... on whatsapp" / "... on insta"
    private val app = """(?: (?:on|in|via|through|using|by) (whatsapp|insta|instagram|sms|text|text message))?"""
    // "..., and send it to mom on whatsapp"
    private val sendOpt = """(?:,? and (?:then )?(?:send|share) (?:it |this |that )?(?:to|with) (.+?)$app)?"""
    private val num = """(\d+|one|two|three|four|five|six|seven|eight|nine|ten|fifteen|twenty|thirty|forty five|sixty)"""

    private val rules: List<Rule> = listOf(
        // ---- control ----
        r("""^(?:stop|cancel|never mind|nevermind|stop it|stop scrolling|stop auto ?scroll(?:ing)?|enough)$""") { stopAll() },
        r("""^(?:what can you do|help|commands|what do you do)$""") { help() },
        r("""^(?:what(?:'s| is) the time|what time is it|time|tell me the time)(?: now)?$""") {
            say("It's " + SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date()))
        },
        r("""^(?:what(?:'s| is) (?:the |today's )?date|what day is it)(?: today)?$""") {
            say("It's " + SimpleDateFormat("EEEE, d MMMM", Locale.getDefault()).format(Date()))
        },
        r("""^(?:what(?:'s| is) (?:my |the )?battery(?: level)?|battery(?: level)?|how much battery(?: is left)?)$""") {
            val bm = ctx.getSystemService(BatteryManager::class.java)
            say("Battery is at ${bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)} percent")
        },

        // ---- camera ----
        r("""^(?:take|click|capture|snap|shoot) (?:a |an |my |me a )?(selfie|photo|picture|pic|pik|photograph|snap)(?: (?:with|using|from|on) (?:the )?(front|back|rear|selfie) camera)?$sendOpt$""") { g ->
            val front = g[1] == "selfie" || g[2] == "front" || g[2] == "selfie"
            capturePhoto(front, g[3], g[4])
        },
        r("""^(?:record|take|shoot|start|capture|make) (?:a |an )?(?:$num ?(second|sec|minute|min)s? (?:long )?)?(selfie )?video(?: (?:with|using|from|on) (?:the )?(front|back|rear|selfie) camera)?(?: for $num ?(second|sec|minute|min)s?)?$sendOpt$""") { g ->
            val front = g[3].isNotBlank() || g[4] == "front" || g[4] == "selfie"
            val secs = seconds(g[1], g[2]) ?: seconds(g[5], g[6]) ?: 15
            captureVideo(front, secs, g[7], g[8])
        },
        r("""^(?:stop|end|finish) (?:the )?(?:recording|video)$""") {
            if (!host.stopRecording()) acc?.find(arrayOf("Stop", "Stop recording"), PhoneControlService.Match.START)?.let { acc?.click(it) }
        },

        // ---- share what's on screen / send media ----
        r("""^(?:send|share|forward) (?:this|the|that|current|my|the last|my last|last|latest|recent)? ?(reel|reels|post|short|shorts|story|video|link|photo|picture|pic|selfie|image|it|this|that)(?: video)? (?:to|with) (.+?)$app$""") { g ->
            sendOrShare(g[1], g[2], g[3])
        },
        r("""^(?:send|share|forward) (?:it|this|that) (?:on|to|via) (whatsapp|insta|instagram) (?:to|with) (.+)$""") { g ->
            sendOrShare("it", g[2], g[1])
        },

        // ---- WhatsApp ----
        r("""^(?:send )?(?:a )?whatsapp(?: message)?(?: to)? (.+?) (?:saying|that says|that|message|telling) (.+)$""") { g -> whatsappText(g[1], g[2]) },
        r("""^(?:send )?(?:a )?(?:message|msg) (?:to )?(.+?) on whatsapp(?: saying| that says| that| telling)? (.+)$""") { g -> whatsappText(g[1], g[2]) },
        r("""^(?:tell|ask) (.+?) on whatsapp (?:that )?(.+)$""") { g -> whatsappText(g[1], g[2]) },
        r("""^(?:make a )?(video|voice|audio)? ?call (.+?) on whatsapp$""") { g -> whatsappCall(g[2], g[1] == "video") },
        r("""^whatsapp (video |voice |audio )?call (?:to )?(.+)$""") { g -> whatsappCall(g[2], g[1].trim() == "video") },
        r("""^video call (?:to )?(.+)$""") { g -> whatsappCall(g[1], true) },
        r("""^open (?:my )?(?:whatsapp )?chat (?:with|of) (.+)$""") { g -> openWhatsappChat(g[1]) },

        // ---- Instagram ----
        r("""^(?:send )?(?:an? )?(?:insta|instagram)(?: message| dm| msg)?(?: to)? (.+?) (?:saying|that says|that|telling) (.+)$""") { g -> instagramText(g[1], g[2]) },
        r("""^(?:send )?(?:a )?(?:message|dm|msg) (?:to )?(.+?) on (?:insta|instagram)(?: saying| that says| that| telling)? (.+)$""") { g -> instagramText(g[1], g[2]) },

        // ---- SMS / calls / email ----
        r("""^(?:send )?(?:an? )?(?:sms|text|message|msg)(?: message)? to (.+?) (?:saying|that says|that|telling) (.+)$""") { g -> sms(g[1], g[2]) },
        r("""^(?:text|sms|message) (.+?) (?:saying|that says|that|telling) (.+)$""") { g -> sms(g[1], g[2]) },
        r("""^(?:call|dial|phone|ring) (.+)$""") { g -> call(g[1]) },
        r("""^(?:send )?(?:an? )?(?:email|mail) to (.+?) (?:about|subject|with subject) (.+?) (?:saying|message|body) (.+)$""") { g -> email(g[1], g[2], g[3]) },

        // ---- music / video playback ----
        r("""^(?:play|resume|continue|unpause|play it|play it back|play again|start playing|keep playing|play the (?:video|song|music|reel)|play music)$""") { resumePlayback() },
        r("""^(?:pause|stop|hold)(?: (?:it|this|the video|the song|the music|the reel|playback|music|video|song))?$""") { pausePlayback() },
        r("""^(?:next|skip)(?: (song|track|video|one|reel|short|shorts|post))?$""") { g -> nextItem(g[1], true) },
        r("""^(?:previous|prev|last|go back to (?:the )?previous|back to (?:the )?previous)(?: (song|track|video|one|reel|short|shorts|post))?$""") { g -> nextItem(g[1], false) },
        r("""^(?:fast forward|skip forward|forward)(?: \d+ seconds?)?$""") { media(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD) },
        r("""^(?:rewind|go back \d+ seconds?|skip back)$""") { media(KeyEvent.KEYCODE_MEDIA_REWIND) },
        r("""^play (.+?) on (?:youtube music|yt music)$""") { g -> playFromSearch(g[1], "com.google.android.apps.youtube.music", "YouTube Music") },
        r("""^play (.+?) on spotify$""") { g -> playFromSearch(g[1], "com.spotify.music", "Spotify") },
        r("""^(?:play|put on) (.+?)(?: on youtube| in youtube| video)?$""") { g -> playYouTube(g[1]) },

        // ---- reels / shorts / scrolling ----
        r("""^(?:scroll|swipe)(?: (up|down))?(?: (?:the )?(?:reel|reels|page|screen|feed))?$""") { g ->
            val next = when {
                g[0].startsWith("swipe") -> g[1] != "down"
                else -> g[1] != "up"
            }
            if (acc?.swipeVertical(next) == null) needAcc()
        },
        r("""^(?:keep scrolling|auto ?scroll|start scrolling|scroll automatically|keep swiping)(?: (?:every|each) $num ?(?:seconds?|secs?))?$""") { g ->
            autoScroll(seconds(g[1], "second") ?: 8)
        },
        r("""^(?:like|heart|love|double tap) (?:this|it|the reel|the video|the post|that|this reel|this video|this post)$""") {
            if (acc?.doubleTapCenter() == null) needAcc() else say("Liked")
        },
        r("""^(?:open|show|go to|show me) (?:instagram |insta )?reels$""") { openReels() },
        r("""^(?:open|show|go to|show me) (?:youtube )?shorts$""") { openShorts() },

        // ---- volume / torch / settings ----
        r("""^(?:volume (up|down)|turn (up|down) (?:the )?volume|turn (?:the )?volume (up|down)|(increase|raise|decrease|lower|reduce) (?:the )?volume)$""") { g ->
            val word = listOf(g[1], g[2], g[3], g[4]).first { it.isNotBlank() }
            volume(word in listOf("up", "increase", "raise"))
        },
        r("""^(?:set )?(?:the )?volume (?:to )?(max|maximum|full|half|zero|\d+)(?: percent| %)?$""") { g -> setVolume(g[1]) },
        r("""^(mute|unmute)(?: (?:the )?(?:phone|volume|sound|audio|video|music))?$""") { g -> mute(g[1] == "mute") },
        r("""^(?:turn |switch )?(on|off) (?:the )?(?:flash ?light|torch)$""") { g -> torch(g[1] == "on") },
        r("""^(?:turn |switch )?(?:the )?(?:flash ?light|torch) (on|off)$""") { g -> torch(g[1] == "on") },
        r("""^(?:turn on |turn off |open |show )?(?:the )?(wi ?fi|internet|mobile data|bluetooth)(?: settings| on| off)?$""") { g -> settingsPanel(g[1]) },

        // ---- notes / alarms / timers ----
        r("""^(?:take |make |create |add )?(?:a )?note(?: that)? (.+)$""") { g -> note(g[1]) },
        r("""^(?:read|show) (?:me )?(?:my )?notes$""") { readNotes() },
        r("""^(?:set (?:an )?alarm|wake me up)(?: for| at)? (.+)$""") { g -> alarm(g[1], "Alarm") },
        r("""^remind me to (.+?) at (.+)$""") { g -> alarm(g[2], "Reminder: ${g[1]}") },
        r("""^(?:set (?:a )?timer|timer)(?: for)? $num ?(second|sec|minute|min|hour)s?$""") { g -> timer(g[1], g[2]) },

        // ---- phone buttons ----
        r("""^lock (?:the |my )?(?:phone|screen|mobile)$""") { global(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN, "Locking") },
        r("""^(?:take |capture )?(?:a )?screen ?shot$""") { global(AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT, null) },
        r("""^(?:go )?(?:to )?home(?: screen)?$""") { global(AccessibilityService.GLOBAL_ACTION_HOME, null) },
        r("""^(?:go )?back$""") { global(AccessibilityService.GLOBAL_ACTION_BACK, null) },
        r("""^(?:show |open )?(?:my )?notifications$""") { global(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS, null) },
        r("""^(?:show |open )?quick settings$""") { global(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS, null) },
        r("""^(?:show |open )?recent(?: apps)?$""") { global(AccessibilityService.GLOBAL_ACTION_RECENTS, null) },

        // ---- screen ----
        r("""^(?:read (?:the |my )?screen|what(?:'s| is) on (?:the |my )?screen)$""") {
            val t = acc?.screenText() ?: return@r needAcc()
            say(if (t.isBlank()) "I can't read anything on screen" else t)
        },
        r("""^(?:tap|click|press|touch)(?: on)? (?:the )?(?:screen|center|centre|middle)$""") {
            if (acc?.tapCenter() == null) needAcc()
        },
        r("""^(?:tap|click|press|touch|select)(?: on)? (.+)$""") { g -> tapLabel(g[1]) },
        r("""^(?:type|write|enter) (.+)$""") { g ->
            if (acc == null) return@r needAcc()
            if (Ui.typeInFocused(g[1], 1500)) say("Typed") else say("Tap a text box first")
        },

        // ---- web / files / apps ----
        r("""^(?:find|search|scan for) (?:my )?files? (?:named |called )?(.+)$""") { g -> findFiles(g[1]) },
        r("""^(?:search product|product search|find product|shop for|buy|search amazon for) (.+)$""") { g ->
            ctx.openUrl("https://www.amazon.in/s?k=${enc(g[1])}"); say("Searching products for ${g[1]}")
        },
        r("""^(?:search youtube for|youtube search|search on youtube for|search (.+?) on youtube) ?(.*)$""") { g ->
            val q = g[1].ifBlank { g[2] }
            ctx.openUrl("https://www.youtube.com/results?search_query=${enc(q)}", Social.YT); say("Searching YouTube for $q")
        },
        r("""^(?:search for|search|google|look up) (.+)$""") { g ->
            ctx.openUrl("https://www.google.com/search?q=${enc(g[1])}"); say("Searching ${g[1]}")
        },
        r("""^(?:go to|browse|open website|open site) (.+)$""") { g -> browse(g[1]) },
        r("""^(?:open|launch|start) (.+)$""") { g -> openApp(g[1]) },
    )

    // ======================================================================

    fun handle(candidates: List<String>) {
        val cleaned = candidates.map { clean(it) }.filter { it.isNotBlank() }
        if (cleaned.isEmpty()) return say("I didn't catch that")
        for (c in cleaned) {
            for (rule in rules) {
                val m = rule.re.find(c) ?: continue
                launch { rule.action(m.groupValues) }
                return
            }
        }
        say("Sorry, I don't know how to \"${cleaned[0]}\" yet")
    }

    fun destroy() {
        scope.cancel()
    }

    private fun launch(block: suspend () -> Unit) {
        job?.cancel()
        job = scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: SecurityException) {
                say("I need a permission for that. Open the Teju app and allow it.")
            } catch (e: Exception) {
                say("Something went wrong: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    private fun clean(raw: String): String {
        var c = raw.lowercase().replace(Regex("[^a-z0-9' ]"), " ").replace(Regex("\\s+"), " ").trim()
        val names = prefs.nameVariants().joinToString("|") { Regex.escape(it) }
        if (names.isNotEmpty()) c = c.replace(Regex("^(?:hey |hi |ok |okay |a )?(?:$names)\\b ?"), "")
        c = c.replace(Regex("^(?:please |can you |could you |would you |will you |i want to |i want you to )+"), "")
            .replace(Regex(" please$"), "")
        return c.trim()
    }

    private fun say(s: String) = host.say(s)
    private fun needAcc() = say("Please turn on Teju in Accessibility settings first")

    private fun isYes(a: String) =
        Regex("""\b(yes|yeah|yep|yup|ya|sure|ok|okay|send|go ahead|do it|haan|han|ha|correct|confirm)\b""")
            .containsMatchIn(a.lowercase())

    /** Asks "send it?" first, if that setting is on. */
    private fun confirmThen(prompt: String, action: suspend () -> Unit) {
        if (!prefs.confirmSend) { launch(action); return }
        host.ask(prompt) { answer ->
            if (isYes(answer)) launch(action) else say("Okay, I won't send it")
        }
    }

    private fun appOf(word: String?): String? = when (word?.trim()) {
        "whatsapp" -> "whatsapp"
        "insta", "instagram" -> "instagram"
        "sms", "text", "text message" -> "sms"
        else -> null
    }

    private fun seconds(n: String?, unit: String?): Int? {
        if (n.isNullOrBlank()) return null
        val words = mapOf(
            "one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5, "six" to 6, "seven" to 7,
            "eight" to 8, "nine" to 9, "ten" to 10, "fifteen" to 15, "twenty" to 20, "thirty" to 30,
            "forty five" to 45, "sixty" to 60
        )
        val v = n.toIntOrNull() ?: words[n] ?: return null
        return when {
            unit == null -> v
            unit.startsWith("min") -> v * 60
            unit.startsWith("hour") -> v * 3600
            else -> v
        }
    }

    // ---------------- camera ----------------

    private suspend fun capturePhoto(front: Boolean, sendTo: String?, app: String?) {
        val uri = host.takePhoto(front) ?: return say("I couldn't take the photo")
        remember(Media(uri, "image/jpeg"))
        if (sendTo.isNullOrBlank()) say("Photo saved") else sendMedia(lastMedia!!, sendTo, appOf(app))
    }

    private suspend fun captureVideo(front: Boolean, secs: Int, sendTo: String?, app: String?) {
        val uri = host.recordVideo(front, secs.coerceIn(3, 600)) ?: return say("I couldn't record the video")
        remember(Media(uri, "video/mp4"))
        if (sendTo.isNullOrBlank()) say("Video saved") else sendMedia(lastMedia!!, sendTo, appOf(app))
    }

    private fun remember(m: Media) { lastMedia = m; lastMediaAt = SystemClock.elapsedRealtime() }

    private fun latestMedia(video: Boolean): Media? {
        val base = if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        return try {
            ctx.contentResolver.query(
                base, arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.MIME_TYPE),
                null, null, "${MediaStore.MediaColumns.DATE_ADDED} DESC"
            )?.use { c ->
                if (!c.moveToFirst()) null
                else Media(ContentUris.withAppendedId(base, c.getLong(0)), c.getString(1) ?: if (video) "video/mp4" else "image/jpeg")
            }
        } catch (e: Exception) { null }
    }

    // ---------------- sending ----------------

    private suspend fun sendOrShare(noun: String, who: String, appWord: String?) {
        val app = appOf(appWord)
        val fg = acc?.foreground() ?: ""
        val onSocial = fg == Social.IG || fg == Social.YT
        val recentCapture = lastMedia != null && SystemClock.elapsedRealtime() - lastMediaAt < 5 * 60_000
        val screenNoun = noun in listOf("reel", "reels", "post", "short", "shorts", "story", "link")
        val pronoun = noun in listOf("it", "this", "that")

        when {
            screenNoun || (onSocial && (noun == "video" || pronoun) && !(pronoun && recentCapture)) -> {
                if (acc == null) return needAcc()
                confirmThen("Share this to $who${app?.let { " on $it" } ?: ""}?") {
                    if (social.shareCurrent(who, if (app == "sms") null else app, fg)) say("Shared with $who")
                    else say("I opened the share menu but couldn't finish. Please pick $who yourself.")
                }
            }
            else -> {
                val video = noun == "video"
                val media = when {
                    pronoun && lastMedia != null -> lastMedia
                    video -> if (recentCapture && lastMedia!!.isVideo) lastMedia else latestMedia(true)
                    else -> if (recentCapture && !lastMedia!!.isVideo) lastMedia else latestMedia(false)
                } ?: return say("I couldn't find a ${if (video) "video" else "photo"} to send")
                sendMedia(media, who, app)
            }
        }
    }

    private fun sendMedia(m: Media, who: String, app: String?) {
        val what = if (m.isVideo) "video" else "photo"
        if (app == "instagram") {
            confirmThen("Send the $what to $who on Instagram?") {
                if (!ctx.isInstalled(Social.IG)) return@confirmThen say("Instagram isn't installed")
                if (social.instagramMedia(who, m.uri, m.mime)) say("Sent to $who")
                else say("Instagram is open, please finish sending to $who")
            }
            return
        }
        if (app == "sms") say("I can't attach a $what to an SMS, so I'll use WhatsApp")
        val hit = Contacts.phone(ctx, who) ?: return say("I couldn't find $who in your contacts")
        if (social.waPackage() == null) return say("WhatsApp isn't installed")
        confirmThen("Send the $what to ${hit.name} on WhatsApp?") {
            val n = Contacts.waNumber(hit.number, prefs.countryCode)
            if (social.whatsappMedia(n, hit.name, m.uri, m.mime)) say("Sent to ${hit.name}")
            else say("WhatsApp is open, please tap send")
        }
    }

    private fun whatsappText(who: String, msg: String) {
        val hit = Contacts.phone(ctx, who) ?: return say("I couldn't find $who in your contacts")
        if (social.waPackage() == null) return say("WhatsApp isn't installed")
        confirmThen("WhatsApp ${hit.name}: $msg. Send it?") {
            if (social.whatsappText(Contacts.waNumber(hit.number, prefs.countryCode), msg)) say("Sent to ${hit.name}")
            else say("WhatsApp is open, please tap send")
        }
    }

    private suspend fun whatsappCall(who: String, video: Boolean) {
        val hit = Contacts.phone(ctx, who) ?: return say("I couldn't find $who in your contacts")
        if (social.waPackage() == null) return say("WhatsApp isn't installed")
        say("${if (video) "Video calling" else "Calling"} ${hit.name} on WhatsApp")
        if (!social.whatsappCall(Contacts.waNumber(hit.number, prefs.countryCode), video))
            say("The chat is open, tap the call button")
    }

    private suspend fun openWhatsappChat(who: String) {
        val hit = Contacts.phone(ctx, who) ?: return say("I couldn't find $who in your contacts")
        if (!social.whatsappOpenChat(Contacts.waNumber(hit.number, prefs.countryCode))) say("WhatsApp isn't installed")
    }

    private fun instagramText(who: String, msg: String) {
        if (!ctx.isInstalled(Social.IG)) return say("Instagram isn't installed")
        if (acc == null) return needAcc()
        confirmThen("Instagram message to $who: $msg. Send it?") {
            if (social.instagramText(who, msg)) say("Sent to $who") else say("I couldn't finish, please check Instagram")
        }
    }

    private fun sms(who: String, msg: String) {
        val hit = Contacts.phone(ctx, who) ?: return say("I couldn't find $who in your contacts")
        confirmThen("Text ${hit.name}: $msg. Send it?") {
            val sm: SmsManager = if (Build.VERSION.SDK_INT >= 31) ctx.getSystemService(SmsManager::class.java)
                else @Suppress("DEPRECATION") SmsManager.getDefault()
            sm.sendMultipartTextMessage(hit.number, null, sm.divideMessage(msg), null, null)
            say("Sent to ${hit.name}")
        }
    }

    private fun call(who: String) {
        val hit = Contacts.phone(ctx, who) ?: return say("I couldn't find $who")
        ctx.startNew(Intent(Intent.ACTION_CALL, Uri.parse("tel:${hit.number}")))
        say("Calling ${hit.name}")
    }

    private suspend fun email(to: String, subject: String, body: String) {
        val addr = if (to.contains("@") || to.contains(" at "))
            to.replace(" at ", "@").replace(" dot ", ".").replace(" ", "")
        else Contacts.email(ctx, to) ?: return say("I couldn't find an email for $to")
        ctx.startNew(Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:$addr?subject=${Uri.encode(subject)}&body=${Uri.encode(body)}")))
        say("Email to $addr is ready, tap send")
    }

    // ---------------- playback ----------------

    private suspend fun playYouTube(q: String) {
        say("Playing $q on YouTube")
        if (!ctx.isInstalled(Social.YT)) {
            ctx.openUrl("https://www.youtube.com/results?search_query=${enc(q)}"); return
        }
        try {
            ctx.startNew(Intent(Intent.ACTION_SEARCH).setPackage(Social.YT).putExtra(SearchManager.QUERY, q))
        } catch (e: Exception) {
            ctx.openUrl("https://www.youtube.com/results?search_query=${enc(q)}", Social.YT)
        }
        if (acc == null) return needAcc()
        delay(2500)
        if (!Ui.clickFirstYouTubeVideo()) say("Results are open, tap a video")
    }

    private fun playFromSearch(q: String, pkg: String, appName: String) {
        if (!ctx.isInstalled(pkg)) return say("$appName isn't installed")
        ctx.startNew(
            Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).setPackage(pkg)
                .putExtra(SearchManager.QUERY, q)
                .putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
        )
        say("Playing $q on $appName")
    }

    private fun media(code: Int) {
        val am = ctx.getSystemService(AudioManager::class.java)
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }

    /** Reels and Shorts pause with a tap on the video, everything else with the media key. */
    private fun isTapToPause(): Boolean {
        val a = acc ?: return false
        val fg = a.foreground()
        return fg == Social.IG || (fg == Social.YT && isShorts())
    }

    private fun isShorts(): Boolean =
        acc?.findAll(3) { n -> n.isSelected && acc?.labelsOf(n)?.any { it.equals("Shorts", true) } == true }
            ?.isNotEmpty() == true

    private fun pausePlayback() {
        if (isTapToPause()) acc?.tapCenter() else media(KeyEvent.KEYCODE_MEDIA_PAUSE)
    }

    private fun resumePlayback() {
        if (isTapToPause()) acc?.tapCenter() else media(KeyEvent.KEYCODE_MEDIA_PLAY)
    }

    private fun nextItem(kind: String, next: Boolean) {
        val swipe = when (kind) {
            "reel", "short", "shorts", "post" -> true
            "song", "track" -> false
            else -> isTapToPause()
        }
        if (swipe) { if (acc?.swipeVertical(next) == null) needAcc() }
        else media(if (next) KeyEvent.KEYCODE_MEDIA_NEXT else KeyEvent.KEYCODE_MEDIA_PREVIOUS)
    }

    private fun autoScroll(every: Int) {
        if (acc == null) return needAcc()
        scrollJob?.cancel()
        val s = every.coerceIn(2, 120)
        say("Scrolling every $s seconds. Say stop to end.")
        scrollJob = scope.launch {
            while (isActive) {
                delay(s * 1000L)
                if (acc?.swipeVertical(true) == null) break
            }
        }
    }

    private fun stopAll() {
        val wasScrolling = scrollJob?.isActive == true
        scrollJob?.cancel()
        when {
            host.stopRecording() -> {}
            wasScrolling -> say("Stopped scrolling")
            else -> pausePlayback()
        }
    }

    private suspend fun openReels() {
        if (!ctx.isInstalled(Social.IG)) return say("Instagram isn't installed")
        ctx.openUrl("https://www.instagram.com/reels/", Social.IG)
        delay(2500)
        if (Ui.ready) Ui.click("Reels", timeoutMs = 2500)
    }

    private suspend fun openShorts() {
        if (!ctx.isInstalled(Social.YT)) return say("YouTube isn't installed")
        ctx.startNew(ctx.packageManager.getLaunchIntentForPackage(Social.YT)!!)
        delay(2500)
        if (!Ui.ready) return needAcc()
        Ui.click("Shorts", timeoutMs = 4000)
    }

    // ---------------- system ----------------

    private fun volume(up: Boolean) {
        val am = ctx.getSystemService(AudioManager::class.java)
        repeat(2) {
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                if (up) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
        }
    }

    private fun setVolume(v: String) {
        val am = ctx.getSystemService(AudioManager::class.java)
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val pct = when (v) { "max", "maximum", "full" -> 100; "half" -> 50; "zero" -> 0; else -> v.toIntOrNull() ?: 50 }
        am.setStreamVolume(AudioManager.STREAM_MUSIC, (max * pct.coerceIn(0, 100) / 100f).toInt(), AudioManager.FLAG_SHOW_UI)
    }

    private fun mute(on: Boolean) {
        val am = ctx.getSystemService(AudioManager::class.java)
        am.adjustStreamVolume(AudioManager.STREAM_MUSIC,
            if (on) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI)
    }

    private fun torch(on: Boolean) {
        val cm = ctx.getSystemService(CameraManager::class.java)
        val id = cm.cameraIdList.firstOrNull {
            cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        } ?: return say("This phone has no flashlight")
        cm.setTorchMode(id, on)
        say("Flashlight ${if (on) "on" else "off"}")
    }

    private fun settingsPanel(what: String) {
        val action = when {
            what.startsWith("wi") -> Settings.Panel.ACTION_WIFI
            what == "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
            else -> Settings.Panel.ACTION_INTERNET_CONNECTIVITY
        }
        ctx.startNew(Intent(action))
        say("Here are the $what settings")
    }

    private fun global(action: Int, msg: String?) {
        val a = acc ?: return needAcc()
        a.performGlobalAction(action)
        if (msg != null) say(msg)
    }

    private suspend fun tapLabel(label: String) {
        if (acc == null) return needAcc()
        if (Ui.click(label, timeoutMs = 1500, contains = true)) say("Done") else say("I can't see $label on screen")
    }

    private fun browse(site: String) {
        val s = site.replace(" dot ", ".").replace(" ", "")
        if (s.contains(".")) { ctx.openUrl(if (s.startsWith("http")) s else "https://$s"); say("Opening $s") }
        else { ctx.openUrl("https://www.google.com/search?q=${enc(site)}"); say("Searching $site") }
    }

    private fun openApp(n: String) {
        val pm = ctx.packageManager
        val apps = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
        val q = n.replace(" app", "").trim()
        val hit = apps.firstOrNull { it.loadLabel(pm).toString().equals(q, true) }
            ?: apps.firstOrNull { it.loadLabel(pm).toString().replace(" ", "").equals(q.replace(" ", ""), true) }
            ?: apps.firstOrNull { it.loadLabel(pm).toString().contains(q, true) }
            ?: return say("I couldn't find an app called $q")
        val i = pm.getLaunchIntentForPackage(hit.activityInfo.packageName) ?: return say("I can't open that app")
        ctx.startNew(i)
        say("Opening ${hit.loadLabel(pm)}")
    }

    // ---------------- notes / alarms ----------------

    private val notes get() = File(ctx.filesDir, "notes.txt")

    private fun note(t: String) {
        val time = SimpleDateFormat("dd MMM HH:mm", Locale.getDefault()).format(Date())
        notes.appendText("$time - $t\n")
        say("Noted: $t")
    }

    private fun readNotes() {
        val lines = if (notes.exists()) notes.readLines().takeLast(5) else emptyList<String>()
        say(if (lines.isEmpty()) "You have no notes" else lines.joinToString(". "))
    }

    private fun alarm(t: String, label: String) {
        val g = Regex("""(\d{1,2})(?:[:. ](\d{2}))?\s*(a|p|am|pm|a\.m|p\.m)?\b""").find(t)?.groupValues
            ?: return say("What time should I set it for?")
        var h = g[1].toInt()
        val m = g[2].ifEmpty { "0" }.toInt()
        val pm = g[3].startsWith("p") || (g[3].isEmpty() && Regex("evening|night|afternoon").containsMatchIn(t))
        if (pm && h < 12) h += 12
        if (g[3].startsWith("a") && h == 12) h = 0
        ctx.startNew(
            Intent(AlarmClock.ACTION_SET_ALARM)
                .putExtra(AlarmClock.EXTRA_HOUR, h).putExtra(AlarmClock.EXTRA_MINUTES, m)
                .putExtra(AlarmClock.EXTRA_MESSAGE, label).putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        )
        say("$label set for ${String.format(Locale.US, "%d:%02d", h, m)}")
    }

    private fun timer(n: String, unit: String) {
        val secs = seconds(n, unit) ?: return say("How long?")
        ctx.startNew(
            Intent(AlarmClock.ACTION_SET_TIMER)
                .putExtra(AlarmClock.EXTRA_LENGTH, secs)
                .putExtra(AlarmClock.EXTRA_MESSAGE, "Teju timer")
                .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        )
        say("Timer set for $n $unit${if (n != "1" && n != "one") "s" else ""}")
    }

    private suspend fun findFiles(q: String) {
        if (!Environment.isExternalStorageManager()) return say("Please give me all files access first, in the Teju app")
        say("Searching files")
        val hits = withContext(Dispatchers.IO) {
            Environment.getExternalStorageDirectory().walkTopDown()
                .onEnter { !it.name.startsWith(".") && it.name != "Android" }
                .filter { it.isFile && it.name.contains(q, true) }
                .take(10).toList()
        }
        if (hits.isEmpty()) say("No files found matching $q")
        else say("Found ${hits.size}${if (hits.size == 10) " or more" else ""} files: " + hits.take(3).joinToString(", ") { it.name })
    }

    private fun help() = say(
        "You can say: play a song on YouTube, pause, play, next reel, keep scrolling, " +
            "send this reel to a friend, take a photo and send it to mom on WhatsApp, record a video, " +
            "WhatsApp someone saying hello, text someone, call someone, set an alarm, open any app, " +
            "tap something, scroll, go back, or lock the phone."
    )
}
