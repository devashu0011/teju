package com.myassistant.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.view.accessibility.AccessibilityNodeInfo
import com.myassistant.app.PhoneControlService.Match
import kotlinx.coroutines.delay

/** Small step-by-step helpers for driving other apps' screens. */
object Ui {
    private val svc get() = PhoneControlService.instance

    val ready get() = svc != null

    suspend fun waitNode(
        timeoutMs: Long = 6000,
        find: (PhoneControlService) -> AccessibilityNodeInfo?,
    ): AccessibilityNodeInfo? {
        val end = SystemClock.uptimeMillis() + timeoutMs
        while (true) {
            val s = svc ?: return null
            val hit = try { find(s) } catch (_: Exception) { null }
            if (hit != null) return hit
            if (SystemClock.uptimeMillis() > end) return null
            delay(300)
        }
    }

    /** Waits for something labelled like one of [labels] and clicks it. */
    suspend fun click(
        vararg labels: String,
        timeoutMs: Long = 6000,
        contains: Boolean = false,
        exactOnly: Boolean = false,
    ): Boolean {
        val n = waitNode(timeoutMs) { s ->
            s.find(labels, Match.EXACT)
                ?: (if (exactOnly) null else s.find(labels, Match.START))
                ?: (if (contains) s.find(labels, Match.CONTAINS) else null)
        } ?: return false
        return svc?.click(n) == true
    }

    suspend fun exists(vararg labels: String, timeoutMs: Long = 3000): Boolean =
        waitNode(timeoutMs) { it.find(labels, Match.EXACT) ?: it.find(labels, Match.START) } != null

    /** Clicks the list item for a person (not the search box that contains the same text). */
    suspend fun clickName(name: String, timeoutMs: Long = 5000): Boolean {
        val first = name.trim().split(" ").firstOrNull().orEmpty()
        val n = waitNode(timeoutMs) { s ->
            s.find(arrayOf(name), Match.EXACT) ?: s.find(arrayOf(name), Match.START)
                ?: s.find(arrayOf(name), Match.CONTAINS)
                ?: (if (first.length >= 3 && first != name) s.find(arrayOf(first), Match.START) else null)
        } ?: return false
        return svc?.click(n) == true
    }

    /** Puts [text] in the search box, opening it first if needed. */
    suspend fun searchAndType(text: String, vararg searchLabels: String): Boolean {
        val s = svc ?: return false
        var field = s.findEditable()
        if (field == null) {
            click(*searchLabels, timeoutMs = 4000, contains = true)
            field = waitNode(3000) { it.findEditable() }
        }
        field ?: return false
        s.click(field)
        delay(200)
        return s.setText(field, text)
    }

    suspend fun typeInFocused(text: String, timeoutMs: Long = 4000): Boolean {
        val field = waitNode(timeoutMs) { it.findEditable() } ?: return false
        return svc?.setText(field, text) == true
    }

    /** On a YouTube results page, opens the first real video. */
    suspend fun clickFirstYouTubeVideo(): Boolean {
        val re = Regex("""\d+ (?:minutes?|seconds?|hours?)|play video""", RegexOption.IGNORE_CASE)
        val n = waitNode(8000) { s ->
            s.findAll(1) {
                val d = it.contentDescription?.toString() ?: ""
                re.containsMatchIn(d) && !d.contains("shorts", true) && !d.contains("sponsored", true)
            }.firstOrNull()
        }
        val s = svc ?: return false
        if (n != null) return s.click(n)
        val dm = s.resources.displayMetrics
        return s.tap(dm.widthPixels / 2f, dm.heightPixels * 0.3f)
    }
}

/** Looks people up in your contacts. */
object Contacts {
    data class Hit(val name: String, val number: String)

    private fun cleanName(q: String) =
        q.trim().removePrefix("my ").removePrefix("to ").trim()

    fun phone(ctx: Context, query: String): Hit? {
        val digits = query.filter { it.isDigit() || it == '+' }
        if (digits.count { it.isDigit() } >= 6) return Hit(query.trim(), digits)
        val q = cleanName(query)
        if (q.isEmpty()) return null
        data class Row(val name: String, val number: String, val score: Int)
        val rows = mutableListOf<Row>()
        try {
            ctx.contentResolver.query(
                Phone.CONTENT_URI,
                arrayOf(Phone.DISPLAY_NAME, Phone.NUMBER, Phone.TYPE),
                "${Phone.DISPLAY_NAME} LIKE ?", arrayOf("%$q%"), null
            )?.use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(0) ?: continue
                    val number = c.getString(1) ?: continue
                    val n = name.lowercase()
                    val ql = q.lowercase()
                    var score = when {
                        n == ql -> 0
                        n.startsWith(ql) -> 10
                        n.split(" ").any { it.startsWith(ql) } -> 20
                        else -> 30
                    }
                    if (c.getInt(2) == Phone.TYPE_MOBILE) score -= 1
                    rows += Row(name, number, score)
                }
            }
        } catch (e: SecurityException) {
            return null
        }
        val best = rows.minByOrNull { it.score } ?: return null
        return Hit(best.name, best.number)
    }

    fun email(ctx: Context, query: String): String? = try {
        ctx.contentResolver.query(
            Email.CONTENT_URI, arrayOf(Email.ADDRESS),
            "${Email.DISPLAY_NAME} LIKE ?", arrayOf("%${cleanName(query)}%"), null
        )?.use { if (it.moveToFirst()) it.getString(0) else null }
    } catch (e: SecurityException) { null }

    /** Turns a saved number into the international digits WhatsApp wants (e.g. 9198xxxxxxxx). */
    fun waNumber(raw: String, cc: String): String {
        val plus = raw.trim().startsWith("+")
        var d = raw.filter { it.isDigit() }
        if (plus) return d
        if (d.startsWith("00")) return d.drop(2)
        if (d.startsWith("0")) d = d.trimStart('0')
        return if (d.length <= 10) cc + d else d
    }
}

