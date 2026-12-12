#!/usr/bin/env node
'use strict';

/* Execute le vrai selftest.js de l'APK dans jsdom, avec un pont AtelierNative
   en memoire et un fetch qui simule le proxy. Valide la logique du selftest et
   l'adhesion aux API du JS avant de dependre d'une installation sur l'appareil. */

const fs = require('fs');
const path = require('path');
const assert = require('assert');
const { JSDOM } = require('jsdom');

const ROOT = path.join(__dirname, '..');
const ASSETS = path.join(ROOT, 'apk', 'assets');
const SCRIPTS = ['core.js', 'tasks.js', 'workspace.js', 'indexer.js', 'agent.js', 'plugins.js', 'ui.js'];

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

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

async function waitFor(fn, label, timeout) {
  const start = Date.now();
  while (Date.now() - start < (timeout || 15000)) {
    try {
      const v = await fn();
      if (v) return v;
    } catch (e) { /* retente */ }
    await sleep(30);
  }
  throw new Error('Delai depasse : ' + (label || 'condition'));
}

function streamResponse(text) {
  const bytes = new TextEncoder().encode(text);
  let sent = false;
  return {
    ok: true,
    status: 200,
    headers: { get: () => 'text/event-stream' },
    body: {
      getReader() {
        return {
          read: async () => {
            if (sent) return { done: true, value: undefined };
            sent = true;
            return { done: false, value: bytes };
          },
          cancel: async () => {}
        };
      }
    },
    text: async () => text,
    json: async () => JSON.parse(text)
  };
}

function jsonResponse(obj) {
  const text = JSON.stringify(obj);
  return {
    ok: true,
    status: 200,
    headers: { get: () => 'application/json' },
    text: async () => text,
    json: async () => JSON.parse(text)
  };
}

function memoryBridge(reports) {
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
  function hasChildren(p) {
    const pre = p + '/';
    for (const f of files.keys()) if (f.startsWith(pre)) return true;
    for (const d of dirs) if (d.startsWith(pre)) return true;
    return false;
  }
  return {
    workspaceName: () => 'Espace Atelier',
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
      if (dirs.has(p) && !hasChildren(p)) { dirs.delete(p); return true; }
      return false;
    },
    proxyBase: () => 'http://127.0.0.1:9/tok',
    info: () => JSON.stringify({ version: 'test', journalPort: 1, proxyPort: 9, webview: 'jsdom', selftest: true }),
    report: (text) => { reports.push(text); }
  };
}

(async () => {
  const html = fs.readFileSync(path.join(ASSETS, 'index.html'), 'utf8');
  const dom = new JSDOM(html, {
    url: 'http://127.0.0.1:8788/',
    runScripts: 'outside-only',
    pretendToBeVisual: true
  });
  const w = dom.window;
  const errors = [];
  const reports = [];
  const proxied = [];

  w.addEventListener('error', (e) => errors.push(e.error || e.message));
  w.confirm = () => true;
  w.alert = () => {};
  w.TextEncoder = global.TextEncoder;
  w.TextDecoder = global.TextDecoder;
  w.AtelierNative = memoryBridge(reports);
  w.fetch = async (input) => {
    const raw = String(input);
    let target = raw;
    if (raw.startsWith('http://127.0.0.1:9/tok?')) {
      const at = raw.indexOf('url=');
      target = decodeURIComponent(raw.slice(at + 4));
      proxied.push(target);
    }
    if (/\/mock\/v1\/models$/.test(target)) {
      return jsonResponse({ object: 'list', data: [{ id: 'atelier-selftest', object: 'model' }] });
    }
    if (/\/mock\/v1\/stream$/.test(target)) {
      return streamResponse('event: tick\ndata: 1\n\ndata: 2\n\ndata: 3\n\n');
    }
    throw new Error('fetch inattendu : ' + target);
  };

  for (const name of SCRIPTS) {
    w.eval(fs.readFileSync(path.join(ASSETS, 'js', name), 'utf8'));
  }
  w.document.dispatchEvent(new w.Event('DOMContentLoaded'));

  const A = w.Atelier;
  await test('demarrage de la page stagee', async () => {
    const booted = await waitFor(() => A.ready, 'Atelier.ready');
    assert.strictEqual(booted, true);
    assert.strictEqual(A.Workspace.mode, 'native');
  });

  w.eval(fs.readFileSync(path.join(ASSETS, 'native', 'selftest.js'), 'utf8'));
  await test('le selftest publie un verdict', async () => {
    const text = await waitFor(() => reports[0], 'rapport du selftest');
    assert.ok(text.startsWith('VERDICT=OK'), 'verdict non OK :\n' + text);
    const bad = text.split('\n').filter((l) => l.startsWith('FAIL') || l.startsWith('     '));
    assert.deepStrictEqual(bad, []);
    assert.ok(text.split('\n').filter((l) => l.startsWith('OK ')).length >= 12);
  });

  await test('le selftest a bien passe par le proxy', () => {
    assert.ok(proxied.some((u) => /\/mock\/v1\/models$/.test(u)), 'models non proxifie');
    assert.ok(proxied.some((u) => /\/mock\/v1\/stream$/.test(u)), 'stream non proxifie');
  });

  await test('le selftest nettoie son espace', () => {
    const state = JSON.parse(w.AtelierNative.list());
    assert.ok(!state.files.some((f) => f.path.startsWith('.selftest/')));
    assert.ok(!state.dirs.some((d) => d.path.startsWith('.selftest')));
  });

  await test('aucune erreur JS non capturee', () => {
    assert.deepStrictEqual(errors, []);
  });

  console.log(passed + ' ok, ' + failed + ' echec(s)');
  dom.window.close();
  process.exit(failed ? 1 : 0);
})().catch((e) => {
  console.error('ERREUR FATALE', e);
  process.exit(2);
});
