#!/data/data/com.termux/files/usr/bin/bash
# Verification complete : tests web de ~/atelier, stage, tests JVM du code natif,
# build signe, puis controle du contenu et de la signature de l'APK.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
AJ="$HOME/apkforge/toolchain/android.jar"
OUT="$HOME/usr/tmp/atelier-apk-test"
APK="${1:-$HOME/storage/downloads/atelier.apk}"
export NODE_PATH="${NODE_PATH:-$HOME/usr/tmp/apptest/node_modules}"

test -f "$AJ" || { echo "android.jar introuvable : $AJ" >&2; exit 1; }

echo "== tests web (~/atelier)"
bash "$HOME/atelier/tests/run.sh"

echo "== stage des assets"
bash "$ROOT/tools/stage.sh"

echo "== selftest de l'APK (jsdom, pont en memoire)"
node "$ROOT/tests/selftest.test.js"

rm -rf "$OUT"
mkdir -p "$OUT/classes" "$OUT/tests"

echo "== compilation de l'app"
javac -source 8 -target 8 -Xlint:-options -encoding UTF-8 \
  -cp "$AJ" -d "$OUT/classes" \
  "$ROOT"/apk/java/com/atelier/app/*.java

echo "== compilation des tests"
javac -source 8 -target 8 -Xlint:-options -encoding UTF-8 \
  -cp "$AJ:$OUT/classes" -d "$OUT/tests" \
  "$ROOT"/tests/*.java

for t in AssetsTest NativeFsTest ProxyServerTest; do
  echo "== $t"
  java -cp "$AJ:$OUT/classes:$OUT/tests" "com.atelier.app.$t"
done

echo "== build"
bash "$ROOT/tools/build.sh" "$APK"

echo "== verification de l'APK"
python3 "$HOME/apkforge/apkforge" "$APK" --verify

unzip -l "$APK" > "$OUT/list.txt"
for f in classes.dex resources.arsc AndroidManifest.xml \
         assets/index.html assets/js/core.js assets/js/tasks.js \
         assets/js/workspace.js assets/js/indexer.js assets/js/agent.js \
         assets/js/plugins.js assets/js/ui.js assets/native/selftest.js \
         res/mipmap-anydpi-v26/ic_launcher.xml; do
  if ! grep -q " $f\$" "$OUT/list.txt"; then
    echo "manquant dans l'APK : $f" >&2
    exit 1
  fi
done

aapt2 dump badging "$APK" > "$OUT/badging.txt"
grep -q "application-label:'Atelier'" "$OUT/badging.txt" || {
  echo "label Atelier absent" >&2; exit 1; }
grep -q "launchable-activity: name='com.atelier.app.MainActivity'" "$OUT/badging.txt" || {
  echo "activite de lancement absente" >&2; exit 1; }
grep -q "minSdkVersion:'29'" "$OUT/badging.txt" || {
  echo "minSdk different de 29" >&2; exit 1; }
grep -q "targetSdkVersion:'33'" "$OUT/badging.txt" || {
  echo "targetSdk different de 33" >&2; exit 1; }
grep -q "uses-permission: name='android.permission.INTERNET'" "$OUT/badging.txt" || {
  echo "permission INTERNET absente" >&2; exit 1; }

echo "TOUT OK — APK : $APK"
