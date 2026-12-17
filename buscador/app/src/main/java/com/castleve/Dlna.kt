package com.castleve

import android.content.Context
import android.net.wifi.WifiManager
import org.json.JSONObject
import org.w3c.dom.Element
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import javax.xml.parsers.DocumentBuilderFactory

data class Tv(val name: String, val ip: String, val avt: String, val rc: String = "", val cm: String = "") {
    fun toJson(): String = JSONObject().put("name", name).put("ip", ip).put("avt", avt).put("rc", rc).put("cm", cm).toString()

    companion object {
        fun fromJson(s: String?): Tv? {
            if (s == null) return null
            return try {
                val o = JSONObject(s)
                Tv(o.getString("name"), o.getString("ip"), o.getString("avt"), o.optString("rc", ""), o.optString("cm", ""))
            } catch (e: Exception) {
                null
            }
        }
    }
}

/** Fala DLNA/UPnP com a TV, do mesmo jeito que o Web Video Caster (ConnectSDK). */
object Dlna {
    /** Proxy local de DNS (quando ligado), usado só nas consultas de tipo do vídeo feitas pelo app. */
    @Volatile var proxy: java.net.Proxy? = null

    const val AVT = "urn:schemas-upnp-org:service:AVTransport:1"
    const val RC = "urn:schemas-upnp-org:service:RenderingControl:1"
    const val CM = "urn:schemas-upnp-org:service:ConnectionManager:1"

    // ---------- descoberta ----------
    fun discover(ctx: Context, ip: String? = null): List<Tv> {
        val wifi = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val lock = wifi.createMulticastLock("castleve")
        lock.setReferenceCounted(false)
        lock.acquire()
        val locations = linkedSetOf<String>()
        try {
            val msg = ("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\n" +
                "MAN: \"ssdp:discover\"\r\nMX: 2\r\n" +
                "ST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n\r\n").toByteArray()
            DatagramSocket().use { s ->
                s.soTimeout = 1500
                // Com IP informado, pergunta direto para a TV (unicast).
                val target = InetAddress.getByName(ip ?: "239.255.255.250")
                s.send(DatagramPacket(msg, msg.size, target, 1900))
                val buf = ByteArray(8192)
                val end = System.currentTimeMillis() + 3500
                while (System.currentTimeMillis() < end) {
                    try {
                        val p = DatagramPacket(buf, buf.size)
                        s.receive(p)
                        for (l in String(p.data, 0, p.length).lines()) {
                            if (l.startsWith("location:", ignoreCase = true)) {
                                locations.add(l.substringAfter(":").trim())
                            }
                        }
                    } catch (e: SocketTimeoutException) {
                        if (locations.isNotEmpty()) break
                    }
                }
            }
        } finally {
            lock.release()
        }
        return locations.mapNotNull { describe(it) }
    }

    private fun describe(loc: String): Tv? = try {
        val xml = http(loc, null, null, 5000)
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(xml.byteInputStream())
        val name = doc.getElementsByTagName("friendlyName").item(0)?.textContent ?: "TV"
        val services = doc.getElementsByTagName("service")
        var avt: String? = null
        var rc = ""
        var cm = ""
        for (i in 0 until services.length) {
            val e = services.item(i) as Element
            val type = e.getElementsByTagName("serviceType").item(0)?.textContent?.trim()
            if (type == AVT) {
                val c = e.getElementsByTagName("controlURL").item(0)?.textContent?.trim()
                if (c != null) avt = URL(URL(loc), c).toString()
            } else if (type == RC) {
                val c = e.getElementsByTagName("controlURL").item(0)?.textContent?.trim()
                if (c != null) rc = URL(URL(loc), c).toString()
            } else if (type == CM) {
                val c = e.getElementsByTagName("controlURL").item(0)?.textContent?.trim()
                if (c != null) cm = URL(URL(loc), c).toString()
            }
        }
        if (avt == null) null else Tv(name, URL(loc).host, avt, rc, cm)
    } catch (e: Exception) {
        null
    }

