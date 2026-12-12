#!/data/data/com.termux/files/usr/bin/bash
# Build signe de l'APK. Sortie par defaut dans le stockage partage : c'est le
# seul endroit d'ou le gestionnaire de fichiers Android peut installer l'APK.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="${1:-$HOME/storage/downloads/atelier.apk}"

bash "$ROOT/tools/stage.sh"
python3 "$HOME/apkforge/apkforge" "$ROOT/apk" -o "$OUT" --clean
echo "APK signe : $OUT"
