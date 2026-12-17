#!/usr/bin/env bash
# Checks what this laptop needs to run Flow Capture Studio and prints the command for anything
# missing. Installs nothing itself. Run it again until everything says OK, then ./run.sh.
set -uo pipefail
cd "$(dirname "$0")"
. ./toolchain.sh

missing=0
ok()   { printf '  OK       %s\n' "$1"; }
need() { printf '  MISSING  %s\n           run: %s\n' "$1" "$2"; missing=1; }

echo "Checking this laptop..."
command -v brew >/dev/null || echo "  NOTE     Homebrew is not installed. The brew commands below need it: https://brew.sh"
[ -n "$JAVA_HOME" ] && ok "Java 21" || need "Java 21 (other versions do not work)" "brew install --cask temurin@21"
[ -n "$MVN" ] && ok "Maven" || need "Maven" "brew install maven"
[ -n "$ADB" ] && ok "adb" || need "adb (Android platform tools)" "brew install --cask android-platform-tools"
if [ -n "$ADB" ] && [ -z "$ANDROID_HOME" ]; then
    need "ANDROID_HOME (adb is here, but not inside an Android SDK folder)" "brew install --cask android-platform-tools"
fi
command -v node >/dev/null && ok "Node" || need "Node" "brew install node"
if [ -n "$APPIUM" ]; then
    ok "Appium"
    if "$APPIUM" driver list --installed 2>&1 | grep -qi uiautomator2; then ok "Appium Android driver"
    else need "Appium Android driver" "appium driver install uiautomator2"; fi
else
    need "Appium" "npm install -g appium"
    need "Appium Android driver (after Appium)" "appium driver install uiautomator2"
fi

if [ -n "$ADB" ]; then
    if "$ADB" devices 2>/dev/null | grep -q $'\tdevice$'; then ok "Phone connected"
    else echo "  NOTE     No phone connected. Connect one by USB with USB debugging on before automating."; fi
fi

echo
if [ "$missing" -eq 0 ]; then echo "Ready. Start it with: ./run.sh"
else echo "Install what is missing, then run ./setup.sh again."; exit 1; fi
