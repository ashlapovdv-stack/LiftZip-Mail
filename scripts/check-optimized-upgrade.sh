#!/usr/bin/env bash
set -euo pipefail

package=ru.liftzip.mail
activity="$package/.MainActivity"
baseline=upgrade-baseline-debug/app-debug.apk
previous=upgrade-baseline-release/app/build/outputs/apk/release/app-release.apk
optimized=app/build/outputs/apk/release/app-release.apk
report=optimized-upgrade-check.txt
trap 'adb logcat -d -s AndroidRuntime:E ActivityManager:W' ERR
fixture=$(mktemp -d)
trap 'rm -rf "$fixture"' EXIT

# Called with the app stopped. Copy the WAL together with the main DB so committed
# rows are visible even when the previous process did not run a checkpoint.
copy_history_files() {
    local destination=$1
    mkdir -p "$destination"
    adb pull "$user_dir/databases/mail-v1.db" "$destination/mail-v1.db"
    if adb shell test -f "$user_dir/databases/mail-v1.db-wal"; then
        adb pull "$user_dir/databases/mail-v1.db-wal" "$destination/mail-v1.db-wal"
    fi
    adb pull "$user_dir/shared_prefs/mail-settings.xml" "$destination/mail-settings.xml"
}

adb install -r "$baseline"
adb shell am start -W -n "$activity"
adb shell run-as "$package" mkdir -p files
adb shell run-as "$package" touch files/upgrade-probe
user_dir=$(adb shell run-as "$package" pwd | tr -d '\r')
adb shell am force-stop "$package"
adb install -r "$previous"
adb shell am start -W -n "$activity"
adb shell dumpsys package "$package" > previous-package.txt
previous_code=$(sed -En 's/^[[:space:]]*versionCode=([0-9]+).*$/\1/p' previous-package.txt)
adb root
adb wait-for-device
for attempt in {1..30}; do
    if adb shell test -s "$user_dir/shared_prefs/mail-settings.xml"; then break; fi
    sleep 1
done
adb shell am force-stop "$package"
copy_history_files "$fixture/previous"
python3 scripts/upgrade-history-fixture.py seed "$fixture/previous"
# Preserve Android ownership, permissions and SELinux labels of the original files.
# The host checkpoint folded all committed pages into this emulator-only fixture.
adb shell -T "cat > '$user_dir/databases/mail-v1.db'" < "$fixture/previous/mail-v1.db"
adb shell rm -f "$user_dir/databases/mail-v1.db-wal" "$user_dir/databases/mail-v1.db-shm"
adb shell -T "cat > '$user_dir/shared_prefs/mail-settings.xml'" < "$fixture/previous/mail-settings.xml"
adb logcat -c

adb install -r "$optimized"
adb shell dumpsys package "$package" > optimized-package.txt
read -r version code < <(python3 -c '
import json
from pathlib import Path
element = json.loads(Path("app/build/outputs/apk/release/output-metadata.json").read_text())["elements"][0]
print(element["versionName"], element["versionCode"])
')
sed -n 's/^[[:space:]]*versionName=//p' optimized-package.txt | grep -Fx "$version" > "$report"
sed -En 's/^[[:space:]]*versionCode=([0-9]+).*$/\1/p' optimized-package.txt | grep -Fx "$code" >> "$report"
test "$previous_code" -lt "$code"
if grep -Eq 'flags=\[[^]]*DEBUGGABLE' optimized-package.txt; then
    echo "The optimized app must not be debuggable." >&2
    exit 1
fi
adb shell test -f "$user_dir/files/upgrade-probe"
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
adb shell am start -W -n "$activity" | tee -a "$report"
grep -Fx "Status: ok" "$report"
pid=$(adb shell pidof "$package" | tr -d '\r')
test -n "$pid"
# am start -W can return while the accessibility bridge is between windows. Only
# inspect the app once this same process has completed migration and is resumed.
window_visible=false
deadline=$((SECONDS + 45))
while (( SECONDS < deadline )); do
    [[ "$(adb shell pidof "$package" | tr -d '\r')" == "$pid" ]] || break
    adb shell dumpsys activity activities > "$fixture/activities.txt"
    if grep -E '([Tt]opResumedActivity|mResumedActivity).*ru\.liftzip\.mail/[^ ]*MainActivity' "$fixture/activities.txt" >/dev/null &&
       adb shell grep -q history-mode-v2 "$user_dir/shared_prefs/mail-settings.xml"; then
        adb shell rm -f /sdcard/mail-optimized-window.xml
        if timeout 15s adb shell uiautomator dump /sdcard/mail-optimized-window.xml &&
           adb shell cat /sdcard/mail-optimized-window.xml > "$fixture/window.xml" &&
           grep -Fq "package=\"$package\"" "$fixture/window.xml"; then
            window_visible=true
            break
        fi
    fi
    sleep 1
done
if [[ "$window_visible" != true ]]; then
    adb shell dumpsys window | grep -E 'mCurrentFocus=|mFocusedApp=' || true
    adb shell dumpsys activity activities | grep -E '[Tt]opResumedActivity|mResumedActivity' || true
    adb logcat --pid="$pid" -d -s AndroidRuntime:E SQLiteLog:E ActivityThread:W
    echo "The upgraded activity did not expose a window in its original process after migration." >&2
    exit 1
fi
test "$(adb shell pidof "$package" | tr -d '\r')" = "$pid"
adb logcat --pid="$pid" -d -s AndroidRuntime:E > optimized-runtime.txt
if grep -q 'FATAL EXCEPTION' optimized-runtime.txt; then
    cat optimized-runtime.txt >&2
    exit 1
fi
adb shell am force-stop "$package"
copy_history_files "$fixture/upgraded"
python3 scripts/upgrade-history-fixture.py verify "$fixture/upgraded"
echo "Verified existing draft, archived body, pending UID, flags, disabled account, paused selection, mobile policy and theme." | tee -a "$report"
echo "Signed release upgrade from build $previous_code to $code retained app data and launched." | tee -a "$report"

apksigner=$(find "${ANDROID_HOME:?}/build-tools" -name apksigner -type f | sort -V | tail -1)
verify_signature() {
    if ! "$apksigner" verify --verbose --print-certs --print-certs-pem "$1" > "$2"; then
        cat "$2" >&2
        echo "apksigner verification failed for $1." >&2
        return 1
    fi
}
verify_signature "$previous" "$fixture/previous.certs"
verify_signature "$optimized" "$fixture/current.certs"
python3 - "$fixture/previous.certs" "$fixture/current.certs" <<'PY' | tee -a "$report"
import hashlib
import re
import ssl
import sys
from pathlib import Path

def digest(path):
    pem = re.findall(r"-----BEGIN CERTIFICATE-----.*?-----END CERTIFICATE-----",
                     Path(path).read_text(), flags=re.DOTALL)
    fingerprints = {hashlib.sha256(ssl.PEM_cert_to_DER_cert(cert)).hexdigest() for cert in pem}
    if len(fingerprints) != 1:
        raise SystemExit(f"Expected one distinct verified signing certificate in {path}, found {len(fingerprints)}")
    return fingerprints.pop()

previous, current = (digest(path) for path in sys.argv[1:])
print(f"Previous certificate SHA-256 {previous}\nCertificate SHA-256 {current}")
if previous != current:
    raise SystemExit("Signing certificate changed")
PY
sha256sum "$optimized" | tee -a "$report"
