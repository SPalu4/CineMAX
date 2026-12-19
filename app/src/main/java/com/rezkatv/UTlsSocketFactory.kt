package com.rezkatv

import android.util.Log
import cinemautls.ChromeConn
import cinemautls.Cinemautls
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import java.security.cert.X509Certificate
import javax.net.SocketFactory
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSessionContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

/**
 * OkHttp-фабрика сокетов поверх uTLS (Chrome-отпечаток ClientHello).
 * Режет TLS-фильтр Cloudflare на filmix: Conscrypt на A9 даёт «полу-Chrome» JA3
 * (шифры Chrome, урезанный список расширений), а этот стек воспроизводит полный
 * Chrome ClientHello (расширения, GREASE, key_share, ALPS) через uTLS HelloChrome_Auto.
 *
 * Проверено 18.12: handshake с filmix.gg (TLS 1.3, ALPN h2) проходит (go run, ПК).
 * Cert-verification отключена в Go-обёртке (Android system roots Go не читает) —
 * CF-фильтр смотрит только на ClientHello.
 *
 * ВАЖНО: OkHttp зовёт createSocket() без аргументов и потом сам connect(address),
 * поэтому ChromeConn создаётся лениво — в connect(), а не в конструкторе.
 */
class UTlsSocketFactory : SocketFactory(), X509TrustManager {

    companion object {
        private const val TAG = "UTls"
        val CIPHERS = arrayOf(
            "TLS_AES_128_GCM_SHA256", "TLS_AES_256_GCM_SHA384", "TLS_CHACHA20_POLY1305_SHA256"
        )
    }

    override fun createSocket(): Socket = UTlsSocket(null)

    override fun createSocket(host: String, port: Int): Socket {
        val conn = dial(host, port)
        return UTlsSocket(conn)
    }

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        createSocket(host, port)

    override fun createSocket(host: InetAddress, port: Int): Socket =
        createSocket(host.hostName, port)

    override fun createSocket(host: InetAddress, port: Int, localHost: InetAddress, localPort: Int): Socket =
        createSocket(host.hostName, port)

    /** OkHttp «заворачивает» TLS-слой поверх сырого сокета: он уже TLS — просто оборачиваем.
     *  HttpsURLConnection передаёт обычный сокет — в этом случае диалим новый UTlsSocket. */
    fun wrapSsl(socket: Socket?, host: String?, port: Int): Socket {
        val raw: UTlsSocket = socket as? UTlsSocket
            ?: UTlsSocketFactory().createSocket(host ?: "", port) as UTlsSocket
        return UTlsSslSocket(raw, host ?: "", port)
    }

    override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) {}
    override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {}
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

    private fun dial(host: String, port: Int): ChromeConn {
        if (host.isBlank()) throw SocketException("uTLS: пустой host")
        val conn = Cinemautls.dialChrome("$host:$port", host)
        Log.d(TAG, "dial $host:$port -> TLS ${conn.version()} alpn=${conn.negotiatedProtocol()}")
        return conn
    }
}

/** Отдельный SSLSocketFactory — обёртка TLS-слоя над уже рукопожатым UTlsSocket. */
class UTlsSslSocketFactory(private val plain: UTlsSocketFactory) : SSLSocketFactory(), X509TrustManager {
    override fun createSocket(socket: Socket?, host: String?, port: Int, autoClose: Boolean): Socket =
        plain.wrapSsl(socket, host, port)

    override fun getDefaultCipherSuites(): Array<String> = arrayOf("TLS_AES_128_GCM_SHA256")
    override fun getSupportedCipherSuites(): Array<String> = UTlsSocketFactory.CIPHERS

    override fun createSocket(): Socket = UTlsSocketFactory().createSocket()
    override fun createSocket(host: String, port: Int): Socket = UTlsSocketFactory().createSocket(host, port)
    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        UTlsSocketFactory().createSocket(host, port, localHost, localPort)
    override fun createSocket(host: InetAddress, port: Int): Socket = UTlsSocketFactory().createSocket(host, port)
    override fun createSocket(host: InetAddress, port: Int, localHost: InetAddress, localPort: Int): Socket =
        UTlsSocketFactory().createSocket(host, port, localHost, localPort)

