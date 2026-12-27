# mtk-ipboost :: hunt.sh
# cacada de IP melhorada: conjunto de IPs ja' vistos (nao so' o anterior),
# lista de queimados do probe compartilhada entre sessoes, verificacao de
# TLS no gateway, alvo por pais/prefixo e rotacao que tenta endpoint e
# identidade. Substitui hunt_new, hot_rotate_worker e egress_* do launcher.

ipb_egress_rotate() {
  PROXY_URL=""
  case "${EGRESS:-NONE}" in
    WARP) ipb_warp_rotate; local rc=$?; [ "$rc" = 0 ] && PROXY_URL="http://127.0.0.1:${PROXY_PORT:-40000}"; return "$rc";;
    TOR) ipb_tor_rotate && { PROXY_URL="http://127.0.0.1:${TOR_HTTP_PORT:-8118}"; return 0; }; return 1;;
    PROXY) ipb_proxy_pick;;
    *) return 1;;
  esac
}

ipb_egress_up() {
  local t0 rc=1 ms
  PROXY_URL=""; t0=$(ipb_now_ms)
  case "${EGRESS:-NONE}" in
    WARP) ipb_warp_up; rc=$?;;
    TOR) if ipb_tor_start; then PROXY_URL="http://127.0.0.1:${TOR_HTTP_PORT:-8118}"; rc=0; else rc=1; fi;;
    PROXY) ipb_proxy_pick; rc=$?;;
    NONE) rc=0;;
    *) rc=1;;
  esac
  if [ "$rc" != 0 ] || { [ "${EGRESS:-}" != NONE ] && [ -z "$PROXY_URL" ]; }; then return 1; fi
  ms=$(( $(ipb_now_ms) - t0 ))
  printf '%s' "$ms" > "${STATE_DIR:-$HOME/.config/opencode-infinite}/method_$EGRESS.ms" 2>/dev/null || true
  return 0
}

# Le o trace pelo proxy atual ate' dar warp=on (WARP) ou ip= (outros).
ipb_wait_route() { # ipb_wait_route <max_s> ; deixa IPB_W_TRACE/IPB_W_IP/IPB_W_LOC
  local end=$(( SECONDS + ${1:-20} )) t
  IPB_W_TRACE=""; IPB_W_IP=""; IPB_W_LOC=""
  while :; do
    t=$(ipb_trace "${PROXY_URL:-}") || t=""
    if [ -n "$t" ] && ipb_parse_trace <<< "$t" && ipb_route_ok_text "$t"; then
      IPB_W_TRACE=$t; IPB_W_IP=$IPB_T_IP; IPB_W_LOC=$IPB_T_LOC; return 0
    fi
    [ "$SECONDS" -ge "$end" ] && return 1
    sleep 1
  done
}

