@echo off
setlocal enabledelayedexpansion
color 0a
chcp 65001 >nul

set "APP_DIR=%~dp0"
cd /d "%APP_DIR%"

:: ======================== 平台检测 ========================
set "OS=windows"

:: 检测 CPU 架构: AMD64 / ARM64
set "ARCH=x64"
if /i "%PROCESSOR_ARCHITECTURE%"=="ARM64" set "ARCH=arm64"
if /i "%PROCESSOR_ARCHITECTURE%"=="AMD64" set "ARCH=x64"

echo [INFO] Platform: %OS% / %ARCH%

:: ======================== 选择 JDK ========================
set "JDK_DIR=lib\%OS%\jdk-17.0.2"

:: 优先尝试架构子目录（如 lib/windows_arm64/jdk-17.0.2）
if exist "lib\%OS%_%ARCH%\jdk-17.0.2\bin\java.exe" (
    set "JDK_DIR=lib\%OS%_%ARCH%\jdk-17.0.2"
)
if exist "%JDK_DIR%\bin\java.exe" (
    set "JAVA_EXE=%JDK_DIR%\bin\java.exe"
) else (
    echo [ERROR] JDK not found: %JDK_DIR%
    pause
    exit /b 1
)

echo [INFO] JDK: %JDK_DIR%

:: ======================== 查找 JAR ========================
set "JAR_FILE="
for %%f in (glados-claw-*.jar) do set "JAR_FILE=%%f"
if "!JAR_FILE!"=="" (
    echo [ERROR] No JAR file found (glados-claw-*.jar^)
    pause
    exit /b 1
)

echo [INFO] JAR: %JAR_FILE%

:: ======================== 启动 JVM ========================
echo [INFO] Starting GLaDOS Claw...
echo.

"%JAVA_EXE%" -jar "%JAR_FILE%"

if %ERRORLEVEL% NEQ 0 (
    echo.
    echo [ERROR] Application exited with code %ERRORLEVEL%
    pause
)
endlocal
