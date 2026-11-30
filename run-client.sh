#!/usr/bin/env bash
# ------------------------------------------------------------
# ChatServerProject - start the console chat client (Linux / macOS)
# Usage: ./run-client.sh [host] [port]   (defaults: localhost 5000)
# ------------------------------------------------------------
cd "$(dirname "$0")"
CP="out"
java -cp "$CP" client.ChatClient "$@"
