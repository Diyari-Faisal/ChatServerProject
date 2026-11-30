#!/usr/bin/env bash
# ------------------------------------------------------------
# ChatServerProject - start the chat server (Linux / macOS)
# Usage: ./run-server.sh [port]        (default port: 5000)
# The embedded SQLite database file chat.db is created in this
# directory automatically.
# ------------------------------------------------------------
cd "$(dirname "$0")"
CP="out:lib/sqlite-jdbc-3.45.1.0.jar:lib/slf4j-api-2.0.13.jar"
java -cp "$CP" chat.Server "$@"
