#!/usr/bin/env bash
# mtk-ipboost :: uninstall.sh
# Desfaz a instalacao: restaura o launcher do backup .orig (byte a byte) ou
# remove apenas o bloco injetado; tira o auto-reapply do ~/.bashrc e o
# comando mtk-ip de ~/.local/bin. Com --purge apaga config e estado.
#   uso: bash uninstall.sh [--purge] [--quiet]

set -u

QUIET=0; PURGE=0
for a in "$@"; do
  case "$a" in
    --quiet|-q) QUIET=1;;
    --purge) PURGE=1;;
    -h|--help) sed -n '2,7p' "$0" | sed 's/^# \{0,1\}//'; exit 0;;
    *) ;;
  esac
done
say() { [ "$QUIET" = 1 ] || printf '%s\n' "$*"; }
die() { printf 'uninstall: %s\n' "$*" >&2; exit 1; }
[ -n "${HOME:-}" ] || die "HOME nao definido"

IPB_HOME="${MTK_IPBOOST_HOME:-$HOME/.config/mtk-ipboost}"
IPB_STATE="${MTK_IPBOOST_STATE:-$HOME/.local/share/mtk-ipboost}"
BINDIR="$HOME/.local/bin"
LAUNCHER="${MTK_LAUNCHER:-$HOME/.config/opencode-infinite/app/opencode-infinite.sh}"
MARK='# mtk-ipboost hook'
BAK="$LAUNCHER.orig"

# tmp gravavel: /tmp quando existe (Debian), senao cache do usuario
ipb_tmpdir() {
  local d t
  for d in "${TMPDIR:-/tmp}" "$HOME/.cache/mtk-ipboost/tmp" "$IPB_HOME/.tmp"; do
    if [ -d "$d" ] && [ -w "$d" ] && t=$(mktemp "$d/ipb-probe.XXXXXX" 2>/dev/null); then
      rm -f "$t"; printf '%s' "$d"; return 0
    fi
    if mkdir -p "$d" 2>/dev/null && [ -w "$d" ] && t=$(mktemp "$d/ipb-probe.XXXXXX" 2>/dev/null); then
      rm -f "$t"; printf '%s' "$d"; return 0
    fi
  done
  printf '%s' "${TMPDIR:-/tmp}"
}

# 1) launcher
if [ -f "$LAUNCHER" ]; then
  if [ -f "$BAK" ]; then
    cp -p "$BAK" "$LAUNCHER" || die "nao consegui restaurar $BAK sobre $LAUNCHER"
    rm -f "$BAK"
    say "launcher: restaurado do backup $BAK"
  elif grep -qF "$MARK" "$LAUNCHER"; then
    TMPD=$(ipb_tmpdir)
    TMP=$(mktemp "$TMPD/ipb-uninst.XXXXXX") || die "mktemp falhou"
    awk -v mark="$MARK" '
      skip > 0 { skip--; next }
      $0 == mark { skip=1; next }
      { print }
    ' "$LAUNCHER" > "$TMP" || { rm -f "$TMP"; die "falha ao limpar o launcher"; }
    TMPL="$LAUNCHER.ipb-tmp.$$"
    cp -p "$LAUNCHER" "$TMPL" && cat "$TMP" > "$TMPL" && mv -f "$TMPL" "$LAUNCHER" \
      || { rm -f "$TMP" "$TMPL"; die "falha ao gravar o launcher"; }
    rm -f "$TMP"
    say "launcher: bloco do hook removido (sem backup .orig; edicoes do app preservadas)"
  else
    say "launcher: nada a remover"
  fi
else
  [ -f "$BAK" ] && { rm -f "$BAK"; say "launcher ausente; backup $BAK descartado"; }
fi

# 2) auto-reapply no ~/.bashrc e ~/.profile
for RC in "$HOME/.bashrc" "$HOME/.profile"; do
  [ -f "$RC" ] && grep -qF '# >>> mtk-ipboost >>>' "$RC" || continue
  TMPD=$(ipb_tmpdir)
  TMP=$(mktemp "$TMPD/ipb-rc.XXXXXX") || die "mktemp falhou"
  awk '
    /^# >>> mtk-ipboost >>>$/ { skip = 1; next }
    /^# <<< mtk-ipboost <<<$/ { skip = 0; next }
    !skip { print }
  ' "$RC" > "$TMP" || { rm -f "$TMP"; die "falha ao ler $RC"; }
  cat "$TMP" > "$RC" && rm -f "$TMP" || { rm -f "$TMP"; die "falha ao gravar $RC"; }
  say "login: bloco removido de $RC"
done

# 3) comando mtk-ip
if [ -L "$BINDIR/mtk-ip" ] || { [ -f "$BINDIR/mtk-ip" ] && grep -qF 'mtk-ipboost' "$BINDIR/mtk-ip" 2>/dev/null; } \
   || { [ -f "$BINDIR/mtk-ip" ] && grep -qF 'mtk-ip' "$BINDIR/mtk-ip" 2>/dev/null && grep -qF "$IPB_HOME" "$BINDIR/mtk-ip" 2>/dev/null; }; then
  rm -f "$BINDIR/mtk-ip" && say "comando removido: $BINDIR/mtk-ip"
fi

# 4) payload/estado
if [ "$PURGE" = 1 ]; then
  rm -rf "$IPB_HOME" "$IPB_STATE" && say "config e estado apagados ($IPB_HOME, $IPB_STATE)"
else
  say "config preservada em $IPB_HOME; estado em $IPB_STATE (use --purge para apagar)"
fi
say "desinstalado: o launcher original opera como antes"
exit 0
