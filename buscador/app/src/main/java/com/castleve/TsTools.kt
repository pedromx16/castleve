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

    /** "vídeo H.264 + áudio AAC", lido das tabelas PAT/PMT do pedaço. Avisa se for algo que TV antiga não toca. */
    fun describe(d: ByteArray, from: Int = 0): String {
        var pmtPid = -1
        val types = ArrayList<Int>()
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
                        val info = ((d[s + 10].toInt() and 0x0F) shl 8) or (d[s + 11].toInt() and 0xFF)
                        var q = s + 12 + info
                        val end = minOf(s + 3 + len - 4, i + 188)
                        while (q + 5 <= end) {
                            types.add(d[q].toInt() and 0xFF)
                            val es = ((d[q + 3].toInt() and 0x0F) shl 8) or (d[q + 4].toInt() and 0xFF)
                            q += 5 + es
                        }
                        break
                    }
                }
            }
            i += 188
        }
        if (types.isEmpty()) return "MPEG-TS (não consegui ler os códecs)"
        val video = types.filter { it == 0x1B || it == 0x24 || it == 0x02 }
        val audio = types.filter { it == 0x0F || it == 0x11 || it == 0x03 || it == 0x04 || it == 0x81 || it == 0x87 }
        val sb = StringBuilder("MPEG-TS")
        sb.append(": vídeo ").append(if (video.isEmpty()) "?" else video.joinToString("+") { name(it) })
        sb.append(", áudio ").append(if (audio.isEmpty()) "?" else audio.joinToString("+") { name(it) })
        if (video.contains(0x24)) sb.append(" ⚠ TV antiga não toca HEVC")
        if (audio.any { it == 0x81 || it == 0x87 }) sb.append(" ⚠ confira se a TV toca AC-3")
        return sb.toString()
    }
}
