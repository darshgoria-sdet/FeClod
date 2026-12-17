#!/usr/bin/env bash
# Starts Appium (if it is not already running) and Flow Capture Studio. Ctrl+C stops both.
set -euo pipefail
cd "$(dirname "$0")"
. ./toolchain.sh

if [ -z "$JAVA_HOME" ] || [ -z "$MVN" ]; then
    echo "Java 21 or Maven is missing. Run ./setup.sh to see what to install." >&2
    exit 1
fi
if /usr/sbin/lsof -nP -iTCP:8787 -sTCP:LISTEN >/dev/null 2>&1; then
    echo "Something is already running on port 8787. Flow Capture Studio may be open already: http://localhost:8787/plans" >&2
    exit 1
fi

LOGS="$HOME/.flow-capture-studio"
mkdir -p "$LOGS"
appium_pid=""
stop_appium() { if [ -n "$appium_pid" ]; then kill "$appium_pid" 2>/dev/null || true; fi; }
trap stop_appium EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

if curl -s -m 3 -o /dev/null http://127.0.0.1:4723/status; then
    echo "Appium is already running."
elif [ -n "$APPIUM" ]; then
    echo "Starting Appium (log: $LOGS/appium.log)"
    "$APPIUM" --address 127.0.0.1 >"$LOGS/appium.log" 2>&1 &
    appium_pid=$!
else
    echo "Appium is not installed, so test plans can be drafted but not run on a phone. See ./setup.sh"
fi

echo "Starting Flow Capture Studio. When it says \"Started\", open http://localhost:8787/plans"
echo "First time: add your keys at http://localhost:8787/setup"
"$MVN" -q spring-boot:run
