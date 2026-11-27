#!/usr/bin/env bash
# Build APK rilis di laptop (pengganti GitHub Actions selama kuota habis).
# Nomor versi = nomor rilis GitHub terakhir + jumlah commit sesudahnya, jadi APK
# selalu bisa dipasang menimpa versi yang sudah ada di HP.
# Hasil: dist/StraikCam-0.1.<N>.apk
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

LAST_TAG="$(git tag --list 'v0.1.*' | sort -V | tail -1)"
LAST_N="${LAST_TAG#v0.1.}"
SINCE="$(git rev-list --count "$LAST_TAG"..HEAD)"
N=$((LAST_N + SINCE))
if [ "$SINCE" -eq 0 ] || ! git diff --quiet HEAD; then
  N=$((N + 1)) # ada perubahan belum di-commit / sama dengan rilis terakhir: tetap naikkan versi
fi

MODEL="$ROOT/app/src/main/assets/model"
if [ ! -f "$MODEL/README" ]; then
  tmp="$(mktemp -d)"
  curl -fsSL https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip -o "$tmp/m.zip"
  unzip -q "$tmp/m.zip" -d "$tmp"
  mkdir -p "$MODEL" && cp -r "$tmp"/vosk-model-small-en-us-0.15/* "$MODEL/"
  rm -rf "$tmp"
fi

GITHUB_RUN_NUMBER="$N" ./gradlew assembleDebug -q
mkdir -p dist
OUT="dist/StraikCam-0.1.$N.apk"
cp app/build/outputs/apk/debug/app-debug.apk "$OUT"
echo ">> APK: $ROOT/$OUT (versi 0.1.$N)"
