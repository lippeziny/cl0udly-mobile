# mtk-ipboost 1.0.0

Motor de troca de IP externo para o **Mobile Toolkit** (`opencode-infinite.sh`).
Nao altera o APK e nao precisa de root: instala no `$HOME` do Debian do app e
injeta uma linha no launcher, antes do bloco de entry. O launcher continua
sendo o mesmo; as funcoes de rede (WARP, Tor, proxy, hunt, rotacao quente)
passam a usar o motor novo.

## O que muda em relacao ao launcher original

| Funcao | Original | mtk-ipboost |
|---|---|---|
| `warp_rotate` | `registration delete` + `registration new` (uma identidade por rotacao, com throttle do wgcf) | Corrida paralela de endpoints com a identidade atual; se nao sair `/64` novo, consome um perfil wgcf pronto da piscina e promove no slot inativo |
| `warp_up` | sobe com o perfil atual | idem, com gateway TLS conferido e reparo automatico |
| `gateway_ok` | so `opencode.ai` | TLS no gateway e na API; 2xx/3xx/401/403/404/429 contam como rota viva |
| `hunt_new` | compara so com o IP anterior | conjunto de IPs vistos na sessao + lista de queimados compartilhada + alvo por pais/prefixo + probe opcional |
| `hot_rotate_worker` | tentativas em serie | tenta de novo sozinho; queima o `/64` que respondeu limite e atualiza `hot.state` |
| `tor_rotate` | restart do Tor | `SIGNAL NEWNYM` via ControlPort + cookie; restart so como fallback |
| `proxy_pick` | lista unica | varias fontes (cache + TTL), teste concorrente com TLS, ranking por latencia e memoria de proxies bons/ruins |

## Instalacao (sem root)

1. O app monta `/sdcard/Download/MTK` como `/sdcard` dentro do Debian.
   Copie a pasta `mtk-ipboost/` para `/sdcard/Download/MTK/` no Android
   (neste aparelho ela ja' esta' em `/sdcard/Download/MTK/mtk-ipboost/`).
2. Abra o terminal Debian pelo app (o mesmo que roda o launcher) e rode:

```bash
bash /sdcard/mtk-ipboost/install.sh
```

O instalador:
- confere a sintaxe de tudo antes de tocar em qualquer arquivo;
- copia o payload para `~/.config/mtk-ipboost`;
- faz backup unico do launcher em `~/.config/opencode-infinite/app/opencode-infinite.sh.orig`;
- injeta `# mtk-ipboost hook` + source do `hook.sh` antes do primeiro
  `if [ -z "${OCI_NO_MAIN:-}" ]; then` (idempotente);
- cria o comando `~/.local/bin/mtk-ip`;
- registra um auto-reapply guardado em `~/.bashrc` (e `~/.profile`, se existir).

Se o launcher do app se atualizar pelo GitLab (`UPDATE_CHECK=1`), a linha do
hook se perde. O `mtk-ip` reaplica sozinho na proxima vez que rodar; o
auto-reapply cobre shells interativos; ou rode `mtk-ip install --reapply`.

Depois de instalar: `mtk-ip doctor`.

## Uso

```
mtk-ip hunt [--egress warp|tor|proxy] [--country BR,DE] [--prefix 104.28.]
            [--tries N] [--minutes M] [--interval S] [--probe]
mtk-ip rotate [--egress warp|tor|proxy]
mtk-ip status
mtk-ip ip
mtk-ip pool status | fill [N] | clear
mtk-ip endpoints list | add IP:PORTA | remove IP:PORTA | reset
mtk-ip burned list | add CHAVE | clear
mtk-ip doctor
mtk-ip install [--reapply]
mtk-ip uninstall [--purge]
mtk-ip version
```

