#!/bin/bash
# TEST ONLY. Builds two versions that trust a key made here, then updates one to the other in this container.
set -uo pipefail
os=$1; A=0.40.1; B=0.40.2; T=/updtest; fails=0
result() { echo "RESULT $1: $2"; [ "$1" = PASS ] || fails=$((fails + 1)); }
mkdir -p $T /pkgs; chmod 777 $T
openssl genpkey -algorithm ed25519 -out /pkgs/key.pem
pub=$(openssl pkey -in /pkgs/key.pem -pubout -outform DER | base64 -w0)
git config --global --add safe.directory "$PWD"
git apply --ignore-whitespace .helper/updtest/test.patch || { echo "RESULT FAIL: patch"; exit 1; }
sed -i "s|@TESTKEY@|$pub|" core/src/main/kotlin/local/ringleader/core/ReleaseKeys.kt
chmod +x gradlew
D=desktop/src/main/kotlin/local/ringleader/desktop/DesktopUpdateRun.kt; L=local.ringleader.core.UpdTest.log
sed -i 's/\r$//' $D
sed -i "s|launch.onSuccess { resident.quit() }.onFailure { error ->|&\n                $L(\"start failed: \" + error.stackTraceToString().take(700))|" $D
sed -i "s|    val expected = helper.resolve(installed.image.relativize(installed.launcher))|&\n    $L(\"finish: self=\" + updateLauncher() + \" expected=\" + expected + \" up=\" + generateSequence(ProcessHandle.current()) { it.parent().orElse(null) }.map { it.pid().toString() + \":\" + it.info().command().orElse(\"?\") }.toList())|" $D
git diff $D | grep '^+' ; [ "$(grep -c UpdTest $D)" = 2 ] || { echo "RESULT FAIL: probe"; exit 1; }
case $os in
  debian) id=debian-13-amd64-deb; suffix=debian-13-amd64.deb; task=packageDeb ;;
  ubuntu) id=ubuntu-26.04-amd64-deb; suffix=ubuntu-26.04-amd64.deb; task=packageDeb ;;
  fedora) id=fedora-45-x86_64-rpm; suffix=fedora-45-x86_64.rpm; task=packageRpm ;;
  arch) id=arch-x86_64-pkg; suffix=arch-x86_64.pkg.tar.zst; task=createDistributable; useradd -m builder ;;
esac
for v in $A $B; do
  sed -i "s/^\(allprojects.*version = \)\"[0-9.]*\"/\1\"$v\"/" build.gradle.kts
  ./gradlew ":desktop:$task" --console=plain > build-$v.log 2>&1 || { tail -n 30 build-$v.log; echo "RESULT FAIL: build $v"; exit 1; }
  out=desktop/build/compose/binaries/main
  case $os in
    debian|ubuntu) f=$out/deb/ringmaster_${v}_amd64.deb; sh packaging/linux/fix-desktop-entry.sh --deb "$f" >/dev/null ;;
    fedora) f=$(echo $out/rpm/ringmaster-$v-*.x86_64.rpm); sh packaging/linux/fix-desktop-entry.sh --rpm "$f" >/dev/null 2>&1 ;;
    arch)
      tar -C $out/app -czf packaging/arch/ringmaster-app.tar.gz ringmaster
      cp LICENSE NOTICE packaging/arch/; cp desktop/icons/ringmaster.png packaging/arch/ringmaster.png; chown -R builder packaging/arch
      su builder -c "cd packaging/arch && RINGMASTER_VERSION=$v makepkg --nodeps --noconfirm -f -C" > /tmp/makepkg.log 2>&1 || tail /tmp/makepkg.log
      f=$(echo packaging/arch/ringmaster-$v-*-x86_64.pkg.tar.zst) ;;
  esac
  cp "$f" "/pkgs/ringmaster-$v-$suffix" || { echo "RESULT FAIL: package $v"; exit 1; }
done
pkg=ringmaster-$B-$suffix; url=https://github.com/primary-null/RingMASTER/releases/download/v$B/$pkg
printf '{"schema":1,"channel":"stable","version":"%s","published":"%s","notes":"Updater test build.","assets":[{"platform":"%s","url":"%s","sha256":"%s","size":%s}]}' \
  $B "$(date -u +%Y-%m-%dT%H:%M:%SZ)" $id "$url" "$(sha256sum /pkgs/$pkg | cut -d' ' -f1)" "$(stat -c %s /pkgs/$pkg)" > $T/ringmaster-update.json
