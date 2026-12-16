#!/usr/bin/env python3
"""
Conversor do Cast Leve (roda no PC).

O app do celular manda o link do vídeo para cá; o PC baixa, converte para H.264 + AAC em MPEG-TS
(o mesmo formato que o espelhamento já usa e a TV toca) e serve em http://IP-DO-PC:8780/s/<id>.ts.
O celular então manda esse endereço para a TV e pode ser fechado: quem segura o vídeo é o PC.

Precisa de: Python 3.8+ e ffmpeg/ffprobe no PATH. Só biblioteca padrão.
Uso:  python castleve_pc.py            (porta 8780)
      python castleve_pc.py --encoder h264_nvenc     (placa NVIDIA; também h264_qsv, h264_amf)
"""
import argparse
import ipaddress
import json
import secrets
import shutil
import socket
import subprocess
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs

ARGS = None
SESSIONS = {}          # id -> dict(url, referer, cookie, ua, created)
LOCK = threading.Lock()
SESSION_TTL = 6 * 3600
OK_PROFILES = {"baseline", "constrained baseline", "main", "high"}


def log(*a):
    print(time.strftime("%H:%M:%S"), *a, flush=True)


def lan_ip():
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("10.255.255.255", 1))
        return s.getsockname()[0]
    except Exception:
        return "127.0.0.1"
    finally:
        s.close()


def header_args(sess):
    """Cookie/Referer/User-Agent que o site pediu: a TV não os envia, o PC sim."""
    out = []
    if sess.get("ua"):
        out += ["-user_agent", sess["ua"]]
    h = ""
    if sess.get("referer"):
        h += "Referer: %s\r\n" % sess["referer"]
    if sess.get("cookie"):
        h += "Cookie: %s\r\n" % sess["cookie"]
    if h:
        out += ["-headers", h]
    return out


def probe(sess):
    """Devolve (codec, profile, pix_fmt, altura) do vídeo, ou None se não conseguir ler."""
    cmd = ["ffprobe", "-v", "error", "-select_streams", "v:0",
           "-show_entries", "stream=codec_name,profile,pix_fmt,height",
           "-of", "json"] + header_args(sess) + ["-i", sess["url"]]
    try:
        r = subprocess.run(cmd, capture_output=True, timeout=25)
        s = json.loads(r.stdout or b"{}").get("streams", [])
        if not s:
            return None
        s = s[0]
        return (s.get("codec_name"), (s.get("profile") or "").lower(),
                s.get("pix_fmt"), int(s.get("height") or 0))
    except Exception as e:
        log("ffprobe falhou:", e)
        return None


def can_copy_video(info):
    """H.264 comum, 8 bits, até 1080p: não precisa recodificar (poupa CPU)."""
    if not info:
        return False
    codec, profile, pix, h = info
    return codec == "h264" and profile in OK_PROFILES and pix == "yuv420p" and 0 < h <= 1080


def build_cmd(sess):
    info = probe(sess)
    copy = can_copy_video(info)
    log("vídeo de origem:", info, "->", "copia o vídeo" if copy else "recodifica o vídeo")
    cmd = ["ffmpeg", "-hide_banner", "-loglevel", "error", "-nostdin"]
    cmd += header_args(sess)
    cmd += ["-reconnect", "1", "-reconnect_streamed", "1", "-reconnect_delay_max", "5",
            "-i", sess["url"], "-map", "0:v:0", "-map", "0:a:0?", "-sn", "-dn"]
    if copy:
        cmd += ["-c:v", "copy"]
    else:
        enc = ARGS.encoder
        cmd += ["-c:v", enc]
        # TV de 32" HD: 720p é o bastante e alivia o PC.
        cmd += ["-vf", "scale=-2:'min(720,ih)',format=yuv420p"]
        if enc == "libx264":
            cmd += ["-preset", "veryfast", "-crf", "23", "-maxrate", "4M", "-bufsize", "8M"]
        else:
            cmd += ["-b:v", "3M", "-maxrate", "4M", "-bufsize", "8M"]
        cmd += ["-profile:v", "high", "-level", "4.0", "-g", "50"]
    # Áudio sempre AAC estéreo: AC3, Opus e afins são os que mais deixam a TV muda.
    cmd += ["-c:a", "aac", "-b:a", "160k", "-ac", "2", "-ar", "48000"]
    cmd += ["-f", "mpegts", "-muxdelay", "0", "pipe:1"]
    return cmd


