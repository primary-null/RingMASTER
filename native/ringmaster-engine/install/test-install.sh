#!/bin/sh
# Tests install.sh and uninstall.sh as they are, in throwaway namespaces. Nothing of the real system is changed: /etc,
# /run, /var/log and /usr/local/lib are temporary mounts, and the Engine, systemd, OpenRC and account tools are
# stand-ins. It does not test the real Engine, systemd or OpenRC.
#
#   sh native/ringmaster-engine/install/test-install.sh        (Linux with unshare and cc; root is not needed)
set -eu
SELF=$(cd "$(dirname "$0")" && pwd)

if [ "${1:-}" != inside ]; then
    T=$(mktemp -d); export T
    cleanup() { rm -rf "${T:?}"; }
    trap cleanup EXIT
    cat > "$T/fake.c" <<'EOF'
/* A stand-in Engine: the commands the installer uses, and a serve that really takes its port. */
#include <arpa/inet.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>
#ifndef BROKEN
#define BROKEN 0
#endif
static char dir[200] = "", exe[200] = ""; static int pid = 0, port = 8696; static char allow[200] = "lan", lis[50] = "all";
static char *path(const char *f) { static char b[300]; snprintf(b, sizeof b, "%s/%s", dir, f); return b; }
static void put(const char *f, const char *t) { FILE *o = fopen(path(f), "w"); if (!o) exit(1); fputs(t, o); fclose(o); }
static void conf(void) {
    char l[300], k[50], v[200]; FILE *i = fopen(path("engine.conf"), "r");
    while (i && fgets(l, sizeof l, i)) {
        if (l[0] == '#' || l[0] == '\n') continue;
        if (sscanf(l, " %49[a-z] = %199s", k, v) != 2) { fprintf(stderr, "ringmaster-engine: bad line.\n"); exit(1); }
        if (!strcmp(k, "port")) port = atoi(v); else if (!strcmp(k, "allow")) strcpy(allow, v);
        else if (!strcmp(k, "listen")) strcpy(lis, v);
        if (port < 1 || port > 65535) { fprintf(stderr, "ringmaster-engine: port must be 1 to 65535.\n"); exit(1); }
    }
}
static void token(void) {
    unsigned char r[25]; char t[30], h[66]; int i, n = 0; FILE *u = fopen("/dev/urandom", "r"); if (fread(r, 1, 25, u) != 25) exit(1);
    for (i = 0; i < 25; i++) { if (i && i % 5 == 0) t[n++] = '-'; t[n++] = 'A' + r[i] % 8; }
    t[n] = 0; for (i = 0; i < 64; i++) sprintf(h + i, "%x", r[i % 25] % 16); strcat(h, "\n");
    put("token.sha256", h); printf("TOKEN=%s\n", t);
}
int main(int c, char **a) {
    int i; const char *m = c > 1 ? a[1] : "";
    for (i = 2; i + 1 < c; i++) {
        if (!strcmp(a[i], "--dir")) strcpy(dir, a[i + 1]);
        if (!strcmp(a[i], "--pid")) pid = atoi(a[i + 1]);
        if (!strcmp(a[i], "--exe")) strcpy(exe, a[i + 1]);
    }
    if (!strcmp(m, "version")) { printf("ringmaster-engine %s api 1\n", VERSION); return 0; }
    if (!strcmp(m, "init")) { char k[40]; sprintf(k, "key %d\n", getpid()); put("key.pk8", k); put("cert.der", k); token(); return 0; }
    if (!strcmp(m, "new-token")) { token(); return 0; }
    if (!strcmp(m, "fingerprint")) { char k[40]; FILE *i = fopen(path("cert.der"), "r"); int n = 0;
        if (!i || !fgets(k, 40, i)) return 1; sscanf(k, "key %d", &n); printf("%064d\n", n); return 0; }
    if (!strcmp(m, "config-check") && !OLD) { conf(); printf("port=%d\nallow=%s\nlisten=%s\n", port, allow, lis); return 0; }
    if (!strcmp(m, "ready") && !OLD) {
        struct stat x, y; char p[60]; int hp = 0, ho = 0; FILE *f = fopen("/run/fake-serving", "r"); conf();
        sprintf(p, "/proc/%d/exe", pid);
        if (stat(p, &x) || stat(exe, &y) || x.st_ino != y.st_ino || x.st_dev != y.st_dev) return 1;
        return !(f && fscanf(f, "%d %d", &hp, &ho) == 2 && hp == pid && ho == port);
    }
    if (!strcmp(m, "serve")) {
        struct sockaddr_in s = {0}; int fd = socket(AF_INET, SOCK_STREAM, 0), on = 1; FILE *f; if (BROKEN) return 1; conf();
        setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &on, sizeof on); s.sin_family = AF_INET; s.sin_port = htons(port);
        if (bind(fd, (void *)&s, sizeof s) || listen(fd, 1)) return 1;
        f = fopen("/run/fake-serving", "w"); fprintf(f, "%d %d\n", getpid(), port); fclose(f);
        for (;;) pause();
    }
    return 2;
}
EOF
    arch=$(uname -m); case "$arch" in amd64) arch=x86_64 ;; arm64) arch=aarch64 ;; esac
    # Bundles: v1 as the first release was (no config-check, no ready), v2, v3, and a v4 that cannot serve.
    for b in "1 -DOLD=1" "2 -DOLD=0" "3 -DOLD=0" "4 -DOLD=0 -DBROKEN=1"; do
        n=${b%% *}; mkdir "$T/v$n"
        cc -static -o "$T/v$n/ringmaster-engine-$arch" "-DVERSION=\"0.$n.0\"" ${b#* } "$T/fake.c"
        cp "$SELF/install.sh" "$SELF/uninstall.sh" "$T/v$n/"
        (cd "$T/v$n" && sha256sum "ringmaster-engine-$arch" > SHA256SUMS)
    done
    user=-Ur; [ "$(id -u)" != 0 ] || user=
    # Independent parts, side by side: the plain cases, then a stop at every step by signal, side of the step and change.
    parts=base
    for signal in KILL TERM; do for side in before after; do for change in install rotate upgrade broken; do
        parts="$parts $signal-$side-$change"
    done; done; done
    slots=$(getconf _NPROCESSORS_ONLN); [ "$slots" -le 8 ] || slots=8
    for part in $parts; do
        # At most $slots at once.
        while [ "$(ls "$T"/*.running 2>/dev/null | wc -l)" -ge "$slots" ]; do sleep 0.1; done
        mkdir "$T/$part"; : > "$T/$part.running"
        (
            code=0
            BUNDLES=$T T=$T/$part unshare $user -mpfn --mount-proc sh "$0" inside "$part" > "$T/$part.log" 2>&1 || code=$?
            rm -f "$T/$part.running"
            exit $code
        ) &
        echo $! > "$T/$part.pid"
    done
    result=0
    for part in $parts; do
        if wait "$(cat "$T/$part.pid")"; then tail -n 1 "$T/$part.log"; else result=1; echo "=== $part"; cat "$T/$part.log"; fi
    done
    exit $result
fi
part=$2; started=$(cut -d. -f1 /proc/uptime)

# --- Inside the namespaces -----------------------------------------------------------------------------------------

LIB=/usr/local/lib/ringmaster-engine; CONF=/etc/ringmaster-engine; OUT=$T/out
count=0
ok() { count=$((count + 1)); }
bad() { echo "FAILED: $*"; echo "--- last output"; cat "$OUT"; ls -laR "$CONF" "$LIB" 2>/dev/null || true; exit 1; }
check() { what=$1; shift; if "$@"; then ok; else bad "$what"; fi; }
no() { ! "$@"; }

mkdir "$T/stubs" "$T/etc" "$T/none"
cp -a /etc/alternatives "$T/etc/" 2>/dev/null || true
mount -t tmpfs t /run; mount -t tmpfs t /usr/local/lib; mount -t tmpfs t /var/log; mount -t tmpfs t /etc
cp -a "$T/etc/." /etc/
export REAL_PATH="$PATH"
stub() { cat > "$T/stubs/$1"; chmod 755 "$T/stubs/$1"; }
stub sleep <<'EOF'
#!/bin/sh
exec /usr/bin/sleep 0.02
EOF
stub timeout <<'EOF'
#!/bin/sh
shift; exec /usr/bin/timeout 1 "$@"
EOF
stub ufw < /dev/null; stub firewall-cmd <<'EOF'
#!/bin/sh
exit 1
EOF
# One user is mapped here, so ownership is recorded, not changed.
stub chown <<'EOF'
#!/bin/sh
echo "$*" >> /run/chowns
EOF
# STOP_AT=N kills the script at its Nth mv, before or after it (STOP_SIDE), with STOP_SIGNAL.
stub mv <<'EOF'
#!/bin/sh
n=$(($(cat /run/mvs 2>/dev/null || echo 0) + 1)); echo $n > /run/mvs
if [ "$n" = "${STOP_AT:-0}" ] && [ "$STOP_SIDE" = before ]; then kill -s "$STOP_SIGNAL" $PPID; exit 1; fi
PATH=$REAL_PATH command mv "$@"; code=$?
if [ "$n" = "${STOP_AT:-0}" ]; then kill -s "$STOP_SIGNAL" $PPID; fi
exit $code
EOF
stub groupadd <<'EOF'
#!/bin/sh
for g; do :; done; echo "$g:x:990:" >> /etc/group
EOF
stub useradd <<'EOF'
#!/bin/sh
[ ! -e /run/no-useradd ] || exit 1
for u; do :; done; echo "$u:x:990:990::/nonexistent:/bin/false" >> /etc/passwd
EOF
stub userdel <<'EOF'
#!/bin/sh
[ ! -e /run/no-userdel ] || { echo "userdel: user is busy" >&2; exit 1; }
sed -i "/^$1:/d" /etc/passwd
EOF
stub groupdel <<'EOF'
#!/bin/sh
sed -i "/^$1:/d" /etc/group
EOF
stub systemctl <<'EOF'
#!/bin/sh
U=/etc/systemd/system/ringmaster-engine.service
main() { p=$(cat /run/main 2>/dev/null) && [ -n "$(readlink "/proc/$p/exe")" ] && echo "$p"; }
stop() { if p=$(main); then kill -9 "$p"; while [ -n "$(readlink "/proc/$p/exe")" ]; do :; done; fi; rm -f /run/main; }
case "$*" in
    "show -p MainPID "*) echo "MainPID=$(main || echo 0)" ;;
    "show -p ExecMainStatus "*) echo ExecMainStatus=$(cat /run/status 2>/dev/null || echo 0) ;;
    "is-active "*) if main >/dev/null; then echo active; else echo inactive; exit 3; fi ;;
    "is-enabled "*) [ -e /run/enabled ] ;;
    "enable "*) : > /run/enabled ;;
    "disable --now "*) rm -f /run/enabled; stop ;;
    "disable "*) rm -f /run/enabled ;;
    "stop "*) stop ;;
    "restart "*)
        stop
        if [ -e /run/hang-restart ]; then rm /run/hang-restart; exec /usr/bin/sleep 60; fi
        if [ -e /run/fail-restart ]; then rm /run/fail-restart; exit 1; fi
        [ -f $U ] || exit 5
        if [ -e /run/no-sandbox ] && [ ! -e $U.d/container.conf ]; then echo 226 > /run/status; exit 0; fi
        setsid $(sed -n 's/^ExecStart=//p' $U) </dev/null >/dev/null 2>&1 9>&- &
        echo $! > /run/main ;;
