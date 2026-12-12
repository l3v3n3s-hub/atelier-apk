#!/usr/bin/env node
'use strict';

/*
 * E2E reel : page Atelier stagee dans jsdom, vrai ProxyServer Java de l'APK,
 * vrai llama-server OpenAI-compatible (HTP ou CPU). Verifie le ping, le
 * streaming SSE et le chemin non-stream a travers le proxy, sans mock.
 *
 * Prérequis : llama-server joignable sur LLM_BASE (defaut 8092).
 * Lance par tests/e2e-inference.sh.
 */

const fs = require('fs');
const path = require('path');
const assert = require('assert');
const { JSDOM } = require('jsdom');
const { spawn } = require('child_process');

const ROOT = path.join(__dirname, '..');
const ASSETS = path.join(ROOT, 'apk', 'assets');
const SCRIPTS = ['core.js', 'tasks.js', 'workspace.js', 'indexer.js', 'agent.js', 'plugins.js'];
const LLM_BASE = process.env.LLM_BASE || 'http://127.0.0.1:8092/v1';
const ANDROID_JAR = process.env.ANDROID_JAR || path.join(process.env.HOME, 'apkforge/toolchain/android.jar');
const APP_CLASSES = process.env.APP_CLASSES;
const TEST_CLASSES = process.env.TEST_CLASSES;

let passed = 0;
let failed = 0;

async function test(name, fn) {
  try {
    await fn();
    passed++;
    console.log('ok   ' + name);
  } catch (e) {
    failed++;
    console.log('FAIL ' + name);
    console.log('     ' + (e && e.message ? e.message : String(e)));
  }
}

function memoryBridge(reports, getProxyBase) {
  const files = new Map();
  const dirs = new Set();
  function norm(p) {
    const parts = String(p || '').replace(/\\/g, '/').split('/').filter((s) => s && s !== '.');
    if (parts.includes('..')) throw new Error('hors espace');
    return parts.join('/');
  }
  function parents(p) {
    const parts = p.split('/');
    let cur = '';
    for (let i = 0; i < parts.length - 1; i++) {
      cur = cur ? cur + '/' + parts[i] : parts[i];
      dirs.add(cur);
    }
  }
  return {
    workspaceName: () => 'Espace E2E',
    list() {
      const out = { files: [], dirs: [], truncated: false };
      for (const [p, v] of files) out.files.push({ path: p, size: v.length, mtime: 1 });
      for (const d of dirs) out.dirs.push({ path: d, mtime: 1 });
      return JSON.stringify(out);
    },
    exists(p) {
      try { p = norm(p); } catch (e) { return false; }
      return files.has(p) || dirs.has(p);
    },
    readText(p, max) {
      p = norm(p);
      if (!files.has(p)) return null;
      const text = files.get(p);
      return max ? text.slice(0, max) : text;
    },
    writeText(p, text) {
      p = norm(p);
      if (!p) return false;
      parents(p);
      files.set(p, String(text));
      return true;
    },
    mkdir(p) {
      p = norm(p);
      if (!p) return false;
      parents(p);
      dirs.add(p);
      return true;
    },
    remove(p) {
      p = norm(p);
      if (files.has(p)) { files.delete(p); return true; }
      if (dirs.has(p)) { dirs.delete(p); return true; }
      return false;
    },
    proxyBase: () => getProxyBase(),
    info: () => JSON.stringify({ version: 'e2e', journalPort: 0, proxyPort: 0, webview: 'jsdom', selftest: false }),
    report: (text) => { reports.push(text); }
  };
}

function startProxy() {
  return new Promise((resolve, reject) => {
    const cp = spawn('java', ['-cp', [ANDROID_JAR, APP_CLASSES, TEST_CLASSES].join(':'), 'com.atelier.app.ProxyServe'], {
      stdio: ['pipe', 'pipe', 'pipe']
    });
    let out = '';
    let err = '';
    let done = false;
    const timer = setTimeout(() => {
      if (!done) {
        done = true;
        cp.kill('SIGKILL');
        reject(new Error('ProxyServe n’a pas publié PROXY= — stderr: ' + err.slice(0, 500)));
      }
    }, 15000);
    cp.stdout.on('data', (d) => {
      out += d.toString();
      const m = out.match(/PROXY=(\S+)/);
      if (m && !done) {
        done = true;
        clearTimeout(timer);
        resolve({ cp: cp, base: m[1] });
      }
    });
    cp.stderr.on('data', (d) => { err += d.toString(); });
    cp.on('exit', (code) => {
      if (!done) {
        done = true;
        clearTimeout(timer);
        reject(new Error('ProxyServe a quitté (' + code + ') — stderr: ' + err.slice(0, 500)));
      }
    });
  });
}

async function stopProxy(p) {
  try { p.cp.stdin.end(); } catch (e) { /* ignore */ }
  try { p.cp.kill('SIGTERM'); } catch (e) { /* ignore */ }
  await new Promise((resolve) => {
    const timer = setTimeout(resolve, 2000);
    p.cp.on('exit', () => { clearTimeout(timer); resolve(); });
  });
}

