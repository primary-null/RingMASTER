#!/bin/sh
# RingMASTER Engine installer. POSIX sh; run as root inside the guest or on the node.
#
#   sh install.sh [--yes] [--sha256 HEX] [--port N] [--allow lan|any|NET,NET] [--listen all|loopback] [--new-token]
#
# It says what it will do, asks (unless --yes), checks the program's SHA-256, then installs:
#   /usr/local/lib/ringmaster-engine/   the program, this installer and the uninstaller
#   /etc/ringmaster-engine/             settings, certificate, key, token hash, the list of what was made
#   a service (systemd or OpenRC) that runs it as the account ringmaster-engine
# Run again with a newer bundle to upgrade: the settings, key, certificate and token are kept, so the pairing stays.
# The program is taken from beside this file: ringmaster-engine-x86_64 or ringmaster-engine-aarch64.
# --sha256 is the hash the app gave you; without it the SHA256SUMS file beside the program is used.
#
# The installed copy changes the token or a setting later, without a bundle:
#   sh /usr/local/lib/ringmaster-engine/install.sh --new-token
#
# How it recovers. Settings are checked before anything changes. A change to a working Engine first saves the old files
# in $TXN; the directory appears complete (by rename) and goes only when the new service is ready. A failure puts the
# old files back, and a run that finds $TXN left by a killed one does the same before anything else. A first install has
# nothing to go back to: it is recorded as phase=installing until it is ready, and the next run starts it again.
# No token is printed unless everything worked.
set -eu
umask 022
PATH=${PATH:-/usr/bin:/bin}:/usr/local/sbin:/usr/sbin:/sbin

NAME=ringmaster-engine
LIB=/usr/local/lib/$NAME
CONF=/etc/$NAME
STATE=$CONF/installed
TXN=$CONF/transaction
UNIT=/etc/systemd/system/$NAME.service
RELAXED=$UNIT.d/container.conf
OPENRC=/etc/init.d/$NAME
RUNLEVEL=/etc/runlevels/default/$NAME
LOG=/var/log/$NAME.log
STAGED=$LIB/.staged
# What a change can touch, as name:path. The installer is last in and first out: while it is in $LIB, so is a program
# that can check readiness.
TXN_FILES="installer:$LIB/install.sh program:$LIB/$NAME uninstaller:$LIB/uninstall.sh conf:$CONF/engine.conf
    token:$CONF/token.sha256 state:$STATE unit:$UNIT relaxed:$RELAXED openrc:$OPENRC"

say() { printf '%s\n' "$*"; }
note() { printf '%s\n' "$*" >&2; }
have() { command -v "$1" >/dev/null 2>&1; }

reason=; step="check this system"; mode=none; work=; lock_dir=; owns_lock=0; was=
die() { reason=$*; exit 1; }

yes=0; want=; port=; allow=; listen=; new_token=0
while [ $# -gt 0 ]; do
    case "$1" in
        --sha256 | --port | --allow | --listen)
            [ $# -ge 2 ] && [ -n "$2" ] || { note "$1 needs a value."; exit 2; } ;;
    esac
    case "$1" in
        --yes) yes=1 ;;
        --sha256) want=$2; shift ;;
        --port) port=$2; shift ;;
        --allow) allow=$2; shift ;;
        --listen) listen=$2; shift ;;
        --new-token) new_token=1 ;;
        *) note "Unknown option: $1"; exit 2 ;;
    esac
    shift
done

# --- The service manager -------------------------------------------------------------------------------------------

if [ -d /run/systemd/system ] && have systemctl; then init=systemd
elif have openrc-run; then init=openrc
else init=none
fi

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

# The Engine process the service manager started; a copy started by hand is not it.
svc_pid() {
    case "$init" in
    systemd)
        p=$(systemctl show -p MainPID "$NAME" 2>/dev/null | sed -n 's/^MainPID=//p')
        case "$p" in '' | 0 | *[!0-9]*) return 1 ;; esac
        printf '%s\n' "$p"
        ;;
    openrc)
        for p in $(own_pids); do
            parent=$(sed -n 's/^PPid:[[:space:]]*//p' "/proc/$p/status" 2>/dev/null || true)
            case "$(cat "/proc/$parent/comm" 2>/dev/null || true)" in supervise-daemo*) printf '%s\n' "$p"; return 0 ;; esac
        done
        return 1
        ;;
    *) return 1 ;;
    esac
}

