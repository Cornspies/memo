#!/bin/sh
# Builds libmemo_ios.a into ios/build/rust/<platform>/ for Xcode or CLI builds.
set -eu
cd "$(dirname "$0")"

# Xcode strips PATH down to /usr/bin:/bin; pick up rustup/cargo and Homebrew if installed.
export PATH="$HOME/.cargo/bin:/opt/homebrew/bin:/usr/local/bin:$PATH"

PLATFORM=${PLATFORM_NAME:-all}
CONFIG=${CONFIGURATION:-Debug}

if [ "$CONFIG" = "Release" ]; then
  PROFILE_FLAG="--profile ios"
  PROFILE_DIR="ios"
else
  PROFILE_FLAG=""
  PROFILE_DIR="debug"
fi

build_target() {
  target=$1
  # shellcheck disable=SC2086
  cargo build --manifest-path ../Cargo.toml -p memo-ios $PROFILE_FLAG --target "$target"
}

if [ "$PLATFORM" = "iphoneos" ]; then
  build_target aarch64-apple-ios
  mkdir -p build/rust/iphoneos
  cp "../target/aarch64-apple-ios/$PROFILE_DIR/libmemo_ios.a" build/rust/iphoneos/libmemo_ios.a
elif [ "$PLATFORM" = "iphonesimulator" ]; then
  ARCHS_LIST=${ARCHS:-arm64}
  LIBS=""
  for arch in $ARCHS_LIST; do
    case "$arch" in
      arm64) target="aarch64-apple-ios-sim" ;;
      x86_64) target="x86_64-apple-ios" ;;
      *) echo "unsupported simulator arch: $arch" >&2; exit 1 ;;
    esac
    build_target "$target"
    LIBS="$LIBS ../target/$target/$PROFILE_DIR/libmemo_ios.a"
  done
  mkdir -p build/rust/iphonesimulator
  # shellcheck disable=SC2086
  lipo -create $LIBS -output build/rust/iphonesimulator/libmemo_ios.a
else
  build_target aarch64-apple-ios
  build_target aarch64-apple-ios-sim
  mkdir -p build/rust/iphoneos build/rust/iphonesimulator
  cp "../target/aarch64-apple-ios/$PROFILE_DIR/libmemo_ios.a" build/rust/iphoneos/libmemo_ios.a
  cp "../target/aarch64-apple-ios-sim/$PROFILE_DIR/libmemo_ios.a" build/rust/iphonesimulator/libmemo_ios.a
fi