    // ---------- HTTP / SOAP ----------
    private fun http(url: String, body: String?, headers: Map<String, String>?, timeout: Int): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = timeout
        c.readTimeout = timeout
        headers?.forEach { (k, v) -> c.setRequestProperty(k, v) }
        if (body != null) {
            c.requestMethod = "POST"
            c.doOutput = true
            c.outputStream.use { it.write(body.toByteArray()) }
        }
        val code = c.responseCode
        val text = (if (code < 400) c.inputStream else c.errorStream)?.bufferedReader()?.readText() ?: ""
        if (code >= 400) {
            val err = Regex("<errorCode>(.*?)</errorCode>").find(text)?.groupValues?.get(1) ?: ""
            val desc = Regex("<errorDescription>(.*?)</errorDescription>").find(text)?.groupValues?.get(1) ?: ""
            throw TvError(code, err, desc)
        }
        return text
    }

    /** Recusa da TV, com o código UPnP e a descrição que ela mandou. */
    class TvError(val http: Int, val upnp: String, val desc: String) : Exception("HTTP $http $upnp $desc")

    private fun actionName(a: String) = when (a) {
        "SetAVTransportURI" -> "abrir o link"
        "Play" -> "começar a tocar"
        "Stop" -> "parar"
        "Pause" -> "pausar"
        "Seek" -> "avançar ou voltar"
        "GetTransportInfo" -> "informar o estado"
        else -> a
    }

    /** Traduz o código de erro UPnP/DLNA para uma frase que diz o motivo e o que costuma resolver. */
    private fun reason(code: String): String = when (code) {
        "710", "711" -> "a TV não aceita pular para esse ponto (este vídeo não permite avançar ou voltar)"
        "716" -> "a TV não conseguiu abrir esse endereço (link https, bloqueado, expirado ou que ela não alcança)"
        "714" -> "a TV não aceita esse tipo de arquivo (formato)"
        "704", "709" -> "a TV não toca esse formato de vídeo"
        "715" -> "a TV está ocupada com outro conteúdo"
        "701", "705" -> "a TV não pode trocar de conteúdo agora (ainda tocando outra coisa ou travada)"
        "702" -> "a TV não recebeu conteúdo para tocar"
        "703" -> "a TV não conseguiu ler o arquivo"
        "718" -> "a TV não reconheceu a sessão de reprodução"
        "719", "720", "721" -> "a TV bloqueou o conteúdo por proteção (DRM/licença)"
        "401", "402", "501", "600", "602" -> "a TV não entendeu o pedido (incompatibilidade do aparelho)"
        "" -> "a TV não disse o motivo"
        else -> "a TV devolveu um erro que não conheço"
    }

    private fun friendly(action: String, e: TvError): String =
        "A TV recusou ao ${actionName(action)}: ${reason(e.upnp)} " +
            "[erro ${e.upnp.ifEmpty { "?" }}${if (e.desc.isNotEmpty()) " " + e.desc else ""}, HTTP ${e.http}]"

    private fun soap(tv: Tv, action: String, args: String, svc: String = AVT, url: String = tv.avt): String {
        val body = "<?xml version=\"1.0\"?>" +
            "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
            "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
            "<s:Body><u:$action xmlns:u=\"$svc\">$args</u:$action></s:Body></s:Envelope>"
        try {
            return http(
                url, body,
                mapOf("Content-Type" to "text/xml; charset=\"utf-8\"", "SOAPACTION" to "\"$svc#$action\""),
                10000
            )
        } catch (e: TvError) {
            throw Exception(friendly(action, e))
        }
    }

    private const val ID0 = "<InstanceID>0</InstanceID>"

    // ---------- comandos ----------
    fun play(tv: Tv, url: String, mime: String = mimeOf(url), op: String = "01") {
        val u = encodeUrl(url)
        val setUri = {
            soap(
                tv, "SetAVTransportURI",
                "$ID0<CurrentURI>${esc(u)}</CurrentURI>" +
                    "<CurrentURIMetaData>${esc(didl(u, mime, op))}</CurrentURIMetaData>"
            )
        }
        // 0) Uma sessão anterior que ficou presa (tocando, pausada ou "abrindo") faz a TV recusar tudo com 701.
        //    Para antes e espera a TV ficar livre.
        try {
            val st = state(tv)
            if (st != "STOPPED" && st != "NO_MEDIA_PRESENT") {
                try { stop(tv) } catch (e: Exception) { }
                waitState(tv, setOf("STOPPED", "NO_MEDIA_PRESENT"), 5000)
            }
        } catch (e: Exception) { /* sem resposta: o passo seguinte mostra o erro de conexão */ }
        // 1) O endereço.
        try {
            retryConnect { setUri() }
        } catch (e: java.net.ConnectException) {
            throw Exception("A TV não respondeu em ${tv.ip} (está ligada, não em espera, e no mesmo Wi-Fi?)")
        } catch (e: java.net.SocketTimeoutException) {
            throw Exception("A TV não respondeu em ${tv.ip} (está ligada, não em espera, e no mesmo Wi-Fi?)")
        } catch (e: Exception) {
            // TV ainda presa na sessão anterior (erro 701/500): para, espera e tenta de novo.
            try { stop(tv) } catch (x: Exception) { }
            Thread.sleep(2000)
            setUri()
        }
        // 2) A TV leva alguns segundos "abrindo" o endereço (TRANSITIONING). Mandar tocar nessa hora dá erro 701.
        //    Espera ficar pronta; se ela ficar nesse estado, segue assim mesmo.
        waitState(tv, setOf("STOPPED", "PAUSED_PLAYBACK", "PLAYING"), 6000)
        // 3) Tocar, insistindo com calma. Na 3ª falha, recomeça do zero (para e manda o endereço de novo).
        var last: Exception? = null
        for (n in 1..6) {
            try {
                soap(tv, "Play", "$ID0<Speed>1</Speed>")
                return
            } catch (e: Exception) {
                last = e
            }
            val st = try { state(tv) } catch (x: Exception) { "?" }
            if (st == "PLAYING") return // recusou, mas já estava tocando
            if (n == 3) {
                try { stop(tv) } catch (x: Exception) { }
                Thread.sleep(1500)
                try { setUri() } catch (x: Exception) { }
                waitState(tv, setOf("STOPPED", "PAUSED_PLAYBACK", "PLAYING"), 4000)
            }
            Thread.sleep(1200L * n)
        }
        throw last ?: Exception("A TV não começou a tocar")
    }

    /** Espera (até [ms]) a TV chegar a um dos estados [wanted]. Devolve o estado, ou null se o tempo acabou. */
    private fun waitState(tv: Tv, wanted: Set<String>, ms: Long): String? {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            val st = try { state(tv) } catch (e: Exception) { "?" }
            if (st in wanted) return st
            Thread.sleep(400)
        }
        return null
    }

    /** A TV às vezes demora a atender logo depois de acordar: tenta de novo antes de desistir. */
    private fun <T> retryConnect(block: () -> T): T {
        var last: Exception? = null
        repeat(3) { i ->
            try {
                return block()
            } catch (e: java.net.ConnectException) {
                last = e
            } catch (e: java.net.SocketTimeoutException) {
                last = e
            }
            if (i < 2) Thread.sleep(2500)
        }
        throw last!!
    }

    /** Volume da própria TV (0 a 100), separado do volume do celular. Precisa de TV com RenderingControl. */
    fun setVolume(tv: Tv, v: Int) {
        soap(tv, "SetVolume", "$ID0<Channel>Master</Channel><DesiredVolume>${v.coerceIn(0, 100)}</DesiredVolume>", RC, tv.rc)
    }

    fun getVolume(tv: Tv): Int {
        val r = soap(tv, "GetVolume", "$ID0<Channel>Master</Channel>", RC, tv.rc)
        return Regex("<CurrentVolume>(\\d+)</CurrentVolume>").find(r)?.groupValues?.get(1)?.toInt() ?: 0
    }

    fun resume(tv: Tv): String = soap(tv, "Play", "$ID0<Speed>1</Speed>")
    fun pause(tv: Tv): String = soap(tv, "Pause", ID0)
    fun stop(tv: Tv): String = soap(tv, "Stop", ID0)

    fun state(tv: Tv): String {
        val r = soap(tv, "GetTransportInfo", ID0)
        return Regex("<CurrentTransportState>(.*?)</CurrentTransportState>")
            .find(r)?.groupValues?.get(1) ?: "?"
    }

    /** Posição atual e duração, em segundos (duração 0 = a TV não informa, ex.: transmissão ao vivo). */
    class Pos(val rel: Int, val dur: Int)

    private fun secs(t: String?): Int {
        val m = Regex("(\\d+):(\\d+):(\\d+)").find(t ?: "") ?: return 0
        return m.groupValues[1].toInt() * 3600 + m.groupValues[2].toInt() * 60 + m.groupValues[3].toInt()
    }

    fun position(tv: Tv): Pos {
        val r = soap(tv, "GetPositionInfo", ID0)
        return Pos(
            secs(Regex("<RelTime>(.*?)</RelTime>").find(r)?.groupValues?.get(1)),
            secs(Regex("<TrackDuration>(.*?)</TrackDuration>").find(r)?.groupValues?.get(1)),
        )
    }

    /** Estado (PLAYING, PAUSED_PLAYBACK, STOPPED...) e situação (OK ou ERROR_OCCURRED). */
    fun transport(tv: Tv): Pair<String, String> {
        val r = soap(tv, "GetTransportInfo", ID0)
        return Pair(
            Regex("<CurrentTransportState>(.*?)</CurrentTransportState>").find(r)?.groupValues?.get(1) ?: "?",
            Regex("<CurrentTransportStatus>(.*?)</CurrentTransportStatus>").find(r)?.groupValues?.get(1) ?: "",
        )
    }

    fun seek(tv: Tv, sec: Int) {
        val s = sec.coerceAtLeast(0)
        val t = "%d:%02d:%02d".format(s / 3600, (s / 60) % 60, s % 60)
        soap(tv, "Seek", "$ID0<Unit>REL_TIME</Unit><Target>$t</Target>")
    }

    // ---------- formatos que a TV declara aceitar ----------
    /**
     * Pergunta à TV (ConnectionManager.GetProtocolInfo) quais tipos ela diz tocar, ex.:
     * "http-get:*:video/mp4:*". Importante: o DLNA aceita QUALQUER link no envio e só falha depois,
     * ao tocar; por isso a lista é consultada antes. Vazio = a TV não respondeu.
     */
    fun sinkMimes(tv: Tv): Set<String> = try {
        val url = tv.cm.ifEmpty { tv.avt.replace("AVTransport", "ConnectionManager") }
        val r = soap(tv, "GetProtocolInfo", "", CM, url)
        val sink = Regex("<Sink>(.*?)</Sink>", RegexOption.DOT_MATCHES_ALL).find(r)?.groupValues?.get(1) ?: ""
        sink.split(',').mapNotNull { e ->
            val f = e.trim().split(':')
            if (f.size >= 3) canon(f[2].lowercase().trim()) else null
        }.filter { it.contains('/') && it != "*" }.toSet()
    } catch (e: Exception) {
        emptySet()
    }

    /** Nomes diferentes para o mesmo formato. */
    fun canon(m: String): String = when (m) {
        "video/x-mkv", "video/mkv" -> "video/x-matroska"
        "video/x-m4v" -> "video/mp4"
        "application/x-mpegurl", "audio/x-mpegurl", "application/vnd.apple.mpegurl.audio" -> "application/vnd.apple.mpegurl"
        "audio/mp3", "audio/x-mp3" -> "audio/mpeg"
        "video/mpeg2", "video/vnd.dlna.mpeg-tts" -> "video/mpeg"
        "video/mp2ts" -> "video/mp2t"
        else -> m
    }

    /** true = a TV diz tocar, false = não consta na lista dela, null = não sei (lista vazia). */
    fun supports(sink: Set<String>, mime: String): Boolean? {
        if (sink.isEmpty()) return null
        val m = canon(mime.lowercase())
        return m in sink
    }

    // ---------- DIDL, MIME, URL ----------
    fun esc(s: String): String = s.replace("&", "&amp;").replace("<", "&lt;")
        .replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;")

    fun didl(url: String, mime: String, op: String = "01", title: String = "Video"): String {
        val cls = when {
            mime.startsWith("audio/") -> "object.item.audioItem"
            mime.startsWith("image/") -> "object.item.imageItem"
            else -> "object.item.videoItem"
        }
        return "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" " +
            "xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\" " +
            "xmlns:dc=\"http://purl.org/dc/elements/1.1/\" " +
            "xmlns:sec=\"http://www.sec.co.kr/\" xmlns:pv=\"http://www.pv.com/pvns/\" " +
            "xmlns:dlna=\"urn:schemas-dlna-org:metadata-1-0\">" +
            "<item id=\"1000\" parentID=\"0\" restricted=\"0\">" +
            "<dc:title>${esc(title)}</dc:title><dc:description></dc:description>" +
            "<res protocolInfo=\"http-get:*:$mime:DLNA.ORG_OP=$op\">${esc(url)}</res>" +
            "<upnp:class>$cls</upnp:class></item></DIDL-Lite>"
    }

    fun mimeOf(url: String): String {
        val path = try { URL(url).path.lowercase() } catch (e: Exception) { url.lowercase() }
        val ext = path.substringAfterLast('.', "")
        return when (ext) {
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "avi" -> "video/x-msvideo"
            "mov" -> "video/quicktime"
            "ts" -> "video/mp2t"
            "m3u8" -> "application/vnd.apple.mpegurl"
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "aac" -> "audio/aac"
            "ogg" -> "audio/ogg"
            "wav" -> "audio/wav"
            "flac" -> "audio/flac"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            else -> headMime(url) ?: "video/mp4"
        }
    }

    private fun headMime(url: String): String? = try {
        val c = (proxy?.let { URL(url).openConnection(it) } ?: URL(url).openConnection()) as HttpURLConnection
        c.requestMethod = "HEAD"
        c.connectTimeout = 6000
        c.readTimeout = 6000
        val t = c.contentType?.substringBefore(";")?.trim()?.lowercase()
        c.disconnect()
        if (t == null || !t.contains("/") || t == "application/octet-stream") null
        else if (t == "audio/mp3") "audio/mpeg" else t
    } catch (e: Exception) {
        null
    }

    /** Escapa caracteres especiais sem duplicar o que já está escapado (como o app original). */
    fun encodeUrl(u: String): String = try {
        if (URLDecoder.decode(u, "UTF-8") != u) u
        else {
            val x = URL(u)
            URI(x.protocol, x.userInfo, x.host, x.port, x.path, x.query, x.ref).toASCIIString()
        }
    } catch (e: Exception) {
        u
    }
}
