#!/bin/bash
# Own Tailscale node of this phone, inside the proot (userspace networking: no TUN, no root).
# Starts tailscaled, logs in with the saved auth key (or an API access token that mints a
# one-use auth key), publishes the RemoteShare port on the tailnet with `tailscale serve --tcp`
# and keeps the node online. Writes its state to `status` for the app and lives until the
# app stops it (proot --kill-on-exit takes tailscaled down with this script).
set -u

DIR="${TS_DIR:-/root/.config/cl0udly-tailscale}"
PORT="${TS_PORT:-41999}"
KEY="${TS_KEY:-}"
NODE="${TS_HOST:-cl0udly-phone}"
BIN="$DIR/bin"
SOCK="$DIR/tailscaled.sock"
STATE="$DIR/tailscaled.state"
STATUS="$DIR/status"
LOG="$DIR/tailscale.log"
TSD_PID=""
SERVED=0

mkdir -p "$DIR" "$BIN" || exit 1

say() {
  local msg="${4//$'\n'/ }"
  printf 'state=%s\nip=%s\nhost=%s\nmessage=%s\n' "$1" "$2" "$3" "$msg" > "$STATUS.tmp" 2>/dev/null || true
  mv -f "$STATUS.tmp" "$STATUS" 2>/dev/null || true
}

cleanup() {
  rm -f "$SOCK"
  [ -n "$TSD_PID" ] && kill "$TSD_PID" 2>/dev/null
}
trap cleanup EXIT

# First string value for a key in a JSON document, without needing jq/python.
jstr() {
  printf '%s' "$1" | tr -d '\n' | grep -o "\"$2\"[[:space:]]*:[[:space:]]*\"[^\"]*\"" | head -n1 \
    | sed 's/^[^:]*:[[:space:]]*"//; s/"$//'
}

ensure_bin() {
  [ -x "$BIN/tailscale" ] && [ -x "$BIN/tailscaled" ] && return 0
  say installing "" "" "Installing Tailscale…"
  if ! command -v curl >/dev/null 2>&1; then
    say installing "" "" "Installing curl…"
    apt-get update >> "$LOG" 2>&1
    apt-get install -y --no-install-recommends curl ca-certificates >> "$LOG" 2>&1
  fi
  if ! command -v curl >/dev/null 2>&1; then
    say error "" "" "curl is not available in the Ubuntu environment"
    return 1
  fi
  local json ver tmp rc
  if ! json=$(curl -fsSL --retry 3 --connect-timeout 15 "https://pkgs.tailscale.com/stable/?mode=json" 2>> "$LOG"); then
    say error "" "" "Could not reach pkgs.tailscale.com"
    return 1
  fi
  ver=$(jstr "$json" Version)
  if [ -z "$ver" ]; then say error "" "" "Could not read the Tailscale version"; return 1; fi
  tmp=$(mktemp -d /tmp/cl0udly-ts.XXXXXX 2>/dev/null) || { say error "" "" "No temp space for Tailscale"; return 1; }
  say installing "" "" "Downloading Tailscale $ver…"
  if ! curl -fsSL --retry 3 --connect-timeout 15 "https://pkgs.tailscale.com/stable/tailscale_${ver}_arm64.tgz" -o "$tmp/ts.tgz" 2>> "$LOG"; then
    rm -rf "$tmp"; say error "" "" "Tailscale download failed"; return 1
  fi
  if ! tar -xzf "$tmp/ts.tgz" -C "$tmp" >> "$LOG" 2>&1; then
    rm -rf "$tmp"; say error "" "" "Could not unpack Tailscale"; return 1
  fi
  cp -f "$tmp/tailscale_${ver}_arm64/tailscale" "$BIN/tailscale" && cp -f "$tmp/tailscale_${ver}_arm64/tailscaled" "$BIN/tailscaled"
  rc=$?
  chmod 755 "$BIN/tailscale" "$BIN/tailscaled" 2>/dev/null
  rm -rf "$tmp"
  if [ "$rc" != 0 ]; then say error "" "" "Could not install Tailscale"; return 1; fi
  echo "installed Tailscale $ver" >> "$LOG"
  return 0
}

