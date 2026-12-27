# mtk-ipboost :: tor.sh
# Tor com ControlPort: SIGNAL NEWNYM troca o circuito em segundos, sem
# derrubar o processo e sem perder o bootstrap. Fallback: restart completo.

ipb_oc_state() { printf '%s' "${STATE_DIR:-$HOME/.config/opencode-infinite}"; }
ipb_tor_ctrl() { printf '%s' "${IPB_TOR_CTRL_PORT:-9051}"; }
ipb_tor_cookie() { printf '%s/tor/control_auth_cookie' "$(ipb_oc_state)"; }

ipb_tor_send_newnym() {
  local ctrl cookie hex line rc=1 n=0
  cookie=$(ipb_tor_cookie)
  ctrl=$(ipb_tor_ctrl)
  if ! ipb_port_open "$ctrl"; then return 1; fi
  { exec 9<>"/dev/tcp/127.0.0.1/$ctrl"; } 2>/dev/null || return 1
  if [ -r "$cookie" ]; then
    hex=$(od -An -tx1 -v "$cookie" 2>/dev/null | tr -d ' \n')
  fi
  if [ -n "${hex:-}" ]; then printf 'AUTHENTICATE %s\r\n' "$hex" >&9
  else printf 'AUTHENTICATE\r\n' >&9; fi
  if IFS= read -r -t 4 line <&9; then
    case "$line" in
      250*) rc=0;;
      *) rc=1;;
    esac
  fi
  if [ "$rc" = 0 ]; then
    printf 'SIGNAL NEWNYM\r\n' >&9
    while [ "$n" -lt 3 ] && IFS= read -r -t 3 line <&9; do
      n=$((n + 1))
      case "$line" in 250*) break;; 552*|515*) rc=1; break;; esac
    done
    printf 'QUIT\r\n' >&9 2>/dev/null || true
  fi
  { exec 9<&- 9>&-; } 2>/dev/null || true
  return "$rc"
}

ipb_tor_start() {
  local i ctrl sd; sd=$(ipb_oc_state)
  command -v tor >/dev/null 2>&1 || { ipb_log 'tor: binario tor ausente'; return 1; }
  command -v privoxy >/dev/null 2>&1 || { ipb_log 'tor: binario privoxy ausente'; return 1; }
  ctrl=$(ipb_tor_ctrl)
  mkdir -p "$sd" 2>/dev/null || true
  if ! ipb_port_open "$TOR_SOCKS_PORT"; then
    : > "$sd/tor.log"
    tor --SocksPort "127.0.0.1:$TOR_SOCKS_PORT" --ControlPort "127.0.0.1:$ctrl" --CookieAuthentication 1 \
        --DataDirectory "$sd/tor" --Log "notice file $sd/tor.log" >/dev/null 2>&1 &
    printf '%s\n' "$!" > "$sd/tor.pid"
    local tpid; tpid=$!
    for i in $(seq 1 "${TOR_BOOTSTRAP_WAIT:-120}"); do
      grep -q 'Bootstrapped 100%' "$sd/tor.log" 2>/dev/null && break
      kill -0 "$tpid" 2>/dev/null || break
      sleep 1
    done
  elif ! ipb_port_open "$ctrl"; then
    # tor de fora (sem ControlPort): o restart do rotate troca por um nosso
    ipb_log "tor: tor em $TOR_SOCKS_PORT sem ControlPort em $ctrl; NEWNYM indisponivel"
  fi
  printf 'listen-address 127.0.0.1:%s\nforward-socks5t / 127.0.0.1:%s .\n' "$TOR_HTTP_PORT" "$TOR_SOCKS_PORT" > "$sd/privoxy.conf"
  if ! ipb_port_open "$TOR_HTTP_PORT"; then
    privoxy --no-daemon "$sd/privoxy.conf" >/dev/null 2>&1 &
    printf '%s\n' "$!" > "$sd/privoxy.pid"
    for i in $(seq 1 50); do ipb_port_open "$TOR_HTTP_PORT" && break; sleep 0.2; done
  fi
  # a porta aberta nao basta: o bridge precisa carregar trafego
  if curl -s -m 20 -x "http://127.0.0.1:$TOR_HTTP_PORT" https://check.torproject.org/api/ip 2>/dev/null | grep -q '"IsTor":true'; then return 0; fi
  if ipb_trace "http://127.0.0.1:$TOR_HTTP_PORT" >/dev/null; then ipb_log 'tor: check.torproject.org mudo, mas o bridge carrega trafego'; return 0; fi
  ipb_log "tor: bridge em $TOR_HTTP_PORT nao roteia por Tor"
  return 1
}

