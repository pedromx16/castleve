package com.castleve

/**
 * Ajusta o volume de áudio PCM (16 bits, entrelaçado, little-endian) sem estourar:
 *  - ganho manual (reforço), ou
 *  - nivelador automático: sobe sozinho o que está baixo (voz), deixa em paz o que já está alto e segura os picos.
 * Sempre passa por um limitador suave, então o reforço não vira chiado/distorção seca.
 */
class AudioLeveler(private val channels: Int, private val rate: Int) {
    private var gain = 1f

    companion object {
        const val TARGET_RMS = 0.10f   // nível alvo da voz (~ -20 dBFS)
        const val SILENCE_RMS = 0.002f // abaixo disso (~ -54 dBFS) não sobe o ganho (evita aumentar chiado)
        const val UP_DB_PER_S = 3f     // sobe devagar
        const val DOWN_DB_PER_S = 40f  // desce rápido quando fica alto
        const val SAFE_PEAK = 0.95f

        /** Suaviza os picos acima de 80% do máximo em vez de cortá-los. */
        fun shape(x: Float): Float {
            val a = Math.abs(x)
            val y = if (a <= 0.8f) a else 0.8f + 0.2f * Math.tanh(((a - 0.8f) / 0.2f).toDouble()).toFloat()
            return Math.copySign(y, x)
        }
    }

    /** Ganho que está sendo usado agora (para testes e para mostrar). */
    val currentGain: Float get() = gain

    /**
     * Processa [len] bytes de [pcm], no lugar.
     * [trim]: ganho fixo (volume/reforço manual). [auto]: liga o nivelador. [cap]: ganho máximo do nivelador.
     */
    fun process(pcm: ByteArray, len: Int, trim: Float, auto: Boolean, cap: Float) {
        val frames = len / 2 / channels
        if (frames <= 0) return
        val total = frames * channels
        // 1) mede
        var sumSq = 0.0
        var peak = 0f
        for (i in 0 until total) {
            val v = sample(pcm, i) / 32768f
            sumSq += v * v
            val a = Math.abs(v)
            if (a > peak) peak = a
        }
        val rms = Math.sqrt(sumSq / total).toFloat()
        val dt = frames.toFloat() / rate
        // 2) escolhe o ganho do bloco
        var target = 1f
        var fast = false // true = precisa baixar JÁ (pico no bloco): não espera a descida suave
        if (auto) {
            var want = if (rms < SILENCE_RMS) gain else (TARGET_RMS / rms).coerceIn(1f, cap)
            if (want > gain) want = minOf(want, gain * Math.pow(10.0, (UP_DB_PER_S * dt / 20f).toDouble()).toFloat())
            if (want < gain) want = maxOf(want, gain / Math.pow(10.0, (DOWN_DB_PER_S * dt / 20f).toDouble()).toFloat())
            target = want
            // Segura os picos: o ganho nunca deixa este bloco passar de SAFE_PEAK, e isso não espera a descida suave.
            if (peak > 0f) {
                val protect = SAFE_PEAK / (peak * trim.coerceAtLeast(0.01f))
                if (protect < target) { target = protect; fast = true }
            }
            target = target.coerceAtLeast(0.05f)
        }
        // 3) aplica com rampa (sem "degrau" no meio do bloco) e limitador suave
        val g0 = gain * trim
        val g1 = target * trim
        val ramp = if (fast) minOf(64, frames) else frames
        for (f in 0 until frames) {
            val g = if (f < ramp) g0 + (g1 - g0) * (f + 1) / ramp else g1
            for (c in 0 until channels) {
                val i = f * channels + c
                val v = shape(sample(pcm, i) / 32768f * g)
                put(pcm, i, (v * 32767f).toInt())
            }
        }
        gain = target
    }

    private fun sample(b: ByteArray, i: Int): Int = ((b[2 * i + 1].toInt() shl 8) or (b[2 * i].toInt() and 0xFF)).toShort().toInt()

    private fun put(b: ByteArray, i: Int, v: Int) {
        val s = v.coerceIn(-32768, 32767)
        b[2 * i] = s.toByte()
        b[2 * i + 1] = (s shr 8).toByte()
    }
}
