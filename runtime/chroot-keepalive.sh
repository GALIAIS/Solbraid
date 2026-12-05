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
guard_state_file="$base/chroot-guard.state"
guard_log_file="$base/chroot-guard.log"
phantom_backup="$base/phantom-policy.backup"
boot_dir="/data/adb/service.d"
boot_script="$boot_dir/99-solbraid-chroot.sh"
wlock_name="solbraid_chroot_turn"

app_uid=$(stat -c %u "$base" 2>/dev/null || echo 0)
user_id=$((app_uid / 100000))

json_escape() {
    printf '%s' "$1" | tr '\r\n\t' '   ' | sed 's/\\/\\\\/g; s/"/\\"/g'
}

# 将指定 PID 迁出 Android 应用 cgroup 树（同时兼容 cgroup v2 统一层级与 cgroup v1 多控制器）
escape_pid_cgroups() {
    target_pid="$1"
    [ -n "$target_pid" ] && [ -d "/proc/$target_pid" ] || return 0
    # 1. Cgroup v2 unified hierarchy（优先根组或非冻结 system 组；写入失败时继续尝试下一候选）
    for cg in /sys/fs/cgroup/cgroup.procs /sys/fs/cgroup/system/cgroup.procs; do
        if [ -w "$cg" ]; then
            if printf '%s\n' "$target_pid" > "$cg" 2>/dev/null; then
                break
            fi
        fi
    done
    # 2. Cgroup v1 常见控制器（防 freezer 冻结、cpuctl 限流、memcg 连坐、stune/blkio 降权）
    for cg in \
        /dev/freezer/cgroup.procs \
        /sys/fs/cgroup/freezer/cgroup.procs \
        /dev/cpuctl/cgroup.procs \
        /dev/cpuctl/top-app/cgroup.procs \
        /dev/cpuset/cgroup.procs \
        /dev/memcg/cgroup.procs \
        /sys/fs/cgroup/memory/cgroup.procs \
        /dev/stune/cgroup.procs \
        /dev/blkio/cgroup.procs; do
        if [ -w "$cg" ]; then
            printf '%s\n' "$target_pid" > "$cg" 2>/dev/null || true
        fi
    done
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
        *guest-mux.mjs*|*claude-host.mjs*|*provider-gateway.mjs*|*agent-hub.mjs*|*/chatgpt/resources/codex*|*/chatgpt/resources/node*|*chroot-keepalive.sh*|*libbin_codex*|*libbin_claude*|*libbin_node*)
            return 0
            ;;
        *)
            return 1
            ;;
    esac
}