start_daemon() {
  rm -f "$SOCK"
  "$BIN/tailscaled" --tun=userspace-networking --statedir="$DIR" --state="$STATE" --socket="$SOCK" --port=0 --no-logs-no-support >> "$LOG" 2>&1 &
  TSD_PID=$!
  local i
  for i in $(seq 1 80); do
    if [ -S "$SOCK" ]; then return 0; fi
    if ! kill -0 "$TSD_PID" 2>/dev/null; then TSD_PID=""; return 1; fi
    sleep 0.25
  done
  return 1
}

ts() { "$BIN/tailscale" --socket="$SOCK" "$@"; }

# API access token (tskey-api-...): mint a one-use auth key for this connection.
mint_key() {
  local out code resp k msg
  out=$(curl -sS -m 25 -w '\n%{http_code}' -X POST "https://api.tailscale.com/api/v2/tailnet/-/keys" \
    -H "Authorization: Bearer $KEY" -H "Content-Type: application/json" \
    -d '{"capabilities":{"devices":{"create":{"reusable":false,"ephemeral":false,"preauthorized":true}}}}' 2>> "$LOG")
  code=${out##*$'\n'}
  resp=${out%$'\n'*}
  if [ "$code" != 200 ] && [ "$code" != 201 ]; then
    msg=$(jstr "$resp" message)
    say error "" "" "Tailscale API error (HTTP $code)${msg:+: $msg}"
    return 1
  fi
  k=$(jstr "$resp" key)
  if [ -z "$k" ]; then say error "" "" "Tailscale API did not return a key"; return 1; fi
  printf '%s' "$k"
  return 0
}

ensure_bin || exit 1
say starting "" "" "Starting Tailscale…"

while true; do
  if [ -z "$TSD_PID" ] || ! kill -0 "$TSD_PID" 2>/dev/null; then
    TSD_PID=""
    SERVED=0
    if ! start_daemon; then
      say error "" "" "Tailscale daemon did not start"
      sleep 3
      continue
    fi
  fi

  json=$(ts status --json 2>/dev/null)
  state=$(jstr "$json" BackendState)

  case "$state" in
    Running)
      if [ "$SERVED" != 1 ]; then
        out=$(ts serve --bg --yes --tcp="$PORT" "tcp://127.0.0.1:$PORT" 2>&1)
        rc=$?
        printf '%s\n' "$out" >> "$LOG"
        if [ "$rc" = 0 ]; then SERVED=1; fi
      fi
      ip=$(ts ip -4 2>/dev/null | head -n1 | tr -d '\r\n')
      host=$(jstr "$json" DNSName)
      host=${host%.}
      if [ -n "$ip" ] && [ "$SERVED" = 1 ]; then
        say online "$ip" "$host" ""
      elif [ -n "$ip" ]; then
        say connecting "$ip" "$host" "Publishing this phone on the tailnet…"
      else
        say connecting "" "$host" "Connecting to Tailscale…"
      fi
      ;;
    NeedsLogin|NoState|Stopped)
      SERVED=0
      if [ -z "$KEY" ]; then
        say error "" "" "Tailscale key is empty"
      else
        AKEY="$KEY"
        if [ "${KEY#tskey-api-}" != "$KEY" ]; then
          say connecting "" "" "Creating a Tailscale auth key…"
          AKEY=$(mint_key) || { sleep 20; continue; }
        fi
        say connecting "" "" "Connecting to Tailscale…"
        out=$(ts up --auth-key="$AKEY" --hostname="$NODE" --accept-dns=false --timeout=45s 2>&1)
        rc=$?
        printf '%s\n' "$out" >> "$LOG"
        if [ "$rc" != 0 ]; then
          msg=$(printf '%s\n' "$out" | grep -v '^[[:space:]]*$' | tail -n1 | cut -c1-160)
          say error "" "" "${msg:-Could not connect to Tailscale}"
          sleep 20
          continue
        fi
      fi
      ;;
    Starting)
      say connecting "" "" "Connecting to Tailscale…"
      ;;
    *)
      say connecting "" "" "Waiting for Tailscale…"
      ;;
  esac
  sleep 3
done
