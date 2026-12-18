package com.castleve

import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Proxy
import java.net.URL
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.HttpsURLConnection

/**
 * Resolve nomes sem usar o DNS do Android. Duas formas:
 *  - DoH (DNS sobre HTTPS, RFC 8484): criptografado, funciona em redes que bloqueiam a porta 53.
 *  - UDP clássico (porta 53): para servidores digitados à mão.
 * Se o DoH falhar, tenta UDP nos mesmos servidores; se tudo falhar, usa o DNS do sistema.
 */
object DnsResolver {
    class Provider(val id: String, val label: String, val dohHost: String?, val ips: List<String>)

    val providers = listOf(
        Provider("system", "Sistema (DNS do Android)", null, emptyList()),
        Provider("cloudflare", "Cloudflare 1.1.1.1", "cloudflare-dns.com", listOf("1.1.1.1", "1.0.0.1")),
        Provider("google", "Google 8.8.8.8", "dns.google", listOf("8.8.8.8", "8.8.4.4")),
        Provider("quad9", "Quad9 9.9.9.9", "dns.quad9.net", listOf("9.9.9.9", "149.112.112.112")),
        Provider("adguard", "AdGuard (bloqueia anúncios)", "dns.adguard-dns.com", listOf("94.140.14.14", "94.140.15.15")),
        Provider("custom", "Personalizado", null, emptyList()),
    )

    @Volatile var providerId = "system"
    /** Personalizado: IPs separados por vírgula (UDP 53) ou uma URL https://.../dns-query (DoH). */
    @Volatile var custom = ""
    @Volatile var lastInfo = ""

    private class Entry(val addrs: List<InetAddress>, val expires: Long)
    private val cache = ConcurrentHashMap<String, Entry>()

    fun clearCache() = cache.clear()

    fun usesSystem() = providerId == "system"

    fun resolve(host: String): List<InetAddress> {
        if (isLiteral(host)) return listOf(InetAddress.getByName(host))
        val key = host.lowercase()
        val now = System.currentTimeMillis()
        cache[key]?.let { if (it.expires > now) return it.addrs }

        if (usesSystem()) {
            try {
                return InetAddress.getAllByName(host).toList()
            } catch (e: UnknownHostException) {
                // O DNS da operadora não conhece (ou bloqueia) este endereço: tenta um DNS seguro de reserva.
                // Não muda o que você escolheu nos Ajustes; só evita falhar à toa.
            }
            val r = viaDoh(key, "cloudflare") ?: viaDoh(key, "google") ?: throw UnknownHostException(host)
            cache[key] = Entry(r.first, now + r.second.coerceIn(20, 600) * 1000L)
            lastInfo = "DoH (reserva)"
            return r.first
        }

        var ttl = 60
        var found: List<InetAddress> = emptyList()
        for (type in intArrayOf(1, 28)) { // A, depois AAAA
            val r = lookup(key, type)
            if (r != null && r.first.isNotEmpty()) { found = r.first; ttl = r.second; break }
        }
        if (found.isEmpty()) {
            // Último recurso: DNS do sistema, para a navegação não quebrar.
            found = try { InetAddress.getAllByName(host).toList() } catch (e: Exception) { emptyList() }
            ttl = 20
        }
        if (found.isEmpty()) throw UnknownHostException(host)
        cache[key] = Entry(found, now + ttl.coerceIn(20, 600) * 1000L)
        return found
    }

    /** Pergunta a um provedor de DoH (A, depois AAAA), sem depender do provedor escolhido. */
    private fun viaDoh(name: String, pid: String): Pair<List<InetAddress>, Int>? {
        for (type in intArrayOf(1, 28)) {
            val r = lookup(name, type, pid)
            if (r != null && r.first.isNotEmpty()) return r
        }
        return null
    }

    private fun isLiteral(h: String) =
        Regex("^\\d{1,3}(\\.\\d{1,3}){3}$").matches(h) || h.contains(':')

    // ---------- servidores ----------
    private fun lookup(name: String, type: Int, pid: String = providerId): Pair<List<InetAddress>, Int>? {
        val q = buildQuery(name, type)
        val p = providers.firstOrNull { it.id == pid }
        val dohUrls = mutableListOf<Pair<String, String?>>() // url, host esperado no certificado
        val udpIps = mutableListOf<String>()
        if (pid == "custom") {
            val c = custom.trim()
            if (c.startsWith("https://")) dohUrls.add(c to null)
            else c.split(',', ' ', ';').map { it.trim() }.filter { it.isNotEmpty() }.forEach { udpIps.add(it) }
        } else if (p != null) {
            p.ips.forEach { ip -> dohUrls.add("https://$ip/dns-query" to p.dohHost) }
            udpIps.addAll(p.ips)
        }
        for ((url, host) in dohUrls) {
            try {
                val r = parse(doh(url, host, q), type)
                lastInfo = "DoH"
                return r
            } catch (e: Exception) { /* tenta o próximo */ }
        }
        for (ip in udpIps) {
            try {
                val r = parse(udp(ip, q), type)
                lastInfo = "UDP"
                return r
            } catch (e: Exception) { /* tenta o próximo */ }
        }
        return null
    }

