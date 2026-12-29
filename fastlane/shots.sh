#!/bin/sh
# Takes the pictures for the stores on a running emulator: sh fastlane/shots.sh emulator-5554
# Everything on them is invented, see app/src/androidTest/java/de/schliweb/carrier/Shots.java.
set -e
cd "$(dirname "$0")/.."
case "$1" in emulator-*) ;; *) echo "which emulator? see: adb devices" >&2; exit 1 ;; esac
adb="${ANDROID_HOME:-$HOME/Library/Android/sdk}/platform-tools/adb -s $1"
app=de.schliweb.carrier
./gradlew -q :app:assembleDebug :app:assembleDebugAndroidTest
for apk in app/build/outputs/apk/debug/*.apk app/build/outputs/apk/androidTest/debug/*.apk; do $adb install -r -t "$apk" > /dev/null; done
# without a lock the app warns of it on every picture; an emulator that has one keeps its own
if [ "$($adb shell locksettings get-disabled | tr -d '\r')" = true ] || $adb shell locksettings verify > /dev/null 2>&1; then
    $adb shell locksettings set-pin 1234 > /dev/null && trap '$adb shell locksettings clear --old 1234 > /dev/null' EXIT
fi
# a status bar without anything of the day
bar="$adb shell am broadcast -a com.android.systemui.demo -e command"
$adb shell settings put global sysui_demo_allowed 1
$bar enter > /dev/null
$bar clock -e hhmm 1000 > /dev/null
$bar battery -e level 100 -e plugged false > /dev/null
$bar network -e wifi show -e level 4 -e fully true > /dev/null
$bar network -e mobile hide > /dev/null
$bar notifications -e visible false > /dev/null
for language in de-DE en-US; do
    $adb shell cmd locale set-app-locales $app --locales $language
    said=$($adb shell am instrument -w -e shots "${language%-*}" $app.test/$app.CoreOnAndroid)
    case "$said" in *"OK: shots"*) ;; *) echo "$said" >&2; exit 1 ;; esac
    to=fastlane/metadata/android/$language/images/phoneScreenshots
    mkdir -p "$to"
    for n in 1 2 3 4 5 6; do $adb exec-out run-as $app cat "cache/shots/$n.png" > "$to/$n.png"; done
done
$bar exit > /dev/null
