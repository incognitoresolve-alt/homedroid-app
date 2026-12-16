import ast
import base64
import glob
import hmac
import json
import operator
import os
import re
import secrets
import sqlite3
import subprocess
import threading
import time
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

DB = os.environ.get("BORISMIND_DB", "/var/lib/ai-code-studio/borismind.db")
WORKDIR = os.environ.get("BORISMIND_WORKDIR", "/media/ProjetsCode")
LLM_BASE = os.environ.get("BORISMIND_LLM_BASE", "http://127.0.0.1:8091/v1").rstrip("/")
LLM_MODEL = os.environ.get("BORISMIND_MODEL", "gemma-4-e2b_q4_0-it")
AIDER = os.environ.get("BORISMIND_AIDER", "/var/lib/ai-code-studio/venv/bin/aider")
INTERVAL = float(os.environ.get("BORISMIND_INTERVAL", "30"))
MAX_ATTEMPTS = int(os.environ.get("BORISMIND_MAX_ATTEMPTS", "3"))
BUDGET = int(os.environ.get("BORISMIND_BUDGET", "100"))
SELF_DIRECT = os.environ.get("BORISMIND_SELF_DIRECT", "1") not in ("0", "false", "")
AUTOSTART = os.environ.get("BORISMIND_AUTOSTART", "0") not in ("0", "false", "")
GOAL = os.environ.get("BORISMIND_GOAL", "").strip()
BIND = os.environ.get("BORISMIND_BIND", "0.0.0.0")
PORT = int(os.environ.get("BORISMIND_PORT", "8092"))
TOKEN_FILE = os.environ.get("BORISMIND_TOKEN_FILE", "/var/lib/ai-code-studio/token")
MAX_QUEUE = int(os.environ.get("BORISMIND_MAX_QUEUE", "50"))
MAX_BODY = 64 * 1024
MAX_PROMPT = 8000
MODES = ("chat", "code")

os.makedirs(os.path.dirname(DB), exist_ok=True)
os.makedirs(WORKDIR, exist_ok=True)



