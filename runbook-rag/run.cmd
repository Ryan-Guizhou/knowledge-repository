@echo off
cd /d "%~dp0"
javac -encoding UTF-8 -d out src\Index.java src\Json.java src\Models.java src\Main.java || exit /b 1
java -cp out Main
