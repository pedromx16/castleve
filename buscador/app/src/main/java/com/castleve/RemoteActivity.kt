package com.castleve

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import kotlin.concurrent.thread

/**
 * Controle remoto do que está tocando na TV: voltar/avançar 30 s, play/pause, parar, tempo e volume.
 * Quando a TV para, mostra o MOTIVO: fim do vídeo, perda de conexão (com o erro), erro informado
 * pela TV ou o último aviso do repasse (por exemplo, o site cortou a conexão).
 */
class RemoteActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("cast", MODE_PRIVATE) }
    private var tv: Tv? = null

    private lateinit var title: TextView
    private lateinit var stateTv: TextView
    private lateinit var timeTv: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var playBtn: Button
    private lateinit var reasonTv: TextView
    private lateinit var logTv: TextView
    private lateinit var volLabel: TextView
    private lateinit var volBar: SeekBar
    private lateinit var boostLabel: TextView
    private lateinit var boostBar: SeekBar
    private lateinit var autoBox: CheckBox

    @Volatile private var running = false
    private var state = "?"
    private var tstatus = ""
    private var rel = 0
    private var dur = 0
    private var fails = 0
    private var lastErr = ""
    private var wasPlaying = false
    private var stoppedPolls = 0
    private var stopReason = ""
    private var dragging = false
    private var maxRel = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val d = resources.displayMetrics.density
        val pad = (16 * d).toInt()
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }

        title = TextView(this).apply { textSize = 16f }
        stateTv = TextView(this).apply { textSize = 22f; setPadding(0, pad / 2, 0, 0) }
        timeTv = TextView(this).apply { textSize = 18f }
        seekBar = SeekBar(this).apply {
            max = 1
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                    if (fromUser) timeTv.text = clock(p) + " / " + clock(dur)
                }
                override fun onStartTrackingTouch(sb: SeekBar) { dragging = true }
                override fun onStopTrackingTouch(sb: SeekBar) { dragging = false; jump(sb.progress) }
            })
        }

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(button("⏪ 30 s") { jump(rel - 30) })
        playBtn = button("⏯") { toggle() }
        row.addView(playBtn)
        row.addView(button("30 s ⏩") { jump(rel + 30) })

        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row2.addView(button("⏹ Parar") { stopAll() })
        row2.addView(button("Fechar") { finish() })

        volLabel = TextView(this).apply { textSize = 16f; text = "Volume da TV: ..."; setPadding(0, pad / 2, 0, 0) }
        volBar = SeekBar(this).apply {
            max = 100
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                    if (fromUser) volLabel.text = "Volume da TV: $p"
                }
                override fun onStartTrackingTouch(sb: SeekBar) {}
                override fun onStopTrackingTouch(sb: SeekBar) { setTvVolume(sb.progress) }
            })
        }
        Bus.loadBoost(this)
        boostLabel = TextView(this).apply { textSize = 16f; setPadding(0, pad / 2, 0, 0) }
        boostBar = SeekBar(this).apply {
            max = 200 // 0 = 100% (normal) ... 200 = 300%
            progress = ((Bus.boost - 1f) * 100).toInt().coerceIn(0, 200)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                    Bus.boost = 1f + p / 100f
                    updateBoostLabel()
                }
                override fun onStartTrackingTouch(sb: SeekBar) {}
                override fun onStopTrackingTouch(sb: SeekBar) { Bus.saveBoost(this@RemoteActivity, 1f + sb.progress / 100f) }
            })
        }
        autoBox = CheckBox(this).apply {
            text = "Nivelar o volume automaticamente (voz sobe, explosão não estoura)"
            isChecked = Bus.auto
            setOnCheckedChangeListener { _, on -> Bus.saveAuto(this@RemoteActivity, on); updateBoostLabel() }
        }
        updateBoostLabel()
        val boostHint = TextView(this).apply {
            textSize = 12f
            text = "Refaz o áudio do vídeo no celular (AAC, inclusive HE-AAC). Dica: ajuste ANTES de enviar o vídeo e vale desde o início; durante o vídeo só pega nos próximos pedaços (leva alguns segundos, às vezes mais, por causa da fila da TV)."
        }
        val rowVol = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        rowVol.addView(button("🔉 −10") { setTvVolume(volBar.progress - 10) })
        rowVol.addView(button("🔊 +10") { setTvVolume(volBar.progress + 10) })

        reasonTv = TextView(this).apply { textSize = 15f; setPadding(0, pad / 2, 0, pad / 2) }
        logTv = TextView(this).apply { textSize = 11f; setTextIsSelectable(true) }

        root.addView(title)
        root.addView(stateTv)
        root.addView(timeTv)
        root.addView(seekBar)
        root.addView(row)
        root.addView(row2)
        root.addView(volLabel)
        root.addView(volBar)
        root.addView(rowVol)
        root.addView(autoBox)
        root.addView(boostLabel)
        root.addView(boostBar)
        root.addView(boostHint)
        root.addView(reasonTv)
        root.addView(TextView(this).apply { text = "Últimos eventos:"; textSize = 12f })
        root.addView(logTv)
        setContentView(android.widget.ScrollView(this).apply { addView(root) })
    }

    override fun onResume() {
        super.onResume()
        tv = Tv.fromJson(prefs.getString("tv", null))
        title.text = tv?.let { "Tocando em: ${it.name}" } ?: "Nenhuma TV escolhida"
        if (tv == null) return
        running = true
        thread { poll() }
        loadVolume()
    }

    private fun updateBoostLabel() {
        val p = boostBar.progress
        boostLabel.text = if (Bus.auto) "Força máxima do nivelador: ${100 + p}%"
        else "Reforço do som do vídeo: ${100 + p}%" + if (p > 100) " (o limitador segura os picos)" else ""
    }

    // ---------- volume da TV ----------
    /** Lê o volume da TV. Se a TV salva é antiga e não guardou o endereço do controle de volume, procura de novo. */
    private fun loadVolume() {
        thread {
            var t = tv ?: return@thread
            try {
                if (t.rc.isEmpty()) {
                    val found = Dlna.discover(this, t.ip).firstOrNull()
                    if (found != null && found.rc.isNotEmpty()) {
                        t = found
                        tv = found
                        prefs.edit().putString("tv", found.toJson()).apply()
                    }
                }
                if (t.rc.isEmpty()) {
                    ui.post { volLabel.text = "Esta TV não deixa mudar o volume por rede: use o controle remoto dela." }
                    return@thread
                }
                val v = Dlna.getVolume(t)
                ui.post { volBar.progress = v; volLabel.text = "Volume da TV: $v" }
            } catch (e: Exception) {
                ui.post { volLabel.text = "Não consegui ler o volume da TV (${e.message})." }
            }
        }
    }

    private fun setTvVolume(v: Int) {
        val t = tv ?: return
        val n = v.coerceIn(0, 100)
        volBar.progress = n
        volLabel.text = "Volume da TV: $n"
        if (t.rc.isEmpty()) { loadVolume(); return }
        thread {
            try {
                Dlna.setVolume(t, n)
            } catch (e: Exception) {
                ui.post { volLabel.text = "Volume da TV: a TV recusou (${e.message})" }
            }
        }
    }

    override fun onPause() {
        super.onPause()
        running = false
    }

    // ---------- consulta à TV ----------
    private fun poll() {
        while (running) {
            val t = tv ?: return
            try {
                val (st, ss) = Dlna.transport(t)
                val p = try { Dlna.position(t) } catch (e: Exception) { Dlna.Pos(rel, dur) }
                state = st; tstatus = ss; rel = p.rel; dur = p.dur
                fails = 0
            } catch (e: Exception) {
                fails++
                lastErr = e.message ?: e.toString()
            }
            decide()
            ui.post { render() }
            try { Thread.sleep(1000) } catch (e: InterruptedException) { return }
        }
    }

    /** Detecta "estava tocando e parou" e escreve o motivo; apaga o motivo se voltar a tocar. */
    private fun decide() {
        val playing = fails == 0 && (state == "PLAYING" || state == "TRANSITIONING" || state == "PAUSED_PLAYBACK")
        if (playing) {
            wasPlaying = true
            stoppedPolls = 0
            stopReason = ""
            if (rel > maxRel) maxRel = rel
            return
        }
        val stopped = fails >= 3 || state == "STOPPED" || state == "NO_MEDIA_PRESENT"
        if (stopped && wasPlaying) {
            stoppedPolls++
            if (stoppedPolls >= 2) stopReason = explain()
        }
    }

    private fun onWifi(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    private fun explain(): String {
        val t = tv
        val lines = Bus.dump().lines()
        // Só os últimos eventos: um erro do começo da sessão (ex.: "701" ao iniciar) não explica uma parada tardia.
        val recent = lines.takeLast(14)
        val relay = recent.lastOrNull {
            it.contains("cortou") || it.contains("Repasse parou") || it.contains("Parou:") || it.contains("Erro") ||
                it.contains("recusou") || it.contains("HTTP 4") || it.contains("HTTP 5")
        }
        return when {
            fails >= 3 && !onWifi() ->
                "Perda de conexão: o celular saiu do Wi-Fi (agora está em outra rede). A TV só é alcançada pelo mesmo Wi-Fi."
            fails >= 3 ->
                "Perda de conexão com a TV (${t?.ip}): não respondeu ${fails} vezes seguidas. Erro: $lastErr. " +
                    "A TV pode ter sido desligada, entrado em espera ou saído do Wi-Fi."
            dur > 0 && maxRel >= dur - 5 -> "O vídeo terminou (chegou a ${clock(maxRel)} de ${clock(dur)})."
            recent.any { it.contains("O vídeo foi todo enviado") } ->
                "O vídeo terminou: o celular enviou tudo e a TV tocou até o fim (${clock(maxRel)})."
            tstatus.equals("ERROR_OCCURRED", true) ->
                "A TV informou um erro de reprodução (formato não suportado, arquivo ilegível ou falha de rede)." +
                    (relay?.let { " Último evento do repasse: ${it.substringAfter("  ")}" } ?: "")
            relay != null -> "A TV parou aos ${clock(maxRel)}. Último evento do repasse: ${relay.substringAfter("  ")}"
            else -> "A TV parou aos ${clock(maxRel)} (estado $state) e não informou o motivo. " +
                "Se o vídeo veio de um site, a conexão dele pode ter caído; veja os eventos abaixo."
        }
    }

    // ---------- tela ----------
    private fun render() {
        stateTv.text = when {
            fails >= 3 -> "Sem conexão com a TV"
            state == "PLAYING" -> "▶ Tocando"
            state == "PAUSED_PLAYBACK" -> "⏸ Pausado"
            state == "TRANSITIONING" -> "Carregando..."
            state == "STOPPED" || state == "NO_MEDIA_PRESENT" -> if (wasPlaying) "⏹ Parou" else "Aguardando a TV começar..."
            else -> state
        }
        if (!dragging) {
            timeTv.text = if (dur > 0) clock(rel) + " / " + clock(dur) else clock(rel) + " (sem duração: ao vivo ou convertido)"
            seekBar.isEnabled = dur > 0
            seekBar.max = if (dur > 0) dur else 1
            seekBar.progress = if (dur > 0) rel.coerceIn(0, dur) else 0
        }
        playBtn.text = if (state == "PLAYING") "⏸ Pausar" else "▶ Tocar"
        reasonTv.text = if (stopReason.isNotEmpty()) "Por que parou: $stopReason" else ""
        reasonTv.visibility = if (stopReason.isEmpty()) View.GONE else View.VISIBLE
        logTv.text = Bus.dump().lines().takeLast(8).joinToString("\n")
    }

    private fun clock(sec: Int): String {
        val s = sec.coerceAtLeast(0)
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s / 60) % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
    }

    // ---------- comandos ----------
    private fun jump(target: Int) {
        val t = tv ?: return
        if (dur <= 0) {
            reasonTv.visibility = View.VISIBLE
            reasonTv.text = "Este vídeo não permite avançar ou voltar (a TV não sabe a duração: é ao vivo ou convertido no celular)."
            return
        }
        val to = target.coerceIn(0, dur - 1)
        thread {
            try {
                Dlna.seek(t, to)
            } catch (e: Exception) {
                ui.post { reasonTv.visibility = View.VISIBLE; reasonTv.text = e.message ?: "A TV não aceitou avançar/voltar." }
            }
        }
    }

    private fun toggle() {
        val t = tv ?: return
        thread {
            try {
                if (state == "PLAYING") Dlna.pause(t) else Dlna.resume(t)
            } catch (e: Exception) {
                ui.post { reasonTv.visibility = View.VISIBLE; reasonTv.text = e.message ?: "A TV não respondeu." }
            }
        }
    }

    private fun stopAll() {
        val t = tv
        thread { try { if (t != null) Dlna.stop(t) } catch (e: Exception) { } }
        try { startService(Intent(this, RelayService::class.java).setAction("STOP")) } catch (e: Exception) { }
        finish()
    }

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
    }
}