    override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) {}
    override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {}
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

/**
 * Socket поверх ChromeConn: потоки — мосты read/write Go-структуры.
 * conn ленивый: OkHttp сначала зовёт createSocket(), потом connect(address).
 */
open class UTlsSocket(private var conn: ChromeConn?) : Socket() {

    private fun c(): ChromeConn =
        conn ?: throw SocketException("uTLS socket not connected (no connect() yet)")

    /** Для UTlsSslSocket: доступ к рукопожатому соединению. */
    internal fun connectedConn(): ChromeConn = c()

    override fun connect(address: SocketAddress, timeout: Int) {
        if (conn != null) return
        val isa = address as? InetSocketAddress
            ?: throw SocketException("uTLS: неизвестный тип адреса $address")
        val host = isa.hostString
        val port = if (isa.port > 0) isa.port else 443
        // Кандидаты: реальные IP из DoH (dns.google через uTLS) — ISP-DNS на стике
        // травит фейковые адреса (8.47.69.0 вместо 104.26.x, проверка 18.12).
        // Фолбэк — системный DNS. SNI всегда host, поэтому сертификат валиден.
        val doh = runCatching { Cinemautls.resolveViaDoH(host) }.getOrDefault("")
        val dohIps = if (doh.startsWith("ERR") || doh.isEmpty())
            emptyList()
        else doh.split(", ").filter { it.matches(Regex("\\d{1,3}(\\.\\d{1,3}){3}")) }
        if (dohIps.isEmpty()) Log.d("UTls", "DoH $host: ${doh.ifEmpty { "empty" }}")
        // Резервные CF-края, проверенно живые с ПК 18.12: стик получает от DoH
        // другие края (8.6.112.0/8.47.69.0) — к ним ISP рвёт соединение (RKN IP-реестр),
        // а 104.26.x/172.67.x проходят.
        val knownGood = listOf("104.26.6.102", "104.26.7.102", "172.67.72.164")
        // ECH-пробитие TSPU (18.12): DIAG подтвердил — TSPU режет ClientHello по SNI
        // filmix.* (все зеркала в реестре), SNI cloudflare.com проходит на том же IP.
        // filmix.biz публикует ECHConfig (public_name cloudflare-ech.com): внешний SNI
        // безобиден, внутренний filmix.biz расшифровывает край CF — сайт тот же.
        if (host.startsWith("filmix.") && dohIps.isNotEmpty()) {
            val ech = runCatching { Cinemautls.fetchECH("filmix.biz") }.getOrDefault("")
            if (!ech.startsWith("ERR") && ech.contains(",")) {
                val b64 = ech.substringBefore(",")
                for (target in listOf("104.21.14.79", "172.67.202.168") + knownGood.take(1)) {
                    try {
                        // внешний SNI = cloudflare.com (DIAG прошёл), внутренний — filmix.biz
                        val c = Cinemautls.dialChromeECH("$target:443", b64, "cloudflare.com", host)
                        conn = c
                        Log.e("UTls", "ECH dial $host via $target OK: TLS ${c.version()} alpn=${c.negotiatedProtocol()}")
                        // T8: один раз на процесс — h1-запрос через свежий ECH-туннель.
                        // Если CF отвечает h1-статусом → туннель жив, рвётся h2-слой;
                        // если EOF/close → край обрывает conn независимо от HTTP-версии.
                        if (h1DiagDone.compareAndSet(false, true)) {
                            // Реализовано на Kotlin-стороне (не в Go): AAR go1.26 падает на
                            // Android 9 с SIGSYS (syscall 422 = membarrier, seccomp), поэтому
                            // возвращены старые бинарь; ChromeConn.read/write уже экспонированы.
                            val d = runCatching {
                                val hc = Cinemautls.dialChromeECH("$target:443", b64, "cloudflare.com", host)
                                val req = ("GET / HTTP/1.1\r\nHost: $host\r\n" +
                                    "User-Agent: Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36\r\n" +
                                    "Accept: */*\r\nConnection: close\r\n\r\n").toByteArray()
                                val wn = hc.write(req)
                                val buf = ByteArray(4096)
                                val rn = hc.read(buf)
                                val n = rn.toInt().coerceAtLeast(0)
                                val head = if (rn > 0) String(buf, 0, n, Charsets.UTF_8) else "EOF(n=$rn)"
                                val hex = buf.take(minOf(n, 48)).joinToString("") { "%02x".format(it) }
                                runCatching { hc.close() }
                                "write=$wn read=$rn hex=$hex | $head"
                            }.getOrElse { "ERR: ${it.javaClass.simpleName}: ${it.message}" }
                            Log.e("UTls", "DIAG h1-over-ECH $host via $target: ${d.replace("\n", " | ").take(800)}")
                            // T8-b: минимальный ручной h2-запрос (preface+SETTINGS+HEADERS,
                            // literal-HPACK без Huffman) через тот же ECH-туннель.
                            // Ожидаем от CF: SETTINGS + HEADERS(статус) — если придёт статус,
                            // туннель годен для h2 и дело в слое OkHttp; если close — режет CF.
                            val d2 = runCatching {
                                val hc = Cinemautls.dialChromeECH("$target:443", b64, "cloudflare.com", host)
                                val hpack = byteArrayOf(
                                    0x82.toByte(), 0x87.toByte(), 0x84.toByte(), // :method GET, :scheme https, :path /
                                    0x00, 0x0A, 'f'.code.toByte(), 'i'.code.toByte(), 'l'.code.toByte(),
                                    'm'.code.toByte(), 'i'.code.toByte(), 'x'.code.toByte(),
                                    '.'.code.toByte(), 'b'.code.toByte(), 'i'.code.toByte(), 'z'.code.toByte()
                                ) // :authority filmix.biz (literal, no Huffman)
                                val frame = byteArrayOf(0, 0, hpack.size.toByte(), 5, 0, 0, 0, 1) + hpack
                                val out = java.io.ByteArrayOutputStream()
                                out.write("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".toByteArray())
                                out.write(byteArrayOf(0, 0, 0, 4, 0, 0, 0, 0, 0)) // пустой SETTINGS
                                out.write(frame)
                                hc.write(out.toByteArray())
                                val buf = ByteArray(4096)
                                val rn = hc.read(buf)
                                val n = rn.toInt().coerceAtLeast(0)
                                val hex = buf.take(minOf(n, 96)).joinToString("") { "%02x".format(it) }
                                val ascii = String(buf, 0, n, Charsets.UTF_8).filter { it.isLetterOrDigit() || it == '/' || it == ':' }.take(120)
                                runCatching { hc.close() }
                                "read=$rn hex=$hex ascii=$ascii"
                            }.getOrElse { "ERR: ${it.javaClass.simpleName}: ${it.message}" }
                            Log.e("UTls", "DIAG h2-manual-over-ECH $host via $target: ${d2.take(900)}")
                            // T8-c: ALPN=только http/1.1 — ответит ли CF честным h1-статусом
                            // через тот же ECH-туннель (главный вопрос Астры про h1-vs-h2).
                            // reflection: работает и со старым AAR (метод появится в новом)
                            val d3 = runCatching {
                                Cinemautls::class.java.getMethod("fetchH1Proto", String::class.java, String::class.java, String::class.java, String::class.java, String::class.java, String::class.java)
                                    .invoke(null, "$target:443", b64, "cloudflare.com", host, "/", "http/1.1") as String
                            }.getOrElse { "ERR: ${it.javaClass.simpleName}: ${(it.cause ?: it).message}" }
                            Log.e("UTls", "DIAG h1proto-over-ECH $host via $target: ${d3.replace("\n", " | ").take(900)}")
                        }
                        return
                    } catch (e: Exception) {
                        Log.w("UTls", "ECH dial via $target failed: ${e.message}")
                    }
                }
            } else {
                Log.w("UTls", "fetchECH: $ech")
            }
        }
        var lastErr: Exception? = null
        for (target in (dohIps + knownGood + host).distinct()) {
            try {
                val c = Cinemautls.dialChrome("$target:$port", host)
                conn = c
                Log.d("UTls", "dial $host:$port via $target -> TLS ${c.version()} alpn=${c.negotiatedProtocol()}")
                return
            } catch (e: Exception) {
                lastErr = e
                Log.w("UTls", "dial $host via $target failed: ${e.message}")
            }
        }
        // ДИАГНОСТИКА 18.12: гипотеза TSPU-по-SNI — тот же IP, разные SNI.
        // cloudflare.com должен пройти (не в реестре), filmix.my/.biz — проверить.
        val diagIp = dohIps.firstOrNull() ?: "104.26.6.102"
        for ((sni, ip) in listOf(
            "cloudflare-ech.com" to diagIp,
        )) {
            val r = runCatching { Cinemautls.dialChrome("$ip:443", sni) }
            r.getOrNull()?.close()
            Log.e("UTls", "DIAG sni=$sni ip=$ip -> ${r.fold({ "OK" }, { "FAIL: ${it.message}" })}")
        }
        // DIAG: ECH-расширение на заведомо живом SNI+IP — изолирует, режет ли TSPU сам ECH-ext
        runCatching { Cinemautls.fetchECH("filmix.biz") }.getOrNull()?.takeIf { it.contains(",") }?.let { r ->
            val b64 = r.substringBefore(",")
            val rr = runCatching { Cinemautls.dialChromeECH("$diagIp:443", b64, "cloudflare.com", host) }
            rr.getOrNull()?.close()
            Log.e("UTls", "DIAG ECHext sni=cloudflare.com ip=$diagIp -> ${rr.fold({ "OK" }, { "FAIL: ${it.message}" })}")
        }
        Log.e("UTls", "dial $host:$port FAILED all candidates; DNS(sys)=${runCatching { Cinemautls.resolveHost(host) }.getOrDefault("?")}")
        throw lastErr ?: SocketException("uTLS: нет кандидатов")
    }

