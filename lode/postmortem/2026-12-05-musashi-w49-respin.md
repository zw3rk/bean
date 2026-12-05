---
type: Postmortem
title: "Postmortem: Musashi rc-2026w49 respin - live config differed from the staged one, four bean defects found live (2026-12-04/05)"
---

# Postmortem: Musashi rc-2026w49 respin

- **Date:** 2026-12-04 12:00Z (planned respin) to 2026-12-05 19:33Z (last fix on master).
- **Severity:** medium for the Leios testnet (magic-164). Our 20 pools registered and forged, but produced no adopted block for ~4.7 h of epoch 10 and cast no vote through epoch 11.
- **Status:** all four bean defects fixed and deployed on darwin-2. Votes are expected from epoch 12 (2026-12-06T00:00Z). Follow-ups open (see Action items).
- **Components:** genesis stake snapshot, Dijkstra witness rule, producer forge era, own-RB observe, upstream re-tag delta (POOLUPDATE, PlutusV4), relay and peer discovery ops.
- **Host:** darwin-2 (Leios JVM), darwin-5 (Haskell reference), darwin-3 (follower tests), darwin-4 (gates).

## Summary

We prepared for the rc-2026w49 respin that the release notes announced: Dijkstra at slot 0, `systemStart` 2026-12-04 12:00Z, the `testnet/config` genesis. IOG did something else. They re-tagged `rc-2026w49` (16:05Z on 12-04), spun the chain up late (15:00Z-17:15Z), and published a live config whose `systemStart` is 2026-12-03T00:00Z, which starts in Conway PV 11, and which reaches Dijkstra through a governance hard fork at epoch 9 (2026-12-05 06:00Z). The staged config, hashes and pins were all wrong for that chain.

The bean code that had passed a 10/10 devnet on the staged config then met four defects on the live chain, one after another. Each blocked us until fixed. The last one (forged Conway blocks after the governance HF) orphaned every block we made. After `b00fcfb50` our blocks were adopted by the Haskell reference node.

## What IOG did versus what we prepared

