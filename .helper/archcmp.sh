#!/bin/bash
# Starts the app four times and says whether the app itself survives, and what it logged.
pacman -Syu --noconfirm --needed xorg-server-xvfb xorg-xwininfo procps-ng ttf-dejavu >/dev/null 2>&1
pacman -U --noconfirm /dist/*arch-x86_64.pkg.tar.zst >/dev/null 2>&1
useradd -m tester; Xvfb :9 -screen 0 1400x900x24 >/dev/null 2>&1 & sleep 2
for n in 1 2 3 4; do
  su tester -c 'DISPLAY=:9 SKIKO_RENDER_API=SOFTWARE_COMPAT exec /opt/ringmaster/bin/ringmaster' > /tmp/a.log 2>&1 & 
  sleep 25; a=$(pgrep -u tester -x ringmaster | tr '\n' ' '); t=$(grep -c 'terminate called' /tmp/a.log); sleep 10; b=$(pgrep -u tester -x ringmaster | tr '\n' ' ')
  w=$(DISPLAY=:9 xwininfo -root -tree 2>/dev/null | grep -ci '"ringmaster')
  echo "$(pacman -Q ringmaster) start $n: app pid at 25 s [$a] at 35 s [$b] windows $w, abort lines $t"; [ "$n" != 1 ] || { ps -u tester -o pid,ppid,stat,comm; head -c 1500 /tmp/a.log; }
  pkill -u tester; sleep 3
done
