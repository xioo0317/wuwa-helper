#!/usr/bin/env sh
#
# dump_a11y_tree.sh — 导出「鸣潮助手」无障碍语义树（调试用）
#
# 原理：通过抽象命名通道向无障碍服务发送广播，触发 getWindows() 采集当前
# 语义树并写入设备内部存储，再由本脚本把结果拉取到本地内部存储目录。
# 有 root 权限时，脚本会先自动启用无障碍服务，无需手动去系统设置开启。
#
# 用法:
#   sh dump_a11y_tree.sh [选项]
#
# 选项:
#   -d, --device ADDR    adb connect 的设备地址（如 192.168.1.10:5555）
#                        不传则使用当前已连接的 USB 设备
#   -o, --out DIR        本地输出目录（默认 ./a11y_dump）
#   -t, --timeout SEC    等待导出超时秒数（默认 30）
#   --no-enable          跳过「自动启用无障碍服务」步骤
#   -k, --keep           保留设备上的导出文件（默认导出后删除）
#   -h, --help           显示帮助
#
# 示例:
#   sh dump_a11y_tree.sh                              # USB 设备，自动启用服务并导出
#   sh dump_a11y_tree.sh -d 192.168.1.10:5555         # 先连接网络调试设备
#   sh dump_a11y_tree.sh -o /sdcard/Download          # 指定输出目录
#   sh dump_a11y_tree.sh --no-enable                  # 服务已手动开启，跳过启用
#

set -e

# ---- 抽象命名：需与 WuwaAccessibilityService 中的常量保持一致 ----
PKG="com.wuwa.helper"
SERVICE="$PKG.WuwaAccessibilityService"
COMPONENT="$PKG/$SERVICE"
ACTION_DUMP="com.wuwa.helper.action.DUMP_A11Y_TREE"
FILE_NAME="wuwa_a11y_tree.txt"
REMOTE_FILE="/sdcard/Android/data/$PKG/files/$FILE_NAME"

# ---- 默认参数 ----
DEVICE=""
OUT_DIR="./a11y_dump"
TIMEOUT=30
AUTO_ENABLE=1
KEEP=0

usage() {
    sed -n '2,27p' "$0" | sed 's/^# \{0,1\}//'
}

while [ $# -gt 0 ]; do
    case "$1" in
        -d|--device)
            [ $# -ge 2 ] || { echo "[!] $1 缺少参数"; exit 1; }
            DEVICE="$2"; shift 2 ;;
        -o|--out)
            [ $# -ge 2 ] || { echo "[!] $1 缺少参数"; exit 1; }
            OUT_DIR="$2"; shift 2 ;;
        -t|--timeout)
            [ $# -ge 2 ] || { echo "[!] $1 缺少参数"; exit 1; }
            TIMEOUT="$2"; shift 2 ;;
        --no-enable)
            AUTO_ENABLE=0; shift ;;
        -k|--keep)
            KEEP=1; shift ;;
        -h|--help)
            usage; exit 0 ;;
        *)
            echo "[!] 未知参数: $1"; usage; exit 1 ;;
    esac
done

command -v adb >/dev/null 2>&1 || { echo "[!] 未找到 adb，请先安装 Android SDK platform-tools"; exit 1; }

# ---- 1. 连接设备 ----
if [ -n "$DEVICE" ]; then
    echo "[*] 连接设备: $DEVICE"
    adb connect "$DEVICE" >/dev/null
fi

if ! adb get-state >/dev/null 2>&1; then
    echo "[!] 没有可用设备。请通过 USB 连接或传入 -d <地址>"
    exit 1
fi

# 确认目标应用已安装
if ! adb shell "pm path $PKG" 2>/dev/null | grep -q "package:"; then
    echo "[!] 未安装应用 $PKG"
    exit 1
fi

# ---- 2. 通过 root 启用无障碍服务 ----
if [ "$AUTO_ENABLE" -eq 1 ]; then
    echo "[*] 尝试以 root 启用无障碍服务: $COMPONENT"

    # 先检测 root 是否可用（su 或 adb root）
    if adb shell "su -c 'id'" 2>/dev/null | grep -q "uid=0"; then
        ROOT_SHELL="su -c"
    elif adb root >/dev/null 2>&1; then
        adb wait-for-device >/dev/null 2>&1
        ROOT_SHELL=""
    else
        echo "[!] 设备无 root 权限，无法自动启用。请手动到系统设置开启，或加 --no-enable"
        exit 1
    fi

    run_root() {
        if [ -n "$ROOT_SHELL" ]; then
            adb shell "$ROOT_SHELL '$1'" 2>/dev/null
        else
            adb shell "$1" 2>/dev/null
        fi
    }

    # 追加组件到 enabled_accessibility_services（保留其他已启用的服务）
    ENABLED=$(run_root "settings get secure enabled_accessibility_services" | tr -d '\r')
    case "$ENABLED" in
        *"$COMPONENT"*) ;;
        null|"") run_root "settings put secure enabled_accessibility_services '$COMPONENT'" ;;
        *) run_root "settings put secure enabled_accessibility_services '$ENABLED:$COMPONENT'" ;;
    esac
    run_root "settings put secure accessibility_enabled 1"

    # 验证写入结果
    VERIFY=$(run_root "settings get secure enabled_accessibility_services" | tr -d '\r')
    case "$VERIFY" in
        *"$COMPONENT"*) echo "[✓] 无障碍服务已启用" ;;
        *) echo "[!] 启用失败，请检查 root 权限或手动开启"; exit 1 ;;
    esac

    # 等待服务完成绑定
    echo "[*] 等待服务绑定（3s）..."
    sleep 3
fi

# ---- 3. 清理旧文件并触发导出 ----
adb shell "rm -f '$REMOTE_FILE'" >/dev/null 2>&1 || true
echo "[*] 触发语义树导出（抽象命名通道: $ACTION）"
adb shell am broadcast -a "$ACTION" -p "$PKG" >/dev/null

# ---- 4. 等待语义树写入设备内部存储 ----
echo "[*] 等待语义树写入（最多 ${TIMEOUT}s）..."
i=0
while [ "$i" -lt "$TIMEOUT" ]; do
    if adb shell "test -f '$REMOTE_FILE' && echo OK" 2>/dev/null | grep -q OK; then
        break
    fi
    i=$((i + 1))
    sleep 1
done

if ! adb shell "test -f '$REMOTE_FILE' && echo OK" 2>/dev/null | grep -q OK; then
    echo "[!] 导出超时。请确认无障碍服务已启用："
    echo "    settings put secure enabled_accessibility_services $COMPONENT"
    echo "    settings put secure accessibility_enabled 1"
    exit 1
fi

# ---- 5. 拉取到本地内部存储 ----
mkdir -p "$OUT_DIR"
STAMP=$(date +%Y%m%d_%H%M%S)
LOCAL_FILE="$OUT_DIR/${FILE_NAME%.txt}_$STAMP.txt"
echo "[*] 导出到本地: $LOCAL_FILE"
adb pull "$REMOTE_FILE" "$LOCAL_FILE" >/dev/null

SIZE=$(wc -c < "$LOCAL_FILE" | tr -d ' ')
echo "[✓] 完成: $LOCAL_FILE ($SIZE 字节)"

# ---- 6. 清理设备临时文件 ----
if [ "$KEEP" -eq 0 ]; then
    adb shell "rm -f '$REMOTE_FILE'" >/dev/null 2>&1 || true
    echo "[*] 已清理设备临时文件"
fi
