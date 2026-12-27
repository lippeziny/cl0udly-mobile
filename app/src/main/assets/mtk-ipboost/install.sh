#!/usr/bin/env bash
# mtk-ipboost :: install.sh
# Instala o pacote em ~/.config/mtk-ipboost, injeta o hook no launcher do
# app (idempotente) e liga o comando mtk-ip em ~/.local/bin. Nao precisa de
# root: tudo fica no $HOME do usuario do Debian (kakaroto ou root).
#   uso: bash install.sh [--quiet] [--reapply]
#   variaveis: HOME, MTK_LAUNCHER (caminho do launcher), MTK_IPBOOST_HOME,
#              MTK_IPBOOST_STATE, MTK_NO_BASHRC=1 (nao mexe em ~/.bashrc/~/.profile)

set -u

QUIET=0; REAPPLY=0
for a in "$@"; do
  case "$a" in
    --quiet|-q) QUIET=1;;
    --reapply) REAPPLY=1;;
    -h|--help) sed -n '2,9p' "$0" | sed 's/^# \{0,1\}//'; exit 0;;
    *) ;;
  esac
done

say() { [ "$QUIET" = 1 ] || printf '%s\n' "$*"; }
die() { printf 'install: %s\n' "$*" >&2; exit 1; }

SRC="$(cd "$(dirname "$0")" && pwd)" || die "nao consegui resolver o diretorio do pacote"
[ -f "$SRC/hook.sh" ] && [ -d "$SRC/lib" ] && [ -d "$SRC/bin" ] || die "pacote incompleto em $SRC"
[ -n "${HOME:-}" ] || die "HOME nao definido"

IPB_HOME="${MTK_IPBOOST_HOME:-$HOME/.config/mtk-ipboost}"
IPB_STATE="${MTK_IPBOOST_STATE:-$HOME/.local/share/mtk-ipboost}"
BINDIR="$HOME/.local/bin"
LAUNCHER="${MTK_LAUNCHER:-$HOME/.config/opencode-infinite/app/opencode-infinite.sh}"
MARK='# mtk-ipboost hook'
HOOKLINE="[ -r \"$IPB_HOME/hook.sh\" ] && . \"$IPB_HOME/hook.sh\""
BASH_BIN="${MTK_BASH:-$(command -v bash 2>/dev/null || true)}"; [ -n "$BASH_BIN" ] || BASH_BIN="${BASH:-bash}"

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

