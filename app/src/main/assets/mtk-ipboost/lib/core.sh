# mtk-ipboost :: core.sh
# Funcoes puras e estado compartilhado. Sem traps: este arquivo e' carregado
# dentro do launcher do app, que ja' tem trap EXIT proprio.

IPB_VERSION="1.0.0"
# MTK_IPBOOST_* (ou IPB_*) tem prioridade sobre o caminho padrao
IPB_HOME="${MTK_IPBOOST_HOME:-${IPB_HOME:-$HOME/.config/mtk-ipboost}}"
IPB_STATE="${MTK_IPBOOST_STATE:-${IPB_STATE:-$HOME/.local/share/mtk-ipboost}}"
IPB_CONF="${IPB_CONF:-$IPB_HOME/mtk-ipboost.conf}"
IPB_LOG="${IPB_LOG:-$IPB_STATE/ipboost.log}"
IPB_LIB="${IPB_LIB:-$IPB_HOME/lib}"

ipb_conf_load() {
  mkdir -p "$IPB_STATE" "$IPB_HOME" 2>/dev/null || true
  local spec name def val
  for spec in \
    IPB_ENABLED=1 IPB_ENGINE=hybrid IPB_ENDPOINT_RACE=4 IPB_ENDPOINT_SLOT_WAIT=7 \
    IPB_ENDPOINTS_MAX=24 IPB_IDENTITY_TRIES=2 IPB_POOL_TARGET=3 IPB_POOL_MIN=1 \
    IPB_POOL_REG_INTERVAL=45 IPB_POOL_BACKOFF_MAX=1800 IPB_POOL_AUTOFILL=1 \
    IPB_REG_TIMEOUT=30 IPB_BURN_TTL=86400 IPB_TRACE_TIMEOUT=6 IPB_GATEWAY_TIMEOUT=12 \
    IPB_GATEWAY_CHECK_API=1 IPB_GATEWAY_URL=https://opencode.ai/ \
    IPB_GATEWAY_API_URL=https://api.opencode.ai/ IPB_SAME_MAX=3 IPB_LOCK_WAIT=90 \
    IPB_PROXY_WORKERS=8 IPB_PROXY_TEST_MAX=64 IPB_PROXY_LIST_CACHE=600 \
    IPB_PROXY_POOL_TTL=900 IPB_PROXY_DEAD_TTL=3600 IPB_TOR_CTRL_PORT=9051 \
    IPB_TOR_NEWNYM_WAIT=12 IPB_TRACE_EXTRA_URL=; do
    name=${spec%%=*}; def=${spec#*=}
    val=$(ipb_conf_get "$IPB_CONF" "$name" "$def")
    printf -v "$name" '%s' "$val"
  done
  ipb_fix_num IPB_ENABLED 1 0 1
  ipb_fix_num IPB_ENDPOINT_RACE 4 1 8
  ipb_fix_num IPB_ENDPOINT_SLOT_WAIT 7 2 20
  ipb_fix_num IPB_ENDPOINTS_MAX 24 1 64
  ipb_fix_num IPB_IDENTITY_TRIES 2 0 5
  ipb_fix_num IPB_POOL_TARGET 3 1 8
  ipb_fix_num IPB_POOL_MIN 1 0 8
  ipb_fix_num IPB_POOL_REG_INTERVAL 45 5 600
  ipb_fix_num IPB_POOL_BACKOFF_MAX 1800 60 7200
  ipb_fix_num IPB_POOL_AUTOFILL 1 0 1
  ipb_fix_num IPB_REG_TIMEOUT 30 10 120
  ipb_fix_num IPB_BURN_TTL 86400 300 604800
  ipb_fix_num IPB_TRACE_TIMEOUT 6 2 30
  ipb_fix_num IPB_GATEWAY_TIMEOUT 12 3 60
  ipb_fix_num IPB_GATEWAY_CHECK_API 1 0 1
  ipb_fix_num IPB_SAME_MAX 3 1 10
  ipb_fix_num IPB_LOCK_WAIT 90 15 300
  ipb_fix_num IPB_PROXY_WORKERS 8 1 32
  ipb_fix_num IPB_PROXY_TEST_MAX 64 1 500
  ipb_fix_num IPB_PROXY_LIST_CACHE 600 0 86400
  ipb_fix_num IPB_PROXY_POOL_TTL 900 60 86400
  ipb_fix_num IPB_PROXY_DEAD_TTL 3600 60 604800
  ipb_fix_num IPB_TOR_CTRL_PORT 9051 1 65535
  ipb_fix_num IPB_TOR_NEWNYM_WAIT 12 3 60
  [ "$IPB_POOL_TARGET" -ge "$IPB_POOL_MIN" ] || IPB_POOL_MIN=$IPB_POOL_TARGET
  case "$IPB_ENGINE" in hybrid|endpoint|identity) ;; *) IPB_ENGINE=hybrid;; esac
  # defaults das variaveis do launcher usadas pelos modulos (quando rodando
  # fora dele, ex.: mtk-ip sem launcher; load_cfg do app sobrescreve depois)
  : "${TOR_SOCKS_PORT:=9050}" "${TOR_HTTP_PORT:=8118}" "${TOR_BOOTSTRAP_WAIT:=120}"
  : "${WARP_WAIT:=20}" "${PROBE_BROKEN_MAX:=3}" "${PROXY_ROT_MAX:=10}"
  : "${ROTATE_TRIES_MAX:=4}" "${ROTATE_COOLDOWN:=10}" "${TARGET_TRIES:=1}"
  : "${TARGET_INTERVAL:=15}" "${TARGET_MINUTES:=15}" "${TARGET_COUNTRY:=}" "${TARGET_PREFIX:=}"
  : "${PROXY_LIST_URL:=https://api.proxyscrape.com/v4/free-proxy-list/get?request=display_proxies&protocol=http&proxy_format=protocolipport&format=text}"
  return 0
}

