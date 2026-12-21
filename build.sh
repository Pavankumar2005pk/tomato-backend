#!/bin/sh
set -eu
cd "$(dirname "$0")"
mkdir -p build/classes
if command -v javac >/dev/null 2>&1; then
  javac --release 21 -d build/classes src/main/java/tomato/*.java
else
  java -m jdk.compiler/com.sun.tools.javac.Main -d build/classes src/main/java/tomato/*.java
fi
cp -R src/main/resources/. build/classes/
