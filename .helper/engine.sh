#!/bin/bash
# Live lifecycle of the Engine on this throwaway system. Run as root. $1: folder with old/ and new/ bundles, unpacked.
B=$1; L=/usr/local/lib/ringmaster-engine; C=/etc/ringmaster-engine; O=$(mktemp); pass=0; fail=0
ok() { if eval "$2"; then pass=$((pass+1)); echo "ok    $1"; else fail=$((fail+1)); echo "FAIL  $1"; tail -n 8 "$O" | sed 's/token=.*/token=(hidden)/; s/^  [0-9A-Z-]\{29\}$/  (hidden)/; s/^/      | /'; fi; }
run() { "$@" > "$O" 2>&1 < /dev/null; code=$?; }
field() { sed -n "s/^RINGMASTER-ENGINE-[A-Z]* .*\b$1=\([^ ]*\).*/\1/p" "$O" | tail -n 1; }
P=8696
get() { curl -sk -m 40 -o /tmp/body -w '%{http_code}' -H "Authorization: Bearer $1" "https://127.0.0.1:$P$2" "${@:3}"; }
ver() { jq -r .version /tmp/body; }
served() { echo | openssl s_client -connect 127.0.0.1:$P 2>/dev/null | openssl x509 -outform der | sha256sum | cut -d' ' -f1; }
new=$(ls -d "$B"/new/ringmaster-engine-*); old=$(ls -d "$B"/old/ringmaster-engine-*)
arch=$(uname -m)

run sh "$old/install.sh" --yes;            T1=$(field token); F1=$(field sha256)
ok "published 0.1.0 installs"              '[ $code = 0 ] && [ -n "$T1" ]'
ok "0.1.0 answers"                         '[ "$(get $T1 /v1/whoami)" = 200 ] && [ "$(ver)" = 0.1.0 ]'
printf 'port = 9001\nallow = 127.0.0.0/8, 192.168.0.0/16\n' > $C/engine.conf; systemctl restart ringmaster-engine; P=9001; sleep 1
cp $C/engine.conf /tmp/conf.before
run sh "$new/install.sh" --yes
ok "upgrade to 0.2.0 reports ready"        '[ $code = 0 ] && grep -q ^RINGMASTER-ENGINE-READY "$O" && [ "$(field version)" = 0.2.0 ]'
ok "it prints no token"                    '[ -z "$(field token)" ]'
ok "same certificate"                      '[ "$(field sha256)" = "$F1" ] && [ "$(served)" = "$F1" ]'
ok "same token works, new version"         '[ "$(get $T1 /v1/whoami)" = 200 ] && [ "$(ver)" = 0.2.0 ]'
ok "spaced port and allow are kept"        'cmp -s /tmp/conf.before $C/engine.conf && [ "$(field port)" = 9001 ]'

bad=$(mktemp -d); cp "$new"/*.sh "$bad/"; cp "$new/ringmaster-engine-$arch" "$bad/real"
printf '#!/bin/sh\n[ "$1" != serve ] || exit 1\nexec %s "$@"\n' "$bad/real" > "$bad/ringmaster-engine-$arch"; chmod -R a+rX "$bad"; chmod 755 "$bad/ringmaster-engine-$arch"
(cd "$bad" && sha256sum "ringmaster-engine-$arch" > SHA256SUMS)
run sh "$bad/install.sh" --yes
ok "an upgrade that cannot serve fails"    '[ $code != 0 ] && grep -q "is running again" "$O"'
ok "the working version is back"           '[ "$(get $T1 /v1/whoami)" = 200 ] && [ "$(ver)" = 0.2.0 ] && [ "$(served)" = "$F1" ]'

run sh $L/install.sh --yes --new-token;    T2=$(field token)
ok "rotation shows a new token"            '[ $code = 0 ] && [ -n "$T2" ] && [ "$T2" != "$T1" ]'
ok "new works, old does not"               '[ "$(get $T2 /v1/whoami)" = 200 ] && [ "$(get $T1 /v1/whoami)" = 401 ]'
systemctl restart ringmaster-engine; sleep 1
ok "still works after a restart"           '[ "$(get $T2 /v1/whoami)" = 200 ]'
for i in 1 2 3 4 5; do last=$(get AAAAA-AAAAA-AAAAA-AAAAA-AAAAA /v1/whoami); done
ok "five wrong tokens lock"                '[ "$last" = 429 ] && [ "$(get $T1 /v1/whoami)" = 429 ]'
ok "the right token still works"           '[ "$(get $T2 /v1/whoami)" = 200 ]'

ok "radio inventory is whole"              '[ "$(get $T2 /v1/radios)" = 200 ] && [ "$(jq -c "[.exit,.timed_out,.truncated]" /tmp/body)" = "[0,false,false]" ]'
jq -r .output /tmp/body | head -5 | sed 's/^/      > /'
for m in bluetooth wifi; do s=$(get "$T2" "/v1/scan/$m?seconds=4" -X POST); ok "$m scan answers" '[ "$s" = 200 ]'; jq -r '"      > exit \(.exit) \(.ms)ms: \(.output[0:160]|gsub("\n";" / "))"' /tmp/body; done

# A caller that opens TLS and sends one byte at a time must be cut off at about 10 s.
s=$(date +%s); python3 - $P <<'PY'
import socket,sys,time
s=socket.create_connection(("127.0.0.1",int(sys.argv[1]))); s.sendall(b"\x16\x03\x01\x02\x00")
try:
    while True: s.sendall(b"\x01"); time.sleep(.5)
except OSError: pass
PY
e=$(( $(date +%s) - s )); ok "a trickling handshake ends at the deadline (${e}s)" '[ $e -ge 9 ] && [ $e -le 13 ]'
ok "the service is still well"             '[ "$(get $T2 /v1/whoami)" = 200 ]'

run sh $L/uninstall.sh --yes
ok "uninstall leaves nothing"              '[ $code = 0 ] && [ ! -e $L ] && [ ! -e $C ] && ! getent passwd ringmaster-engine >/dev/null && ! systemctl cat ringmaster-engine >/dev/null 2>&1'
P=8696; python3 -m http.server 8696 >/dev/null 2>&1 & h=$!; sleep 1
run sh "$new/install.sh" --yes
ok "another program on the port is not ready" '[ $code != 0 ] && [ -z "$(field token)" ]'
kill $h; wait $h 2>/dev/null
run sh "$new/install.sh" --yes --listen loopback; T3=$(field token)
ok "the same install then finishes"        '[ $code = 0 ] && [ -n "$T3" ] && [ "$(get $T3 /v1/whoami)" = 200 ]'
ok "loopback only"                         '[ "$(ss -Hltn "sport = :8696" | awk "{print \$4}")" = 127.0.0.1:8696 ]'
run sh $L/uninstall.sh --yes; ok "removed again" '[ $code = 0 ] && [ ! -e $C ]'
rm -rf "$bad"; echo "passed $pass, failed $fail"; [ $fail = 0 ]