# ipb_fix_num <nome-var> <default> <min> <max>
ipb_fix_num() {
  local name=$1 def=$2 min=$3 max=$4 cur
  cur=${!name}
  [[ $cur =~ ^[0-9]+$ ]] || cur=$def
  [ "$cur" -lt "$min" ] && cur=$min
  [ "$cur" -gt "$max" ] && cur=$max
  printf -v "$name" '%s' "$cur"
}

ipb_conf_get() { # ipb_conf_get <arquivo> <chave> <default>
  local f=$1 k=$2 d=${3-} v
  [ -f "$f" ] || { printf '%s' "$d"; return 0; }
  v=$(grep -E "^[[:space:]]*$k=" "$f" 2>/dev/null | tail -n1 | cut -d= -f2-)
  v=${v%%#*}
  v="${v#"${v%%[![:space:]]*}"}"; v="${v%"${v##*[![:space:]]}"}"
  v="${v#\"}"; v="${v%\"}"; v="${v#\'}"; v="${v%\'}"
  printf '%s' "${v:-$d}"
}

ipb_kv_get() { ipb_conf_get "${1:-/nonexistent}" "${2:-}" "${3-}"; }
ipb_kv_set() { # ipb_kv_set <arquivo> <chave> <valor>
  local f=$1 k=$2 v=$3 t="$1.tmp.$$"
  touch "$f" 2>/dev/null || return 1
  { grep -vE "^[[:space:]]*$k=" "$f" 2>/dev/null; printf '%s=%s\n' "$k" "$v"; } > "$t" && mv -f "$t" "$f"
}

ipb_now() { date +%s; }
ipb_now_ms() { local ms; ms=$(date +%s%3N 2>/dev/null); [[ $ms =~ ^[0-9]+$ ]] && printf '%s' "$ms" || printf '%s000' "$(date +%s)"; }

ipb_log() {
  local max=${IPB_LOG_MAX_KB:-1024}
  mkdir -p "$IPB_STATE" 2>/dev/null || true
  printf '[%s] [%s] %s\n' "$(date '+%F %T')" "$$" "$*" >> "$IPB_LOG" 2>/dev/null || true
  local sz; sz=$(stat -c%s "$IPB_LOG" 2>/dev/null || echo 0)
  if [ "${sz:-0}" -gt $(( max * 1024 )) ]; then
    tail -c $(( max * 512 )) "$IPB_LOG" > "$IPB_LOG.tmp" 2>/dev/null && mv -f "$IPB_LOG.tmp" "$IPB_LOG"
  fi
  return 0
}

# ---------------------------------------------------------------- IP e trace
ipb_trim_ip() {
  local s="${1:-}"
  s="${s//[[:space:]]/}"; s="${s,,}"
  s="${s#[}"; s="${s%]}"; s="${s%%%*}"
  printf '%s' "$s"
}

# Normaliza a chave de comparacao: IPv4 exato, IPv6 pelos 4 primeiros grupos
# (o /64 que o WARP entrega). Aceita IPv6 curto (1..4 grupos) para ler o
# used64 do warp-cli do app.
ipb_ip_key() {
  local ip a out="" n i g
  local -a parts=() head=() tail=() groups=()
  ip=$(ipb_trim_ip "${1:-}")
  [ -n "$ip" ] || return 1
  case "$ip" in
    *.*.*.*)
      if [[ "$ip" == *:* ]]; then
        local v4="${ip##*:}" pre="${ip%:*}" hi lo
        local IFS=.; local -a o=(); read -r -a o <<< "$v4"
        [ "${#o[@]}" -eq 4 ] || return 1
        for g in "${o[@]}"; do [[ "$g" =~ ^[0-9]{1,3}$ ]] || return 1; (( 10#$g <= 255 )) || return 1; done
        hi=$(( (10#${o[0]} << 8) + 10#${o[1]} )); lo=$(( (10#${o[2]} << 8) + 10#${o[3]} ))
        ip=$(printf '%s:%x:%x' "$pre" "$hi" "$lo")
      else
        local IFS=.; read -r -a parts <<< "$ip"
        [ "${#parts[@]}" -eq 4 ] || return 1
        for g in "${parts[@]}"; do
          [[ "$g" =~ ^[0-9]{1,3}$ ]] || return 1
          (( 10#$g <= 255 )) || return 1
          out="${out:+$out.}$((10#$g))"
        done
        printf '%s' "$out"; return 0
      fi
      ;;
  esac
  if [[ "$ip" == *::* ]]; then
    local left="${ip%%::*}" right="${ip#*::}"
    [ -n "$left" ] && IFS=: read -r -a head <<< "$left"
    [ -n "$right" ] && IFS=: read -r -a tail <<< "$right"
    n=$(( 8 - ${#head[@]} - ${#tail[@]} ))
    (( n >= 0 )) || return 1
    groups=("${head[@]}")
    local z; for ((z=0; z<n; z++)); do groups+=(0); done
    groups+=("${tail[@]}")
  else
    IFS=: read -r -a groups <<< "$ip"
  fi
  n=${#groups[@]}
  (( n >= 1 && n <= 8 )) || return 1
  for ((i=0; i<4; i++)); do
    g=${groups[$i]:-0}
    [[ "$g" =~ ^[0-9a-fA-F]{1,4}$ ]] || return 1
    printf -v g '%04x' "$((16#$g))"
    out+="$g"
  done
  printf '%s' "$out"
}

ipb_parse_trace() { # stdin -> IPB_T_IP/LOC/COLO/WARP/KEY
  IPB_T_IP=""; IPB_T_LOC=""; IPB_T_COLO=""; IPB_T_WARP=""; IPB_T_KEY=""
  local line
  while IFS= read -r line; do
    line=${line%$'\r'}
    case "$line" in
      ip=*) IPB_T_IP=${line#ip=};;
      loc=*) IPB_T_LOC=${line#loc=};;
      colo=*) IPB_T_COLO=${line#colo=};;
      warp=*) IPB_T_WARP=${line#warp=};;
    esac
  done
  [ -n "$IPB_T_IP" ] || return 1
  IPB_T_KEY=$(ipb_ip_key "$IPB_T_IP") || IPB_T_KEY=""
  [ -n "$IPB_T_KEY" ]
}

# ipb_trace [proxy_url|-]
ipb_trace() {
  local proxy="${1:-}" args=() tr url to=${IPB_TRACE_TIMEOUT:-6}
  local -a urls=("https://www.cloudflare.com/cdn-cgi/trace" "https://1.1.1.1/cdn-cgi/trace")
  [ -n "${IPB_TRACE_EXTRA_URL:-}" ] && urls+=("$IPB_TRACE_EXTRA_URL")
  [ "${IPB_TRACE_ONLY_PRIMARY:-0}" = 1 ] && urls=("${urls[0]}")
  if [ -n "$proxy" ] && [ "$proxy" != "-" ]; then args=(-x "$proxy"); else args=(--noproxy '*'); fi
  for url in "${urls[@]}"; do
    tr=$(curl -sS -m "$to" --connect-timeout 4 "${args[@]}" "$url" 2>/dev/null) || tr=""
    if printf '%s\n' "$tr" | grep -q '^ip='; then printf '%s' "$tr"; return 0; fi
  done
  return 1
}

ipb_current_ip() {
  local tr
  tr=$(ipb_trace "${1:-}") || return 1
  ipb_parse_trace <<< "$tr" || return 1
  printf '%s' "$IPB_T_IP"
}

ipb_route_ok_text() { # texto do trace; usa EGRESS atual
  case "${EGRESS:-}" in
    WARP) printf '%s\n' "$1" | grep -qE '^warp=(on|plus)' ;;
    *) printf '%s\n' "$1" | grep -q '^ip=' ;;
  esac
}

# gateway: TLS real ate' o host do chat. 429 conta como TLS ok (e' limite de
# uso, nao rota quebrada; quem decide isso e' o probe).
ipb_gateway_ok() {
  local proxy="${1:-}" args=() code to=${IPB_GATEWAY_TIMEOUT:-12}
  if [ -n "$proxy" ] && [ "$proxy" != "-" ]; then args=(-x "$proxy"); else args=(--noproxy '*'); fi
  code=$(curl -s -o /dev/null -w '%{http_code}' -m "$to" --connect-timeout 5 "${args[@]}" "${IPB_GATEWAY_URL:-https://opencode.ai/}" 2>/dev/null) || code=000
  case "$code" in 2*|3*|401|403|404|429) ;; *) return 1;; esac
  if [ "${IPB_GATEWAY_CHECK_API:-1}" = 1 ] && [ -n "${IPB_GATEWAY_API_URL:-}" ]; then
    code=$(curl -s -o /dev/null -w '%{http_code}' -m "$to" --connect-timeout 5 "${args[@]}" "$IPB_GATEWAY_API_URL" 2>/dev/null) || code=000
    case "$code" in 2*|3*|401|403|404|429) ;; *) return 1;; esac
  fi
  return 0
}

ipb_target_match() { # ip loc
  local ip="${1:-}" loc="${2:-}" c p item ok
  if [ -n "${TARGET_COUNTRY:-}" ]; then
    ok=0; loc=${loc^^}
    IFS=',' read -r -a _list <<< "${TARGET_COUNTRY^^}"
    for item in "${_list[@]}"; do item="${item//[[:space:]]/}"; [ -n "$item" ] && [ "$loc" = "$item" ] && ok=1; done
    [ "$ok" = 1 ] || return 1
  fi
  if [ -n "${TARGET_PREFIX:-}" ]; then
    ok=0
    IFS=',' read -r -a _list <<< "${TARGET_PREFIX}"
    for item in "${_list[@]}"; do item="${item//[[:space:]]/}"; [ -n "$item" ] && [[ "$ip" == "$item"* ]] && ok=1; done
    [ "$ok" = 1 ] || return 1
  fi
  return 0
}

# ---------------------------------------------------------------- listas
ipb_list_prune() { # arquivo ttl
  local f=$1 ttl=$2 now t
  [ -f "$f" ] || return 0
  now=$(ipb_now); t="$f.tmp.$$"
  awk -v now="$now" -v ttl="$ttl" '$1 ~ /^[0-9]+$/ && now - $1 < ttl' "$f" > "$t" 2>/dev/null && mv -f "$t" "$f"
}

ipb_burn_add() {
  local key="${1:-}" reason="${2:-burned}" now
  [ -n "$key" ] || return 0
  now=$(ipb_now)
  printf '%s %s %s\n' "$now" "$key" "$reason" >> "$IPB_STATE/burned.list"
  ipb_list_prune "$IPB_STATE/burned.list" "${IPB_BURN_TTL:-86400}"
  ipb_log "burned: $key ($reason)"
}

ipb_burn_has() {
  local key="${1:-}" f wg now tok k
  [ -n "$key" ] || return 1
  f="$IPB_STATE/burned.list"
  ipb_list_prune "$f" "${IPB_BURN_TTL:-86400}"
  if [ -f "$f" ] && awk -v k="$key" '$1 ~ /^[0-9]+$/ && $2 == k { hit=1 } END { exit !hit }' "$f"; then return 0; fi
  # used64 do warp-cli do app: "<epoch> <chave>" (24h)
  wg="${WG:-$HOME/.config/opencode-infinite/warp-wg}"
  f="$wg/used64"
  if [ -f "$f" ]; then
    now=$(ipb_now)
    while read -r tok k; do
      [[ "$tok" =~ ^[0-9]+$ ]] || continue
      [ $(( now - tok )) -lt 86400 ] || continue
      [ -n "$k" ] || continue
      [ "$(ipb_ip_key "$k" 2>/dev/null)" = "$key" ] && return 0
    done < "$f"
  fi
  return 1
}

# Registra no used64 do app (mesmo formato do ip64(): 4 primeiros grupos crus).
ipb_used64_add() {
  local ip="${1:-}" wg now raw tmp
  [ -n "$ip" ] || return 0
  wg="${WG:-$HOME/.config/opencode-infinite/warp-wg}"
  [ -d "$wg" ] || return 0
  raw=$(ipb_trim_ip "$ip")
  case "$raw" in *:*) raw=$(printf '%s' "$raw" | cut -d: -f1-4) ;; esac
  [ -n "$raw" ] || return 0
  now=$(ipb_now)
  printf '%s %s\n' "$now" "$raw" >> "$wg/used64" 2>/dev/null || return 0
  tmp="$wg/used64.tmp.$$"
  awk -v now="$now" '$1 ~ /^[0-9]+$/ && now - $1 < 86400' "$wg/used64" > "$tmp" 2>/dev/null \
    && mv -f "$tmp" "$wg/used64" 2>/dev/null || rm -f "$tmp"
  return 0
}

ipb_seen_log() { # key ip loc evento
  local now; now=$(ipb_now)
  printf '%s %s %s %s %s\n' "$now" "${1:-}" "${2:-}" "${3:-}" "${4:-}" >> "$IPB_STATE/seen.list" 2>/dev/null || true
  awk -v now="$now" 'now - $1 < 604800' "$IPB_STATE/seen.list" > "$IPB_STATE/seen.list.tmp.$$" 2>/dev/null \
    && mv -f "$IPB_STATE/seen.list.tmp.$$" "$IPB_STATE/seen.list" 2>/dev/null || true
}

# ---------------------------------------------------------------- locks
ipb_lock_acquire() { # dir max_wait_s
  local d=$1 max=${2:-60} waited=0 pid age now
  while :; do
    if mkdir "$d" 2>/dev/null; then printf '%s\n' "${BASHPID:-$$}" > "$d/pid"; return 0; fi
    pid=$(cat "$d/pid" 2>/dev/null)
    if [ -n "$pid" ] && [[ "$pid" =~ ^[0-9]+$ ]] && ! kill -0 "$pid" 2>/dev/null; then rm -rf "$d" 2>/dev/null; continue; fi
    if [ -z "$pid" ]; then
      now=$(ipb_now); age=$(stat -c %Y "$d" 2>/dev/null || echo "$now")
      [ $(( now - age )) -gt 5 ] && { rm -rf "$d" 2>/dev/null; continue; }
    fi
    [ "$waited" -ge "$max" ] && return 1
    sleep 1; waited=$((waited + 1))
  done
}
ipb_lock_release() { local d=$1; [ "$(cat "$d/pid" 2>/dev/null)" = "${BASHPID:-$$}" ] && rm -rf "$d" 2>/dev/null; return 0; }

ipb_shuffle() {
  if command -v shuf >/dev/null 2>&1; then shuf; return 0; fi
  awk -v seed="$$$RANDOM" 'BEGIN{srand(seed)} {print rand(), $0}' | sort -n | cut -d' ' -f2-
}

ipb_endpoints_candidates() {
  local now tdir good rest bad
  now=$(ipb_now); tdir="$IPB_STATE/ep.$$"; mkdir -p "$tdir" || return 1
  {
    [ -s "$IPB_HOME/endpoints.conf" ] && sed 's/#.*//' "$IPB_HOME/endpoints.conf"
    [ -s "${WG:-$HOME/.config/opencode-infinite/warp-wg}/endpoints.conf" ] && sed 's/#.*//' "${WG:-$HOME/.config/opencode-infinite/warp-wg}/endpoints.conf"
  } | tr -d '\r' | awk '{gsub(/[[:space:]]/,""); if ($0 ~ /^[A-Za-z0-9._-]+:[0-9]+$/) print}' | awk '!seen[$0]++' > "$tdir/all"
  if [ ! -s "$tdir/all" ]; then
    cat > "$tdir/all" <<'EP'
188.114.97.1:2408
188.114.96.1:2408
188.114.99.1:2408
188.114.98.1:2408
162.159.195.1:2408
162.159.192.1:2408
engage.cloudflareclient.com:2408
EP
  fi
  if [ -f "$IPB_STATE/endpoints.bad" ]; then
    awk -v now="$now" '$1 ~ /^[0-9]+$/ && now - $1 < 7200 { bad[$2]=1 } END { for (k in bad) print k }' "$IPB_STATE/endpoints.bad" > "$tdir/bad"
    # FILENAME==ARGV[1], nao NR==FNR: o primeiro arquivo pode estar vazio
    awk 'FILENAME==ARGV[1] { b[$0]=1; next } !($0 in b)' "$tdir/bad" "$tdir/all" > "$tdir/filtered"
  else
    cp "$tdir/all" "$tdir/filtered"
  fi
  : > "$tdir/good"; : > "$tdir/rest"
  if [ -f "$IPB_STATE/endpoints.good" ]; then
    awk -v now="$now" '$1 ~ /^[0-9]+$/ && now - $1 < 28800 { print $2 }' "$IPB_STATE/endpoints.good" | awk '!seen[$0]++' > "$tdir/goodraw"
    while IFS= read -r ep; do
      grep -Fxq -- "$ep" "$tdir/filtered" && printf '%s\n' "$ep" >> "$tdir/good"
    done < "$tdir/goodraw"
  fi
  awk 'FILENAME==ARGV[1] { g[$0]=1; next } !($0 in g)' "$tdir/good" "$tdir/filtered" | ipb_shuffle > "$tdir/rest"
  cat "$tdir/good" "$tdir/rest"
  rm -rf "$tdir"
}

ipb_endpoint_bad() {
  local ep="${1:-}" now; [ -n "$ep" ] || return 0
  now=$(ipb_now); printf '%s %s\n' "$now" "$ep" >> "$IPB_STATE/endpoints.bad"
  ipb_list_prune "$IPB_STATE/endpoints.bad" 7200
  [ -f "$IPB_STATE/endpoints.good" ] && { awk -v ep="$ep" '$2 != ep' "$IPB_STATE/endpoints.good" > "$IPB_STATE/endpoints.good.tmp.$$" && mv -f "$IPB_STATE/endpoints.good.tmp.$$" "$IPB_STATE/endpoints.good"; }
}
ipb_endpoint_good() {
  local ep="${1:-}" now f t; [ -n "$ep" ] || return 0
  now=$(ipb_now); f="$IPB_STATE/endpoints.good"; t="$f.tmp.$$"
  mkdir -p "$IPB_STATE" 2>/dev/null || true
  { [ -f "$f" ] && awk -v ep="$ep" '$2 != ep' "$f"; printf '%s %s\n' "$now" "$ep"; } > "$t" 2>/dev/null \
    && mv -f "$t" "$f" 2>/dev/null || rm -f "$t"
  ipb_list_prune "$f" 604800
  if [ -f "$IPB_STATE/endpoints.bad" ]; then
    awk -v ep="$ep" '$2 != ep' "$IPB_STATE/endpoints.bad" > "$IPB_STATE/endpoints.bad.tmp.$$" \
      && mv -f "$IPB_STATE/endpoints.bad.tmp.$$" "$IPB_STATE/endpoints.bad"
  fi
  return 0
}

ipb_target_on() { [ -n "${TARGET_COUNTRY:-}${TARGET_PREFIX:-}" ]; }
