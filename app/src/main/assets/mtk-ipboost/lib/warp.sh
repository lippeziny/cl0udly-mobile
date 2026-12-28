# mtk-ipboost :: warp.sh
# Motor WARP melhorado. Mantem o contrato do warp-cli do app:
#   $WG/proxy.port, backend.cur, wireproxy.{a,b}.conf/.pid/.log,
#   slot_{a,b}.port, validated, last.flip, connect.lock, used64
# Diferenca principal: troca de endpoint em paralelo E, se nenhum endpoint
# render um /64 novo, troca a IDENTIDADE (perfil wgcf da piscina).

ipb_warp_paths() {
  WG="${WG:-$HOME/.config/opencode-infinite/warp-wg}"
  IPB_WGCF="${IPB_WGCF:-$HOME/.local/bin/wgcf}"
  IPB_WIREPROXY="${IPB_WIREPROXY:-$HOME/.local/bin/wireproxy}"
  IPB_SWITCHBOARD="${IPB_SWITCHBOARD:-$HOME/.config/opencode-infinite/bin/oc-switchboard}"
  IPB_WARP_SLOT_A_PORT=""
  IPB_WARP_SLOT_B_PORT=""
  [ -f "$WG/slot_a.port" ] && IPB_WARP_SLOT_A_PORT=$(tr -d '[:space:]' < "$WG/slot_a.port" 2>/dev/null)
  [ -f "$WG/slot_b.port" ] && IPB_WARP_SLOT_B_PORT=$(tr -d '[:space:]' < "$WG/slot_b.port" 2>/dev/null)
  [[ "$IPB_WARP_SLOT_A_PORT" =~ ^[0-9]+$ ]] || IPB_WARP_SLOT_A_PORT=40011
  [[ "$IPB_WARP_SLOT_B_PORT" =~ ^[0-9]+$ ]] || IPB_WARP_SLOT_B_PORT=40012
}

# Resolve o oc-switchboard: binario Go do app ou, se so' houver o JS, node.
ipb_front_resolve() {
  local bin js
  IPB_FRONT_CMD=()
  if [ -n "${IPB_SWITCHBOARD:-}" ] && [ -x "$IPB_SWITCHBOARD" ]; then
    IPB_FRONT_CMD=("$IPB_SWITCHBOARD"); return 0
  fi
  for bin in "$HOME/.config/opencode-infinite/bin/oc-switchboard" "$HOME/.local/bin/oc-switchboard" "/usr/local/bin/oc-switchboard"; do
    [ -x "$bin" ] && { IPB_SWITCHBOARD="$bin"; IPB_FRONT_CMD=("$bin"); return 0; }
  done
  for js in "$HOME/.config/opencode-infinite/bin/oc-switchboard.js" "/usr/local/bin/oc-switchboard.js"; do
    if [ -f "$js" ] && command -v node >/dev/null 2>&1; then
      IPB_SWITCHBOARD="$js"; IPB_FRONT_CMD=(node "$js"); return 0
    fi
  done
  return 1
}

ipb_warp_available() {
  ipb_warp_paths
  ipb_front_resolve || return 1
  [ -x "$IPB_WIREPROXY" ] && command -v curl >/dev/null 2>&1
}

ipb_port_open() { (exec 3<>"/dev/tcp/127.0.0.1/$1") 2>/dev/null; }

ipb_slot_port() {
  local f p
  case "$1" in
    b) printf '%s' "$IPB_WARP_SLOT_B_PORT" ;;
    a) printf '%s' "$IPB_WARP_SLOT_A_PORT" ;;
    *)
      # slots proprios (c1, c2: uma lane de chat em cada): porta em slot_<nome>.port ou o padrao
      f="$WG/slot_$1.port"; p=""
      [ -f "$f" ] && p=$(tr -d '[:space:]' < "$f" 2>/dev/null)
      if ! [[ "$p" =~ ^[0-9]+$ ]]; then case "$1" in c1) p=40021;; c2) p=40022;; *) p="";; esac; fi
      printf '%s' "$p"
      ;;
  esac
}
ipb_slot_conf() { printf '%s' "$WG/wireproxy.$1.conf"; }
ipb_slot_pidf() { printf '%s' "$WG/wireproxy.$1.pid"; }
ipb_slot_log()  { printf '%s' "$WG/wireproxy.$1.log"; }
ipb_cur_slot()  {
  local s=""
  [ -f "$WG/backend.cur" ] && s=$(tr -d '[:space:]' < "$WG/backend.cur" 2>/dev/null)
  [ "$s" = b ] && printf b || printf a
}
ipb_other_slot() { [ "$1" = b ] && printf a || printf b; }

ipb_slot_running() {
  local s=$1 p f; f=$(ipb_slot_pidf "$s"); [ -f "$f" ] || return 1
  p=$(cat "$f" 2>/dev/null); [[ "$p" =~ ^[0-9]+$ ]] || return 1
  kill -0 "$p" 2>/dev/null || return 1
  grep -qa wireproxy "/proc/$p/cmdline" 2>/dev/null || return 1
  grep -qaF "$(ipb_slot_conf "$s")" "/proc/$p/cmdline" 2>/dev/null
}

ipb_slot_trace() { ipb_trace "http://127.0.0.1:$(ipb_slot_port "$1")"; }
ipb_slot_probe() {
  [ -f "$(ipb_slot_log "$1")" ] && grep -qa 'function not implemented' "$(ipb_slot_log "$1")" 2>/dev/null && return 1
  ipb_slot_trace "$1" | grep -qE '^warp=(on|plus)'
}

