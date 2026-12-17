package com.castleve

/** Ferramentas para olhar dentro de pedaços MPEG-TS (HLS) e explicar por que um deles não serve. */
object TsTools {
    /**
     * Onde o MPEG-TS de verdade começa (três sincronias 0x47 a cada 188 bytes).
     * 0 = já está certo; maior que 0 = há lixo na frente (ex.: falso cabeçalho de imagem) que deve ser cortado;
     * -1 = não é MPEG-TS.
     */
    fun alignedFrom(d: ByteArray): Int {
        if (d.size < 188 * 2 + 1) return if (d.isNotEmpty() && d[0] == 0x47.toByte()) 0 else -1
        val limit = minOf(d.size - 188 * 2 - 1, 8192)
        for (i in 0..limit) {
            if (d[i] == 0x47.toByte() && d[i + 188] == 0x47.toByte() && d[i + 376] == 0x47.toByte()) return i
        }
        return -1
    }

    /** O que o conteúdo parece ser (para a mensagem de erro). */
    fun looksLike(d: ByteArray): String {
        if (d.isEmpty()) return "um arquivo vazio"
        val first = d.firstOrNull { it.toInt() !in intArrayOf(0x20, 0x0A, 0x0D, 0x09) }?.toInt()?.and(0xFF) ?: 0
        if (first == '<'.code) return "uma página HTML (o site bloqueou o celular, ou o link expirou)"
        if (first == '{'.code) return "um texto de erro do site (JSON)"
        if (d.size >= 8) {
            val tag = String(d, 4, 4, Charsets.ISO_8859_1)
            if (tag == "ftyp" || tag == "styp" || tag == "moof") return "vídeo fMP4 (só dá para converter no PC)"
        }
        if (d.size >= 4 && d[0] == 0x89.toByte() && d[1] == 'P'.code.toByte()) return "uma imagem PNG sem vídeo dentro"
        if (d.size >= 3 && d[0] == 0xFF.toByte() && d[1] == 0xD8.toByte()) return "uma imagem JPEG sem vídeo dentro"
        if (d.size >= 4 && String(d, 0, 4, Charsets.ISO_8859_1) == "GIF8") return "uma imagem GIF sem vídeo dentro"
        return "dados desconhecidos (começam com " + d.take(8).joinToString(" ") { "%02x".format(it) } + ")"
    }

    private fun name(t: Int) = when (t) {
        0x1B -> "H.264"
        0x24 -> "HEVC (H.265)"
        0x02 -> "MPEG-2"
        0x0F -> "AAC"
        0x11 -> "AAC (LATM)"
        0x03, 0x04 -> "MP3"
        0x81 -> "AC-3"
        0x87 -> "E-AC-3"
        else -> "tipo 0x%02X".format(t)
    }

    class Es(val type: Int, val pid: Int)
    class Pmt(val pcrPid: Int, val streams: List<Es>)
    class AudioInfo(val pid: Int, val type: Int, val pcrPid: Int)
    /** Dados do primeiro quadro AAC (cabeçalho ADTS). [channelCfg] é a configuração (6 = 5.1, 7 = 7.1). */
    class AdtsInfo(val objectType: Int, val freqIdx: Int, val channelCfg: Int) {
        val rate: Int get() = RATES.getOrElse(freqIdx) { 48000 }
        val channels: Int get() = intArrayOf(0, 1, 2, 3, 4, 5, 6, 8).getOrElse(channelCfg) { 2 }
        val layout: String get() = when (channelCfg) {
            1 -> "mono"; 2 -> "estéreo"; 6 -> "5.1"; 7 -> "7.1"; else -> "$channels canais"
        }
    }

