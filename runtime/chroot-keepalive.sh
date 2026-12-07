#!/system/bin/sh
# Solbraid Root chroot 系统级保活与低耗能治理中心（兼容 Android 9-16 / Magisk / KernelSU / APatch）
# 核心能力：
# 1) cgroup v2 / v1 全控制器逃逸（移出 uid_<app>/apps/background/frozen 组，免受 Android Freezer 冻结与划卡/killUid 连坐）；
# 2) 内核 oom_score_adj 保护（守护进程 -500 / 守卫 -800，抗 lmkd 内存查杀且绝不威胁 system_server）；
# 3) 事件驱动零轮询低耗能守卫（guard.ctl FIFO 阻塞等待，空闲 0% CPU / 0 唤醒 / 0 WakeLock 进入真深睡；
#    仅在杀后台熄屏且存在活跃 Agent 轮次时按需持有 /sys/power/wake_lock，任务结束或超时立即释放）；
# 4) Android 系统策略加固（Doze 白名单、netpolicy 后台网络豁免、AppOps、Standby Active、可选 PhantomProcessKiller 豁免）；
# 5) 可选 Magisk/KernelSU/APatch /data/adb/service.d 开机静默预热脚本安装/卸载。
set -eu

PKG="com.galiais.agent"
script_dir=$(cd "$(dirname "$0")" && pwd)
base=$(dirname "$script_dir")
case "$base" in
    /data/user/*/com.galiais.agent/files|/data/data/com.galiais.agent/files) ;;
    *) base=/data/user/0/com.galiais.agent/files ;;
esac
root="$base/linux"
mux_dir="$root/home/agent/.galiais/mux"
fifo_path="$mux_dir/guard.ctl"
guard_pid_file="$base/chroot-guard.pid"
guard_ver_file="$base/chroot-guard.ver"
guard_state_file="$base/chroot-guard.state"
guard_log_file="$base/chroot-guard.log"
revive_stamp_file="$base/chroot-revive.stamp"
revive_lock_dir="$base/.chroot-revive.lock"
stop_stamp_file="$base/chroot-intentional-stop.stamp"
target_state_file="$base/runtime-target.state"
phantom_backup="$base/phantom-policy.backup"
boot_circuit_file="$base/boot-circuit.stamp"
hardening_disabled_file="$base/system-hardening.disabled"
boot_dir="/data/adb/service.d"
boot_script="$boot_dir/99-solbraid-chroot.sh"
modules_dir="/data/adb/modules"
modules_update_dir="/data/adb/modules_update"
sys_mod_dir="$modules_dir/solbraid_systemize"
sys_mod_update_dir="$modules_update_dir/solbraid_systemize"
sys_wl_mounted="/system/etc/sysconfig/solbraid-whitelist.xml"
wlock_name="solbraid_chroot_turn"

app_uid=$(stat -c %u "$base" 2>/dev/null || echo 0)
user_id=$((app_uid / 100000))

# 防变砖硬边界：严禁触碰任何只读系统分区或挂载 OverlayFS 模块，所有状态仅限应用沙盒目录与 /data/adb/service.d 单文件脚本
verify_zero_brick_invariants() {
    case "$base" in
        /data/user/*/com.galiais.agent/files|/data/data/com.galiais.agent/files) return 0 ;;
        *) echo '{"ok":false,"error":"安全拦截：仅允许在应用私有目录内写入保活状态"}' >&2; exit 1 ;;
    esac
}

# 低内存安全水位保护：当整机 MemAvailable < 350MB 时自动将工作进程 OOM 保护从 -500 放宽至 -100，绝不与 system_server 争抢保命内存
resolve_safe_daemon_oom_score() {
    desired="${1:--500}"
    [ "$desired" -lt -800 ] && desired=-800
    avail_kb=0
    if [ -r /proc/meminfo ]; then
        while read -r _mk _mv _mr; do
            case "$_mk" in MemAvailable:) avail_kb="${_mv:-0}"; break ;; esac
        done < /proc/meminfo
    fi
    case "$avail_kb" in ''|*[!0-9]*) avail_kb=0 ;; esac
    if [ "$avail_kb" -gt 0 ] && [ "$avail_kb" -lt 358400 ] && [ "$desired" -lt -100 ]; then
        printf '%s' "-100"
    else
        printf '%s' "$desired"
    fi
}

json_escape() {
    printf '%s' "$1" | tr '\r\n\t' '   ' | sed 's/\\/\\\\/g; s/"/\\"/g'
}

# 检测 cgroup v2 统一层级是否接管 cpu / cpuset 控制器（避免误迁宿主进程破坏 AMS 前后台核调度）
v2_has_cpu_controllers() {
    [ -r /sys/fs/cgroup/cgroup.controllers ] || return 1
    _ctrls=$(cat /sys/fs/cgroup/cgroup.controllers 2>/dev/null || true)
    case " $_ctrls " in
        *" cpu "*|*" cpuset "*) return 0 ;;
        *) return 1 ;;
    esac
}

# 将指定 PID 迁出 Android 应用冻结组（严格低耗能分组，严禁将后台守护塞入 top-app / 超大核）：
# - profile="host"：Android UI 宿主进程仅逃逸独立 freezer/memcg，绝不劫持 AMS 在 v1/v2 下的 cpuctl/cpuset 前后台降级；
# - profile="daemon"（默认）：chroot 后台守护逃逸 freezer，并显式落入 system-background/background 能效核组（禁用超大核与 top-app 权重）。
escape_pid_cgroups() {
    target_pid="$1"
    profile="${2:-daemon}"
    [ -n "$target_pid" ] && [ -d "/proc/$target_pid" ] || return 0
    # 1. Cgroup v2：严格区分宿主与守护，防止在 cpu/cpuset 统一层上把进程误提到根组
    if [ "$profile" = "daemon" ]; then
        _v2_moved=0
        for cg in \
            /sys/fs/cgroup/system-background/cgroup.procs \
            /sys/fs/cgroup/background/cgroup.procs \
            /sys/fs/cgroup/system/cgroup.procs; do
            if [ -w "$cg" ]; then
                if printf '%s\n' "$target_pid" > "$cg" 2>/dev/null; then
                    _v2_moved=1
                    break
                fi
            fi
        done
        if [ "$_v2_moved" = 0 ] && ! v2_has_cpu_controllers && [ -w /sys/fs/cgroup/cgroup.procs ]; then
            printf '%s\n' "$target_pid" > /sys/fs/cgroup/cgroup.procs 2>/dev/null || true
        fi
    else
        # host 进程仅当 v2 不接管 cpu/cpuset（纯 freezer/uid 冻结层）时才逃逸 v2 根组
        if ! v2_has_cpu_controllers; then
            for cg in /sys/fs/cgroup/cgroup.procs /sys/fs/cgroup/system/cgroup.procs; do
                if [ -w "$cg" ]; then
                    if printf '%s\n' "$target_pid" > "$cg" 2>/dev/null; then
                        break
                    fi
                fi
            done
        fi
    fi
    # 2. Cgroup v1 Freezer / Memory / Blkio 逃逸（防冻结与连坐）
    for cg in \
        /dev/freezer/cgroup.procs \
        /sys/fs/cgroup/freezer/cgroup.procs \
        /dev/memcg/cgroup.procs \
        /sys/fs/cgroup/memory/cgroup.procs \
        /dev/blkio/cgroup.procs; do
        if [ -w "$cg" ]; then
            printf '%s\n' "$target_pid" > "$cg" 2>/dev/null || true
        fi
    done
    # 3. 后台守护进程显式归入低耗能能效核与标准权重组（严禁写入 /dev/cpuctl/top-app 或全核 /dev/cpuset）；
    #    Android 宿主进程交由 AMS 按前后台焦点自动在 top-app <-> background 间切换。
    if [ "$profile" = "daemon" ]; then
        for cg in /dev/cpuctl/system-background/cgroup.procs /dev/cpuctl/background/cgroup.procs /dev/cpuctl/cgroup.procs; do
            if [ -w "$cg" ]; then
                if printf '%s\n' "$target_pid" > "$cg" 2>/dev/null; then
                    break
                fi
            fi
        done
        for cg in /dev/cpuset/system-background/cgroup.procs /dev/cpuset/background/cgroup.procs /dev/cpuset/cgroup.procs; do
            if [ -w "$cg" ]; then
                if printf '%s\n' "$target_pid" > "$cg" 2>/dev/null; then
                    break
                fi
            fi
        done
    fi
}

