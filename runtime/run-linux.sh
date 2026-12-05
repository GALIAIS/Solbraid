#!/system/bin/sh
# Root 原生直跑执行器：在隔离的 Ubuntu 24.04 chroot 内直接以应用自身非特权 UID 运行原生 CLI，零 QEMU 开销。
set -eu
script_dir=$(cd "$(dirname "$0")" && pwd)
base=$(dirname "$script_dir")
case "$base" in
    /data/user/*/com.galiais.agent/files|/data/data/com.galiais.agent/files) ;;
    *) base=/data/user/0/com.galiais.agent/files ;;
esac
root="$base/linux"
test "$(id -u)" = 0
test "$#" -gt 0
test -f "$root/.galiais-ready"
test -f "$base/native-lib.path"
IFS= read -r nlib < "$base/native-lib.path"
test -d "$nlib" && test -f "$nlib/libbin_codex.so"
test -f "$nlib/libbin_codex_code_mode_host.so"

uid=$(stat -c %u "$base")
# 允许主用户及工作资料/多用户（appId = uid % 100000 位于 10000..99999）
app_id=$((uid % 100000))
test "$app_id" -ge 10000 && test "$app_id" -lt 100000

is_mounted() {
    local sub="$1"
    if grep -qF " ${root}${sub} " /proc/mounts; then
        return 0
    fi
    case "$base" in
        /data/data/com.galiais.agent/files)
            grep -qF " /data/user/0/com.galiais.agent/files/linux${sub} " /proc/mounts
            return $?
            ;;
    esac
    return 1
}

setup_mounts() {
    mkdir -p "$root/proc" "$root/dev" "$root/tmp" "$root/opt/galiais-native" "$root/home/agent/workspace"
    chmod 1777 "$root/tmp"
    if ! is_mounted "/proc"; then
        mount -t proc -o nosuid,nodev,noexec,hidepid=2 proc "$root/proc" 2>/dev/null \
            || mount -t proc -o nosuid,nodev,noexec proc "$root/proc"
    fi
    if ! is_mounted "/dev"; then
        mount -t tmpfs -o mode=755,size=1m,nosuid,noexec tmpfs "$root/dev"
        for device in null:1:3 zero:1:5 random:1:8 urandom:1:9 tty:5:0; do
            name=${device%%:*}
            rest=${device#*:}
            major=${rest%:*}
            minor=${rest#*:}
            test -e "$root/dev/$name" || mknod "$root/dev/$name" c "$major" "$minor"
            chmod 666 "$root/dev/$name"
        done
        ln -sf /proc/self/fd "$root/dev/fd"
    fi
    mkdir -p "$root/dev/shm" "$root/dev/pts"
    if ! is_mounted "/dev/shm"; then
        mount -t tmpfs -o mode=1777,size=64m,nosuid,nodev,noexec tmpfs "$root/dev/shm" 2>/dev/null || chmod 1777 "$root/dev/shm"
    fi
    if ! is_mounted "/dev/pts"; then
        mount -t devpts -o newinstance,ptmxmode=0666,mode=0620 devpts "$root/dev/pts"
    fi
    ln -sf pts/ptmx "$root/dev/ptmx"

    # Codex 按 /proc/self/exe 查找同目录的 Code Mode Host，文件挂载可保留入口路径。
    resources="$root/opt/galiais-codex/usr/lib/chatgpt/resources"
    codex_entry="$resources/codex"
    mkdir -p "$resources"
    if test -L "$codex_entry"; then rm -f "$codex_entry"; fi
    if ! test -e "$codex_entry"; then : > "$codex_entry"; fi
    test -f "$codex_entry"
    ln -sf /opt/galiais-native/libbin_codex_code_mode_host.so "$resources/codex-code-mode-host"

    prev_nlib=""
    if test -f "$root/opt/.galiais-nlib"; then
        IFS= read -r prev_nlib < "$root/opt/.galiais-nlib" || true
    fi
    if test "$prev_nlib" != "$nlib" || ! test "$root/opt/galiais-native/libbin_codex.so" -ef "$nlib/libbin_codex.so"; then
        if is_mounted "/opt/galiais-codex/usr/lib/chatgpt/resources/codex"; then
            umount "$codex_entry" 2>/dev/null || umount -l "$codex_entry" || true
        fi
        umount "$root/opt/galiais-native" 2>/dev/null || umount -l "$root/opt/galiais-native" 2>/dev/null || true
        mount -o bind "$nlib" "$root/opt/galiais-native"
        printf '%s\n' "$nlib" > "$root/opt/.galiais-nlib"
    fi
    if ! test "$codex_entry" -ef "$nlib/libbin_codex.so"; then
        if is_mounted "/opt/galiais-codex/usr/lib/chatgpt/resources/codex"; then
            umount "$codex_entry" 2>/dev/null || umount -l "$codex_entry" || true
        fi
        mount -o bind "$nlib/libbin_codex.so" "$codex_entry"
    fi
    if ! test "$codex_entry" -ef "$nlib/libbin_codex.so" || ! test -x "$codex_entry"; then
        echo 'Codex 启动组件加载失败' >&2
        exit 1
    fi
}

# 用原子目录锁串行化并发挂载，并具备死进程/超时锁自愈能力，消除多通道同时启动时的 mount/mknod 竞态与残留锁死锁
lock_dir="$base/.linux-mount.lock"
lock_acquired=0
for _try in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19 20; do
    if mkdir "$lock_dir" 2>/dev/null; then
        printf '%s\n' "$$" > "$lock_dir/pid" 2>/dev/null || true
        lock_acquired=1
        break
    fi
    # 检测陈旧锁：持锁进程已退出或锁目录存在超过 30 秒则自动回收
    if test -d "$lock_dir"; then
        owner_pid=$(cat "$lock_dir/pid" 2>/dev/null || true)
        lock_mtime=$(stat -c %Y "$lock_dir" 2>/dev/null || echo 0)
        now_sec=$(date +%s 2>/dev/null || echo 0)
        stale=0
        case "$owner_pid" in
            ''|*[!0-9]*)
                if test "$now_sec" -gt 0 && test "$lock_mtime" -gt 0 && test $((now_sec - lock_mtime)) -ge 15; then stale=1; fi
                ;;
            *)
                if ! kill -0 "$owner_pid" 2>/dev/null; then stale=1; fi
                if test "$now_sec" -gt 0 && test "$lock_mtime" -gt 0 && test $((now_sec - lock_mtime)) -ge 30; then stale=1; fi
                ;;
        esac
        if test "$stale" = 1; then
            rm -f "$lock_dir/pid" 2>/dev/null || true
            rmdir "$lock_dir" 2>/dev/null || true
            continue
        fi
    fi
    sleep 0.1 2>/dev/null || sleep 1
done
if test "$lock_acquired" = 1; then
    trap 'rm -f "$lock_dir/pid" 2>/dev/null || true; rmdir "$lock_dir" 2>/dev/null || true' EXIT
    setup_mounts
    rm -f "$lock_dir/pid" 2>/dev/null || true
    rmdir "$lock_dir" 2>/dev/null || true
    trap - EXIT
else
    echo '等待 chroot 挂载锁超时，拒绝无锁挂载' >&2
    exit 1
fi

# 系统级保活加固：在 setpriv 降权至应用 UID 之前，将本进程迁出 Android 应用 cgroup（防 Freezer 冻结与划卡/killUid 连坐）
# 并设置内核 oom_score_adj = -500（抗 lmkd 内存查杀）；由本进程派生的常驻守护进程会自动继承该逃逸态与 OOM 保护。
for _cg in /sys/fs/cgroup/cgroup.procs /sys/fs/cgroup/system/cgroup.procs; do
    if test -w "$_cg"; then
        if printf '%s\n' "$$" > "$_cg" 2>/dev/null; then
            break
        fi
    fi
done
for _cg in \
    /dev/freezer/cgroup.procs \
    /sys/fs/cgroup/freezer/cgroup.procs \
    /dev/cpuctl/cgroup.procs \
    /dev/cpuctl/top-app/cgroup.procs \
    /dev/cpuset/cgroup.procs \
    /dev/memcg/cgroup.procs \
    /sys/fs/cgroup/memory/cgroup.procs \
    /dev/stune/cgroup.procs \
    /dev/blkio/cgroup.procs; do
    if test -w "$_cg"; then
        printf '%s\n' "$$" > "$_cg" 2>/dev/null || true
    fi
done
if test -w "/proc/$$/oom_score_adj"; then
    printf '%s\n' "-500" > "/proc/$$/oom_score_adj" 2>/dev/null || true
fi

exec chroot "$root" /usr/bin/setpriv --reuid="$uid" --regid="$uid" --groups=3003,"$uid" \
    /usr/bin/env -i \
    HOME=/home/agent \
    USER=agent \
    LOGNAME=agent \
    LANG=C.UTF-8 \
    SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt \
    PATH=/opt/galiais-codex/usr/lib/chatgpt/resources:/home/agent/.local/bin:/home/agent/.galiais/npm-global/bin:/usr/local/bin:/usr/bin:/bin \
    GALIAIS_RUNTIME_MODE=root \
    GALIAIS_LAUNCH_ID="${GALIAIS_LAUNCH_ID:-}" \
    GALIAIS_RUNTIME_GENERATION="$nlib" \
    /bin/sh -c 'cd /home/agent/workspace && exec "$@"' -- "$@"
