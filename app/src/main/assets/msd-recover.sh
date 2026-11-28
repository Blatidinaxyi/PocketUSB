#!/system/bin/sh
# PocketUSB: starts the existing, sandboxed MSD daemon. No SELinux bypass.
# --repair-policy is explicit opt-in, not used at boot or by status polling.
set -u
PATH=/system/bin:/system/xbin:/vendor/bin:$PATH
export PATH
MOD=/data/adb/modules/com.chiller3.msd
LOGDIR=/data/adb/pocketusb-msd
MODE=${1:---start-only}
case "$MODE" in --start-only|--repair-policy) ;; *) echo 'Unknown recovery mode'; exit 2;; esac
[ "$(id -u)" = 0 ] || { echo 'ROOT required'; exit 1; }
[ -d "$MOD" ] && [ ! -e "$MOD/disable" ] && [ ! -e "$MOD/remove" ] || { echo 'MSD not installed or disabled'; exit 1; }
ABI=$(getprop ro.product.cpu.abi)
case "$ABI" in arm64-v8a|armeabi-v7a|x86_64) ;; *) echo 'Unsupported ABI'; exit 1;; esac
BIN="$MOD/msd-tool.$ABI"
[ -x "$BIN" ] || { echo 'MSD binary unavailable'; exit 1; }
[ "$(getenforce)" = Enforcing ] || { echo 'SELinux must remain Enforcing'; exit 1; }
[ -d /config/usb_gadget/g1/configs/b.1 ] || { echo 'USB ConfigFS unavailable'; exit 1; }
# Root-only logs and serialization; no shared storage scripts executed as root.
umask 077
[ ! -L "$LOGDIR" ] || exit 1
mkdir -p "$LOGDIR" || exit 1
[ -d "$LOGDIR" ] || exit 1
chmod 700 "$LOGDIR" || exit 1
if ! mkdir "$LOGDIR/lock" 2>/dev/null; then echo 'Recovery already running or stale lock'; exit 1; fi
trap 'rmdir "$LOGDIR/lock" 2>/dev/null || true' EXIT
trap 'exit 1' INT TERM HUP
if "$BIN" client get-functions; then echo 'MSD already running'; exit 0; fi
# Never restart or kill a daemon that owns a socket, even if it is unresponsive.
[ -r /proc/net/unix ] || { echo 'Cannot inspect USB socket state'; exit 1; }
if grep -q ' @msdd$' /proc/net/unix; then echo 'MSD socket exists but does not respond; no changes made'; exit 1; fi
start_daemon() {
    : > "$LOGDIR/daemon.log" || return 1
    (trap '' HUP; exec /system/bin/runcon u:r:msd_daemon:s0 "$BIN" daemon --log-target stderr --log-level debug) </dev/null >"$LOGDIR/daemon.log" 2>&1 &
    PID=$!
    i=0
    while [ "$i" -lt 6 ]; do
        sleep 1
        if "$BIN" client get-functions >"$LOGDIR/query.log" 2>&1; then
            cat "$LOGDIR/query.log"
            echo 'MSD ready'; return 0
        fi
        kill -0 "$PID" 2>/dev/null || break
        i=$((i+1))
    done
    cat "$LOGDIR/daemon.log" "$LOGDIR/query.log" 2>/dev/null
    # Do not signal a running daemon; it may already be serving another client.
    return 1
}
if start_daemon; then exit 0; fi
[ "$MODE" = --repair-policy ] || { echo 'Daemon start failed; use explicit repair in PocketUSB'; exit 1; }
# Reapply upstream's exact policy only on the missing/invalid-domain failure.
if ! grep -qi 'Invalid argument' "$LOGDIR/daemon.log" || ! grep -q 'msd_daemon' "$LOGDIR/daemon.log"; then
    echo 'Not a missing SELinux context; policy not changed'; exit 1
fi
if grep -q ' @msdd$' /proc/net/unix || kill -0 "$PID" 2>/dev/null; then echo 'Daemon may be running; policy not changed'; exit 1; fi
# Preserve current policy for debugging. Do not silently restore or overwrite it.
cp /sys/fs/selinux/policy "$LOGDIR/policy.before" || exit 1
# The original MSD post-fs-data.sh invokes this same command.
if ! "$BIN" sepatch -ST >"$LOGDIR/policy.log" 2>&1; then
    cat "$LOGDIR/policy.log"; echo 'MSD policy patch failed'; exit 1
fi
cat "$LOGDIR/policy.log"
[ "$(getenforce)" = Enforcing ] || { echo 'Unexpected SELinux state; stopping'; exit 1; }
start_daemon
