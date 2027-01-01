#!/usr/bin/env bash
# Launcher for the P0 CLI jar.
DIR="$(cd "$(dirname "$0")" && pwd)"
exec java -jar "$DIR/build/libs/chunkfold-cli.jar" "$@"