ipb_hunt_new() {
  local tries interval goal=0 i=1 ip="" prev="" key="" gl="" seen=" " burned=0 broken=0 same=0
  local start same_max maxbroken maxminutes t_end r0 elapsed
  [ "${EGRESS:-NONE}" = NONE ] && { _ipb_say warn 'Egress is NONE - nothing to rotate.'; return 1; }
  if ipb_target_on; then
    goal=1; tries=${TARGET_TRIES:-1}; interval=${TARGET_INTERVAL:-15}
  else
    tries=${ROTATE_TRIES_MAX:-4}; interval=${ROTATE_COOLDOWN:-10}
  fi
  [ -n "${IPB_HUNT_TRIES:-}" ] && tries=$IPB_HUNT_TRIES
  [ -n "${IPB_HUNT_INTERVAL:-}" ] && interval=$IPB_HUNT_INTERVAL
  [[ "$tries" =~ ^[0-9]+$ && "$tries" -ge 1 ]] || tries=1
  [[ "$interval" =~ ^[0-9]+$ ]] || interval=10
  maxminutes=${IPB_HUNT_MINUTES:-${TARGET_MINUTES:-15}}; [[ "$maxminutes" =~ ^[0-9]+$ ]] || maxminutes=15
  start=$(ipb_now)
  prev=$(ipb_current_ip "${PROXY_URL:-}") || prev=""
  [ -n "$prev" ] && { seen=" $(ipb_ip_key "$prev") "; }
  same_max=${IPB_SAME_MAX:-3}; [[ "$same_max" =~ ^[0-9]+$ && "$same_max" -ge 1 ]] || same_max=3
  maxbroken=${PROBE_BROKEN_MAX:-3}; [[ "$maxbroken" =~ ^[0-9]+$ && "$maxbroken" -ge 1 ]] || maxbroken=3
  ipb_log "hunt: inicio egress=${EGRESS} tries=$tries interval=${interval}s goal=$goal alvo=${TARGET_COUNTRY:-}/${TARGET_PREFIX:-} ip_anterior=${prev:-none}"
  while [ "$i" -le "$tries" ]; do
    if [ "$goal" = 1 ]; then
      elapsed=$(( $(ipb_now) - start ))
      if [ "$elapsed" -gt $(( maxminutes * 60 )) ]; then
        _ipb_say warn "target hunt: $maxminutes min is up."
        ipb_rot_log time_up; ipb_log "hunt: tempo esgotado (${elapsed}s)"; return 1
      fi
    fi
    _ipb_say info "$(_ipb_tx 'Rotating') [${i}/${tries}] ..."
    r0=$(ipb_now_ms)
    if ! ipb_egress_rotate; then
      _ipb_say warn "  [$i/$tries] rotation failed"; ipb_rot_log rotate_failed
      i=$((i + 1)); [ "$i" -le "$tries" ] && sleep "$interval"; continue
    fi
    _ipb_say ok "  route up, checking exit IP"
    if ! ipb_wait_route "${WARP_WAIT:-20}"; then
      _ipb_say warn "  [$i/$tries] route did not answer (warp=on missing)"; ipb_rot_log route_down
      i=$((i + 1)); [ "$i" -le "$tries" ] && sleep "$interval"; continue
    fi
    if ! ipb_gateway_ok "${PROXY_URL:-}"; then
      _ipb_say warn "  [$i/$tries] trace ok but TLS to gateway failed"; ipb_rot_log tls_broken
      i=$((i + 1)); [ "$i" -le "$tries" ] && sleep "$interval"; continue
    fi
    ip=$IPB_W_IP; gl=$IPB_W_LOC; key=$(ipb_ip_key "$ip") || key=""
    printf '%s' $(( $(ipb_now_ms) - r0 )) > "${STATE_DIR:-$HOME/.config/opencode-infinite}/method_$EGRESS.ms" 2>/dev/null || true
    _ipb_say ok "  exit IP $ip · $gl"
    ipb_log "hunt: tentativa $i/$tries ip=$ip loc=$gl key=$key"
    if [ -z "$key" ]; then _ipb_say warn '  invalid IP in trace'; ipb_rot_log bad_ip; i=$((i + 1)); sleep "$interval"; continue; fi
    if [[ "$seen" == *" $key "* ]]; then
      same=$((same + 1)); ipb_rot_log same_ip
      _ipb_say warn "  IP already tried in this hunt ($same/$same_max)"
      if [ "$same" -ge "$same_max" ]; then
        _ipb_say err "rotation keeps returning tried IPs ($ip). Stopping."
        ipb_log "hunt: desisti; $same IPs repetidos"; return 1
      fi
      i=$((i + 1)); [ "$i" -le "$tries" ] && sleep "$interval"; continue
    fi
    seen+="$key "; same=0
    if ipb_burn_has "$key"; then
      _ipb_say warn "  IP $ip is burned (probe/limit in the last 24h), rotating again"
      ipb_rot_log burned_known; ipb_seen_log "$key" "$ip" "$gl" rejected_burned
      i=$((i + 1)); [ "$i" -le "$tries" ] && sleep "$interval"; continue
    fi
    if [ "$goal" = 1 ] && ! ipb_target_match "$ip" "$gl"; then
      _ipb_say warn "  target mismatch: got $gl ($ip), want ${TARGET_COUNTRY:-any}/${TARGET_PREFIX:-any}"
      ipb_rot_log "target_mismatch country=$gl"; ipb_seen_log "$key" "$ip" "$gl" target_mismatch
      i=$((i + 1)); [ "$i" -le "$tries" ] && sleep "$interval"; continue
    fi
    PROBE=${PROBE:-0}; PROBE_FORCE=${PROBE_FORCE:-0}
    probe_ip; local p=$?
    if [ "$p" = 0 ]; then
      prev=$ip; ipb_seen_log "$key" "$ip" "$gl" "accepted_$EGRESS"
      ipb_rot_log "accepted country=$gl"
      ipb_log "hunt: aceito ip=$ip loc=$gl (tentativa $i/$tries, $(( $(ipb_now) - start ))s)"
      return 0
    elif [ "$p" = 1 ]; then
      burned=$((burned + 1)); ipb_burn_add "$key" "probe_limit"
      _ipb_say warn '  IP burned by probe; rotating again'
      ipb_rot_log burned
      if [ "${IP_FIND_MAX:-0}" -gt 0 ] && [ "$burned" -ge "${IP_FIND_MAX:-0}" ]; then
        _ipb_say err "burned IP limit reached (${IP_FIND_MAX})."
        ipb_rot_log gave_up_burned; ipb_log "hunt: limite de queimados ${IP_FIND_MAX}"; return 1
      fi
      if [ "$EGRESS" = PROXY ] && [ "$burned" -ge "${PROXY_ROT_MAX:-10}" ]; then
        burned=0
        if [ "${OPT_AUTO:-0}" != 1 ] && declare -F confirm >/dev/null && confirm 'Many burned proxies. Switch this hunt to Tor?'; then
          EGRESS=TOR; _ipb_say ok 'switched to Tor for this run.'
        fi
      fi
    else
      broken=$((broken + 1)); ipb_rot_log probe_failed
      _ipb_say err "  probe failed for a non-limit reason ($broken/$maxbroken)"
      if [ "$broken" -ge "$maxbroken" ]; then
        _ipb_say err 'The probe looks broken. Check Probe model in Settings > Probe.'
        ipb_rot_log gave_up_probe; ipb_log "hunt: probe quebrado"; return 1
      fi
    fi
    i=$((i + 1)); [ "$i" -le "$tries" ] && sleep "$interval"
  done
  ipb_rot_log "gave_up_after_$tries"; ipb_log "hunt: desisti depois de $tries tentativas"
  return 1
}