    private fun doh(url: String, expectHost: String?, q: ByteArray): ByteArray {
        val c = URL(url).openConnection(Proxy.NO_PROXY) as HttpURLConnection
        c.connectTimeout = 3500
        c.readTimeout = 3500
        c.requestMethod = "POST"
        c.doOutput = true
        c.setRequestProperty("Content-Type", "application/dns-message")
        c.setRequestProperty("Accept", "application/dns-message")
        if (c is HttpsURLConnection) {
            // Conectamos pelo IP; o certificado precisa valer para o IP ou para o nome do provedor.
            val def = HttpsURLConnection.getDefaultHostnameVerifier()
            val ipHost = URL(url).host
            c.hostnameVerifier = javax.net.ssl.HostnameVerifier { _, s ->
                def.verify(ipHost, s) || (expectHost != null && def.verify(expectHost, s))
            }
        }
        c.outputStream.use { it.write(q) }
        if (c.responseCode != 200) throw Exception("DoH HTTP ${c.responseCode}")
        return c.inputStream.use { it.readBytes() }
    }

    private fun udp(ip: String, q: ByteArray): ByteArray {
        DatagramSocket().use { s ->
            s.soTimeout = 2500
            s.send(DatagramPacket(q, q.size, InetAddress.getByName(ip), 53))
            val buf = ByteArray(1500)
            val p = DatagramPacket(buf, buf.size)
            s.receive(p)
            if (p.length > 3 && (buf[2].toInt() and 0x02) != 0) throw Exception("truncado")
            return buf.copyOf(p.length)
        }
    }

    // ---------- formato DNS ----------
    private fun buildQuery(name: String, type: Int): ByteArray {
        val o = ByteArrayOutputStream()
        o.write(0); o.write(0)          // id = 0 (recomendado no DoH; no UDP a resposta é casada pelo socket)
        o.write(0x01); o.write(0x00)    // recursão desejada
        o.write(0); o.write(1)          // 1 pergunta
        o.write(0); o.write(0); o.write(0); o.write(0); o.write(0); o.write(0)
        for (label in name.trimEnd('.').split('.')) {
            val b = label.toByteArray(Charsets.US_ASCII)
            o.write(b.size); o.write(b)
        }
        o.write(0)
        o.write(0); o.write(type)
        o.write(0); o.write(1)          // classe IN
        return o.toByteArray()
    }

    private fun parse(r: ByteArray, wantType: Int): Pair<List<InetAddress>, Int> {
        if (r.size < 12) throw Exception("resposta curta")
        val rcode = r[3].toInt() and 0x0F
        if (rcode != 0) return Pair(emptyList(), 30)
        val qd = u16(r, 4)
        val an = u16(r, 6)
        var pos = 12
        repeat(qd) { pos = skipName(r, pos) + 4 }
        val out = mutableListOf<InetAddress>()
        var ttl = 600
        repeat(an) {
            pos = skipName(r, pos)
            val t = u16(r, pos)
            val tt = ((r[pos + 4].toInt() and 0xFF) shl 24) or ((r[pos + 5].toInt() and 0xFF) shl 16) or
                ((r[pos + 6].toInt() and 0xFF) shl 8) or (r[pos + 7].toInt() and 0xFF)
            val len = u16(r, pos + 8)
            pos += 10
            if (t == wantType && ((t == 1 && len == 4) || (t == 28 && len == 16))) {
                out.add(InetAddress.getByAddress(r.copyOfRange(pos, pos + len)))
                if (tt in 0 until ttl) ttl = tt
            }
            pos += len
        }
        return Pair(out, ttl)
    }

    private fun u16(b: ByteArray, p: Int) = ((b[p].toInt() and 0xFF) shl 8) or (b[p + 1].toInt() and 0xFF)

    private fun skipName(b: ByteArray, start: Int): Int {
        var p = start
        while (true) {
            val l = b[p].toInt() and 0xFF
            if (l == 0) return p + 1
            if (l and 0xC0 == 0xC0) return p + 2 // ponteiro de compressão
            p += l + 1
        }
    }
}
