#!/system/bin/sh
# 免 Root PRoot 模式下常驻守护进程热重连时原子同步最新平台脚本。
set -eu
umask 022
base="${GALIAIS_APP_FILES:-/data/user/0/com.galiais.agent/files}"
root="$base/linux-proot"
source="$base/vm-runtime"
mkdir -p "$root/opt/galiais-codex/android"
ln -sf /opt/galiais-native/libbin_antigravity.so "$root/opt/galiais-codex/usr/lib/chatgpt/resources/agy"
while IFS= read -r name; do
    case "$name" in ''|.*|*[!a-zA-Z0-9._-]*) echo "无效的运行组件文件名" >&2; exit 1 ;; esac
    cp "$source/$name" "$root/opt/galiais-codex/android/$name.next"
    case "$name" in *.sh) chmod 755 "$root/opt/galiais-codex/android/$name.next" ;; *) chmod 644 "$root/opt/galiais-codex/android/$name.next" ;; esac
    mv "$root/opt/galiais-codex/android/$name.next" "$root/opt/galiais-codex/android/$name"
done < "$source/guest-runtime.list"
find "$root/opt/galiais-codex/android" ! -type l -exec chmod a+rX {} + 2>/dev/null || true