svc_running() {
    case "$init" in
        systemd) case "$(systemctl is-active "$NAME" 2>/dev/null || true)" in active | activating | reloading) ;; *) return 1 ;; esac ;;
        openrc) rc-service "$NAME" status >/dev/null 2>&1 9>&- ;;
        *) return 1 ;;
    esac
}

svc_enabled() {
    case "$init" in
        systemd) systemctl is-enabled "$NAME" >/dev/null 2>&1 ;;
        openrc) [ -e "$RUNLEVEL" ] ;;
        *) return 1 ;;
    esac
}

svc_enable() {
    case "$init" in
        systemd) systemctl enable "$NAME" >/dev/null 2>&1 ;;
        openrc) [ -e "$RUNLEVEL" ] || rc-update add "$NAME" default >/dev/null 2>&1 ;;
    esac
}

svc_disable() {
    case "$init" in
        systemd) systemctl disable "$NAME" >/dev/null 2>&1 || true ;;
        openrc) rc-update del "$NAME" default >/dev/null 2>&1 || true ;;
    esac
}

# systemctl waits for its job, and while the system is still starting that can be forever. Then this gives up instead.
bounded() { if have timeout; then timeout 30 "$@"; else "$@"; fi; }

# The supervisor must not inherit descriptor 9: it would hold the lock for as long as the Engine runs.
svc_restart() {
    case "$init" in
        systemd)
            systemctl daemon-reload || return 1
            systemctl reset-failed "$NAME" >/dev/null 2>&1 || true
            svc_late=0; bounded systemctl restart "$NAME" && return 0
            case $? in 124 | 143) svc_late=1 ;; esac
            return 1
            ;;
        openrc) rc-service "$NAME" restart >/dev/null 2>&1 9>&- || rc-service "$NAME" start >/dev/null 2>&1 9>&- ;;
    esac
}

svc_stop() {
    case "$init" in
        systemd) systemctl daemon-reload || true; bounded systemctl stop "$NAME" >/dev/null 2>&1 || true ;;
        openrc) rc-service "$NAME" stop >/dev/null 2>&1 9>&- || true ;;
    esac
}

svc_log() { if [ "$init" = systemd ]; then echo "journalctl -u $NAME"; else echo "$LOG"; fi; }

# Waits until the service manager's own process runs the installed program and holds the configured port. Another
# program on that port never counts. $1=1 lets it relax systemd's sandbox where the container cannot provide it.
wait_ready() {
    i=0
    while [ $i -lt 15 ]; do
        pid=$(svc_pid) || pid=
        if [ -n "$pid" ] && "$STAGED/$NAME" ready --dir "$CONF" --pid "$pid" --exe "$LIB/$NAME" >/dev/null 2>&1; then
            return 0
        fi
        # An unprivileged container without nesting cannot set up systemd's sandbox (status 226): relax it once.
        if [ "$1" = 1 ] && [ "$init" = systemd ] && [ $i -ge 1 ] && [ ! -e "$RELAXED" ] &&
            [ "$(systemctl show -p ExecMainStatus "$NAME" 2>/dev/null)" = ExecMainStatus=226 ]; then
            mkdir -p "$UNIT.d" || return 1
            printf '[Service]\nProtectSystem=no\nProtectHome=no\nPrivateTmp=no\nProtectKernelTunables=no\nProtectKernelModules=no\nProtectKernelLogs=no\nProtectControlGroups=no\nProtectClock=no\nProtectHostname=no\nRestrictNamespaces=no\n' > "$RELAXED.new" || return 1
            mv -f "$RELAXED.new" "$RELAXED" || return 1
            svc_restart || return 1
            say "This container cannot sandbox services; the Engine runs without systemd's file-system sandbox."
        fi
        sleep 1
        i=$((i + 1))
    done
    return 1
}

# --- Saving and putting back ---------------------------------------------------------------------------------------