esac
EOF
mkdir "$T/openrc"
cat > "$T/openrc/supervise-daemon" <<'EOF'
#!/bin/sh
/usr/local/lib/ringmaster-engine/ringmaster-engine serve --dir /etc/ringmaster-engine &
echo $! > /run/main
wait
EOF
cat > "$T/openrc/rc-service" <<'EOF'
#!/bin/sh
p=$(cat /run/main 2>/dev/null) && [ -n "$(readlink "/proc/$p/exe")" ] || p=
stop() { if [ -n "$p" ]; then kill -9 "$p"; while [ -n "$(readlink "/proc/$p/exe")" ]; do :; done; fi; rm -f /run/main; }
case "$2" in
    status) [ -n "$p" ] ;;
    stop) stop ;;
    restart | start) stop; [ -x /etc/init.d/$1 ] || exit 1; setsid supervise-daemon </dev/null >/dev/null 2>&1 & ;;
esac
EOF
cat > "$T/openrc/rc-update" <<'EOF'
#!/bin/sh
mkdir -p /etc/runlevels/default
case "$1" in add) : > /etc/runlevels/default/$2 ;; del) rm -f /etc/runlevels/default/$2 ;; esac
EOF
: > "$T/openrc/openrc-run"; chmod 755 "$T"/openrc/*

# A clean system with the given service manager.
fresh_system() {
    PATH=$REAL_PATH
    for p in $(cat /run/main 2>/dev/null) ${foreign:-}; do kill -9 "$p" 2>/dev/null || true; done
    foreign=
    find /run /usr/local/lib /var/log /etc -mindepth 1 -maxdepth 1 ! -name alternatives -exec rm -rf {} +
    echo root:x:0:0::/root:/bin/sh > /etc/passwd; echo root:x:0: > /etc/group
    manager=$1
    case "$1" in
        systemd) mkdir -p /run/systemd/system /etc/systemd/system; PATH=$T/stubs:$REAL_PATH ;;
        openrc) mkdir -p /etc/init.d; mkdir -p "$T/orc"; cp "$T"/stubs/* "$T/openrc/"* "$T/orc/"; rm -f "$T/orc/systemctl"; PATH=$T/orc:$REAL_PATH ;;
        none) mkdir -p "$T/bare"; cp "$T"/stubs/* "$T/bare/"; rm -f "$T/bare/systemctl"; PATH=$T/bare:$REAL_PATH ;;
    esac
}
run() { rm -f /run/mvs; code=0; "$@" > "$OUT" 2>&1 < /dev/null || code=$?; }
install() { v=$1; shift; run sh "$BUNDLES/v$v/install.sh" --yes "$@"; }
rotate() { run sh $LIB/install.sh --yes --new-token "$@"; }
uninstall() { run sh $LIB/uninstall.sh --yes; }
token_shown() { grep -Eq '[A-H]{5}-[A-H]{5}' "$OUT"; }
paired() { [ $code = 0 ] && [ "$(grep -c '^RINGMASTER-ENGINE-PAIRING .* token=' "$OUT")" = 1 ]; }
kept() { [ $code = 0 ] && grep -q '^RINGMASTER-ENGINE-READY ' "$OUT" && ! token_shown; }
refused() { [ $code != 0 ] && ! token_shown && tail -n 1 "$OUT" | grep -q '^RingMASTER Engine was not'; }
serving() { # version: that version is what runs, and it is the installed one
    read -r p _ < /run/fake-serving && [ "$(readlink /proc/$p/exe)" = $LIB/ringmaster-engine ] &&
        [ "$($LIB/ringmaster-engine version | cut -d' ' -f2)" = "$1" ]
}
tidy() { [ -z "$(find $LIB $CONF /etc/systemd /etc/init.d \( -name '*.new' -o -name 'transaction*' -o -name .staged \) 2>/dev/null)" ]; }
identity() { cat $CONF/key.pk8 $CONF/cert.der; }
gone() { [ $code = 0 ] && grep -q RINGMASTER-ENGINE-REMOVED "$OUT" && [ ! -e $LIB ] && [ ! -e $CONF ] && ! grep -q ringmaster /etc/passwd /etc/group; }
# What the first release leaves: no phase, no hash, no installed installer.
old_install() {
    install 2 --port 9001 --allow 192.0.2.0/24
    cp "$BUNDLES"/v1/ringmaster-engine-* $LIB/ringmaster-engine.x; mv $LIB/ringmaster-engine.x $LIB/ringmaster-engine
    rm $LIB/install.sh; sed -i '/^phase=/d;/^sha256=/d;/^token_shown=/d;s/^version=.*/version=0.1.0/' $CONF/installed
    if [ $manager = systemd ]; then systemctl restart ringmaster-engine; else rc-service ringmaster-engine restart; fi
    sleep 1; sleep 1; sleep 1
}

