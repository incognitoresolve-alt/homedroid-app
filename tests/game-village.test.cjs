'use strict';
// Game village page: its helpers and language catalogue, and the mock endpoints it uses. The phone's side
// is covered by the Village*Test classes, and by the game's own test against the real server.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const {createMockServer} = require('./dashboard-mock/server.cjs');
const html = fs.readFileSync('app/src/main/assets/dashboard.html', 'utf8').replace(/\r\n/g, '\n');
const a = html.indexOf('// ---- Game village helpers'), b = html.indexOf('// ---- End game village helpers');
const pageStart = html.indexOf('// ---- Game village ---'), pageEnd = html.indexOf("registerPage('village', renderVillage, 5000);");
const names = [...html.slice(a, b).matchAll(/^(?:function|const) (\w+)/gm)].map(m => m[1]).join(',');
const ctx = vm.createContext({});
vm.runInContext(html.slice(a, b) + `\nthis.api = {${names}};`, ctx);
const H = ctx.api, COPY = H.gameVillageCopy, EN = COPY.en, LOCALES = ['en', 'pt-BR', 'ar', 'ru', 'fr'];
const placeholders = text => [...text.matchAll(/\{(\w+)\}/g)].map(m => m[1]).sort().join(',');

test('markers are present and the page is wired into the dashboard', () => {
  assert.ok(a > 0 && b > a && pageStart > b && pageEnd > pageStart);
  assert.match(html, /<a title="Game village" href="#village" data-tab="village">/);
  assert.match(html, /<section data-view="village" class="hidden">/);
  for (const id of ['gvTitle', 'gvSub', 'gvHead', 'gvJoin', 'gvWorks', 'gvHow']) assert.ok(html.includes(`id="${id}"`), id);
  for (const act of ['gvToggle', 'gvAi', 'gvCopyCode', 'gvNewCode', 'gvRemove']) { assert.ok(html.includes(`data-act="${act}"`) || html.includes(`'${act}'`), act); assert.match(html, new RegExp(`\\b${act}\\(`), act); }
  for (const [, icon] of html.slice(pageStart, pageEnd).matchAll(/icon\('(\w+)'\)/g)) assert.ok(html.includes(`<symbol id="i-${icon}"`), icon);
});

test('the catalogues have the same keys and placeholders, and every key is used', () => {
  assert.deepEqual(Object.keys(COPY), LOCALES);
  const keys = Object.keys(EN), code = html.slice(a, pageEnd).replace(/const gameVillageCopy = \{[\s\S]*?\n\};\n/, '');
  for (const locale of LOCALES) {
    assert.deepEqual(Object.keys(COPY[locale]), keys, locale);
    for (const k of keys) assert.equal(placeholders(COPY[locale][k]), placeholders(EN[k]), `${locale}.${k}`);
  }
  for (const k of keys) assert.ok(new RegExp(`\\b(?:c|gvCopy)\\.${k}\\b|'${k}'`).test(code), `unused key ${k}`);
  for (const [, k] of code.matchAll(/\b(?:c|gvCopy)\.(\w+)\b/g)) assert.ok(k in EN, `missing key ${k}`);
  assert.deepEqual(['fr-FR', 'fr', 'pt', 'ar-EG', 'ru', 'de', 'en-US'].map(H.gvLanguage), ['fr', 'fr', 'pt-BR', 'ar', 'ru', 'en', 'en']);
});

test('the summary says what is going on', () => {
  const s = {state: 'running', trouble: '', port: 8820, players: [{online: true}, {online: false}]};
  assert.match(H.gvSummary(s, EN), /1 of 2 players/);
  assert.equal(H.gvSummary({...s, state: 'stopped'}, EN), EN.sumOff);
  assert.match(H.gvSummary({...s, state: 'waiting', trouble: 'port'}, EN), /8820/);
  for (const t of ['wifi', 'port', 'locked', 'data', '']) assert.ok(H.gvSummary({...s, state: 'waiting', trouble: t}, COPY.fr).length > 5, t);
});

test('the phone\'s states and troubles are the ones the page knows', () => {
  const kt = fs.readFileSync('app/src/main/java/dev/homedroid/Village.kt', 'utf8');
  for (const s of Object.keys(H.GV_STATES)) assert.ok(kt.includes(`"${s}"`), s);
  for (const t of Object.keys(H.GV_TROUBLE)) assert.ok(kt.includes(`"${t}"`), t);
});

test('the village starts off, and nothing personal is logged', () => {
  const config = fs.readFileSync('app/src/main/java/dev/homedroid/Config.kt', 'utf8');
  assert.match(config, /getBoolean\("village", false\)/); assert.match(config, /getBoolean\("village_ai", false\)/);
  assert.match(config, /secrets\.put\("village_code"/);
  const kt = ['Village', 'VillageServer', 'VillageCore', 'VillageAnswerCore', 'VillageCryptoCore'].map(n => fs.readFileSync(`app/src/main/java/dev/homedroid/${n}.kt`, 'utf8')).join('\n');
  for (const [, line] of kt.matchAll(/Jobs\.line\((.*)\)/g)) assert.doesNotMatch(line, /\$/, line);
  assert.doesNotMatch(kt, /\bLog\.|println/);
});

test('mock: on, a new code, freeing a place, off', async t => {
  const server = createMockServer({log() {}, delayMs: 1, jobStepMs: 1});
  await new Promise(r => server.listen(0, '127.0.0.1', r)); t.after(() => { server.closeAllConnections(); server.close(); });
  const call = async (route, method = 'GET', body) => {
    const res = await fetch(`http://127.0.0.1:${server.address().port}/api/${route}`, {method, headers: {Authorization: 'Bearer demo', ...(body ? {'Content-Type': 'application/json'} : {})}, body: body && JSON.stringify(body)});
    return {status: res.status, data: await res.json()};
  };
  let r = await call('village');
  assert.equal(r.status, 200); assert.match(r.data.code, /^[0-9A-Z]{4}-[0-9A-Z]{4}-[0-9A-Z]{4}$/); assert.equal(r.data.players.length, 2);
  const code = r.data.code;
  r = await call('village/code', 'POST', {}); assert.notEqual(r.data.code, code);
  r = await call('village/players/2', 'DELETE'); assert.equal(r.data.players.length, 1);
  assert.equal((await call('village/players/2', 'DELETE')).status, 404);
  r = await call('village', 'POST', {enabled: false}); assert.equal(r.data.state, 'stopped'); assert.equal(r.data.code, '');
  assert.equal((await call('village/players/1', 'DELETE')).status, 409);
});
