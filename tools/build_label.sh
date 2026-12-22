#!/usr/bin/env bash
# Prints the CI environment that names a build (read by build.gradle and the artifact uploads).
# While the version in gradle.properties has no tag yet, the build is the one to release and gets a clean
# name. Once that version is out, every later build is a test build and carries its run number and commit.
set -euo pipefail
cd "$(dirname "$0")/.."
prop() { sed -n "s/^$1=//p" gradle.properties | tr -d '\r'; }
version=$(prop mod_version)
label="build${GITHUB_RUN_NUMBER:-0}.$(git rev-parse --short=7 "${GITHUB_SHA:-HEAD}")"
status=0
git ls-remote --exit-code --tags origin "refs/tags/$version" > /dev/null || status=$?
if [ "$status" = 2 ] || [ "${GITHUB_REF:-}" = "refs/tags/$version" ]; then # 2: no such tag
  label=""
fi
echo "CAUSTICA_BUILD=$label"
echo "CAUSTICA_VERSION=$version+mc$(prop minecraft_version)${label:+.$label}"
