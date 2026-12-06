package com.myassistant.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import java.net.URLEncoder

/** All user settings, stored on the phone. */
class Prefs(ctx: Context) {
    private val p = ctx.getSharedPreferences("assistant", Context.MODE_PRIVATE)

    var name: String
        get() = (p.getString("name", "Teju") ?: "Teju").ifBlank { "Teju" }
        set(v) = p.edit().putString("name", v.trim()).apply()

    /** Extra phrases (comma separated) that also count as the wake word. */
    var wakeExtra: String
        get() = p.getString("wake_extra", DEFAULT_WAKE) ?: DEFAULT_WAKE
        set(v) = p.edit().putString("wake_extra", v).apply()

    /** Country calling code used for WhatsApp numbers saved without one. */
    var countryCode: String
        get() = p.getString("cc", "91") ?: "91"
        set(v) = p.edit().putString("cc", v.filter { it.isDigit() }.ifEmpty { "91" }).apply()

    /** Language for speech recognition, e.g. en-IN, en-US, hi-IN. */
    var language: String
        get() = p.getString("lang", "en-IN") ?: "en-IN"
        set(v) = p.edit().putString("lang", v.trim().ifEmpty { "en-IN" }).apply()

    /** Ask "send it?" before sending SMS / WhatsApp / Instagram. */
    var confirmSend: Boolean
        get() = p.getBoolean("confirm", true)
        set(v) = p.edit().putBoolean("confirm", v).apply()

    fun wakePhrases(): List<String> {
        val n = normalize(name)
        return (listOf("hey $n", "hi $n", "ok $n", "okay $n") + wakeExtra.split(","))
            .map { normalize(it) }.filter { it.isNotBlank() }.distinct()
    }

    /** Just the "name" parts of the wake phrases (teju, teja, tejo ...), for stripping. */
    fun nameVariants(): List<String> =
        wakePhrases().map { it.replace(Regex("^(hey|hi|ok|okay|a) "), "") }
            .filter { it.isNotBlank() }.distinct()

    companion object {
        const val DEFAULT_WAKE =
            "hey teja, hey tejo, hey tiju, hey teeju, hey tea joe, hey tejas, hey taiju, a teju, hey de ju, hey the ju"

        fun normalize(s: String) =
            s.lowercase().replace(Regex("[^a-z0-9 ]"), " ").replace(Regex("\\s+"), " ").trim()
    }
}

fun Context.isInstalled(pkg: String) = packageManager.getLaunchIntentForPackage(pkg) != null

fun Context.startNew(i: Intent) = startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))

fun Context.openUrl(url: String, pkg: String? = null) {
    val i = Intent(Intent.ACTION_VIEW, Uri.parse(url))
    if (pkg != null && isInstalled(pkg)) i.setPackage(pkg)
    startNew(i)
}

fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
