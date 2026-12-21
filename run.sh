#!/bin/sh
set -eu
cd "$(dirname "$0")"
[ -f build/classes/tomato/Main.class ] || sh build.sh
exec java -cp build/classes tomato.Main