(async () => {
  assert.ok(APP_CLASSES && TEST_CLASSES, 'APP_CLASSES et TEST_CLASSES requis');
  assert.ok(fs.existsSync(path.join(ASSETS, 'js', 'core.js')), 'assets non stages');
  const reports = [];
  let proxy = null;
  let proxyBase = '';
  let dom = null;
  const calls = [];
  try {
    proxy = await startProxy();
    proxyBase = proxy.base;

    const html = fs.readFileSync(path.join(ASSETS, 'index.html'), 'utf8');
    dom = new JSDOM(html, { url: 'http://127.0.0.1:8788/', runScripts: 'outside-only', pretendToBeVisual: true });
    const w = dom.window;
    w.confirm = () => true;
    w.alert = () => {};
    w.TextEncoder = global.TextEncoder;
    w.TextDecoder = global.TextDecoder;
    w.AbortController = global.AbortController;
    w.AbortSignal = global.AbortSignal;
    w.Headers = global.Headers;
    w.Request = global.Request;
    w.Response = global.Response;
    w.AtelierNative = memoryBridge(reports, () => proxyBase);
    w.fetch = (input, init) => {
      calls.push(String(input));
      return globalThis.fetch(input, init);
    };
    for (const name of SCRIPTS) {
      w.eval(fs.readFileSync(path.join(ASSETS, 'js', name), 'utf8'));
    }
    const A = w.Atelier;

    const cfg = A.loadConfig();
    cfg.endpoints = [{ id: 'e2e', name: 'llama-server', baseUrl: LLM_BASE, apiKey: '' }];
    cfg.activeEndpoint = 'e2e';
    cfg.streaming = true;
    cfg.toolmode = 'none';
    cfg.confirmwrites = false;
    cfg.yolo = false;
    cfg.failover = false;
    cfg.maxiters = 1;
    cfg.selfcritique = false;
    cfg.autocontext = false;
    cfg.queryexpand = false;
    cfg.historyturns = 2;
    cfg.contextwindow = 2048;
    cfg.maxtokens = 192;
    cfg.temp = 0;
    cfg.timeout = 60000;
    A.saveConfig(cfg);

    await test('ping reel a travers le ProxyServer', async () => {
      const res = await A.Agent.ping(cfg.endpoints[0], cfg);
      assert.strictEqual(res.ok, true, res.error || 'ping en echec');
      assert.ok(res.models.length >= 1, 'aucun modele');
      assert.ok(res.ms >= 0);
      cfg.chatModel = res.models[0];
      A.saveConfig(cfg);
      console.log('     modele : ' + cfg.chatModel + ' (' + res.ms + ' ms)');
    });

    await test('chat streaming reel a travers le proxy', async () => {
      let streamed = '';
      const started = Date.now();
      const res = await A.Agent.chat(
        [{ role: 'user', content: 'Reponds uniquement par le mot bonjour.' }],
        cfg,
        {
          onStatus: () => {},
          onDelta: (d) => { streamed += d; },
          onToolStart: () => {},
          onToolResult: () => {},
          onTrace: () => {},
          onCritique: () => {},
          confirmWrite: async () => false
        },
        { signal: new AbortController().signal }
      );
      const ms = Date.now() - started;
      assert.ok(res.content && res.content.length > 0, 'contenu vide');
      assert.strictEqual(streamed, res.content);
      assert.ok(ms < 60000, 'trop lent : ' + ms + ' ms');
      console.log('     ' + JSON.stringify(res.content.trim().slice(0, 80)) + ' en ' + ms + ' ms');
    });

    await test('chat non-stream reel a travers le proxy', async () => {
      cfg.streaming = false;
      A.saveConfig(cfg);
      const res = await A.Agent.chat(
        [{ role: 'user', content: 'Reponds uniquement par le mot merci.' }],
        cfg,
        { onStatus: () => {}, onDelta: () => {}, onToolStart: () => {}, onToolResult: () => {} },
        { signal: new AbortController().signal }
      );
      assert.ok(res.content && res.content.length > 0, 'contenu vide');
    });

    await test('toutes les requetes sont passees par le proxy', () => {
      assert.ok(calls.length >= 3, 'trop peu d’appels : ' + calls.length);
      const direct = calls.filter((u) => u.indexOf(proxyBase + '?url=') !== 0);
      assert.deepStrictEqual(direct, [], 'appels hors proxy : ' + direct.join(', '));
      const chatCalls = calls.filter((u) => decodeURIComponent(u).indexOf('/v1/chat/completions') !== -1);
      assert.ok(chatCalls.length >= 2, 'appels chat non proxifies');
      assert.ok(calls.some((u) => decodeURIComponent(u).indexOf(LLM_BASE + '/models') !== -1), 'ping non proxifie');
    });

    await test('aucune erreur JS non capturee', () => {
      assert.deepStrictEqual(reports, []);
    });
  } finally {
    if (dom) dom.window.close();
    if (proxy) await stopProxy(proxy);
  }

  console.log(passed + ' ok, ' + failed + ' echec(s)');
  process.exit(failed ? 1 : 0);
})().catch((e) => {
  console.error('ERREUR FATALE', e && e.stack ? e.stack : e);
  process.exit(2);
});
