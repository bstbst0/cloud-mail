#!/usr/bin/env bash
set -euo pipefail

evidence=mail-kmp/composeApp/build/android-smoke
mkdir -p "$evidence"
adb install -r -t "${1:?Pass the test APK after installing the debug app}"
adb shell am instrument -w -e class com.cloudmail.app.LargeCacheTest \
  com.cloudmail.app.test/android.test.InstrumentationTestRunner | tee "$evidence/large-cache.txt"
# The Android shell can exit successfully even when the instrumentation failed.
grep -Eq '^OK \(4 tests\)' "$evidence/large-cache.txt"
