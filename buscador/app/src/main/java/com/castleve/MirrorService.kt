package com.castleve

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Espelha a tela e o som do celular: captura -> H.264 + AAC -> MPEG-TS -> servidor HTTP na porta 8765.
 * Modo "audioOnly": manda só o som do celular (sem vídeo).
 * Depois manda o endereço http://<ip do celular>:8765/live.ts para a TV via DLNA.
 * O celular precisa continuar com este serviço ligado enquanto espelha.
 */
/** Leva mensagens do serviço para a tela do app (quando ela está aberta). */
object Bus {
    /** Ganho do som enviado (0.0 a 1.0), usado quando a TV não deixa mudar o volume por rede. */
    @Volatile var gain = 1.0f
    /** Reforço do som enviado (1.0 a 3.0). Soma com o ganho acima; acima de ~2x pode distorcer. */
    @Volatile var boost = 1.0f

    /** Nivelador automático: sobe sozinho o que está baixo e segura o que está alto. */
    @Volatile var auto = false

    fun loadBoost(ctx: android.content.Context) {
        val p = ctx.getSharedPreferences("castleve_audio", android.content.Context.MODE_PRIVATE)
        boost = p.getFloat("boost", 1f)
        auto = p.getBoolean("auto", false)
    }

    fun saveAuto(ctx: android.content.Context, v: Boolean) {
        auto = v
        ctx.getSharedPreferences("castleve_audio", android.content.Context.MODE_PRIVATE).edit().putBoolean("auto", v).apply()
    }

    fun saveBoost(ctx: android.content.Context, v: Float) {
        boost = v
        ctx.getSharedPreferences("castleve_audio", android.content.Context.MODE_PRIVATE).edit().putFloat("boost", v).apply()
    }
    @Volatile var onSay: ((String) -> Unit)? = null
    fun say(msg: String) { log(msg); onSay?.invoke(msg) }

    private val lines = java.util.ArrayDeque<String>()

    /** Guarda as últimas linhas para a tela "Log" (diagnóstico), sem mostrar na barra de status. */
    fun log(msg: String) {
        synchronized(lines) {
            lines.addLast(java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date()) + "  " + msg)
            while (lines.size > 80) lines.removeFirst()
        }
    }

    fun dump(): String = synchronized(lines) { lines.joinToString("\n") }
}

class MirrorService : Service() {
    private class Client(val sock: Socket) {
        val q = LinkedBlockingQueue<ByteArray>(600)
        @Volatile var waitKey = true // cliente só começa a receber a partir de um quadro-chave
    }

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var codec: MediaCodec? = null
    private var audioCodec: MediaCodec? = null
    private var recorder: AudioRecord? = null
    private var mux: TsMuxer? = null
    private var audioOnly = false
    private var withAudio = true
    private var muteLocal = false
    private var lowQuality = true
    @Volatile private var lastEvent = ""
    private val vFrames = java.util.concurrent.atomic.AtomicLong()
    private val aFrames = java.util.concurrent.atomic.AtomicLong()
    private val sentBytes = java.util.concurrent.atomic.AtomicLong()
    private val dropped = java.util.concurrent.atomic.AtomicLong()
    private var savedVolume = -1
    private var server: ServerSocket? = null
    private var tv: Tv? = null
    private val clients = CopyOnWriteArrayList<Client>()
    private val port = 8765
    @Volatile private var running = false

