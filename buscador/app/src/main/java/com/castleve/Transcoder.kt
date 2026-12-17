package com.castleve

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.view.Surface
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Converte um arquivo (webm/VP9, mkv, HEVC...) para H.264 + AAC em MPEG-TS usando os codificadores do
 * próprio celular, e escreve o resultado em [out] (o socket da TV). Sem biblioteca extra.
 *
 *  arquivo -> MediaExtractor -> decodificador de vídeo -> (Surface) -> codificador H.264 -> TsMuxer
 *                            -> decodificador de áudio -> PCM estéreo -> codificador AAC -> TsMuxer
 *
 * A TV puxa o ritmo: quando o buffer dela enche, a escrita no socket trava e a conversão espera.
 * Limites: não gira vídeo gravado em pé, não reduz a resolução, e só decodifica o que o celular decodifica.
 */
class Transcoder(
    private val url: String,
    private val headers: Map<String, String>,
    private val out: OutputStream,
    private val alive: () -> Boolean,
    private val report: (String) -> Unit,
) {
    private val ex = MediaExtractor()
    private var vdec: MediaCodec? = null
    private var venc: MediaCodec? = null
    private var adec: MediaCodec? = null
    private var aenc: MediaCodec? = null
    private var surface: Surface? = null
    private lateinit var mux: TsMuxer

    private val vOutInfo = MediaCodec.BufferInfo()
    private val aOutInfo = MediaCodec.BufferInfo()
    private var vencEos = false
    private var aencEos = false
    private var adecEos = false
    private var aencFailed = false
    private var config: ByteArray? = null

    private var outRate = 48000
    private var outCh = 2
    private var aSamples = 0L
    private var aStartUs = -1L
    private var lastPts = 0L
    private var lastReport = 0L

    private val rates = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000)

    fun run() {
        try {
            pipeline()
        } finally {
            release()
        }
    }

    private fun pipeline() {
        ex.setDataSource(url, headers)
        var vIdx = -1
        var aIdx = -1
        for (i in 0 until ex.trackCount) {
            val mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("video/") && vIdx < 0) vIdx = i
            else if (mime.startsWith("audio/") && aIdx < 0) aIdx = i
        }
        if (vIdx < 0) throw Exception("Este arquivo não tem vídeo.")

        val vf = ex.getTrackFormat(vIdx)
        val vmime = vf.getString(MediaFormat.KEY_MIME)!!
        val w = vf.getInteger(MediaFormat.KEY_WIDTH) and 1.inv()
        val h = vf.getInteger(MediaFormat.KEY_HEIGHT) and 1.inv()
        val fps = frameRate(vf)
        val bitrate = (w.toLong() * h * fps * 0.07).toInt().coerceIn(1_200_000, 5_000_000)

        // ----- áudio (se o celular não decodifica, segue sem som e avisa) -----
        var hasAudio = false
        if (aIdx >= 0) {
            val af = ex.getTrackFormat(aIdx)
            val amime = af.getString(MediaFormat.KEY_MIME) ?: ""
            try {
                val d = MediaCodec.createDecoderByType(amime)
                d.configure(af, null, null, 0)
                d.start()
                adec = d
                hasAudio = true
                outRate = intOr(af, MediaFormat.KEY_SAMPLE_RATE, 48000)
                outCh = intOr(af, MediaFormat.KEY_CHANNEL_COUNT, 2)
            } catch (e: Exception) {
                report("O celular não decodifica o áudio ($amime); vai sem som.")
                aIdx = -1
            }
        }
        adecEos = !hasAudio

        // ----- vídeo -----
        val ef = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
        }
        val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        enc.configure(ef, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surf = enc.createInputSurface()
        enc.start()
        venc = enc
        surface = surf

        val dec = try {
            MediaCodec.createDecoderByType(vmime).also {
                it.configure(vf, surf, null, 0)
                it.start()
            }
        } catch (e: Exception) {
            throw Exception("O celular não decodifica este vídeo ($vmime).")
        }
        vdec = dec

        ex.selectTrack(vIdx)
        if (hasAudio) ex.selectTrack(aIdx)
        mux = TsMuxer(hasVideo = true, hasAudio = hasAudio, startUs = -1L)

        var vEosSent = false
        var aEosSent = !hasAudio
        var vdecEos = false
        val vi = MediaCodec.BufferInfo()
        report("Convertendo no celular: ${w}x$h $vmime -> H.264")

        while (alive()) {
            var moved = false

            // 1) entrega o próximo pedaço do arquivo ao decodificador certo
            if (!(vEosSent && aEosSent)) {
                val ti = ex.sampleTrackIndex
                if (ti < 0) {
                    if (!vEosSent) vEosSent = sendEos(dec)
                    if (!aEosSent) aEosSent = sendEos(adec!!)
                    moved = true
                } else {
                    val d = if (ti == vIdx) dec else if (ti == aIdx) adec else null
                    if (d == null) {
                        ex.advance()
                        moved = true
                    } else {
                        val ii = d.dequeueInputBuffer(0)
                        if (ii >= 0) {
                            val buf = d.getInputBuffer(ii)!!
                            val n = ex.readSampleData(buf, 0)
                            if (n < 0) {
                                d.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                if (d === dec) vEosSent = true else aEosSent = true
                            } else {
                                d.queueInputBuffer(ii, 0, n, ex.sampleTime, 0)
                                ex.advance()
                            }
                            moved = true
                        }
                    }
                }
            }

            // 2) imagem decodificada vai direto para a entrada do codificador (Surface)
            if (!vdecEos) {
                val oi = dec.dequeueOutputBuffer(vi, 0)
                if (oi >= 0) {
                    val eos = vi.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    dec.releaseOutputBuffer(oi, vi.size > 0)
                    if (eos) {
                        enc.signalEndOfInputStream()
                        vdecEos = true
                    }
                    moved = true
                }
            }

            // 3) imagem codificada -> TS -> TV
            moved = drainVideo(enc) || moved

            // 4) som
            if (hasAudio) moved = pumpAudio() || moved

            val now = System.currentTimeMillis()
            if (now - lastReport > 4000) {
                lastReport = now
                report("Convertendo no celular: ${lastPts / 1_000_000L} s enviados")
            }

            if (vencEos && (!hasAudio || aencEos || (adecEos && aenc == null))) break
            if (!moved) Thread.sleep(4)
        }
    }

    // ---------- vídeo ----------
    private fun drainVideo(enc: MediaCodec): Boolean {
        var moved = false
        while (!vencEos) {
            val oi = enc.dequeueOutputBuffer(vOutInfo, 0)
            if (oi < 0) break
            moved = true
            val b = enc.getOutputBuffer(oi)
            if (b != null && vOutInfo.size > 0) {
                val bytes = ByteArray(vOutInfo.size)
                b.position(vOutInfo.offset)
                b.limit(vOutInfo.offset + vOutInfo.size)
                b.get(bytes)
                if (vOutInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                    config = bytes // SPS + PPS
                } else {
                    val key = vOutInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                    out.write(mux.muxVideo(bytes, config, vOutInfo.presentationTimeUs, key))
                    lastPts = vOutInfo.presentationTimeUs
                }
            }
            if (vOutInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) vencEos = true
            enc.releaseOutputBuffer(oi, false)
        }
        return moved
    }

    // ---------- áudio ----------
    private fun pumpAudio(): Boolean {
        val d = adec ?: return false
        var moved = false
        if (!adecEos) {
            val oi = d.dequeueOutputBuffer(aOutInfo, 0)
            if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                readOutFormat(d.outputFormat)
                ensureAudioEncoder()
                moved = true
            } else if (oi >= 0) {
                if (aenc == null) ensureAudioEncoder()
                val eos = aOutInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                val e = aenc
                if (aOutInfo.size > 0 && e != null) {
                    val b = d.getOutputBuffer(oi)!!
                    val raw = ByteArray(aOutInfo.size)
                    b.position(aOutInfo.offset)
                    b.limit(aOutInfo.offset + aOutInfo.size)
                    b.get(raw)
                    if (aStartUs < 0) aStartUs = aOutInfo.presentationTimeUs
                    feedAudio(e, leveled(toStereo(raw)))
                }
                d.releaseOutputBuffer(oi, false)
                if (eos) {
                    adecEos = true
                    finishAudio()
                }
                moved = true
            }
        }
        return drainAudio() || moved
    }

    private fun readOutFormat(f: MediaFormat) {
        outRate = intOr(f, MediaFormat.KEY_SAMPLE_RATE, outRate)
        outCh = intOr(f, MediaFormat.KEY_CHANNEL_COUNT, outCh)
    }

    /** O codificador AAC só nasce depois que o decodificador diz a taxa real (HE-AAC muda a taxa). */
    private fun ensureAudioEncoder() {
        if (aenc != null || aencFailed) return
        try {
            val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, outRate, 2).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }
            val e = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            e.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            e.start()
            aenc = e
        } catch (e: Exception) {
            aencFailed = true
            report("Não consegui codificar o áudio no celular; vai sem som.")
        }
    }

    /** Qualquer quantidade de canais vira estéreo de 16 bits. */
    private var lev: AudioLeveler? = null
    private var levRate = 0

    /** Reforço do som / nivelador automático (o mesmo do repasse HLS e do espelhamento). */
    private fun leveled(pcm: ByteArray): ByteArray {
        val boost = Bus.boost.coerceAtLeast(1f)
        val auto = Bus.auto
        if (boost <= 1.05f && !auto) return pcm
        val l = lev?.takeIf { levRate == outRate } ?: AudioLeveler(2, outRate).also { lev = it; levRate = outRate }
        l.process(pcm, pcm.size, if (auto) 1f else boost, auto, 4f * boost)
        return pcm
    }

    private fun toStereo(raw: ByteArray): ByteArray {
        if (outCh == 2) return raw
        val src = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val frames = src.limit() / outCh
        val o = ByteArray(frames * 4)
        val dst = ByteBuffer.wrap(o).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        for (f in 0 until frames) {
            val b = f * outCh
            var l: Int
            var r: Int
            when {
                outCh == 1 -> { l = src.get(b).toInt(); r = l }
                outCh >= 6 -> {
                    // ordem do Android: FL FR FC LFE BL BR
                    val fl = src.get(b).toInt(); val fr = src.get(b + 1).toInt(); val c = src.get(b + 2).toInt()
                    val bl = src.get(b + 4).toInt(); val br = src.get(b + 5).toInt()
                    l = ((fl + 0.707 * c + 0.707 * bl) * 0.6).toInt()
                    r = ((fr + 0.707 * c + 0.707 * br) * 0.6).toInt()
                }
                else -> { l = src.get(b).toInt(); r = src.get(b + 1).toInt() }
            }
            dst.put(f * 2, l.coerceIn(-32768, 32767).toShort())
            dst.put(f * 2 + 1, r.coerceIn(-32768, 32767).toShort())
        }
        return o
    }

    private fun feedAudio(e: MediaCodec, pcm: ByteArray) {
        var off = 0
        while (off < pcm.size && alive()) {
            val ii = e.dequeueInputBuffer(0)
            if (ii < 0) {
                drainAudio()
                Thread.sleep(2)
                continue
            }
            val b = e.getInputBuffer(ii)!!
            b.clear()
            val n = minOf(b.capacity() and 3.inv(), pcm.size - off)
            if (n <= 0) break
            b.put(pcm, off, n)
            val pts = aStartUs + aSamples * 1_000_000L / outRate
            e.queueInputBuffer(ii, 0, n, pts, 0)
            aSamples += n / 4
            off += n
        }
    }

    private fun finishAudio() {
        val e = aenc ?: return
        while (alive()) {
            val ii = e.dequeueInputBuffer(0)
            if (ii >= 0) {
                val pts = maxOf(aStartUs, 0L) + aSamples * 1_000_000L / outRate
                e.queueInputBuffer(ii, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                return
            }
            drainAudio()
            Thread.sleep(2)
        }
    }

    private fun drainAudio(): Boolean {
        val e = aenc ?: return false
        var moved = false
        while (!aencEos) {
            val oi = e.dequeueOutputBuffer(aOutInfo, 0)
            if (oi < 0) break
            moved = true
            val b = e.getOutputBuffer(oi)
            if (b != null && aOutInfo.size > 0 && aOutInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                val frame = ByteArray(aOutInfo.size + 7)
                adts(frame, aOutInfo.size + 7)
                b.position(aOutInfo.offset)
                b.limit(aOutInfo.offset + aOutInfo.size)
                b.get(frame, 7, aOutInfo.size)
                out.write(mux.muxAudio(frame, aOutInfo.presentationTimeUs))
            }
            if (aOutInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) aencEos = true
            e.releaseOutputBuffer(oi, false)
        }
        return moved
    }

    /** Cabeçalho ADTS de 7 bytes: AAC-LC, taxa real do áudio, estéreo. */
    private fun adts(h: ByteArray, len: Int) {
        val idx = rates.indexOf(outRate).let { if (it < 0) 4 else it }
        h[0] = 0xFF.toByte()
        h[1] = 0xF1.toByte()
        h[2] = (0x40 or (idx shl 2)).toByte()
        h[3] = (0x80 or (len shr 11)).toByte()
        h[4] = ((len shr 3) and 0xFF).toByte()
        h[5] = (((len and 7) shl 5) or 0x1F).toByte()
        h[6] = 0xFC.toByte()
    }

    // ---------- utilidades ----------
    private fun sendEos(d: MediaCodec): Boolean {
        val ii = d.dequeueInputBuffer(0)
        if (ii < 0) return false
        d.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        return true
    }

    private fun intOr(f: MediaFormat, key: String, def: Int): Int =
        try { f.getInteger(key) } catch (e: Exception) { def }

    private fun frameRate(f: MediaFormat): Int {
        val v = try { f.getInteger(MediaFormat.KEY_FRAME_RATE) } catch (e: Exception) {
            try { f.getFloat(MediaFormat.KEY_FRAME_RATE).toInt() } catch (x: Exception) { 30 }
        }
        return v.coerceIn(15, 60)
    }

    private fun release() {
        for (c in listOf(vdec, venc, adec, aenc)) {
            try { c?.stop() } catch (e: Exception) { }
            try { c?.release() } catch (e: Exception) { }
        }
        try { surface?.release() } catch (e: Exception) { }
        try { ex.release() } catch (e: Exception) { }
    }
}
