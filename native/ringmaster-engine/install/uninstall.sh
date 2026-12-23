#!/bin/sh
# RingMASTER Engine uninstaller. POSIX sh; run as root.
#
#   sh /usr/local/lib/ringmaster-engine/uninstall.sh [--yes]
#
# It says what it will remove, asks (unless --yes), stops and removes the service, the program, /etc/ringmaster-engine
# and the account the installer made, then checks that none of it is left. It also removes an install that never
# finished. The record of what was made and this file go last, so a removal that stops part-way can be run again.
set -eu
PATH=${PATH:-/usr/bin:/bin}:/usr/local/sbin:/usr/sbin:/sbin

NAME=ringmaster-engine
LIB=/usr/local/lib/$NAME
CONF=/etc/$NAME
STATE=$CONF/installed
UNIT=/etc/systemd/system/$NAME.service
OPENRC=/etc/init.d/$NAME
LOG=/var/log/$NAME.log

say() { printf '%s\n' "$*"; }
have() { command -v "$1" >/dev/null 2>&1; }

yes=0
while [ $# -gt 0 ]; do
    case "$1" in
        --yes) yes=1 ;;
        *) say "Unknown option: $1" >&2; exit 2 ;;
    esac
    shift
done
[ "$(id -u)" = 0 ] || { say "Run this as root (for example with sudo)." >&2; exit 1; }

# The installer takes the same lock.
mkdir -p /run
if have flock; then
    exec 9> /run/ringmaster-engine.lock
    flock -n 9 || { say "Not removed: an install or removal of the Engine is running." >&2; exit 1; }
else
    mkdir /run/ringmaster-engine.lock.d 2>/dev/null || {
        say "Not removed: an install or removal of the Engine is running. If none is, delete /run/ringmaster-engine.lock.d and try again." >&2
        exit 1
    }
    trap 'rmdir /run/ringmaster-engine.lock.d' EXIT
    trap 'exit 130' HUP INT TERM
fi

made_user=0; made_group=0
if [ -f "$STATE" ]; then
    if grep -q '^made_user=1' "$STATE"; then made_user=1; fi
    if grep -q '^made_group=1' "$STATE"; then made_group=1; fi
fi
# The only places the installer writes.
paths="$UNIT $UNIT.new $UNIT.d $OPENRC $OPENRC.new $LOG $CONF $LIB"

in_file() { grep -q "^$NAME:" "$1"; }

# Processes of this system that run the installed program. A node also sees its containers' processes, and those can
# have the same path: only the same process namespace counts.
own_pids() {
    here_ns=$(readlink /proc/$$/ns/pid 2>/dev/null || true)
    for d in /proc/[0-9]*; do
        case "$(readlink "$d/exe" 2>/dev/null || true)" in "$LIB/$NAME" | "$LIB/$NAME (deleted)") ;; *) continue ;; esac
        [ "$(readlink "$d/ns/pid" 2>/dev/null || true)" = "$here_ns" ] || continue
        printf '%s\n' "${d#/proc/}"
    done
}

say "This removes the RingMASTER Engine:"
say "  - stops and removes its service"
for p in $paths; do if [ -e "$p" ]; then say "  - deletes $p"; fi; done
if [ "$made_user" = 1 ]; then say "  - deletes the account $NAME"; fi
if [ "$made_group" = 1 ]; then say "  - deletes the group $NAME"; fi
say "RingMASTER then shows this guest as not paired."
if [ "$yes" != 1 ]; then
    if [ -t 0 ]; then
        printf 'Continue? [y/N] '
        read -r answer || answer=
        case "$answer" in y | Y | yes | YES) ;; *) say "Nothing was changed."; exit 0 ;; esac
    else
        say "Add --yes to remove it without a question." >&2
        exit 1
    fi
fi

if have systemctl && [ -d /run/systemd/system ]; then
    # While the system is still starting, systemctl could wait for ever.
    bounded() { if have timeout; then timeout 30 "$@"; else "$@"; fi; }
    bounded systemctl disable --now "$NAME" >/dev/null 2>&1 || true
    bounded systemctl stop "$NAME" >/dev/null 2>&1 || true
fi
if have rc-service; then
    rc-service "$NAME" stop >/dev/null 2>&1 9>&- || true
    rc-update del "$NAME" default >/dev/null 2>&1 || true
fi
# A copy started by hand (a system without a service manager).
i=0
while [ $i -lt 10 ]; do
    pids=$(own_pids)
    [ -n "$pids" ] || break
    signal=TERM; [ $i -lt 5 ] || signal=KILL
    for pid in $pids; do kill -s $signal "$pid" 2>/dev/null || true; done
    sleep 1
    i=$((i + 1))
done

rm -rf "$UNIT" "$UNIT.new" "$UNIT.d" "$OPENRC" "$OPENRC.new" "$LOG" || true
if have systemctl && [ -d /run/systemd/system ]; then
    systemctl daemon-reload 2>/dev/null || true
    systemctl reset-failed "$NAME" >/dev/null 2>&1 || true
fi
# The key, token and saved copies go now, whatever happens next; the record stays until the account is gone.
for p in "$CONF"/* "$CONF"/.[!.]*; do
    if [ "$p" != "$STATE" ]; then rm -rf "$p" || true; fi
done
if [ "$made_user" = 1 ] && in_file /etc/passwd; then
    if have userdel; then userdel "$NAME" || true; else deluser "$NAME" || true; fi
fi
if [ "$made_group" = 1 ] && in_file /etc/group; then
    if have groupdel; then groupdel "$NAME" || true; else delgroup "$NAME" || true; fi
fi

left=
if [ "$made_user" = 1 ] && in_file /etc/passwd; then left="$left account:$NAME"; fi
if [ "$made_group" = 1 ] && in_file /etc/group; then left="$left group:$NAME"; fi
if [ -n "$(own_pids)" ]; then left="$left process:$NAME"; fi
if [ -z "$left" ]; then
    rm -rf "$CONF" || true
    [ -e "$CONF" ] || rm -rf "$LIB" || true
fi
for p in $paths; do
    # Kept on purpose for the next try, so not part of what went wrong.
    if [ -n "$left" ]; then case "$p" in "$CONF" | "$LIB") continue ;; esac; fi
    if [ -e "$p" ]; then left="$left $p"; fi
done
if [ -n "$left" ]; then
    if [ -f "$LIB/uninstall.sh" ]; then say "To try again: sh $LIB/uninstall.sh"; fi
    say "Not everything could be removed:$left"
    exit 1
fi
say "The RingMASTER Engine is removed. Nothing of it is left."
say "RINGMASTER-ENGINE-REMOVED"
