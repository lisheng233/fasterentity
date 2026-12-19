#!/usr/bin/env bash
# Usage: _test/rc.sh "command 1" "command 2" ...
# Sends commands to the dev server's RCON (port 25576, password "fasterai").
set -e
cd "$(dirname "$0")/.."
RCON_PORT="${RCON_PORT:-25576}" RCON_PASS="${RCON_PASS:-fasterai}" RCON_DELAY="${RCON_DELAY:-120}" node _test/rcon.cjs "$@"