def load_token():
    t = os.environ.get("BORISMIND_TOKEN", "").strip()
    if t:
        return t
    try:
        t = open(TOKEN_FILE).read().strip()
    except OSError:
        t = ""
    if len(t) < 16:
        t = secrets.token_urlsafe(24)
        fd = os.open(TOKEN_FILE, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(fd, "w") as f:
            f.write(t + "\n")
    os.chmod(TOKEN_FILE, 0o600)
    return t


TOKEN = load_token()
ROOT = os.path.realpath(WORKDIR)
_fails = {}
_lock = threading.Lock()


def safe_dir(directory):
    """Retourne un dossier situé dans WORKDIR, sinon None (pas de sortie du dossier projets)."""
    d = os.path.realpath(os.path.join(ROOT, directory or "."))
    if d != ROOT and not d.startswith(ROOT + os.sep):
        return None
    return d if os.path.isdir(d) else None


def too_many_fails(ip):
    now = time.time()
    with _lock:
        hits = [t for t in _fails.get(ip, []) if now - t < 60]
        _fails[ip] = hits
        return len(hits) >= 5


def note_fail(ip):
    with _lock:
        _fails.setdefault(ip, []).append(time.time())


_state = {"running": AUTOSTART, "done": 0, "failed": 0, "last": "", "last_result": "", "started": 0}


def key():
    k = (os.environ.get("LLAMA_API_KEY") or os.environ.get("HOMEDROID_AI_KEY") or "").strip()
    if k:
        return k
    for d in glob.glob("/proc/[0-9]*"):
        try:
            if b"llama-server" not in open(d + "/cmdline", "rb").read():
                continue
            for kv in open(d + "/environ", "rb").read().split(b"\0"):
                if kv.startswith(b"LLAMA_API_KEY="):
                    return kv[len(b"LLAMA_API_KEY="):].decode()
        except Exception:
            pass
    return ""


def db():
    c = sqlite3.connect(DB, timeout=30)
    c.execute("PRAGMA journal_mode=WAL")
    c.execute("PRAGMA busy_timeout=30000")
    return c


def init():
    c = db()
    try:
        c.execute("CREATE VIRTUAL TABLE IF NOT EXISTS kb USING fts5(t,c,s)")
    except sqlite3.OperationalError:
        c.execute("CREATE TABLE IF NOT EXISTS kb(t TEXT, c TEXT, s TEXT)")
    c.execute(
        "CREATE TABLE IF NOT EXISTS tasks("
        "id INTEGER PRIMARY KEY AUTOINCREMENT, prompt TEXT, mode TEXT DEFAULT 'chat', "
        "dir TEXT, status TEXT DEFAULT 'queued', result TEXT, attempts INTEGER DEFAULT 0, "
        "created REAL, updated REAL)"
    )
    c.commit()
    c.close()


def remember(t, c, s):
    if not (t or c):
        return
    try:
        d = db()
        d.execute("INSERT INTO kb(t,c,s) VALUES(?,?,?)", (str(t)[:200], str(c)[:4000], str(s)))
        d.commit()
        d.close()
    except Exception:
        pass


def recall(q, n=3):
    words = [w for w in re.findall(r"\w{3,}", q)][:8]
    if not words:
        return ""
    rows = []
    try:
        d = db()
        try:
            rows = d.execute(
                "SELECT t,c,s FROM kb WHERE kb MATCH ? LIMIT ?", (" OR ".join(words), n)
            ).fetchall()
        except Exception:
            rows = d.execute(
                "SELECT t,c,s FROM kb WHERE c LIKE ? LIMIT ?", ("%" + words[0] + "%", n)
            ).fetchall()
        d.close()
    except Exception:
        rows = []
    return "\n".join("[%s?%s]: %s" % (r[2], r[0], r[1]) for r in rows)


def llm(messages, max_tokens=512, timeout=180):
    body = json.dumps({"model": LLM_MODEL, "max_tokens": max_tokens, "messages": messages}).encode()
    bases = [LLM_BASE]
    for alt in ("http://127.0.0.1:8091/v1", "http://127.0.0.1:8090/v1"):
        if alt not in bases:
            bases.append(alt)
    last = None
    for base in bases:
        req = urllib.request.Request(
            base + "/chat/completions",
            data=body,
            headers={"Content-Type": "application/json", "Authorization": "Bearer " + key()},
        )
        try:
            with urllib.request.urlopen(req, timeout=timeout) as r:
                return json.loads(r.read().decode())["choices"][0]["message"]["content"]
        except Exception as e:
            last = e
    raise last


def code_agent(prompt, directory):
    d = safe_dir(directory)
    if d is None:
        return "Dossier refusé : il doit être dans " + ROOT
    env = os.environ.copy()
    env["OPENAI_API_BASE"] = LLM_BASE
    env["OPENAI_API_KEY"] = key() or "none"
    try:
        out = subprocess.run(
            [AIDER, "--yes", "--no-auto-commits", "--no-git",
             "--model", "openai/" + LLM_MODEL, "--openai-api-base", LLM_BASE,
             "--message", prompt],
            cwd=d, env=env, capture_output=True, text=True, timeout=600,
        )
        return (out.stdout or "") + (("\n" + out.stderr) if out.stderr else "")
    except Exception as e:
        return "Agent code indisponible: " + str(e)


def answer(prompt, mode="chat", directory=None):
    if mode == "code":
        return code_agent(prompt, directory)
    ctx = recall(prompt)
    msg = ("Mémoire:\n" + ctx + "\n\nQuestion: " + prompt) if ctx else prompt
    try:
        return llm([{"role": "user", "content": msg}])
    except Exception as e:
        return "Local AI indisponible (port 8090/8091): " + str(e)


_OPS = {
    ast.Add: operator.add, ast.Sub: operator.sub, ast.Mult: operator.mul,
    ast.Div: operator.truediv, ast.Pow: operator.pow, ast.Mod: operator.mod,
    ast.FloorDiv: operator.floordiv, ast.USub: operator.neg, ast.UAdd: operator.pos,
}


def _ev(node):
    if isinstance(node, ast.Constant) and isinstance(node.value, (int, float)):
        return node.value
    if isinstance(node, ast.BinOp):
        return _OPS[type(node.op)](_ev(node.left), _ev(node.right))
    if isinstance(node, ast.UnaryOp):
        return _OPS[type(node.op)](_ev(node.operand))
    raise ValueError("non évaluable")


def proof(q, a):
    r = []
    expr = r"(?<![\w.])([0-9]+(?:\.[0-9]+)?(?:\s*[+\-*/%]\s*[0-9]+(?:\.[0-9]+)?)+)(?![\w.])"
    for e in re.findall(expr, q):
        try:
            r.append("Math: %s = %s" % (e.strip(), _ev(ast.parse(e.strip(), mode="eval").body)))
        except Exception as ex:
            r.append("Math: %s -> %s" % (e.strip(), ex))
    for i, c in enumerate(re.findall(r"```(?:python|py)\s*(.*?)```", a, re.S), 1):
        try:
            compile(c, "<bm>", "exec")
            r.append("AST #%d: OK" % i)
        except SyntaxError as e:
            r.append("AST #%d: Erreur L%s" % (i, e.lineno))
    return ("\n\n=== PREUVE BORISMIND ===\n" + "\n".join(r)) if r else ""


def queued_count():
    d = db()
    n = d.execute("SELECT count(*) FROM tasks WHERE status IN ('queued','running')").fetchone()[0]
    d.close()
    return n


def enqueue(prompt, mode="chat", directory=None):
    if queued_count() >= MAX_QUEUE:
        return None
    d = db()
    d.execute(
        "INSERT INTO tasks(prompt,mode,dir,status,created,updated) VALUES(?,?,?,?,?,?)",
        (prompt, mode, directory or WORKDIR, "queued", time.time(), time.time()),
    )
    d.commit()
    tid = d.execute("SELECT last_insert_rowid()").fetchone()[0]
    d.close()
    return tid


def next_task():
    d = db()
    row = d.execute(
        "SELECT id,prompt,mode,dir,attempts FROM tasks WHERE status='queued' ORDER BY id LIMIT 1"
    ).fetchone()
    if row:
        d.execute("UPDATE tasks SET status='running', updated=? WHERE id=?", (time.time(), row[0]))
        d.commit()
    d.close()
    return row


def finish(tid, status, result):
    d = db()
    d.execute("UPDATE tasks SET status=?, result=?, updated=? WHERE id=?", (status, str(result)[:8000], time.time(), tid))
    d.commit()
    d.close()


def requeue(tid, status):
    d = db()
    d.execute("UPDATE tasks SET status=?, attempts=attempts+1, updated=? WHERE id=?", (status, time.time(), tid))
    d.commit()
    d.close()


def tasks(limit=50):
    d = db()
    rows = d.execute(
        "SELECT id,status,mode,attempts,updated,substr(prompt,1,120),substr(coalesce(result,''),1,400) "
        "FROM tasks ORDER BY id DESC LIMIT ?", (limit,)
    ).fetchall()
    d.close()
    return [
        {"id": r[0], "status": r[1], "mode": r[2], "attempts": r[3], "updated": r[4],
         "prompt": r[5], "result": r[6]}
        for r in rows
    ]


def self_direct(last_q, last_a):
    try:
        sug = llm(
            [{"role": "user", "content": (
                "Tu es BorisMind, un agent autonome. Propose UNE seule prochaine tâche "
                "courte et concrète (une ligne, à l'impératif) utile pour le projet. "
                "Contexte: " + last_q[:300] + " | Résultat: " + last_a[:400]
            )}],
            max_tokens=80, timeout=60,
        ).strip().splitlines()
        if sug and 0 < len(sug[0]) < 200:
            enqueue(sug[0], "chat")
    except Exception:
        pass


def worker():
    while True:
        if not _state["running"]:
            time.sleep(2)
            continue
        row = next_task()
        if not row:
            time.sleep(max(1.0, min(INTERVAL, 5)))
            continue
        tid, prompt, mode, directory, attempts = row
        try:
            res = answer(prompt, mode, directory)
            finish(tid, "done", res)
            remember(prompt, res, "BorisMind")
            _state["done"] += 1
            _state["last"] = prompt[:160]
            _state["last_result"] = str(res)[:400]
            if SELF_DIRECT and _state["done"] + _state["failed"] < BUDGET:
                self_direct(prompt, str(res))
        except Exception as e:
            if attempts + 1 >= MAX_ATTEMPTS:
                finish(tid, "failed", e)
                _state["failed"] += 1
            else:
                requeue(tid, "queued")
        time.sleep(1)


class H(BaseHTTPRequestHandler):
    server_version = "BorisMind/2.0"

    def _send(self, code, body, ctype="application/json;charset=utf-8", cookie=None):
        data = body.encode() if isinstance(body, str) else body
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("X-Frame-Options", "DENY")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("Referrer-Policy", "no-referrer")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Security-Policy",
                         "default-src 'self'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; frame-ancestors 'none'")
        if cookie is not None:
            self.send_header("Set-Cookie", "bm=%s; Path=/; HttpOnly; SameSite=Strict; Max-Age=2592000" % cookie)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def _body(self):
        try:
            n = int(self.headers.get("Content-Length", 0) or 0)
        except ValueError:
            n = 0
        if n > MAX_BODY:
            return None
        raw = self.rfile.read(n).decode(errors="replace") if n > 0 else "{}"
        try:
            d = json.loads(raw or "{}")
        except Exception:
            return {}
        return d if isinstance(d, dict) else {}

    def _authed(self):
        given = ""
        auth = self.headers.get("Authorization", "")
        if auth.startswith("Bearer "):
            given = auth[7:].strip()
        else:
            for part in self.headers.get("Cookie", "").split(";"):
                k, _, v = part.strip().partition("=")
                if k == "bm":
                    given = v
        return bool(given) and hmac.compare_digest(given.encode(), TOKEN.encode())

    def _prompt(self, d):
        prompt = str(d.get("prompt") or "").strip()[:MAX_PROMPT]
        mode = d.get("mode", "chat")
        return prompt, (mode if mode in MODES else "chat"), d.get("dir")

    def do_GET(self):
        path = urllib.parse.urlparse(self.path).path
        if path == "/health" and not self._authed():
            return self._send(200, json.dumps({"ok": True}))
        if not self._authed():
            return self._send(401 if path != "/" else 200, LOGIN, "text/html;charset=utf-8")
        if path == "/health":
            return self._send(200, json.dumps({
                "ok": True, "autonomy": _state["running"], "done": _state["done"],
                "failed": _state["failed"], "last": _state["last"],
                "queue": queued_count(),
            }))
        if path == "/tasks":
            return self._send(200, json.dumps(tasks()))
        return self._send(200, PAGE, "text/html;charset=utf-8")

    def do_POST(self):
        path = urllib.parse.urlparse(self.path).path
        ip = self.client_address[0]
        d = self._body()
        if d is None:
            return self._send(413, json.dumps({"error": "requête trop grosse"}))
        if path == "/login":
            if too_many_fails(ip):
                return self._send(429, json.dumps({"error": "trop d'essais, attendez 1 minute"}))
            given = str(d.get("token") or "").strip()
            if given and hmac.compare_digest(given.encode(), TOKEN.encode()):
                return self._send(200, json.dumps({"ok": True}), cookie=TOKEN)
            note_fail(ip)
            return self._send(401, json.dumps({"error": "code incorrect"}))
        if not self._authed():
            return self._send(401, json.dumps({"error": "connexion requise"}))
        if path == "/ask":
            prompt, mode, directory = self._prompt(d)
            if not prompt:
                return self._send(400, json.dumps({"error": "prompt vide"}))
            res = answer(prompt, mode, directory)
            remember(prompt, res, "BorisMind")
            return self._send(200, res + proof(prompt, res), "text/plain;charset=utf-8")
        if path in ("/task", "/enqueue"):
            prompt, mode, directory = self._prompt(d)
            if not prompt:
                return self._send(400, json.dumps({"error": "prompt vide"}))
            if mode == "code" and safe_dir(directory) is None:
                return self._send(400, json.dumps({"error": "dossier hors de " + ROOT}))
            tid = enqueue(prompt, mode, directory)
            if tid is None:
                return self._send(429, json.dumps({"error": "file pleine (%d tâches)" % MAX_QUEUE}))
            return self._send(200, json.dumps({"id": tid}))
        if path == "/auto/start":
            _state["running"] = True
            _state["started"] = time.time()
            if not tasks(1) and GOAL:
                enqueue(GOAL, "chat")
            return self._send(200, json.dumps({"autonomy": True}))
        if path == "/auto/stop":
            _state["running"] = False
            return self._send(200, json.dumps({"autonomy": False}))
        return self._send(404, json.dumps({"error": "route inconnue"}))

    def log_message(self, *a):
        pass


