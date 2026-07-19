---
type: Report
title: "Handoff — ZW3RK mainnet BP cutover: bean replaced the stock cardano-node on node-1"
date: 2026-07-19
---

# ZW3RK mainnet cutover — bean is the live mainnet block producer

Owner-directed emergency cutover (2026-07-19 ~15:00Z, "No stock!"): the ZW3RK mainnet
block producer (node-1, Hetzner, NixOS, colmena repo `~/Projects/zw3rk/nixops`) now runs
**cardano-bean** in place of stock cardano-node. Today's two leadership slots
(192908848 @ 15:32:19Z, 192909203 @ 15:38:14Z) were **knowingly forfeited** — bean's
post-Mithril catch-up could not reach tip in time. First bean forge:
**193106272 @ 2026-07-21T22:22:43Z** (+ 193108871 @ 23:06:02Z, 193205326 @ 07-23T01:53:37Z).

## Landing state

- Branch `mainnet-anchor` (worktree `../bean-mainnet-anchor`), commits `0a27024df`
  (mainnet SlotClock anchor) + `2f224d4d5` (txsub2 era-arm size). **NOT yet on master**;
  not pushed. `node-app:check` + `network-protocols:check` green.
- node-1: stock `zw3rk-pool.service` + `zw3rk-mithril-signer` + `zw3rk-pool-sendmytip`
  **stopped + masked**; stock db INTACT at `/home/zw3rk/db` (rollback:
  `/root/rollback-to-stock.sh`). Bean hand-run (nohup, user zw3rk) via
  `/home/zw3rk/bean/run-bean.sh producer` — **not yet a NixOS unit, no crash supervisor**.
- Bean: jars `/home/zw3rk/bean/lib`; nix runtime `/root/bean-rt/result` (temurin-25 +
  libsodium-vrf/blst/secp256k1, x86_64-linux); db dataset `tank/bean-db`; keys
  `/home/zw3rk/bean-keys/ZW3RK` (agenix symlinks + derived public vkeys, pool-id verified);
  socket `/run/pool/zw3rk.socket`; listen 3000; metrics 12798.
  `BEAN_ENFORCE_VALIDATION=0` (monitor posture, HE-E5 monitor-first).

## Accepted state (artifact-backed)

- **Leadership golden proof**: bean's epoch-644 schedule = exactly the owner's cncli five
  slots, to the second (`/home/zw3rk/bean/leadership-644.ics`; η=6e0530c6…, f=1/20).
  Anchor + η + σ + VRF verified against mainnet ground truth.
- Mithril mainnet bootstrap verified fail-closed (ledger/192842902); off-heap LSM UTxO
  11,097,948 entries; PV 11.0 matches the (former) stock node.
- txsub2 era-arm fix live: 0 size violations post-restart (was: every relay tx pull).
- Relays hold the topology: inbound v14 handshakes from 20.0.0.11/12/13 over wg0.

## Blockers / open items

1. **Catch-up in progress** at cutover time (~8–12 slots/s serial live-follow; Mithril
   aggregator staleness ~17.6h). Verify tip-parity + persistent relay inbound sessions
   before 07-21 22:22Z. A restart RE-BASES to the snapshot slot (does not resume chain
   progress) — avoid restarts near leadership windows.
2. **No supervisor**: a crash kills the pool until manual restart (darwin-2-style
   supervisor or the NixOS unit needed — next step).
3. **Not colmena-ized**: a `colmena apply` on node-1 would resurrect nothing (units
   masked) but the bean service must become `shared/services/bean-pool.nix` (design in
   plan `partitioned-discovering-pie`); until then the deployment is hand-rolled.
4. **Mithril signing paused** (signer masked — needs the cardano-node db format);
   relay-1 relocation is the designed follow-up.
5. **sendmytip masked** — re-enable against bean's socket once at tip (bean serves
   `query tip` to stock cardano-cli).
6. **Enforce flip owner-gated** (HE-E5→E6): monitor posture until a mainnet soak is
   clean. Grafana: mon scrapes 12798 but bean's metric names differ from cardano-node's.
7. Integrate `mainnet-anchor` → master (rebase+ff) on owner ask; annotated
   `deploy/zw3rk-mainnet/<UTC>` tag once tip-parity verified.

## Verification already run

- `Regression_mainnet_byron_slot_offset` (5-slot cncli golden, SlotTime cross-check),
  `MainnetSystemStartGuardTest`, `Regression_txsub2_era_arm_advertised_size`,
  full `:node-app:check` + `:network-protocols:check` — green.
- Live: Mithril chain-of-trust re-verified at boot; leadership .ics matches cncli;
  post-fix violation count 0; monitor-mode banner confirmed in boot log.

## Next safe move

Watch catch-up to tip-parity (`/home/zw3rk/bean/node.log`, metrics :12798); at parity
verify relay sessions persist and `cardano-cli query tip` (against
`/run/pool/zw3rk.socket`) tracks the network, then unmask+re-point sendmytip, tag the
deploy, and stand up supervision BEFORE 2026-07-21T22:22:43Z.