begin_change() {
    rm -rf "$TXN.new"
    mkdir -m 0700 "$TXN.new"
    for item in $TXN_FILES; do
        if [ -e "${item#*:}" ]; then cp -p "${item#*:}" "$TXN.new/${item%%:*}"; fi
    done
    if svc_running; then : > "$TXN.new/running"; fi
    if svc_enabled; then : > "$TXN.new/enabled"; fi
    mv "$TXN.new" "$TXN"
    mode=change
}

# Gone in one step, so a half-deleted copy is never mistaken for one to put back.
end_change() { rm -rf "$TXN.done" && mv "$TXN" "$TXN.done" && mode=none && { rm -rf "$TXN.done" || true; }; }

# Puts the saved files and the service back. Safe to repeat. 0: done; 1: files not back, $TXN stays for the next run;
# 2: files are back, but the service that ran before is not ready.
put_back() {
    # Without the saved files every path would look like one that was not there before, and be deleted.
    [ -d "$TXN" ] || return 1
    for item in $TXN_FILES; do
        saved=$TXN/${item%%:*}; path=${item#*:}
        if [ -e "$saved" ]; then
            mkdir -p "$(dirname "$path")" && cp -p "$saved" "$path.new" && mv -f "$path.new" "$path" || return 1
        else
            rm -f "$path" || return 1
        fi
    done
    rmdir "$UNIT.d" 2>/dev/null || true
    result=0
    if [ -e "$TXN/enabled" ]; then svc_enable || true; else svc_disable; fi
    if [ -e "$TXN/running" ]; then
        svc_restart && wait_ready 0 || result=2
    else
        svc_stop
    fi
    end_change || return 1
    return $result
}

on_exit() {
    code=$?
    trap - EXIT
    trap '' HUP INT TERM PIPE
    set +e
    [ -n "$reason" ] || reason="it could not $step."
    case "$mode" in
    change)
        code=1
        put_back
        case $? in
            0) if [ -n "$was" ]; then after="$was is running again."; else after="The previous files are back; the service was not running before."; fi ;;
            2) after="The previous files are back, but the service is not ready. See: $(svc_log)" ;;
            *) after="Putting the previous files back failed too; run this again to finish that." ;;
        esac
        note "RingMASTER Engine was not changed: $reason $after"
        ;;
    first)
        code=1
        svc_stop
        svc_disable
        note "RingMASTER Engine was not installed: $reason Run the installer again, or remove it: sh $LIB/uninstall.sh"
        ;;
    *) [ "$code" = 0 ] || note "RingMASTER Engine was not installed: $reason" ;;
    esac
    [ "$owns_lock" = 0 ] || rm -rf "$STAGED"
    [ -z "$work" ] || rm -rf "$work"
    [ -z "$lock_dir" ] || rmdir /run/ringmaster-engine.lock.d
    exit "$code"
}
trap on_exit EXIT
trap 'reason="it was interrupted."; exit 130' HUP INT TERM PIPE

# --- Checks; nothing is changed here -------------------------------------------------------------------------------

[ "$(id -u)" = 0 ] || die "run this as root (for example with sudo)."

HERE=$(cd "$(dirname "$0")" && pwd -P)
# Run from where it is installed: the program is already in place, and only the token or settings change.
installed_copy=0
if [ -d "$LIB" ] && [ "$HERE" = "$(cd "$LIB" && pwd -P)" ]; then installed_copy=1; fi

case "$(uname -m)" in
    x86_64 | amd64) arch=x86_64 ;;
    aarch64 | arm64) arch=aarch64 ;;
    *) die "this system is $(uname -m); the Engine is built for x86_64 and aarch64." ;;
esac
if [ "$installed_copy" = 1 ]; then
    bin=$LIB/$NAME
    [ -f "$bin" ] || die "the installed program is missing. Run the installer from a bundle."
    [ "$new_token" = 1 ] || [ -n "$port$allow$listen" ] || die "give --new-token, --port, --allow or --listen; an upgrade needs a newer bundle."
else
    bin=$HERE/$NAME-$arch
    [ -f "$bin" ] || die "$NAME-$arch is not beside this installer."
    [ -f "$HERE/uninstall.sh" ] || die "uninstall.sh is not beside this installer."