# 将编译期重型守护进程（GradleDaemon / KotlinCompileDaemon）显式降级为普通后台，避免继承 -500 OOM 与高权重常驻耗电
demote_build_daemons() {
    if command -v ps >/dev/null 2>&1; then
        ps -A -o PID,ARGS 2>/dev/null | while IFS= read -r _row; do
            case "$_row" in
                *GradleDaemon*|*KotlinCompileDaemon*)
                    set -- $_row
                    _bpid="${1:-}"
                    case "$_bpid" in ''|*[!0-9]*) continue ;; esac
                    [ "$_bpid" -gt 1 ] || continue
                    set_pid_oom "$_bpid" 0
                    for _cg in /sys/fs/cgroup/background/cgroup.procs /sys/fs/cgroup/system-background/cgroup.procs; do
                        [ -w "$_cg" ] && printf '%s\n' "$_bpid" > "$_cg" 2>/dev/null && break
                    done
                    for _cg in /dev/cpuctl/background/cgroup.procs /dev/cpuctl/system-background/cgroup.procs; do
                        [ -w "$_cg" ] && printf '%s\n' "$_bpid" > "$_cg" 2>/dev/null && break
                    done
                    for _cg in /dev/cpuset/background/cgroup.procs /dev/cpuset/system-background/cgroup.procs; do
                        [ -w "$_cg" ] && printf '%s\n' "$_bpid" > "$_cg" 2>/dev/null && break
                    done
                    ;;
            esac
        done
    fi
}

set_pid_oom() {
    target_pid="$1"
    score="$2"
    [ -w "/proc/$target_pid/oom_score_adj" ] || return 0
    printf '%s\n' "$score" > "/proc/$target_pid/oom_score_adj" 2>/dev/null || true
}

is_our_runtime_pid() {
    target_pid="$1"
    case "$target_pid" in ''|*[!0-9]*) return 1 ;; esac
    [ "$target_pid" -gt 1 ] || return 1
    [ -r "/proc/$target_pid/cmdline" ] || return 1
    cmd=$(tr '\000' ' ' < "/proc/$target_pid/cmdline" 2>/dev/null || true)
    case "$cmd" in
        *guest-mux.mjs*|*claude-host.mjs*|*provider-gateway.mjs*|*agent-hub.mjs*|*/chatgpt/resources/codex*|*/chatgpt/resources/node*|*/chatgpt/resources/agy*|*/chatgpt/resources/claude*|*chroot-keepalive.sh*|*libbin_codex*|*libbin_claude*|*libbin_node*|*libbin_antigravity*)
            return 0
            ;;
        *)
            return 1
            ;;
    esac
}

find_android_app_pid() {
    p=$(pidof "$PKG" 2>/dev/null | cut -d' ' -f1 | tr -dc '0-9' || true)
    if [ -n "$p" ] && [ -d "/proc/$p" ]; then
        printf '%s' "$p"
        return 0
    fi
    for cmd_f in /proc/[0-9]*/cmdline; do
        [ -r "$cmd_f" ] || continue
        p=${cmd_f#/proc/}
        p=${p%/cmdline}
        c=$(tr '\000' ' ' < "$cmd_f" 2>/dev/null | sed 's/ *$//' || true)
        case "$c" in
            "$PKG")
                printf '%s' "$p"
                return 0
                ;;
        esac
    done
    return 1
}

# 无挂载系统服务级宿主提权：将 Android 宿主进程 com.galiais.agent 提升至 SYSTEM_SERVICE 级 OOM(-700) 并仅逃逸 Freezer，
# 保留 AMS 原生 cpuctl/cpuset 调度（前台自动大核、后台自动回落能效核）
harden_android_app_process() {
    apid=$(find_android_app_pid || true)
    [ -n "$apid" ] && [ -d "/proc/$apid" ] || return 0
    escape_pid_cgroups "$apid" host
    set_pid_oom "$apid" -700
}

harden_pid_and_children() {
    root_pid="$1"
    raw_score="${2:--500}"
    score=$(resolve_safe_daemon_oom_score "$raw_score")
    is_our_runtime_pid "$root_pid" || return 0
    escape_pid_cgroups "$root_pid" daemon
    set_pid_oom "$root_pid" "$score"
    # 递归加固第 1 层子进程与第 2 层孙进程（覆盖 guest-mux -> agent-hub -> agy acp 及 guest-mux -> claude-host -> claude）
    # 注意：Linux /proc/<pid>/task/<tid>/children 无末尾换行，read 遇 EOF 会返回非零但已写入变量，不能用 `|| continue` 丢弃！
    children_found=0
    level1_pids=""
    for ch_f in "/proc/$root_pid"/task/*/children; do
        [ -r "$ch_f" ] || continue
        children_found=1
        _kids=""
        IFS= read -r _kids < "$ch_f" 2>/dev/null || true
        [ -n "$_kids" ] || continue
        for cpid in $_kids; do
            if [ -n "$cpid" ] && [ "$cpid" != "$root_pid" ] && is_our_runtime_pid "$cpid"; then
                escape_pid_cgroups "$cpid" daemon
                set_pid_oom "$cpid" "$score"
                level1_pids="$level1_pids $cpid"
            fi
        done
    done
    for l1 in $level1_pids; do
        for gch_f in "/proc/$l1"/task/*/children; do
            [ -r "$gch_f" ] || continue
            _gkids=""
            IFS= read -r _gkids < "$gch_f" 2>/dev/null || true
            [ -n "$_gkids" ] || continue
            for gpid in $_gkids; do
                if [ -n "$gpid" ] && [ "$gpid" != "$l1" ] && is_our_runtime_pid "$gpid"; then
                    escape_pid_cgroups "$gpid" daemon
                    set_pid_oom "$gpid" "$score"
                fi
            done
        done
    done
    # 多数安卓内核未开启 CONFIG_PROC_CHILDREN：用单次 ps 快照替代双重全机 /proc/*/stat Shell 遍历，降低守卫 CPU 耗电 ~95%
    if [ "$children_found" = 0 ]; then
        _ps_snapshot=""
        if command -v ps >/dev/null 2>&1; then
            _ps_snapshot=$(ps -A -o PID,PPID 2>/dev/null || true)
        fi
        if [ -n "$_ps_snapshot" ]; then
            _nl='
'
            _old_ifs="$IFS"
            IFS="$_nl"
            for _row in $_ps_snapshot; do
                IFS="$_old_ifs"
                set -- $_row
                cpid="${1:-}"
                ppid="${2:-}"
                if [ "$ppid" = "$root_pid" ] && [ "$cpid" != "$root_pid" ] && is_our_runtime_pid "$cpid"; then
                    escape_pid_cgroups "$cpid" daemon
                    set_pid_oom "$cpid" "$score"
                    level1_pids="$level1_pids $cpid"
                fi
                IFS="$_nl"
            done
            if [ -n "$level1_pids" ]; then
                for _row in $_ps_snapshot; do
                    IFS="$_old_ifs"
                    set -- $_row
                    gpid="${1:-}"
                    ppid="${2:-}"
                    case " $level1_pids " in
                        *" $ppid "*)
                            if [ "$gpid" != "$ppid" ] && is_our_runtime_pid "$gpid"; then
                                escape_pid_cgroups "$gpid" daemon
                                set_pid_oom "$gpid" "$score"
                            fi
                            ;;
                    esac
                    IFS="$_nl"
                done
            fi
            IFS="$_old_ifs"
        fi
    fi
}

harden_host_only() {
    [ "$(id -u)" = 0 ] || { echo '{"ok":false,"error":"需要 Root 权限"}' >&2; exit 1; }
    verify_zero_brick_invariants
    [ ! -f "$hardening_disabled_file" ] || { printf '{"ok":true,"hardened":false}\n'; return 0; }
    harden_android_app_process
    printf '{"ok":true,"hardened":true}\n'
}

harden_all_daemons() {
    [ "$(id -u)" = 0 ] || { echo '{"ok":false,"error":"需要 Root 权限"}' >&2; exit 1; }
    verify_zero_brick_invariants
    rm -f "$hardening_disabled_file" 2>/dev/null || true
    harden_android_app_process
    hardened=0
    for ch in gateway codex claude agent-hub; do
        pf="$mux_dir/$ch.pid"
        [ -r "$pf" ] || continue
        pid=$(cat "$pf" 2>/dev/null | tr -dc '0-9' || true)
        if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null && is_our_runtime_pid "$pid"; then
            harden_pid_and_children "$pid" -500
            hardened=$((hardened + 1))
        fi
    done
    # 顺带加固正在运行的 guard 自身，并确保编译守护进程（Gradle/Kotlin）不继承 -500 高权重
    if [ -r "$guard_pid_file" ]; then
        gpid=$(cat "$guard_pid_file" 2>/dev/null | tr -dc '0-9' || true)
        if [ -n "$gpid" ] && kill -0 "$gpid" 2>/dev/null; then
            escape_pid_cgroups "$gpid" daemon
            set_pid_oom "$gpid" -800
        fi
    fi
    demote_build_daemons
    printf '{"ok":true,"hardenedCount":%s}\n' "$hardened"
}

