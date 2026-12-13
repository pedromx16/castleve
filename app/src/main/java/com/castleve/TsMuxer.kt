package com.castleve

import java.io.ByteArrayOutputStream

/**
 * Empacota vídeo H.264 (Annex B) e/ou áudio AAC (ADTS) em MPEG-TS.
 * Vídeo no PID 0x100, áudio no PID 0x101. O PCR vai no vídeo; se não houver vídeo, vai no áudio.
 * Cada chamada devolve os pacotes de 188 bytes de UM quadro (vídeo ou áudio).
 * Pode ser chamado por duas threads (uma de vídeo, outra de áudio): os métodos são sincronizados.
 */
class TsMuxer(private val hasVideo: Boolean = true, private val hasAudio: Boolean = false, startUs: Long = -1L) {
    private val ccPid = HashMap<Int, Int>()
    private var ccPat = 0
    private var ccPmt = 0
    private var t0 = startUs
    private val out = ByteArrayOutputStream(64 * 1024)
    private val pcrPid = if (hasVideo) 0x100 else 0x101

    // PAT: programa 1 -> PMT no PID 0x1000
    private val pat = withCrc(
        byteArrayOf(
            0x00, 0xB0.toByte(), 0x0D, 0x00, 0x01, 0xC1.toByte(), 0x00, 0x00,
            0x00, 0x01, 0xF0.toByte(), 0x00
        )
    )

    // PMT: PCR + vídeo H.264 (0x1B) no PID 0x100 e/ou áudio AAC ADTS (0x0F) no PID 0x101
    private val pmt: ByteArray = run {
        val streams = ArrayList<Byte>()
        fun add(type: Int, pid: Int) {
            streams.add(type.toByte())
            streams.add((0xE0 or (pid shr 8)).toByte())
            streams.add(pid.toByte())
            streams.add(0xF0.toByte()); streams.add(0x00)
        }
        if (hasVideo) add(0x1B, 0x100)
        if (hasAudio) add(0x0F, 0x101)
        val len = 9 + streams.size + 4 // campos fixos + fluxos + CRC
        val head = byteArrayOf(
            0x02, (0xB0 or (len shr 8)).toByte(), len.toByte(), 0x00, 0x01, 0xC1.toByte(), 0x00, 0x00,
            (0xE0 or (pcrPid shr 8)).toByte(), pcrPid.toByte(), 0xF0.toByte(), 0x00
        )
        withCrc(head + streams.toByteArray())
    }

    private fun pts90(ptsUs: Long): Long {
        if (t0 < 0) t0 = ptsUs
        // 90 kHz, com folga de 1 s para o PCR nunca ficar negativo
        return ((ptsUs - t0) * 9 / 100 + 90000) and 0x1FFFFFFFFL
    }

    @Synchronized
    fun muxVideo(au: ByteArray, config: ByteArray?, ptsUs: Long, key: Boolean): ByteArray {
        out.reset()
        val pts = pts90(ptsUs)
        if (key) {
            psi(0, pat, true)
            psi(0x1000, pmt, false)
        }
        val es = ByteArrayOutputStream(au.size + 64)
        es.write(byteArrayOf(0, 0, 0, 1, 0x09, 0xF0.toByte())) // delimitador de quadro (AUD)
        if (key && config != null) es.write(config)            // SPS + PPS antes de cada IDR
        es.write(au)
        packetize(0x100, pes(0xE0, es.toByteArray(), pts, false), (pts - 45000) and 0x1FFFFFFFFL, key)
        return out.toByteArray()
    }

    /** Um quadro AAC já com cabeçalho ADTS. Sem vídeo, repete as tabelas PAT/PMT a cada 20 quadros e leva o PCR. */
    private var audioCount = 0

    @Synchronized
    fun muxAudio(adts: ByteArray, ptsUs: Long): ByteArray {
        out.reset()
        val pts = pts90(ptsUs)
        if (!hasVideo && audioCount++ % 20 == 0) {
            psi(0, pat, true)
            psi(0x1000, pmt, false)
        }
        val pcr = if (hasVideo) -1L else (pts - 9000) and 0x1FFFFFFFFL
        packetize(0x101, pes(0xC0, adts, pts, true), pcr, false)
        return out.toByteArray()
    }

