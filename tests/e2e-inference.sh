#!/data/data/com.termux/files/usr/bin/bash
# E2E inference : vrai ProxyServer Java + vrai llama-server.
#
#   bash tests/e2e-inference.sh
#   LLM_BASE=http://127.0.0.1:8092/v1 bash tests/e2e-inference.sh
#
# Le serveur doit deja tourner ; ce script ne le lance pas.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
AJ="$HOME/apkforge/toolchain/android.jar"
OUT="$HOME/usr/tmp/atelier-e2e"
LLM_BASE="${LLM_BASE:-http://127.0.0.1:8092/v1}"
HEALTH="${LLM_BASE%/v1}/health"
export NODE_PATH="${NODE_PATH:-$HOME/usr/tmp/apptest/node_modules}"

test -f "$AJ" || { echo "android.jar introuvable : $AJ" >&2; exit 1; }
curl -fsS -m 5 "$HEALTH" > /dev/null || {
  echo "llama-server absent sur $HEALTH — lancer :" >&2
  echo "  bash ~/llm-kernel/llm serve Qwen3-0.6B-Q4_0.gguf 8092" >&2
  exit 1
}

echo "== stage des assets"
bash "$ROOT/tools/stage.sh"

echo "== compilation app + ProxyServe"
rm -rf "$OUT"
mkdir -p "$OUT/classes" "$OUT/tests"
javac -source 8 -target 8 -Xlint:-options -encoding UTF-8 \
  -cp "$AJ" -d "$OUT/classes" \
  "$ROOT"/apk/java/com/atelier/app/*.java
javac -source 8 -target 8 -Xlint:-options -encoding UTF-8 \
  -cp "$AJ:$OUT/classes" -d "$OUT/tests" \
  "$ROOT"/tests/ProxyServe.java

echo "== e2e contre $LLM_BASE"
export ANDROID_JAR="$AJ" APP_CLASSES="$OUT/classes" TEST_CLASSES="$OUT/tests" LLM_BASE
node "$ROOT/tests/e2e-inference.test.js"