# pequenos adaptadores para nao depender de funcoes de UI do launcher
_ipb_say() { if declare -F say >/dev/null; then say "$@"; fi; return 0; }
_ipb_tx() { if declare -F tx >/dev/null; then tx "$1"; else printf '%s' "$1"; fi; }
ipb_rot_log() {
  if declare -F rot_log >/dev/null; then rot_log "$@"; return 0; fi
  ipb_log "rot_log: $*"
}

ipb_hot_state_write() {
  if declare -F hot_state_write >/dev/null; then hot_state_write "$@"; return 0; fi
  local f="${HOT_STATE:-$(ipb_oc_state)/hot.state}" tmp ms
  tmp="$f.tmp"
  ms=$(ipb_now_ms)
  { printf 'state=%s\n' "${1:-idle}"; printf 'try=%s\n' "${2:-0}"; printf 'tries=%s\n' "${3:-0}"; printf 'ip=%s\n' "${4:-}"; printf 'at=%s\n' "$(ipb_now)"; printf 'ms=%s\n' "$ms"; printf 'pid=%s\n' "$$"; printf 'msg=%s\n' "${5:-}"; } > "$tmp" 2>/dev/null && mv -f "$tmp" "$f" 2>/dev/null
  return 0
}

ipb_hot_rotate_once() {
  local now flip wait
  now=$(ipb_now); flip=$(cat "${WG:-$HOME/.config/opencode-infinite/warp-wg}/last.flip" 2>/dev/null || echo 0); [[ "$flip" =~ ^[0-9]+$ ]] || flip=0
  if [ $(( now - flip )) -lt 21 ]; then wait=$(( 21 - (now - flip) )); ipb_log "hot: guarda de 20s, aguardando ${wait}s"; sleep "$wait"; fi
  ipb_warp_rotate
}

