#!/usr/bin/env bash
# Real Android virtual-device smoke, not a replacement for Wi-Fi Direct/physical-device tests.
set -euo pipefail
fail() {
  message="Android install/launch smoke failed at line $1"
  echo "::error title=Android runtime smoke::$message"
  adb logcat -d -s AndroidRuntime:E > android-runtime.log || true
  exit 1
}
trap 'fail $LINENO' ERR
adb install -r release/app-release.apk
adb shell am start -W -n com.aem.store/.MainActivity | tee android-launch.txt
grep -q 'Status: ok' android-launch.txt
# Wait for the Capacitor WebView/React mount; process existence alone is not UI readiness.
#
# Two different things can go wrong here and they mean opposite things:
#   * the process is gone          -> a real crash, fail immediately with the trace;
#   * uiautomator cannot dump yet  -> it reports "could not get idle state" while the
#                                     WebView is still painting, which is a timing flake,
#                                     not a broken build. Retry that, do not abort.
ready=0
for attempt in $(seq 1 12); do
  if ! adb shell pidof com.aem.store > /dev/null; then
    echo '::error title=Android runtime smoke::com.aem.store is not running after launch'
    adb logcat -d -s AndroidRuntime:E > android-runtime.log || true
    cat android-runtime.log || true
    exit 1
  fi
  if adb shell uiautomator dump /sdcard/aem-window.xml > /dev/null 2>&1 \
      && adb pull /sdcard/aem-window.xml android-window.xml > /dev/null 2>&1; then
    if grep -qE 'text="(AEM|AEM Store|Home|Your software)' android-window.xml; then ready=1; break; fi
  else
    echo "UI dump not ready yet (attempt $attempt/12); the WebView is still painting"
  fi
  sleep 2
done
if [ "$ready" -ne 1 ]; then
  echo '::error title=Android runtime smoke::Accessible Store UI was not detected in 12 attempts'
  adb logcat -d -s AndroidRuntime:E > android-runtime.log || true
  cat android-runtime.log || true
  exit 1
fi
# Reinstall the SAME signed APK over itself; this does not establish cross-version update behavior.
adb install -r release/app-release.apk
adb shell am force-stop com.aem.store
adb shell am start -W -n com.aem.store/.MainActivity | tee android-relaunch.txt
grep -q 'Status: ok' android-relaunch.txt
adb shell pidof com.aem.store
printf '%s\n' '::notice title=Android runtime smoke::Signed APK installed, accessible Store UI detected, same-version reinstall and relaunch passed on API 29 x86_64 AVD. Physical transfer and update regression remain untested.'