fi

# One install, change or removal at a time. The uninstaller takes the same lock.
mkdir -p /run
busy="another install or removal of the Engine is running."
if have flock; then
    exec 9> /run/ringmaster-engine.lock
    flock -n 9 || die "$busy"
else
    mkdir /run/ringmaster-engine.lock.d 2>/dev/null || die "$busy If none is, delete /run/ringmaster-engine.lock.d and try again."
    lock_dir=1
fi
owns_lock=1

sha() {
    if have sha256sum; then sha256sum "$1" | cut -d' ' -f1
    elif have busybox; then busybox sha256sum "$1" | cut -d' ' -f1
    elif have openssl; then openssl dgst -sha256 -r "$1" | cut -d' ' -f1
    elif have shasum; then shasum -a 256 "$1" | cut -d' ' -f1
    fi
}
recorded() { sed -n "s/^$1=//p" "$STATE" 2>/dev/null | tail -n 1; }

check_program() {
    if [ -n "$want" ]; then
        source_of_hash="the hash you gave"
    elif [ "$installed_copy" = 1 ]; then
        want=$(recorded sha256)
        source_of_hash="the install record"
    else
        [ -f "$HERE/SHA256SUMS" ] || die "give --sha256 (the app shows it) or put SHA256SUMS beside the program."
        want=$(awk -v f="$NAME-$arch" '$2 == f || $2 == "*" f {print $1}' "$HERE/SHA256SUMS")
        source_of_hash="SHA256SUMS beside it"
    fi
    case "$want" in *[!0-9a-fA-F]* | '') die "the expected SHA-256 is not 64 hex digits." ;; esac
    [ ${#want} = 64 ] || die "the expected SHA-256 is not 64 hex digits."
    want=$(printf '%s' "$want" | tr 'A-F' 'a-f')
    got=$(sha "$bin")
    [ -n "$got" ] || die "this system has no SHA-256 tool (sha256sum, busybox, openssl or shasum)."
    [ "$got" = "$want" ] || die "the program's SHA-256 is $got, not the expected $want. Nothing was changed."
}

confirm() {
    [ "$yes" != 1 ] || return 0
    [ -t 0 ] || die "add --yes to go on without a question."
    printf 'Continue? [y/N] '
    read -r answer || answer=
    case "$answer" in y | Y | yes | YES) ;; *) say "Nothing was changed."; exit 0 ;; esac
}

# A private copy that stays runnable while the installed program is replaced or put back.
stage_program() {
    step="copy the program to $LIB"
    rm -rf "$STAGED"
    mkdir -p "$LIB"
    mkdir -m 0700 "$STAGED"
    cp "$bin" "$STAGED/$NAME"
    chmod 0755 "$STAGED/$NAME"
}

if [ -d "$TXN" ]; then
    # Mid-change the record and the program need not match, so the installed copy is checked after it is put back.
    [ "$installed_copy" = 1 ] || check_program
    say "An earlier change to the Engine was interrupted. The previous files are put back first."
    confirm
    stage_program
    step="put the previous files back"
    code=0; put_back || code=$?
    [ "$code" != 1 ] || die "the files from before an interrupted change could not be put back. Run this again."
    [ "$code" = 0 ] || say "The previous files are back, but their service is not ready. See: $(svc_log)"
    rm -rf "$STAGED"
    if [ "$installed_copy" = 1 ] && [ ! -f "$LIB/install.sh" ]; then
        die "the interrupted upgrade was undone, and the version now back has no installed installer. Run the installer from a bundle."
    fi
fi

step="check the program and settings"
check_program
version=$("$bin" version 2>/dev/null | cut -d' ' -f2)
[ -n "$version" ] || die "the program does not run on this system."