if [ "$part" = base ]; then
for m in systemd openrc; do
    fresh_system $m
    install 2; check "$m: first install pairs" paired; check "$m: it serves" serving 0.2.0; check "$m: tidy" tidy
    check "$m: token file is readable by the service only" grep -q 'root:ringmaster-engine .*token.sha256' /run/chowns
    printf '\n# mine\nport = 9001\nlisten=loopback\n' >> $CONF/engine.conf
    cp $CONF/engine.conf "$T/conf"; identity > "$T/id"; cp $CONF/token.sha256 "$T/tok"
    install 3; check "$m: upgrade keeps the pairing" kept; check "$m: the new version serves" serving 0.3.0
    check "$m: settings untouched" cmp -s "$T/conf" $CONF/engine.conf
    check "$m: identity untouched" [ "$(identity)" = "$(cat "$T/id")" ]; check "$m: token untouched" cmp -s "$T/tok" $CONF/token.sha256
    install 4; check "$m: a broken upgrade is refused" refused; check "$m: the old version is back" serving 0.3.0
    check "$m: it says so" grep -q 'Version 0.3.0 is running again' "$OUT"; check "$m: tidy after going back" tidy
    rotate; check "$m: rotation shows a token" paired; check "$m: the token changed" no cmp -s "$T/tok" $CONF/token.sha256
    check "$m: port kept" grep -q ' port=9001 ' "$OUT"; check "$m: identity kept" [ "$(identity)" = "$(cat "$T/id")" ]
    uninstall; check "$m: removed" gone

    fresh_system $m; old_install; identity > "$T/id"; cp $CONF/token.sha256 "$T/tok"
    check "$m: 0.1.0 serves" serving 0.1.0
    install 4; check "$m: broken upgrade from 0.1.0" refused; check "$m: 0.1.0 is verified and back" grep -q 'Version 0.1.0 is running again' "$OUT"
    check "$m: no installer left with 0.1.0" [ ! -e $LIB/install.sh ]
    install 3; check "$m: upgrade from 0.1.0" kept; check "$m: port kept from 0.1.0" grep -q ' port=9001 ' "$OUT"
    check "$m: allow kept from 0.1.0" grep -q '^allow=192.0.2.0/24' $CONF/engine.conf
    check "$m: token kept from 0.1.0" cmp -s "$T/tok" $CONF/token.sha256
