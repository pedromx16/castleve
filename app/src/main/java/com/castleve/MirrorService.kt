package com.castleve

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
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
 * Espelha a tela: captura -> H.264 -> MPEG-TS -> servidor HTTP na porta 8765.
 * Depois manda o endereço http://<ip do celular>:8765/live.ts para a TV via DLNA.
 * O celular precisa continuar com este serviço ligado enquanto espelha.
 */
class MirrorService : Service() {
    private class Client(val sock: Socket) {
        val q = LinkedBlockingQueue<ByteArray>(300)
        @Volatile var waitKey = true
    }

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var codec: MediaCodec? = null
    private var server: ServerSocket? = null
    private var tv: Tv? = null
    private val clients = CopyOnWriteArrayList<Client>()
    private val port = 8765
    @Volatile private var running = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "STOP") {
            stopAll()
            return START_NOT_STICKY
        }
        if (running) return START_NOT_STICKY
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
            .setContentTitle("Espelhando a tela na TV")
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

        // Lado maior = 1280, medidas múltiplas de 16 (exigência de vários codificadores).
        val dm = resources.displayMetrics
        val scale = 1280f / maxOf(dm.widthPixels, dm.heightPixels)
        val w = (dm.widthPixels * scale).toInt() / 16 * 16
        val h = (dm.heightPixels * scale).toInt() / 16 * 16

        val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 3_000_000)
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

        running = true
        server = ServerSocket(port)
        thread { acceptLoop() }
        thread { encodeLoop(enc) }

        val url = "http://${phoneIp()}:$port/live.ts"
        val t = tv!!
        thread {
            try {
                Dlna.play(t, url, "video/mp2t", "00")
            } catch (e: Exception) {
                Log.e("Mirror", "TV recusou", e)
            }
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
        val mux = TsMuxer()
        var config: ByteArray? = null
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
                        broadcast(mux.muxVideo(bytes, config, info.presentationTimeUs, key), key)
                    }
                }
                enc.releaseOutputBuffer(i, false)
            }
        } catch (e: Exception) {
            Log.e("Mirror", "codificador parou", e)
        }
    }

    private fun broadcast(data: ByteArray, key: Boolean) {
        for (c in clients) {
            if (c.waitKey && !key) continue // quem chega agora começa num quadro-chave
            c.waitKey = false
            if (!c.q.offer(data)) { // cliente lento: descarta e ressincroniza no próximo quadro-chave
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
        try {
            val reader = s.getInputStream().bufferedReader()
            val first = reader.readLine()
            if (first == null) return
            while (true) {
                val l = reader.readLine() ?: break
                if (l.isEmpty()) break
            }
            val out = s.getOutputStream()
            val hdr = "HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nConnection: close\r\n" +
                "Cache-Control: no-cache\r\ntransferMode.dlna.org: Streaming\r\n" +
                "contentFeatures.dlna.org: DLNA.ORG_OP=00;DLNA.ORG_CI=0;" +
                "DLNA.ORG_FLAGS=01700000000000000000000000000000\r\n\r\n"
            out.write(hdr.toByteArray())
            out.flush()
            if (first.startsWith("HEAD")) return
            val c = Client(s)
            clients.add(c)
            try {
                codec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
            } catch (e: Exception) { /* sem pressa: o próximo quadro-chave chega em 1 s */ }
            while (running) {
                val b = c.q.poll(1, TimeUnit.SECONDS) ?: continue
                out.write(b)
            }
        } catch (e: Exception) {
            // TV fechou a conexão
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
