package org.obhod.app

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

object Subscription {
    private const val LIMIT = 4 * 1024 * 1024 // подписка — это текст; больше 4 МБ — точно не она

    /** Ключи по ссылке. Вызывать не из главного потока. */
    fun download(url: String, version: String): List<Keys.Key> {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.setRequestProperty("User-Agent", "obhod/$version")
            c.connectTimeout = 15000
            c.readTimeout = 15000
            if (c.responseCode !in 200..299) throw IOException("HTTP ${c.responseCode}")
            val out = java.io.ByteArrayOutputStream()
            c.inputStream.use { inp ->
                val buf = ByteArray(16384)
                while (true) {
                    val n = inp.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > LIMIT) throw IOException("> 4 MB")
                }
            }
            val (found, errors) = Keys.parseMany(out.toString("UTF-8"))
            errors.forEach { Log.write("obhod", "не разобрал ключ: $it") }
            return found
        } finally {
            c.disconnect()
        }
    }

    fun isUrl(text: String) = Regex("^https?://\\S+$", RegexOption.IGNORE_CASE).matches(text.trim())
}
