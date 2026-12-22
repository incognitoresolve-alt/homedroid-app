#!/usr/bin/env python3
"""Lanceur Universel Multi-OS (Windows, macOS, Linux, Android) pour le Portail Homedroid."""
import http.server, socketserver, webbrowser, platform

PORT = 8080
HTML = f"""<!doctype html><html lang="fr"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Homedroid Universal Hub ({platform.system()})</title>
<style>body{{font-family:system-ui;background:#0b0f14;color:#e6edf3;padding:24px;max-width:800px;margin:auto}}
.card{{background:#161b22;border:1px solid #30363d;border-radius:12px;padding:16px;margin-bottom:12px}}
a{{color:#58a6ff;font-weight:600;text-decoration:none;font-size:1.05rem}}</style></head><body>
<h1>Homedroid Universal Suite · {platform.system()} ({platform.machine()})</h1>
<div class="card"><a href="http://127.0.0.1:8800" onclick="this.href='http://'+location.hostname+':8800'">1. Panneau Principal (Port 8800)</a></div>
<div class="card"><a href="http://127.0.0.1:8099" onclick="this.href='http://'+location.hostname+':8099'">2. Universal Device Turbo & Auto-Diagnostic (Port 8099)</a></div>
<div class="card"><a href="http://127.0.0.1:8097" onclick="this.href='http://'+location.hostname+':8097'">3. Trading Suite Pro Multi-Courtiers (Ports 8097 / 8098)</a></div>
<div class="card"><a href="http://127.0.0.1:8094" onclick="this.href='http://'+location.hostname+':8094'">4. Bitcoin Solo (Port 8094)</a></div>
<div class="card"><a href="http://127.0.0.1:8093" onclick="this.href='http://'+location.hostname+':8093'">5. Studio Cinéma 3D/2D & Atelier Facile (Port 8093)</a></div>
<div class="card"><a href="http://127.0.0.1:8092" onclick="this.href='http://'+location.hostname+':8092'">6. Claude & Claude Code Local (Port 8092)</a></div>
</body></html>"""

class H(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        self.send_response(200); self.send_header("Content-Type","text/html;charset=utf-8"); self.end_headers()
        self.wfile.write(HTML.encode("utf-8"))
    def log_message(self, *a): pass

if __name__ == "__main__":
    print(f"Portail Universel actif sur http://127.0.0.1:{PORT} ({platform.system()} {platform.machine()})")
    with socketserver.TCPServer(("0.0.0.0", PORT), H) as s:
        s.serve_forever()