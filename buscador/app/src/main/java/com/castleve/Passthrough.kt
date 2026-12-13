package com.castleve

import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Repasse simples de um arquivo: a TV pede em http://celular/..., o celular busca o original
 * (https, com Referer/Cookie, link longo...) e devolve igualzinho, inclusive pedaços (Range).
 * Para TVs antigas que recusam links https ou que o site só entrega com cabeçalhos próprios.
 */
object Passthrough {
    private const val DLNA = "transferMode.dlna.org: Streaming\r\n" +
        "contentFeatures.dlna.org: DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000\r\n"

    /** Abre o endereço seguindo redirecionamentos (inclusive http <-> https). */
    private fun open(
        url: String, headers: Map<String, String>, method: String, range: String?, connectMs: Int, readMs: Int,
    ): HttpURLConnection {
        var u = url
        repeat(6) {
            val x = URL(u).openConnection() as HttpURLConnection
            x.instanceFollowRedirects = false
            x.connectTimeout = connectMs
            x.readTimeout = readMs
            x.requestMethod = method
            headers.forEach { (k, v) -> x.setRequestProperty(k, v) }
            if (range != null) x.setRequestProperty("Range", range)
            val code = x.responseCode
            val loc = x.getHeaderField("Location")
            if (code in 300..399 && loc != null) {
                u = URL(URL(u), loc).toString()
                x.disconnect()
                return@repeat
            }
            return x
        }
        throw Exception("Redirecionamentos demais")
    }

    fun serve(
        url: String, headers: Map<String, String>, mime: String,
        head: Boolean, range: String?, o: OutputStream, alive: () -> Boolean,
    ) {
        if (head) { answerHead(url, headers, mime, o); return }
        val x = open(url, headers, "GET", range, 10000, 30000)
        val code = x.responseCode
        val sb = StringBuilder("HTTP/1.1 $code ${if (code == 206) "Partial Content" else if (code < 400) "OK" else "Error"}\r\n")
        fun h(name: String, v: String?) { if (!v.isNullOrEmpty()) sb.append(name).append(": ").append(v).append("\r\n") }
        h("Content-Type", mime.ifEmpty { x.contentType })
        h("Content-Length", x.getHeaderField("Content-Length"))
        h("Content-Range", x.getHeaderField("Content-Range"))
        h("Accept-Ranges", x.getHeaderField("Accept-Ranges") ?: "bytes")
        sb.append("Connection: close\r\n").append(DLNA).append("\r\n")
        o.write(sb.toString().toByteArray())
        o.flush()
        if (code >= 400) { x.disconnect(); return }
        try {
            val i = x.inputStream
            val buf = ByteArray(64 * 1024)
            while (alive()) {
                val n = i.read(buf)
                if (n < 0) break
                o.write(buf, 0, n)
            }
        } finally {
            x.disconnect()
        }
    }

    /**
     * A Samsung antiga confere o endereço com um HEAD antes de aceitá-lo e responde erro 716 se
     * o HEAD falhar. Muitos sites recusam HEAD (403/405), então o celular nunca repassa essa
     * recusa: pergunta ao site só o primeiro byte (GET com Range) para descobrir o tamanho e
     * responde 200 de qualquer jeito. O erro de verdade, se houver, aparece no GET seguinte.
     */
    private fun answerHead(url: String, headers: Map<String, String>, mime: String, o: OutputStream) {
        var length: String? = null
        var type: String? = null
        try {
            val x = open(url, headers, "GET", "bytes=0-0", 5000, 5000)
            val code = x.responseCode
            if (code == 206) {
                length = x.getHeaderField("Content-Range")?.substringAfter('/', "")?.trim()?.takeIf { it.all(Char::isDigit) }
            } else if (code == 200) {
                length = x.getHeaderField("Content-Length")
            }
            type = x.contentType
            x.disconnect()
        } catch (e: Exception) {
            // sem tamanho: a TV descobre no GET
        }
        val sb = StringBuilder("HTTP/1.1 200 OK\r\n")
        sb.append("Content-Type: ").append(mime.ifEmpty { type ?: "video/mp4" }).append("\r\n")
        if (!length.isNullOrEmpty()) sb.append("Content-Length: ").append(length).append("\r\n")
        sb.append("Accept-Ranges: bytes\r\nConnection: close\r\n").append(DLNA).append("\r\n")
        o.write(sb.toString().toByteArray())
        o.flush()
    }
}
