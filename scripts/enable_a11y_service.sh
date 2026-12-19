#!/usr/bin/env sh
#
# enable_a11y_service.sh — 在本机（已 root 的 Android 设备）启用「鸣潮助手」无障碍服务
#
# 直接在设备本机运行（root shell / Termux 内 su / Magisk 等），不需要 adb。
# 应用需已自行安装。
#
# 用法:
#   sh enable_a11y_service.sh
#

set -e

# 确保能找到 settings / pm 等系统命令（兼容 Termux 环境）
export PATH="/system/bin:/system/xbin:$PATH"

# ---- 抽象命名：需与 WuwaAccessibilityService 中的组件名保持一致 ----
PKG="com.wuwa.helper"
SERVICE="$PKG.WuwaAccessibilityService"
COMPONENT="$PKG/$SERVICE"

# ---- 1. 检查 root ----
if [ "$(id -u)" -ne 0 ]; then
    echo "[!] 需要 root 权限，请在 root shell 中运行（或先执行 su）"
    exit 1
fi

# ---- 2. 检查应用已安装 ----
if ! pm path "$PKG" 2>/dev/null | grep -q "package:"; then
    echo "[!] 未安装应用 $PKG，请先安装"
    exit 1
fi

# ---- 3. 启用无障碍服务 ----
echo "[*] 启用无障碍服务: $COMPONENT"

ENABLED=$(settings get secure enabled_accessibility_services)
case "$ENABLED" in
    *"$COMPONENT"*) echo "[*] 服务已在启用列表中" ;;
    null|"") settings put secure enabled_accessibility_services "$COMPONENT" ;;
    *) settings put secure enabled_accessibility_services "$ENABLED:$COMPONENT" ;;
esac

settings put secure accessibility_enabled 1

# ---- 4. 验证 ----
VERIFY=$(settings get secure enabled_accessibility_services)
ENABLED_FLAG=$(settings get secure accessibility_enabled)
case "$VERIFY" in
    *"$COMPONENT"*) echo "[✓] 无障碍服务已启用 (accessibility_enabled=$ENABLED_FLAG)" ;;
    *) echo "[!] 启用失败"; exit 1 ;;
esac