ipb_slot_stop() {
  local s=$1 p pid f i
  f=$(ipb_slot_pidf "$s")
  if [ -f "$f" ]; then
    p=$(cat "$f" 2>/dev/null)
    if [[ "$p" =~ ^[0-9]+$ ]] && kill -0 "$p" 2>/dev/null; then
      kill "$p" 2>/dev/null
      for i in 1 2 3 4 5; do kill -0 "$p" 2>/dev/null || break; sleep 0.4; done
      kill -9 "$p" 2>/dev/null || true
    fi
    rm -f "$f"
  fi
  # resíduo do mesmo slot (conf path exato)
  for p in /proc/[0-9]*/cmdline; do
    pid=${p#/proc/}; pid=${pid%/cmdline}
    [ "$pid" = "$$" ] && continue
    if { tr '\0' ' ' < "$p"; } 2>/dev/null | grep -qaF "$(ipb_slot_conf "$s")"; then kill "$pid" 2>/dev/null || true; fi
  done
  return 0
}

ipb_slot_launch() {
  local s=$1 c p
  c=$(ipb_slot_conf "$s"); [ -s "$c" ] || return 1
  : > "$(ipb_slot_log "$s")"
  nohup "$IPB_WIREPROXY" -c "$c" >>"$(ipb_slot_log "$s")" 2>&1 </dev/null &
  p=$!; printf '%s\n' "$p" > "$(ipb_slot_pidf "$s")"
  return 0
}

ipb_front_running() {
  local p f="$WG/switchboard.pid"
  [ -f "$f" ] || return 1
  p=$(cat "$f" 2>/dev/null); [[ "$p" =~ ^[0-9]+$ ]] || return 1
  kill -0 "$p" 2>/dev/null || return 1
  grep -qa oc-switchboard "/proc/$p/cmdline" 2>/dev/null
}
ipb_front_stop() { ipb_front_running && kill "$(cat "$WG/switchboard.pid")" 2>/dev/null; rm -f "$WG/switchboard.pid"; return 0; }

ipb_front_start() {
  local pub=${PROXY_PORT:-40000} i
  if ipb_front_running && ipb_port_open "$pub"; then return 0; fi
  ipb_front_resolve || { ipb_log "switchboard ausente (binario e js)"; return 1; }
  ipb_front_stop
  : > "$WG/switchboard.log"
  nohup "${IPB_FRONT_CMD[@]}" "$pub" "$IPB_WARP_SLOT_A_PORT" "$IPB_WARP_SLOT_B_PORT" "$WG/backend.cur" >>"$WG/switchboard.log" 2>&1 </dev/null &
  printf '%s\n' "$!" > "$WG/switchboard.pid"
  for i in $(seq 1 20); do
    if ipb_front_running && ipb_port_open "$pub"; then return 0; fi
    sleep 0.2
  done
  ipb_log "switchboard nao abriu 127.0.0.1:$pub"
  return 1
}

ipb_front_trace() { ipb_trace "http://127.0.0.1:${PROXY_PORT:-40000}"; }

# Porta publica e portas dos slots coerentes com a configuracao do launcher.
ipb_sync_port() {
  local pub=${PROXY_PORT:-40000} old a b
  [[ "$pub" =~ ^[0-9]+$ ]] && [ "$pub" -ge 1 ] && [ "$pub" -le 65535 ] || pub=40000
  PROXY_PORT="$pub"
  mkdir -p "$WG" 2>/dev/null || true
  old=""
  [ -f "$WG/proxy.port" ] && old=$(tr -d '[:space:]*"' < "$WG/proxy.port" 2>/dev/null)
  if [ "$old" != "$pub" ]; then
    printf '%s\n' "$pub" > "$WG/proxy.port"
    [ -n "$old" ] && ipb_front_stop
  fi
  [[ "$IPB_WARP_SLOT_A_PORT" =~ ^[0-9]+$ ]] || IPB_WARP_SLOT_A_PORT=40011
  [[ "$IPB_WARP_SLOT_B_PORT" =~ ^[0-9]+$ ]] || IPB_WARP_SLOT_B_PORT=40012
  [ -f "$WG/slot_a.port" ] || printf '%s\n' "$IPB_WARP_SLOT_A_PORT" > "$WG/slot_a.port"
  [ -f "$WG/slot_b.port" ] || printf '%s\n' "$IPB_WARP_SLOT_B_PORT" > "$WG/slot_b.port"
  a=""; b=""
  [ -f "$WG/slot_a.port" ] && a=$(tr -d '[:space:]' < "$WG/slot_a.port" 2>/dev/null)
  [ -f "$WG/slot_b.port" ] && b=$(tr -d '[:space:]' < "$WG/slot_b.port" 2>/dev/null)
  [[ "$a" =~ ^[0-9]+$ ]] && [ "$a" -ge 1 ] && [ "$a" -le 65535 ] || a=$IPB_WARP_SLOT_A_PORT
  [[ "$b" =~ ^[0-9]+$ ]] && [ "$b" -ge 1 ] && [ "$b" -le 65535 ] || b=$IPB_WARP_SLOT_B_PORT
  case "$a" in 0|"$pub") a=$(( pub + 11 )); [ "$a" -le 65535 ] || a=$(( pub - 11 ));; esac
  if [ "$b" = "$pub" ] || [ "$b" = "$a" ]; then b=$(( a + 1 )); [ "$b" -le 65535 ] || b=$(( a - 1 )); fi
  IPB_WARP_SLOT_A_PORT=$a; IPB_WARP_SLOT_B_PORT=$b
  return 0
}

