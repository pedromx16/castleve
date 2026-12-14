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

    private fun parseRange(r: String?): Pair<Long, Long> {
        val m = Regex("bytes=(\\d+)-(\\d*)").find(r ?: "") ?: return Pair(0L, -1L)
        return Pair(m.groupValues[1].toLong(), m.groupValues[2].toLongOrNull() ?: -1L)
    }

    /**
     * Entrega o arquivo à TV. Se o site cortar a conexão no meio (comum em CDNs), reabre de onde
     * parou com Range e continua, sem a TV perceber; antes disso a TV recebia o arquivo cortado e parava.
     */
    fun serve(
        url: String, headers: Map<String, String>, mime: String,
        head: Boolean, range: String?, o: OutputStream, alive: () -> Boolean,
        note: (String) -> Unit = {},
        log: (String) -> Unit = {},
    ) {
        if (head) { answerHead(url, headers, mime, o); return }
        val (rs, re) = parseRange(range)
        val canResume = range == null || Regex("bytes=\\d+-").containsMatchIn(range)
        var cur = open(url, headers, "GET", range, 10000, 30000)
        val code = cur.responseCode
        val sb = StringBuilder("HTTP/1.1 $code ${if (code == 206) "Partial Content" else if (code < 400) "OK" else "Error"}\r\n")
        fun h(name: String, v: String?) { if (!v.isNullOrEmpty()) sb.append(name).append(": ").append(v).append("\r\n") }
        h("Content-Type", mime.ifEmpty { cur.contentType })
        h("Content-Length", cur.getHeaderField("Content-Length"))
        h("Content-Range", cur.getHeaderField("Content-Range"))
        h("Accept-Ranges", cur.getHeaderField("Accept-Ranges") ?: "bytes")
        sb.append("Connection: close\r\n").append(DLNA).append("\r\n")
        o.write(sb.toString().toByteArray())
        o.flush()
        if (code >= 400) { cur.disconnect(); return }

        val total = cur.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
        log("origem: HTTP $code, ${cur.contentType}, tamanho=${if (total >= 0) "${total / 1024} KB" else "?"}, " +
            "Content-Range=${cur.getHeaderField("Content-Range") ?: "-"}, pediu Range=${range ?: "(nenhum)"}")
        // posição do arquivo em que o corpo desta resposta começa
        val base = if (code == 206) rs else 0L
        var sent = 0L
        var tries = 0
        var lastNote = 0L
        val buf = ByteArray(64 * 1024)
        try {
            while (alive()) {
                var n: Int
                try {
                    n = cur.inputStream.read(buf)
                } catch (e: java.io.IOException) {
                    n = -2
                }
                if (n > 0) {
                    try {
                        o.write(buf, 0, n)
                    } catch (e: java.io.IOException) {
                        log("a TV fechou esta conexão aos ${sent / 1024} KB (${e.message})")
                        throw e
                    }
                    sent += n
                    if (sent - lastNote >= 25L * 1024 * 1024) {
                        lastNote = sent
                        note("Repassando para a TV: ${sent / (1024 * 1024)} MB enviados")
                    }
                    continue
                }
                if (n == -1 && (total < 0 || sent >= total)) break // terminou de verdade
                // A origem caiu ou encerrou antes do fim: reabre de onde parou.
                if (!canResume || tries >= 8) {
                    note("O site cortou a conexão aos ${sent / (1024 * 1024)} MB e não deu para retomar.")
                    break
                }
                tries++
                note("O site cortou a conexão aos ${sent / (1024 * 1024)} MB; reconectando ($tries)...")
                try { cur.disconnect() } catch (e: Exception) { }
                Thread.sleep(minOf(tries, 5) * 1000L)
                val from = base + sent
                val r = if (re >= 0) "bytes=$from-$re" else "bytes=$from-"
                try {
                    val y = open(url, headers, "GET", r, 10000, 30000)
                    val c = y.responseCode
                    if (c == 206) {
                        cur = y
                    } else if (c == 200) {
                        // o site ignora Range: reenvia tudo e descartamos o que a TV já tem
                        var skip = from
                        val ins = y.inputStream
                        while (skip > 0) {
                            val k = ins.skip(skip)
                            if (k <= 0) { if (ins.read() < 0) break else skip-- } else skip -= k
                        }
                        cur = y
                    } else {
                        y.disconnect()
                        continue // conta como tentativa e tenta de novo
                    }
                } catch (e: java.io.IOException) {
                    continue
                }
            }
        } finally {
            log("fim desta conexão: ${sent / 1024} KB enviados")
            try { cur.disconnect() } catch (e: Exception) { }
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