| | prepared | live |
|---|---|---|
| tag | `rc-2026w49` at `b7e5a9447` (node `2570ee81`) | moved at 12-04 16:05Z to `f29ddfb0e` (node `2d43d1c5`, Plutus 1.73, full PlutusV4 params, ledger POOLUPDATE #6310, `DijkstraGenesisHash` `cd9ee531...`) |
| start | 2026-12-04 12:00Z, new network | `systemStart` 2026-12-03T00:00Z, early epochs synthesised with faketime, spun up 17:15Z |
| first era | Dijkstra at 0 (`testnet/config`) | Conway PV 11; Dijkstra through a governance HF (enacted epoch 9, 06:00Z 12-05) |
| genesis pools | 0 | one genesis pool under `extraConfig.stakePools`, retired in epoch 0 |
| shelley hash | `d1b19e...` | `a0aac062...`; dijkstra genesis `62db904f...` (369 V4 params, 24 keys) |
| where published | the book and `docs/environments-pre/leios` | the book only after 20:46Z on 12-04; the book still served the old files at 19:55Z |

The 12-04 announcement relayed by the owner (22:30Z) confirmed it: Musashi reborn on w49, full resync, Conway PV 11, Dijkstra HF by governance.

## Timeline (UTC)

2026-12-04
- 12:02 darwin-5 switched to rc-2026w49 (`2570ee81`). IOG bootstrap peers still old: `invalid encoding for perasSupport given NodeToNodeV_16`.
- 13:45 devnet 10/10 on `c61b1739f` (root cause of earlier devnet failure: the shim passed bare `--leios`, which selects the cip wire; upstream uses Notify 18 / Fetch 19 = `demo`). Master FF to `48b180777` at 15:5x, gate green.
- 16:05 upstream re-tag. darwin-5 on `2d43d1c5` by 16:30.
- 17:05-18:39 re-tag delta in bean: `2b74c0041` (POOLUPDATE after SNAP, #6310, Dijkstra only), `b06210cc6` (PlutusV4 369 params), `f0cc32102` (boot-harness fixture). Master FF to `f0cc32102` at 18:39.
- 19:55 IOG respin found live by the fallback check. darwin-5 handshakes V17 but fails `HardForkEnvelopeErrWrongEra` at slot 41: our staged config is the wrong chain.
- 20:46 live config appears on the book. darwin-5 syncs on it 100% at 20:51.
- ~21:15 bean follower (`f0cc32102`) on darwin-3 stalls at slot 22135, `VRFKeyUnknown`. Defect 1.
- 22:25 darwin-2 old Leios JVM stopped; `db/leios` moved to `leios-abandoned-w42-*` (kept).

2026-12-05
- 02:07 genesis fix `3182f907c`; follower byte-identical to darwin-5. Master FF `7f971f4c7` 03:07. darwin-2 redeployed 03:14 (fresh db, `leios wire: W49`).
- 03:26 all 20 pools registered (Conway, no BLS) from RESERVE; 20/20 faucet delegations of 1M ada.
- 06:00 live chain enters Dijkstra (epoch 9).
- ~07:55 darwin-2 frozen at block 10046: `missing required vkey witness 85fa8716...`. Defect 2.
- 10:02 witness fix `4aec99fdb`; 10:27 darwin-2 redeployed on it.
- 10:57-11:11 all 20 pools re-registered with W49 BLS keys (192/96 B) via `bean-wallet pool-registration-transaction`, before the epoch 10 boundary.
- 11:01 `20567b3df`: phase-2-invalid Dijkstra tx needs no pool-owner witness. Master FF `7b06c88f9` 11:34.
- 12:00 epoch 10 begins. Our pools forge; 25+/25+ blocks orphaned by 13:04. Leios silent.
- 12:40 owner sets up the netcup P1/P2 reverse tunnels to darwin-2:3003.
- 13:19 RCA: nobody pulls our chain (0 `is pulling our chain` lines). darwin-5's `cardano-cli ping` of our relay succeeds, so responder and tunnels work.
- 13:52 darwin-2 on master `7b06c88f9`: no `--relay`, `preferIPv4Stack`; peers 2 to 19. Still orphaned.
- 14:56 `66f2da4d4`: own-RB observe fix. The 41 `era wrapper: unexpected array length 5` warnings point at a bare Conway block, i.e. we forge Conway.
- 15:30 root cause of the orphans: forge major frozen at genesis PV 11. Fix `1e7e9752b`.
- 16:16 live: `1e7e9752b` ineffective (supervisor passes `--protocol-major 12` yet era still Conway). Defect 3 deepens.
- 16:22 `b00fcfb50` (scheduled birth is a floor; forged era = max(birth, era of ledger-enacted major)). 16:42 first adopted block; 16:36-16:50: 4 adopted, 6 orphaned (first ~7 min after boot). Master FF `b00fcfb50` 16:51.
- 16:58 `b73124df0` (tip-era floor for the boot window; ledger major 13 is `ERA_NOT_FORGEABLE`). Deployed in a leader gap 17:47: 5/5 adopted.
- 17:35 another session pushed 15 unsigned commits to master (`9802e70c4`). Our signed merge `1d4d99bb2`; full gate RED on 37 failures that pre-exist on `9802e70c4`. Owner (19:33): fast-forward to `1d4d99bb2`, do not revert the other session.
- 18:07 epoch 11: committee 84 seats, tau 3/4; all 20 of our seats KEYLESS. This is correct (see Defect 5).

## Defects found live

### 1. Genesis stake snapshot lost the genesis pool's VRF key (`3182f907c`)

- **Symptom:** follower on the live chain stalls at slot 22135 (epoch 1, Conway): header from the bootstrap pool refused `VRFKeyUnknown`.
- **Cause:** the live shelley genesis keeps funds, stake credentials and pools under `extraConfig.{initialFunds,stakeCredentials,stakePools}.data`. Bean already read that. The genesis stake snapshot was seeded with `poolVrfs == null`, so VRF hashes were resolved from the LIVE pool map. The live chain retires its sole genesis pool in epoch 0, so the epoch-1 set lost it.
- **Fix:** freeze the genesis pools' VRF hashes in the snapshot (ledger `7e72138b` `resetStakeDistribution` semantics). Regression fails without it.
- **Evidence:** darwin-3 follower reached tip, 12 min of following with 0 refusals; stake distribution (30 pools) and the whole UTxO (11031 outputs) byte-identical to darwin-5 at block 9015. Same null seed in `LedgerAccountingGenesisStaking` fixed in `a97dd8cce`.
- **Note:** followers with an old-code checkpoint from epochs 0-2 need a resync.

### 2. Dijkstra owner-witness exemption (`4aec99fdb`, `20567b3df`)

- **Symptom:** darwin-2 frozen at block 10046, `REFUSING ... missing required vkey witness 85fa8716...`. Haskell accepts; tip 10143.
- **Cause:** in Dijkstra a pool re-registration that changes only the BLS key does not require the owners' witnesses (ledger `7e72138b` `Dijkstra/UTxO.hs:170-171,187-202`). Tx `79d8caea` was exactly that: a BLS-only re-registration. A second rule: a phase-2-invalid tx (`isValid == false`) needs no pool-owner witness (`Utxow.hs:512-527`).
- **Fix:** `CertState` tracks pool-param fingerprints; `FoldWitnessRule` takes no owners under W49. `20567b3df` adds the `isValid == false` rule. Both Dijkstra-only and W49-gated.
- **Evidence:** the real tx is the regression (fails without the fix). darwin-3 follower passed block 10047 and reached the live tip with 0 refusals.

### 3. Producer forged Conway blocks after the governance hard fork (`1e7e9752b`, `b00fcfb50`, `b73124df0`)

- **Symptom:** from epoch 10 (12:00Z) every block we forged was orphaned. darwin-5 never saw our hashes. With a local-root probe, darwin-5 rejected them with `HardForkEnvelopeErrWrongEra Conway/Dijkstra` at slots 226507 and 226790.
- **Cause:** a from-genesis producer's forge major was frozen at the genesis PV 11 (`ProducerWiring.forgeProtocolMajorSupplier`; `ForgeLoop` ~1516-1556 took the Conway arm). The chain left Conway through governance, not through a config flag.
- **Fix, three steps.** `1e7e9752b`: forge major = max(startup, enacted, mempool era-pinned). It did nothing live, because `ForgeLoop` took the scheduled birth era over it. `b00fcfb50`: the scheduled birth is a floor; forged era = max(birth, era of the ledger-enacted major), never ahead of the ledger. It was still Conway for ~7 min after boot, before the ledger major was known. `b73124df0`: tip-era floor (the forged block's parent) for the boot window; an unmapped ledger major (13) refuses (`ERA_NOT_FORGEABLE`).
- **Evidence:** darwin-5 `AddedToCurrentChain`; 5/5 adopted after the last deploy, 0 `WrongEra`. The boot-window path itself was not exercised live (first forge 7.7 min after boot).
- **Lesson:** a supervisor override (`--protocol-major 12`) hid the new supplier. A fix that was tested only at unit level shipped as "approved" and was ineffective live; the wiring-level regression (`Regression_w49_forge_era_wiring`) came only on the third attempt.

### 4. Own forged RB was observed in the wrong encoding (`66f2da4d4`)

- **Symptom:** 41 warnings `era wrapper: unexpected array length 5` (`ProducerWiring.java:5785`); our own EB announce and vote were blocked.
- **Cause:** `observeSelfForged` passed the bare 5-element block; `observeForged` expects `[era, block]`. The bare block only exists on the Conway forge arm, which was the lead to Defect 3.
- **Fix:** pass `forged.cardanoBlock()` (era-wrapped). Regression covers Conway, bare (fails), and W49.

### 5. Not a defect: our pools are KEYLESS in epoch 11 (documented)

A BLS key registered in epoch R seats from epoch R+3: SNAP runs before POOLUPDATE (`Epoch.hs:257/:268`), the stamp is `succ e` (`PoolUpdate.hs:115`), the committee reads the set snapshot (`SnapShots.hs:464`, `Forecast.hs:137`, `Praos2.hs:204`). Our registration in epoch 9 therefore seats in epoch 12. A same-key relay re-registration keeps the stamp (`StakePool.hs:342-348`), so the later relay changes did not delay it. Bean matches (`LeiosLedgerCertVerifier.java:593`). The KEYLESS warning text says "two boundaries"; W49 needs three.

### Upstream re-tag delta (`2b74c0041`, `b06210cc6`, `f0cc32102`)

POOLUPDATE after SNAP (#6310) and the 369-parameter PlutusV4 cost model. Opus review found a blocker: the W49 gate in `reapRetiredPools` also hit Conway-rule boundaries (magic-164 epochs 0-3 are Conway), so staged re-registrations were never activated. Fixed by gating on the Dijkstra rule and W49. POOLUPDATE is unit-tested only; the devnet has 3600-slot epochs and no epoch crossing was run.

## Ops issues

- **Respin detection blind spot.** The respin went live at ~17:15Z. We found it at 19:55Z through the darwin-5 fallback check, not through any watcher: IOG published nothing at the time, the book still served the old files, and our watcher polled for `AddedToCurrentChain` on the staged config only.
- **Fly relays are W42-only.** They run W42 relay code, useless for W49. darwin-2 first dialled IOG's bootstrap peer directly. The Fly relay-egress alarm stayed DOWN. Fly is retired for Leios; the token is moved to the retired secrets area, not revoked.
- **darwin-2 has no IPv6 and sits behind NAT.** It had 2 peers until `--relay` was dropped and `preferIPv4Stack` set (then 19). Its outbound duplex connections are not reused for pulling our chain (inbound duplex is reusable only after 15 min plus a promotion draw, `Core.hs:1335-1366`).
- **Ledger-peer discovery rate.** Our relay entered darwin-5's ledger peers only at 13:08:48Z. Cold-peer promotion runs about one per 3 h per ADDRESS per node, so the lever is more distinct relay addresses. Fix: netcup P1/P2 forward `tcp 3004-3022` to `:3003` and every pool registers a distinct port (BEAN1..10 on 3003..3012, JAVA0..9 on 3013..3022). Effective 18:00Z (POOLUPDATE). The nft table is runtime only.
- **PeerSharing was never the problem.** The `cardano-cli ping` shows `Disabled` because that is the probe's own proposal.
- **Block-push churn on relays.** Relays never enabled `bean.relay.blockPush` while producers did, giving a 5 s no-ack redial (~620/h). Fixed on relay-4 (Hetzner `2.31.222.0/24`) by `services.bean-relay.blockPush`. Fly still churned (retiring).
- **darwin-2 ssh.** The agent refused signing several times ("communication with agent failed", id_rsa not authorised there, a locked laptop screen). Key-file ssh works (see the runbook).
- **Unexplained SIGINT.** The preview and preprod JVMs on darwin-2 both received SIGINT at the same millisecond (2026-12-05T01:34:12Z), shut down cleanly, and were relaunched 11 s later. Sender unknown; no operator action at that time.
- **leios-stall-dump.sh** uses `pgrep -f FullNodeMain | head -1` and can dump the wrong JVM on a three-JVM box.
- **Dashboard.** Genesis epoch was 2026-10-18; every epoch and slot time was wrong until `w49-netcup` fixed it (genesis 2026-12-03T00:00Z).
- **Load.** A 200k ada burst produced the first EBs on the network: 3 announcements, all `missedQuorum`; our votes 0 (EB bodies unfetchable, darwin-5 held none either). Fees ~1.1-1.2k ada per burst.
- **Master red from another session.** `9802e70c4` (15 unsigned commits, 317 files) was pushed by another session. Master is RED with 37 pre-existing `:node-app:test` failures, a `.ledgerState()` boundary drift (225 to 240), and a stale man check (`cardano.bean.mempool.reval.confirmedSet`). Our merge `1d4d99bb2` adds none (`ATTRIBUTION.md`). Not rewritten; no force-push.

## What went well

- The devnet harness (Haskell mesh plus Bean) caught the wire error (bare `--leios` selects the cip wire) before the live chain did.
- Every fix had a regression that fails without it, a primary-source citation in upstream ledger or consensus, and an independent Opus review. Reviews caught real blockers (reap gate, BLS PoP verification, supervisor `rm -rf` of the rollback db).
- Follower tests on darwin-3 against the live chain, compared byte for byte with darwin-5, found Defects 1 and 2 without risking the producer.
- Old databases were kept (`leios-abandoned-w42-*`, `db-w49-wrongcfg-*`, `leios-3182f907c-frozen-*`); no data was lost.
- The darwin-5 local-root probe proved the orphan cause (`WrongEra`) instead of guessing at diffusion.

## What went badly

- We staged a config nobody had published and trusted a release note over the live chain. For ~8 h (12:00Z-20:46Z) the preparation tested the wrong network.
- Three attempts at Defect 3. The first two were reviewed, merged and gated but never exercised through the real wiring (supervisor override, scheduled birth). 4.7 h of our blocks were orphaned.
- Diffusion was investigated first (relay, tunnels, ping) and the forge era last; the 41 decode warnings were the clue that pointed at the era an hour earlier than the diffusion RCA did.
- The `bean-wallet` and `cardano-cli` read-back of Dijkstra pool state is unavailable, so the BLS registrations are verified from transactions, not from state.
- Master was not guarded against unsigned pushes.

## Action items

1. **Forked-branch `certStateAt` pool-param fingerprints** (HIGH). The multi-peer gate's journal cert state has no pool params, so on a fork it still demands owner witnesses (Defect 2 edge). Needs an undo-journal format change.
2. **Slot-aware forge-era supplier** for future hard forks: the first-slot window after an HF is not covered by the ledger-major source.
3. **IOG-side respin detector:** poll the IOG playground, the book config and `cardano-node` tag moves; alert on a changed `systemStart`, shelley hash or tag, not only on `AddedToCurrentChain`.
4. **Persist the netcup nft config** (`inet zw3rk-relay-ports`) in the NixOS config of P1 and P2.
5. **KEYLESS warning text** (`LeiosProducerService.java` ~2713): "three boundaries" on W49.
6. **Master red:** the 37 pre-existing failures and the `.ledgerState()` drift from `9802e70c4`; owner decision on the unsigned commits.
7. From the reviews, still open: phase-2-invalid exemption edge on forked branches; per-process W49 gate (accepts more on history only); unmapped-ledger-major wiring test; POOLUPDATE epoch-crossing test on a devnet with real epochs; V4 evaluation uses the V3 profile; no `DijkstraGenesisHash` check; F1 W49 reconnect seeds votes without announcements; `leios-stall-dump.sh` pgrep; darwin-2 preflight needs a `b2sum` fallback; Dijkstra pool-state read-back.
8. Verify in epoch 12 (2026-12-06T00:06Z): all 20 seats keyed, own votes in certificates.

## Evidence

`bean-agent-work/claude/wave-1122/w49-respin/` (`GENESIS-EXTRACONFIG.md`, `DIJKSTRA-WITNESS.md`, `FORGE-ERA.md`, `OWN-RB-OBSERVE.md`, `LIVE-DIFFUSION-RCA.md`, `PEER-DISCOVERY.md`, `BLS-SEATING.md`, `POOLS-BLS.md`, `LOAD-EB.md`, `DASHBOARD-W49.md`, `D2-*.md`); `bean-agent-work/claude/wave-1122/muse/w49delta-REPORT.md`; `bean-agent-work/grok/TODO.md` (2026-12-04 to 12-05 entries); live config under `bean-agent-work/leios-w49-upstream/config-live-20261204/`. Gate evidence under `wave-1122/localgate/<sha>/`.
