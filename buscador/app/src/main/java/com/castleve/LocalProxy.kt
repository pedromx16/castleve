package com.castleve

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory

/**
 * Proxy HTTP/HTTPS mínimo em 127.0.0.1. O WebView manda tudo para ele e ele só resolve o nome
 * com o DNS escolhido (DnsResolver) e liga os dois lados. O HTTPS passa por túnel (CONNECT):
 * o certificado continua sendo checado pelo próprio WebView, o proxy não vê o conteúdo.
 */
class LocalProxy {
    private var server: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool(ThreadFactory { r ->
        Thread(r, "castleve-proxy").apply { isDaemon = true }
    })

    val port: Int get() = server?.localPort ?: 0

    @Synchronized
    fun start(): Int {
        server?.let { return it.localPort }
        val s = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        server = s
        pool.execute {
            while (!s.isClosed) {
                try {
                    val c = s.accept()
                    pool.execute { handle(c) }
                } catch (e: Exception) {
                    break
                }
            }
        }
        return s.localPort
    }

    @Synchronized
    fun stop() {
        try { server?.close() } catch (e: Exception) { }
        server = null
    }

    private fun handle(client: Socket) {
        var remote: Socket? = null
        try {
            client.soTimeout = 30000
            val cin = BufferedInputStream(client.getInputStream())
            val cout = client.getOutputStream()
            val head = readHead(cin) ?: return
            val lines = head.split("\r\n")
            val parts = lines[0].split(" ")
            if (parts.size < 3) return
            val method = parts[0]
            val target = parts[1]

            if (method.equals("CONNECT", true)) {
                val host = target.substringBeforeLast(':')
                val port = target.substringAfterLast(':', "443").toIntOrNull() ?: 443
                remote = connect(host, port)
                cout.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
                cout.flush()
                pipe(client, cin, remote, remote.getInputStream(), remote.getOutputStream(), cout)
            } else {
                val url = URL(target)
                val port = if (url.port > 0) url.port else 80
                remote = connect(url.host, port)
                val path = (if (url.path.isNullOrEmpty()) "/" else url.path) + (url.query?.let { "?$it" } ?: "")
                val req = StringBuilder("$method $path ${parts[2]}\r\n")
                var hasHost = false
                for (l in lines.drop(1)) {
                    if (l.isEmpty()) continue
                    val k = l.substringBefore(':').trim().lowercase()
                    if (k == "proxy-connection" || k == "connection" || k == "keep-alive") continue
                    if (k == "host") hasHost = true
                    req.append(l).append("\r\n")
                }
                if (!hasHost) req.append("Host: ${url.host}\r\n")
                req.append("Connection: close\r\n\r\n")
                val rout = remote.getOutputStream()
                rout.write(req.toString().toByteArray())
                rout.flush()
                pipe(client, cin, remote, remote.getInputStream(), rout, cout)
            }
        } catch (e: Exception) {
            // Falha de DNS/conexão: responde 502 para o WebView mostrar a própria página de erro.
            try {
                client.getOutputStream().write("HTTP/1.1 502 Bad Gateway\r\nConnection: close\r\nContent-Length: 0\r\n\r\n".toByteArray())
            } catch (x: Exception) { }
        } finally {
            try { remote?.close() } catch (e: Exception) { }
            try { client.close() } catch (e: Exception) { }
        }
    }

    private fun connect(host: String, port: Int): Socket {
        var last: Exception? = null
        for (addr in DnsResolver.resolve(host)) {
            val s = Socket()
            try {
                s.connect(InetSocketAddress(addr, port), 10000)
                s.tcpNoDelay = true
                s.soTimeout = 0
                return s
            } catch (e: Exception) {
                last = e
                try { s.close() } catch (x: Exception) { }
            }
        }
        throw last ?: java.net.UnknownHostException(host)
    }

    /** Copia nos dois sentidos até um lado fechar. */
    private fun pipe(
        client: Socket, cin: InputStream,
        remote: Socket, rin: InputStream, rout: OutputStream, cout: OutputStream,
    ) {
        client.soTimeout = 0
        val up = pool.submit(Runnable {
            try { copy(cin, rout) } catch (e: Exception) { }
            try { remote.shutdownOutput() } catch (e: Exception) { }
        })
        try { copy(rin, cout) } catch (e: Exception) { }
        try { client.shutdownOutput() } catch (e: Exception) { }
        try { up.get(2, java.util.concurrent.TimeUnit.SECONDS) } catch (e: Exception) { }
    }

    private fun copy(i: InputStream, o: OutputStream) {
        val buf = ByteArray(16 * 1024)
        while (true) {
            val n = i.read(buf)
            if (n < 0) break
            o.write(buf, 0, n)
            o.flush()
        }
    }

    /** Lê o cabeçalho (até a linha em branco), byte a byte, sem passar do que é cabeçalho. */
    private fun readHead(i: InputStream): String? {
        val b = ByteArrayOutputStream()
        var last4 = 0
        while (b.size() < 65536) {
            val c = i.read()
            if (c < 0) return null
            b.write(c)
            last4 = (last4 shl 8) or c
            if (last4 == 0x0D0A0D0A) break
        }
        return b.toString("ISO-8859-1").trimEnd('\r', '\n')
    }
}