    private companion object {
        const val RATE = 48000
        // Ajuste fino de sincronia: aumente se o som sair ADIANTADO em relação à imagem (microssegundos).
        const val AUDIO_DELAY_US = 0L
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "STOP") {
            stopAll()
            return START_NOT_STICKY
        }
        if (running) return START_NOT_STICKY
        audioOnly = intent?.getBooleanExtra("audioOnly", false) ?: false
        withAudio = intent?.getBooleanExtra("withAudio", true) ?: true
        muteLocal = intent?.getBooleanExtra("muteLocal", false) ?: false
        lowQuality = intent?.getBooleanExtra("lowQuality", true) ?: true
        startFg()
        val code = intent?.getIntExtra("code", 0) ?: 0
        @Suppress("DEPRECATION")
        val data = intent?.getParcelableExtra<Intent>("data")
        tv = Tv.fromJson(intent?.getStringExtra("tv"))
        if (data == null || tv == null) {
            stopAll()
            return START_NOT_STICKY
        }
        try {
            start(code, data)
        } catch (e: Exception) {
            Log.e("Mirror", "falhou ao iniciar", e)
            Bus.say("Erro ao iniciar: ${e.javaClass.simpleName}: ${e.message}")
            stopAll()
        }
        return START_NOT_STICKY
    }

    private fun startFg() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel("mirror", "Espelhamento", NotificationManager.IMPORTANCE_LOW)
        )
        val stop = PendingIntent.getService(
            this, 0, Intent(this, MirrorService::class.java).setAction("STOP"),
            PendingIntent.FLAG_IMMUTABLE
        )
        @Suppress("DEPRECATION")
        val n = Notification.Builder(this, "mirror")
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setContentTitle(if (audioOnly) "Enviando o áudio para a TV" else "Espelhando a tela na TV")
            .addAction(android.R.drawable.ic_media_pause, "Parar", stop)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, n)
        }
    }

    private fun start(code: Int, data: Intent) {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val proj = mpm.getMediaProjection(code, data)
        projection = proj
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopAll() }
        }, Handler(Looper.getMainLooper()))

        val audioOk = (audioOnly || withAudio) && setupAudio(proj)
        if (audioOnly && !audioOk) throw Exception("Sem captura de áudio (precisa de Android 10+ e da permissão de áudio)")
        if (audioOk && muteLocal) {
            // Som só na TV: baixa o volume de mídia do celular e devolve ao parar.
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            savedVolume = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            getSharedPreferences("cast", MODE_PRIVATE).edit().putInt("oldVolume", savedVolume).apply()
            am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
        }
        if (!audioOnly) mux = TsMuxer(hasVideo = true, hasAudio = audioOk, startUs = System.nanoTime() / 1000)

        if (!audioOnly) {
            // Quadro fixo 16:9 (igual à TV). O Android encaixa a tela do celular dentro dele e
            // acompanha a rotação: com o celular deitado a imagem ocupa a TV inteira.
            val dm = resources.displayMetrics
            val w = if (lowQuality) 848 else 1280
            val h = if (lowQuality) 480 else 720

            val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, if (lowQuality) 1_500_000 else 3_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                // Tela parada não gera quadros: repete o último para a TV não travar.
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
            }
            val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = enc.createInputSurface()
            enc.start()
            codec = enc
            display = proj.createVirtualDisplay(
                "castleve", w, h, dm.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null
            )
        }

        running = true
        server = ServerSocket(port)
        thread { acceptLoop() }
        thread { reportLoop() }
        codec?.let { enc -> thread { encodeLoop(enc) } }
        if (audioOk) thread { audioLoop() }

        val url = "http://${phoneIp()}:$port/" + (if (audioOnly) "live.wav" else "live.ts")
        val t = tv!!
        thread {
            try {
                Dlna.play(t, url, if (audioOnly) "audio/wav" else "video/mp2t", "00")
                Bus.say("A TV aceitou o fluxo. Aguarde alguns segundos.")
            } catch (e: Exception) {
                Log.e("Mirror", "TV recusou", e)
                Bus.say("Erro: ${e.message}")
            }
        }
    }

    /** A cada 3 s mostra o estado do envio e encerra sozinho quando a TV desiste. */
    private fun reportLoop() {
        var last = 0L
        val t0 = System.currentTimeMillis()
        var everConnected = false
        var emptySince = 0L
        var bad = 0
        while (running) {
            try { Thread.sleep(3000) } catch (e: InterruptedException) { return }
            if (!running) return
            val nowMs = System.currentTimeMillis()
            val now = sentBytes.get()
            val mbps = (now - last) * 8 / 3.0 / 1_000_000
            last = now
            val n = clients.size
            if (n > 0) { everConnected = true; emptySince = 0L } else if (emptySince == 0L) emptySince = nowMs
            // Pergunta à TV o que ela está fazendo (PLAYING, STOPPED, ...).
            val st = try { tv?.let { Dlna.state(it) } ?: "?" } catch (e: Exception) { "?" }
            bad = if (everConnected && (st == "STOPPED" || st == "NO_MEDIA_PRESENT")) bad + 1 else 0

            val head = if (n == 0) "Esperando a TV buscar o fluxo... (TV: $st)"
                else String.format(java.util.Locale.US,
                    "Enviando: imagem %d quadros, som %d, %.1f Mbps, perdas %d (TV: %s)",
                    vFrames.get(), aFrames.get(), mbps, dropped.get(), st)
            val tail = if (lastEvent.isEmpty()) "" else "\n" + lastEvent

            val why = when {
                bad >= 2 -> "A TV parou de tocar (estado: $st). Espelhamento encerrado."
                everConnected && n == 0 && nowMs - emptySince > 12000 ->
                    "A TV fechou a conexão e não voltou. Espelhamento encerrado."
                !everConnected && nowMs - t0 > 30000 ->
                    "A TV não buscou o fluxo em 30 s. Confira se celular e TV estão no mesmo Wi-Fi e reinicie a TV."
                else -> null
            }
            if (why != null) {
                Bus.say(why + tail)
                stopAll()
                return
            }
            Bus.say(head + tail)
        }
    }

    @Suppress("DEPRECATION")
    private fun phoneIp(): String {
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val ip = wm.connectionInfo.ipAddress // inteiro little-endian
        if (ip == 0) throw Exception("Sem Wi-Fi")
        return "${ip and 0xff}.${ip shr 8 and 0xff}.${ip shr 16 and 0xff}.${ip shr 24 and 0xff}"
    }

    // ---------- codificador -> TS ----------
    private fun encodeLoop(enc: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        val mux = mux!!
        var config: ByteArray? = null
        // Alguns aparelhos carimbam o vídeo com outro relógio que o do áudio. Na 1a imagem medimos a
        // diferença e passamos tudo para o relógio do sistema, para imagem e som ficarem juntos.
        var clockShift = Long.MIN_VALUE
        try {
            while (running) {
                val i = enc.dequeueOutputBuffer(info, 100_000)
                if (i < 0) continue
                val buf = enc.getOutputBuffer(i)
                if (buf != null && info.size > 0) {
                    val bytes = ByteArray(info.size)
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    buf.get(bytes)
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                        config = bytes // SPS + PPS
                    } else {
                        val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                        if (clockShift == Long.MIN_VALUE) clockShift = System.nanoTime() / 1000 - info.presentationTimeUs
                        broadcast(mux.muxVideo(bytes, config, info.presentationTimeUs + clockShift, key), key)
                        vFrames.incrementAndGet()
                    }
                }
                enc.releaseOutputBuffer(i, false)
            }
        } catch (e: Exception) {
            Log.e("Mirror", "codificador parou", e)
            Bus.say("O vídeo parou: ${e.message}")
        }
    }

    // ---------- áudio: captura do som do celular -> AAC -> TS ----------
    /** Liga a captura do som que o celular toca (Android 10+). Devolve false se não der. */
    private fun setupAudio(proj: MediaProjection): Boolean {
        if (Build.VERSION.SDK_INT < 29) return false
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return false
        return try {
            val cfg = AudioPlaybackCaptureConfiguration.Builder(proj)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val af = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            val rec = AudioRecord.Builder()
                .setAudioPlaybackCaptureConfig(cfg)
                .setAudioFormat(af)
                .setBufferSizeInBytes(maxOf(min, 8192) * 2)
                .build()
            if (!audioOnly) {
                val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, RATE, 2).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
                }
                val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                enc.start()
                audioCodec = enc
            }
            rec.startRecording()
            recorder = rec
            true
        } catch (e: Exception) {
            Log.e("Mirror", "áudio indisponível", e)
            Bus.say("Áudio indisponível: ${e.message}")
            try { recorder?.release() } catch (x: Exception) { }
            recorder = null
            false
        }
    }

    private var pcmStartUs = 0L
    private var pcmProduced = 0L

    /**
     * Lê o som capturado SEM travar. Se o Android parar de entregar dados (acontece quando o celular
     * está mudo ou nada toca), completa com silêncio no ritmo do relógio, para a TV nunca ficar sem áudio.
     */
    private fun nextPcm(rec: AudioRecord, pcm: ByteArray): Int {
        val n = rec.read(pcm, 0, pcm.size, AudioRecord.READ_NON_BLOCKING)
        if (n > 0) { pcmProduced += n; return n }
        val due = (System.nanoTime() / 1000 - pcmStartUs) * RATE / 1_000_000 * 4 // bytes que já deviam existir
        if (due - pcmProduced > 19_200) { // mais de 100 ms de atraso
            java.util.Arrays.fill(pcm, 0)
            pcmProduced += pcm.size
            return pcm.size
        }
        try { Thread.sleep(5) } catch (e: InterruptedException) { }
        return 0
    }

    private var mirrorLeveler: AudioLeveler? = null

    private fun applyGain(pcm: ByteArray, n: Int) {
        val vol = Bus.gain
        val boost = Bus.boost
        val auto = Bus.auto
        if (!auto && vol in 0.999f..1.001f && boost in 0.999f..1.001f) return
        val lv = mirrorLeveler ?: AudioLeveler(2, RATE).also { mirrorLeveler = it }
        lv.process(pcm, n, if (auto) vol else vol * boost, auto, 4f * boost.coerceAtLeast(1f))
    }

    private fun audioLoop() {
        val rec = recorder ?: return
        pcmStartUs = System.nanoTime() / 1000
        pcmProduced = 0L
        val pcm = ByteArray(4096) // 1024 amostras estéreo de 16 bits = 1 quadro AAC
        if (audioOnly) {
            // Só áudio: manda o som sem compactar (WAV/PCM), o formato que qualquer TV entende.
            try {
                while (running) {
                    val n = nextPcm(rec, pcm)
                    if (n > 0) { applyGain(pcm, n); broadcast(pcm.copyOf(n), true); aFrames.incrementAndGet() }
                }
            } catch (e: Exception) {
                Log.e("Mirror", "áudio parou", e)
            }
            return
        }
        val enc = audioCodec ?: return
        val mux = mux ?: return
        val info = MediaCodec.BufferInfo()
        var ptsUs = -1L
        try {
            while (running) {
                val n = nextPcm(rec, pcm)
                if (n <= 0) continue
                applyGain(pcm, n)
                val frames = n / 4
                // Mesmo relógio do vídeo (monotônico). O trecho lido acabou de ser captado.
                if (ptsUs < 0) ptsUs = System.nanoTime() / 1000 - frames * 1_000_000L / RATE - AUDIO_DELAY_US
                val ii = enc.dequeueInputBuffer(20_000)
                if (ii >= 0) {
                    val b = enc.getInputBuffer(ii)!!
                    b.clear()
                    b.put(pcm, 0, n)
                    enc.queueInputBuffer(ii, 0, n, ptsUs, 0)
                }
                ptsUs += frames * 1_000_000L / RATE
                while (true) {
                    val oi = enc.dequeueOutputBuffer(info, 0)
                    if (oi < 0) break
                    val buf = enc.getOutputBuffer(oi)
                    if (buf != null && info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        val frame = ByteArray(info.size + 7)
                        adts(frame, info.size + 7)
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        buf.get(frame, 7, info.size)
                        // key=false: só quem já começou no quadro-chave do vídeo recebe áudio
                        broadcast(mux.muxAudio(frame, info.presentationTimeUs), audioOnly)
                        aFrames.incrementAndGet()
                    }
                    enc.releaseOutputBuffer(oi, false)
                }
            }
        } catch (e: Exception) {
            Log.e("Mirror", "áudio parou", e)
        }
    }

    /** Cabeçalho WAV (PCM 16 bits, estéreo, 48 kHz) com tamanho "infinito", para transmissão ao vivo. */
    private fun wavHeader(): ByteArray {
        val h = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()); h.putInt(-1)
        h.put("WAVE".toByteArray()); h.put("fmt ".toByteArray()); h.putInt(16)
        h.putShort(1); h.putShort(2); h.putInt(RATE); h.putInt(RATE * 4); h.putShort(4); h.putShort(16)
        h.put("data".toByteArray()); h.putInt(-1)
        return h.array()
    }

    /** Cabeçalho ADTS de 7 bytes: AAC-LC, 48 kHz, estéreo. */
    private fun adts(h: ByteArray, len: Int) {
        h[0] = 0xFF.toByte()
        h[1] = 0xF1.toByte()
        h[2] = 0x4C // perfil LC, freq 48000 (índice 3), canal alto 0
        h[3] = (0x80 or (len shr 11)).toByte() // 2 canais
        h[4] = ((len shr 3) and 0xFF).toByte()
        h[5] = (((len and 7) shl 5) or 0x1F).toByte()
        h[6] = 0xFC.toByte()
    }

    private fun broadcast(data: ByteArray, key: Boolean) {
        for (c in clients) {
            if (c.waitKey && !key) continue // quem chega agora começa num quadro-chave
            c.waitKey = false
            if (!c.q.offer(data)) { // cliente lento: descarta e ressincroniza no próximo quadro-chave
                dropped.incrementAndGet()
                c.q.clear()
                c.waitKey = true
            }
        }
    }

    // ---------- servidor HTTP ----------
    private fun acceptLoop() {
        while (running) {
            val s = try { server?.accept() } catch (e: Exception) { null } ?: break
            thread { handle(s) }
        }
    }

    private fun handle(s: Socket) {
        var started = 0L
        try {
            val reader = s.getInputStream().bufferedReader()
            val first = reader.readLine()
            if (first == null) return
            while (true) {
                val l = reader.readLine() ?: break
                if (l.isEmpty()) break
            }
            val out = s.getOutputStream()
            val hdr = "HTTP/1.1 200 OK\r\nContent-Type: ${if (audioOnly) "audio/wav" else "video/mp2t"}\r\nConnection: close\r\n" +
                "Cache-Control: no-cache\r\ntransferMode.dlna.org: Streaming\r\n" +
                "contentFeatures.dlna.org: DLNA.ORG_OP=00;DLNA.ORG_CI=0;" +
                "DLNA.ORG_FLAGS=01700000000000000000000000000000\r\n\r\n"
            out.write(hdr.toByteArray())
            out.flush()
            if (first.startsWith("HEAD")) return
            Bus.say("A TV conectou no celular e está recebendo.")
            started = System.currentTimeMillis()
            if (audioOnly) out.write(wavHeader())
            val c = Client(s)
            if (audioOnly) c.waitKey = false
            clients.add(c)
            try {
                codec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
            } catch (e: Exception) { /* sem pressa: o próximo quadro-chave chega em 1 s */ }
            while (running) {
                val b = c.q.poll(1, TimeUnit.SECONDS) ?: continue
                out.write(b)
                sentBytes.addAndGet(b.size.toLong())
            }
        } catch (e: Exception) {
            if (running && started > 0) {
                val secs = (System.currentTimeMillis() - started) / 1000
                lastEvent = "A TV fechou a conexão depois de ${secs}s (${e.javaClass.simpleName}: ${e.message}). Enviado ${sentBytes.get() / 1_000_000} MB, perdas ${dropped.get()}."
                Bus.say(lastEvent)
            }
        } finally {
            clients.removeAll { it.sock === s }
            try { s.close() } catch (e: Exception) { }
        }
    }

    // ---------- parar ----------
    @Synchronized
    private fun stopAll() {
        val wasRunning = running
        running = false
        try { server?.close() } catch (e: Exception) { }
        clients.forEach { try { it.sock.close() } catch (e: Exception) { } }
        try { display?.release() } catch (e: Exception) { }
        if (savedVolume >= 0) {
            try {
                (getSystemService(Context.AUDIO_SERVICE) as AudioManager)
                    .setStreamVolume(AudioManager.STREAM_MUSIC, savedVolume, 0)
            } catch (e: Exception) { }
            savedVolume = -1
        }
        try { recorder?.stop() } catch (e: Exception) { }
        try { recorder?.release() } catch (e: Exception) { }
        try { audioCodec?.stop() } catch (e: Exception) { }
        try { audioCodec?.release() } catch (e: Exception) { }
        try { codec?.stop() } catch (e: Exception) { }
        try { codec?.release() } catch (e: Exception) { }
        try { projection?.stop() } catch (e: Exception) { }
        val t = tv
        if (wasRunning && t != null) {
            thread { try { Dlna.stop(t) } catch (e: Exception) { } }
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }
}