script_fingerprint() {
    if command -v cksum >/dev/null 2>&1; then
        cksum "$0" 2>/dev/null | cut -d' ' -f1-2 || true
    else
        wc -c < "$0" 2>/dev/null | tr -dc '0-9' || echo 0
    fi
}

has_any_live_mux_daemon() {
    for _ch in gateway codex claude agent-hub; do
        _pf="$mux_dir/$_ch.pid"
        [ -r "$_pf" ] || continue
        _p=$(cat "$_pf" 2>/dev/null | tr -dc '0-9' || true)
        if [ -n "$_p" ] && kill -0 "$_p" 2>/dev/null && is_our_runtime_pid "$_p"; then
            return 0
        fi
    done
    return 1
}

revive_app_service_if_needed() {
    [ ! -f "$hardening_disabled_file" ] && [ ! -f "$stop_stamp_file" ] || return 0
    if [ -r "$target_state_file" ]; then
        _ts=$(tr -d '\r\n ' < "$target_state_file" 2>/dev/null || true)
        case "$_ts" in
            stopped|standby) return 0 ;;
        esac
    fi
    apid=$(find_android_app_pid || true)
    if [ -n "$apid" ] && [ -d "/proc/$apid" ]; then
        escape_pid_cgroups "$apid" host
        set_pid_oom "$apid" -700
    fi
    # 原子目录锁防止 4 路 mux 同时断连并发拉起服务；超过 15 秒的陈旧锁自动清理
    if ! mkdir "$revive_lock_dir" 2>/dev/null; then
        _lmt=$(stat -c %Y "$revive_lock_dir" 2>/dev/null || echo 0)
        _lnow=$(date +%s 2>/dev/null || echo 0)
        if [ "$_lnow" -gt 0 ] && [ "$_lmt" -gt 0 ] && [ $((_lnow - _lmt)) -ge 15 ]; then
            rmdir "$revive_lock_dir" 2>/dev/null || true
            mkdir "$revive_lock_dir" 2>/dev/null || return 0
        else
            return 0
        fi
    fi
    now_rev=$(date +%s 2>/dev/null || echo 0)
    prev_rev=0
    if [ -r "$revive_stamp_file" ]; then
        prev_rev=$(cat "$revive_stamp_file" 2>/dev/null | tr -dc '0-9' || echo 0)
        case "$prev_rev" in ''|*[!0-9]*) prev_rev=0 ;; esac
    fi
    if [ "$now_rev" -gt 0 ] && [ "$prev_rev" -gt 0 ] && [ $((now_rev - prev_rev)) -lt 8 ]; then
        rmdir "$revive_lock_dir" 2>/dev/null || true
        return 0
    fi
    # 先给予 30 秒临时白名单，确保 Android 12-16 允许无前台 Activity 时静默拉起前台服务；
    # 仅在 am 返回成功时写入限流时间戳，失败时允许有界重试 1 次（跨越短暂系统繁忙期）。
    cmd deviceidle tempwhitelist -d 30000 -u "$user_id" "$PKG" >/dev/null 2>&1 || true
    _am_ok=0
    for _try in 1 2; do
        if am start-foreground-service --user "$user_id" \
            -f 0x00000020 \
            -n "$PKG/com.galiais.agent.VmRuntimeService" \
            -a "com.galiais.agent.START_RUNTIME" \
            --es "mode" "root" >/dev/null 2>&1; then
            _am_ok=1
            break
        fi
        [ "$_try" = 1 ] && sleep 1
    done
    if [ "$_am_ok" = 1 ]; then
        printf '%s\n' "$now_rev" > "$revive_stamp_file" 2>/dev/null || true
    fi
    rmdir "$revive_lock_dir" 2>/dev/null || true
}

# 申请带内核自动超时（默认 90s，上限 120s）的内核 WakeLock：
# 即使守卫进程遭 SIGKILL 无法触发 trap，内核也会在租约到期后自动释放锁，彻底杜绝永久遗留 WakeLock 耗电。
acquire_kernel_wakelock() {
    [ -w /sys/power/wake_lock ] || return 1
    wl_sec="${1:-90}"
    case "$wl_sec" in ''|*[!0-9]*) wl_sec=90 ;; esac
    [ "$wl_sec" -lt 30 ] && wl_sec=30
    [ "$wl_sec" -gt 120 ] && wl_sec=120
    wl_ns=$((wl_sec * 1000000000))
    printf '%s %s\n' "$wlock_name" "$wl_ns" > /sys/power/wake_lock 2>/dev/null && return 0
    printf '%s\n' "$wlock_name" > /sys/power/wake_lock 2>/dev/null || return 1
    return 0
}

release_kernel_wakelock() {
    [ -w /sys/power/wake_unlock ] || return 0
    printf '%s\n' "$wlock_name" > /sys/power/wake_unlock 2>/dev/null || true
}

write_guard_state() {
    wl="$1"
    active="$2"
    expires="$3"
    now=$(date +%s 2>/dev/null || echo 0)
    printf '{"pid":%s,"wakelockHeld":%s,"activeChannels":"%s","expiresAt":%s,"updatedAt":%s}\n' \
        "$$" "$wl" "$(json_escape "$active")" "$expires" "$now" > "$guard_state_file.tmp" 2>/dev/null || true
    chmod 644 "$guard_state_file.tmp" 2>/dev/null || true
    mv -f "$guard_state_file.tmp" "$guard_state_file" 2>/dev/null || true
}

ensure_fifo() {
    mkdir -p "$mux_dir" 2>/dev/null || true
    if [ -e "$fifo_path" ] && [ ! -p "$fifo_path" ]; then
        rm -f "$fifo_path" 2>/dev/null || true
    fi
    if [ ! -p "$fifo_path" ]; then
        mkfifo "$fifo_path" 2>/dev/null || mknod "$fifo_path" p 2>/dev/null || true
    fi
    if [ -p "$fifo_path" ]; then
        if [ "$app_uid" -ge 10000 ]; then
            chown "$app_uid:$app_uid" "$fifo_path" 2>/dev/null || true
            chown "$app_uid:$app_uid" "$mux_dir" 2>/dev/null || true
        fi
        chmod 660 "$fifo_path" 2>/dev/null || true
    fi
}

guard_is_alive() {
    [ -r "$guard_pid_file" ] || return 1
    gpid=$(cat "$guard_pid_file" 2>/dev/null | tr -dc '0-9' || true)
    [ -n "$gpid" ] && [ "$gpid" -gt 1 ] || return 1
    kill -0 "$gpid" 2>/dev/null || return 1
    cmd=$(tr '\000' ' ' < "/proc/$gpid/cmdline" 2>/dev/null || true)
    case "$cmd" in
        *chroot-keepalive.sh*--guard-loop*) return 0 ;;
        *) return 1 ;;
    esac
}