    // connect(SocketEndpoint) по умолчанию делегируется в connect(InetSocketAddress)

    override fun getInputStream(): InputStream = object : InputStream() {
        override fun read(): Int {
            val b = ByteArray(1)
            val n = c().read(b)
            return if (n <= 0L) -1 else b[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val tmp = ByteArray(len)
            val n = c().read(tmp)
            if (n <= 0L) return -1
            System.arraycopy(tmp, 0, b, off, n.toInt())
            return n.toInt()
        }
    }

    override fun getOutputStream(): OutputStream = object : OutputStream() {
        override fun write(b: Int) { c().write(byteArrayOf(b.toByte())) }
        override fun write(b: ByteArray, off: Int, len: Int) { c().write(b.copyOfRange(off, off + len)) }
    }

    override fun close() { conn?.close() }
    override fun isConnected(): Boolean = conn != null
    override fun isClosed(): Boolean = false
    override fun isBound(): Boolean = conn != null

    override fun getInetAddress(): InetAddress =
        InetAddress.getByName(c().remoteAddrStr().substringBeforeLast(':'))

    override fun getLocalAddress(): InetAddress =
        InetAddress.getByName(c().localAddrStr().substringBeforeLast(':'))

    override fun getPort(): Int = c().remoteAddrStr().substringAfterLast(':').toIntOrNull() ?: 443
    override fun getLocalPort(): Int = c().localAddrStr().substringAfterLast(':').toIntOrNull() ?: 0
    override fun getRemoteSocketAddress(): SocketAddress =
        InetSocketAddress.createUnresolved(c().remoteAddrStr(), getPort())

    override fun getLocalSocketAddress(): SocketAddress =
        InetSocketAddress.createUnresolved(c().localAddrStr(), getLocalPort())

    override fun shutdownInput() {}
    override fun shutdownOutput() {}

    companion object {
        // T8 (Астра 18.12): одноразовый DIAG — сырой HTTP/1.1 через тот же ECH-туннель
        private val h1DiagDone = java.util.concurrent.atomic.AtomicBoolean(false)

        fun dialGo(host: String, port: Int): ChromeConn {
            if (host.isBlank()) throw SocketException("uTLS: пустой host")
            val conn = Cinemautls.dialChrome("$host:$port", host)
            Log.d("UTls", "dial $host:$port -> TLS ${conn.version()} alpn=${conn.negotiatedProtocol()}")
            return conn
        }
    }
}

/** Пустая SSLSession: handshake уже выполнен в Go, OkHttp сессия не нужна детально. */
private object NoopSSLSession : SSLSession {
    override fun getId(): ByteArray = ByteArray(0)
    override fun getCreationTime(): Long = 0L
    override fun getLastAccessedTime(): Long = 0L
    override fun getSessionContext(): SSLSessionContext? = null
    override fun getPeerPrincipal(): java.security.Principal? = null
    override fun getLocalPrincipal(): java.security.Principal? = null
    override fun getCipherSuite(): String? = "TLS_AES_128_GCM_SHA256"
    override fun getPeerCertificateChain(): Array<javax.security.cert.X509Certificate>? = null
    override fun getPeerHost(): String? = null
    override fun getPeerPort(): Int = 0
    override fun getProtocol(): String = "TLSv1.3"
    override fun getLocalCertificates(): Array<java.security.cert.X509Certificate>? = null
    override fun getPeerCertificates(): Array<java.security.cert.Certificate>? = null
    override fun getPacketBufferSize(): Int = 16384
    override fun getApplicationBufferSize(): Int = 16384
    override fun putValue(name: String?, value: Any?) {}
    override fun getValue(name: String?): Any? = null
    override fun getValueNames(): Array<String>? = null
    override fun removeValue(name: String?) {}
    override fun invalidate() {}
    override fun isValid(): Boolean = true
}

/**
 * Фейковый SSLSocket: handshake уже выполнен в Go — OkHttp видит TLS 1.3 + ALPN
 * из conn.negotiatedProtocol() и не пытается повторять handshake; h2 выбирается честно.
 */
open class UTlsSslSocket(
    private val raw: UTlsSocket,
    private val host: String,
    private val port: Int
) : SSLSocket() {

    private val conn: ChromeConn get() = raw.connectedConn()

    override fun getInputStream(): InputStream = raw.inputStream
    override fun getOutputStream(): OutputStream = raw.outputStream

    override fun getSession(): SSLSession = NoopSSLSession

    override fun getSupportedCipherSuites(): Array<String> = UTlsSocketFactory.CIPHERS
    override fun getEnabledCipherSuites(): Array<String> = UTlsSocketFactory.CIPHERS
    override fun setEnabledCipherSuites(suites: Array<String>?) {}

    override fun getSupportedProtocols(): Array<String> = arrayOf("TLSv1.3", "TLSv1.2")
    override fun getEnabledProtocols(): Array<String> =
        arrayOf(if (conn.version() == "1.3") "TLSv1.3" else "TLSv1.2")
    override fun setEnabledProtocols(protocols: Array<String>?) {}

    override fun getApplicationProtocol(): String = conn.negotiatedProtocol().ifEmpty { "http/1.1" }

    override fun addHandshakeCompletedListener(listener: javax.net.ssl.HandshakeCompletedListener?) {}
    override fun removeHandshakeCompletedListener(listener: javax.net.ssl.HandshakeCompletedListener?) {}
    override fun startHandshake() {} // handshake уже выполнен в Go

    override fun getInetAddress(): InetAddress = raw.inetAddress
    override fun getLocalAddress(): InetAddress = raw.localAddress
    override fun getPort(): Int = raw.port
    override fun getLocalPort(): Int = raw.localPort
    override fun isConnected(): Boolean = raw.isConnected()
    override fun isClosed(): Boolean = false
    override fun close() { raw.close() }

    override fun getNeedClientAuth(): Boolean = false
    override fun setNeedClientAuth(need: Boolean) {}
    override fun getWantClientAuth(): Boolean = false
    override fun setWantClientAuth(want: Boolean) {}
    override fun getUseClientMode(): Boolean = true
    override fun setUseClientMode(mode: Boolean) {}
    override fun getEnableSessionCreation(): Boolean = false
    override fun setEnableSessionCreation(flag: Boolean) {}
}
