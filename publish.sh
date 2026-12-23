#!/usr/bin/env bash

set -euo pipefail

if [[ $# -eq 0 ]]; then
    exec ./gradlew publishToMavenCentral --no-configuration-cache
elif [[ $# -eq 1 && "$1" == --local ]]; then
    exec ./gradlew publishToMavenLocal
else
    echo "Usage: $0 [--local]" >&2
    exit 1
fi
