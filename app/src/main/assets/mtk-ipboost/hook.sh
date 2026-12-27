# mtk-ipboost :: hook.sh
# Carregado pelo opencode-infinite.sh (linha injetada pelo install.sh)
# DEPOIS de todas as funcoes do launcher e ANTES do bloco de entry.
# Rejeita os originais com prefixo ipb_orig_* e troca o motor de IP.

[ -n "${IPB_HOOK_LOADED:-}" ] && return 0
IPB_HOOK_LOADED=1

_ipb_hook_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
export IPB_LIB="${IPB_LIB:-$_ipb_hook_dir/lib}"
export IPB_HOME="${MTK_IPBOOST_HOME:-$HOME/.config/mtk-ipboost}"
export IPB_STATE="${MTK_IPBOOST_STATE:-$HOME/.local/share/mtk-ipboost}"
export IPB_CONF="$IPB_HOME/mtk-ipboost.conf"
export IPB_LOG="$IPB_STATE/ipboost.log"
export IPB_CLI="${IPB_CLI:-$IPB_HOME/bin/mtk-ip}"

# shellcheck source=/dev/null
for _f in core pool warp proxy tor hunt; do . "$IPB_LIB/$_f.sh"; done
unset _f _ipb_hook_dir

ipb_conf_load
[ "${IPB_ENABLED:-1}" = 1 ] || return 0
ipb_warp_paths

ipb_keep_orig() {
  local name=$1 def
  declare -F "$name" >/dev/null 2>&1 || return 0
  def=$(declare -f "$name" 2>/dev/null) || return 0
  eval "ipb_orig_${name}() $(printf '%s\n' "$def" | tail -n +2)"
}

for _fn in warp_up warp_rotate warp_check egress_up egress_rotate trace_get current_ip same_ip ip_key \
           gateway_ok proxy_pick tor_start tor_stop tor_check tor_rotate hunt_new hot_rotate_once hot_rotate_worker; do
  ipb_keep_orig "$_fn"
done
unset _fn

# ---------------------------------------------------------------- overrides
trace_get() { ipb_trace "${PROXY_URL:-}"; }
current_ip() { ipb_current_ip "${PROXY_URL:-}"; }
same_ip() { [ -n "${1:-}" ] && [ -n "${2:-}" ] && [ "$(ipb_ip_key "$1")" = "$(ipb_ip_key "$2")" ]; }
ip_key() { ipb_ip_key "${1:-}"; }
gateway_ok() { ipb_gateway_ok "${PROXY_URL:-}"; }
proxy_pick() { ipb_proxy_pick; }

egress_up() { ipb_egress_up; }
egress_rotate() { ipb_egress_rotate; }
warp_up() { ipb_warp_up; }
warp_rotate() { ipb_warp_rotate; }

tor_start() { ipb_tor_start; }
tor_stop() { ipb_tor_stop; }
tor_check() { ipb_tor_check; }
tor_rotate() { ipb_tor_rotate; }

hunt_new() { ipb_hunt_new; }
hot_rotate_once() { ipb_hot_rotate_once; }
hot_rotate_worker() { ipb_hot_rotate_worker; }

ipb_log "hook carregado v$IPB_VERSION (engine=$IPB_ENGINE warp=$([ -x "$IPB_WIREPROXY" ] && echo on || echo off))"
return 0
