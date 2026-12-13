#!/bin/bash
# 1: install the previous public version and this one in a bare container, showing the full error.
# 2: install this one where a desktop's menu folder exists, as on any real desktop, then run the normal check.
cd /dist
export DEBIAN_FRONTEND=noninteractive
apt-get update -qq
apt-get install -y -qq --no-install-recommends curl ca-certificates >/dev/null 2>&1
new=$(ls ./*-amd64.deb); old=$(basename "$new" | sed 's/0\.27\.4/0.27.2/')
curl -sfL -o "/tmp/$old" "https://github.com/primary-null/RingMASTER/releases/download/v0.27.2/$old" || echo "old download failed"
echo "--- bare 0.27.2"; apt-get install -y -qq --no-install-recommends "/tmp/$old" 2>&1 | grep -vE '^(Selecting|Preparing|Unpacking|Setting up lib|debconf|\(Reading)' | tail -n 8
apt-get purge -y -qq ringmaster >/dev/null 2>&1; dpkg --purge --force-all ringmaster >/dev/null 2>&1
echo "--- bare 0.27.4"; apt-get install -y -qq --no-install-recommends "$new" 2>&1 | grep -vE '^(Selecting|Preparing|Unpacking|debconf|\(Reading)' | tail -n 8
dpkg -s ringmaster | grep Status
dpkg --purge --force-all ringmaster >/dev/null 2>&1
echo "--- with menu folder 0.27.4"
mkdir -p /usr/share/desktop-directories
bash /helper/linux.sh "$1" 2>&1 | tail -n 15
exit "${PIPESTATUS[0]}"
