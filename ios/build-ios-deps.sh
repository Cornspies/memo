#!/bin/sh
# Xcode Run Script build phase: builds libmemo_ios.a and embeds MemoUI.framework.
set -eu
cd "$(dirname "$0")"

export PATH="$HOME/.cargo/bin:/opt/homebrew/bin:/usr/local/bin:$PATH"
if [ -z "${JAVA_HOME:-}" ] && [ -x /usr/libexec/java_home ]; then
  JAVA_HOME=$(/usr/libexec/java_home 2>/dev/null || true)
  export JAVA_HOME
fi

sh ./build-rust.sh

cd ../android
./gradlew :shared:embedAndSignAppleFrameworkForXcode
