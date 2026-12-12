/* Selftest de l'APK : injecte par MainActivity quand l'intent --ez selftest true
   est recu. Ne s'execute jamais dans le navigateur : index.html ne le charge pas.
   Publie VERDICT=OK|FAIL dans le journal natif, lisible par curl 8797/_state. */
(function () {
  'use strict';

  var lines = [];
  function ok(name, cond) { lines.push((cond ? 'OK ' : 'FAIL ') + name); }
  function sleep(ms) { return new Promise(function (r) { setTimeout(r, ms); }); }
  function waitFor(fn, timeout) {
    var start = Date.now();
    return new Promise(function (resolve) {
      (function loop() {
        var v = false;
        try { v = fn(); } catch (e) { v = false; }
        if (v) return resolve(true);
        if (Date.now() - start > timeout) return resolve(false);
        setTimeout(loop, 100);
      })();
    });
  }
  function report() {
    var verdict = lines.every(function (l) { return l.indexOf('OK ') === 0; }) ? 'OK' : 'FAIL';
    var text = 'VERDICT=' + verdict + '\n' + lines.join('\n');
    try { AtelierNative.report(text); } catch (e) {
      try { console.log(text); } catch (e2) { /* ignore */ }
    }
  }
  function note(e) {
    lines.push('     ' + (e && e.message ? e.message : String(e)));
  }

  (async function () {
    var ready = await waitFor(function () {
      return window.Atelier && Atelier.ui && Atelier.app;
    }, 10000);
    ok('boot', ready);
    if (!ready) { report(); return; }

    try {
      ok('dom-composer', !!document.getElementById('composer'));
      ok('dom-dock', document.querySelectorAll('.dock-btn').length === 5);
      ok('dom-panels', document.querySelectorAll('.panel').length === 5);
      ok('bridge', !!window.AtelierNative && typeof AtelierNative.list === 'function');

      if (Atelier.Workspace.mode !== 'native') await Atelier.Workspace.connectFolder();
      ok('workspace-native', Atelier.Workspace.mode === 'native');
      ok('workspace-label', Atelier.Workspace.label() === 'Appareil');

      await Atelier.Workspace.writeText('.selftest/probe.txt', 'atelier-selftest');
      ok('fs-read', (await Atelier.Workspace.readText('.selftest/probe.txt')) === 'atelier-selftest');
      await Atelier.Workspace.mkdir('.selftest/vide');
      ok('fs-mkdir', await Atelier.Workspace.exists('.selftest/vide'));
      var traversal = false;
      try { await Atelier.Workspace.readText('../interdit'); } catch (e) { traversal = true; }
      ok('fs-traversal', traversal);
      try {
        AtelierNative.remove('.selftest/probe.txt');
        AtelierNative.remove('.selftest/vide');
        AtelierNative.remove('.selftest');
      } catch (e) { /* nettoyage best effort */ }
      var entries = await Atelier.Workspace.entries(true);
      ok('fs-list', Array.isArray(entries.files) && Array.isArray(entries.dirs));

      try {
        localStorage.setItem('atelier.selftest', '1');
        ok('localstorage', localStorage.getItem('atelier.selftest') === '1');
        localStorage.removeItem('atelier.selftest');
      } catch (e) { ok('localstorage', false); note(e); }

      try {
        await Atelier.Idb.open();
        await Atelier.Idb.set('selftest', { v: 1 });
        var v = await Atelier.Idb.get('selftest');
        ok('indexeddb', !!(v && v.v === 1));
        await Atelier.Idb.del('selftest');
      } catch (e) { ok('indexeddb', false); note(e); }

      try {
        Atelier.ui.openPanel('files');
        var panel = document.querySelector('.panel[data-panel="files"]');
        ok('ui-panel', !!(panel && panel.classList.contains('open')));
        Atelier.ui.closeAllPanels();
      } catch (e) { ok('ui-panel', false); note(e); }

      var info = {};
      try { info = JSON.parse(AtelierNative.info() || '{}'); } catch (e) { info = {}; }
      ok('info', !!info.journalPort);

      if (info.journalPort) {
        var base = 'http://127.0.0.1:' + info.journalPort;
        try {
          var models = await Atelier.Api.listModels({ baseUrl: base + '/mock/v1', apiKey: '' });
          ok('proxy-api', models.models.length === 1 && models.models[0] === 'atelier-selftest');
        } catch (e) { ok('proxy-api', false); note(e); }
        try {
          var res = await fetch(base + '/mock/v1/stream', {
            headers: { 'Content-Type': 'application/json' }
          });
          var reader = res.body.getReader();
          var dec = new TextDecoder();
          var text = '';
          while (true) {
            var chunk = await reader.read();
            if (chunk.done) break;
            text += dec.decode(chunk.value, { stream: true });
          }
          var count = (text.match(/data:/g) || []).length;
          ok('proxy-sse', count >= 3);
          if (count < 3) lines.push('     evenements: ' + count);
        } catch (e) { ok('proxy-sse', false); note(e); }
      }
    } catch (e) {
      lines.push('FAIL exception');
      note(e);
    }
    report();
  })();
})();
