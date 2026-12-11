#!/usr/bin/env bash
# Run the real launcher against an argv recorder without configuring or publishing a build.
set -euo pipefail
root=$(cd -- "$(dirname -- "$0")/.." && pwd)
fixture=$(mktemp -d)
trap 'rm -rf -- "$fixture"' EXIT
cd "$fixture"
cat > gradlew <<'WRAPPER'
#!/bin/sh
printf '%s\0' "$@" > received
WRAPPER
chmod +x gradlew
touch example.glob

check() {
    printf '%s\0' build -Dxapi.composite=false -x test -x check -x javadoc \
        --parallel --build-cache -Pxapi.debug=false "$@" > expected
    "$root/quickBuild.sh" "$@"
    cmp expected received
}
check
check '-Plabel=two words' '*.glob' '' --offline
echo 'quickBuild argument checks passed'
