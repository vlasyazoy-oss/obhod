package org.obhod.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Настоящая задержка ключей: отдельный sing-box, по локальному входу на каждый ключ, и HTTP-запрос через каждый.
 * Так проверяется весь путь (пароль, Reality, UDP-протоколы), а не только открытый порт сервера.
 */
object Ping {
    const val FAILED = -1
    private const val FIRST_PORT = 21080
    private const val HOST = "cp.cloudflare.com"

    /** Последние результаты: outbound ключа → миллисекунды или FAILED. */
    val results = ConcurrentHashMap<String, Int>()
    @Volatile var running = false
        private set

    fun id(key: JSONObject): String = key.getJSONObject("outbound").toString()

    /** Вызывать не из главного потока. onResult — после каждого ключа. */
    fun run(context: Context, region: JSONObject, keys: JSONArray, onResult: () -> Unit) {
        synchronized(this) { if (running) return; running = true }
        try {
            results.clear()
            val all = (0 until keys.length()).map { keys.getJSONObject(it) }.distinctBy { id(it) }
            for (chunk in all.chunked(20)) measure(context, region, chunk, onResult)
        } finally {
            running = false
            onResult()
        }
    }

    private fun measure(context: Context, region: JSONObject, keys: List<JSONObject>, onResult: () -> Unit) {
        val auth = ProxyAuth.random()
        val conf = File(context.filesDir, "ping.json")
        conf.writeText(config(region, keys.map { it.getJSONObject("outbound") }, auth).toString())
        val bin = File(context.applicationInfo.nativeLibraryDir, "libsingbox.so").path
        val dir = File(context.filesDir, "ping").apply { mkdirs() }
        val p = ProcessBuilder(bin, "run", "-c", conf.path, "-D", dir.path).redirectErrorStream(true).start()
        Engine.pump(p) {}
        try {
            Thread.sleep(900)
            if (!p.isAlive) {
                // Один негодный ключ не даёт запуститься всем: делим пополам, пока не найдём его
                if (keys.size == 1) {
                    results[id(keys[0])] = FAILED
                    onResult()
                } else {
                    val half = keys.size / 2
                    measure(context, region, keys.take(half), onResult)
                    measure(context, region, keys.drop(half), onResult)
                }
                return
            }
            val pool = Executors.newFixedThreadPool(6)
            keys.forEachIndexed { i, k ->
                pool.execute {
                    // Первое соединение включает рукопожатие с сервером, второе ближе к обычной работе
                    val first = request(FIRST_PORT + i, auth)
                    val second = if (first == FAILED) FAILED else request(FIRST_PORT + i, auth)
                    results[id(k)] = if (second == FAILED) first else minOf(first, second)
                    onResult()
                }
            }
            pool.shutdown()
            pool.awaitTermination(90, TimeUnit.SECONDS)
        } finally {
            p.destroy()
            if (!p.waitFor(2, TimeUnit.SECONDS)) p.destroyForcibly()
            conf.delete()
        }
    }

    private fun request(port: Int, auth: ProxyAuth): Int = runCatching {
        val t = System.nanoTime()
        Socks.connect(port, HOST, 80, auth, 6000).use { Socks.httpStatus(it, HOST, "/generate_204") }
        ((System.nanoTime() - t) / 1_000_000).toInt()
    }.getOrDefault(FAILED)

    fun config(region: JSONObject, outbounds: List<JSONObject>, auth: ProxyAuth): JSONObject {
        val inbounds = JSONArray()
        val outs = JSONArray().put(JSONObject().put("type", "direct").put("tag", "direct"))
        val rules = JSONArray()
        outbounds.forEachIndexed { i, ob ->
            inbounds.put(Config.mixedInbound("in-$i", FIRST_PORT + i, auth))
            outs.put(Config.proxyOutbound(region, ob, "key-$i"))
            rules.put(JSONObject().put("inbound", JSONArray().put("in-$i")).put("outbound", "key-$i"))
        }
        val doh = Config.doh(region)
        val dns = if (doh != null) JSONObject().put("type", "https").put("tag", "dns").put("server", doh)
        else JSONObject().put("type", "udp").put("tag", "dns").put("server", "1.1.1.1")
        return JSONObject()
            .put("log", JSONObject().put("level", "error"))
            .put("dns", JSONObject().put("servers", JSONArray().put(dns)))
            .put("inbounds", inbounds)
            .put("outbounds", outs)
            .put("route", JSONObject().put("rules", rules).put("final", "direct")
                .put("default_domain_resolver", JSONObject().put("server", "dns")))
    }
}
