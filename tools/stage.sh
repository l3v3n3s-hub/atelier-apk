#!/data/data/com.termux/files/usr/bin/bash
# Copie l'UI depuis ~/atelier (source unique) vers apk/assets, puis ajoute les
# fichiers natifs. apk/assets est regenerable : ne jamais y editer a la main.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
WEB="${ATELIER_WEB:-$HOME/atelier}"
SCRIPTS="core.js tasks.js workspace.js indexer.js agent.js plugins.js ui.js"

test -f "$WEB/index.html" || { echo "source introuvable : $WEB/index.html" >&2; exit 1; }
for f in $SCRIPTS; do
  test -f "$WEB/js/$f" || { echo "script manquant : $WEB/js/$f" >&2; exit 1; }
done
test -f "$ROOT/apk/native-assets/selftest.js" || { echo "selftest natif manquant" >&2; exit 1; }

grep -q '<script src="js/core.js"></script>' "$WEB/index.html" || {
  echo "index.html ne charge pas js/core.js : refus de stager" >&2; exit 1;
}

rm -rf "$ROOT/apk/assets"
mkdir -p "$ROOT/apk/assets/js" "$ROOT/apk/assets/native"
cp "$WEB/index.html" "$ROOT/apk/assets/index.html"
for f in $SCRIPTS; do cp "$WEB/js/$f" "$ROOT/apk/assets/js/$f"; done
cp "$ROOT"/apk/native-assets/* "$ROOT/apk/assets/native/"

echo "assets stages : index.html, $SCRIPTS, native/selftest.js"
