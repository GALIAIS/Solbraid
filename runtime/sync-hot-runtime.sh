#!/system/bin/sh
# 常驻守护进程热重连（reattached）时原子同步最新平台脚本。
set -eu
script_dir=$(cd "$(dirname "$0")" && pwd)
base=$(dirname "$script_dir")
case "$base" in
    /data/user/*/com.galiais.agent/files|/data/data/com.galiais.agent/files) ;;
    *) base=/data/user/0/com.galiais.agent/files ;;
esac
root="$base/linux"
source="$base/vm-runtime"
test "$(id -u)" = 0
mkdir -p "$root/opt/galiais-codex/android"
ln -sf /opt/galiais-native/libbin_antigravity.so "$root/opt/galiais-codex/usr/lib/chatgpt/resources/agy"
while IFS= read -r name; do
    case "$name" in ''|.*|*[!a-zA-Z0-9._-]*) echo "无效的运行组件文件名" >&2; exit 1 ;; esac
    cp "$source/$name" "$root/opt/galiais-codex/android/$name.next"
    case "$name" in *.sh) chmod 755 "$root/opt/galiais-codex/android/$name.next" ;; *) chmod 644 "$root/opt/galiais-codex/android/$name.next" ;; esac
    mv "$root/opt/galiais-codex/android/$name.next" "$root/opt/galiais-codex/android/$name"
done < "$source/guest-runtime.list"
