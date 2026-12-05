#!/usr/bin/env bash
set -euo pipefail

# This harness controls the dedicated Actions emulator and runs after the normal device suite.
[[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]]
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell pm clear ru.liftzip.mail
restore_network() {
    adb shell svc wifi enable
    adb shell svc data enable
}
trap restore_network EXIT
adb shell svc wifi disable
adb shell svc data disable

phase() {
    timeout 150s adb shell am instrument -w -e class ru.liftzip.mail.ArchiveRestartDeviceTest \
        -e archiveRestartPhase "$1" ru.liftzip.mail.test/androidx.test.runner.AndroidJUnitRunner |
        tr -d '\r' | tee "archive-reboot-$1.txt"
    grep -Fx 'OK (1 test)' "archive-reboot-$1.txt"
}

phase prepare
adb reboot
timeout 60s adb wait-for-device
timeout 90s bash -c 'until [[ "$(adb shell getprop sys.boot_completed | tr -d "\r")" == 1 ]]; do sleep 1; done'
adb shell input keyevent KEYCODE_MENU
phase resume