# 1) sintaxe do payload antes de tocar em qualquer coisa
for f in "$SRC/hook.sh" "$SRC/install.sh" "$SRC/uninstall.sh" "$SRC"/lib/*.sh "$SRC/bin/mtk-ip"; do
  "$BASH_BIN" -n "$f" 2>/dev/null || die "erro de sintaxe em $f; nada foi alterado"
done

# 2) launcher precisa existir e ter o bloco de entry (OCI_NO_MAIN)
[ -f "$LAUNCHER" ] || die "launcher do app nao encontrado em $LAUNCHER (rode dentro do Debian do Mobile Toolkit, como o mesmo usuario do app)"
grep -q '^if \[ -z "\${OCI_NO_MAIN:-}" \]; then' "$LAUNCHER" || die "launcher sem o bloco OCI_NO_MAIN (versao incompativel ou muito antiga): $LAUNCHER"

# 3) copia do payload (preserva config, sources e endpoints do usuario)
mkdir -p "$IPB_HOME/lib" "$IPB_HOME/bin" "$IPB_HOME/conf" "$IPB_STATE" "$BINDIR" || die "nao consegui criar os diretorios de destino"
if [ "$SRC" != "$IPB_HOME" ]; then
  cp -f "$SRC/hook.sh" "$SRC/install.sh" "$SRC/uninstall.sh" "$IPB_HOME/" || die "falha ao copiar arquivos do pacote"
  cp -f "$SRC"/lib/*.sh "$IPB_HOME/lib/" || die "falha ao copiar lib/"
  cp -f "$SRC"/bin/mtk-ip "$IPB_HOME/bin/mtk-ip" || die "falha ao copiar bin/mtk-ip"
  [ -d "$SRC/conf" ] && cp -f "$SRC"/conf/* "$IPB_HOME/conf/" 2>/dev/null || true
  [ -f "$SRC/mtk-ipboost.conf" ] && cp -f "$SRC/mtk-ipboost.conf" "$IPB_HOME/conf/mtk-ipboost.conf.default" 2>/dev/null || true
  [ -f "$SRC/proxy_sources.txt" ] && cp -f "$SRC/proxy_sources.txt" "$IPB_HOME/conf/proxy_sources.txt.default" 2>/dev/null || true
fi
chmod 755 "$IPB_HOME/bin/mtk-ip" "$IPB_HOME/install.sh" "$IPB_HOME/uninstall.sh" "$IPB_HOME/lib/proxy_test.sh" 2>/dev/null || true
chmod 644 "$IPB_HOME/hook.sh" "$IPB_HOME"/lib/*.sh 2>/dev/null || true
chmod 755 "$IPB_HOME"/lib/proxy_test.sh 2>/dev/null || true
[ -f "$IPB_HOME/mtk-ipboost.conf" ] || cp -f "$IPB_HOME/conf/mtk-ipboost.conf.default" "$IPB_HOME/mtk-ipboost.conf" 2>/dev/null || true
[ -f "$IPB_HOME/proxy_sources.txt" ] || cp -f "$IPB_HOME/conf/proxy_sources.txt.default" "$IPB_HOME/proxy_sources.txt" 2>/dev/null || true
if [ ! -f "$IPB_HOME/endpoints.conf" ] && [ -f "$IPB_HOME/conf/endpoints.conf" ]; then
  cp -f "$IPB_HOME/conf/endpoints.conf" "$IPB_HOME/endpoints.conf" 2>/dev/null || true
fi
say "payload: $IPB_HOME"

# 4) comando mtk-ip em ~/.local/bin
rm -f "$BINDIR/mtk-ip" 2>/dev/null || true
if ! ln -s "$IPB_HOME/bin/mtk-ip" "$BINDIR/mtk-ip" 2>/dev/null; then
  printf '#!/usr/bin/env bash\nexec bash "%s/bin/mtk-ip" "$@"\n' "$IPB_HOME" > "$BINDIR/mtk-ip" \
    && chmod +x "$BINDIR/mtk-ip" || die "nao consegui instalar $BINDIR/mtk-ip"
fi
say "comando: $BINDIR/mtk-ip"

# 5) injecao idempotente no launcher (backup unico .orig)
BAK="$LAUNCHER.orig"
[ -f "$BAK" ] || cp -p "$LAUNCHER" "$BAK" || die "nao consegui criar o backup $BAK"
TMPD=$(ipb_tmpdir)
CLEAN=$(mktemp "$TMPD/ipb-clean.XXXXXX") || die "mktemp falhou"
NEW=$(mktemp "$TMPD/ipb-new.XXXXXX") || { rm -f "$CLEAN"; die "mktemp falhou"; }
cleanup_tmp() { rm -f "$CLEAN" "$NEW" 2>/dev/null || true; }
trap cleanup_tmp EXIT

# remove blocos antigos (marcador + linha do source)
awk -v mark="$MARK" '
  skip > 0 { skip--; next }
  $0 == mark { skip=1; next }
  { print }
' "$LAUNCHER" > "$CLEAN" || die "falha ao limpar injecao antiga"

# insere antes do primeiro bloco de entry
awk -v mark="$MARK" -v hookline="$HOOKLINE" '
  BEGIN { done = 0 }
  { lines[NR] = $0 }
  END {
    for (i = 1; i <= NR; i++) {
      if (!done && index(lines[i], "if [ -z \"${OCI_NO_MAIN:-}\" ]; then") == 1) {
        print mark
        print hookline
        done = 1
      }
      print lines[i]
    }
    if (!done) exit 3
  }
' "$CLEAN" > "$NEW" || die "ponto de injecao nao encontrado no launcher; arquivo original intacto"

if cmp -s "$LAUNCHER" "$NEW"; then
  say "launcher: hook ja' presente e atualizado (nada mudou)"
else
  TMPL="$LAUNCHER.ipb-tmp.$$"
  cp -p "$LAUNCHER" "$TMPL" && cat "$NEW" > "$TMPL" && mv -f "$TMPL" "$LAUNCHER" \
    || { rm -f "$TMPL"; die "falha ao gravar o launcher; original intacto em $BAK"; }
  say "launcher: hook injetado em $LAUNCHER"
fi

# 6) auto-reapply em shell interativo/login: se o app atualizar o launcher, o
#    proximo shell Debian reinjeta o hook. A linha do launcher e' o caminho
#    principal; isto e' rede de seguranca (o app inicia com `bash script`, que
#    nao le .bashrc/.profile; nesse caso `mtk-ip` tambem se cura ao rodar).
install_rc_block() {
  local rc="$1" tmp
  tmp=$(mktemp "$TMPD/ipb-rc.XXXXXX") || return 1
  if [ -f "$rc" ]; then
    awk '
      /^# >>> mtk-ipboost >>>$/ { skip = 1; next }
      /^# <<< mtk-ipboost <<<$/ { skip = 0; next }
      !skip { print }
    ' "$rc" > "$tmp" || { rm -f "$tmp"; return 1; }
  else
    : > "$tmp" || { rm -f "$tmp"; return 1; }
  fi
  cat >> "$tmp" <<'RCBLOCK'
# >>> mtk-ipboost >>>
if [ -x "$HOME/.local/bin/mtk-ip" ]; then
  if ! grep -q 'mtk-ipboost hook' "$HOME/.config/opencode-infinite/app/opencode-infinite.sh" 2>/dev/null; then
    "$HOME/.local/bin/mtk-ip" install --reapply --quiet >/dev/null 2>&1 || true
  fi
fi
# <<< mtk-ipboost <<<
RCBLOCK
  if cmp -s "$rc" "$tmp" 2>/dev/null; then
    rm -f "$tmp"
  else
    cat "$tmp" > "$rc" && rm -f "$tmp" || { rm -f "$tmp"; return 1; }
    say "login: auto-reapply armado em $rc"
  fi
  return 0
}
if [ "${MTK_NO_BASHRC:-0}" != 1 ]; then
  install_rc_block "$HOME/.bashrc" || die "falha ao gravar $HOME/.bashrc"
  # ~/.profile so' quando ja' existe (criar um .profile minimo mudaria o login de quem usa outro)
  [ -f "$HOME/.profile" ] && { install_rc_block "$HOME/.profile" || die "falha ao gravar $HOME/.profile"; }
fi

say "instalado: mtk-ipboost $(sed -n 's/^IPB_VERSION="\(.*\)"/\1/p' "$IPB_HOME/lib/core.sh" 2>/dev/null | head -n1)"
say "proximo passo: mtk-ip doctor   (ou: mtk-ip hunt)"
exit 0
