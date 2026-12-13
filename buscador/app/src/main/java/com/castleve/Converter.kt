package com.castleve

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.net.URLEncoder

/** Fala com o conversor do PC (conversor_pc/castleve_pc.py): ele baixa, converte e serve para a TV. */
object Converter {
    private fun base(pc: String): String {
        var p = pc.trim().removePrefix("http://").trimEnd('/')
        if (!p.contains(':')) p += ":8780"
        return "http://$p"
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    fun ping(pc: String): Boolean = try {
        val c = URL(base(pc) + "/ping").openConnection(Proxy.NO_PROXY) as HttpURLConnection
        c.connectTimeout = 3000
        c.readTimeout = 3000
        c.responseCode == 200
    } catch (e: Exception) {
        false
    }

    /** Pede ao PC para preparar o vídeo e devolve o endereço (.ts) que a TV deve tocar. */
    fun prepare(pc: String, url: String, referer: String?, cookie: String?, ua: String?): String {
        val q = StringBuilder(base(pc)).append("/preparar?url=").append(enc(url))
        if (!referer.isNullOrEmpty()) q.append("&ref=").append(enc(referer))
        if (!cookie.isNullOrEmpty()) q.append("&cookie=").append(enc(cookie))
        if (!ua.isNullOrEmpty()) q.append("&ua=").append(enc(ua))
        val c = try {
            URL(q.toString()).openConnection(Proxy.NO_PROXY) as HttpURLConnection
        } catch (e: Exception) {
            throw Exception("Endereço do conversor inválido: $pc")
        }
        c.connectTimeout = 5000
        c.readTimeout = 10000
        val code = try { c.responseCode } catch (e: Exception) {
            throw Exception("O PC não respondeu. Está ligado, com o conversor aberto e no mesmo Wi-Fi?")
        }
        val text = (if (code < 400) c.inputStream else c.errorStream)?.bufferedReader()?.readText() ?: ""
        val j = try { JSONObject(text) } catch (e: Exception) { throw Exception("Resposta estranha do PC (HTTP $code)") }
        return j.optString("stream").ifEmpty { throw Exception(j.optString("erro", "O PC recusou (HTTP $code)")) }
    }
}
