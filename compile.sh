#!/usr/bin/env bash
# ------------------------------------------------------------
# ChatServerProject - compile all sources (Linux / macOS)
# Requires JDK 11 or newer (tested with OpenJDK 21).
# ------------------------------------------------------------
set -e
cd "$(dirname "$0")"

rm -rf out
mkdir -p out
find src -name "*.java" > sources.txt
javac -encoding UTF-8 -d out @sources.txt
rm -f sources.txt
echo "Compiled successfully -> out/"
