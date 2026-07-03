---
type: Report
title: Handoff — cardanoscan deploy state, genesis staging, token-registry mirror, refold fix
date: 2026-07-03
---

# Infra/ops handoff — cardanoscan surface deploy

Navigation + pickup note for the infra agent. Read alongside the session report
`lode/reports/2026-07-03-cardanoscan-surface-completion.md`.

## Landing state

- **Code:** local master `65e13f8d4` (linear, ff-only). Has the full cardanoscan
  surface + #74 + T5.4/#81 + #72 + #73 + a teammate leios-m8 graft. **Not pushed**
  to origin (origin/master `a95527b3a`) — the graft coordination is the teammate's.
- **Prod bundle (idx.kalxas.com):** `cardano-bean-index-5f78b6094-linux-x86_64` on
  **all 3** nets (preview :1444, preprod :1454, mainnet :1464), all `stale:false`.
  `5f78b6094` = local master at the embrace point; it **predates #72 + #73**, so
  those are NOT in prod yet.
- Bundles present in `/home/angerman/cardano-bean/dist/`: `5f78b6094` (current),
  `a95527b3a` (prior clean surface), `848d5c375`, `c13f79767`.

## Deploy mechanics (verified this session)

- Build+stage+flip: `scripts/deploy-index.sh --rev <rev> --build --restart
  --networks "preview preprod mainnet"`. `--build` alone stages without restart;
  `--restart` alone re-transfers from the build host then restarts. **Default
  bundle name = `git rev-parse --short HEAD`** — so run `--restart` from a worktree
  whose HEAD is the intended bundle, or pass `--rev` explicitly (a bare `--restart`
  on a T5.4 worktree is what accidentally moved prod onto `5f78b6094`).
- Launcher/infra changes: edit `~/Projects/zw3rk/infra/ops/modules/bean-index.nix`,
  `git add` it, then `cd ~/Projects/zw3rk/infra/ops && nix develop -c colmena apply
  --on idx`. Only the changed bean-index units restart (caddy/clickhouse untouched).
- Direct restart (bundle already staged): `ssh root@idx.kalxas.com "systemctl
  restart bean-index-<net>"`. The launcher picks the newest-mtime bundle.
- **A transient local ssh-agent failure** (`communication with agent failed`
  signing `id_rsa`) intermittently blocked the build host + `root@idx` mid-session;
  it self-recovered (`ssh-add -l` shows the keys). If deploys fail on signing,
  re-check the agent, not idx.

## Accepted state (safe to rely on)

- **R5a later-era pparams serve correctly on all 3** — verified `utxoCostPerByte
  4310 / collateralPercent 150 / priceMem 0.0577 / govActionDeposit 100000000000`,
  matching current mainnet.
- **Genesis staged** in `/home/angerman/cardano-bean/config/<net>/`: preview had
  all four; **preprod + mainnet were missing alonzo+conway** — downloaded from
  `book.play.dev.cardano.org/environments/<net>/`, hash-verified (mainnet alonzo
  blake2b-256 `7e94a15f…`, conway `15a199f8…` = known genesis hashes), and staged.
  The launcher adds `--alonzo-genesis`/`--conway-genesis` only when the files exist,
  so R5a assembles only after they're present.
- **CIP-26 token-registry mirror** at `/home/angerman/cardano-bean/token-registry`
  (7967 mainnet `mappings/*.json`), refreshed by the `bean-index-token-registry-sync`
  systemd timer (daily `git fetch --depth 1 + reset --hard`). Mainnet launcher
  passes `--token-registry=<root>` (bean reads `<root>/mappings`, Ed25519-verified).

## Blockers / pickup points

- **`bean-index.nix` changes are STAGED but NOT COMMITTED** in the infra repo
  (`~/Projects/zw3rk/infra`): the mainnet `--token-registry` flag + the
  `bean-index-token-registry-sync` service/timer + the `--alonzo-genesis`/
  `--conway-genesis` accounting flags. They are live on idx (colmena-applied) but
  the infra repo tree is dirty — **commit them** so the config is reproducible.
- **#73 (fast restarts) is not in prod.** Prod `5f78b6094` still re-seeds from
  genesis + re-folds ~13.58M settled blocks (~65 min) on every mainnet restart.
  Deploying `65e13f8d4` fixes it: it writes a **v2 accounting checkpoint** (format
  bumped 1→2; reads v1) carrying the full incremental stake + accumulators, so the
  next restart restores in seconds + folds only the settled delta. First restart
  after the `65e13f8d4` deploy still does one full fold (to write the first v2
  checkpoint); subsequent ones are fast.
- **Do not `git push` local master** without teammate sign-off (the leios-m8 graft).

## Verification already run

- Prod: all 3 `stale:false` on `5f78b6094`; R5a pparams verified (above).
- Code: `:ledger-conway:test` + `:bean-index:test` green on `65e13f8d4`;
  `check-dependency-direction.sh`, `make docs-check`, `tech-debt-check.sh` green.

## Next safe move

To realise #73 (fast restarts) + #72 in prod without touching origin:
`bash scripts/deploy-index.sh --rev 65e13f8d4 --build --restart --networks
"preview preprod mainnet"` (from a worktree at `65e13f8d4`), then monitor the one
full re-fold to `stale:false` and confirm the v2 checkpoint file appears under
`db/<net>/`. Enforce-flips (`-Dcardano.bean.preconway.enact` / `.ratify.enact`)
stay OFF until the cross-check soak is green.