    val RATES = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)

    /** Lê as tabelas PAT/PMT do pedaço: PID do relógio (PCR) e a lista de fluxos (tipo + PID). */
    fun readPmt(d: ByteArray, from: Int = 0): Pmt? {
        var pmtPid = -1
        var i = from
        var packets = 0
        while (i + 188 <= d.size && packets < 600) {
            packets++
            if (d[i] != 0x47.toByte()) { i += 188; continue }
            val pusi = (d[i + 1].toInt() and 0x40) != 0
            val pid = ((d[i + 1].toInt() and 0x1F) shl 8) or (d[i + 2].toInt() and 0xFF)
            val afc = (d[i + 3].toInt() shr 4) and 3
            if (afc == 2 || afc == 0) { i += 188; continue }
            var p = i + 4
            if (afc == 3) p += 1 + (d[p].toInt() and 0xFF)
            if (pusi && p < i + 188) {
                val s = p + 1 + (d[p].toInt() and 0xFF)
                if (s + 12 < i + 188) {
                    val tableId = d[s].toInt() and 0xFF
                    val len = ((d[s + 1].toInt() and 0x0F) shl 8) or (d[s + 2].toInt() and 0xFF)
                    if (pid == 0 && pmtPid < 0 && tableId == 0x00) {
                        var q = s + 8
                        val end = minOf(s + 3 + len - 4, i + 188 - 3)
                        while (q + 4 <= end) {
                            val prog = ((d[q].toInt() and 0xFF) shl 8) or (d[q + 1].toInt() and 0xFF)
                            val ppid = ((d[q + 2].toInt() and 0x1F) shl 8) or (d[q + 3].toInt() and 0xFF)
                            if (prog != 0) { pmtPid = ppid; break }
                            q += 4
                        }
                    } else if (pmtPid >= 0 && pid == pmtPid && tableId == 0x02) {
                        val pcr = ((d[s + 8].toInt() and 0x1F) shl 8) or (d[s + 9].toInt() and 0xFF)
                        val info = ((d[s + 10].toInt() and 0x0F) shl 8) or (d[s + 11].toInt() and 0xFF)
                        var q = s + 12 + info
                        val end = minOf(s + 3 + len - 4, i + 188)
                        val list = ArrayList<Es>()
                        while (q + 5 <= end) {
                            val es = ((d[q + 3].toInt() and 0x0F) shl 8) or (d[q + 4].toInt() and 0xFF)
                            list.add(Es(d[q].toInt() and 0xFF, ((d[q + 1].toInt() and 0x1F) shl 8) or (d[q + 2].toInt() and 0xFF)))
                            q += 5 + es
                        }
                        return Pmt(pcr, list)
                    }
                }
            }
            i += 188
        }
        return null
    }

    private fun isAudio(t: Int) = t == 0x0F || t == 0x11 || t == 0x03 || t == 0x04 || t == 0x81 || t == 0x87
    private fun isVideo(t: Int) = t == 0x1B || t == 0x24 || t == 0x02

    /** O primeiro fluxo de áudio do pedaço (PID e tipo) e o PID do relógio. */
    fun audioInfo(d: ByteArray, from: Int = 0): AudioInfo? {
        val pmt = readPmt(d, from) ?: return null
        val a = pmt.streams.firstOrNull { isAudio(it.type) } ?: return null
        return AudioInfo(a.pid, a.type, pmt.pcrPid)
    }

    /** Lê o cabeçalho ADTS do primeiro quadro AAC do PID de áudio. */
    fun adtsInfo(d: ByteArray, from: Int, audioPid: Int): AdtsInfo? {
        var i = from
        while (i + 188 <= d.size) {
            val pid = ((d[i + 1].toInt() and 0x1F) shl 8) or (d[i + 2].toInt() and 0xFF)
            val afc = (d[i + 3].toInt() shr 4) and 3
            if (d[i] == 0x47.toByte() && pid == audioPid && (d[i + 1].toInt() and 0x40) != 0 && (afc == 1 || afc == 3)) {
                var p = i + 4
                if (afc == 3) p += 1 + (d[p].toInt() and 0xFF)
                if (p + 9 < i + 188 && d[p].toInt() == 0 && d[p + 1].toInt() == 0 && d[p + 2].toInt() == 1) {
                    val st = p + 9 + (d[p + 8].toInt() and 0xFF)
                    if (st + 7 <= i + 188 && d[st] == 0xFF.toByte() && (d[st + 1].toInt() and 0xF0) == 0xF0) {
                        val prof = (d[st + 2].toInt() shr 6) and 3
                        val fr = (d[st + 2].toInt() shr 2) and 0x0F
                        val ch = ((d[st + 2].toInt() and 1) shl 2) or ((d[st + 3].toInt() shr 6) and 3)
                        return AdtsInfo(prof + 1, fr, ch)
                    }
                }
            }
            i += 188
        }
        return null
    }

    /** "vídeo H.264 + áudio AAC (5.1, 48 kHz)", lido dentro do pedaço. Avisa se for algo que TV antiga não toca. */
    fun describe(d: ByteArray, from: Int = 0): String {
        val pmt = readPmt(d, from) ?: return "MPEG-TS (não consegui ler os códecs)"
        val video = pmt.streams.filter { isVideo(it.type) }.map { it.type }
        val audio = pmt.streams.filter { isAudio(it.type) }
        val sb = StringBuilder("MPEG-TS")
        sb.append(": vídeo ").append(if (video.isEmpty()) "?" else video.joinToString("+") { name(it) })
        sb.append(", áudio ").append(if (audio.isEmpty()) "?" else audio.joinToString("+") { name(it.type) })
        val adts = audio.firstOrNull { it.type == 0x0F }?.let { adtsInfo(d, from, it.pid) }
        if (adts != null) sb.append(" (${adts.layout}, ${adts.rate / 1000.0} kHz)".replace(".0 kHz", " kHz"))
        if (video.contains(0x24)) sb.append(" ⚠ TV antiga não toca HEVC")
        if (audio.any { it.type == 0x81 || it.type == 0x87 }) sb.append(" ⚠ confira se a TV toca AC-3")
        if (adts != null && adts.channels > 2) sb.append(" ⚠ áudio multicanal: muita TV toca só os canais da frente e o som sai baixo (use o reforço do som)")
        return sb.toString()
    }
}