def is_private(addr):
    try:
        ip = ipaddress.ip_address(addr.split("%")[0])
        return ip.is_private or ip.is_loopback
    except ValueError:
        return False


def clean_sessions():
    now = time.time()
    with LOCK:
        for k in [k for k, v in SESSIONS.items() if now - v["created"] > SESSION_TTL]:
            del SESSIONS[k]


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.0"

    def log_message(self, fmt, *a):
        pass

    def _json(self, code, obj):
        body = json.dumps(obj).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_HEAD(self):
        self.do_GET()

    def do_GET(self):
        if not is_private(self.client_address[0]):
            self.send_error(403)
            return
        u = urlparse(self.path)
        if u.path == "/ping":
            self._json(200, {"ok": True, "ffmpeg": bool(shutil.which("ffmpeg"))})
        elif u.path == "/preparar":
            self.preparar(parse_qs(u.query))
        elif u.path.startswith("/s/"):
            self.stream(u.path[3:].split(".")[0])
        else:
            self.send_error(404)

    def preparar(self, q):
        url = (q.get("url") or [""])[0]
        if urlparse(url).scheme not in ("http", "https"):
            self._json(400, {"erro": "link inválido"})
            return
        if not shutil.which("ffmpeg"):
            self._json(500, {"erro": "ffmpeg não encontrado no PC"})
            return
        clean_sessions()
        sid = secrets.token_urlsafe(8)
        with LOCK:
            SESSIONS[sid] = {
                "url": url,
                "referer": (q.get("ref") or [""])[0],
                "cookie": (q.get("cookie") or [""])[0],
                "ua": (q.get("ua") or [""])[0],
                "created": time.time(),
            }
        host = self.headers.get("Host") or "%s:%d" % (lan_ip(), ARGS.port)
        log("pedido de", self.client_address[0], "->", url[:100])
        self._json(200, {"stream": "http://%s/s/%s.ts" % (host, sid)})

    def stream(self, sid):
        with LOCK:
            sess = SESSIONS.get(sid)
        if not sess:
            self.send_error(404)
            return
        self.send_response(200)
        self.send_header("Content-Type", "video/mp2t")
        self.send_header("Cache-Control", "no-cache")
        self.send_header("transferMode.dlna.org", "Streaming")
        self.send_header("contentFeatures.dlna.org",
                         "DLNA.ORG_OP=00;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000")
        self.end_headers()
        if self.command == "HEAD":
            return
        log("a TV", self.client_address[0], "pediu o vídeo; iniciando ffmpeg")
        p = subprocess.Popen(build_cmd(sess), stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        threading.Thread(target=lambda: [log("ffmpeg:", l.decode(errors="replace").strip())
                                         for l in p.stderr], daemon=True).start()
        try:
            while True:
                chunk = p.stdout.read(64 * 1024)
                if not chunk:
                    break
                self.wfile.write(chunk)
        except (BrokenPipeError, ConnectionResetError, OSError):
            log("a TV fechou a conexão")
        finally:
            if p.poll() is None:
                p.kill()
            p.wait()
            log("conversão encerrada")


def main():
    global ARGS
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=8780)
    ap.add_argument("--encoder", default="libx264",
                    choices=["libx264", "h264_nvenc", "h264_qsv", "h264_amf"])
    ARGS = ap.parse_args()
    if not shutil.which("ffmpeg") or not shutil.which("ffprobe"):
        print("ffmpeg/ffprobe não encontrados. No Windows: winget install Gyan.FFmpeg (e reabra o terminal).")
        sys.exit(1)
    srv = ThreadingHTTPServer(("0.0.0.0", ARGS.port), Handler)
    srv.daemon_threads = True
    print("Conversor Cast Leve ligado.")
    print("No app (Ajustes > Conversor no PC) digite:  %s:%d" % (lan_ip(), ARGS.port))
    print("Deixe esta janela aberta enquanto a TV estiver tocando. Ctrl+C para sair.")
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