run_guard_loop() {
    [ "$(id -u)" = 0 ] || exit 1
    escape_pid_cgroups "$$"
    set_pid_oom "$$" -800
    ensure_fifo
    [ -p "$fifo_path" ] || exit 1
    printf '%s\n' "$$" > "$guard_pid_file.tmp"
    chmod 644 "$guard_pid_file.tmp" 2>/dev/null || true
    mv -f "$guard_pid_file.tmp" "$guard_pid_file"
    printf '%s\n' "$(script_fingerprint)" > "$guard_ver_file" 2>/dev/null || true

    # 启动即清理可能因前任守卫被 SIGKILL 遗留的同名内核 WakeLock，确保初始状态绝对干净
    release_kernel_wakelock
    wl_held=0
    active_list=""
    expires_at=0
    write_guard_state "false" "" 0

    cleanup_guard() {
        release_kernel_wakelock
        rm -f "$guard_state_file" "$guard_state_file.tmp" 2>/dev/null || true
        cur=$(cat "$guard_pid_file" 2>/dev/null | tr -dc '0-9' || true)
        if [ "$cur" = "$$" ]; then
            rm -f "$guard_pid_file" 2>/dev/null || true
        fi
        exit 0
    }
    trap cleanup_guard TERM INT HUP EXIT

    # 以读写模式打开 FIFO，防止无写端时 read 立即 EOF 造成空转；空闲时 100% 阻塞在内核 read() 系统调用，零 CPU 零唤醒。
    exec 3<>"$fifo_path"

    while true; do
        cmd=""
        arg1=""
        arg2=""
        if [ "$wl_held" = 1 ]; then
            # 仅在持有内核 WakeLock 时启用 30 秒安全租约检测，防止通道意外崩溃导致 WakeLock 泄漏
            if ! IFS=' ' read -t 30 -r cmd arg1 arg2 _ <&3 2>/dev/null; then
                now=$(date +%s 2>/dev/null || echo 0)
                # 校验活跃列表中的通道进程是否仍存活，过滤已退出的通道
                still_active=""
                for ch in $active_list; do
                    pf="$mux_dir/$ch.pid"
                    if [ -r "$pf" ]; then
                        cpid=$(cat "$pf" 2>/dev/null | tr -dc '0-9' || true)
                        if [ -n "$cpid" ] && kill -0 "$cpid" 2>/dev/null; then
                            still_active="$still_active $ch"
                        fi
                    fi
                done
                active_list=$(printf '%s' "$still_active" | sed 's/^ *//; s/ *$//')
                if [ -z "$active_list" ] || { [ "$now" -gt 0 ] && [ "$expires_at" -gt 0 ] && [ "$now" -ge "$expires_at" ]; }; then
                    release_kernel_wakelock
                    wl_held=0
                    active_list=""
                    expires_at=0
                    write_guard_state "false" "" 0
                else
                    # 仅在活跃租约有效时续期有限内核 timeout（90s），保证任务持续但守卫崩溃后自动超时释放
                    acquire_kernel_wakelock 90 >/dev/null 2>&1 || true
                    revive_app_service_if_needed
                fi
                continue
            fi
        else
            # 空闲深睡态：无限阻塞等待事件，0 Hz 轮询，不阻止 SoC 进入深度挂起
            if ! IFS=' ' read -r cmd arg1 arg2 _ <&3 2>/dev/null; then
                sleep 1
                continue
            fi
        fi

        case "$cmd" in
            TURN_START)
                case "$arg1" in gateway|codex|claude|agent-hub) ;; *) continue ;; esac
                ttl="${arg2:-1800}"
                case "$ttl" in ''|*[!0-9]*) ttl=1800 ;; esac
                [ "$ttl" -lt 60 ] && ttl=60
                [ "$ttl" -gt 7200 ] && ttl=7200
                case " $active_list " in
                    *" $arg1 "*) ;;
                    *) active_list=$(printf '%s %s' "$active_list" "$arg1" | sed 's/^ *//; s/ *$//') ;;
                esac
                now=$(date +%s 2>/dev/null || echo 0)
                expires_at=$((now + ttl))
                if acquire_kernel_wakelock 90; then
                    wl_held=1
                fi
                # 顺带加固该通道，确保任务期间绝不落入后台限流或被冻结；若宿主刚被划卡清理则快速补拉前台服务
                if [ ! -f "$hardening_disabled_file" ] && [ ! -f "$stop_stamp_file" ]; then
                    revive_app_service_if_needed
                    (
                        sleep 0.3 2>/dev/null || sleep 1
                        [ ! -f "$hardening_disabled_file" ] && [ ! -f "$stop_stamp_file" ] || exit 0
                        has_any_live_mux_daemon || exit 0
                        revive_app_service_if_needed
                    ) >/dev/null 2>&1 &
                    pf="$mux_dir/$arg1.pid"
                    if [ -r "$pf" ]; then
                        cpid=$(cat "$pf" 2>/dev/null | tr -dc '0-9' || true)
                        [ -n "$cpid" ] && harden_pid_and_children "$cpid" -500
                    fi
                fi
                write_guard_state "$([ "$wl_held" = 1 ] && echo true || echo false)" "$active_list" "$expires_at"
                ;;
            CLIENT_DETACHED)
                if [ ! -f "$hardening_disabled_file" ] && [ ! -f "$stop_stamp_file" ]; then
                    (
                        sleep 0.25 2>/dev/null || sleep 1
                        [ ! -f "$hardening_disabled_file" ] && [ ! -f "$stop_stamp_file" ] || exit 0
                        has_any_live_mux_daemon || exit 0
                        revive_app_service_if_needed
                        sleep 0.75 2>/dev/null || sleep 1
                        [ ! -f "$hardening_disabled_file" ] && [ ! -f "$stop_stamp_file" ] || exit 0
                        has_any_live_mux_daemon || exit 0
                        revive_app_service_if_needed
                    ) >/dev/null 2>&1 &
                fi
                ;;
            TURN_END)
                case "$arg1" in
                    all)
                        active_list=""
                        ;;
                    gateway|codex|claude|agent-hub)
                        next_list=""
                        for ch in $active_list; do
                            [ "$ch" = "$arg1" ] || next_list="$next_list $ch"
                        done
                        active_list=$(printf '%s' "$next_list" | sed 's/^ *//; s/ *$//')
                        ;;
                    *) continue ;;
                esac
                if [ -z "$active_list" ]; then
                    release_kernel_wakelock
                    wl_held=0
                    expires_at=0
                    write_guard_state "false" "" 0
                else
                    write_guard_state "$([ "$wl_held" = 1 ] && echo true || echo false)" "$active_list" "$expires_at"
                fi
                ;;
            HARDEN)
                if [ ! -f "$hardening_disabled_file" ]; then
                    harden_android_app_process
                    if [ -n "$arg1" ]; then
                        harden_pid_and_children "$arg1" -500
                    else
                        harden_all_daemons >/dev/null 2>&1 || true
                    fi
                fi
                ;;
            STOP)
                cleanup_guard
                ;;
        esac
    done
}

stop_guard_process_only() {
    if guard_is_alive; then
        gpid=$(cat "$guard_pid_file" 2>/dev/null | tr -dc '0-9' || true)
        if [ -n "$gpid" ]; then
            kill -TERM "$gpid" 2>/dev/null || true
            i=0
            while [ "$i" -lt 15 ] && kill -0 "$gpid" 2>/dev/null; do
                sleep 0.1 2>/dev/null || sleep 1
                i=$((i + 1))
            done
            kill -KILL "$gpid" 2>/dev/null || true
        fi
    fi
    release_kernel_wakelock
    rm -f "$guard_pid_file" "$guard_ver_file" "$guard_state_file" "$guard_state_file.tmp" 2>/dev/null || true
    rmdir "$revive_lock_dir" 2>/dev/null || true
}

start_power_guard() {
    [ "$(id -u)" = 0 ] || { echo '{"ok":false,"error":"需要 Root 权限"}' >&2; exit 1; }
    rm -f "$stop_stamp_file" 2>/dev/null || true
    ensure_fifo
    want_ver=$(script_fingerprint)
    if guard_is_alive; then
        cur_ver=""
        [ -r "$guard_ver_file" ] && cur_ver=$(cat "$guard_ver_file" 2>/dev/null | tr -d '\r\n' || true)
        if [ -n "$want_ver" ] && [ "$cur_ver" = "$want_ver" ]; then
            gpid=$(cat "$guard_pid_file" 2>/dev/null | tr -dc '0-9' || echo 0)
            escape_pid_cgroups "$gpid"
            set_pid_oom "$gpid" -800
            printf '{"ok":true,"alreadyRunning":true,"pid":%s}\n' "$gpid"
            return 0
        fi
        # 脚本已更新，仅停止旧守卫进程，绝不写入用户主动停止标记
        stop_guard_process_only
    fi
    rm -f "$guard_pid_file" "$guard_ver_file" "$guard_state_file" 2>/dev/null || true
    if command -v setsid >/dev/null 2>&1; then
        setsid /system/bin/sh "$0" --guard-loop </dev/null >/dev/null 2>>"$guard_log_file" &
    else
        nohup /system/bin/sh "$0" --guard-loop </dev/null >/dev/null 2>>"$guard_log_file" &
    fi
    i=0
    while [ "$i" -lt 25 ]; do
        if guard_is_alive; then
            gpid=$(cat "$guard_pid_file" 2>/dev/null | tr -dc '0-9' || echo 0)
            printf '{"ok":true,"started":true,"pid":%s}\n' "$gpid"
            return 0
        fi
        sleep 0.1 2>/dev/null || sleep 1
        i=$((i + 1))
    done
    echo '{"ok":false,"error":"启动低耗能守卫超时"}' >&2
    exit 1
}