ipb_make_conf() { # prof ep port out
  local prof=$1 ep=$2 port=$3 out=$4
  cp -f "$prof" "$out" || return 1
  if grep -q '^Endpoint[[:space:]]*=' "$out"; then
    sed -i "s|^Endpoint[[:space:]]*=.*|Endpoint = $ep|" "$out" || return 1
  else
    printf 'Endpoint = %s\n' "$ep" >> "$out"
  fi
  printf '\n[http]\nBindAddress = 127.0.0.1:%s\n' "$port" >> "$out"
  chmod 600 "$out" 2>/dev/null || true
  return 0
}

# ipb_free_port [portas ja' usadas na mesma leva]: porta efemera livre e unica
ipb_free_port() {
  local p start i pp skip
  start=$(( RANDOM % 800 ))
  for i in $(seq 0 799); do
    p=$(( 43000 + ((start + i) % 800) ))
    [ "$p" = "${PROXY_PORT:-40000}" ] && continue
    [ "$p" = "${IPB_WARP_SLOT_A_PORT:-}" ] && continue
    [ "$p" = "${IPB_WARP_SLOT_B_PORT:-}" ] && continue
    skip=0
    for pp in "$@"; do [ "$pp" = "$p" ] && { skip=1; break; }; done
    [ "$skip" = 1 ] && continue
    if ! ipb_port_open "$p"; then printf '%s' "$p"; return 0; fi
  done
  return 1
}

# Mata wireproxy temporario de uma rotacao que morreu no meio.
ipb_cleanup_stale_race() {
  local pid conf
  if [ -f "$IPB_STATE/race.pids" ]; then
    while read -r pid conf; do
      [[ "$pid" =~ ^[0-9]+$ ]] || continue
      if kill -0 "$pid" 2>/dev/null && { tr '\0' ' ' < "/proc/$pid/cmdline"; } 2>/dev/null | grep -qaF "$IPB_STATE/race.tmp/"; then
        kill "$pid" 2>/dev/null || true
      fi
    done < "$IPB_STATE/race.pids"
    : > "$IPB_STATE/race.pids"
  fi
  rm -rf "$IPB_STATE/race.tmp" 2>/dev/null || true
  return 0
}

