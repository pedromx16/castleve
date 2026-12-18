package com.castleve

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pega uma lista HLS (.m3u8) e entrega à TV os pedaços (.ts) em sequência, como um único fluxo MPEG-TS.
 * Não converte nada (quase não gasta CPU): só junta os pedaços, faz a descriptografia AES-128 quando
 * existe e manda no lugar da TV os cabeçalhos que o site exige (Referer, Cookie, User-Agent).
 * Não serve para HLS com pedaços fMP4 (.m4s): nesse caso avisa.
 */
class HlsRelay(
    private val start: String,
    private val headers: Map<String, String>,
    private val out: OutputStream,
    private val alive: () -> Boolean,
    private val report: (String) -> Unit = {},
    /** Continua depois deste pedaço (para a TV que reconecta não recomeçar o vídeo do zero). */
    private val startAfter: Long = -1L,
    /** Avisa o número do último pedaço entregue. */
    private val onSeq: (Long) -> Unit = {},
    /** Reforço do som (1.0 = desligado). Lido a cada pedaço: dá para mudar durante o vídeo. */
    private val audioBoost: () -> Float = { 1f },
    /** Cria o codec que refaz o áudio. Sem ele, o áudio passa como veio. */
    private val boostCodec: (() -> TsAudioBoost.Codec)? = null,
    /** Nivelador automático ligado? */
    private val autoLevel: () -> Boolean = { false },
) {
    private class Seg(val url: String, val seq: Long, val keyUrl: String?, val iv: ByteArray?)

    private val keys = HashMap<String, ByteArray>()
    private val pool = Executors.newSingleThreadExecutor { r -> Thread(r, "castleve-hls").apply { isDaemon = true } }

    fun run() {
        var boost: TsAudioBoost? = null
        try {
            val mediaUrl = resolveMedia()
            var last = startAfter
            var sent = 0
            var described = false
            var multichannel = false
            if (startAfter >= 0) report("Continuando o vídeo do pedaço ${startAfter + 1} (a TV reconectou).")
            while (alive()) {
                val (body, base) = fetchFull(mediaUrl, 4 * 1024 * 1024)
                val text = String(body)
                if (text.contains("#EXT-X-MAP")) {
                    throw Exception("Este HLS usa pedaços fMP4 (.m4s); só dá para converter no PC.")
                }
                val segs = parseSegments(text, base)
                if (!described) {
                    described = true
                    val enc = if (segs.first.any { it.keyUrl != null }) "criptografado (AES-128, eu descriptografo)" else "sem criptografia"
                    report("HLS: ${segs.first.size} pedaços, ${if (segs.second) "vídeo completo" else "ao vivo"}, $enc.")
                }
                val fresh = segs.first.filter { it.seq > last }
                if (fresh.isEmpty()) {
                    if (segs.second) break // ENDLIST e nada novo: acabou
                    sleepAlive(((segs.third * 500L).coerceIn(1000L, 5000L)))
                    continue
                }
                var next = pool.submit(Callable { download(fresh[0]) })
                for (i in fresh.indices) {
                    if (!alive()) return
                    val data = try { next.get() } catch (e: ExecutionException) { throw (e.cause as? Exception ?: e) }
                    if (i + 1 < fresh.size) {
                        val s = fresh[i + 1]
                        next = pool.submit(Callable { download(s) })
                    }
                    if (sent == 0) {
                        report("1º pedaço baixado (${data.size / 1024} KB): ${TsTools.describe(data)}.")
                        val ai = TsTools.audioInfo(data)
                        multichannel = ai != null && ai.type == 0x0F && (TsTools.adtsInfo(data, 0, ai.pid)?.channels ?: 2) > 2
                    }
                    var toSend = data
                    val wantBoost = audioBoost() > 1.05f || autoLevel() || multichannel
                    if (boostCodec != null && sent == 0 && wantBoost) {
                        // O 1º pedaço vai como veio: a TV começa na hora (ela derruba a conexão se demorar a receber dados).
                        report("Reforço do som: o 1º pedaço vai sem reforço para a TV começar rápido; o reforço entra a partir do 2º.")
                    } else if (boostCodec != null) {
                        // Reforço pedido, ou áudio 5.1 (que muita TV toca baixinho): refaz o áudio em estéreo.
                        if (wantBoost) {
                            val b = boost ?: TsAudioBoost(boostCodec, { audioBoost().coerceAtLeast(1f) }, report).also { boost = it }
                            toSend = b.process(data)
                        } else {
                            boost?.pause()
                        }
                    }
                    out.write(toSend)
                    out.flush()
                    last = fresh[i].seq
                    onSeq(last)
                    sent++
                    if (sent % 3 == 0) report("Repassando HLS para a TV: $sent pedaços enviados")
                }
                if (segs.second && alive()) {
                    // VOD: já mandou tudo o que a lista tinha
                    val again = fetchFull(mediaUrl, 4 * 1024 * 1024)
                    val n = parseSegments(String(again.first), again.second).first.count { it.seq > last }
                    if (n == 0) break
                }
            }
            boost?.let { b ->
                val tail = b.finish()
                if (tail.isNotEmpty() && alive()) { out.write(tail); out.flush() }
            }
        } finally {
            boost?.close()
            pool.shutdownNow()
        }
    }

    // ---------- listas ----------
    /** Se for a lista principal (várias qualidades), escolhe até 720p (a maior); devolve a lista de pedaços. */
    private fun resolveMedia(): String {
        var url = start
        repeat(3) {
            val (b, final) = fetchFull(url, 4 * 1024 * 1024)
            val t = String(b)
            if (!t.contains("#EXT-X-STREAM-INF")) return final
            val lines = t.lines()
            var best: String? = null
            var bestScore = Long.MIN_VALUE
            for (i in lines.indices) {
                val l = lines[i].trim()
                if (!l.startsWith("#EXT-X-STREAM-INF")) continue
                val bw = Regex("BANDWIDTH=(\\d+)").find(l)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                val h = Regex("RESOLUTION=\\d+x(\\d+)").find(l)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                var j = i + 1
                while (j < lines.size && (lines[j].isBlank() || lines[j].startsWith("#"))) j++
                if (j >= lines.size) continue
                val ok = h == 0 || h <= 720
                val score = if (ok) 2_000_000_000_000L + bw else 1_000_000_000_000L - bw
                if (score > bestScore) {
                    bestScore = score
                    best = URL(URL(final), lines[j].trim()).toString()
                }
            }
            url = best ?: throw Exception("Lista HLS sem qualidades.")
            report("HLS: lista principal lida; escolhi a melhor qualidade até 720p.")
        }
        return url
    }

    /** Devolve (pedaços, terminou?, duração-alvo em segundos). */
    private fun parseSegments(t: String, base: String): Triple<List<Seg>, Boolean, Int> {
        var seq = 0L
        var target = 6
        var keyUrl: String? = null
        var keyIv: ByteArray? = null
        val list = ArrayList<Seg>()
        for (raw in t.lines()) {
            val l = raw.trim()
            when {
                l.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> seq = l.substringAfter(':').trim().toLongOrNull() ?: 0L
                l.startsWith("#EXT-X-TARGETDURATION:") -> target = l.substringAfter(':').trim().toIntOrNull() ?: 6
                l.startsWith("#EXT-X-KEY:") -> {
                    val method = attr(l, "METHOD")
                    if (method == "AES-128") {
                        keyUrl = URL(URL(base), attr(l, "URI") ?: throw Exception("Chave HLS sem endereço.")).toString()
                        keyIv = attr(l, "IV")?.let { hexToBytes(it) }
                    } else if (method == "NONE" || method == null) {
                        keyUrl = null
                        keyIv = null
                    } else {
                        throw Exception("HLS com proteção $method não é suportado.")
                    }
                }
                l.isEmpty() || l.startsWith("#") -> {}
                else -> list.add(Seg(URL(URL(base), l).toString(), seq++, keyUrl, keyIv))
            }
        }
        return Triple(list, t.contains("#EXT-X-ENDLIST"), target)
    }

    private fun attr(line: String, name: String): String? {
        val m = Regex("(?:^|[:,])$name=(\"[^\"]*\"|[^,]*)").find(line) ?: return null
        return m.groupValues[1].trim('"')
    }

    private fun hexToBytes(h: String): ByteArray {
        val s = h.removePrefix("0x").removePrefix("0X").padStart(32, '0')
        return ByteArray(16) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    // ---------- pedaços ----------
    private fun download(s: Seg): ByteArray {
        var data = fetchFull(s.url, 48 * 1024 * 1024).first
        if (s.keyUrl != null) {
            val key = synchronized(keys) { keys[s.keyUrl] } ?: fetchFull(s.keyUrl, 4096).first.also {
                synchronized(keys) { keys[s.keyUrl] = it }
            }
            val iv = s.iv ?: ByteArray(16).also { b ->
                var v = s.seq
                for (i in 15 downTo 8) { b[i] = (v and 0xFF).toByte(); v = v shr 8 }
            }
            val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
            c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            data = c.doFinal(data)
        }
        // Alguns sites escondem o vídeo atrás de um falso cabeçalho (ex.: de imagem): corta o que sobra na frente.
        val off = TsTools.alignedFrom(data)
        if (off < 0) throw Exception("O pedaço do vídeo não é MPEG-TS: parece ${TsTools.looksLike(data)}.")
        if (off > 0) data = data.copyOfRange(off, data.size)
        return data
    }

    // ---------- rede ----------
    /** Baixa seguindo redirecionamentos (inclusive http <-> https). Devolve o conteúdo e o endereço final. */
    private fun fetchFull(u0: String, max: Int): Pair<ByteArray, String> {
        var u = u0
        repeat(6) {
            val c = SafeNet.open(u, report)
            c.instanceFollowRedirects = false
            c.connectTimeout = 10000
            c.readTimeout = 20000
            headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
            val code = c.responseCode
            if (code in 300..399) {
                val loc = c.getHeaderField("Location") ?: throw Exception("Redirecionamento sem destino")
                c.disconnect()
                u = URL(URL(u), loc).toString()
                return@repeat
            }
            if (code >= 400) {
                c.disconnect()
                val host = try { URL(u).host } catch (e: Exception) { "" }
                val dica = if (code == 401 || code == 403) " (bloqueou o celular: falta Referer/cookie, ou o link expirou)" else ""
                throw Exception("O site $host respondeu HTTP $code$dica")
            }
            try {
                return Pair(readLimited(c.inputStream, max), u)
            } finally {
                c.disconnect()
            }
        }
        throw Exception("Redirecionamentos demais")
    }

    private fun readLimited(i: InputStream, max: Int): ByteArray {
        val o = ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = i.read(buf)
            if (n < 0) break
            o.write(buf, 0, n)
            if (o.size() > max) throw Exception("Arquivo grande demais")
        }
        return o.toByteArray()
    }

    private fun sleepAlive(ms: Long) {
        var left = ms
        while (left > 0 && alive()) {
            Thread.sleep(minOf(left, 250L))
            left -= 250L
        }
    }
}