ipb_tor_stop() {
  local tp sd; sd=$(ipb_oc_state)
  tp=$(cat "$sd/tor.pid" 2>/dev/null)
  if [ -n "$tp" ] && { tr '\0' ' ' < "/proc/$tp/cmdline"; } 2>/dev/null | grep -q "DataDirectory $sd/tor"; then kill "$tp" 2>/dev/null || true; fi
  if command -v pkill >/dev/null 2>&1; then pkill -f "DataDirectory $sd/tor" 2>/dev/null || true; fi
  rm -f "$sd/tor.pid" 2>/dev/null || true
  return 0
}

ipb_tor_check() {
  local out ip
  out=$(curl -s -m 25 --socks5-hostname "127.0.0.1:$TOR_SOCKS_PORT" https://check.torproject.org/api/ip 2>/dev/null)
  if printf '%s' "$out" | grep -q '"IsTor":true'; then
    ip=$(printf '%s' "$out" | sed -n 's/.*"IP":"\([^"]*\)".*/\1/p')
    [ -n "$ip" ] && { printf '%s' "$ip"; return 0; }
  fi
  ip=$(ipb_trace "http://127.0.0.1:$TOR_HTTP_PORT" | sed -n 's/^ip=//p' | head -n1)
  [ -n "$ip" ] && { printf '%s' "$ip"; return 0; }
  return 1
}

ipb_tor_rotate() {
  local prev prevkey ip key i tries=0 max=${IPB_TOR_NEWNYM_WAIT:-12}
  prev=$(ipb_current_ip "http://127.0.0.1:$TOR_HTTP_PORT") || prev=""
  [ -n "$prev" ] && prevkey=$(ipb_ip_key "$prev")
  if ! ipb_port_open "$TOR_SOCKS_PORT"; then
    ipb_tor_start || return 1
  fi
  # caminho rapido: NEWNYM pelo ControlPort do tor que nos iniciamos
  if ipb_tor_send_newnym; then
    for ((i=1; i<=max; i++)); do
      sleep 1
      ip=$(ipb_current_ip "http://127.0.0.1:$TOR_HTTP_PORT") || ip=""
      if [ -n "$ip" ]; then
        key=$(ipb_ip_key "$ip") || key=""
        if [ -n "$key" ] && { [ -z "$prevkey" ] || [ "$key" != "$prevkey" ]; } && ! ipb_burn_has "$key"; then
          ipb_log "tor: NEWNYM ok ip=$ip"; return 0
        fi
      fi
      [ "$i" = $(( max / 2 )) ] && ipb_tor_send_newnym >/dev/null 2>&1 || true
    done
    ipb_log "tor: NEWNYM nao mudou o IP em ${max}s; reiniciando o tor"
  else
    ipb_log "tor: ControlPort indisponivel; usando restart"
  fi
  # fallback: restart completo do tor que o launcher controla
  ipb_tor_stop
  for i in 1 2 3 4 5; do ipb_port_open "$TOR_SOCKS_PORT" || break; sleep 1; done
  ipb_tor_start || return 1
  for ((i=0; i<max; i++)); do
    ip=$(ipb_current_ip "http://127.0.0.1:$TOR_HTTP_PORT") || ip=""
    if [ -n "$ip" ]; then
      key=$(ipb_ip_key "$ip") || key=""
      if [ -z "$prevkey" ] || [ "$key" != "$prevkey" ]; then ipb_log "tor: restart ok ip=$ip"; return 0; fi
    fi
    sleep 1
  done
  # restart com ip equal ainda pode ser circuito velho; aceita se houver IP e nao houver ciclo novo
  ip=$(ipb_current_ip "http://127.0.0.1:$TOR_HTTP_PORT") || ip=""
  [ -n "$ip" ] && { ipb_log "tor: restart manteve IP $ip; aceitando rota viva"; return 0; }
  return 1
}