ipb_hot_rotate_worker() {
  local tries=${ROTATE_TRIES_MAX:-4} cds=${ROTATE_COOLDOWN:-10} i=1 prev="" seen=" " key="" gl="" ip="" t_end
  local broken=0 maxbroken=${PROBE_BROKEN_MAX:-3} same=0 same_max=${IPB_SAME_MAX:-3} start p old_pt
  [[ "$tries" =~ ^[0-9]+$ && "$tries" -ge 1 ]] || tries=4
  [[ "$cds" =~ ^[0-9]+$ ]] || cds=10
  [[ "$maxbroken" =~ ^[0-9]+$ && "$maxbroken" -ge 1 ]] || maxbroken=3
  start=$(ipb_now)
  PROXY_URL="${PROXY_URL:-http://127.0.0.1:${PROXY_PORT:-40000}}"; export PROXY_URL
  export HOT_ROTATE=1
  prev=$(ipb_current_ip "$PROXY_URL") || prev=""
  [ -n "$prev" ] && seen=" $(ipb_ip_key "$prev") "
  ipb_log "hot: ipboost inicio egress=${EGRESS} ip_anterior=${prev:-none} tentativas=$tries"
  while [ "$i" -le "$tries" ]; do
    ipb_hot_state_write rotating "$i" "$tries" "" "trying IP $i/$tries"
    if ! ipb_hot_rotate_once; then
      ipb_log "hot: rotacao falhou (tentativa $i/$tries)"
      ipb_hot_state_write rotating "$i" "$tries" "" "rotation failed"
    else
      if ! ipb_wait_route "${WARP_WAIT:-20}"; then
        ipb_log "hot: rota nova nao respondeu warp=on (tentativa $i/$tries)"
        ipb_hot_state_write rotating "$i" "$tries" "" "route down"
      elif ! ipb_gateway_ok "$PROXY_URL"; then
        ipb_log "hot: rota nova sem TLS no gateway (tentativa $i/$tries)"
        ipb_hot_state_write rotating "$i" "$tries" "" "gateway failed"
      else
        ip=$IPB_W_IP; gl=$IPB_W_LOC; key=$(ipb_ip_key "$ip") || key=""
        if [ -z "$key" ] || [[ "$seen" == *" $key "* ]]; then
          same=$((same + 1)); ipb_log "hot: IP repetido ou invalido ($ip, $same/$same_max)"
          ipb_hot_state_write rotating "$i" "$tries" "" "same IP"
          if [ "$same" -ge "$same_max" ]; then
            ipb_log "hot: desisti; repeticao demais"; ipb_hot_state_write failed "$i" "$tries" "" "same IP repeatedly"; return 1
          fi
        elif ipb_burn_has "$key"; then
          ipb_log "hot: IP ja queimado ($ip); tentando de novo"
          ipb_hot_state_write rotating "$i" "$tries" "" "burned IP"
        else
          seen+="$key "; same=0
          ipb_hot_state_write probing "$i" "$tries" "$ip" "probing $ip"
          ipb_log "hot: IP novo $ip ($gl); testando com uma requisicao descartavel"
          PROBE=${PROBE:-0}; PROBE_FORCE=1; old_pt=${PROBE_TIMEOUT:-}; PROBE_TIMEOUT=${PROBE_TIMEOUT:-60}
          probe_ip; p=$?
          if [ -n "$old_pt" ]; then PROBE_TIMEOUT=$old_pt; else unset PROBE_TIMEOUT; fi
          unset PROBE_FORCE
          if [ "$p" = 0 ]; then
            ipb_seen_log "$key" "$ip" "$gl" hot_accepted
            ipb_hot_state_write ok "$i" "$tries" "$ip" "clean identity"
            ipb_log "hot: IP $ip aprovado no probe (tentativa $i/$tries, $(( $(ipb_now) - start ))s)"
            return 0
          elif [ "$p" = 1 ]; then
            ipb_burn_add "$key" "hot_probe_limit"
            ipb_log "hot: IP $ip ja queimado no limite; trocando de novo"
            ipb_hot_state_write rotating "$i" "$tries" "" "burned IP"
          else
            broken=$((broken + 1)); ipb_log "hot: probe falhou por outro motivo (rc=$p, $broken/$maxbroken)"
            ipb_hot_state_write rotating "$i" "$tries" "" "probe failed"
            if [ "$broken" -ge "$maxbroken" ]; then
              ipb_log "hot: probe parece quebrado; parando"
              ipb_hot_state_write failed "$i" "$tries" "" "probe broken"; return 1
            fi
          fi
        fi
      fi
    fi
    i=$((i + 1)); [ "$i" -le "$tries" ] && sleep "$cds"
  done
  ipb_log "hot: desisti depois de $tries tentativas"
  ipb_hot_state_write failed "$tries" "$tries" "" "no clean IP after $tries tries"
  return 1
}