# What is here: nothing (or a first install that never finished), or an Engine whose identity must survive.
key=0; [ -s "$CONF/key.pk8" ] && [ -s "$CONF/cert.der" ] && key=1
token_ok=0; if grep -Eq '^[0-9a-fA-F]{64}$' "$CONF/token.sha256" 2>/dev/null; then token_ok=1; fi
phase=$(recorded phase)
first=0
if [ "$phase" = installing ]; then first=1
elif [ "$key$token_ok" != 11 ]; then
    if [ ! -f "$STATE" ]; then first=1
    elif [ "$key" = 0 ]; then
        die "the installed key or certificate is missing, so the pairing cannot be kept. Remove the Engine (sh $LIB/uninstall.sh), then install it again."
    elif [ "$new_token" = 0 ]; then
        die "the stored token is damaged. Run this again with --new-token, then enter the new token in RingMASTER."
    fi
fi
# A token was made but the run ended before showing it: nobody can have it, so make another.
if [ "$first" = 0 ] && [ "$(recorded token_shown)" = 0 ]; then new_token=1; fi

# The settings as they will be: the file as it is, with only the lines given on the command line replaced.
work=$(mktemp -d)
if [ -f "$CONF/engine.conf" ]; then
    cp "$CONF/engine.conf" "$work/engine.conf"
else
    printf '# RingMASTER Engine settings. allow: lan, any, or networks such as 192.0.2.0/24,2001:db8::/32\n' > "$work/engine.conf"
    port=${port:-8696}; allow=${allow:-lan}
fi
set_option() {
    [ -n "$2" ] || return 0
    awk -F= -v k="$1" '{ key = $1; gsub(/[ \t]/, "", key) } key != k' "$work/engine.conf" > "$work/edited"
    printf '%s=%s\n' "$1" "$2" >> "$work/edited"
    mv -f "$work/edited" "$work/engine.conf"
}
set_option port "$port"
set_option allow "$allow"
set_option listen "$listen"
if ! settings=$("$bin" config-check --dir "$work" 2>&1); then
    die "the settings are not valid (${settings#"$NAME: "}) Correct $CONF/engine.conf or the option. Nothing was changed."
fi
setting() { printf '%s\n' "$settings" | sed -n "s/^$1=//p"; }
port=$(setting port); allow=$(setting allow); listen=$(setting listen)

# --- The plan, and the question ------------------------------------------------------------------------------------

say "RingMASTER Engine $version for $arch (SHA-256 checked against $source_of_hash)."
if [ "$first" = 0 ]; then
    if [ "$installed_copy" = 1 ]; then say "This changes the Engine installed here. Its key and certificate are kept."
    elif [ "$new_token" = 1 ]; then say "This upgrades the Engine already installed here. Its key and certificate are kept."
    else say "This upgrades the Engine already installed here. Its key, certificate and token are kept."
    fi
    [ "$new_token" = 0 ] || say "  - replace the pairing token: RingMASTER must be given the new one"
else
    [ "$phase" != installing ] || say "An earlier install here did not finish. This starts it again."
    say "This will:"
    say "  - create the system account $NAME (no home, no login shell)"
    say "  - put the program in $LIB/"
    say "  - create $CONF/ with a new certificate, key and pairing token"
fi
case "$init" in
    systemd) say "  - install and start the systemd service $NAME" ;;
    openrc) say "  - install and start the OpenRC service $NAME" ;;
    none) say "  - start nothing: this system has no service manager the installer knows; it prints the start command" ;;
esac
if [ "$listen" = loopback ]; then
    say "  - listen on 127.0.0.1 TCP port $port, subject to the configured allow list"
else
    say "  - listen on TCP port $port, answering only $( [ "$allow" = lan ] && echo 'local networks and tailnets' || echo "$allow")"
fi
say "The Engine only reads: hardware and performance numbers, kept in memory for up to a day, and which Bluetooth and"
say "Wi-Fi radios this system has. It scans when RingMASTER asks."
say "It runs no commands it is sent, changes nothing and never reads a saved Wi-Fi password."
confirm

# --- The work ------------------------------------------------------------------------------------------------------

# $1 the source, $2 the destination, $3 the mode. By rename: a running program or script keeps its old file.
place() {
    cp "$1" "$2.new"
    chown root:root "$2.new"
    chmod "$3" "$2.new"
    mv -f "$2.new" "$2"
}