done

fresh_system none
install 2; check "no service manager: installed" paired
uninstall; check "no service manager: removed" gone

fresh_system systemd
install 2 --port 70000; check "a bad port is refused" refused; check "nothing was made" [ ! -e $LIB ]
install 2; before=$(cat /run/main)
echo nonsense >> $CONF/engine.conf; install 3; check "damaged settings are refused" refused
check "the service was not touched" [ "$before" = "$(cat /run/main)" ]; check "it still serves" serving 0.2.0
sed -i /nonsense/d $CONF/engine.conf
cp $CONF/token.sha256 "$T/tok"
: > /run/fail-restart; rotate; check "a failed rotation shows no token" refused
check "the old token is back" cmp -s "$T/tok" $CONF/token.sha256; check "and serves" serving 0.2.0
: > /run/hang-restart; install 3; check "a restart that never ends is given up" refused
check "for that reason" grep -q 'within 30 seconds' "$OUT"; check "the old version is back after it" serving 0.2.0
flock /run/ringmaster-engine.lock sh -c "sh '$BUNDLES/v3/install.sh' --yes" > "$OUT" 2>&1 && code=0 || code=$?
check "a second run is refused" refused; check "for the right reason" grep -q 'is running' "$OUT"
systemctl stop x; install 4; check "a stopped service stays stopped after going back" no systemctl is-active x > /dev/null
check "and it says so" grep -q 'was not running before' "$OUT"
rm $CONF/key.pk8; install 3; check "a lost key is not silently replaced" refused