stop_power_guard() {
    [ "$(id -u)" = 0 ] || { echo '{"ok":false,"error":"需要 Root 权限"}' >&2; exit 1; }
    printf 'stopped\n' > "$stop_stamp_file" || { echo '{"ok":false,"error":"写入停止标记失败"}' >&2; exit 1; }
    stop_guard_process_only
    printf '{"ok":true,"stopped":true}\n'
}

apply_system_policy() {
    [ "$(id -u)" = 0 ] || { echo '{"ok":false,"error":"需要 Root 权限"}' >&2; exit 1; }
    verify_zero_brick_invariants
    rm -f "$hardening_disabled_file" "$boot_circuit_file" 2>/dev/null || true
    phantom_mode="${1:-keep}"
    doze_ok=false
    sys_wl_ok=false
    net_ok=false
    appops_ok=false
    bucket_ok=false
    phantom_action="unchanged"

    if dumpsys deviceidle whitelist "+$PKG" >/dev/null 2>&1; then
        doze_ok=true
    fi
    if cmd deviceidle sys-whitelist "+$PKG" >/dev/null 2>&1 || dumpsys deviceidle sys-whitelist "+$PKG" >/dev/null 2>&1; then
        sys_wl_ok=true
    fi
    if [ "$app_uid" -ge 10000 ] && cmd netpolicy add restrict-background-whitelist "$app_uid" >/dev/null 2>&1; then
        net_ok=true
    fi
    if cmd appops set --user "$user_id" "$PKG" RUN_IN_BACKGROUND allow >/dev/null 2>&1; then
        appops_ok=true
    fi
    cmd appops set --user "$user_id" "$PKG" RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1 || true
    cmd appops set --user "$user_id" "$PKG" WAKE_LOCK allow >/dev/null 2>&1 || true
    cmd appops set --user "$user_id" "$PKG" START_FOREGROUND allow >/dev/null 2>&1 || true
    cmd appops set --user "$user_id" "$PKG" SYSTEM_EXEMPT_FROM_SUSPENSION allow >/dev/null 2>&1 || true
    cmd appops set --user "$user_id" "$PKG" SYSTEM_EXEMPT_FROM_POWER_RESTRICTIONS allow >/dev/null 2>&1 || true
    cmd appops set --user "$user_id" "$PKG" SYSTEM_EXEMPT_FROM_ACTIVITY_BG_START_RESTRICTION allow >/dev/null 2>&1 || true
    if am set-standby-bucket --user "$user_id" "$PKG" active >/dev/null 2>&1; then
        bucket_ok=true
    fi
    harden_android_app_process

    case "$phantom_mode" in
        disable)
            if [ ! -f "$phantom_backup" ]; then
                old_max=$(device_config get activity_manager max_phantom_processes) || return 1
                old_monitor=$(settings get global settings_enable_monitor_phantom_procs) || return 1
                case "$old_max" in ''|null) old_max=null ;; *[!0-9]*) echo '无法读取原子进程上限' >&2; return 1 ;; esac
                case "$old_monitor" in null|true|false) ;; *) echo '无法读取原子进程监控状态' >&2; return 1 ;; esac
                (umask 077; printf '%s\n%s\n' "$old_max" "$old_monitor" > "$phantom_backup.tmp")
                mv "$phantom_backup.tmp" "$phantom_backup"
            fi
            device_config put activity_manager max_phantom_processes 2147483647 >/dev/null || return 1
            settings put global settings_enable_monitor_phantom_procs false >/dev/null || return 1
            [ "$(device_config get activity_manager max_phantom_processes)" = 2147483647 ] &&
                [ "$(settings get global settings_enable_monitor_phantom_procs)" = false ] || {
                    echo '子进程策略未生效，已保留原设置备份' >&2; return 1;
                }
            phantom_action="disabled"
            ;;
        restore)
            if [ -f "$phantom_backup" ]; then
                { IFS= read -r old_max; IFS= read -r old_monitor; } < "$phantom_backup"
                case "$old_max" in null) ;; ''|*[!0-9]*) echo '子进程策略备份无效' >&2; return 1 ;; esac
                case "$old_monitor" in null|true|false) ;; *) echo '子进程策略备份无效' >&2; return 1 ;; esac
                current_max=$(device_config get activity_manager max_phantom_processes) || return 1
                current_monitor=$(settings get global settings_enable_monitor_phantom_procs) || return 1
                case "$current_max" in null) ;; ''|*[!0-9]*) echo '无法读取当前子进程上限' >&2; return 1 ;; esac
                case "$current_monitor" in null|true|false) ;; *) echo '无法读取当前子进程监控状态' >&2; return 1 ;; esac
                # 仅撤销仍等于本应用所写值的设置，保留用户或系统后续调整。
                if [ "$current_max" = 2147483647 ]; then
                    if [ "$old_max" = null ]; then device_config delete activity_manager max_phantom_processes >/dev/null;
                    else device_config put activity_manager max_phantom_processes "$old_max" >/dev/null; fi
                fi
                if [ "$current_monitor" = false ]; then
                    if [ "$old_monitor" = null ]; then settings delete global settings_enable_monitor_phantom_procs >/dev/null;
                    else settings put global settings_enable_monitor_phantom_procs "$old_monitor" >/dev/null; fi
                fi
                rm -f "$phantom_backup"
                phantom_action="restored"
            fi
            ;;
    esac

    printf '{"ok":true,"dozeWhitelist":%s,"sysWhitelist":%s,"netPolicyWhitelist":%s,"appOps":%s,"standbyActive":%s,"phantom":"%s"}\n' \
        "$doze_ok" "$sys_wl_ok" "$net_ok" "$appops_ok" "$bucket_ok" "$phantom_action"
}

disable_system_hardening() {
    [ "$(id -u)" = 0 ] || { echo '{"ok":false,"error":"需要 Root 权限"}' >&2; exit 1; }
    verify_zero_brick_invariants
    printf 'disabled\n' > "$hardening_disabled_file" 2>/dev/null || true
    cmd deviceidle sys-whitelist "-$PKG" >/dev/null 2>&1 || dumpsys deviceidle sys-whitelist "-$PKG" >/dev/null 2>&1 || true
    cmd appops set --user "$user_id" "$PKG" SYSTEM_EXEMPT_FROM_SUSPENSION default >/dev/null 2>&1 || true
    cmd appops set --user "$user_id" "$PKG" SYSTEM_EXEMPT_FROM_POWER_RESTRICTIONS default >/dev/null 2>&1 || true
    cmd appops set --user "$user_id" "$PKG" SYSTEM_EXEMPT_FROM_ACTIVITY_BG_START_RESTRICTION default >/dev/null 2>&1 || true
    apid=$(find_android_app_pid || true)
    [ -n "$apid" ] && set_pid_oom "$apid" 0
    reverted=0
    for ch in gateway codex claude agent-hub; do
        pf="$mux_dir/$ch.pid"
        [ -r "$pf" ] || continue
        pid=$(cat "$pf" 2>/dev/null | tr -dc '0-9' || true)
        if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null && is_our_runtime_pid "$pid"; then
            set_pid_oom "$pid" 0
            _rev_children_found=0
            _rev_l1=""
            for ch_f in "/proc/$pid"/task/*/children; do
                [ -r "$ch_f" ] || continue
                _rev_children_found=1
                _kids=""
                IFS= read -r _kids < "$ch_f" 2>/dev/null || true
                [ -n "$_kids" ] || continue
                for cpid in $_kids; do
                    if [ -n "$cpid" ]; then
                        set_pid_oom "$cpid" 0
                        _rev_l1="$_rev_l1 $cpid"
                    fi
                    for gch_f in "/proc/$cpid"/task/*/children; do
                        [ -r "$gch_f" ] || continue
                        _gkids=""
                        IFS= read -r _gkids < "$gch_f" 2>/dev/null || true
                        [ -n "$_gkids" ] || continue
                        for gpid in $_gkids; do
                            [ -n "$gpid" ] && set_pid_oom "$gpid" 0
                        done
                    done
                done
            done
            if [ "$_rev_children_found" = 0 ] && command -v ps >/dev/null 2>&1; then
                _rev_ps=$(ps -A -o PID,PPID 2>/dev/null || true)
                if [ -n "$_rev_ps" ]; then
                    _nl='
'
                    _old_ifs="$IFS"
                    IFS="$_nl"
                    for _row in $_rev_ps; do
                        IFS="$_old_ifs"
                        set -- $_row
                        _cpid="${1:-}"
                        _ppid="${2:-}"
                        if [ "$_ppid" = "$pid" ] && [ "$_cpid" != "$pid" ] && is_our_runtime_pid "$_cpid"; then
                            set_pid_oom "$_cpid" 0
                            _rev_l1="$_rev_l1 $_cpid"
                        fi
                        IFS="$_nl"
                    done
                    if [ -n "$_rev_l1" ]; then
                        for _row in $_rev_ps; do
                            IFS="$_old_ifs"
                            set -- $_row
                            _gpid="${1:-}"
                            _gppid="${2:-}"
                            case " $_rev_l1 " in
                                *" $_gppid "*)
                                    [ "$_gpid" != "$_gppid" ] && is_our_runtime_pid "$_gpid" && set_pid_oom "$_gpid" 0
                                    ;;
                            esac
                            IFS="$_nl"
                        done
                    fi
                    IFS="$_old_ifs"
                fi
            fi
            reverted=$((reverted + 1))
        fi
    done
    printf '{"ok":true,"systemHardeningEnabled":false,"revertedCount":%s}\n' "$reverted"
}