openssl pkeyutl -sign -rawin -inkey /pkgs/key.pem -in $T/ringmaster-update.json | base64 -w0 > $T/ringmaster-update.json.sig
cp /pkgs/$pkg $T/; chmod 644 $T/*

version() { case $os in debian|ubuntu) dpkg-query -W -f='${Version}' ringmaster ;; fedora) rpm -q --qf '%{VERSION}' ringmaster ;; arch) pacman -Q ringmaster | cut -d' ' -f2 ;; esac 2>/dev/null | cut -d- -f1; }
reset() {
  pkill -u tester; sleep 1; su tester -c 'rm -rf ~/.cache/ring* ~/.config/ring*'
  case $os in
    debian|ubuntu) export DEBIAN_FRONTEND=noninteractive; apt-get purge -y -qq ringmaster; apt-get install -y -qq "/pkgs/ringmaster-$A-$suffix" ;;
    fedora) dnf -y -q remove ringmaster; dnf -y -q install "/pkgs/ringmaster-$A-$suffix" ;;
    arch) pacman -R --noconfirm ringmaster; pacman -U --noconfirm "/pkgs/ringmaster-$A-$suffix" ;;
  esac > /tmp/reset.log 2>&1
  [ "$(version)" = $A ] || { tail /tmp/reset.log; echo "RESULT FAIL: could not install $A"; exit 1; }
}
cli() { timeout 240 su tester -c "/opt/ringmaster/bin/ringmaster --update $1" > /tmp/cli.log 2>&1 < /dev/null; code=$?; tr '\r' '\n' < /tmp/cli.log | grep -vE 'MiB of|^ *$' | sed 's/^/    /'; }
expect() { if [ "$code" = "$2" ] && [ "$(version)" = "$3" ]; then result PASS "$1 (exit $code, $(version))"; else result FAIL "$1 (exit $code, $(version); wanted $2, $3)"; fi; }

useradd -m tester
mkdir -p /run/dbus /etc/polkit-1/rules.d; dbus-uuidgen --ensure; dbus-daemon --system --fork
polkit() { pkill -x polkitd; sleep 1; "$(ls /usr/lib/polkit-1/polkitd /usr/libexec/polkitd /usr/lib/polkitd 2>/dev/null | head -n 1)" --no-debug >/tmp/polkit.log 2>&1 & sleep 2; }
polkit

cat > /etc/polkit-1/rules.d/49-test.rules <<'R'
polkit.addRule(function(action, subject) {
  if (action.id == "org.freedesktop.policykit.exec" && subject.user == "tester") return polkit.Result.YES;
});
R
chmod 644 /etc/polkit-1/rules.d/49-test.rules; polkit

reset; touch $T/autodrive; echo "links: $(find /opt/ringmaster -type l ! -path "*/legal/*" -printf "%P -> %l; " | head -c 900)"; find /opt/ringmaster ! -readable | head -5; rm -f $T/log.txt
Xvfb :9 -screen 0 1400x900x24 >/dev/null 2>&1 & sleep 2
su tester -c 'DISPLAY=:9 SKIKO_RENDER_API=SOFTWARE_COMPAT /opt/ringmaster/bin/ringmaster' > /tmp/app.log 2>&1 &
for _ in $(seq 1 30); do sleep 2; grep -qE 'notes shown|failed|Failed|no installer' $T/log.txt 2>/dev/null && break; done
ps -eo pid,ppid,stat,args --forest | grep -i ringmaster | cut -c1-160 | head; sleep 8; sed 's/^/    /' $T/log.txt
if [ "$(version)" = $B ] && grep -q "app started version=$B" $T/log.txt && [ "$(grep -c 'notes shown' $T/log.txt)" = 1 ] && pgrep -u tester -f /opt/ringmaster >/dev/null
then result PASS "in-app update installed, reopened as $B and showed the notes once"; else result FAIL "in-app update ($(version))"; tail -n 20 /tmp/app.log; fi
su tester -c 'ls ~/.cache/ringmaster/updates ~/.cache/ring-leader/updates 2>/dev/null' | sed 's/^/    left in cache: /'
job=$(ls -d /home/tester/.cache/ring-leader/updates/*/ | head -n 1); app=$(pgrep -u tester -x ringmaster | tail -n 1)
echo "EXP app pid $app env: $(tr '\0' '\n' < /proc/$app/environ | grep -iE 'jpack|LD_|JAVA|JDK' | tr '\n' ' ')"
echo "EXP launcher owned: $(pacman -Qo /opt/ringmaster/bin/ringmaster) cores: $(cat /proc/sys/kernel/core_pattern)"
cat > /tmp/exp.sh <<X
cd ${job}finisher; export DISPLAY=:9 SKIKO_RENDER_API=SOFTWARE_COMPAT
try() { n=\$1; shift; timeout 15 "\$@" > /tmp/e.\$n 2>&1; echo "EXP \$n exit \$? \$(head -c 260 /tmp/e.\$n | tr '\n' '|')"; }
for k in 1 2 3; do try help\$k ./bin/ringmaster --update --help; done
try jp env _JPACKAGE_LAUNCHER=/opt/ringmaster/bin/ringmaster ./bin/ringmaster --update --help
xargs -0 env -i < /proc/$app/environ > /dev/null 2>&1
while IFS= read -r -d '' kv; do export "\$kv"; done < /proc/$app/environ
try appenv ./bin/ringmaster --update --help
try null sh -c './bin/ringmaster --update --help > /dev/null 2>&1; echo code \$?'
timeout 20 strace -f -o /tmp/st -e trace=process,signal,openat ./bin/ringmaster --update --help > /dev/null 2>&1; echo "EXP strace exit \$?"
grep -E 'exit_group|SIG(ABRT|SEGV)|execve|wait4|libapplauncher|\.cfg' /tmp/st | grep -v ENOENT | cut -c1-170 | head -n 24
X
chmod 755 /tmp/exp.sh; su tester -c 'bash /tmp/exp.sh'
echo "TOTAL $fails failed"; [ $fails = 0 ]
