---
type: Report
title: Leios (magic-164) node-runner handover — run it alongside preview/preprod
date: 2026-07-03
---

# Leios (magic-164) node-runner handover

Hand-off of the **magic-164 (Leios/Dijkstra "Musashi") block-producing node** to the agent that
runs, monitors, and maintains the **preview** and **preprod** producers. The leios node runs as a
**third supervised JVM on darwin-2**, next to those two. This note is a pickup guide, not a new
capability claim.

> **UPDATE 2026-07-04 — read this first; it supersedes the stale bits below.**
> - **Branch:** `leios-m8` is now **fully merged into master**; master decodes Dijkstra and runs the
>   leios producer. The "code lives on `leios-m8` / master can only decode Conway" claim below is
>   **outdated** — build leios from **master**.
> - **Live bundle:** the box now runs **`cardano-bean-00e17ec4b`** — **pv-12 Dijkstra RB forge** (flipped
>   from pv-11, commit `eb2fbe0bd`) **+ the #124 single-peer-follow watchdog + the EB-fetch/decode fixes**
>   (`b9b0f7fae`). bean forges **era-correct arm-8 RBs at pv 12** — the correct era for Musashi (KleioScan
>   confirms Musashi is Dijkstra/pv-12). The pre-flip pv-11 provenance snapshot is superseded.
> - **Adoption is NOT a "topology frontier."** Musashi is a **real multi-SPO Leios testnet** — other SPOs
>   register pools on-chain and forge blocks. bean's gap was a **single, fragile `--target` follow** of one
>   relay. The fix is code: the #124 watchdog (landed) + **multi-peer follow of the real SPOs**
>   (`--ledger-peers`/`--peers`, #110). See the reframed "#172 residual" section below.

## Landing state

- **Branch/master:** `leios-m8` is **fully merged into master** (master is ahead, 0 behind); master
  carries the Dijkstra byte codecs + the leios producer, so build leios from **master** — see
  [[leios-m8-grafted-onto-master]]. *(The earlier "code lives on `leios-m8`; master decodes Conway only"
  framing is retired.)*
- **Live bundle on darwin-2:** `cardano-bean-00e17ec4b-darwin-arm64` — **pv-12 Dijkstra forge** +
  **#124 follow watchdog** + the EB-fetch/decode fixes, on top of #170 follow-reorg + #171
  adopt-best-before-forge live-safe + #172-B EB poison-pill decode fix. Healthy: follows the chain,
  computes σ/leadership, forges era-correct arm-8 RBs, diffuses, reorgs; `CborException`/reconnect churn
  is flat, fork depth is ~1. *(Was `cardano-bean-47979af07` at the time this note was first written —
  pre-flip, pv-11.)*
- **Rollback bundles kept on the box** (instant revert): `cardano-bean-5b05508b6` (#170+#171),
  `cardano-bean-c48d675ac` (#170 only), `cardano-bean-fa64ea1c5` (pre-reorg). Each supervisor edit
  leaves a `~/bean/leios/leios-supervisor.sh.bak-<sha>`.

## Topology — three JVMs on darwin-2 (memorize)

darwin-2 runs **three** legitimate bean producers at once (see [[leios-node-moved-to-darwin2]],
[[darwin2-two-node-setup]]):

| net | port | db | launch + supervise | notes |
|---|---|---|---|---|
| preview | 3001 | `~/bean/db/preview` | git-tracked **`ops/darwin-2/`** (bean-node.sh + bean-supervise.sh) | 20 pools; hidden env `JAVA_TOOL_OPTIONS=-Dcardano.bean.peer.leadership.off=true` (#158) |
| preprod | 3002 | **`/Users/angerman/db/preprod`** | git-tracked **`ops/darwin-2/`** | keys-preprod |
| **leios** | **3003** | `~/bean/leios/db/leios` | `~/bean/leios/leios-supervisor.sh` (its own — Musashi genesis-reset) | **this handover** |

> **Updated 2026-07-03 (ops overhaul):** preview + preprod are now launched by the **git-tracked
> `ops/darwin-2/bean-node.sh`** (uniform `-Xmx5g`+G1+forge-log; resumes never clears) and kept up by a
> **crash supervisor `ops/darwin-2/bean-supervise.sh`** (nohup loop — launchd can't load over SSH). Deploy
> is rsync-**from-git** + a tag per deploy (`ops/darwin-2/deploy.sh`); **never hand-edit scripts on the
> box.** See [ops/darwin-2/README.md](../../ops/darwin-2/README.md) + the CLAUDE.md "darwin-2 producer
> ops" section. The old `~/bean/restart-*.sh` sprawl is being retired (#103). **The preprod db is
> `/Users/angerman/db/preprod`** (cwd `/Users/angerman`, default `db/preprod`) — the earlier
> `~/bean/preprod/db` here was wrong (that dir holds only its `node.log`). leios keeps its own supervisor
> for now (genesis-reset logic the uniform launcher doesn't replicate — unify later).

- **The leios node is `--network leios --target leios-node.play.dev.cardano.org:3001:164
  --db-dir db/leios --producer --listen 3003 --leios-wire demo --protocol-major 12 -Xmx3g`.** `--db-dir`
  isolates its chain db at `~/bean/leios/db/leios` (never collides with preview's `db/preview`).
  The single `--target` of one relay is the **fragile follow** being replaced by multi-peer follow of the
  real Musashi SPOs (`--ledger-peers`/`--peers`, #110) — see the reframed "#172 residual" below.
- **CRITICAL: manage the leios JVM ONLY by its unique `--target …:164` marker.** `pkill -f
  FullNodeMain` kills **all three** producers. To restart just leios: `pkill -f leios-supervisor.sh`
  then `kill` the pid from `pgrep -f 'target leios-node.play.dev.cardano.org:3001:164'`, then relaunch
  the supervisor with `nohup`.
- ~4.6–5G+ combined on the 16GB/8-core box — memory is tight but bounded; do not add a 4th heavy JVM
  without headroom.

## Keys / KES — per-network, watch the expiry

- Leios keys live in `~/bean/keys-leios/` (20 pools BEAN1-10 + JAVA0-9). Leios reuses the shared
  **cold + VRF** keys but has its **own hot keys** (KES + opcert, own counter) — see
  [[magic164-first-live-forge]] and the per-network rotation pattern in
  [[preprod-opcert-rotation-network-separated]].
- **KES opcerts were rotated to magic-164 period 23 on 2026-07-03; good ~93 days ⇒ they expire
  ~early October 2026.** When they expire, forging silently stops with `⏭️ [forge] … LED but
  skipped: KES keyPeriod=… outside [0,62)`. Rotate: fresh KES + `cardano-cli conway node
  issue-op-cert --kes-period <cur>` per pool (cur = currentSlot / 129600). magic-164 params:
  `slotsPerKESPeriod=129600`, `maxKESEvolutions=62`, `slotLength=1`, systemStart 2026-05-29. Back up
  `~/bean/keys-leios.bak-*` before rotating. **This is the single most important scheduled maintenance.**

## Public reachability — the relay forward (RL8)

The producer is NAT'd on darwin-2 and cannot accept inbound. Peers reach it via
`x.zw3rkpool.com:3003`, forwarded over **WireGuard `wg-darwin2`** (linux-1 `10.2.0.1` ↔ darwin-2
`10.2.0.4`, userspace wireguard-go so it coexists with darwin-2's home WG) + a **socat** service on
`x86_64-linux-1`. Declarative + persistent in
`~/Projects/zw3rk/infra/ops/modules/bean-relay-forward.nix` (systemd `bean-relay-leios`, firewall
3003); deploy with `cd ~/Projects/zw3rk/infra/ops && nix develop -c colmena apply --on linux-1`. The
other two `x.zw3rkpool.com` IPs already forward :3003. See [[relay-empty-window-nonarchival]] for the
gotcha that anycast probing is misleading — use the deterministic per-machine localhost probe.

## Forge tracking + graphs (same as preview/preprod)

- **The node emits, in `~/bean/leios/`:** `forge-metrics-leios.csv` (per-forge timing),
  `forge-diffusion-leios.csv` (per-forge `n_pulls` = peers that pulled each block),
  `forge-restarts-leios.csv`. These are **node-owned — read-only; never append/rm them** (I corrupted
  them once; restored). Same schema as the preview forge-*.csv.
- **Adoption oracle = KLEIOSCAN, not Koios** (magic-164 is not on Koios). `~/bean/leios/
  watch-forge-adoption-leios.sh` (nohup, read-only, decided-verdict cache) → `forge-adoption-leios.log`:
  for each forged block it fetches `https://kleioscan.com/api/leios/blocks?before=<id>` (paginated,
  50/page, id≈block_no+~460; `?hash=`/`?slot=` params are IGNORED — paginate + compare the hash) and
  compares to bean's hash → ADOPTED/ORPHANED/pending.
- **Forge PDFs render LOCALLY** on a dev box with R (darwin-2 has no R): `make forge-graph
  CSV=<metrics.csv> OUT=<file.pdf>`; `scripts/regen-forge-pdfs.sh` fetches all 3 nets' CSVs + renders
  + the aggregate. **PDFs are LOCAL only — never pushed back to the producer** ([[forge-pdf-generation-is-local]]).
  Known bug #176: the all-3 `regen-forge-pdfs.sh` driver currently fails per-network though a direct
  `make forge-graph` works — investigate before relying on the unattended regen.

## Accepted state (safe to rely on)

- bean is a live forging + diffusing + reorging Leios SPO on magic-164: σ from genesis (2 pools
  funded, VRF-electable), KES period-23 forging, diffusion via RL8, single-peer fork-choice reorg
  (#170), forge on the network tip not a private fork (#171), and no more EB-decode poison-pill wedge
  (#172-B, fork depth 5-13 → 1).
- preview + preprod are untouched by all the leios deploys (only the leios JVM was ever restarted).

## The #172 residual — reframed: era-correctness + stay-current multi-peer follow (not a "topology frontier")

> **CORRECTED 2026-07-04.** The earlier conclusion here — "adoption is a topology frontier; the only
> levers are ops; needs another magic-164 node to *exist*" — was **wrong on two counts** and is superseded:
> (1) the #172-A evidence ("headers delivered in ~150 ms, zero fetched the body") was measured while bean
> forged **wrong-era pv-11 arm-7** blocks, so peers were declining an undecodable block at the header — a
> confound, not a topology limit; and (2) **Musashi is a real multi-SPO Leios testnet** — other SPOs
> register pools on-chain and forge blocks, so there is no shortage of nodes to adopt bean's chain.

**Two concrete, code-shaped fixes, both bean-side:**

1. **pv-12 era-correct forge (LANDED).** bean was forging pv-11 arm-7 onto a Dijkstra/pv-12 network —
   the wrong era by construction. Flipped to `--protocol-major 12` (`eb2fbe0bd`; bundle `00e17ec4b`), so
   bean now emits era-correct arm-8 RBs the network can decode. This alone moves bean from "orphan by
   construction" to "adoption candidate."
2. **Stay-current follow of the real SPOs.** bean's remaining exposure is **currency**: a single, fragile
   `--target` follow of one relay lets it forge on a stale/sibling tip the network already extended. The
   levers, in order:
   - **#124 follow watchdog (LANDED)** — force-reconnect a keepalive-masked single-peer follow stall, so a
     silently-dead link doesn't strand bean at a stale tip.
   - **Multi-peer follow of the real Musashi SPOs** (`--ledger-peers`/`--peers`, **#110**) — discover
     magic-164 SPO relays on-chain and follow several (the `MultiPeerFollower` path preview/preprod use), so
     bean always sees and extends the network's current tip. This is the primary remaining lever.
   - A magic-164 relay swarm for reach/redundancy is a secondary ops nicety, not a precondition.

Do **not** loosen the #171 equal-height self-abandon to "win" — it wedged the live node before.

## Verification already run

- `nix develop -c gradle :node-app:test :storage:test :consensus:test` green on `47979af07`.
- Live: #172-B watch — `CborException`-growth = 0, reconnect-growth = 0 over ~16 min, fork depth → 1,
  node caught up (behind 1–30s), no wedge.
- Forge PDFs: `reports/bean-leios-forges.pdf` renders; preview render regression-checked clean.

## Next safe move for you

1. Keep the leios JVM up via its supervisor (it auto-restarts on crash). Watch `~/bean/leios/node.log`.
2. **Calendar the KES rotation (~early Oct 2026).** That's the one thing that will silently stop forging.
3. Adoption is pursued via the reframed levers above: era-correct pv-12 forge (landed) + the #124 follow
   watchdog (landed) + **multi-peer follow of the real Musashi SPOs** (`--ledger-peers`/`--peers`, #110) —
   a **bean code change**, not just an ops plea. Watch KleioScan adoption verdicts as those land.
4. Deploy mechanics for a future bundle: rsync the `dist/cardano-bean-<sha>-darwin-arm64.zip` to
   `~/bean/`, unzip, point `BUNDLE=` in `leios-supervisor.sh` at it, restart ONLY the leios JVM
   (see Topology). Keep the prior bundle + `.bak-<sha>` for rollback; live-verify a consensus change
   before trusting it (the #171 lesson: synthetic-green ≠ live-safe).

See the session summary: [lode/reports/2026-07-03-leios-adoption-session.md](../reports/2026-07-03-leios-adoption-session.md).
