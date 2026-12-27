#!/usr/bin/env bash
# mtk-ipboost :: proxy_test.sh
# Testa UM proxy HTTP e imprime uma linha:
#   OK <proxy> <ip_egress> <loc> <latency_ms> <gateway_code|skip>
# Um unico curl por URL: o mesmo request que traz o trace traz a latencia
# (-w '\n__MS=%{time_total}'). Sem dependencias alem de curl e bash.

proxy="${1:-}"
timeout_s="${PROXY_PROBE_TIMEOUT:-8}"
check="${PROXY_API_CHECK:-0}"
check_url="${PROXY_API_CHECK_URL:-https://api.opencode.ai/}"
extra="${IPB_TRACE_EXTRA_URL:-}"
[ -n "$proxy" ] || exit 2
case "$proxy" in *:*) ;; *) exit 2;; esac
case "$proxy" in *[!A-Za-z0-9._:-]*) exit 2;; esac

trace=""; ms=""
for url in "https://www.cloudflare.com/cdn-cgi/trace" "https://1.1.1.1/cdn-cgi/trace" ${extra:+"$extra"}; do
  out=$(curl -s -m "$timeout_s" --connect-timeout 4 -x "http://$proxy" -w '\n__MS=%{time_total}' "$url" 2>/dev/null) || out=""
  if [[ "$out" == *__MS=* ]]; then
    ms="${out##*__MS=}"
    body="${out%$'\n'__MS=*}"
  else
    ms=""; body=""
  fi
  if printf '%s\n' "$body" | grep -q '^ip='; then trace=$body; break; fi
  trace=""; ms=""
done
[ -n "$trace" ] || exit 1

ip=$(printf '%s\n' "$trace" | sed -n 's/^ip=//p' | head -n1)
loc=$(printf '%s\n' "$trace" | sed -n 's/^loc=//p' | head -n1)
[ -n "$ip" ] || exit 1

gw="skip"
if [ "$check" = 1 ]; then
  gw=$(curl -s -o /dev/null -w '%{http_code}' -m "$timeout_s" --connect-timeout 4 -x "http://$proxy" "$check_url" 2>/dev/null) || gw=000
  case "$gw" in 2*|3*|401|403|404|429) ;; *) exit 1;; esac
fi

ms=$(awk -v s="${ms:-0}" 'BEGIN { v = s + 0; if (v < 0) v = 0; printf "%d", v * 1000 }')
printf 'OK %s %s %s %s %s\n' "$proxy" "$ip" "$loc" "$ms" "$gw"