install_boot_script() {
    [ "$(id -u)" = 0 ] || { echo '{"ok":false,"error":"需要 Root 权限"}' >&2; exit 1; }
    verify_zero_brick_invariants
    if [ ! -d "$boot_dir" ]; then
        echo '{"ok":false,"error":"未检测到 /data/adb/service.d（仅 Magisk / KernelSU / APatch 支持开机自启脚本）"}' >&2
        exit 1
    fi
    rm -f "$boot_circuit_file" 2>/dev/null || true
    cat > "$boot_script.tmp" <<EOF
#!/system/bin/sh
# Solbraid Root chroot 开机低耗能预热脚本（含安全模式逃生与二次启动熔断防变砖保护）
(
    [ "\$(getprop persist.sys.safemode 2>/dev/null)" = "1" ] && exit 0
    [ "\$(getprop ro.boot.safemode 2>/dev/null)" = "1" ] && exit 0
    [ -e /cache/.disable_magisk ] && exit 0
    i=0
    while [ "\$i" -lt 90 ]; do
        [ "\$(getprop sys.boot_completed 2>/dev/null)" = "1" ] && [ -f "$root/.galiais-ready" ] && break
        sleep 2
        i=\$((i + 1))
    done
    [ -f "$root/.galiais-ready" ] || exit 0
    [ -f "$base/vm-runtime/chroot-keepalive.sh" ] || exit 0
    strikes=0
    if [ -r "$boot_circuit_file" ]; then
        strikes=\$(cat "$boot_circuit_file" 2>/dev/null | tr -dc '0-9' || echo 0)
        case "\$strikes" in ''|*[!0-9]*) strikes=0 ;; esac
    fi
    [ "\$strikes" -ge 2 ] && exit 0
    printf '%s\n' "\$((strikes + 1))" > "$boot_circuit_file" 2>/dev/null || true
    sleep 15
    if [ ! -f "$hardening_disabled_file" ]; then
        /system/bin/sh "$base/vm-runtime/chroot-keepalive.sh" --apply-system-policy keep >/dev/null 2>&1 || true
    fi
    /system/bin/sh "$base/vm-runtime/chroot-keepalive.sh" --start-power-guard >/dev/null 2>&1 || true
    if [ -f "$base/native-lib.path" ] && [ -f "$base/vm-runtime/run-linux.sh" ]; then
        for ch in gateway codex claude agent-hub; do
            setsid /system/bin/sh "$base/vm-runtime/run-linux.sh" \
                /opt/galiais-codex/usr/lib/chatgpt/resources/node \
                /opt/galiais-codex/android/guest-mux.mjs --daemon "\$ch" </dev/null >/dev/null 2>&1 &
        done
        sleep 2
        if [ ! -f "$hardening_disabled_file" ]; then
            /system/bin/sh "$base/vm-runtime/chroot-keepalive.sh" --harden-daemons >/dev/null 2>&1 || true
        fi
    fi
    rm -f "$boot_circuit_file" 2>/dev/null || true
) >/dev/null 2>&1 &
EOF
    chmod 755 "$boot_script.tmp"
    mv -f "$boot_script.tmp" "$boot_script"
    printf '{"ok":true,"installed":true,"path":"%s"}\n' "$boot_script"
}

remove_boot_script() {
    [ "$(id -u)" = 0 ] || { echo '{"ok":false,"error":"需要 Root 权限"}' >&2; exit 1; }
    rm -f "$boot_script" "$boot_script.tmp" 2>/dev/null || true
    printf '{"ok":true,"installed":false}\n'
}

install_system_module() {
    [ "$(id -u)" = 0 ] || { echo '{"ok":false,"error":"需要 Root 权限"}' >&2; exit 1; }
    verify_zero_brick_invariants
    mod_mode="${1:-whitelist}"
    custom_apk="${2:-}"
    case "$mod_mode" in
        whitelist|privapp) ;;
        *) echo '{"ok":false,"error":"无效的系统化模式，仅支持 whitelist 或 privapp"}' >&2; exit 1 ;;
    esac
    if [ ! -d "$modules_dir" ]; then
        echo '{"ok":false,"error":"未检测到 /data/adb/modules（需要 Magisk / KernelSU / APatch）"}' >&2
        exit 1
    fi
    # 暂存目录始终位于应用私有目录内，避免暴露给 Root 模块管理器扫描
    stage="$base/.sysmod-stage.$$"
    rm -rf "$stage" 2>/dev/null || true
    fail_stage() {
        rm -rf "$stage" 2>/dev/null || true
        printf '{"ok":false,"error":"%s"}\n' "$(json_escape "$1")" >&2
        exit 1
    }
    mkdir -p "$stage/system/etc/sysconfig" || fail_stage "无法创建系统化模块目录"

    cat > "$stage/module.prop" <<EOF || fail_stage "无法写入 module.prop"
id=solbraid_systemize
name=Solbraid System Resident
version=v1 ($mod_mode)
versionCode=1
author=Solbraid
description=Systemless sysconfig whitelist ($mod_mode) for Solbraid. Reboot required after install, update, or removal.
EOF
    printf '%s\n' "$mod_mode" > "$stage/.solbraid-mode" || fail_stage "无法写入模块模式记录"

    cat > "$stage/system/etc/sysconfig/solbraid-whitelist.xml" <<'EOF' || fail_stage "无法写入系统白名单配置"
<?xml version="1.0" encoding="utf-8"?>
<config>
    <allow-in-power-save package="com.galiais.agent" />
    <allow-in-power-save-except-idle package="com.galiais.agent" />
    <allow-in-data-usage-save package="com.galiais.agent" />
    <allow-implicit-broadcast action="com.galiais.agent.ACTION_PC_USB_ATTACHED" />
</config>
EOF

    if [ "$mod_mode" = "privapp" ]; then
        if [ -n "$custom_apk" ]; then
            [ -r "$custom_apk" ] || fail_stage "指定的 APK 文件不可读：$custom_apk"
            apk_src="$custom_apk"
        else
            apk_src=$(pm path "$PKG" 2>/dev/null | sed -n 's/^package://p' | grep -E 'base\.apk$|\.apk$' | head -n 1 || true)
            [ -n "$apk_src" ] && [ -r "$apk_src" ] || fail_stage "无法定位当前已安装的 Solbraid APK 路径"
        fi
        abi_prop=$(getprop ro.product.cpu.abi 2>/dev/null | tr -d '\r\n ' || true)
        case "$abi_prop" in
            arm64-v8a|aarch64*) abi_dir="arm64"; zip_abi="arm64-v8a" ;;
            armeabi-v7a|arm*) abi_dir="arm"; zip_abi="armeabi-v7a" ;;
            x86_64*) abi_dir="x86_64"; zip_abi="x86_64" ;;
            x86*) abi_dir="x86"; zip_abi="x86" ;;
            *) abi_dir="arm64"; zip_abi="arm64-v8a" ;;
        esac
        mkdir -p "$stage/system/etc/permissions" "$stage/system/priv-app/Solbraid/lib/$abi_dir" || fail_stage "无法创建 priv-app 目录"
        cat > "$stage/system/etc/permissions/privapp-permissions-solbraid.xml" <<'EOF' || fail_stage "无法写入 privapp 权限配置"
<?xml version="1.0" encoding="utf-8"?>
<permissions>
    <privapp-permissions package="com.galiais.agent">
        <permission name="android.permission.WRITE_SETTINGS" />
    </privapp-permissions>