fresh_system systemd; : > /run/no-sandbox
install 2; check "the sandbox is relaxed once where it cannot work" paired

fresh_system systemd
"$BUNDLES"/v3/ringmaster-engine-* serve --dir /nowhere & foreign=$!; sleep 1; sleep 1; sleep 1
install 2; check "another program on the port is not ready" refused
uninstall; check "a failed first install is removed" gone
kill -9 "$foreign"; foreign=

fresh_system systemd; : > /run/hang-restart
install 2; check "a first install that never starts is given up" refused
install 2; check "and can be run again" paired

fresh_system systemd; : > /run/no-useradd
install 2; check "no account, no install" refused; rm /run/no-useradd
install 2; check "then it installs" paired
: > /run/no-userdel; uninstall; check "a busy account is reported" [ $code = 1 ]
check "the record is kept" grep -q made_user=1 $CONF/installed; check "the key is not" [ ! -e $CONF/key.pk8 ]
rm /run/no-userdel; uninstall; check "a second removal finishes" gone

else
# Stop at every mv in turn: a killed first install can be run again or removed; a killed change always ends with a
# working Engine and the same identity.
signal=${part%%-*}; side=${part#*-}; change=${side#*-}; side=${side%-*}
export STOP_SIGNAL=$signal STOP_SIDE=$side
at="$signal $side mv"
if [ "$change" = install ]; then
    n=1; while [ $n -lt 40 ]; do
        fresh_system systemd; export STOP_AT=$n; install 2; export STOP_AT=0
        [ $code != 0 ] || break
        # Only a kill in the very last step comes after the token, and then the install is complete.
        if token_shown; then check "first install, $at $n: complete" grep -q '^phase=installed' $CONF/installed; fi
        # A token nobody can have seen is made again. One that was shown stays, or the person would hold a dead one.
        if grep -q '^token_shown=1' $CONF/installed 2>/dev/null; then
            check "first install, $at $n: it says shown only when it was" token_shown; again=kept
        else again=paired
        fi
        cp -a /etc "$T/etc.$signal.$side.$n"
        install 2; check "first install, $at $n: again" $again; check "serves" serving 0.2.0; check "tidy" tidy
        fresh_system systemd; cp -a "$T/etc.$signal.$side.$n/." /etc/; mkdir -p $LIB; cp "$BUNDLES/v2/uninstall.sh" $LIB/
        uninstall; check "first install, $at $n: removed" gone
        n=$((n + 1))
    done
    [ $n -gt 5 ] || bad "first install was stopped only $n times"
fi
to=; [ "$change" != upgrade ] || to=3; [ "$change" != broken ] || to=4
if [ -n "$to" ]; then
        n=1; while [ $n -lt 60 ]; do
            fresh_system systemd; old_install; identity > "$T/id"; cp $CONF/token.sha256 "$T/tok"
            export STOP_AT=$n; install $to; export STOP_AT=0
            if [ "$(cat /run/mvs)" -lt $n ]; then break; fi
            install 3; check "upgrade to $to, $at $n: again" kept; check "serves" serving 0.3.0; check "tidy" tidy
            check "identity" [ "$(identity)" = "$(cat "$T/id")" ]; check "token" cmp -s "$T/tok" $CONF/token.sha256
            check "port" grep -q ' port=9001 ' "$OUT"
            n=$((n + 1))
        done
        [ $n -gt 8 ] || bad "the upgrade was stopped only $n times"
fi
if [ "$change" = rotate ]; then
    n=1; while [ $n -lt 60 ]; do
        fresh_system systemd; install 2; export STOP_AT=$n; rotate; export STOP_AT=0
        if [ "$(cat /run/mvs)" -lt $n ]; then break; fi
        rotate; check "rotation, $at $n: again" paired; check "serves" serving 0.2.0; check "tidy" tidy
        n=$((n + 1))
    done
fi
fi
fresh_system none
echo "$part: $count checks passed in $(cut -d. -f1 /proc/uptime | { read -r t; echo $((t - started)); }) s"
