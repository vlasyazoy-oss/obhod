package org.obhod.app

import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** Логин и пароль локального прокси sing-box: новые на каждое подключение, чтобы чужое приложение не ходило через ваш сервер. */
data class ProxyAuth(val user: String, val password: String) {
    companion object {
        fun random(): ProxyAuth {
            val rnd = java.security.SecureRandom()
            fun token() = ByteArray(16).also { rnd.nextBytes(it) }.joinToString("") { "%02x".format(it) }
            return ProxyAuth(token(), token())
        }
    }
}

/**
 * Небольшой SOCKS5-клиент для проверок (автоподбор стратегии, задержка ключей). Свой, а не java.net.Proxy:
 * нужны логин с паролем на каждое соединение и выбор, кто разрешает имя — мы или прокси.
 */
object Socks {
    /** target — имя (его разрешит прокси) или адрес IPv4. */
    fun connect(proxyPort: Int, target: String, port: Int, auth: ProxyAuth?, timeoutMs: Int): Socket {
        val s = Socket()
        try {
            s.soTimeout = timeoutMs
            s.connect(InetSocketAddress("127.0.0.1", proxyPort), timeoutMs)
            val out = s.getOutputStream()
            val inp = s.getInputStream()
            out.write(if (auth == null) byteArrayOf(5, 1, 0) else byteArrayOf(5, 1, 2))
            val hello = read(inp, 2)
            if (hello[1].toInt() == 2 && auth != null) {
                val u = auth.user.toByteArray()
                val p = auth.password.toByteArray()
                out.write(byteArrayOf(1, u.size.toByte()) + u + byteArrayOf(p.size.toByte()) + p)
                if (read(inp, 2)[1].toInt() != 0) throw IOException("прокси не принял пароль")
            } else if (hello[1].toInt() != 0) {
                throw IOException("прокси отказал: ${hello[1]}")
            }
            out.write(request(target, port))
            val head = read(inp, 4)
            if (head[1].toInt() != 0) throw IOException("прокси не соединился: код ${head[1]}")
            val rest = when (head[3].toInt()) {
                1 -> 4
                4 -> 16
                3 -> read(inp, 1)[0].toInt() and 0xff
                else -> throw IOException("непонятный ответ прокси")
            }
            read(inp, rest + 2)
            return s
        } catch (e: Exception) {
            s.close()
            throw e
        }
    }

    fun request(target: String, port: Int): ByteArray {
        val addr = if (IPV4.matches(target)) {
            byteArrayOf(1) + target.split(".").map { it.toInt().toByte() }.toByteArray()
        } else {
            val h = target.toByteArray()
            byteArrayOf(3, h.size.toByte()) + h
        }
        return byteArrayOf(5, 1, 0) + addr + byteArrayOf((port shr 8).toByte(), port.toByte())
    }

    private fun read(inp: InputStream, n: Int): ByteArray {
        val b = ByteArray(n)
        var got = 0
        while (got < n) {
            val r = inp.read(b, got, n - got)
            if (r < 0) throw IOException("прокси закрыл соединение")
            got += r
        }
        return b
    }

    /** TLS поверх соединения с проверкой сертификата и имени: страница-заглушка провайдера не пройдёт. */
    fun tls(raw: Socket, host: String): SSLSocket {
        val s = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(raw, host, 443, true) as SSLSocket
        s.startHandshake()
        if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, s.session)) throw IOException("чужой сертификат вместо $host")
        return s
    }

    /** Код ответа HTTP на GET или исключение. */
    fun httpStatus(s: Socket, host: String, path: String): Int {
        s.getOutputStream().write("GET $path HTTP/1.1\r\nHost: $host\r\nUser-Agent: Mozilla/5.0\r\nConnection: close\r\n\r\n".toByteArray())
        val line = StringBuilder()
        val inp = s.getInputStream()
        while (line.length < 200) {
            val c = inp.read()
            if (c < 0 || c == '\n'.code) break
            line.append(c.toChar())
        }
        return Regex("^HTTP/[\\d.]+ (\\d{3})").find(line)?.groupValues?.get(1)?.toInt() ?: throw IOException("ответ не похож на HTTP")
    }

    fun direct(host: String, port: Int, timeoutMs: Int): Socket = Socket().apply {
        try {
            soTimeout = timeoutMs
            connect(InetSocketAddress(InetAddress.getByName(host), port), timeoutMs)
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    private val IPV4 = Regex("\\d{1,3}(\\.\\d{1,3}){3}")
}