PAGE = """<!doctype html><html lang=fr><head><meta charset=utf-8>
<meta name=viewport content="width=device-width,initial-scale=1"><title>BorisMind</title>
<style>body{font-family:system-ui;background:#0d1117;color:#eee;padding:20px;max-width:820px;margin:auto}
textarea,input,select{width:100%;background:#161b22;color:#fff;border:1px solid #30363d;border-radius:8px;padding:8px;margin:4px 0}
button{background:#238636;color:#fff;border:0;border-radius:8px;padding:10px 16px;font-weight:600;cursor:pointer;margin:4px 4px 4px 0}
pre{white-space:pre-wrap;background:#161b22;padding:12px;border-radius:8px;min-height:60px}#h{color:#58a6ff;margin:8px 0}</style></head><body>
<h2>BorisMind · IA &amp; Code Auto-Apprenant (100% local)</h2>
<p id=h>...</p>
<select id=m><option value=chat>Chat &amp; preuve</option><option value=code>Agent Code (Aider)</option></select>
<input id=d value="." aria-label="Sous-dossier de /media/ProjetsCode">
<textarea id=q rows=3 placeholder="Votre demande..."></textarea>
<button onclick="send()">Envoyer</button>
<button onclick="task()">Ajouter à la file autonome</button>
<button onclick="auto(1)">Démarrer l'autonomie</button>
<button onclick="auto(0)">Arrêter</button>
<pre id=o></pre>
<script>
const $=id=>document.getElementById(id);
async function send(){o.innerText='...';let r=await fetch('/ask',{method:'POST',body:JSON.stringify({prompt:$('q').value,mode:$('m').value,dir:$('d').value})});o.innerText=await r.text()}
async function task(){let r=await fetch('/task',{method:'POST',body:JSON.stringify({prompt:$('q').value,mode:$('m').value,dir:$('d').value})});o.innerText=(await r.json()).id?'Tâche ajoutée à la file.':'';health()}
async function auto(v){await fetch('/auto/'+(v?'start':'stop'),{method:'POST'});health()}
async function health(){try{let h=await (await fetch('/health')).json();$('h').innerText=(h.autonomy?'Autonomie ACTIVE':'Autonomie arrêtée')+' · terminées: '+h.done+' · échecs: '+h.failed+' · file: '+h.queue+(h.last?' · dernière: '+h.last:'')}catch(e){$('h').innerText='?'}}
health();setInterval(health,5000);
</script></body></html>"""