# $1 is the phase, $2 whether the token in place was shown.
write_state() {
    {
        echo "version=$version"
        echo "sha256=$got"
        echo "phase=$1"
        echo "token_shown=$2"
        echo "init=$init"
        echo "made_user=$made_user"
        echo "made_group=$made_group"
        echo "path=$LIB"
        echo "path=$CONF"
        case "$init" in
            systemd) echo "path=$UNIT"; echo "path=$UNIT.d" ;;
            openrc) echo "path=$OPENRC"; echo "path=$LOG" ;;
        esac
    } > "$STATE.new" && chmod 0644 "$STATE.new" && mv -f "$STATE.new" "$STATE"
}

stage_program
[ "$(sha "$STAGED/$NAME")" = "$want" ] || die "the program changed while it was copied. Nothing was changed."
rm -rf "$TXN.new" "$TXN.done"

# The accounts to make are recorded before they are made, so a removal after an interruption finds them.
made_user=0; made_group=0
[ "$(recorded made_user)" != 1 ] || made_user=1
[ "$(recorded made_group)" != 1 ] || made_group=1
need_group=0; grep -q "^$NAME:" /etc/group || { need_group=1; made_group=1; }
need_user=0; grep -q "^$NAME:" /etc/passwd || { need_user=1; made_user=1; }
if [ "$first" = 1 ]; then
    # First the way to remove it, then the record of a first install under way.
    step="write to $LIB and $CONF"
    [ "$installed_copy" = 1 ] || place "$HERE/uninstall.sh" "$LIB/uninstall.sh" 0755
    mkdir -p "$CONF"
    write_state installing 0
    mode=first
elif [ "$need_user$need_group" != 00 ]; then
    { grep -v '^made_' "$STATE" 2>/dev/null || true; echo "made_user=$made_user"; echo "made_group=$made_group"; } > "$STATE.new"
    chmod 0644 "$STATE.new"
    mv -f "$STATE.new" "$STATE"
fi

step="create the account $NAME"
nologin=/usr/sbin/nologin; [ -x "$nologin" ] || nologin=/sbin/nologin; [ -x "$nologin" ] || nologin=/bin/false
if [ "$need_group" = 1 ]; then
    if have groupadd; then groupadd --system "$NAME"; else addgroup -S "$NAME"; fi
fi
if [ "$need_user" = 1 ]; then
    if have useradd; then useradd --system --no-create-home --home-dir /nonexistent --shell "$nologin" --gid "$NAME" "$NAME"
    else adduser -S -D -H -h /nonexistent -s "$nologin" -G "$NAME" "$NAME"
    fi
fi

if [ "$first" = 0 ]; then
    step="save the installed files"
    old_version=$(recorded version)
    begin_change
    [ ! -e "$TXN/running" ] || was="Version ${old_version:-(unknown)}"
fi

step="write the program and settings"
chown root:root "$LIB"
chmod 0755 "$LIB"
place "$STAGED/$NAME" "$LIB/$NAME" 0755
if [ "$installed_copy" = 0 ]; then
    place "$HERE/uninstall.sh" "$LIB/uninstall.sh" 0755
    place "$HERE/install.sh" "$LIB/install.sh" 0755
fi
chown root:"$NAME" "$CONF"
chmod 0750 "$CONF"
place "$work/engine.conf" "$CONF/engine.conf" 0644

token=
if [ "$first" = 1 ]; then
    step="create the key, certificate and token"
    out=$("$LIB/$NAME" init --dir "$CONF" --force)
    token=$(printf '%s\n' "$out" | sed -n 's/^TOKEN=//p')
elif [ "$new_token" = 1 ]; then
    step="replace the token"
    out=$("$LIB/$NAME" new-token --dir "$CONF")
    token=$(printf '%s\n' "$out" | sed -n 's/^TOKEN=//p')
fi
out=
if [ "$first$new_token" != 00 ]; then [ -n "$token" ] || die "the program made no token."; fi
# The service reads its key and token hash; it cannot change them.
chown root:"$NAME" "$CONF/key.pk8" "$CONF/token.sha256"
chmod 0440 "$CONF/key.pk8" "$CONF/token.sha256"
chown root:root "$CONF/cert.der"
chmod 0444 "$CONF/cert.der"
fingerprint=$("$LIB/$NAME" fingerprint --dir "$CONF")

