#!/usr/bin/env bash
# Compile and run the native transfer/notification logic on a plain JVM.
#
# The notification shade and the in-app list are two views of one durable row
# (native/AemActivityStore.java). Those rules — an attempt can end once, a cancel
# beats a late "complete", direction belongs to the row — are the kind of thing
# that must not be re-learned on a device. This script compiles the store and its
# tests against a two-file Android stub (android.content.Context /
# android.content.SharedPreferences only) and runs them with the JDK in the image.
#
# It deliberately does NOT try to compile the Android-specific classes
# (AemTransferActivity, AemInstallerPlugin, AemNotificationController): those need
# android.jar and are compiled by the Gradle build, which is the real gate.
#
# Usage: bash scripts/test-native-java.sh
set -euo pipefail

cd "$(dirname "$0")/.."

work="${TMPDIR:-/tmp}/aem-native-java"
rm -rf "$work"
mkdir -p "$work"

mapfile -t sources < <(find tests/native/stub -name '*.java' -print)
sources+=(native/AemActivityStore.java native/AemTransferControl.java)
sources+=(tests/native/AemActivityStoreTest.java)

compile() {
  # JDK 11+ ships javac; older images only have a runtime, which is a skip, not a failure.
  javac -encoding UTF-8 -Xlint:all -d "$work" "${sources[@]}"
}

if ! command -v javac >/dev/null 2>&1; then
  echo "::warning title=native java tests::javac not found, skipping the activity-store tests"
  exit 0
fi

compile
java -ea -cp "$work" com.aem.store.AemActivityStoreTest
