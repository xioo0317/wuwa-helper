#!/usr/bin/env sh
#
# dump_a11y_tree_local.sh — 在本机（已 root 的 Android 设备）启动无障碍服务并导出语义树
#
# 直接在设备本机运行（root shell / Termux 内 su / Magisk 等），不需要 adb：
#   1) 以 root 启用「鸣潮助手」无障碍服务
#   2) 通过抽象命名广播触发 getWindows() 语义树导出
#   3) 把结果复制到内部存储目录（默认 /sdcard/a11y_dump）
#
# 用法:
#   sh dump_a11y_tree_local.sh [选项]
#
# 选项:
#   -o, --out DIR     内部存储输出目录（默认 /sdcard/a11y_dump）
#   -t, --timeout SEC 等待导出超时秒数（默认 30）
#   -k, --keep        保留应用私有目录下的原始导出文件
#   --no-enable       跳过启用步骤（服务已开启时）
#   -h, --help        显示帮助
#
# 示例:
#   su -c 'sh dump_a11y_tree_local.sh'
#   su -c 'sh dump_a11y_tree_local.sh -o /sdcard/Download'
#

set -e

# 确保能找到 settings / pm / am 等系统命令（兼容 Termux 环境）
export PATH="/system/bin:/system/xbin:$PATH"

# ---- 抽象命名：需与 WuwaAccessibilityService 中的常量保持一致 ----
PKG="com.wuwa.helper"
SERVICE="$PKG.WuwaAccessibilityService"
COMPONENT="$PKG/$SERVICE"
ACTION_DUMP="com.wuwa.helper.action.DUMP_A11Y_TREE"
FILE_NAME="wuwa_a11y_tree.txt"
SRC_FILE="/sdcard/Android/data/$PKG/files/$FILE_NAME"

# ---- 默认参数 ----
OUT_DIR="/sdcard/a11y_dump"
TIMEOUT=30
KEEP=0
AUTO_ENABLE=1

usage() {
    sed -n '2,23p' "$0" | sed 's/^# \{0,1\}//'
}

while [ $# -gt 0 ]; do
    case "$1" in
        -o|--out)
            [ $# -ge 2 ] || { echo "[!] $1 缺少参数"; exit 1; }
            OUT_DIR="$2"; shift 2 ;;
        -t|--timeout)
            [ $# -ge 2 ] || { echo "[!] $1 缺少参数"; exit 1; }
            TIMEOUT="$2"; shift 2 ;;
        -k|--keep)
            KEEP=1; shift ;;
        --no-enable)
            AUTO_ENABLE=0; shift ;;
        -h|--help)
            usage; exit 0 ;;
        *)
            echo "[!] 未知参数: $1"; usage; exit 1 ;;
    esac
done

# ---- 1. 检查 root ----
if [ "$(id -u)" -ne 0 ]; then
    echo "[!] 需要 root 权限，请通过 su 执行：su -c 'sh $0'"
    exit 1
fi

# ---- 2. 检查应用已安装 ----
if ! pm path "$PKG" 2>/dev/null | grep -q "package:"; then
    echo "[!] 未安装应用 $PKG，请先安装"
    exit 1
fi

# ---- 3. 启用无障碍服务 ----
if [ "$AUTO_ENABLE" -eq 1 ]; then
    echo "[*] 启用无障碍服务: $COMPONENT"
    ENABLED=$(settings get secure enabled_accessibility_services)
    case "$ENABLED" in
        *"$COMPONENT"*) echo "[*] 服务已在启用列表中" ;;
        null|"") settings put secure enabled_accessibility_services "$COMPONENT" ;;
        *) settings put secure enabled_accessibility_services "$ENABLED:$COMPONENT" ;;
    esac
    settings put secure accessibility_enabled 1

    VERIFY=$(settings get secure enabled_accessibility_services)
    case "$VERIFY" in
        *"$COMPONENT"*) echo "[✓] 无障碍服务已启用" ;;
        *) echo "[!] 启用失败"; exit 1 ;;
    esac
    echo "[*] 等待服务绑定（3s）..."
    sleep 3
fi

# ---- 4. 触发语义树导出 ----
rm -f "$SRC_FILE" 2>/dev/null || true
echo "[*] 触发语义树导出（$ACTION）"
am broadcast -a "$ACTION" -p "$PKG" >/dev/null 2>&1

# ---- 5. 等待文件生成 ----
echo "[*] 等待语义树写入（最多 ${TIMEOUT}s）..."
i=0
while [ "$i" -lt "$TIMEOUT" ]; do
    [ -f "$SRC_FILE" ] && break
    i=$((i + 1))
    sleep 1
done

if [ ! -f "$SRC_FILE" ]; then
    echo "[!] 导出超时。请确认无障碍服务已启用、应用在前台有可读取窗口"
    exit 1
fi

# ---- 6. 复制到内部存储 ----
mkdir -p "$OUT_DIR"
STAMP=$(date +%Y%m%d_%H%M%S)
DEST_FILE="$OUT_DIR/${FILE_NAME%.txt}_$STAMP.txt"
cp "$SRC_FILE" "$DEST_FILE"
SIZE=$(wc -c < "$DEST_FILE" | tr -d ' ')
echo "[✓] 已导出到内部存储: $DEST_FILE ($SIZE 字节)"

# ---- 7. 清理原始文件 ----
if [ "$KEEP" -eq 0 ]; then
    rm -f "$SRC_FILE" 2>/dev/null || true
    echo "[*] 已清理应用私有目录原始文件"
fi
