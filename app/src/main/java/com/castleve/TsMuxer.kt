package com.castleve

import java.io.ByteArrayOutputStream

/**
 * Empacota vídeo H.264 (Annex B) em MPEG-TS, só com vídeo (PID 0x100).
 * Cada chamada de muxVideo devolve os pacotes de 188 bytes de UM quadro.
 */
class TsMuxer {
    private var ccVideo = 0
    private var ccPat = 0
    private var ccPmt = 0
    private var t0 = -1L
    private val out = ByteArrayOutputStream(64 * 1024)

    // PAT: programa 1 -> PMT no PID 0x1000
    private val pat = withCrc(
        byteArrayOf(
            0x00, 0xB0.toByte(), 0x0D, 0x00, 0x01, 0xC1.toByte(), 0x00, 0x00,
            0x00, 0x01, 0xF0.toByte(), 0x00
        )
    )

    // PMT: PCR e vídeo H.264 (tipo 0x1B) no PID 0x100
    private val pmt = withCrc(
        byteArrayOf(
            0x02, 0xB0.toByte(), 0x12, 0x00, 0x01, 0xC1.toByte(), 0x00, 0x00,
            0xE1.toByte(), 0x00, 0xF0.toByte(), 0x00,
            0x1B, 0xE1.toByte(), 0x00, 0xF0.toByte(), 0x00
        )
    )

    fun muxVideo(au: ByteArray, config: ByteArray?, ptsUs: Long, key: Boolean): ByteArray {
        out.reset()
        if (t0 < 0) t0 = ptsUs
        // 90 kHz, com folga de 1 s para o PCR nunca ficar negativo
        val pts = ((ptsUs - t0) * 9 / 100 + 90000) and 0x1FFFFFFFFL
        if (key) {
            psi(0, pat, true)
            psi(0x1000, pmt, false)
        }
        val es = ByteArrayOutputStream(au.size + 64)
        es.write(byteArrayOf(0, 0, 0, 1, 0x09, 0xF0.toByte())) // delimitador de quadro (AUD)
        if (key && config != null) es.write(config)            // SPS + PPS antes de cada IDR
        es.write(au)
        packetize(0x100, pes(es.toByteArray(), pts), (pts - 45000) and 0x1FFFFFFFFL, key)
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

    private fun pes(es: ByteArray, pts: Long): ByteArray {
        val h = byteArrayOf(
            0, 0, 1, 0xE0.toByte(), 0, 0, 0x80.toByte(), 0x80.toByte(), 5,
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
        while (off < pes.size) {
            val p = ByteArray(188) { 0xFF.toByte() }
            p[0] = 0x47
            p[1] = ((if (first) 0x40 else 0) or (pid shr 8)).toByte()
            p[2] = pid.toByte()
            val remaining = pes.size - off
            val afMin = if (first) 8 else 0 // 1o pacote leva PCR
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
            p[3] = (afc or (ccVideo++ and 0x0F)).toByte()
            out.write(p)
            off += payloadLen
            first = false
        }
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
