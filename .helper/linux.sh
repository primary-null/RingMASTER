#!/bin/bash
# Installs one package in a clean container, starts the app on a virtual screen, checks its window, removes it.
set -euo pipefail
cd /dist
case "$1" in
  debian|ubuntu)
    export DEBIAN_FRONTEND=noninteractive
    apt-get update -qq
    apt-get install -y -qq --no-install-recommends xvfb x11-utils xauth procps fonts-dejavu-core gnome-menus >/dev/null
    if [ "$1" = debian ]; then f=$(ls ./*debian-13-amd64.deb); else f=$(ls ./*ubuntu-26.04-amd64.deb); fi
    apt-get install -y -qq --no-install-recommends "$f" 2>&1 | tail -n 12
    ver=$(dpkg-query -W -f='${Version}' ringmaster); remove="apt-get purge -y -qq ringmaster" ;;
  fedora)
    dnf -y -q install xorg-x11-server-Xvfb xwininfo procps-ng dejavu-sans-fonts >/dev/null
    dnf -y -q install ./*fedora-45-x86_64.rpm >/dev/null
    ver=$(rpm -q --qf '%{VERSION}' ringmaster); remove="dnf -y -q remove ringmaster" ;;
  arch)
    pacman -Syu --noconfirm --needed xorg-server-xvfb xorg-xwininfo procps-ng ttf-dejavu >/dev/null
    pacman -U --noconfirm ./*arch-x86_64.pkg.tar.zst >/dev/null
    ver=$(pacman -Q ringmaster | cut -d' ' -f2); remove="pacman -R --noconfirm ringmaster" ;;
esac
useradd -m tester
Xvfb :9 -screen 0 1400x900x24 >/dev/null 2>&1 &
sleep 2
su tester -c 'DISPLAY=:9 SKIKO_RENDER_API=SOFTWARE_COMPAT /opt/ringmaster/bin/ringmaster' > /tmp/app.log 2>&1 &
win=
for _ in $(seq 1 30); do
  sleep 2
  win=$(DISPLAY=:9 xwininfo -root -tree 2>/dev/null | grep -i '"ringmaster' | head -n 1 || true)
  [ -z "$win" ] || break
done
sleep 10
if [ -z "$win" ] || ! pgrep -u tester -f /opt/ringmaster >/dev/null; then
  echo "RESULT failed: no window or app exited"; tail -n 40 /tmp/app.log; exit 1
fi
errors=$(grep -ciE 'exception|fatal' /tmp/app.log || true)
pkill -u tester || true; sleep 2
$remove >/dev/null
[ ! -e /opt/ringmaster/bin/ringmaster ]
grep -iE "exception|fatal" /tmp/app.log | head -n 5 || true
echo "RESULT installed $ver, window:$(echo "$win" | tr -s ' '), still running after 10 s, log error lines: $errors, removed cleanly"