    private fun psi(pid: Int, section: ByteArray, isPat: Boolean) {
        val p = ByteArray(188) { 0xFF.toByte() }
        val cc = if (isPat) (ccPat++ and 0x0F) else (ccPmt++ and 0x0F)
        p[0] = 0x47
        p[1] = (0x40 or (pid shr 8)).toByte()
        p[2] = pid.toByte()
        p[3] = (0x10 or cc).toByte()
        p[4] = 0
        System.arraycopy(section, 0, p, 5, section.size)
        out.write(p)
    }

    private fun pes(streamId: Int, es: ByteArray, pts: Long, withLength: Boolean): ByteArray {
        val len = if (withLength) 8 + es.size else 0 // áudio leva o tamanho; vídeo usa 0 (ilimitado)
        val h = byteArrayOf(
            0, 0, 1, streamId.toByte(), (len shr 8).toByte(), len.toByte(), 0x80.toByte(), 0x80.toByte(), 5,
            (0x21 or ((pts shr 29) and 0x0E).toInt()).toByte(),
            ((pts shr 22) and 0xFF).toByte(),
            (((pts shr 14) and 0xFE) or 1).toByte(),
            ((pts shr 7) and 0xFF).toByte(),
            (((pts shl 1) and 0xFE) or 1).toByte()
        )
        return h + es
    }

    private fun packetize(pid: Int, pes: ByteArray, pcr: Long, rai: Boolean) {
        var off = 0
        var first = true
        var cc = ccPid[pid] ?: 0
        while (off < pes.size) {
            val p = ByteArray(188) { 0xFF.toByte() }
            p[0] = 0x47
            p[1] = ((if (first) 0x40 else 0) or (pid shr 8)).toByte()
            p[2] = pid.toByte()
            val remaining = pes.size - off
            val afMin = if (first && pcr >= 0) 8 else 0 // só o 1o pacote com PCR leva campo de adaptação fixo
            val room = 184 - afMin
            val payloadLen: Int
            val afTotal: Int
            if (remaining >= room) {
                payloadLen = room
                afTotal = afMin
            } else {
                payloadLen = remaining
                afTotal = 184 - remaining // preenche com 0xFF até fechar 188
            }
            if (afTotal > 0) writeAf(p, afTotal, if (first) pcr else -1L, first && rai)
            System.arraycopy(pes, off, p, 4 + afTotal, payloadLen)
            val afc = if (afTotal > 0) 0x30 else 0x10
            p[3] = (afc or (cc++ and 0x0F)).toByte()
            out.write(p)
            off += payloadLen
            first = false
        }
        ccPid[pid] = cc and 0x0F
    }

    private fun writeAf(p: ByteArray, total: Int, pcr: Long, rai: Boolean) {
        p[4] = (total - 1).toByte()
        if (total == 1) return
        p[5] = ((if (rai) 0x40 else 0) or (if (pcr >= 0) 0x10 else 0)).toByte()
        if (pcr >= 0) {
            p[6] = (pcr shr 25).toByte()
            p[7] = (pcr shr 17).toByte()
            p[8] = (pcr shr 9).toByte()
            p[9] = (pcr shr 1).toByte()
            p[10] = (((pcr and 1L) shl 7).toInt() or 0x7E).toByte()
            p[11] = 0
        }
        // o resto do campo já está com 0xFF (enchimento)
    }

    private fun withCrc(b: ByteArray): ByteArray {
        var crc = -1 // 0xFFFFFFFF
        for (x in b) {
            crc = crc xor ((x.toInt() and 0xFF) shl 24)
            repeat(8) { crc = if (crc < 0) (crc shl 1) xor 0x04C11DB7 else crc shl 1 }
        }
        return b + byteArrayOf(
            (crc ushr 24).toByte(), (crc ushr 16).toByte(), (crc ushr 8).toByte(), crc.toByte()
        )
    }
}
