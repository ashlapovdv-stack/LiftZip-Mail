#!/usr/bin/env bash
set -euo pipefail

# Only the disposable Actions emulator may change radio state or clear app data.
[[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]]
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell pm clear ru.liftzip.mail
restore_network() {
    adb shell cmd connectivity airplane-mode disable
    adb shell svc wifi enable
    adb shell svc data enable
}
trap restore_network EXIT
# The emulator reinitializes mobile data on boot. Keep the offline state
# across the reboot until the fixture enables Wi-Fi with its IMAP peer ready.
adb shell cmd connectivity airplane-mode enable
adb shell svc wifi disable
adb shell svc data disable

phase() {
    adb shell cmd connectivity airplane-mode
    adb shell dumpsys connectivity | grep -E 'Active default network:|NetworkAgentInfo\{' | cut -c1-160 || true
    timeout 150s adb shell am instrument -w -e class ru.liftzip.mail.ArchiveRestartDeviceTest \
        -e archiveRestartPhase "$1" ru.liftzip.mail.test/androidx.test.runner.AndroidJUnitRunner |
        tr -d '\r' | tee "archive-reboot-$1.txt"
    if ! grep -Fx 'OK (1 test)' "archive-reboot-$1.txt"; then
        adb shell cmd connectivity airplane-mode
        adb shell dumpsys connectivity | grep -E 'Active default network:|NetworkAgentInfo\{' | cut -c1-160 || true
        return 1
    fi
}

phase prepare
adb reboot
timeout 60s adb wait-for-device
timeout 90s bash -c 'until [[ "$(adb shell getprop sys.boot_completed | tr -d "\r")" == 1 ]]; do sleep 1; done'
adb shell input keyevent KEYCODE_MENU
phase resume