# ---------------------------------------------------------------- corrida
# ipb_race_with_profile <perfil> <chave_antiga> [allow_used]
# 0 = achou (resultado em $IPB_STATE/race.result, perfil em race.winner.prof)
# 3 = wireproxy morreu com accept4 ENOSYS (bug do proot)
# 1 = nada utilizavel
ipb_race_with_profile() {
  local prof=$1 old_key=${2:-} allow_used=${3:-0}
  local race="$IPB_STATE/race.tmp" race_n=${IPB_ENDPOINT_RACE:-4} wait_s=${IPB_ENDPOINT_SLOT_WAIT:-7}
  local total idx=0 batch=0 enosys=0
  local win_key="" win_ip="" win_loc="" win_colo="" win_ep="" win_warp=""
  local fb_key="" fb_ip="" fb_loc="" fb_colo="" fb_ep="" fb_warp=""
  local oldfb_key="" oldfb_ip="" oldfb_loc="" oldfb_colo="" oldfb_ep="" oldfb_warp=""
  local -a eps=()
  # sondas de slot sao locais e rapidas: sem isso uma leva lenta estoura o wait_s
  local IPB_TRACE_TIMEOUT=2 IPB_TRACE_ONLY_PRIMARY=1
  [ -s "$prof" ] || return 1
  ipb_profile_valid "$prof" || return 1
  rm -rf "$race"; mkdir -p "$race" || return 1
  : > "$IPB_STATE/race.pids"
  mapfile -t eps < <(ipb_endpoints_candidates)
  total=${#eps[@]}
  [ "$total" -gt "${IPB_ENDPOINTS_MAX:-24}" ] && total=${IPB_ENDPOINTS_MAX}
  if [ "$total" -le 0 ]; then rm -rf "$race"; return 1; fi
  while [ "$idx" -lt "$total" ] && [ -z "$win_key" ] && [ "$enosys" = 0 ]; do
    local -a pids=() ports=() epsb=() logs=() valid=()
    local k=0 ep port conf pid j tr
    while [ "$k" -lt "$race_n" ] && [ "$idx" -lt "$total" ]; do
      ep=${eps[$idx]}; idx=$((idx + 1)); k=$((k + 1))
      port=$(ipb_free_port "${ports[@]}") || { ipb_endpoint_bad "$ep"; continue; }
      conf="$race/b$batch-k$k.conf"
      if ! ipb_make_conf "$prof" "$ep" "$port" "$conf"; then ipb_endpoint_bad "$ep"; continue; fi
      "$IPB_WIREPROXY" -c "$conf" >"$race/b$batch-k$k.log" 2>&1 &
      pid=$!
      printf '%s %s\n' "$pid" "$conf" >> "$IPB_STATE/race.pids"
      pids+=("$pid"); ports+=("$port"); epsb+=("$ep"); logs+=("$race/b$batch-k$k.log"); valid+=(0)
    done
    batch=$((batch + 1))
    [ "${#pids[@]}" -gt 0 ] || continue
    local deadline=$(( SECONDS + wait_s ))
    while [ "$SECONDS" -lt "$deadline" ] && [ -z "$win_key" ]; do
      for j in "${!ports[@]}"; do
        [ "$SECONDS" -ge "$deadline" ] && break
        pid=${pids[$j]}
        if ! kill -0 "$pid" 2>/dev/null; then
          if grep -qa 'function not implemented' "${logs[$j]}" 2>/dev/null; then enosys=1; fi
          continue
        fi
        tr=$(ipb_trace "http://127.0.0.1:${ports[$j]}") || continue
        ipb_parse_trace <<< "$tr" || continue
        case "$IPB_T_WARP" in on|plus) ;; *) continue;; esac
        [ -n "$IPB_T_KEY" ] || continue
        valid[$j]=1
        # IPs reservados (outra lane / rota principal): nunca servem de vencedor nem de fallback
        if [ -n "${IPB_AVOID_KEYS:-}" ]; then
          local av skip=0
          for av in $IPB_AVOID_KEYS; do [ -n "$av" ] && [ "$IPB_T_KEY" = "$av" ] && { skip=1; break; }; done
          [ "$skip" = 1 ] && continue
        fi
        if [ -n "$old_key" ] && [ "$IPB_T_KEY" = "$old_key" ]; then
          if [ -z "$oldfb_key" ]; then oldfb_key=$IPB_T_KEY; oldfb_ip=$IPB_T_IP; oldfb_loc=$IPB_T_LOC; oldfb_colo=$IPB_T_COLO; oldfb_ep=${epsb[$j]}; oldfb_warp=$IPB_T_WARP; fi
          continue
        fi
        if ipb_burn_has "$IPB_T_KEY"; then
          if [ "$allow_used" = 1 ] && [ -z "$fb_key" ]; then fb_key=$IPB_T_KEY; fb_ip=$IPB_T_IP; fb_loc=$IPB_T_LOC; fb_colo=$IPB_T_COLO; fb_ep=${epsb[$j]}; fb_warp=$IPB_T_WARP; fi
          continue
        fi
        win_key=$IPB_T_KEY; win_ip=$IPB_T_IP; win_loc=$IPB_T_LOC; win_colo=$IPB_T_COLO; win_ep=${epsb[$j]}; win_warp=$IPB_T_WARP
        break
      done
      [ -n "$win_key" ] && break
      [ "$enosys" = 1 ] && break
      sleep 0.4
    done
    for pid in "${pids[@]}"; do kill "$pid" 2>/dev/null || true; done
    for pid in "${pids[@]}"; do kill -9 "$pid" 2>/dev/null || true; done
    wait "${pids[@]}" 2>/dev/null || true
    # so' marca como ruim o endpoint cuja leva nao produziu trace warp=on;
    # endpoint bom que devolveu o mesmo /64 (conta limitada) continua valido
    if [ -z "$win_key" ] && [ "$enosys" = 0 ]; then
      for j in "${!ports[@]}"; do
        [ "${valid[$j]:-0}" = 1 ] || ipb_endpoint_bad "${epsb[$j]}"
      done
    fi
  done
  : > "$IPB_STATE/race.pids" 2>/dev/null || true
  rm -rf "$race"
  if [ "$enosys" = 1 ]; then
    ipb_log "race: wireproxy morreu com accept4 ENOSYS (proot sem PROOT_NO_SECCOMP=1)"
    return 3
  fi
  if [ -z "$win_key" ] && [ "$allow_used" = 1 ]; then
    if [ -n "$fb_key" ]; then
      win_key=$fb_key; win_ip=$fb_ip; win_loc=$fb_loc; win_colo=$fb_colo; win_ep=$fb_ep; win_warp=$fb_warp
    elif [ -n "$oldfb_key" ]; then
      win_key=$oldfb_key; win_ip=$oldfb_ip; win_loc=$oldfb_loc; win_colo=$oldfb_colo; win_ep=$oldfb_ep; win_warp=$oldfb_warp
    fi
  fi
  [ -n "$win_key" ] || return 1
  ipb_endpoint_good "$win_ep"
  cp -f "$prof" "$IPB_STATE/race.winner.prof" || return 1
  {
    printf 'key=%s\nip=%s\nloc=%s\ncolo=%s\nwarp=%s\nep=%s\n' "$win_key" "$win_ip" "$win_loc" "$win_colo" "$win_warp" "$win_ep"
  } > "$IPB_STATE/race.result"
  return 0
}

ipb_write_validated() { # trace text
  local tr="$1" ip colo tmp="$WG/validated.tmp.$$"
  ip=$(printf '%s\n' "$tr" | sed -n 's/^ip=//p' | head -n1)
  colo=$(printf '%s\n' "$tr" | sed -n 's/^colo=//p' | head -n1)
  [ -n "$ip" ] || return 1
  {
    printf 'at=%s\n' "$(ipb_now)"
    printf 'ip=%s\n' "$ip"
    printf 'colo=%s\n' "$colo"
    printf 'port=%s\n' "${PROXY_PORT:-40000}"
    printf 'mode=status\n'
  } > "$tmp" 2>/dev/null && mv -f "$tmp" "$WG/validated" 2>/dev/null
}

