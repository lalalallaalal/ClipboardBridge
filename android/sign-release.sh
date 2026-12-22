#!/bin/bash
# Signs the release APK with the distribution key and writes dist/ClipboardBridge-Galaxy.apk.
# Asks for the key's password and creates the key the first time. The password is never shown, stored or logged.
#
#   ./gradlew :app:assembleRelease && ./sign-release.sh
#
# --upgrade-from-debug also writes dist/upgrade-from-debug.apk: install it once over an app that was signed with this
# computer's debug key, so its pairing and history survive the change of key. Do not publish that file.
set -euo pipefail
cd "$(dirname "$0")"

key=${CLIPBOARDBRIDGE_KEY:-$HOME/.android/clipboardbridge-release.jks}
out=${CLIPBOARDBRIDGE_DIST:-../dist}
apk=app/build/outputs/apk/release/app-release.apk
studio="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
[ -z "${JAVA_HOME:-}" ] && [ -d "$studio" ] && export JAVA_HOME=$studio
keytool=${JAVA_HOME:+$JAVA_HOME/bin/}keytool
apksigner=$(ls -d "${ANDROID_HOME:-$HOME/Library/Android/sdk}"/build-tools/*/apksigner | sort -V | tail -1)
sign() { "$apksigner" "$@" 2> >(grep -vE '^WARNING: |^$' >&2); }

[ -f "$apk" ] || { echo "먼저 ./gradlew :app:assembleRelease 를 실행하세요."; exit 1; }

if [ -f "$key" ]; then
  read -rsp "배포용 키의 비밀번호: " KEY_PASS; echo
else
  echo "배포용 키를 새로 만듭니다: $key"
  echo "비밀번호를 잊으면 이 앱을 업데이트할 수 없습니다. 비밀번호 관리 앱에 먼저 적어 두세요."
  read -rsp "새 비밀번호 (12자 이상, 화면에 보이지 않습니다): " KEY_PASS; echo
  [ ${#KEY_PASS} -ge 12 ] || { echo "12자보다 짧습니다. 다시 실행해 주세요."; exit 1; }
  read -rsp "한 번 더 입력: " again; echo
  [ "$KEY_PASS" = "$again" ] || { echo "두 번 입력한 값이 다릅니다. 다시 실행해 주세요."; exit 1; }
  unset again
fi
export KEY_PASS

if [ ! -f "$key" ]; then
  mkdir -p "$(dirname "$key")"
  (umask 077; "$keytool" -genkeypair -keystore "$key" -alias clipboardbridge -keyalg RSA -keysize 4096 -validity 10950 \
    -dname "CN=ClipboardBridge" -storepass:env KEY_PASS -keypass:env KEY_PASS 2>/dev/null)
  echo "키를 만들었습니다."
fi

"$keytool" -list -keystore "$key" -alias clipboardbridge -storepass:env KEY_PASS >/dev/null 2>&1 || {
  echo "비밀번호가 맞지 않습니다. 다시 실행해 주세요."; exit 1; }

mkdir -p "$out"
sign sign --ks "$key" --ks-key-alias clipboardbridge --ks-pass env:KEY_PASS --v4-signing-enabled false \
  --out "$out/ClipboardBridge-Galaxy.apk" "$apk"

if [ "${1:-}" = --upgrade-from-debug ]; then
  lineage=$(mktemp -d)/lineage
  sign rotate --out "$lineage" \
    --old-signer --ks "$HOME/.android/debug.keystore" --ks-key-alias androiddebugkey --ks-pass pass:android \
    --new-signer --ks "$key" --ks-key-alias clipboardbridge --ks-pass env:KEY_PASS
  sign sign --min-sdk-version 29 --v1-signing-enabled false --v2-signing-enabled false --v4-signing-enabled false \
    --ks "$key" --ks-key-alias clipboardbridge --ks-pass env:KEY_PASS \
    --lineage "$lineage" --rotation-min-sdk-version 28 --out "$out/upgrade-from-debug.apk" "$apk"
  rm -r "$(dirname "$lineage")"
fi
unset KEY_PASS

echo "완료: $(cd "$out" && pwd)"
sign verify --min-sdk-version 29 --print-certs "$out/ClipboardBridge-Galaxy.apk" | grep -E 'DN|SHA-256'