step="write the service"
case "$init" in
systemd)
    cat > "$work/service" <<EOF
[Unit]
Description=RingMASTER Engine (read-only hardware and performance reports for RingMASTER)
After=network.target

[Service]
Type=simple
User=$NAME
Group=$NAME
ExecStart=$LIB/$NAME serve --dir $CONF
Restart=on-failure
RestartSec=5
NoNewPrivileges=yes
CapabilityBoundingSet=
AmbientCapabilities=
ProtectSystem=strict
ProtectHome=yes
PrivateTmp=yes
RestrictAddressFamilies=AF_UNIX AF_INET AF_INET6 AF_NETLINK AF_BLUETOOTH
ProtectKernelTunables=yes
ProtectKernelModules=yes
ProtectKernelLogs=yes
ProtectControlGroups=yes
ProtectClock=yes
ProtectHostname=yes
RestrictNamespaces=yes
LockPersonality=yes
MemoryDenyWriteExecute=yes
RestrictRealtime=yes
RestrictSUIDSGID=yes
SystemCallArchitectures=native
SystemCallFilter=@system-service
UMask=0077

[Install]
WantedBy=multi-user.target
EOF
    place "$work/service" "$UNIT" 0644
    ;;
openrc)
    cat > "$work/service" <<EOF
#!/sbin/openrc-run
description="RingMASTER Engine (read-only hardware and performance reports for RingMASTER)"
supervisor=supervise-daemon
command="$LIB/$NAME"
command_args="serve --dir $CONF"
command_user="$NAME:$NAME"
output_log="$LOG"
error_log="$LOG"
depend() { need net; }
start_pre() { checkpath -f -o $NAME:$NAME -m 0640 $LOG; }
EOF
    place "$work/service" "$OPENRC" 0755
    ;;
esac

if [ "$init" != none ]; then
    step="start the service"
    if ! svc_restart || ! svc_enable || ! wait_ready 1; then
        note "For the cause, see: $(svc_log)"
        [ "${svc_late:-0}" = 0 ] ||
            die "systemd did not start the service within 30 seconds. This system may still be starting (see: systemctl list-jobs)."
        die "the service was not ready on port $port (is the port in use?)."
    fi
fi

step="record the install"
# From here on an interruption must not undo a finished install, or turn one whose token was shown into a failure.
trap '' HUP INT TERM PIPE
shown=1; [ -z "$token" ] || shown=0
write_state installed "$shown"
if [ "$first" = 1 ]; then mode=none; else end_change; fi

# --- The result; nothing below can undo the install ----------------------------------------------------------------

rm -rf "$STAGED" || true
step="show the result, but the install is complete; for a token run: sh $LIB/install.sh --new-token"
say ""
if [ "$init" = none ]; then
    say "Installed. Start it with:  su -s /bin/sh $NAME -c '$LIB/$NAME serve --dir $CONF'"
    [ -z "$(own_pids)" ] || say "A copy started by hand is still running as it was before. Restart it to use this version, its settings and token."
else
    say "RingMASTER Engine $version is running on port $port."
fi
if [ "$listen" = all ] && have ufw && ufw status 2>/dev/null | grep -q '^Status: active'; then
    say "ufw is active here. To let RingMASTER in:  ufw allow $port/tcp"
fi
if [ "$listen" = all ] && have firewall-cmd && firewall-cmd --state >/dev/null 2>&1; then
    say "firewalld is running here. To let RingMASTER in:  firewall-cmd --permanent --add-port=$port/tcp && firewall-cmd --reload"
fi
say "Certificate SHA-256 (RingMASTER shows the same when you pair):"
say "  $fingerprint"
if [ -n "$token" ]; then
    say "Pairing token, shown this once (enter it in RingMASTER):"
    say "  $token"
    say "RINGMASTER-ENGINE-PAIRING version=$version port=$port sha256=$fingerprint token=$token"
    write_state installed 1 || true
else
    say "The pairing token is unchanged. To make a new one: sh $LIB/install.sh --new-token"
    say "RINGMASTER-ENGINE-READY version=$version port=$port sha256=$fingerprint"
fi
