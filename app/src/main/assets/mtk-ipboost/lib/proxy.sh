# mtk-ipboost :: proxy.sh
# Lista de proxies HTTP: varias fontes com cache, parsing de texto/JSON,
# teste concorrente, piscina de proxies bons e historico de mortos.
# Substitui proxy_pick do launcher sem mudar PROXY_URL/PROXY_TRY_MAX.

ipb_proxy_dir() { printf '%s' "$IPB_STATE/proxies"; }

ipb_proxy_extract() { # stdin: lista crua; stdout: ip:port validos
  awk '
    function octet_ok(ip,   a, n, i) {
      n = split(ip, a, ".")
      if (n != 4) return 0
      for (i = 1; i <= 4; i++) {
        if (a[i] !~ /^[0-9]+$/) return 0
        if (a[i] + 0 > 255) return 0
      }
      return 1
    }
    {
      line = $0
      gsub(/\r/, "", line)
      # JSON geonode: "ip":"x.x.x.x" ... "port":"n"
      while (match(line, /"ip"[[:space:]]*:[[:space:]]*"[0-9.]+"[^}]*"port"[[:space:]]*:[[:space:]]*"?[0-9]+"?/)) {
        s = substr(line, RSTART, RLENGTH)
        ip = s; sub(/.*"ip"[[:space:]]*:[[:space:]]*"/, "", ip); sub(/".*/, "", ip)
        p = s; sub(/.*"port"[[:space:]]*:[[:space:]]*"?/, "", p); sub(/[^0-9].*/, "", p)
        if (octet_ok(ip) && p + 0 >= 1 && p + 0 <= 65535) print ip ":" p
        line = substr(line, RSTART + RLENGTH)
      }
      # JSON invertido: "port":"n" ... "ip":"x.x.x.x"
      line = $0
      while (match(line, /"port"[[:space:]]*:[[:space:]]*"?[0-9]+"?[^}]*"ip"[[:space:]]*:[[:space:]]*"[0-9.]+"/)) {
        s = substr(line, RSTART, RLENGTH)
        p = s; sub(/.*"port"[[:space:]]*:[[:space:]]*"?/, "", p); sub(/[^0-9].*/, "", p)
        ip = s; sub(/.*"ip"[[:space:]]*:[[:space:]]*"/, "", ip); sub(/".*/, "", ip)
        if (octet_ok(ip) && p + 0 >= 1 && p + 0 <= 65535) print ip ":" p
        line = substr(line, RSTART + RLENGTH)
      }
      # texto livre: qualquer ip:port (pega protocolo://ip:port tambem)
      line = $0
      while (match(line, /[0-9]{1,3}\.[0-9]{1,3}\.[0-9]{1,3}\.[0-9]{1,3}:[0-9]{1,5}/)) {
        s = substr(line, RSTART, RLENGTH)
        ip = s; sub(/:.*/, "", ip); p = s; sub(/.*:/, "", p)
        if (octet_ok(ip) && p + 0 >= 1 && p + 0 <= 65535) print ip ":" p
        line = substr(line, RSTART + RLENGTH)
      }
    }' | awk '!seen[$0]++'
}

ipb_proxy_fetch_sources() { # imprime todos os candidatos crus extraidos
  local dir src hash file age now cache
  dir=$(ipb_proxy_dir); mkdir -p "$dir"
  now=$(ipb_now); cache=${IPB_PROXY_LIST_CACHE:-600}
  local -a sources=()
  if [ -s "$IPB_HOME/proxy_sources.txt" ]; then
    mapfile -t sources < <(sed 's/#.*//' "$IPB_HOME/proxy_sources.txt" | tr -d '\r' | awk '{gsub(/^[[:space:]]+|[[:space:]]+$/, ""); if ($0 != "") print}')
  fi
  [ -n "${PROXY_LIST_URL:-}" ] && sources+=("$PROXY_LIST_URL")
  local s
  for s in "${sources[@]}"; do
    if [ -f "$s" ]; then
      ipb_proxy_extract < "$s"
      continue
    fi
    case "$s" in http://*|https://*) ;; *) continue;; esac
    hash=$(printf '%s' "$s" | cksum | awk '{print $1}')
    file="$dir/cache-$hash"
    age=999999
    [ -f "$file" ] && age=$(( now - $(stat -c %Y "$file" 2>/dev/null || echo 0) ))
    if [ "$age" -ge "$cache" ]; then
      if curl -fsSL --compressed -m 15 --connect-timeout 5 --max-filesize 4194304 "$s" -o "$file.new" 2>/dev/null && [ -s "$file.new" ]; then
        mv -f "$file.new" "$file"
      else
        rm -f "$file.new"
        # falhou agora: usa o cache vencido se existir
      fi
    fi
    [ -s "$file" ] && ipb_proxy_extract < "$file"
  done
}