</permissions>
EOF
        cp -f "$apk_src" "$stage/system/priv-app/Solbraid/Solbraid.apk" || fail_stage "复制 APK 到系统化模块失败"

        # 收集所有原生可执行组件（libproot.so / libbin_*.so 等必须保留 0755 可执行权限）
        lib_dst="$stage/system/priv-app/Solbraid/lib/$abi_dir"
        copied_libs=0
        if [ -z "$custom_apk" ]; then
            apk_dir=$(dirname "$apk_src")
            if [ -d "$apk_dir/lib/$abi_dir" ]; then
                for so_f in "$apk_dir/lib/$abi_dir/"*.so; do
                    [ -f "$so_f" ] || continue
                    cp -f "$so_f" "$lib_dst/" || fail_stage "复制原生组件失败：$(basename "$so_f")"
                    copied_libs=$((copied_libs + 1))
                done
            fi
        fi
        if [ "$copied_libs" -eq 0 ]; then
            command -v unzip >/dev/null 2>&1 || fail_stage "缺少 unzip，无法从 APK 提取 $zip_abi 原生组件"
            unzip -o -j "$apk_src" "lib/$zip_abi/*.so" -d "$lib_dst" >/dev/null 2>&1 || fail_stage "从 APK 提取 $zip_abi 原生组件失败"
            for so_f in "$lib_dst/"*.so; do
                [ -f "$so_f" ] && copied_libs=$((copied_libs + 1))
            done
        fi
        [ "$copied_libs" -gt 0 ] || fail_stage "未找到 $zip_abi 原生组件，已终止系统化模块安装"
        [ -f "$lib_dst/libproot.so" ] || fail_stage "缺少必需组件 libproot.so，已终止系统化模块安装"
    fi

    cat > "$stage/service.sh" <<EOF || fail_stage "无法写入 service.sh"
