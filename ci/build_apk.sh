#!/bin/bash
# Builds the unsigned release APK; on failure puts compiler errors into the job summary.
set -uo pipefail
N="${1:-0}"
export VERSION_CODE="$N" VERSION_NAME="0.1.$N"
gradle :app:assembleRelease --no-daemon 2>&1 | tee build.log
rc=${PIPESTATUS[0]}
if [ "$rc" != "0" ]; then
  {
    echo '## Build failed'
    echo '```'
    grep -E '^(e|w): |error:|What went wrong|> ' build.log | sed 's#file:///home/runner/work/[^ ]*/app/src/main/java/com/fortochka/vpn/##' | head -80
    echo '```'
  } >> "$GITHUB_STEP_SUMMARY"
  exit 1
fi
set -e
mkdir -p out
cp app/build/outputs/apk/release/app-release-unsigned.apk "out/Fortochka-unsigned.apk"
echo "0.1.$N" > out/version.txt
cp "$(ls -d "$ANDROID_HOME"/build-tools/*/ | sort -V | tail -1)lib/apksigner.jar" out/apksigner.jar
ls -la out
echo "## APK ready: Fortochka-0.1.$N" >> "$GITHUB_STEP_SUMMARY"
