package com.castleve

import android.media.MediaExtractor
import android.media.MediaFormat

/**
 * Olha dentro do arquivo (só o cabeçalho) para saber os codecs, porque o DLNA da TV só informa o
 * "tipo" do arquivo (mp4, mkv...) e não o que há dentro: um mp4 com HEVC ou áudio Opus passa na
 * lista da TV e depois não toca. A Samsung de 2015 (J4300) toca H.264 e áudio AAC/MP3/AC3.
 */
object MediaProbe {
    private val okAudio = setOf("audio/mp4a-latm", "audio/mpeg", "audio/ac3", "audio/raw", "audio/mpeg-L2")

    /** Devolve o motivo (frase pronta) se a TV antiga não toca, ou null se parece tocável ou não deu para ler. */
    fun problem(url: String, headers: Map<String, String>, timeoutMs: Long = 9000): String? {
        val ex = MediaExtractor()
        var video: String? = null
        var audio: String? = null
        var h = 0
        var read = false
        val t = Thread {
            try {
                ex.setDataSource(url, headers)
                for (i in 0 until ex.trackCount) {
                    val f = ex.getTrackFormat(i)
                    val m = f.getString(MediaFormat.KEY_MIME) ?: continue
                    if (m.startsWith("video/") && video == null) {
                        video = m
                        h = if (f.containsKey(MediaFormat.KEY_HEIGHT)) f.getInteger(MediaFormat.KEY_HEIGHT) else 0
                    } else if (m.startsWith("audio/") && audio == null) audio = m
                }
                read = true
            } catch (e: Exception) {
                // não conseguiu abrir: deixa a TV tentar
            }
        }
        t.isDaemon = true
        t.start()
        t.join(timeoutMs)
        try { ex.release() } catch (e: Exception) { }
        if (!read) return null
        val v = video
        val a = audio
        return when {
            v != null && v != "video/avc" -> "O vídeo usa ${name(v)}, que a sua TV não toca (ela toca H.264)."
            v != null && h > 1080 -> "O vídeo tem ${h}p, mais do que a sua TV decodifica (até 1080p)."
            a != null && a !in okAudio -> "O áudio é ${name(a)}, que a sua TV não toca (ela toca AAC, MP3 e AC3)."
            else -> null
        }
    }

    private fun name(m: String) = when (m) {
        "video/hevc" -> "HEVC (H.265)"
        "video/x-vnd.on2.vp9" -> "VP9"
        "video/x-vnd.on2.vp8" -> "VP8"
        "video/av01" -> "AV1"
        "audio/opus" -> "áudio Opus"
        "audio/vorbis" -> "áudio Vorbis"
        "audio/eac3" -> "E-AC3"
        "audio/flac" -> "FLAC"
        else -> m.substringAfter('/')
    }
}
