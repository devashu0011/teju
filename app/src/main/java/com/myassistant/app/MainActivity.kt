package com.myassistant.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

/** One-screen setup: name, permissions, voice model, start/stop. */
class MainActivity : AppCompatActivity() {

    private lateinit var prefs: Prefs
    private lateinit var root: LinearLayout
    private lateinit var nameBox: EditText
    private lateinit var wakeBox: EditText
    private lateinit var ccBox: EditText
    private lateinit var langBox: EditText
    private lateinit var confirmBox: CheckBox
    private lateinit var heardView: TextView
    private lateinit var modelStatus: TextView
    private val statusViews = mutableMapOf<String, TextView>()
    private var lastHeard = ""
    private var downloading = false

    private val runtimePerms: Array<String>
        get() {
            val p = mutableListOf(
                Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA,
                Manifest.permission.READ_CONTACTS, Manifest.permission.SEND_SMS, Manifest.permission.CALL_PHONE
            )
            if (Build.VERSION.SDK_INT >= 33) {
                p += Manifest.permission.POST_NOTIFICATIONS
                p += Manifest.permission.READ_MEDIA_IMAGES
                p += Manifest.permission.READ_MEDIA_VIDEO
            } else p += Manifest.permission.READ_EXTERNAL_STORAGE
            return p.toTypedArray()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        val d = resources.displayMetrics.density
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * d).toInt(), (24 * d).toInt(), (20 * d).toInt(), (40 * d).toInt())
        }
        setContentView(ScrollView(this).apply { addView(root) })

        header("Teju — your voice assistant", 24f)
        label("Set it up once, top to bottom. Then just say \"Hey Teju\" and your command.")

        section("1. Name & voice")
        nameBox = edit("Assistant name", prefs.name)
        label("Extra wake phrases (comma separated). If Teju doesn't wake up, use the live test below and add what it hears.", 13f)
        wakeBox = edit("Wake phrases", prefs.wakeExtra, multiLine = true)
        ccBox = edit("Country code for WhatsApp (India = 91)", prefs.countryCode, number = true)
        langBox = edit("Speech language (en-IN, en-US, hi-IN…)", prefs.language)
        confirmBox = CheckBox(this).apply {
            text = "Ask me \"send it?\" before sending messages"
            isChecked = prefs.confirmSend
        }
        root.addView(confirmBox)

        section("2. Permissions")
        step("perms", "Allow mic, camera, contacts, SMS, calls, photos") {
            ActivityCompat.requestPermissions(this, runtimePerms, 1)
        }
        step("overlay", "Allow display over other apps (the bubble)") {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
        label(
            "Phone control (Accessibility): on Android 13+ first tap \"App info\" below → ⋮ menu (top right) → " +
                "\"Allow restricted settings\". Then tap \"Turn on phone control\" → Installed apps → Teju → On.", 13f
        )
        step(null, "App info (for restricted settings)") {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
        step("acc", "Turn on phone control (Accessibility)") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        step("battery", "Let Teju run in the background (battery)") {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        }
        step("files", "Optional: access all files (for \"find file …\")") {
            startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
        }

        section("3. \"Hey Teju\" voice model")
        modelStatus = label("")
        step(null, "Download voice model (36 MB, once)") { downloadModel() }

        section("4. Start")
        button("▶  Save & start Teju") { saveAndStart() }
        button("■  Stop Teju") {
            stopService(Intent(this, AssistantService::class.java))
            Toast.makeText(this, "Stopped", Toast.LENGTH_SHORT).show()
        }

        section("Live test")
        label("While Teju is running, this shows what it hears. Say \"Hey Teju\" and check.", 13f)
        heardView = label("Heard: —").apply { setTypeface(typeface, Typeface.BOLD) }
        button("Add last heard as a wake phrase") { addHeardAsWake() }

        section("Things you can say")
        label(
            """
            • Hey Teju, play Kesariya (YouTube)  /  play … on Spotify
            • pause  •  play  •  next  •  previous  •  volume up  •  mute
            • open reels  •  next reel  •  previous reel  •  like this
            • keep scrolling (every 10 seconds)  •  stop
            • send this reel to Rahul  /  send this reel to Rahul on WhatsApp
            • take a photo  /  take a selfie and send it to Mom on WhatsApp
            • record a 10 second video and send it to Priya on Instagram
            • send the last photo to Dad
            • WhatsApp Mom saying I'll be late
            • Instagram message Rahul saying see you tonight
            • text Dad saying call me  •  call Mom  •  video call Priya
            • set an alarm for 6:30 am  •  remind me to drink water at 4 pm  •  set a timer for 5 minutes
            • open Instagram  •  tap Follow  •  type hello  •  scroll down  •  go back  •  go home
            • take a screenshot  •  lock the phone  •  turn on flashlight  •  read the screen
            • search for weather today  •  what time is it  •  battery
            Tap the bubble to talk without the wake word. Long-press it to switch "Hey Teju" off/on.
            """.trimIndent(), 14f
        )
    }

    override fun onResume() {
        super.onResume()
        refresh()
        AssistantService.heardListener = { t ->
            runOnUiThread {
                heardView.text = "Heard: $t"
                if (!t.startsWith("✓") && !t.startsWith("🎤")) lastHeard = t
            }
        }
    }

    override fun onPause() {
        super.onPause()
        AssistantService.heardListener = null
        save()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refresh()
    }

    // ---------------- actions ----------------

    private fun save() {
        prefs.name = nameBox.text.toString().trim().ifEmpty { "Teju" }
        prefs.wakeExtra = wakeBox.text.toString()
        prefs.countryCode = ccBox.text.toString()
        prefs.language = langBox.text.toString()
        prefs.confirmSend = confirmBox.isChecked
    }

    private fun saveAndStart() {
        save()
        val missing = mutableListOf<String>()
        if (!granted(Manifest.permission.RECORD_AUDIO)) missing += "microphone (step 2)"
        if (!Settings.canDrawOverlays(this)) missing += "display over other apps (step 2)"
        if (missing.isNotEmpty()) {
            Toast.makeText(this, "First allow: " + missing.joinToString(", "), Toast.LENGTH_LONG).show()
            return
        }
        if (AssistantService.running) stopService(Intent(this, AssistantService::class.java))
        ContextCompat.startForegroundService(this, Intent(this, AssistantService::class.java))
        val tips = mutableListOf<String>()
        if (PhoneControlService.instance == null) tips += "turn on phone control to tap, scroll and share"
        if (ModelDownloader.modelDir(this) == null) tips += "download the voice model for \"Hey ${prefs.name}\""
        Toast.makeText(
            this,
            if (tips.isEmpty()) "${prefs.name} started. Say \"Hey ${prefs.name}\"!" else "Started. Also: " + tips.joinToString("; "),
            Toast.LENGTH_LONG
        ).show()
    }

    private fun addHeardAsWake() {
        val h = Prefs.normalize(lastHeard)
        if (h.isBlank()) {
            Toast.makeText(this, "Nothing heard yet. Start Teju and say Hey Teju.", Toast.LENGTH_SHORT).show(); return
        }
        val current = wakeBox.text.toString().trim().trimEnd(',')
        wakeBox.setText(if (current.isEmpty()) h else "$current, $h")
        save()
        Toast.makeText(this, "Added \"$h\". Restart Teju to use it.", Toast.LENGTH_SHORT).show()
    }

    private fun downloadModel() {
        if (downloading) return
        downloading = true
        modelStatus.text = "Downloading… 0%"
        Thread {
            try {
                ModelDownloader.download(this) { pct -> runOnUiThread { modelStatus.text = "Downloading… $pct%" } }
                runOnUiThread {
                    downloading = false
                    refresh()
                    Toast.makeText(this, "Voice model ready. Restart Teju.", Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    downloading = false
                    modelStatus.text = "✗ Download failed: ${e.message}. Check internet and try again."
                }
            }
        }.start()
    }

    // ---------------- status ----------------

    private fun granted(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun refresh() {
        val pm = getSystemService(PowerManager::class.java)
        mark("perms", runtimePerms.all { granted(it) })
        mark("overlay", Settings.canDrawOverlays(this))
        mark("acc", PhoneControlService.instance != null)
        mark("battery", pm.isIgnoringBatteryOptimizations(packageName))
        mark("files", Environment.isExternalStorageManager())
        if (!downloading) modelStatus.text =
            if (ModelDownloader.modelDir(this) != null) "✓ Voice model installed" else "✗ Not downloaded yet"
    }

    private fun mark(key: String, ok: Boolean) {
        statusViews[key]?.apply {
            text = if (ok) "✓ Done" else "✗ Not yet"
            setTextColor(if (ok) Color.parseColor("#2E7D32") else Color.parseColor("#C62828"))
        }
    }

    // ---------------- tiny UI helpers ----------------

    private fun header(s: String, size: Float) = label(s, size).apply { setTypeface(typeface, Typeface.BOLD) }

    private fun section(s: String) {
        val d = resources.displayMetrics.density
        header(s, 18f).apply { setPadding(0, (22 * d).toInt(), 0, (6 * d).toInt()) }
    }

    private fun label(s: String, size: Float = 15f): TextView =
        TextView(this).apply { text = s; textSize = size }.also { root.addView(it) }

    private fun edit(hint: String, value: String, multiLine: Boolean = false, number: Boolean = false): EditText {
        label(hint, 12f)
        return EditText(this).apply {
            setText(value)
            inputType = when {
                number -> InputType.TYPE_CLASS_NUMBER
                multiLine -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                else -> InputType.TYPE_CLASS_TEXT
            }
        }.also { root.addView(it) }
    }

    private fun button(label: String, onClick: () -> Unit): Button =
        Button(this).apply { text = label; isAllCaps = false; setOnClickListener { onClick() } }
            .also { root.addView(it) }

    private fun step(key: String?, label: String, onClick: () -> Unit) {
        button(label, onClick)
        if (key != null) {
            val tv = TextView(this).apply { textSize = 13f; visibility = View.VISIBLE }
            root.addView(tv)
            statusViews[key] = tv
        }
    }
}