LOGIN = """<!doctype html><html lang=fr><head><meta charset=utf-8>
<meta name=viewport content="width=device-width,initial-scale=1"><title>BorisMind · connexion</title>
<style>body{font-family:system-ui;background:#0d1117;color:#eee;padding:20px;max-width:420px;margin:auto}
input{width:100%;background:#161b22;color:#fff;border:1px solid #30363d;border-radius:8px;padding:10px;font-size:16px}
button{background:#238636;color:#fff;border:0;border-radius:8px;padding:12px 16px;font-weight:600;margin-top:8px;width:100%}</style></head><body>
<h2>BorisMind</h2><p>Entrez le code d'accès (voir le journal du module dans Homedroid : ligne « Code d'accès »).</p>
<form id=f><input id=t type=password autocomplete=current-password aria-label="Code d'accès" required>
<button id=b>Se connecter</button></form><p id=e role=alert></p>
<script>
f.onsubmit=async ev=>{ev.preventDefault();b.disabled=true;e.innerText='';
try{let r=await fetch('/login',{method:'POST',body:JSON.stringify({token:t.value})});
if(r.ok){location.href='/'}else{e.innerText=(await r.json()).error||'Erreur'}}catch(x){e.innerText='Serveur injoignable'}
b.disabled=false}
</script></body></html>"""


if __name__ == "__main__":
    init()
    if GOAL and not tasks(1):
        enqueue(GOAL, "chat")
    threading.Thread(target=worker, daemon=True).start()
    print("BorisMind : http://%s:%d  ·  Code d'accès : %s" % (BIND, PORT, TOKEN), flush=True)
    ThreadingHTTPServer((BIND, PORT), H).serve_forever()
