#!/usr/bin/env bash
# Runs the unit tests on Java 21 (see toolchain.sh for why it has to be 21).
set -euo pipefail
cd "$(dirname "$0")"
. ./toolchain.sh
if [ -z "$JAVA_HOME" ] || [ -z "$MVN" ]; then
    echo "Java 21 or Maven is missing. Run ./setup.sh to see what to install." >&2
    exit 1
fi
exec "$MVN" test "$@"
