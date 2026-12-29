package org.obhod.app

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * Автоподбор стратегии ByeDPI, порт core/autotest.py: запускаем ByeDPI с каждой стратегией региона на отдельном порту
 * и открываем тестовые сайты. Приложение исключено из VPN, поэтому проверка идёт мимо туннеля даже при включённом VPN.
 */
class AutoPick(private val context: Context, private val region: JSONObject) {
    sealed class Result {
        /** Все сайты открываются и без обхода: сравнивать стратегии здесь не на чем. */
        object NotBlocked : Result()
        object NothingWorks : Result()
        object Cancelled : Result()
        data class Found(val strategy: JSONObject, val opened: Int, val total: Int) : Result()
    }

    @Volatile var cancelled = false
    private val pool = Executors.newFixedThreadPool(4)

    /** progress(номер, всего, название). Вызывать не из главного потока. */
    fun run(progress: (Int, Int, String) -> Unit): Result {
        try {
            val hosts = region.getJSONArray("test_urls").let { a -> (0 until a.length()).map { URL(a.getString(it)).host } }
            val strategies = region.getJSONArray("strategies").let { a -> (0 until a.length()).map { a.getJSONObject(it) } }
            if (hosts.isEmpty() || strategies.isEmpty()) return Result.NothingWorks
            // Имена — через DoH, как в рабочем режиме: иначе проверяли бы подмену DNS, а не стратегию
            val doh = region.optString("doh").takeIf { it.isNotEmpty() && it != "null" }
            val ips = hosts.associateWith { resolve(it, doh) }
            val blocked = open(hosts, ips, null)
                .also { r -> r.forEach { (h, ok) -> Log.write("автоподбор", "напрямую $h: ${if (ok) "открывается" else "нет"}") } }
                .filterValues { !it }.keys.toList()
            if (blocked.isEmpty()) return Result.NotBlocked

            val scores = mutableListOf<Pair<JSONObject, Int>>()
            for ((i, st) in strategies.withIndex()) {
                if (cancelled) return Result.Cancelled
                progress(i + 1, strategies.size, st.getString("name"))
                val opened = tryStrategy(st, blocked, ips)
                Log.write("автоподбор", "${st.getString("name")}: $opened/${blocked.size}")
                scores += st to opened
                if (opened == blocked.size) break
            }
            if (cancelled) return Result.Cancelled
            return best(scores)?.let { Result.Found(it.first, it.second, blocked.size) } ?: Result.NothingWorks
        } finally {
            pool.shutdownNow()
        }
    }

    private fun tryStrategy(st: JSONObject, hosts: List<String>, ips: Map<String, String?>): Int {
        val bin = File(context.applicationInfo.nativeLibraryDir, "libbyedpi.so").path
        val p = ProcessBuilder(listOf(bin) + Config.byedpiArgs(st, TEST_PORT)).redirectErrorStream(true).start()
        Engine.pump(p) {}
        try {
            Thread.sleep(400)
            if (!p.isAlive) return 0
            return open(hosts, ips, TEST_PORT).values.count { it }
        } finally {
            p.destroy()
            if (!p.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)) p.destroyForcibly()
        }
    }

    private fun open(hosts: List<String>, ips: Map<String, String?>, proxyPort: Int?): Map<String, Boolean> =
        hosts.map { h ->
            h to pool.submit(Callable {
                runCatching {
                    val ip = ips[h] ?: h
                    val raw = if (proxyPort == null) Socks.direct(ip, 443, TIMEOUT) else Socks.connect(proxyPort, ip, 443, null, TIMEOUT)
                    raw.use { Socks.tls(it, h).use { t -> Socks.httpStatus(t, h, "/") > 0 } }
                }.getOrDefault(false)
            })
        }.associate { (h, f) -> h to f.get() }

    companion object {
        const val TEST_PORT = 1090
        private const val TIMEOUT = 7000

        /** Больше открытых сайтов лучше; при равенстве — та, что раньше в списке. null — не открылось ничего. */
        fun best(scores: List<Pair<JSONObject, Int>>): Pair<JSONObject, Int>? = scores.maxByOrNull { it.second }?.takeIf { it.second > 0 }

        /** Первый IPv4 через DoH (JSON-формат Cloudflare); null — пусть имя разрешит система. */
        fun resolve(host: String, doh: String?): String? {
            if (doh == null) return null
            return runCatching {
                val c = URL("https://$doh/dns-query?name=$host&type=A").openConnection() as HttpURLConnection
                c.setRequestProperty("Accept", "application/dns-json")
                c.connectTimeout = 5000
                c.readTimeout = 5000
                firstA(c.inputStream.bufferedReader().use { it.readText() })
            }.getOrNull()
        }

        fun firstA(json: String): String? {
            val a = JSONObject(json).optJSONArray("Answer") ?: return null
            return (0 until a.length()).map { a.getJSONObject(it) }.firstOrNull { it.optInt("type") == 1 }?.optString("data")
        }
    }
}
