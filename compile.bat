@echo off
rem ------------------------------------------------------------
rem ChatServerProject - compile all sources (Windows)
rem Requires JDK 11 or newer (tested with OpenJDK 21).
rem ------------------------------------------------------------
cd /d "%~dp0"

if exist out rmdir /s /q out
mkdir out
dir /s /b src\*.java > sources.txt
javac -encoding UTF-8 -d out @sources.txt
del sources.txt
echo Compiled successfully -^> out\
