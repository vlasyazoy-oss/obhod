package org.obhod.app

import com.google.zxing.BarcodeFormat
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.qrcode.QRCodeWriter
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket

class FeaturesTest {
    private val regions = JSONObject(File("../../core/regions.json").readText())
    private fun key(n: Int, name: String = "k$n") = Keys.parseKey("trojan://pw$n@198.51.100.$n:443#$name")
    private fun names(a: JSONArray) = (0 until a.length()).map { a.getJSONObject(it).getString("name") }

    @Test fun brokenJsonIsAnErrorNotACrash() {
        for (bad in listOf("{", "{abc", "{\"outbounds\":[1]}", "{\"outbounds\":")) {
            val (found, errors) = Keys.parseMany(bad)
            assertTrue(bad, found.isEmpty())
            assertEquals(bad, 1, errors.size)
        }
    }

    @Test fun sameKeyIsNotAddedTwice() {
        val a = KeyList.add(JSONArray(), listOf(key(1), key(2)), "")
        assertEquals(2, a.added)
        val b = KeyList.add(a.keys, listOf(key(2, "renamed"), key(3)), "")
        assertEquals(1, b.added)
        assertEquals(listOf("k1", "k2", "k3"), names(b.keys))
        assertEquals("выбран найденный ключ", 1, b.selected)
    }

    @Test fun refreshReplacesOnlyItsSubscription() {
        var k = KeyList.add(JSONArray(), listOf(key(1)), "").keys
        k = KeyList.add(k, listOf(key(2), key(3)), "https://a").keys
        k = KeyList.add(k, listOf(key(4)), "https://b").keys
        val r = KeyList.replaceSub(k, 2, "https://a", listOf(key(5), key(3)))
        assertEquals(listOf("k1", "k5", "k3", "k4"), names(r.keys))
        assertEquals("выбранный ключ не сменился", 2, r.selected)
        val gone = KeyList.replaceSub(k, 2, "https://a", listOf(key(6)))
        assertEquals(0, gone.selected)
    }

    @Test fun localProxyHasPassword() {
        val auth = ProxyAuth.random()
        assertFalse(auth == ProxyAuth.random())
        val c = Config.build(regions.getJSONObject("tr"), "dpi", null, auth = auth)
        val user = c.getJSONArray("inbounds").getJSONObject(0).getJSONArray("users").getJSONObject(0)
        assertEquals(auth.password, user.getString("password"))
        val yaml = Config.tunnelYaml(auth = auth)
        assertTrue(yaml, yaml.contains("\n  username: '${auth.user}'\n  password: '${auth.password}'\nmisc:"))
        assertFalse(Config.tunnelYaml().contains("username"))
    }

    /** Попадает в build/singbox-configs, где его проверяет настоящий sing-box. */
    @Test fun pingConfig() {
        val c = Ping.config(regions.getJSONObject("ru"), listOf(key(1).outbound, key(2).outbound), ProxyAuth("u", "p"))
        assertEquals("key-1", c.getJSONObject("route").getJSONArray("rules").getJSONObject(1).getString("outbound"))
        File("build/singbox-extra").apply { mkdirs() }.resolve("ping.json").writeText(c.toString(2))
        File("build/singbox-extra/auth.json").writeText(
            Config.build(regions.getJSONObject("ru"), "hybrid", key(1).outbound, auth = ProxyAuth("u", "p")).toString(2))
    }

    @Test fun bestStrategy() {
        fun s(id: String) = JSONObject().put("id", id)
        assertEquals("b", AutoPick.best(listOf(s("a") to 1, s("b") to 3, s("c") to 3))!!.first.getString("id"))
        assertNull(AutoPick.best(listOf(s("a") to 0)))
    }

    @Test fun dohAnswer() {
        assertEquals("203.0.113.7", AutoPick.firstA("""{"Answer":[{"type":5,"data":"x."},{"type":1,"data":"203.0.113.7"}]}"""))
        assertNull(AutoPick.firstA("""{"Status":3}"""))
    }

    @Test fun trafficText() {
        assertEquals("999 B", Traffic.format(999))
        assertEquals("1.5 MB", Traffic.format(1_500_000))
        assertEquals("01:01:05", Traffic.clock(3_665_000))
    }

    @Test fun qrIncludingInverted() {
        val text = "vless://id@example.com:443?type=tcp#Мой сервер"
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 400, 400, mapOf(com.google.zxing.EncodeHintType.CHARACTER_SET to "UTF-8"))
        for (dark in listOf(false, true)) {
            val px = IntArray(400 * 400) { if (m.get(it % 400, it / 400) != dark) 0xff000000.toInt() else 0xffffffff.toInt() }
            assertEquals(text, ScanActivity.decode(RGBLuminanceSource(400, 400, px)))
        }
    }

    @Test fun socksRequestAndPassword() {
        assertArrayEquals(byteArrayOf(5, 1, 0, 1, 1, 2, 3, 4, 1, 0xbb.toByte()), Socks.request("1.2.3.4", 443))
        assertArrayEquals(byteArrayOf(5, 1, 0, 3, 2, 'a'.code.toByte(), 'b'.code.toByte(), 0, 80), Socks.request("ab", 80))
        for (good in listOf(true, false)) {
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { srv ->
                val t = Thread {
                    srv.accept().use { s ->
                        val i = s.getInputStream()
                        fun take(n: Int) = ByteArray(n).also { b -> var k = 0; while (k < n) k += (i as InputStream).read(b, k, n - k) }
                        take(3); s.getOutputStream().write(byteArrayOf(5, 2))
                        take(1 + 1 + 1 + 1 + 1); s.getOutputStream().write(byteArrayOf(1, if (good) 0 else 1))
                        if (good) { take(10); s.getOutputStream().write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0)) }
                    }
                }.apply { start() }
                if (good) Socks.connect(srv.localPort, "1.2.3.4", 80, ProxyAuth("u", "p"), 3000).close()
                else assertThrows(java.io.IOException::class.java) { Socks.connect(srv.localPort, "1.2.3.4", 80, ProxyAuth("u", "p"), 3000) }
                t.join(3000)
            }
        }
    }
}
