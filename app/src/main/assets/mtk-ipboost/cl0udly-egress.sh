#!/bin/bash
# cl0udly egress driver: runs mtk-ipboost up/rotate without the MTK launcher.
# usage: cl0udly-egress.sh <up|rotate|burn|status> [warp|tor|proxy|ip]
cmd="${1:-up}"
eg="${2:-warp}"

export HOME=/root
export TOR_SOCKS_PORT=9150 TOR_HTTP_PORT=8218 IPB_TOR_CTRL_PORT=9151
export PATH="/root/.local/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
export MTK_IPBOOST_HOME=/root/.config/mtk-ipboost
export MTK_IPBOOST_STATE=/root/.local/share/mtk-ipboost
export IPB_HOME="$MTK_IPBOOST_HOME" IPB_STATE="$MTK_IPBOOST_STATE"
IPB_LIB_DIR="$IPB_HOME/lib"
export IPB_LIB="$IPB_LIB_DIR"
export IPB_CONF="$IPB_HOME/mtk-ipboost.conf" IPB_LOG="$IPB_STATE/ipboost.log"
export IPB_CLI="$IPB_HOME/bin/mtk-ip"
mkdir -p "$IPB_STATE" "$IPB_HOME" "$HOME/.local/bin" /root/.config/opencode-infinite/warp-wg 2>/dev/null || true

for f in core pool warp proxy tor hunt; do
  [ -f "$IPB_LIB/$f.sh" ] && . "$IPB_LIB/$f.sh"
done
ipb_conf_load

# stubs normally provided by the Mobile TK launcher
say() { local l="${1:-info}"; shift || true; printf '[%s] %s\n' "$l" "$*"; }
tx() { printf '%s' "${1:-}"; }
probe_ip() { return 2; }
load_cfg() { :; }

STATE_DIR=/root/.config/opencode-infinite
PROXY_PORT=$(ipb_conf_get "$STATE_DIR/config.env" PROXY_PORT 40000)
[[ $PROXY_PORT =~ ^[0-9]+$ ]] || PROXY_PORT=40000
export PROXY_PORT
EGRESS=$(ipb_conf_get "$STATE_DIR/config.env" OC_EGRESS_DEFAULT WARP)
case "$(printf '%s' "$eg" | tr 'A-Z' 'a-z')" in
  warp) EGRESS=WARP ;;
  tor) EGRESS=TOR ;;
  proxy) EGRESS=PROXY ;;
esac
export EGRESS

# Reuses the slot/profile already on disk after the app is reopened, so the exit IP stays the same
# until a limit really needs a new one.
cl0udly_warp_restore() {
  local cur s tr ftr i pub
  ipb_warp_paths
  ipb_sync_port >/dev/null 2>&1 || true
  pub=${PROXY_PORT:-40200}
  cur=$(ipb_cur_slot)
  for s in "$cur" a b; do
    [ -n "$s" ] || continue
    [ -s "$(ipb_slot_conf "$s")" ] || continue
    ipb_front_start || return 1
    ipb_slot_launch "$s" || continue
    tr=""
    for i in 1 2 3 4 5 6 7 8 9 10; do
      sleep 0.4
      ipb_slot_running "$s" || break
      tr=$(ipb_slot_trace "$s") || tr=""
      printf '%s\n' "$tr" | grep -qE '^warp=(on|plus)' && break
    done
    if printf '%s\n' "$tr" | grep -qE '^warp=(on|plus)'; then
      if [ "$s" != "$cur" ]; then
        printf '%s\n' "$s" > "$WG/backend.cur"
        ipb_front_stop; ipb_front_start || true
      fi
      sleep 0.3
      ftr=$(ipb_front_trace 2>/dev/null) || ftr=""
      if printf '%s\n' "$ftr" | grep -qE '^warp=(on|plus)' && ipb_gateway_ok "http://127.0.0.1:$pub"; then
        ipb_write_validated "$ftr" || true
        PROXY_URL="http://127.0.0.1:$pub"
        return 0
      fi
    fi
    ipb_slot_stop "$s" 2>/dev/null || true
  done
  return 1
}

case "$cmd" in
  up|rotate)
    PROXY_URL=""
    if [ "$cmd" = up ]; then
      if [ "$EGRESS" = WARP ] && cl0udly_warp_restore; then rc=0; else ipb_egress_up; rc=$?; fi
    else
      ipb_egress_rotate; rc=$?
    fi
    printf 'PROXY_URL=%s\n' "${PROXY_URL:-}"
    exit "$rc"
    ;;
  helper-up)
    # Lane de helpers: segunda saida WARP com IP proprio, no slot que a rota principal nao usa.
    PROXY_URL=""
    if [ "$EGRESS" = WARP ] && ipb_helper_start "${3:-}"; then rc=0; else rc=$?; fi
    exit "$rc"
    ;;
  helper-stop)
    ipb_helper_stop
    exit 0
    ;;
  lane-up)
    # Lane de chat: um slot WARP dedicado (c1, c2) com IP proprio. $3=nome da lane, $4..=IPs a evitar.
    PROXY_URL=""
    name="${3:-}"
    if [ "$EGRESS" = WARP ] && [ -n "$name" ] && shift 3 && ipb_lane_start "$name" "$@"; then rc=0; else rc=1; fi
    exit "$rc"
    ;;
  lane-stop)
    ipb_lane_stop "${3:-}"
    exit $?
    ;;
  burn)
    arg="${2:-}"
    k=$(ipb_ip_key "$arg" 2>/dev/null || true)
    ipb_burn_add "${k:-$arg}" manual
    exit 0
    ;;
  status)
    printf 'PROXY_URL=%s\n' "http://127.0.0.1:${PROXY_PORT}"
    exit 0
    ;;
  *)
    exit 2
    ;;
esac
