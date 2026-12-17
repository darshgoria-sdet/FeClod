# Sourced by setup.sh, run.sh and test.sh. Finds the tools on this laptop without hardcoding
# anyone's paths. Sets JAVA_HOME, MVN, ADB, ANDROID_HOME and APPIUM; a tool that is not there is
# left empty, and the caller decides whether it needs it.
#
# JDK 21 exactly: on newer JDKs Lombok silently generates no accessors, so the build fails with
# "cannot find symbol: getX()" in every class.

_is_jdk21() { [ -x "$1/bin/javac" ] && "$1/bin/javac" -version 2>&1 | grep -q '^javac 21\.'; }

for _d in /opt/homebrew/bin /usr/local/bin "$HOME"/tools/apache-maven-*/bin "$HOME/tools/node/bin" \
          "$HOME"/.nvm/versions/node/*/bin "$HOME/Library/Android/sdk/platform-tools"; do
    [ -d "$_d" ] && case ":$PATH:" in *":$_d:"*) ;; *) PATH="$PATH:$_d" ;; esac
done
export PATH

if [ -z "${JAVA_HOME:-}" ] || ! _is_jdk21 "$JAVA_HOME"; then
    JAVA_HOME=""
    for _c in "$(/usr/libexec/java_home -v 21 2>/dev/null || true)" \
              "$HOME"/Library/Java/JavaVirtualMachines/*/Contents/Home \
              /Library/Java/JavaVirtualMachines/*/Contents/Home \
              /opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home \
              /usr/local/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home; do
        if [ -n "$_c" ] && _is_jdk21 "$_c"; then JAVA_HOME="$_c"; break; fi
    done
fi
export JAVA_HOME

MVN="$(command -v mvn || true)"
ADB="$(command -v adb || true)"
APPIUM="$(command -v appium || true)"

# Appium needs ANDROID_HOME to hold platform-tools/adb. Homebrew's adb is a link into such a folder.
if [ ! -x "${ANDROID_HOME:-}/platform-tools/adb" ]; then
    ANDROID_HOME=""
    if [ -x "$HOME/Library/Android/sdk/platform-tools/adb" ]; then
        ANDROID_HOME="$HOME/Library/Android/sdk"
    elif [ -n "$ADB" ]; then
        _real="$(/usr/bin/python3 -c 'import os,sys; print(os.path.realpath(sys.argv[1]))' "$ADB" 2>/dev/null || true)"
        case "$_real" in */platform-tools/adb) ANDROID_HOME="${_real%/platform-tools/adb}" ;; esac
    fi
fi
export ANDROID_HOME
