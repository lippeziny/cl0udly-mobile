#!/bin/bash
# Long-lived holder inside proot: keeps wireproxy / switchboard / tor alive
# (proot --kill-on-exit only kills tracees of its own session).
export HOME=/root
export PATH="/root/.local/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
D=/tmp/cl0udly-egress
mkdir -p "$D"
# A new holder starts clean: commands queued by a previous holder that died (e.g. the app was killed
# mid-swap) must not run now, out of order, and override the route we are about to bring up.
rm -f "$D"/*.cmd "$D"/*.cmd.tmp "$D"/*.out "$D"/*.out.tmp "$D"/*.rc "$D"/*.rc.tmp 2>/dev/null
cd /root || exit 1
while true; do
  shopt -s nullglob
  for f in "$D"/*.cmd; do
    [ -e "$f" ] || continue
    b=${f%.cmd}
    id=${b##*/}
    cd /root
    bash "$f" > "$D/$id.out.tmp" 2>&1
    rc=$?
    rm -f "$f"
    mv -f "$D/$id.out.tmp" "$D/$id.out"
    printf '%s\n' "$rc" > "$D/$id.rc.tmp"
    mv -f "$D/$id.rc.tmp" "$D/$id.rc"
    cd /root
  done
  sleep 0.15
done