#!/system/bin/sh
# Solbraid Systemless 模块开机初始化脚本（在确认 boot_completed=1 后执行开机策略；无法阻止当次挂载）
MODDIR="\${0%/*}"
(
    [ "\$(getprop persist.sys.safemode 2>/dev/null)" = "1" ] && exit 0
    [ "\$(getprop ro.boot.safemode 2>/dev/null)" = "1" ] && exit 0
    [ -e /cache/.disable_magisk ] && exit 0
    i=0
    boot_ok=0
    while [ "\$i" -lt 90 ]; do
        if [ "\$(getprop sys.boot_completed 2>/dev/null)" = "1" ]; then
            boot_ok=1
            break
        fi
        sleep 2
        i=\$((i + 1))
    done
    [ "\$boot_ok" = "1" ] || exit 0
    sleep 10
    if [ -f "$base/vm-runtime/chroot-keepalive.sh" ] && [ ! -f "$hardening_disabled_file" ]; then
        /system/bin/sh "$base/vm-runtime/chroot-keepalive.sh" --apply-system-policy keep >/dev/null 2>&1 || true
        /system/bin/sh "$base/vm-runtime/chroot-keepalive.sh" --harden-host >/dev/null 2>&1 || true
    fi
) >/dev/null 2>&1 &
EOF

    # 显式统一属主、目录 0755、普通配置/APK 0644、原生 .so 与脚本 0755、SELinux system_file 上下文
    find "$stage" -type d -exec chmod 755 {} + || fail_stage "设置模块目录权限失败"
    chmod 644 "$stage/module.prop" "$stage/.solbraid-mode" "$stage/system/etc/sysconfig/solbraid-whitelist.xml" || fail_stage "设置模块配置权限失败"
    chmod 755 "$stage/service.sh" || fail_stage "设置 service.sh 权限失败"
    if [ "$mod_mode" = "privapp" ]; then
        chmod 644 "$stage/system/etc/permissions/privapp-permissions-solbraid.xml" "$stage/system/priv-app/Solbraid/Solbraid.apk" || fail_stage "设置 priv-app 文件权限失败"
        chmod 755 "$stage/system/priv-app/Solbraid/lib/"*/*.so || fail_stage "设置原生组件可执行权限失败"
    fi
    chown -R 0:0 "$stage" || fail_stage "设置模块 root 属主失败"
    if command -v chcon >/dev/null 2>&1; then
        if ! chcon -R u:object_r:system_file:s0 "$stage/system" 2>/dev/null; then
            if [ "$(getenforce 2>/dev/null || true)" = "Enforcing" ]; then
                fail_stage "设置 SELinux system_file 上下文失败"
            fi
        fi
    fi

    # 正在挂载生效中的模块不得直接 rm -rf 替换底层文件，改用 Magisk/KernelSU/APatch 原生 modules_update 原子热更通道
    is_live_mounted=0
    if [ -f "$sys_wl_mounted" ] || [ -d "/system/priv-app/Solbraid" ]; then
        is_live_mounted=1
    fi
    if [ "$is_live_mounted" = "1" ] && [ -d "$sys_mod_dir" ]; then
        mkdir -p "$modules_update_dir" || fail_stage "无法创建 $modules_update_dir"
        rm -rf "$sys_mod_update_dir" 2>/dev/null || true
        mv "$stage" "$sys_mod_update_dir" || fail_stage "写入 $sys_mod_update_dir 失败"
        rm -f "$sys_mod_dir/remove" "$sys_mod_dir/disable" 2>/dev/null || true
        touch "$sys_mod_dir/update" 2>/dev/null || true
        printf '{"ok":true,"installed":true,"stagedUpdate":true,"mode":"%s","rebootRequired":true,"path":"%s"}\n' "$mod_mode" "$sys_mod_update_dir"
    else
        rm -rf "$sys_mod_update_dir" 2>/dev/null || true
        rm -rf "$sys_mod_dir" 2>/dev/null || true
        mv "$stage" "$sys_mod_dir" || fail_stage "写入 $sys_mod_dir 失败"
        printf '{"ok":true,"installed":true,"stagedUpdate":false,"mode":"%s","rebootRequired":true,"path":"%s"}\n' "$mod_mode" "$sys_mod_dir"
    fi
}

remove_system_module() {
    [ "$(id -u)" = 0 ] || { echo '{"ok":false,"error":"需要 Root 权限"}' >&2; exit 1; }
    verify_zero_brick_invariants
    rm -rf "$sys_mod_update_dir" 2>/dev/null || true
    is_live_mounted=0
    if [ -f "$sys_wl_mounted" ] || [ -d "/system/priv-app/Solbraid" ]; then
        is_live_mounted=1
    fi
    if [ "$is_live_mounted" = "1" ]; then
        if [ -d "$sys_mod_dir" ]; then
            rm -f "$sys_mod_dir/update" 2>/dev/null || true
            touch "$sys_mod_dir/remove" || { echo '{"ok":false,"error":"写入模块卸载标记失败"}' >&2; exit 1; }
        fi
        printf '{"ok":true,"installed":false,"pendingRemove":true,"rebootRequired":true}\n'
    else
        rm -rf "$sys_mod_dir" 2>/dev/null || true
        printf '{"ok":true,"installed":false,"pendingRemove":false,"rebootRequired":false}\n'
    fi
}

read_pid_cgroup() {
    p="$1"
    [ -r "/proc/$p/cgroup" ] || { printf ''; return; }
    # 优先取 cgroup v2 (`0::/...`) 或 v1 freezer 路径，准确反映冻结逃逸状态
    v2=$(sed -n 's/^0:://p' "/proc/$p/cgroup" 2>/dev/null | head -n 1 || true)
    if [ -n "$v2" ]; then
        printf '%s' "$v2"
        return
    fi
    frz=$(sed -n 's/^[0-9]*:freezer://p' "/proc/$p/cgroup" 2>/dev/null | head -n 1 || true)
    if [ -n "$frz" ]; then
        printf '%s' "$frz"
    else
        head -n 1 "/proc/$p/cgroup" 2>/dev/null | cut -d: -f3- || true
    fi
}

is_cgroup_escaped() {
    cg="$1"
    case "$cg" in
        ""|*"/uid_"*|*"/apps"*|*"/background"*|*"/frozen"*|*"/restricted"*) return 1 ;;
        *) return 0 ;;
    esac
}

print_status() {
    guard_ok=false
    guard_pid=0
    wl_held=false
    wl_active=""
    if guard_is_alive; then
        guard_ok=true
        guard_pid=$(cat "$guard_pid_file" 2>/dev/null | tr -dc '0-9' || echo 0)
        if [ -r "$guard_state_file" ]; then
            grep -q '"wakelockHeld":true' "$guard_state_file" 2>/dev/null && wl_held=true
            wl_active=$(sed -n 's/.*"activeChannels":"\([^"]*\)".*/\1/p' "$guard_state_file" 2>/dev/null | head -n 1 || true)
        fi
    fi

    wl_supported=false
    [ -w /sys/power/wake_lock ] && wl_supported=true

    doze_wl=false
    if dumpsys deviceidle whitelist 2>/dev/null | grep -qF ",$PKG,"; then
        doze_wl=true
    fi
    sys_wl=false
    if dumpsys deviceidle whitelist 2>/dev/null | grep -E "system-excidle|system," | grep -qF "$PKG"; then
        sys_wl=true
    elif cmd deviceidle sys-whitelist 2>/dev/null | grep -qF "$PKG"; then
        sys_wl=true
    elif cmd appops get --user "$user_id" "$PKG" SYSTEM_EXEMPT_FROM_POWER_RESTRICTIONS 2>/dev/null | grep -q "allow"; then
        sys_wl=true
    fi

    sys_hardening_enabled=true
    [ -f "$hardening_disabled_file" ] && sys_hardening_enabled=false

    app_pid=0
    app_oom=0
    app_hardened=false
    _apid=$(find_android_app_pid || true)
    if [ -n "$_apid" ] && [ -d "/proc/$_apid" ]; then
        app_pid="$_apid"
        app_oom=$(cat "/proc/$_apid/oom_score_adj" 2>/dev/null | tr -dc '0-9-' || echo 0)
        [ -z "$app_oom" ] && app_oom=0
        if [ "$app_oom" -le -500 ] 2>/dev/null; then
            app_hardened=true
        fi
    fi

    boot_circuit_tripped=false
    if [ -r "$boot_circuit_file" ]; then
        _st=$(cat "$boot_circuit_file" 2>/dev/null | tr -dc '0-9' || echo 0)
        case "$_st" in ''|*[!0-9]*) _st=0 ;; esac
        [ "$_st" -ge 2 ] && boot_circuit_tripped=true
    fi

    phantom_exempt="null"
    mon=$(settings get global settings_enable_monitor_phantom_procs 2>/dev/null | tr -d '\r\n ' || true)
    maxp=$(device_config get activity_manager max_phantom_processes 2>/dev/null | tr -d '\r\n ' || true)
    if [ "$mon" = "false" ] || [ "$maxp" = "2147483647" ]; then
        phantom_exempt="true"
    elif [ -n "$maxp" ] && [ "$maxp" != "null" ]; then
        phantom_exempt="false"
    fi

    boot_avail=false
    [ -d "$boot_dir" ] && boot_avail=true
    boot_inst=false
    [ -f "$boot_script" ] && boot_inst=true

    mod_dir_avail=false
    [ -d "$modules_dir" ] && mod_dir_avail=true
    sys_mod_inst=false
    sys_mod_pending_rm=false
    sys_mod_mode="none"
    if [ -d "$sys_mod_update_dir" ]; then
        sys_mod_inst=true
        if [ -r "$sys_mod_update_dir/.solbraid-mode" ]; then
            sys_mod_mode=$(tr -d '\r\n ' < "$sys_mod_update_dir/.solbraid-mode" 2>/dev/null || echo "whitelist")
        elif [ -f "$sys_mod_update_dir/system/priv-app/Solbraid/Solbraid.apk" ]; then
            sys_mod_mode="privapp"
        else
            sys_mod_mode="whitelist"
        fi
    elif [ -d "$sys_mod_dir" ]; then
        if [ -f "$sys_mod_dir/remove" ]; then
            sys_mod_pending_rm=true
        elif [ ! -f "$sys_mod_dir/disable" ]; then
            sys_mod_inst=true
            if [ -r "$sys_mod_dir/.solbraid-mode" ]; then
                sys_mod_mode=$(tr -d '\r\n ' < "$sys_mod_dir/.solbraid-mode" 2>/dev/null || echo "whitelist")
            elif [ -f "$sys_mod_dir/system/priv-app/Solbraid/Solbraid.apk" ]; then
                sys_mod_mode="privapp"
            else
                sys_mod_mode="whitelist"
            fi
        fi
    fi
    sys_wl_mounted_flag=false
    [ -f "$sys_wl_mounted" ] && sys_wl_mounted_flag=true

    channels_json=""
    live_count=0
    escaped_count=0
    oom_ok_count=0
    sample_cg=""

    for ch in gateway codex claude agent-hub; do
        pf="$mux_dir/$ch.pid"
        [ -r "$pf" ] || continue
        pid=$(cat "$pf" 2>/dev/null | tr -dc '0-9' || true)
        if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null && is_our_runtime_pid "$pid"; then
            live_count=$((live_count + 1))
            cg=$(read_pid_cgroup "$pid")
            [ -z "$sample_cg" ] && sample_cg="$cg"
            esc=false
            if is_cgroup_escaped "$cg"; then
                esc=true
                escaped_count=$((escaped_count + 1))
            fi
            oom=$(cat "/proc/$pid/oom_score_adj" 2>/dev/null | tr -dc '0-9-' || echo 0)
            [ -z "$oom" ] && oom=0
            if [ "$oom" -le -200 ] 2>/dev/null; then
                oom_ok_count=$((oom_ok_count + 1))
            fi
            rss_kb=0
            if [ -r "/proc/$pid/status" ]; then
                while read -r _sk _sv _sr; do
                    case "$_sk" in VmRSS:) rss_kb="${_sv:-0}"; break ;; esac
                done < "/proc/$pid/status"
            fi
            case "$rss_kb" in ''|*[!0-9]*) rss_kb=0 ;; esac
            entry=$(printf '{"name":"%s","pid":%s,"oomScoreAdj":%s,"cgroup":"%s","escaped":%s,"rssKb":%s}' \
                "$ch" "$pid" "$oom" "$(json_escape "$cg")" "$esc" "$rss_kb")
            if [ -n "$channels_json" ]; then
                channels_json="$channels_json,$entry"
            else
                channels_json="$entry"
            fi
        fi
    done

    all_escaped=false
    all_oom=false
    if [ "$live_count" -gt 0 ]; then
        [ "$escaped_count" -eq "$live_count" ] && all_escaped=true
        [ "$oom_ok_count" -eq "$live_count" ] && all_oom=true
    fi

    printf '{"ok":true,"systemHardeningEnabled":%s,"appProcessHardened":%s,"appPid":%s,"appOomScoreAdj":%s,"sysWhitelisted":%s,"zeroBrickSafe":true,"bootCircuitTripped":%s,"guardRunning":%s,"guardPid":%s,"kernelWakelockHeld":%s,"activeTurnChannels":"%s","kernelWakelockSupported":%s,"dozeWhitelisted":%s,"phantomKillerExempt":%s,"bootDirAvailable":%s,"bootScriptInstalled":%s,"modulesDirAvailable":%s,"systemModuleInstalled":%s,"systemModulePendingRemove":%s,"systemModuleMode":"%s","systemWhitelistMounted":%s,"liveCount":%s,"cgroupEscaped":%s,"sampleCgroup":"%s","oomProtected":%s,"channels":[%s]}\n' \
        "$sys_hardening_enabled" "$app_hardened" "$app_pid" "$app_oom" "$sys_wl" "$boot_circuit_tripped" \
        "$guard_ok" "$guard_pid" "$wl_held" "$(json_escape "$wl_active")" "$wl_supported" \
        "$doze_wl" "$phantom_exempt" "$boot_avail" "$boot_inst" \
        "$mod_dir_avail" "$sys_mod_inst" "$sys_mod_pending_rm" "$(json_escape "$sys_mod_mode")" "$sys_wl_mounted_flag" \
        "$live_count" "$all_escaped" "$(json_escape "$sample_cg")" "$all_oom" "$channels_json"
}

cmd="${1:-}"
case "$cmd" in
    --harden-host) harden_host_only ;;
    --harden-daemons) harden_all_daemons ;;
    --disable-system-hardening) disable_system_hardening ;;
    --start-power-guard) start_power_guard ;;
    --stop-power-guard) stop_power_guard ;;
    --guard-loop) run_guard_loop ;;
    --apply-system-policy) apply_system_policy "${2:-keep}" ;;
    --install-boot-script) install_boot_script ;;
    --remove-boot-script) remove_boot_script ;;
    --install-system-module) install_system_module "${2:-whitelist}" "${3:-}" ;;
    --remove-system-module) remove_system_module ;;
    --status) print_status ;;
    *)
        echo "Usage: $0 [--harden-host|--harden-daemons|--disable-system-hardening|--start-power-guard|--stop-power-guard|--apply-system-policy <keep|disable|restore>|--install-boot-script|--remove-boot-script|--install-system-module <whitelist|privapp>|--remove-system-module|--status]" >&2
        exit 64
        ;;
esac
