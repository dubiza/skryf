#!/bin/sh
set -eu

if [ -f "./gradlew" ] && [ -f "./gradle/wrapper/gradle-wrapper.jar" ]; then
  exec ./gradlew "$@"
fi

if command -v gradle >/dev/null 2>&1; then
  exec gradle "$@"
fi

echo "Error: Neither ./gradlew (with wrapper jar) nor system 'gradle' was found." >&2
exit 1
