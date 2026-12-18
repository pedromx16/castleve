package com.castleve

import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Proxy
import java.net.URL
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap

/**
 * Abre conexões HTTP(S) do repasse. Normalmente vai direto. Se o DNS do celular não acha o servidor
 * (acontece quando a operadora bloqueia o domínio de alguns CDNs de vídeo), passa a ir por um proxy local
 * que usa DNS seguro (DoH). O navegador já fazia isso; o repasse não fazia, e por isso só alguns vídeos tocavam.
 */
object SafeNet {
    /** Proxy local (com DNS seguro). Ligado pelo RelayService. */
    @Volatile var proxy: Proxy? = null

    private val viaProxy = ConcurrentHashMap.newKeySet<String>()
    private val direct = ConcurrentHashMap.newKeySet<String>()

    fun reset() { viaProxy.clear(); direct.clear() }

    fun open(u: String, report: (String) -> Unit = {}): HttpURLConnection {
        val p = proxy
        if (p != null) {
            val host = try { URL(u).host } catch (e: Exception) { "" }
            if (host.isNotEmpty() && host !in viaProxy && host !in direct) {
                try {
                    InetAddress.getByName(host)
                    direct.add(host)
                } catch (e: UnknownHostException) {
                    viaProxy.add(host)
                    report("O DNS do celular não achou \"$host\"; uso um DNS seguro (DoH) para este servidor.")
                }
            }
            if (host in viaProxy) return URL(u).openConnection(p) as HttpURLConnection
        }
        return URL(u).openConnection() as HttpURLConnection
    }
}