harden_pid_and_children() {
    root_pid="$1"
    score="${2:--500}"
    is_our_runtime_pid "$root_pid" || return 0
    escape_pid_cgroups "$root_pid"
    set_pid_oom "$root_pid" "$score"
    # 同时加固直接子进程（gateway / codex / claude / agent-hub 实际工作进程）：优先读 /proc/<pid>/task/*/children，回退纯 shell 零 fork 解析
    children_found=0
    for ch_f in "/proc/$root_pid"/task/*/children; do
        [ -r "$ch_f" ] || continue
        children_found=1
        _kids=""
        IFS= read -r _kids < "$ch_f" 2>/dev/null || continue
        for cpid in $_kids; do
            if [ -n "$cpid" ] && [ "$cpid" != "$root_pid" ] && is_our_runtime_pid "$cpid"; then
                escape_pid_cgroups "$cpid"
                set_pid_oom "$cpid" "$score"
            fi
        done
    done
    if [ "$children_found" = 0 ]; then
        for stat_f in /proc/[0-9]*/stat; do
            [ -r "$stat_f" ] || continue
            cpid=${stat_f#/proc/}
            cpid=${cpid%/stat}
            [ "$cpid" != "$root_pid" ] || continue
            _line=""
            IFS= read -r _line < "$stat_f" 2>/dev/null || continue
            _rest=${_line##*) }
            set -- $_rest
            ppid="${2:-}"
            if [ "$ppid" = "$root_pid" ] && is_our_runtime_pid "$cpid"; then
                escape_pid_cgroups "$cpid"
                set_pid_oom "$cpid" "$score"
            fi
        done
    fi
}

harden_all_daemons() {
    [ "$(id -u)" = 0 ] || { echo '{"ok":false,"error":"需要 Root 权限"}' >&2; exit 1; }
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
    # 顺带加固正在运行的 guard 自身
    if [ -r "$guard_pid_file" ]; then
        gpid=$(cat "$guard_pid_file" 2>/dev/null | tr -dc '0-9' || true)
        if [ -n "$gpid" ] && kill -0 "$gpid" 2>/dev/null; then
            escape_pid_cgroups "$gpid"
            set_pid_oom "$gpid" -800
        fi
    fi
    printf '{"ok":true,"hardenedCount":%s}\n' "$hardened"
}

acquire_kernel_wakelock() {
    [ -w /sys/power/wake_lock ] || return 1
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
                if [ "$wl_held" != 1 ]; then
                    if acquire_kernel_wakelock; then
                        wl_held=1
                    fi
                fi
                # 顺带加固该通道，确保任务期间绝不落入后台限流或被冻结
                pf="$mux_dir/$arg1.pid"
                if [ -r "$pf" ]; then
                    cpid=$(cat "$pf" 2>/dev/null | tr -dc '0-9' || true)
                    [ -n "$cpid" ] && harden_pid_and_children "$cpid" -500
                fi
                write_guard_state "$([ "$wl_held" = 1 ] && echo true || echo false)" "$active_list" "$expires_at"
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
                if [ -n "$arg1" ]; then
                    harden_pid_and_children "$arg1" -500
                else
                    harden_all_daemons >/dev/null 2>&1 || true
                fi
                ;;
            STOP)
                cleanup_guard
                ;;
        esac
    done
}

start_power_guard() {
    [ "$(id -u)" = 0 ] || { echo '{"ok":false,"error":"需要 Root 权限"}' >&2; exit 1; }
    ensure_fifo
    if guard_is_alive; then
        gpid=$(cat "$guard_pid_file" 2>/dev/null | tr -dc '0-9' || echo 0)
        escape_pid_cgroups "$gpid"
        set_pid_oom "$gpid" -800
        printf '{"ok":true,"alreadyRunning":true,"pid":%s}\n' "$gpid"
        return 0
    fi
    rm -f "$guard_pid_file" "$guard_state_file" 2>/dev/null || true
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
    rm -f "$guard_pid_file" "$guard_state_file" "$guard_state_file.tmp" 2>/dev/null || true
    printf '{"ok":true,"stopped":true}\n'
}

apply_system_policy() {
    [ "$(id -u)" = 0 ] || { echo '{"ok":false,"error":"需要 Root 权限"}' >&2; exit 1; }
    phantom_mode="${1:-keep}"
    doze_ok=false
    net_ok=false
    appops_ok=false
    bucket_ok=false
    phantom_action="unchanged"

    if dumpsys deviceidle whitelist "+$PKG" >/dev/null 2>&1; then
        doze_ok=true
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
    if am set-standby-bucket --user "$user_id" "$PKG" active >/dev/null 2>&1; then
        bucket_ok=true
    fi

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

    printf '{"ok":true,"dozeWhitelist":%s,"netPolicyWhitelist":%s,"appOps":%s,"standbyActive":%s,"phantom":"%s"}\n' \
        "$doze_ok" "$net_ok" "$appops_ok" "$bucket_ok" "$phantom_action"
}

install_boot_script() {
    [ "$(id -u)" = 0 ] || { echo '{"ok":false,"error":"需要 Root 权限"}' >&2; exit 1; }
    if [ ! -d "$boot_dir" ]; then
        echo '{"ok":false,"error":"未检测到 /data/adb/service.d（仅 Magisk / KernelSU / APatch 支持开机自启脚本）"}' >&2
        exit 1
    fi
    cat > "$boot_script.tmp" <<EOF
#!/system/bin/sh
# Solbraid Root chroot 开机低耗能预热脚本（由应用设置管理，可在应用内一键卸载）
(
    i=0
    while [ "\$i" -lt 90 ]; do
        [ "\$(getprop sys.boot_completed 2>/dev/null)" = "1" ] && [ -f "$root/.galiais-ready" ] && break
        sleep 2
        i=\$((i + 1))
    done
    [ -f "$root/.galiais-ready" ] || exit 0
    [ -f "$base/vm-runtime/chroot-keepalive.sh" ] || exit 0
    /system/bin/sh "$base/vm-runtime/chroot-keepalive.sh" --apply-system-policy keep >/dev/null 2>&1 || true
    /system/bin/sh "$base/vm-runtime/chroot-keepalive.sh" --start-power-guard >/dev/null 2>&1 || true
    # 静默预热核心通道（空闲零 WakeLock，随时秒连）
    if [ -f "$base/native-lib.path" ] && [ -f "$base/vm-runtime/run-linux.sh" ]; then
        for ch in gateway codex claude agent-hub; do
            setsid /system/bin/sh "$base/vm-runtime/run-linux.sh" \
                /opt/galiais-codex/usr/lib/chatgpt/resources/node \
                /opt/galiais-codex/android/guest-mux.mjs --daemon "\$ch" </dev/null >/dev/null 2>&1 &
        done
        sleep 2
        /system/bin/sh "$base/vm-runtime/chroot-keepalive.sh" --harden-daemons >/dev/null 2>&1 || true
    fi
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

read_pid_cgroup() {
    p="$1"
    [ -r "/proc/$p/cgroup" ] || { printf ''; return; }
    # 取 cgroup v2 (`0::/...`) 或首个非空控制器路径
    v2=$(sed -n 's/^0:://p' "/proc/$p/cgroup" 2>/dev/null | head -n 1 || true)
    if [ -n "$v2" ]; then
        printf '%s' "$v2"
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

    printf '{"ok":true,"guardRunning":%s,"guardPid":%s,"kernelWakelockHeld":%s,"activeTurnChannels":"%s","kernelWakelockSupported":%s,"dozeWhitelisted":%s,"phantomKillerExempt":%s,"bootDirAvailable":%s,"bootScriptInstalled":%s,"liveCount":%s,"cgroupEscaped":%s,"sampleCgroup":"%s","oomProtected":%s,"channels":[%s]}\n' \
        "$guard_ok" "$guard_pid" "$wl_held" "$(json_escape "$wl_active")" "$wl_supported" \
        "$doze_wl" "$phantom_exempt" "$boot_avail" "$boot_inst" "$live_count" \
        "$all_escaped" "$(json_escape "$sample_cg")" "$all_oom" "$channels_json"
}

cmd="${1:-}"
case "$cmd" in
    --harden-daemons) harden_all_daemons ;;
    --start-power-guard) start_power_guard ;;
    --stop-power-guard) stop_power_guard ;;
    --guard-loop) run_guard_loop ;;
    --apply-system-policy) apply_system_policy "${2:-keep}" ;;
    --install-boot-script) install_boot_script ;;
    --remove-boot-script) remove_boot_script ;;
    --status) print_status ;;
    *)
        echo "Usage: $0 [--harden-daemons|--start-power-guard|--stop-power-guard|--apply-system-policy <keep|disable|restore>|--install-boot-script|--remove-boot-script|--status]" >&2
        exit 64
        ;;
esac
