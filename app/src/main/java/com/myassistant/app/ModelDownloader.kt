package com.myassistant.app

import android.content.Context
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

/** Downloads the small offline speech model used to hear "Hey Teju" (about 36 MB, once). */
object ModelDownloader {
    const val MODEL_URL = "https://alphacephei.com/vosk/models/vosk-model-small-en-in-0.4.zip"

    private fun root(ctx: Context) = File(ctx.filesDir, "vosk")

    fun modelDir(ctx: Context): File? =
        root(ctx).listFiles()?.firstOrNull { File(it, "conf/model.conf").exists() || File(it, "am").isDirectory }

    /** Blocking: call from a background thread. [progress] gets 0..100. */
    fun download(ctx: Context, progress: (Int) -> Unit): File {
        val tmp = File(ctx.cacheDir, "model.zip")
        val conn = URL(MODEL_URL).openConnection() as HttpURLConnection
        conn.connectTimeout = 20_000
        conn.readTimeout = 60_000
        conn.instanceFollowRedirects = true
        try {
            if (conn.responseCode !in 200..299) error("Server said ${conn.responseCode}")
            val total = conn.contentLengthLong
            conn.inputStream.use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    var last = -1
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (total > 0) {
                            val pct = (done * 100 / total).toInt()
                            if (pct != last) { last = pct; progress(pct) }
                        }
                    }
                }
            }
        } finally {
            conn.disconnect()
        }

        val root = root(ctx)
        root.deleteRecursively()
        root.mkdirs()
        val rootPath = root.canonicalPath + File.separator
        ZipInputStream(tmp.inputStream().buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val out = File(root, entry.name)
                if (!out.canonicalPath.startsWith(rootPath)) continue
                if (entry.isDirectory) out.mkdirs()
                else {
                    out.parentFile?.mkdirs()
                    out.outputStream().use { zip.copyTo(it) }
                }
            }
        }
        tmp.delete()
        return modelDir(ctx) ?: error("The model files were not found after unzipping")
    }
}
