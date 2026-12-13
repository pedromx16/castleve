package com.castleve

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URL

/**
 * YouTube não entrega um link de arquivo que a TV consiga baixar, então em vez de mandar o
 * vídeo mandamos só o ID: pelo protocolo DIAL (o mesmo que o botão de transmitir do YouTube
 * usa) pedimos à TV para abrir o app de YouTube dela já nesse vídeo. A TV baixa por conta
 * própria, com o app fechado no celular. Depende de a TV ter o app YouTube com suporte a DIAL.
 */
object YouTubeDial {
    fun videoId(link: String): String? {
        val u = try { URL(link) } catch (e: Exception) { return null }
        val h = u.host.lowercase().removePrefix("www.").removePrefix("m.")
        val id = when {
            h == "youtu.be" -> u.path.trim('/').substringBefore('/')
            h.endsWith("youtube.com") || h.endsWith("youtube-nocookie.com") -> {
                val v = Regex("(?:^|&)v=([A-Za-z0-9_-]{11})").find(u.query ?: "")?.groupValues?.get(1)
                v ?: Regex("^/(?:shorts|embed|live)/([A-Za-z0-9_-]{11})").find(u.path)?.groupValues?.get(1)
            }
            else -> null
        }
        return id?.takeIf { Regex("^[A-Za-z0-9_-]{11}$").matches(it) }
    }

    /** Devolve uma frase com o resultado; lança erro se a TV não aceitar. */
    fun launch(tv: Tv, id: String): String {
        val app = applicationUrl(tv.ip)
            ?: throw Exception("A TV não respondeu ao DIAL (talvez esta TV não aceite abrir o YouTube por rede).")
        val c = URL(app.trimEnd('/') + "/YouTube").openConnection() as HttpURLConnection
        c.connectTimeout = 6000
        c.readTimeout = 8000
        c.requestMethod = "POST"
        c.doOutput = true
        c.setRequestProperty("Content-Type", "text/plain; charset=utf-8")
        c.outputStream.use { it.write("v=$id".toByteArray()) }
        val code = c.responseCode
        return when (code) {
            200, 201, 202, 204 -> "YouTube aberto na TV."
            404 -> throw Exception("A TV não tem o app YouTube registrado no DIAL.")
            else -> throw Exception("A TV recusou abrir o YouTube (HTTP $code).")
        }
    }

    /** Pergunta direto à TV (unicast) onde fica o serviço DIAL e lê o cabeçalho Application-URL. */
    private fun applicationUrl(ip: String): String? {
        val msg = ("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\n" +
            "ST: urn:dial-multiscreen-org:service:dial:1\r\n\r\n").toByteArray()
        var location: String? = null
        DatagramSocket().use { s ->
            s.soTimeout = 1500
            s.send(DatagramPacket(msg, msg.size, InetAddress.getByName(ip), 1900))
            val buf = ByteArray(4096)
            val end = System.currentTimeMillis() + 3500
            while (location == null && System.currentTimeMillis() < end) {
                try {
                    val p = DatagramPacket(buf, buf.size)
                    s.receive(p)
                    for (l in String(p.data, 0, p.length).lines()) {
                        if (l.startsWith("location:", ignoreCase = true)) location = l.substringAfter(":").trim()
                    }
                } catch (e: SocketTimeoutException) {
                    break
                }
            }
        }
        val loc = location ?: return null
        val c = URL(loc).openConnection() as HttpURLConnection
        c.connectTimeout = 5000
        c.readTimeout = 5000
        val app = c.getHeaderField("Application-URL")
        c.disconnect()
        return app?.trim()
    }
}