`mtk-ip` le a configuracao do app (`~/.config/opencode-infinite/config.env`)
quando invocado de dentro do Debian, incluindo `OC_EGRESS_DEFAULT`,
`PROXY_PORT`, `WARP_WAIT`, `PROBE`, `TARGET_*`. Para ajustar o motor, edite
`~/.config/mtk-ipboost/mtk-ipboost.conf` (chaves comentadas com defaults e
faixas; valor fora da faixa e' corrigido no carregamento).

### Arquivos

| Caminho | Papel |
|---|---|
| `~/.config/mtk-ipboost/mtk-ipboost.conf` | configuracao do motor |
| `~/.config/mtk-ipboost/proxy_sources.txt` | fontes de listas de proxy HTTP |
| `~/.config/mtk-ipboost/endpoints.conf` | endpoints WARP extras (somados aos do app) |
| `~/.local/share/mtk-ipboost/pool/` | perfis wgcf prontos (cada um = um `/64` novo) |
| `~/.local/share/mtk-ipboost/burned.list` | IPs/chaves queimados (24h) |
| `~/.local/share/mtk-ipboost/seen.list` | IPs vistos na sessao (24h) |
| `~/.local/share/mtk-ipboost/ipboost.log` | log do motor |

O contrato com o resto do app e' preservado: `warp-wg/proxy.port`,
`backend.cur`, `wireproxy.{a,b}.conf/.pid/.log`, `slot_{a,b}.port`,
`validated`, `last.flip`, `connect.lock`, `used64`, `rotate.request` e
`hot.state`.

### WARP hibrido (padrao)

1. **Corrida de endpoints** com o perfil atual: abre ate' `IPB_ENDPOINT_RACE`
   wireproxies temporarios em portas efemeras, sonda cada um (TLS pelo proxy +
   `warp=on/plus`), filtra `/64` ja' visto/queimado e promove o vencedor no
   slot inativo. Endpoint sem resposta fica 2h em quarentena.
2. **Identidade nova**: se nenhum endpoint render `/64` novo, gera um perfil
   wgcf novo (piscina, com intervalo minimo e backoff) e repete a corrida com
   ele; promove rotacionando `wgcf-profile.conf`.
3. **Fallback**: se tudo falhar, tenta o `warp_rotate` original.

A piscina se repoe em background (`IPB_POOL_AUTOFILL=1`). Com
`HOT_ROTATE=1`, o `/64` anterior e' queimado na troca bem-sucedida.

## Desinstalacao

```bash
mtk-ip uninstall            # restaura o launcher do backup .orig, mantem config/estado
mtk-ip uninstall --purge    # idem + apaga ~/.config/mtk-ipboost e ~/.local/share/mtk-ipboost
```

## Testes

```bash
bash tests/run.sh
```

Sem rede, sem root, usando um HOME temporario. Cobre funcoes puras (chave
IPv4/IPv6, trace, target, config, extracao de proxy, perfil wgcf, queima,
lock, endpoints, poda de listas, hot.state) e a instalacao/desinstalacao
(idempotencia, backup, injecao, carregamento do hook com `OCI_NO_MAIN=1`,
launcher incompativel, restauracao byte a byte).

## Validacao real (27/12/2026)

Ambiente: Debian 12 do proprio APK (`assets/rootfs/debian-snapshot.tar.gz`),
extraido e executado via proot com os assets do APK (`tor` 0.4.9.11,
`privoxy` 3.0.34, `wgcf`, `wireproxy` 1.1.3, `warp-cli` 1.0, `oc-switchboard`),
instalado com `bash /sdcard/mtk-ipboost/install.sh` (rc=0), `mtk-ip doctor` = OK.

- **Tor**: `mtk-ip rotate --egress tor` -> `103.17.154.224 (T1) via TOR`;
  `NEWNYM` pelo ControlPort -> `185.220.100.241`, confirmado em
  `check.torproject.org/api/ip` com `{"IsTor":true}`;
  `mtk-ip hunt --egress tor --tries 1 --minutes 3 --interval 2` -> aceito
  `45.66.35.22 (T1)` em 18s e, noutra rodada, `109.70.100.2 (T1)` em 14s.
- **WARP**: `mtk-ip hunt --egress warp --tries 1 --minutes 4 --interval 2` ->
  rc=0 em 3m03s, `IP final: 2a09:bac1:1120:a640::590:4b (BR) via WARP`;
  corrida de endpoints achou `188.114.99.1:2408` com `warp=on loc=BR colo=GRU`
  (`2a09:bac5:d1a:37cd::58f:69`), switchboard em `127.0.0.1:40100 -> slots
  40011/40012`; `mtk-ip status` mostrou `rota: ... warp=on via 127.0.0.1:40100`,
  `validated` e `last.flip`. Nenhum `function not implemented` nos logs dos slots.
- **Suite**: `bash tests/run.sh` -> 116 ok, 0 falha(s).

Notas do teste:
- Se a porta `40000` ja' estiver ocupada no processo do app host (ex.: o
  `libocwireproxy.so` do proprio opencode), o switchboard falha com
  `bind: address already in use`. Grave `PROXY_PORT=40100` em
  `~/.config/opencode-infinite/config.env`.
- O primeiro `hunt --egress warp` sem `wgcf-profile.conf` registra a identidade
  inicial (`wgcf register --accept-tos` + `wgcf generate`) e leva ~3 min; as
  trocas seguintes usam a corrida com o perfil atual.
- Termux (`com.termux`) estava instalado sem bootstrap/dataDir; o teste real
  usou o Debian do proprio app, que ja' traz as ferramentas.

## Estrutura

```
mtk-ipboost/
  hook.sh              carregador + overrides, preserva originais como ipb_orig_*
  bin/mtk-ip           CLI
  lib/core.sh          funcoes puras, config, estado, locks, endpoints
  lib/warp.sh          corrida, promocao de slot, rotacao hibrida
  lib/hunt.sh          egress_*, hunt_new, hot worker, hot.state
  lib/pool.sh          piscina wgcf
  lib/proxy.sh         fontes, ranking e selecao de proxies
  lib/proxy_test.sh    teste de um proxy (chamado pelo xargs)
  lib/tor.sh           NEWNYM via ControlPort
  install.sh           instalador idempotente
  uninstall.sh         desinstalador
  mtk-ipboost.conf     config default
  proxy_sources.txt    fontes default
  conf/endpoints.conf  endpoints default
  tests/run.sh         suite de testes
```
