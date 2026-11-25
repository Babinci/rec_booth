# Source this before the tools/ scripts: `. tools/env.sh`
# Set JAVA_HOME (JDK 17) and ANDROID_HOME (Android SDK with platform 34) in your shell first.
export JAVA_HOME="${JAVA_HOME:?set JAVA_HOME to a JDK 17}"
export ANDROID_HOME="${ANDROID_HOME:-${ANDROID_SDK_ROOT:?set ANDROID_HOME to your Android SDK}}"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$PATH"
