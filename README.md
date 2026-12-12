# Atelier — APK Android

APK de l'application Atelier. L'UI et le backend JS ne sont **pas recopiés** : ils
viennent de `~/atelier` (source unique) et sont stagés dans `apk/assets` par
`tools/stage.sh`. Le code natif ajoute ce que le navigateur ne peut pas faire :

- workspace natif dans le stockage privé de l'app (`files/workspace`), exposé au JS
  par le pont `AtelierNative` ;
- exports dans `Download/Atelier/` par MediaStore (Termux ne lit pas `Android/data`) ;
- proxy CORS local avec streaming SSE (LM Studio a CORS désactivé par défaut) ;
- sélecteur de fichiers Android (`ACTION_GET_CONTENT`) avec copie dans le workspace.

## Build

```bash
bash tools/build.sh                      # -> ~/storage/downloads/atelier.apk
bash tools/build.sh /chemin/sortie.apk
```

## Vérification

```bash
bash tests/run.sh
```

Enchaîne : 35 tests web de `~/atelier` (20 core + 15 UI), stage des assets, 5 tests
jsdom sur le vrai `selftest.js`, tests JVM (14 routage assets, 30 `NativeFs`,
14 `ProxyServer`), build signé, contrôle du contenu, du badging (label, activité,
SDK, INTERNET) et de la signature — 98 contrôles.

## E2E inférence

```bash
bash tests/e2e-inference.sh
LLM_BASE=http://127.0.0.1:8092/v1 bash tests/e2e-inference.sh
```

Lance le vrai `ProxyServer` Java, charge l'Atelier stagé dans jsdom avec le pont
natif, puis teste ping, streaming SSE et non-stream contre un `llama-server`
OpenAI-compatible déjà démarré (b13104 HTP0 mesuré : ping 86 ms, `"Bonjour."` en
2,5 s). Distinct du mock interne du selftest : ici le réseau et le proxy sont réels.

## Limites

Pas de moteur d'inférence embarqué : l'app est un client OpenAI-compatible et passe par
son proxy local. Les vérifications device-only (MediaStore, file chooser, presse-papiers,
scan, rotation) et les points restants sont listés dans « Reste à faire » de
`~/projets/atelier-apk.md`.

## Installation

Manuelle, depuis le gestionnaire de fichiers Android : l'APK doit être dans
`~/storage/downloads` (stockage partagé). `apkforge --install` est interdit ici :
il passe par `termux-share`, absent sur cet appareil, et bloque indéfiniment.

## Selftest sur l'appareil

```bash
am start -S -n com.atelier.app/.MainActivity --ez selftest true
curl http://127.0.0.1:8797/_state
```

Attendu : `VERDICT=OK` suivi des contrôles (boot, DOM, workspace natif, traversal,
localStorage, IndexedDB, panneau, proxy JSON, SSE).

## Architecture

| Fichier | Rôle |
|---|---|
| `apk/java/com/atelier/app/MainActivity.java` | WebView, interception des assets, pont `AtelierNative`, sélecteur de fichiers, injection du selftest |
| `apk/java/com/atelier/app/NativeFs.java` | espace fichiers confiné (chemins normalisés, taille bornée), java.io pur |
| `apk/java/com/atelier/app/ProxyServer.java` | proxy CORS/SSE local à jeton, java.net pur |
| `apk/java/com/atelier/app/LogServer.java` | journal HTTP 8797, `/_state`, mocks du selftest |
| `apk/java/com/atelier/app/Downloads.java` | exports MediaStore `Download/Atelier/` |
| `apk/native-assets/selftest.js` | contrôles injectés uniquement par l'APK |

Le mode natif du JS est dans `~/atelier/js/workspace.js` (branche `native`) ; le
proxy est activé par `Atelier.installNativeFetch()` dans `~/atelier/js/core.js`.
