package com.castleve

import java.io.ByteArrayOutputStream

/**
 * Reforça (e, se for 5.1, passa para estéreo) o áudio AAC de pedaços MPEG-TS de um HLS.
 * Lê os quadros AAC, entrega para um [Codec] (decodifica, aplica ganho, recodifica) e põe os quadros novos
 * no lugar dos antigos. Vídeo, tabelas e relógio passam sem mexer. Qualquer problema desliga o reforço e
 * o vídeo segue como veio (nunca estraga a reprodução).
 */
class TsAudioBoost(private val newCodec: () -> Codec, private val gain: () -> Float, private val report: (String) -> Unit = {}) {
    interface Codec {
        /** Prepara para esta fonte AAC ([channelCfg] = configuração ADTS; 6 = 5.1). */
        fun open(objectType: Int, freqIdx: Int, channelCfg: Int, gain: () -> Float)
        /** Entrega 1 quadro AAC (com cabeçalho ADTS) e devolve os quadros novos já prontos (com ADTS); pode vir vazio. */
        fun feed(adts: ByteArray): List<ByteArray>
        /** Recolhe o que o codec já terminou (espera um pouco por quem está quase pronto). Chamado no fim de cada pedaço. */
        fun drain(): List<ByteArray>
        /** Fim do vídeo: devolve o que ainda estava dentro do codec. */
        fun flush(): List<ByteArray>
        fun close()
        /** Taxa do áudio de saída, para contar o tempo (1024 amostras por quadro). */
        val outRate: Int
    }

    var disabled = false
        private set
    private var codec: Codec? = null
    private var audioPid = -1
    private var attempts = 0
    private var ccAudio = 0
    private var leftover = ByteArray(0)
    private var ptsBase = -1L
    private var inFrames = 0L
    private var srcRate = 48000 // taxa do ADTS de entrada (no HE-AAC é a metade da de saída)
    private var slow = 0
    private var outFrames = 0L

    /** Devolve o pedaço com o áudio refeito (ou o mesmo pedaço, se algo não servir). */
    fun process(seg: ByteArray): ByteArray {
        if (disabled) return seg
        val t0 = System.nanoTime()
        val f0 = inFrames
        val r = try {
            rewrite(seg) ?: seg
        } catch (e: Throwable) {
            off("falhou (${e.javaClass.simpleName}: ${e.message}); sigo sem reforço.")
            return seg
        }
        // Refazer o som precisa ser mais rápido que tocá-lo. Se o celular não der conta (bateria fraca, economia
        // de energia), a TV fica sem dados e derruba a conexão: então desliga e deixa o vídeo seguir normal.
        val frames = inFrames - f0
        if (frames > 0) {
            val audioMs = frames * 1024L * 1000L / srcRate
            val tookMs = (System.nanoTime() - t0) / 1_000_000L
            if (tookMs > audioMs * 8 / 10) {
                if (++slow >= 2) off("o celular não dá conta de refazer o som em tempo real (levou $tookMs ms para $audioMs ms de áudio); desliguei o reforço para o vídeo não travar.")
            } else slow = 0
        }
        return r
    }

    /** Chamar quando o ganho voltou a 1: não perde o estado, só descarta o que sobrou de um quadro cortado. */
    fun pause() { leftover = ByteArray(0) }

    private fun off(why: String) {
        disabled = true
        report("Reforço do som: $why")
        try { codec?.close() } catch (e: Throwable) { }
    }

    private fun rewrite(seg: ByteArray): ByteArray? {
        if (audioPid < 0) {
            val a = TsTools.audioInfo(seg)
            if (a == null) { if (++attempts >= 3) off("não achei o áudio no vídeo."); return null }
            if (a.type != 0x0F) { off("o áudio não é AAC (tipo 0x%02X): só AAC pode ser reforçado.".format(a.type)); return null }
            if (a.pcrPid == a.pid) { off("o relógio do vídeo está no áudio; não mexo."); return null }
            val h = TsTools.adtsInfo(seg, 0, a.pid)
            if (h == null) { if (++attempts >= 3) off("não achei o cabeçalho do áudio AAC."); return null }
            if (h.objectType != 2) { off("áudio AAC especial (HE-AAC): só AAC-LC pode ser reforçado."); return null }
            audioPid = a.pid
            srcRate = h.rate
            codec = newCodec().also { it.open(h.objectType, h.freqIdx, h.channelCfg, gain) }
            report("Reforço do som ligado: áudio ${h.layout} de ${h.rate / 1000} kHz recodificado em estéreo${if (h.channels > 2) " (5.1 → estéreo)" else ""}.")
        }
        val c = codec ?: return null
        val out = ByteArrayOutputStream(seg.size + 8192)
        var pes: ByteArrayOutputStream? = null
        var i = 0
        while (i + 188 <= seg.size) {
            if (seg[i] != 0x47.toByte()) throw IllegalStateException("pedaço fora de alinhamento")
            val pid = ((seg[i + 1].toInt() and 0x1F) shl 8) or (seg[i + 2].toInt() and 0xFF)
            if (pid != audioPid) { out.write(seg, i, 188); i += 188; continue }
            val pusi = (seg[i + 1].toInt() and 0x40) != 0
            val afc = (seg[i + 3].toInt() shr 4) and 3
            var p = i + 4
            if (afc == 3) p += 1 + (seg[p].toInt() and 0xFF)
            if (pusi) { // começa uma nova unidade de áudio: a anterior está completa
                pes?.let { finishPes(it.toByteArray(), c, out) }
                pes = ByteArrayOutputStream()
            }
            if ((afc == 1 || afc == 3) && p < i + 188) pes?.write(seg, p, i + 188 - p)
            i += 188
        }
        pes?.let { finishPes(it.toByteArray(), c, out) }
        writeFrames(c.drain(), c.outRate, out) // o que o codec terminou enquanto isso
        return out.toByteArray()
    }

