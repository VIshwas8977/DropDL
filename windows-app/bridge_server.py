"""DropDL Bridge API — tiny stdlib HTTP server powering Android yt-dlp downloads.

Usage:
    python bridge_server.py            # listens on 0.0.0.0:8787
    python bridge_server.py 9000       # custom port

Then in DropDL Android -> Drop Link -> Engine Mode -> Bridge API:
    http://<your-laptop-ip>:8787
"""

from __future__ import annotations

import os
import re
import shutil
import sys
import tempfile
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import yt_dlp

PORT = int(sys.argv[1]) if len(sys.argv) > 1 else 8787
FFMPEG = shutil.which("ffmpeg")


def safe_filename(name: str) -> str:
    cleaned = re.sub(r'[^\w\-. ()]+', "_", name).strip()
    return cleaned[:100] or "video.mp4"


def build_opts(out_dir: str, fmt: str) -> dict:
    opts = {
        "outtmpl": os.path.join(out_dir, "%(title).100s.%(ext)s"),
        "noplaylist": True,
        "quiet": True,
        "no_warnings": True,
        "retries": 3,
    }
    if FFMPEG:
        opts["ffmpeg_location"] = os.path.dirname(FFMPEG)

    if fmt == "mp3":
        if FFMPEG:
            opts["format"] = "bestaudio/best"
            opts["postprocessors"] = [
                {
                    "key": "FFmpegExtractAudio",
                    "preferredcodec": "mp3",
                    "preferredquality": "192",
                }
            ]
        else:
            opts["format"] = "bestaudio[ext=m4a]/bestaudio/best"
    elif fmt == "m4a":
        opts["format"] = "bestaudio[ext=m4a]/bestaudio/best"
    elif fmt == "1080p":
        opts["format"] = "bv*[height<=1080]+ba/b[height<=1080]/best" if FFMPEG else "best[height<=1080]/best"
        if FFMPEG:
            opts["merge_output_format"] = "mp4"
    elif fmt == "720p":
        opts["format"] = "bv*[height<=720]+ba/b[height<=720]/best" if FFMPEG else "best[height<=720]/best"
        if FFMPEG:
            opts["merge_output_format"] = "mp4"
    else:
        opts["format"] = "bv*+ba/b" if FFMPEG else "best"
        if FFMPEG:
            opts["merge_output_format"] = "mp4"
    return opts


class BridgeHandler(BaseHTTPRequestHandler):
    def log_message(self, format: str, *args):
        print(f"[DropDL Bridge] {self.address_string()} - {format % args}", flush=True)

    def do_GET(self):
        parsed = urllib.parse.urlparse(self.path)
        if parsed.path in ("/", "/health"):
            body = b'{"status":"ok","service":"DropDL Bridge","ffmpeg":' + (b"true" if FFMPEG else b"false") + b"}"
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return

        if parsed.path != "/download":
            self.send_error(404, "Not found")
            return

        qs = urllib.parse.parse_qs(parsed.query)
        url = (qs.get("url") or [""])[0].strip()
        fmt = (qs.get("format") or ["best"])[0].strip().lower()
        if not url.startswith(("http://", "https://")):
            self.send_error(400, "Missing or invalid url parameter")
            return

        tmp_dir = tempfile.mkdtemp(prefix="dropdl_")
        try:
            opts = build_opts(tmp_dir, fmt)
            with yt_dlp.YoutubeDL(opts) as ydl:
                ydl.extract_info(url, download=True)

            files = sorted(Path(tmp_dir).glob("*"), key=lambda p: p.stat().st_size, reverse=True)
            if not files or not files[0].is_file():
                self.send_error(500, "No output file generated")
                return

            out_file = files[0]
            file_size = out_file.stat().st_size
            dl_name = safe_filename(out_file.name)
            ext = out_file.suffix.lower()
            mime = {
                ".mp3": "audio/mpeg",
                ".m4a": "audio/mp4",
                ".webm": "video/webm",
                ".mp4": "video/mp4",
            }.get(ext, "application/octet-stream")

            self.send_response(200)
            self.send_header("Content-Type", mime)
            self.send_header("Content-Length", str(file_size))
            self.send_header("Content-Disposition", f'attachment; filename="{dl_name}"')
            self.end_headers()

            with open(out_file, "rb") as f:
                while True:
                    chunk = f.read(64 * 1024)
                    if not chunk:
                        break
                    self.wfile.write(chunk)
        except Exception as exc:
            msg = str(exc).encode("utf-8", errors="replace")[:500]
            try:
                self.send_response(500)
                self.send_header("Content-Type", "text/plain; charset=utf-8")
                self.send_header("Content-Length", str(len(msg)))
                self.end_headers()
                self.wfile.write(msg)
            except Exception:
                pass
        finally:
            shutil.rmtree(tmp_dir, ignore_errors=True)


def main():
    print(f"DropDL Bridge listening on http://0.0.0.0:{PORT} (ffmpeg={'ON' if FFMPEG else 'OFF'})", flush=True)
    server = ThreadingHTTPServer(("0.0.0.0", PORT), BridgeHandler)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
