# mtk-ipboost :: pool.sh
# Piscina de identidades WARP: cada perfil wgcf novo e' uma conta nova, com
# /64 proprio na saida. Registro e' espaçado no tempo para nao bater no
# throttle da Cloudflare; a rotacao consome um perfil pronto em ~1s.

ipb_profile_valid() {
  local f="${1:-}"
  [ -s "$f" ] || return 1
  grep -q '^\[Interface\]' "$f" || return 1
  grep -q '^PrivateKey[[:space:]]*=' "$f" || return 1
  grep -q '^\[Peer\]' "$f" || return 1
  grep -q '^PublicKey[[:space:]]*=' "$f" || return 1
  grep -q '^Endpoint[[:space:]]*=' "$f" || return 1
  return 0
}

ipb_pool_dir() { printf '%s' "$IPB_STATE/pool"; }
ipb_pool_count() {
  local f n=0
  for f in "$IPB_STATE"/pool/*.conf; do
    [ -f "$f" ] || continue
    ipb_profile_valid "$f" && n=$((n + 1))
  done
  printf '%s' "$n"
}

ipb_pool_can_register() {
  local now last next interval fails
  now=$(ipb_now); interval=${IPB_POOL_REG_INTERVAL:-45}
  last=$(ipb_kv_get "$IPB_STATE/pool.state" last 0)
  next=$(ipb_kv_get "$IPB_STATE/pool.state" next 0)
  fails=$(ipb_kv_get "$IPB_STATE/pool.state" fails 0)
  [[ $last =~ ^[0-9]+$ ]] || last=0
  [[ $next =~ ^[0-9]+$ ]] || next=0
  [[ $fails =~ ^[0-9]+$ ]] || fails=0
  [ "$now" -ge "$next" ] || return 1
  [ $(( now - last )) -ge "$interval" ] || return 1
  return 0
}

ipb_pool_cooldown_left() {
  local now next left
  now=$(ipb_now); next=$(ipb_kv_get "$IPB_STATE/pool.state" next 0)
  [[ $next =~ ^[0-9]+$ ]] || next=0
  left=$(( next - now )); [ "$left" -gt 0 ] && printf '%s' "$left" || printf '0'
}

# Gera um perfil wgcf novo e imprime o caminho. Respeita intervalo e backoff.
ipb_pool_generate_one() {
  local lock="$IPB_STATE/pool.lock" now last fails delay rc=1 tmp id out="" wgcf
  wgcf="${IPB_WGCF:-$HOME/.local/bin/wgcf}"
  [ -x "$wgcf" ] || { ipb_log "pool: wgcf ausente em $wgcf"; return 1; }
  ipb_lock_acquire "$lock" 10 || return 1
  now=$(ipb_now)
  last=$(ipb_kv_get "$IPB_STATE/pool.state" last 0); [[ $last =~ ^[0-9]+$ ]] || last=0
  fails=$(ipb_kv_get "$IPB_STATE/pool.state" fails 0); [[ $fails =~ ^[0-9]+$ ]] || fails=0
  if ! ipb_pool_can_register; then ipb_lock_release "$lock"; return 1; fi
  ipb_kv_set "$IPB_STATE/pool.state" last "$now"
  tmp="$IPB_STATE/poolgen.$$"
  rm -rf "$tmp"; mkdir -p "$tmp" || { ipb_lock_release "$lock"; return 1; }
  if ( cd "$tmp" && timeout "${IPB_REG_TIMEOUT:-30}" "$wgcf" register --accept-tos >>"$IPB_LOG" 2>&1 ) \
     && ( cd "$tmp" && timeout "${IPB_REG_TIMEOUT:-30}" "$wgcf" generate >>"$IPB_LOG" 2>&1 ) \
     && ipb_profile_valid "$tmp/wgcf-profile.conf"; then
    id="$(date +%s)-$$-$(( (RANDOM % 9000) + 1000 ))"
    mkdir -p "$IPB_STATE/pool"
    chmod 600 "$tmp/wgcf-profile.conf" 2>/dev/null || true
    mv -f "$tmp/wgcf-profile.conf" "$IPB_STATE/pool/$id.conf"
    out="$IPB_STATE/pool/$id.conf"
    { printf 'created=%s\n' "$now"; printf 'id=%s\n' "$id"; } > "$IPB_STATE/pool/$id.meta"
    ipb_kv_set "$IPB_STATE/pool.state" fails 0
    ipb_kv_set "$IPB_STATE/pool.state" next 0
    ipb_log "pool: identidade nova $id"
    rc=0
  else
    fails=$((fails + 1)); [ "$fails" -gt 10 ] && fails=10
    delay=$(( ${IPB_POOL_REG_INTERVAL:-45} * (1 << (fails - 1)) ))
    [ "$delay" -gt "${IPB_POOL_BACKOFF_MAX:-1800}" ] && delay=${IPB_POOL_BACKOFF_MAX:-1800}
    ipb_kv_set "$IPB_STATE/pool.state" fails "$fails"
    ipb_kv_set "$IPB_STATE/pool.state" next "$(( now + delay ))"
    ipb_log "pool: registro falhou (falha $fails); proxima tentativa em ${delay}s"
    rc=1
  fi
  rm -rf "$tmp"
  ipb_lock_release "$lock"
  [ "$rc" = 0 ] && printf '%s' "$out"
  return "$rc"
}

# Retira um perfil pronto da piscina e imprime o caminho reivindicado.
# O chamador e' dono do arquivo e deve apaga-lo depois de usar ou descartar.
ipb_pool_pop() {
  local f claimed base now age
  mkdir -p "$IPB_STATE/pool"
  now=$(ipb_now)
  # claimed.* orfao (rotacao morta no meio): devolve para a piscina depois de 5 min
  for f in "$IPB_STATE"/claimed.*.conf; do
    [ -f "$f" ] || continue
    age=$(( now - $(stat -c %Y "$f" 2>/dev/null || printf '%s' "$now") ))
    [ "$age" -gt 300 ] || continue
    base=${f##*/claimed.}
    mv -f "$f" "$IPB_STATE/pool/$base" 2>/dev/null || rm -f "$f"
  done
  for f in "$IPB_STATE"/pool/*.conf; do
    [ -f "$f" ] || continue
    base=${f##*/}
    claimed="$IPB_STATE/claimed.$base"
    mv -f "$f" "$claimed" 2>/dev/null || continue
    rm -f "${f%.conf}.meta" 2>/dev/null || true
    if ipb_profile_valid "$claimed"; then printf '%s' "$claimed"; return 0; fi
    rm -f "$claimed"
  done
  return 1
}

