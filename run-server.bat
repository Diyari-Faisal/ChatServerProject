@echo off
rem ------------------------------------------------------------
rem ChatServerProject - start the chat server (Windows)
rem Usage: run-server.bat [port]        (default port: 5000)
rem ------------------------------------------------------------
cd /d "%~dp0"
set CP=out;lib\sqlite-jdbc-3.45.1.0.jar;lib\slf4j-api-2.0.13.jar
java -cp "%CP%" chat.Server %*
