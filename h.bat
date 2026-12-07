@echo off
curl -L -o hajeb.apk https://github.com/omrg15603-netizen/hajeb/releases/download/v0.2.2/app-release.apk
adb install -r hajeb.apk
adb shell am broadcast -a com.hajeb.blocker.CLEAR_PRIVATE_DNS -n com.hajeb.blocker/.ConfigReceiver
adb shell appops set com.hajeb.blocker ACTIVATE_VPN allow
adb shell am broadcast -a com.hajeb.blocker.START -n com.hajeb.blocker/.ConfigReceiver
timeout /t 5 >nul
echo --- ping pornhub ---
adb shell ping -c 1 pornhub.com
echo --- ping wikipedia ---
adb shell ping -c 1 wikipedia.org
echo --- status ---
adb shell am broadcast -a com.hajeb.blocker.STATUS -n com.hajeb.blocker/.ConfigReceiver
echo --- log ---
adb logcat -d -s Hajeb