# Preenche a piscina ate' IPB_POOL_TARGET. nowait=1 tenta uma vez e sai se
# o registro estiver em cooldown/intervalo.
ipb_pool_fill() {
  local nowait="${1:-0}" target=${IPB_POOL_TARGET:-3} min=${IPB_POOL_MIN:-1} attempts=0 max=${2:-6} n prof
  [[ $target =~ ^[0-9]+$ && $target -ge 1 ]] || target=3
  [ "$target" -lt "$min" ] && target=$min
  while :; do
    n=$(ipb_pool_count)
    [ "$n" -ge "$target" ] && { printf 'pool: %s/%s identidades prontas\n' "$n" "$target"; return 0; }
    [ "$attempts" -ge "$max" ] && { printf 'pool: limite de tentativas (%s); %s/%s prontas; cooldown %ss\n' "$max" "$n" "$target" "$(ipb_pool_cooldown_left)"; return 1; }
    if ! ipb_pool_can_register; then
      if [ "$nowait" = 1 ]; then
        printf 'pool: aguardando janela de registro (cooldown %ss)\n' "$(ipb_pool_cooldown_left)"
        return 0
      fi
      local left; left=$(ipb_pool_cooldown_left)
      [ "$left" -gt 0 ] && sleep "$left"
      # intervalo entre registros: espera o que faltar
      local now last interval wait
      now=$(ipb_now); last=$(ipb_kv_get "$IPB_STATE/pool.state" last 0); [[ $last =~ ^[0-9]+$ ]] || last=0
      interval=${IPB_POOL_REG_INTERVAL:-45}
      wait=$(( last + interval - now )); [ "$wait" -gt 0 ] && sleep "$wait"
      attempts=$((attempts + 1))
      continue
    fi
    attempts=$((attempts + 1))
    prof=$(ipb_pool_generate_one) || { [ "$nowait" = 1 ] && return 0; continue; }
    if [ -z "$prof" ] && [ "$nowait" = 1 ]; then return 0; fi
  done
}

ipb_pool_replenish_bg() {
  [ "${IPB_POOL_AUTOFILL:-1}" = 1 ] || return 0
  local n target; n=$(ipb_pool_count); target=${IPB_POOL_TARGET:-3}
  [ "$n" -lt "$target" ] || return 0
  local cli="${IPB_CLI:-$IPB_HOME/bin/mtk-ip}"
  if [ -x "$cli" ]; then
    nohup "$cli" pool fill --nowait --quiet >>"$IPB_LOG" 2>&1 </dev/null &
    disown 2>/dev/null || true
  else
    ( ipb_pool_fill 1 2 >>"$IPB_LOG" 2>&1 & ) 2>/dev/null || true
  fi
  return 0
}