ipb_proxy_pick() {
  local dir curkey="" curip="" pub_proxy="${PROXY_URL:-}" cand good dead tested line
  local workers=${IPB_PROXY_WORKERS:-8} max=${IPB_PROXY_TEST_MAX:-64} pick_timeout=${IPB_PROXY_PICK_TIMEOUT:-40}
  local best="" best_url="" best_ip="" best_loc="" best_ms="" best_key=""
  dir=$(ipb_proxy_dir); mkdir -p "$dir"
  good="$dir/good.list"; dead="$dir/dead.list"
  ipb_list_prune "$good" "${IPB_PROXY_POOL_TTL:-900}"
  ipb_list_prune "$dead" "${IPB_PROXY_DEAD_TTL:-3600}"
  if [ -n "$pub_proxy" ]; then
    curip=$(ipb_current_ip "$pub_proxy" 2>/dev/null) || curip=""
    [ -n "$curip" ] && curkey=$(ipb_ip_key "$curip" 2>/dev/null) || curkey=""
  fi
  cand=$(mktemp "${TMPDIR:-/tmp}/ipb-px-cand.XXXXXX") || return 1
  tested=$(mktemp "${TMPDIR:-/tmp}/ipb-px-ok.XXXXXX") || { rm -f "$cand"; return 1; }
  {
    # 1) piscina de bons primeiro
    [ -f "$good" ] && awk '$1 ~ /^[0-9]+$/ { print $3 }' "$good"
    # 2) fontes (cache/lista do app)
    ipb_proxy_fetch_sources
  } | awk '!seen[$0]++' \
    | awk -v deadf="$dead" 'BEGIN { while ((getline l < deadf) > 0) { split(l, a, " "); if (a[1] ~ /^[0-9]+$/) d[a[2]]=1 } } !($0 in d)' \
    > "$cand.raw"
  # exclui o proxy atual; limita o total testado
  if [ -n "$pub_proxy" ]; then
    sed "s|^http://||; s|/$||" <<< "$pub_proxy" | head -n1 > "$cand.cur"
    # grep sai 1 quando o arquivo fica vazio (so' o proxy atual na lista): saida vazia e' o certo
    grep -vxF -f "$cand.cur" "$cand.raw" > "$cand" || true
    rm -f "$cand.cur"
  else
    cp "$cand.raw" "$cand"
  fi
  rm -f "$cand.raw"
  head -n "$max" "$cand" > "$cand.small" && mv -f "$cand.small" "$cand"
  if [ ! -s "$cand" ]; then
    ipb_log "proxy: nenhum candidato (fontes vazias/bloqueadas)"; rm -f "$cand" "$tested"; return 1
  fi
  ipb_log "proxy: testando $(wc -l < "$cand" | tr -d ' ') candidatos com $workers workers"
  export PROXY_PROBE_TIMEOUT="${PROXY_PROBE_TIMEOUT:-8}" PROXY_API_CHECK="${PROXY_API_CHECK:-0}"
  export PROXY_API_CHECK_URL="${PROXY_API_CHECK_URL:-https://api.opencode.ai/}" IPB_TRACE_EXTRA_URL="${IPB_TRACE_EXTRA_URL:-}"
  if command -v xargs >/dev/null 2>&1 && command -v timeout >/dev/null 2>&1; then
    timeout "$pick_timeout" xargs -P "$workers" -n 1 "$IPB_LIB/proxy_test.sh" < "$cand" > "$tested" 2>/dev/null || true
  else
    while IFS= read -r line; do
      "$IPB_LIB/proxy_test.sh" "$line" >> "$tested" 2>/dev/null || true
    done < "$cand"
  fi
  rm -f "$cand"
  if [ ! -s "$tested" ]; then
    ipb_log "proxy: nenhum proxy respondeu trace"; rm -f "$tested"; return 1
  fi
  # ordena: alvo (pais/prefixo) primeiro, depois menor latencia
  local tc="${TARGET_COUNTRY^^}" tp="${TARGET_PREFIX:-}"
  awk -v tc="$tc" -v tp="$tp" '
    $1 == "OK" {
      score = 0
      if (tc != "") { n = split(tc, a, ","); hit = 0; for (i = 1; i <= n; i++) { gsub(/[[:space:]]/, "", a[i]); if (toupper($4) == a[i]) hit = 1 } if (!hit) score += 1 }
      if (tp != "") { n = split(tp, a, ","); hit = 0; for (i = 1; i <= n; i++) { gsub(/[[:space:]]/, "", a[i]); if (index($3, a[i]) == 1) hit = 1 } if (!hit) score += 1 }
      print score, ($5 + 0), $0
    }' "$tested" | sort -n -k1,1 -k2,2 | while read -r score ms rest; do
      proxy=$(awk '{print $2}' <<< "$rest"); ip=$(awk '{print $3}' <<< "$rest"); loc=$(awk '{print $4}' <<< "$rest")
      key=$(ipb_ip_key "$ip" 2>/dev/null) || key=""
      [ -n "$key" ] || continue
      [ -n "$curkey" ] && [ "$key" = "$curkey" ] && continue
      ipb_burn_has "$key" && continue
      printf '%s|%s|%s|%s|%s|%s\n' "$proxy" "$ip" "$loc" "$key" "$ms" "$score"
    done > "$dir/pick.tmp"
  while IFS='|' read -r best best_ip best_loc best_key best_ms best_score; do
    [ -n "$best" ] || continue
    best_url="http://$best"
    local now; now=$(ipb_now)
    printf '%s %s %s %s %s\n' "$now" "$best_key" "$best" "$best_loc" "$best_ms" >> "$good"
    ipb_list_prune "$good" "${IPB_PROXY_POOL_TTL:-900}"
    ipb_seen_log "$best_key" "$best_ip" "$best_loc" "proxy_selected"
    ipb_log "proxy: escolhido $best -> $best_ip ($best_loc) ${best_ms}ms score=$best_score"
    PROXY_URL="$best_url"
    rm -f "$tested" "$dir/pick.tmp"
    return 0
  done < "$dir/pick.tmp"
  # nenhum aceito: marca todos os testados como mortos temporariamente
  now=$(ipb_now)
  awk -v now="$now" '$1 == "OK" { print now, $2 }' "$tested" >> "$dead" 2>/dev/null || true
  ipb_list_prune "$dead" "${IPB_PROXY_DEAD_TTL:-3600}"
  ipb_log "proxy: nenhum proxy utilizavel (todos queimados/repetidos/em dead.list)"
  rm -f "$tested" "$dir/pick.tmp"
  return 1
}