# Sobe o vencedor no slot inativo, troca o backend.cur e confirma no front.
# Rollback para o slot antigo se qualquer etapa falhar.
ipb_promote_winner() {
  local s t old="" i tr ok=0 pub=${PROXY_PORT:-40000} ep prof conf
  local IPB_TRACE_TIMEOUT=4 IPB_TRACE_ONLY_PRIMARY=1
  [ -s "$IPB_STATE/race.result" ] || return 1
  [ -s "$IPB_STATE/race.winner.prof" ] || return 1
  ep=$(ipb_kv_get "$IPB_STATE/race.result" ep "")
  [ -n "$ep" ] || return 1
  prof="$IPB_STATE/race.winner.prof"
  ipb_front_start || return 1
  s=$(ipb_cur_slot)
  if [ -n "$s" ] && ipb_slot_running "$s"; then old=$s; fi
  if [ -n "$s" ]; then t=$(ipb_other_slot "$s"); else t=a; fi
  ipb_slot_stop "$t"
  conf=$(ipb_slot_conf "$t")
  ipb_make_conf "$prof" "$ep" "$(ipb_slot_port "$t")" "$conf" || return 1
  ipb_slot_launch "$t" || return 1
  tr=""
  for i in 1 2 3 4 5 6 7 8 9 10; do
    sleep 0.5
    if ! ipb_slot_running "$t"; then
      grep -qa 'function not implemented' "$(ipb_slot_log "$t")" 2>/dev/null && { ipb_slot_stop "$t"; return 3; }
      break
    fi
    tr=$(ipb_slot_trace "$t") || tr=""
    if printf '%s\n' "$tr" | grep -qE '^warp=(on|plus)'; then break; fi
  done
  if ! printf '%s\n' "$tr" | grep -qE '^warp=(on|plus)'; then
    ipb_slot_stop "$t"; ipb_log "promote: slot $t nao respondeu warp=on"
    return 1
  fi
  printf '%s\n' "$t" > "$WG/backend.cur.tmp" && mv -f "$WG/backend.cur.tmp" "$WG/backend.cur"
  ipb_now > "$WG/last.flip"
  sleep 0.5
  for i in 1 2 3 4 5 6; do
    if ipb_front_running && ipb_port_open "$pub"; then
      tr=$(ipb_front_trace) || tr=""
      printf '%s\n' "$tr" | grep -qE '^warp=(on|plus)' && { ok=1; break; }
    fi
    sleep 0.4
  done
  if [ "$ok" != 1 ]; then
    ipb_front_stop; ipb_front_start || true
    for i in 1 2 3 4 5 6; do
      sleep 0.4
      tr=$(ipb_front_trace) || tr=""
      printf '%s\n' "$tr" | grep -qE '^warp=(on|plus)' && { ok=1; break; }
    done
  fi
  if [ "$ok" != 1 ]; then
    ipb_log "promote: front nao confirmou o slot $t"
    if [ -n "$old" ] && [ "$old" != "$t" ] && ipb_slot_running "$old" && ipb_slot_probe "$old"; then
      printf '%s\n' "$old" > "$WG/backend.cur.tmp" && mv -f "$WG/backend.cur.tmp" "$WG/backend.cur"
      ipb_front_stop; ipb_front_start || true
    fi
    ipb_slot_stop "$t"
    return 1
  fi
  ipb_write_validated "$tr" || true
  if [ -n "$old" ] && [ "$old" != "$t" ]; then
    # o slot antigo nao pode ser parado se a lane de helpers ja' o reocupou (helper.port)
    ( sleep 15; if [ "$(ipb_cur_slot)" != "$old" ] && [ "$(cat "$WG/helper.port" 2>/dev/null)" != "$(ipb_slot_port "$old")" ]; then ipb_slot_stop "$old"; fi ) >/dev/null 2>&1 &
  fi
  return 0
}