/** WhatsApp and Instagram actions. */
class Social(private val ctx: Context) {
    companion object {
        const val IG = "com.instagram.android"
        const val YT = "com.google.android.youtube"
    }

    fun waPackage(): String? = listOf("com.whatsapp", "com.whatsapp.w4b").firstOrNull { ctx.isInstalled(it) }

    suspend fun whatsappText(number: String, text: String): Boolean {
        val pkg = waPackage() ?: return false
        ctx.startNew(
            Intent(Intent.ACTION_VIEW, Uri.parse("https://api.whatsapp.com/send?phone=$number&text=${Uri.encode(text)}"))
                .setPackage(pkg)
        )
        delay(1500)
        return Ui.click("Send", timeoutMs = 8000, exactOnly = true)
    }

    suspend fun whatsappMedia(number: String, name: String, uri: Uri, mime: String): Boolean {
        val pkg = waPackage() ?: return false
        ctx.startNew(
            Intent(Intent.ACTION_SEND).setType(mime)
                .putExtra(Intent.EXTRA_STREAM, uri)
                .putExtra("jid", "$number@s.whatsapp.net")
                .setPackage(pkg)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        )
        delay(2000)
        if (Ui.click("Send", timeoutMs = 6000, exactOnly = true)) return true
        // WhatsApp showed its contact picker instead of the chat
        return whatsappPickAndSend(name)
    }

    suspend fun whatsappCall(number: String, video: Boolean): Boolean {
        val pkg = waPackage() ?: return false
        ctx.startNew(Intent(Intent.ACTION_VIEW, Uri.parse("https://api.whatsapp.com/send?phone=$number")).setPackage(pkg))
        delay(1500)
        val ok = if (video) Ui.click("Video call", timeoutMs = 7000) else Ui.click("Voice call", "Audio call", timeoutMs = 7000)
        if (ok) Ui.click("Call", "Start call", "Start voice call", "Start video call", timeoutMs = 1500, exactOnly = true)
        return ok
    }

    suspend fun whatsappOpenChat(number: String): Boolean {
        val pkg = waPackage() ?: return false
        ctx.startNew(Intent(Intent.ACTION_VIEW, Uri.parse("https://api.whatsapp.com/send?phone=$number")).setPackage(pkg))
        return true
    }

    /** On WhatsApp's "Send to…" screen: search the person, pick them, send. */
    suspend fun whatsappPickAndSend(name: String): Boolean {
        if (!Ui.searchAndType(name, "Search", "Search…", "Search...")) return false
        delay(1500)
        if (!Ui.clickName(name)) return false
        delay(800)
        if (!Ui.click("Send", timeoutMs = 4000, exactOnly = true)) return false
        delay(2000)
        Ui.click("Send", timeoutMs = 2500, exactOnly = true) // media preview has a second Send
        return true
    }

    suspend fun instagramMedia(name: String, uri: Uri, mime: String): Boolean {
        if (!ctx.isInstalled(IG)) return false
        ctx.startNew(
            Intent(Intent.ACTION_SEND).setType(mime)
                .putExtra(Intent.EXTRA_STREAM, uri)
                .setPackage(IG)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        )
        delay(2500)
        Ui.click("Chats", "Direct", "Messages", "Message", "Send to", timeoutMs = 5000)
        delay(1500)
        return instagramPickAndSend(name)
    }

    /** On Instagram's share sheet: search the person, pick them, send. */
    suspend fun instagramPickAndSend(name: String): Boolean {
        if (!Ui.searchAndType(name, "Search")) return false
        delay(2000)
        Ui.clickName(name)
        delay(1000)
        return Ui.click("Send", "Send separately", timeoutMs = 4000)
    }

    suspend fun instagramText(name: String, text: String): Boolean {
        if (!ctx.isInstalled(IG)) return false
        ctx.openUrl("https://www.instagram.com/direct/inbox/", IG)
        delay(3000)
        if (!Ui.exists("Search", timeoutMs = 2500)) {
            Ui.click("Messenger", "Direct", "Messages", "Message", timeoutMs = 3000)
            delay(1500)
        }
        if (!Ui.searchAndType(name, "Search", "Ask Meta AI or Search")) return false
        delay(2000)
        if (!Ui.clickName(name)) return false
        delay(2500)
        if (!Ui.typeInFocused(text, 5000)) return false
        delay(500)
        return Ui.click("Send", timeoutMs = 3000)
    }

    /**
     * Shares whatever reel / short / video is on screen.
     * [app] = "whatsapp" or "instagram" (null = Instagram's own DMs when in Instagram, else WhatsApp).
     */
    suspend fun shareCurrent(name: String, app: String?, foreground: String): Boolean {
        if (!Ui.click("Share", "Send post", "Send", timeoutMs = 3000)) return false
        delay(1500)
        val target = app ?: if (foreground == IG) "instagram" else "whatsapp"
        return when {
            target == "whatsapp" -> {
                if (!Ui.click("WhatsApp", timeoutMs = 4000)) return false
                delay(2500)
                whatsappPickAndSend(name)
            }
            foreground == IG -> instagramPickAndSend(name)
            else -> {
                if (!Ui.click("Instagram", "Chats", "Direct", timeoutMs = 4000)) return false
                delay(2500)
                Ui.click("Chats", "Direct", "Messages", timeoutMs = 3000)
                delay(1500)
                instagramPickAndSend(name)
            }
        }
    }
}
