package com.castleve

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Decodifica o AAC do vídeo, aplica o ganho (com limitador suave, para não estourar) e recodifica em AAC estéreo.
 * 5.1 vira estéreo, então a TV toca todos os canais (a voz fica no centro do 5.1, que muita TV simplesmente descarta).
 */
class AacBoostCodec(private val auto: () -> Boolean = { false }) : TsAudioBoost.Codec {
    private var dec: MediaCodec? = null
    private var enc: MediaCodec? = null
    private var gain: () -> Float = { 1f }
    private val decInfo = MediaCodec.BufferInfo()
    private val encInfo = MediaCodec.BufferInfo()
    private var srcChannels = 2
    private var pcmRate = 48000
    private var pcmChannels = 2
    private var encPtsUs = 0L
    private var inPtsUs = 0L
    private var leveler: AudioLeveler? = null
    private var levRate = 0
    override var outRate = 48000
        private set

    override fun open(objectType: Int, freqIdx: Int, channelCfg: Int, gain: () -> Float) {
        this.gain = gain
        srcChannels = intArrayOf(0, 1, 2, 3, 4, 5, 6, 8).getOrElse(channelCfg) { 2 }
        pcmRate = TsTools.RATES.getOrElse(freqIdx) { 48000 }
        pcmChannels = srcChannels
        outRate = pcmRate
        val f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, pcmRate, srcChannels)
        val asc = (objectType shl 11) or (freqIdx shl 7) or (channelCfg shl 3) // AudioSpecificConfig de 2 bytes
        f.setByteBuffer("csd-0", ByteBuffer.wrap(byteArrayOf((asc shr 8).toByte(), asc.toByte())))
        f.setInteger("aac-max-output-channel_count", 2) // o decodificador já junta o 5.1 em estéreo, se souber
        val d = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        d.configure(f, null, null, 0)
        d.start()
        dec = d
    }

    private fun startEncoder() {
        if (enc != null) return
        outRate = pcmRate
        val f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, pcmRate, if (pcmChannels == 1) 1 else 2)
        f.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        f.setInteger(MediaFormat.KEY_BIT_RATE, if (pcmChannels == 1) 96_000 else 160_000)
        f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        val e = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        e.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        e.start()
        enc = e
    }

    override fun feed(adts: ByteArray): List<ByteArray> {
        val d = dec ?: return emptyList()
        val hdr = if ((adts[1].toInt() and 1) == 1) 7 else 9
        val raw = adts.copyOfRange(hdr, adts.size)
        val res = ArrayList<ByteArray>()
        var tries = 0
        while (true) {
            val ii = d.dequeueInputBuffer(5_000)
            if (ii >= 0) {
                val b = d.getInputBuffer(ii)!!
                b.clear()
                b.put(raw)
                d.queueInputBuffer(ii, 0, raw.size, inPtsUs, 0)
                inPtsUs += 1024L * 1_000_000L / pcmRate
                break
            }
            drainDecoder(res, 2_000)
            if (++tries > 300) throw IllegalStateException("o decodificador de áudio travou")
        }
        drainDecoder(res, 0) // sem esperar: o que ficar pronto depois sai no próximo quadro ou no drain()
        return res
    }

    override fun drain(): List<ByteArray> {
        val res = ArrayList<ByteArray>()
        drainDecoder(res, 20_000)
        drainEncoder(res, 20_000)
        return res
    }

    private fun drainDecoder(res: MutableList<ByteArray>, waitUs: Long) {
        val d = dec ?: return
        var wait = waitUs
        while (true) {
            val oi = d.dequeueOutputBuffer(decInfo, wait)
            wait = 0L
            if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val of = d.outputFormat
                pcmRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                pcmChannels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            } else if (oi >= 0) {
                val buf = d.getOutputBuffer(oi)
                if (buf != null && decInfo.size > 0) {
                    val pcm = ByteArray(decInfo.size)
                    buf.position(decInfo.offset)
                    buf.limit(decInfo.offset + decInfo.size)
                    buf.get(pcm)
                    d.releaseOutputBuffer(oi, false)
                    encodePcm(pcm, res)
                } else {
                    d.releaseOutputBuffer(oi, false)
                }
            } else {
                return
            }
        }
    }

    private fun encodePcm(pcm: ByteArray, res: MutableList<ByteArray>) {
        startEncoder()
        val e = enc ?: return
        val inCh = pcmChannels
        val frames = pcm.size / 2 / inCh
        val src = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val outCh = if (inCh == 1) 1 else 2
        val out = ByteBuffer.allocate(frames * outCh * 2).order(ByteOrder.LITTLE_ENDIAN)
        val s = FloatArray(inCh)
        fun put(x: Float) = out.putShort((x * 32767f).toInt().coerceIn(-32767, 32767).toShort())
        for (n in 0 until frames) {
            for (c in 0 until inCh) s[c] = src.get(n * inCh + c) / 32768f
            if (inCh <= 2) {
                for (c in 0 until inCh) put(s[c])
            } else if (inCh >= 6) {
                // 5.1 (L R C LFE Ls Rs) -> estéreo: voz do centro e canais de trás entram com -3 dB
                val k = 0.707f
                val norm = 1f / (1f + k + k)
                put((s[0] + k * s[2] + k * s[4]) * norm)
                put((s[1] + k * s[2] + k * s[5]) * norm)
            } else {
                put(s[0]); put(s[1])
            }
        }
        val bytes = out.array()
        // Volume: reforço manual, ou nivelador automático. 5.1 ganha um reforço fixo (a voz fica no canal central).
        val boost = gain().coerceAtLeast(1f)
        val a = auto()
        val lv = leveler?.takeIf { levRate == pcmRate } ?: AudioLeveler(outCh, pcmRate).also { leveler = it; levRate = pcmRate }
        val makeup = if (srcChannels > 2) 1.6f else 1f
        lv.process(bytes, bytes.size, if (a) makeup else boost * makeup, a, 4f * boost)
        var off = 0
        var tries = 0
        while (off < bytes.size) {
            val ii = e.dequeueInputBuffer(5_000)
            if (ii < 0) {
                drainEncoder(res, 2_000)
                if (++tries > 300) throw IllegalStateException("o codificador de áudio travou")
                continue
            }
            val b = e.getInputBuffer(ii)!!
            b.clear()
            val n = minOf(b.remaining(), bytes.size - off)
            b.put(bytes, off, n)
            e.queueInputBuffer(ii, 0, n, encPtsUs, 0)
            encPtsUs += (n / 2 / outCh).toLong() * 1_000_000L / pcmRate
            off += n
        }
        drainEncoder(res, 0)
    }

    private fun drainEncoder(res: MutableList<ByteArray>, waitUs: Long) {
        val e = enc ?: return
        var wait = waitUs
        while (true) {
            val oi = e.dequeueOutputBuffer(encInfo, wait)
            wait = 0L
            if (oi >= 0) {
                val b = e.getOutputBuffer(oi)
                if (b != null && encInfo.size > 0 && (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    val raw = ByteArray(encInfo.size)
                    b.position(encInfo.offset)
                    b.limit(encInfo.offset + encInfo.size)
                    b.get(raw)
                    res.add(withAdts(raw))
                }
                e.releaseOutputBuffer(oi, false)
            } else if (oi != MediaCodec.INFO_OUTPUT_FORMAT_CHANGED && oi != MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) {
                return
            }
        }
    }

    /** Cabeçalho ADTS de 7 bytes para um quadro do codificador (AAC-LC). */
    private fun withAdts(raw: ByteArray): ByteArray {
        val len = raw.size + 7
        val fr = TsTools.RATES.indexOf(outRate).let { if (it < 0) 3 else it }
        val ch = if (pcmChannels == 1) 1 else 2
        val h = ByteArray(7)
        h[0] = 0xFF.toByte()
        h[1] = 0xF1.toByte()
        h[2] = ((1 shl 6) or (fr shl 2) or (ch shr 2)).toByte()
        h[3] = (((ch and 3) shl 6) or (len shr 11)).toByte()
        h[4] = ((len shr 3) and 0xFF).toByte()
        h[5] = (((len and 7) shl 5) or 0x1F).toByte()
        h[6] = 0xFC.toByte()
        return h + raw
    }

    override fun flush(): List<ByteArray> {
        val res = ArrayList<ByteArray>()
        try {
            dec?.let { d ->
                val ii = d.dequeueInputBuffer(20_000)
                if (ii >= 0) d.queueInputBuffer(ii, 0, 0, inPtsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                var tries = 0
                while (tries++ < 50) { // espera o fim do fluxo sair do decodificador
                    drainDecoder(res, 20_000)
                }
            }
            enc?.let { e ->
                val ii = e.dequeueInputBuffer(20_000)
                if (ii >= 0) e.queueInputBuffer(ii, 0, 0, encPtsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                var tries = 0
                while (tries++ < 50) drainEncoder(res, 20_000)
            }
        } catch (e: Exception) { }
        return res
    }

    override fun close() {
        try { dec?.stop() } catch (e: Exception) { }
        try { dec?.release() } catch (e: Exception) { }
        try { enc?.stop() } catch (e: Exception) { }
        try { enc?.release() } catch (e: Exception) { }
        dec = null
        enc = null
    }
}