# ---------------------------------------------------------------- rotacao
ipb_warp_rotate_locked() {
  local prof="$WG/wgcf-profile.conf" pub=${PROXY_PORT:-40000}
  local mode=${IPB_ENGINE:-hybrid} prev oldkey="" rc idprof="" idbase="" n=0 max=${IPB_IDENTITY_TRIES:-2}
  prev=$(ipb_current_ip "http://127.0.0.1:$pub") || prev=""
  IPB_LAST_PREV_IP="$prev"
  [ -n "$prev" ] && oldkey=$(ipb_ip_key "$prev")
  [ -s "$prof" ] || { ipb_log "warp: perfil ativo ausente"; return 1; }

  # 1) mesma identidade, endpoints em paralelo (rapido, sem throttle)
  if [ "$mode" != identity ]; then
    ipb_race_with_profile "$prof" "$oldkey" 0; rc=$?
    if [ "$rc" = 3 ]; then return 3; fi
    if [ "$rc" = 0 ]; then
      if ipb_promote_winner; then ipb_record_success "endpoint" "$oldkey"; return 0; fi
      ipb_log "warp: endpoint novo nao promoveu; tentando identidade"
    fi
  fi

  # 2) identidades novas da piscina (cada uma = novo wgcf register)
  if [ "$mode" != endpoint ]; then
    while [ "$n" -lt "$max" ]; do
      idprof=$(ipb_pool_pop) || break
      n=$((n + 1)); idbase=${idprof##*/}
      ipb_race_with_profile "$idprof" "$oldkey" 0; rc=$?
      if [ "$rc" = 3 ]; then rm -f "$idprof"; return 3; fi
      if [ "$rc" = 0 ]; then
        cp -f "$prof" "$WG/wgcf-profile.prev" 2>/dev/null || true
        cp -f "$idprof" "$prof" || { ipb_log "warp: falha ao instalar perfil novo"; rm -f "$idprof"; return 1; }
        chmod 600 "$prof" 2>/dev/null || true
        rm -f "$idprof"
        if ipb_promote_winner; then
          ipb_record_success "identity:$idbase" "$oldkey"
          ipb_pool_replenish_bg
          return 0
        fi
        [ -f "$WG/wgcf-profile.prev" ] && cp -f "$WG/wgcf-profile.prev" "$prof"
        ipb_log "warp: promocao falhou com identidade nova; perfil anterior restaurado"
        ipb_pool_replenish_bg
        return 1
      fi
      ipb_log "warp: identidade $idbase nao rendeu /64 novo limpo; descartada"
      rm -f "$idprof"
    done
    # piscina vazia: tenta um registro sincrono, se a janela deixar
    if [ "$n" = 0 ] && ipb_pool_can_register; then
      idprof=$(ipb_pool_generate_one) || idprof=""
      if [ -n "$idprof" ]; then
        idbase=${idprof##*/}
        ipb_race_with_profile "$idprof" "$oldkey" 0; rc=$?
        if [ "$rc" = 3 ]; then rm -f "$idprof"; return 3; fi
        if [ "$rc" = 0 ]; then
          cp -f "$prof" "$WG/wgcf-profile.prev" 2>/dev/null || true
          cp -f "$idprof" "$prof" && chmod 600 "$prof" 2>/dev/null || true
          rm -f "$idprof"
          if ipb_promote_winner; then
            ipb_record_success "identity:$idbase" "$oldkey"
            ipb_pool_replenish_bg
            return 0
          fi
          [ -f "$WG/wgcf-profile.prev" ] && cp -f "$WG/wgcf-profile.prev" "$prof"
          return 1
        fi
        rm -f "$idprof"
      fi
    fi
  fi

  # 3) ultimo recurso: rota viva, mesmo que o IP ja' tenha aparecido
  ipb_log "warp: sem /64 novo limpo; fallback para manter o tunel"
  if ipb_race_with_profile "$prof" "$oldkey" 1; then
    if ipb_promote_winner; then ipb_record_success "fallback" "$oldkey"; return 0; fi
  fi
  ipb_log "warp: rotacao falhou"
  return 1
}

ipb_record_success() { # como, oldkey
  local res="$IPB_STATE/race.result" how=$1 oldkey=${2:-} key ip loc colo ep now
  key=$(ipb_kv_get "$res" key ""); ip=$(ipb_kv_get "$res" ip ""); loc=$(ipb_kv_get "$res" loc "")
  colo=$(ipb_kv_get "$res" colo ""); ep=$(ipb_kv_get "$res" ep ""); now=$(ipb_now)
  ipb_seen_log "$key" "$ip" "$loc" "accepted_${how%%:*}"
  ipb_log "warp: ok how=$how ip=$ip loc=$loc colo=$colo ep=$ep"
  # contrato do warp-cli do app: na troca quente (HOT_ROTATE=1) o /64 que
  # saiu vai para used64 (24h) e para a lista de queimados, uma vez por troca.
  if [ "${HOT_ROTATE:-0}" = 1 ] && [ -n "$oldkey" ] && [ "$oldkey" != "$key" ]; then
    ipb_burn_add "$oldkey" "hot_rotate"
    ipb_used64_add "${IPB_LAST_PREV_IP:-}"
  fi
}

# Substitui warp_rotate do launcher. Retorna 0 com PROXY_URL valido.
ipb_warp_rotate() {
  local rc
  PROXY_URL=""
  if ! ipb_warp_available; then
    if declare -F ipb_orig_warp_rotate >/dev/null; then ipb_orig_warp_rotate; rc=$?; [ "$rc" = 0 ] && PROXY_URL="http://127.0.0.1:${PROXY_PORT:-40000}"; return "$rc"; fi
    return 1
  fi
  ipb_warp_paths; ipb_sync_port || true
  local lock="$WG/connect.lock" max=${IPB_LOCK_WAIT:-90}
  ipb_lock_acquire "$lock" "$max" || { ipb_log "warp: connect.lock ocupado por mais de ${max}s"; return 1; }
  ipb_cleanup_stale_race
  ipb_front_start || { ipb_lock_release "$lock"; return 1; }
  ipb_warp_rotate_locked; rc=$?
  ipb_lock_release "$lock"
  if [ "$rc" = 0 ]; then PROXY_URL="http://127.0.0.1:${PROXY_PORT:-40000}"; fi
  return "$rc"
}

# Substitui warp_up do launcher: garante rota viva (nao rotaciona se ja' ok).
ipb_warp_up() {
  local tr rc pub
  PROXY_URL=""
  if ! ipb_warp_available; then
    if declare -F ipb_orig_warp_up >/dev/null; then ipb_orig_warp_up; return $?; fi
    return 1
  fi
  ipb_warp_paths; ipb_sync_port || true
  pub="http://127.0.0.1:${PROXY_PORT:-40000}"
  tr=$(ipb_trace "$pub") || tr=""
  if printf '%s\n' "$tr" | grep -qE '^warp=(on|plus)' && ipb_gateway_ok "$pub"; then PROXY_URL="$pub"; return 0; fi
  if [ ! -s "$WG/wgcf-profile.conf" ]; then
    ipb_log "warp_up: sem perfil; tentando registro inicial"
    # 1) piscina (ou registro sincrono pela janela)
    local p; p=$(ipb_pool_pop) || p=$(ipb_pool_generate_one) || p=""
    if [ -n "$p" ]; then cp -f "$p" "$WG/wgcf-profile.conf" && chmod 600 "$WG/wgcf-profile.conf" 2>/dev/null; rm -f "$p"; fi
    # 2) sem wgcf/piscina: cai no warp-cli do app se existir
    if [ ! -s "$WG/wgcf-profile.conf" ] && declare -F ipb_orig_warp_up >/dev/null && ipb_orig_warp_up; then
      [ -n "${PROXY_URL:-}" ] || PROXY_URL="$pub"
      return 0
    fi
    [ -s "$WG/wgcf-profile.conf" ] || return 1
  fi
  ipb_warp_rotate; rc=$?
  if [ "$rc" = 0 ] && ipb_gateway_ok "${PROXY_URL:-$pub}"; then
    PROXY_URL="${PROXY_URL:-$pub}"; return 0
  fi
  if declare -F ipb_orig_warp_up >/dev/null && ipb_orig_warp_up; then
    [ -n "${PROXY_URL:-}" ] || PROXY_URL="$pub"
    return 0
  fi
  return 1
}

# ---------------------------------------------------------------- lane de helpers
# Sobe o slot que a rota principal nao esta usando com um endpoint novo (de preferencia um /64
# diferente do IP principal) e o mantem vivo. E' a segunda saida dos helpers/subagentes.
# Uso: ipb_helper_start [ip-principal]; imprime PROXY_URL=http://127.0.0.1:<porta-do-slot>
ipb_helper_start() {
  local mainip="${1:-}" mainkey="" s t prof ep tr i conf lock
  ipb_warp_paths
  ipb_sync_port >/dev/null 2>&1 || true
  lock="$WG/helper.lock"
  ipb_lock_acquire "$lock" 60 || return 1
  prof="$WG/wgcf-profile.conf"
  if [ ! -s "$prof" ]; then ipb_lock_release "$lock"; return 1; fi
  s=$(ipb_cur_slot)
  t=$(ipb_other_slot "$s")
  if [ -z "$mainip" ]; then
    mainip=$(ipb_current_ip "http://127.0.0.1:${PROXY_PORT:-40200}" 2>/dev/null) || mainip=""
  fi
  [ -n "$mainip" ] && mainkey=$(ipb_ip_key "$mainip" 2>/dev/null || true)
  ipb_cleanup_stale_race
  if ! ipb_race_with_profile "$prof" "$mainkey" 1; then
    ipb_log "helper: nenhum endpoint rendeu saida"
    ipb_lock_release "$lock"
    return 1
  fi
  ep=$(ipb_kv_get "$IPB_STATE/race.result" ep "")
  if [ -z "$ep" ] || [ ! -s "$IPB_STATE/race.winner.prof" ]; then
    ipb_lock_release "$lock"
    return 1
  fi
  ipb_slot_stop "$t"
  conf=$(ipb_slot_conf "$t")
  if ! ipb_make_conf "$IPB_STATE/race.winner.prof" "$ep" "$(ipb_slot_port "$t")" "$conf"; then
    ipb_lock_release "$lock"
    return 1
  fi
  ipb_slot_launch "$t" || { ipb_lock_release "$lock"; return 1; }
  tr=""
  for i in 1 2 3 4 5 6 7 8 9 10; do
    sleep 0.5
    if ! ipb_slot_running "$t"; then
      grep -qa 'function not implemented' "$(ipb_slot_log "$t")" 2>/dev/null && break
      continue
    fi
    tr=$(ipb_slot_trace "$t") || tr=""
    printf '%s\n' "$tr" | grep -qE '^warp=(on|plus)' && break
  done
  if ! printf '%s\n' "$tr" | grep -qE '^warp=(on|plus)'; then
    ipb_slot_stop "$t"
    ipb_log "helper: slot $t nao respondeu warp=on"
    ipb_lock_release "$lock"
    return 1
  fi
  printf '%s\n' "$(ipb_slot_port "$t")" > "$WG/helper.port"
  ipb_log "helper: lane no slot $t ($(ipb_slot_port "$t")) ep=$ep"
  PROXY_URL="http://127.0.0.1:$(ipb_slot_port "$t")"
  printf 'PROXY_URL=%s\n' "$PROXY_URL"
  ipb_lock_release "$lock"
  return 0
}

# Para a lane de helpers sem tocar na rota principal.
ipb_helper_stop() {
  local p port cur s
  ipb_warp_paths 2>/dev/null || true
  port=""
  [ -f "$WG/helper.port" ] && port=$(tr -d '[:space:]' < "$WG/helper.port" 2>/dev/null)
  rm -f "$WG/helper.port"
  cur=$(ipb_cur_slot)
  s=$(ipb_other_slot "$cur")
  if [ -n "$port" ] && [ "$port" != "$(ipb_slot_port "$cur")" ]; then
    if [ "$port" = "$(ipb_slot_port "$s")" ]; then ipb_slot_stop "$s"; fi
    # porta desconhecida: nao mata a rota principal, so' limpa o marcador
  else
    ipb_slot_stop "$s"
  fi
  return 0
}

# ---------------------------------------------------------------- lanes de chat
# Cada conversa com o seu IP: uma lane e' um slot WARP dedicado (c1, c2), fora do par a/b da rota
# principal, com endpoint novo que evita o IP principal e o das outras lanes.
# Uso: ipb_lane_start <c1|c2> [ip-ou-chave-a-evitar ...]
# Imprime LANE_NAME=, LANE_IP=, LANE_LOC=, PROXY_URL=; grava $WG/lane_<nome> (key=value).
ipb_lane_start() {
  local name="${1:-}"; shift || true
  local slot="$name" port prof ownkey key ip loc ep conf tr i lock mip av avoid=""
  case "$name" in c1|c2) ;; *) return 2 ;; esac
  ipb_warp_paths
  ipb_sync_port >/dev/null 2>&1 || true
  port=$(ipb_slot_port "$name")
  [[ "$port" =~ ^[0-9]+$ ]] || return 1
  printf '%s\n' "$port" > "$WG/slot_$name.port"
  lock="$WG/lane_$name.lock"
  ipb_lock_acquire "$lock" 60 || return 1
  prof="$WG/wgcf-profile.conf"
  if [ ! -s "$prof" ]; then ipb_lock_release "$lock"; return 1; fi
  ownkey=$(ipb_kv_get "$WG/lane_$name" key "" 2>/dev/null || true)
  mip=$(ipb_current_ip "http://127.0.0.1:${PROXY_PORT:-40200}" 2>/dev/null) || mip=""
  [ -n "$mip" ] && avoid="$avoid $(ipb_ip_key "$mip" 2>/dev/null || true)"
  for av in c1 c2; do
    [ "$av" = "$name" ] && continue
    key=$(ipb_kv_get "$WG/lane_$av" key "" 2>/dev/null || true)
    [ -n "$key" ] && avoid="$avoid $key"
  done
  for av in "$@"; do
    [ -z "$av" ] && continue
    key=$(ipb_ip_key "$av" 2>/dev/null || true)
    avoid="$avoid ${key:-$av}"
  done
  ipb_cleanup_stale_race
  if ! IPB_AVOID_KEYS="$avoid" ipb_race_with_profile "$prof" "$ownkey" 0; then
    if ! IPB_AVOID_KEYS="$avoid" ipb_race_with_profile "$prof" "$ownkey" 1; then
      ipb_log "lane $name: nenhum endpoint rendeu saida"
      ipb_lock_release "$lock"
      return 1
    fi
  fi
  ip=$(ipb_kv_get "$IPB_STATE/race.result" ip "")
  loc=$(ipb_kv_get "$IPB_STATE/race.result" loc "")
  key=$(ipb_kv_get "$IPB_STATE/race.result" key "")
  ep=$(ipb_kv_get "$IPB_STATE/race.result" ep "")
  if [ -z "$ep" ] || [ ! -s "$IPB_STATE/race.winner.prof" ]; then
    ipb_lock_release "$lock"
    return 1
  fi
  ipb_slot_stop "$slot"
  conf=$(ipb_slot_conf "$slot")
  if ! ipb_make_conf "$IPB_STATE/race.winner.prof" "$ep" "$port" "$conf"; then
    ipb_lock_release "$lock"
    return 1
  fi
  ipb_slot_launch "$slot" || { ipb_lock_release "$lock"; return 1; }
  tr=""
  for i in 1 2 3 4 5 6 7 8 9 10; do
    sleep 0.5
    if ! ipb_slot_running "$slot"; then
      grep -qa 'function not implemented' "$(ipb_slot_log "$slot")" 2>/dev/null && break
      continue
    fi
    tr=$(ipb_slot_trace "$slot") || tr=""
    printf '%s\n' "$tr" | grep -qE '^warp=(on|plus)' && break
  done
  if ! printf '%s\n' "$tr" | grep -qE '^warp=(on|plus)'; then
    ipb_slot_stop "$slot"
    ipb_log "lane $name: slot $slot nao respondeu warp=on"
    ipb_lock_release "$lock"
    return 1
  fi
  # o trace manda no IP: o endpoint pode devolver outro /64 do que a corrida viu
  av=$(printf '%s\n' "$tr" | sed -n 's/^ip=//p' | head -n1)
  [ -n "$av" ] && ip="$av"
  av=$(printf '%s\n' "$tr" | sed -n 's/^loc=//p' | head -n1)
  [ -n "$av" ] && loc="$av"
  [ -n "$ip" ] && key=$(ipb_ip_key "$ip" 2>/dev/null || echo "$key")
  {
    printf 'name=%s\nport=%s\nip=%s\nloc=%s\nkey=%s\nep=%s\nat=%s\n' "$name" "$port" "$ip" "$loc" "$key" "$ep" "$(ipb_now)"
  } > "$WG/lane_$name.tmp.$$" && mv -f "$WG/lane_$name.tmp.$$" "$WG/lane_$name"
  ipb_log "lane $name: slot $slot ($port) ip=$ip $loc ep=$ep"
  printf 'LANE_NAME=%s\nLANE_IP=%s\nLANE_LOC=%s\nPROXY_URL=http://127.0.0.1:%s\n' "$name" "$ip" "$loc" "$port"
  ipb_lock_release "$lock"
  return 0
}

# Para a lane de chat e limpa o marcador; nao toca na rota principal nem nas outras lanes.
ipb_lane_stop() {
  local name="${1:-}" slot="$1"
  case "$name" in c1|c2) ;; *) return 2 ;; esac
  ipb_warp_paths 2>/dev/null || true
  ipb_slot_stop "$slot"
  rm -f "$WG/lane_$name" "$WG/lane_$name.tmp."*
  ipb_log "lane $name: parada"
  return 0
}