    private fun finishPes(pes: ByteArray, c: Codec, out: ByteArrayOutputStream) {
        if (pes.size < 9 || pes[0].toInt() != 0 || pes[1].toInt() != 0 || pes[2].toInt() != 1) return
        val hasPts = (pes[7].toInt() and 0x80) != 0
        var pts = -1L
        if (hasPts && pes.size >= 14) {
            pts = ((pes[9].toLong() and 0x0E) shl 29) or ((pes[10].toLong() and 0xFF) shl 22) or
                ((pes[11].toLong() and 0xFE) shl 14) or ((pes[12].toLong() and 0xFF) shl 7) or ((pes[13].toLong() and 0xFE) shr 1)
        }
        val start = 9 + (pes[8].toInt() and 0xFF)
        if (start > pes.size) return
        if (pts >= 0) {
            if (ptsBase < 0) ptsBase = pts
            val expected = ptsBase + inFrames * 1024L * 90000L / srcRate
            if (Math.abs(pts - expected) > 18000) ptsBase += pts - expected // o tempo do vídeo andou: acompanha
        }
        val data = leftover + pes.copyOfRange(start, pes.size)
        val made = ArrayList<ByteArray>()
        var pos = 0
        while (pos + 7 <= data.size) {
            if (data[pos] != 0xFF.toByte() || (data[pos + 1].toInt() and 0xF0) != 0xF0) { pos++; continue }
            val len = ((data[pos + 3].toInt() and 3) shl 11) or ((data[pos + 4].toInt() and 0xFF) shl 3) or ((data[pos + 5].toInt() and 0xFF) shr 5)
            if (len < 7) { pos++; continue }
            if (pos + len > data.size) break // quadro cortado: termina no próximo
            inFrames++
            made.addAll(c.feed(data.copyOfRange(pos, pos + len)))
            pos += len
        }
        leftover = data.copyOfRange(pos, data.size)
        writeFrames(made, c.outRate, out)
    }

    private fun writeFrames(frames: List<ByteArray>, rate: Int, out: ByteArrayOutputStream) {
        if (frames.isEmpty() || ptsBase < 0) return
        var idx = 0
        while (idx < frames.size) {
            val payload = ByteArrayOutputStream()
            val first = outFrames
            while (idx < frames.size && payload.size() + frames[idx].size < 60000) { payload.write(frames[idx]); idx++; outFrames++ }
            val pts = (ptsBase + first * 1024L * 90000L / rate) and 0x1FFFFFFFFL
            packetize(out, pesOf(payload.toByteArray(), pts))
        }
    }

    fun close() { try { codec?.close() } catch (e: Throwable) { } }

    /** Fim do vídeo: manda o que ficou dentro do codec. */
    fun finish(): ByteArray {
        val out = ByteArrayOutputStream()
        val c = codec
        if (c != null && !disabled) {
            try { writeFrames(c.flush(), c.outRate, out) } catch (e: Throwable) { }
            try { c.close() } catch (e: Throwable) { }
        }
        return out.toByteArray()
    }

    private fun pesOf(es: ByteArray, pts: Long): ByteArray {
        val len = 8 + es.size
        val h = byteArrayOf(
            0, 0, 1, 0xC0.toByte(), (len shr 8).toByte(), len.toByte(), 0x80.toByte(), 0x80.toByte(), 5,
            (0x21 or ((pts shr 29) and 0x0E).toInt()).toByte(),
            ((pts shr 22) and 0xFF).toByte(),
            (((pts shr 14) and 0xFE) or 1).toByte(),
            ((pts shr 7) and 0xFF).toByte(),
            (((pts shl 1) and 0xFE) or 1).toByte()
        )
        return h + es
    }

    private fun packetize(out: ByteArrayOutputStream, pes: ByteArray) {
        var off = 0
        var first = true
        while (off < pes.size) {
            val p = ByteArray(188) { 0xFF.toByte() }
            p[0] = 0x47
            p[1] = ((if (first) 0x40 else 0) or (audioPid shr 8)).toByte()
            p[2] = audioPid.toByte()
            val remaining = pes.size - off
            val payloadLen = if (remaining >= 184) 184 else remaining
            val af = 184 - payloadLen
            if (af > 0) { p[4] = (af - 1).toByte(); if (af > 1) p[5] = 0 }
            System.arraycopy(pes, off, p, 4 + af, payloadLen)
            p[3] = ((if (af > 0) 0x30 else 0x10) or (ccAudio and 0x0F)).toByte()
            ccAudio = (ccAudio + 1) and 0x0F
            out.write(p)
            off += payloadLen
            first = false
        }
    }
}
