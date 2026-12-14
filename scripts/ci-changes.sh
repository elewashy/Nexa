#!/usr/bin/env bash
# Read NUL-delimited changed paths (including both sides of renames).
set -euo pipefail
android=false
release=false
javascript=false
notes=false
while IFS= read -r -d '' path; do
  case "$path" in
    app/src/test/js/*) javascript=true ;;
    app/src/test/*|app/src/debug/*|adblock-native/src/test/*) android=true ;;
    app/src/*|app/schemas/*|app/*.gradle.kts|app/proguard*|adblock-native/*|native/*|gradle/*|gradlew*|*.gradle.kts|gradle.properties)
      android=true; release=true ;;
    .github/workflows/*|.github/actions/*|scripts/ci-changes.sh)
      android=true; release=true; javascript=true; notes=true ;;
  esac
  case "$path" in
    app/src/main/assets/adblock/*|app/src/main/assets/media/*) javascript=true ;;
  esac
  case "$path" in
    CHANGELOG.md|app/build.gradle.kts|scripts/changelog-version.sh) notes=true ;;
  esac
done
printf 'android=%s\nrelease=%s\njavascript=%s\nnotes=%s\n' "$android" "$release" "$javascript" "$notes"
