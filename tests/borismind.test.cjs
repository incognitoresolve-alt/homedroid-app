// BorisMind must never be an open, unauthenticated code-execution endpoint on the LAN.
const assert = require('node:assert');
const fs = require('node:fs');
const src = fs.readFileSync('app/src/main/assets/borismind.py', 'utf8');
const apps = JSON.parse(fs.readFileSync('app/src/main/assets/apps.json', 'utf8'));
const app = apps.find(a => a.id === 'ai-code-studio');

assert.ok(app, 'ai-code-studio missing');
assert.deepStrictEqual(app.run, ['/usr/bin/python3', '/usr/local/lib/homedroid/borismind.py']);
assert.ok(!/base64 -d/.test(app.install), 'srv.py must not be embedded as base64');
for (const line of app.install.split('\n').filter(l => l.includes('pip install'))) {
  for (const cmd of line.split('&&')) {
    const pkgs = cmd.trim().split(/\s+/).slice(2).filter(t => !t.startsWith('-'));
    for (const p of pkgs) assert.match(p.replace(/'/g, ''), /^[\w.-]+==[\w.]+$/, `unpinned pip package: ${p}`);
  }
}
assert.ok(src.includes('def _authed'), 'auth check missing');
assert.ok(src.includes('hmac.compare_digest'), 'token compare must be constant-time');
assert.ok(src.includes('def safe_dir'), 'directory sandbox missing');
assert.ok(/ThreadingHTTPServer\(\(BIND, PORT\)/.test(src), 'bind address must be configurable');
assert.ok(!/"0\.0\.0\.0", 8092/.test(src), 'hard-coded open bind');
assert.ok(/AUTOSTART = os\.environ\.get\("BORISMIND_AUTOSTART", "0"\)/.test(src), 'autonomy must be off by default');
for (const route of ['/ask', '/task', '/auto/start', '/auto/stop']) {
  const i = src.indexOf(`path == "${route}"`) >= 0 ? src.indexOf(`path == "${route}"`) : src.indexOf(`"${route}"`);
  assert.ok(i > src.indexOf('if not self._authed():\n            return self._send(401, json.dumps'), `${route} reachable before auth`);
}
console.log('borismind ok');
