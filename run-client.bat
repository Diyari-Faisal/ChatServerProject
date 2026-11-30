@echo off
rem ------------------------------------------------------------
rem ChatServerProject - start the console chat client (Windows)
rem Usage: run-client.bat [host] [port]   (defaults: localhost 5000)
rem ------------------------------------------------------------
cd /d "%~dp0"
java -cp out client.ChatClient %*
