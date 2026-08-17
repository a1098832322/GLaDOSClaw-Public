#!/bin/bash
set -e

APP_DIR="$(cd "$(dirname "$0")" && pwd)"
cd "$APP_DIR"

# ======================== 平台检测 ========================
OS_NAME=$(uname -s)
ARCH_NAME=$(uname -m)

case "$OS_NAME" in
    Linux)   OS="linux" ;;
    Darwin)  OS="mac" ;;
    *)
        echo "[ERROR] Unsupported OS: $OS_NAME"
        exit 1
        ;;
esac

case "$ARCH_NAME" in
    x86_64|amd64)   ARCH="x64" ;;
    aarch64|arm64)  ARCH="arm64" ;;
    *)
        echo "[ERROR] Unsupported architecture: $ARCH_NAME"
        exit 1
        ;;
esac

echo "[INFO] Platform: $OS / $ARCH"

# ======================== 选择 JDK ========================
JDK_DIR="lib/$OS/jdk-17.0.2"

# 优先尝试架构子目录
if [ -f "lib/${OS}_${ARCH}/jdk-17.0.2/bin/java" ]; then
    JDK_DIR="lib/${OS}_${ARCH}/jdk-17.0.2"
fi

JAVA_EXE="$JDK_DIR/bin/java"
if [ ! -f "$JAVA_EXE" ]; then
    echo "[ERROR] JDK not found: $JDK_DIR"
    exit 1
fi

# macOS 上可能需要解除隔离属性
if [ "$OS" = "mac" ]; then
    if [ -d "$JDK_DIR/Contents" ]; then
        echo "[INFO] Removing quarantine attributes from JDK..."
        xattr -r -d com.apple.quarantine "$JDK_DIR" 2>/dev/null || true
    fi
    chmod +x "$JDK_DIR/bin/"* 2>/dev/null || true
fi

echo "[INFO] JDK: $JDK_DIR"

# ======================== 查找 JAR ========================
JAR_FILE=$(ls glados-claw-*.jar 2>/dev/null | head -1)
if [ -z "$JAR_FILE" ]; then
    echo "[ERROR] No JAR file found (glados-claw-*.jar)"
    exit 1
fi

echo "[INFO] JAR: $JAR_FILE"

# ======================== 启动 ========================
echo "[INFO] Starting GLaDOS Claw..."
echo

exec "$JAVA_EXE" -jar "$JAR_FILE"
