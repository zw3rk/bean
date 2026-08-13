---
type: Handoff
title: "Operations state at 2026-08-13, to resume after the publication migration"
date: 2026-08-13
status: active
audience: the session that resumes operations after cardano-bean-publication-doc-migration completes
---

# Where operations stand, and what to pick up afterwards

> **Why this exists.** The publication/doc migration freezes and rewrites this repository. This
> document captures live operational state that the migration must not lose, and the concrete next
> actions to resume once it is done. **This file is owner-operations material: route it to
> `bean-ops` and record its new path.** Nothing here belongs in public Cardano Bean.

## Hard deadline — read first

**2026-08-17T12:09:52Z (slot 195402301) is node-1's only elected slot in epoch 649.**
σ = 0.00008524 gives roughly one slot per 5-day epoch, so a failure costs the whole epoch. There is
no averaging-out at this stake level.

The fix that matters for it is already deployed. **Do not deploy to mainnet before that slot**
unless something breaks — a restart costs ~26–30 min of frozen tip, and the forge gate correctly
refuses to forge while catching up, so a badly timed deploy is the main way to lose the block.

## Mainnet (node-1)

| | |
|---|---|
| running | `413557e22`, deployed 2026-08-12T06:15:34Z, tag `deploy/node-1/20260812T061534Z` |
| deploy path | `zw3rk/nixops` → `shared/packages/cardano-bean/default.nix` `src` + `colmena apply switch --on node-1 --impure --build-on-target` |
| rollback | revert nixops `23396a1`, re-apply; `cardano-bean-a3b97000c-jars.zip` retained |
| KES | 57 periods (~86 days) left as of 2026-08-12 |
| kill-switch | `BEAN_ENFORCE_VALIDATION=0` (MONITOR mode, task #26) — preserved across the deploy |

**#204 (withdrawal drain) is deployed but UNPROVEN.** It is verified by 75 regression tests, not by
production. The Aug 17 slot is the only real verification. The defect cost 100% of epoch 648: a tx
admitted ~17s before the epoch boundary drained its reward account exactly at that moment, the
boundary credit changed the balance, and it was forged 14h15m later into block 13782439, which every
stock node rejected.

**master is 14 commits ahead of what mainnet runs.** Ahead-of-deploy work: #53 tx-ingest bounds,
#48/#49 watchdog recalibration, #55 genesis shape. None of it protects the Aug 17 block —
recommendation is to bundle them into the first deploy *after* the slot.

## Leios (darwin-2)

| | |
|---|---|
| running | `cardano-bean-9816c8b1a-darwin-arm64`, restarted 2026-08-13T00:32Z |
| supervisor | `ops/darwin-2/leios-supervisor.sh` — repo copy now deployed (the box had been running the pre-fix one for weeks) |
| state | caught up, `network 0` |
| rollback | `BUNDLE=$BASE/cardano-bean-b10d18f08-darwin-arm64`, retained on the box |

**#55 is fixed and proven in production** — consecutive boots in `~/bean/leios/node.log` read
`🌱 seeded off-heap UTxO from shelley-genesis: 0 initialFunds output(s)` then `2`. Discarding
`db/leios/utxo*` was required and is NOT optional: the raw-base cache key is
`sha256(genesis)+networkId+basePoint` and excludes the bean version, so a fixed bean silently reuses
the cached 0-entry base. Old generations kept as `db/leios/utxo*.pre-genesisfix-20260813T003204Z`.

**19 of 20 pools registered and KEYED**, confirmed by `query-pool-params` against the ledger. Root
cause of the earlier failure: the transaction carried `stake_registration` **cert tag 0**, which
Dijkstra refuses to *decode* (`"Certificates without deposits are no longer supported"`) — a codec
failure, so no rejection reason existed anywhere and the peer silently refetched 83 times. Fixed by
`registrationWithDeposit` (tag 7).

**We cast zero votes.** `votes cast=0 received=116`. Two reasons, in order:
1. **σ = 0** — pools registered with pledge 0 and no delegation cannot be seated
   (`selectCommitteeByStake`). This is the binding constraint.
2. `cardano.bean.leios.w32.enforce` is not passed (only `-Dcardano.bean.leios.eb.enforce=false`).
   Flipping it before stake exists proves nothing.

Disk was cleaned 94% → 73% (129 unused bundles removed; 30 kept — both running plus every
script-referenced rollback target).

## Resume here after the migration

1. **Verify the Aug 17 slot outcome** (or its aftermath). Look for `led=true` then `forged block`,
   then whether it was adopted or ORPHANED. If it was rejected again, #204 is not the whole story.
2. **Fund JAVA9 with ~44 ADA** → `addr_test1qzykudzr6wr52s2hjzpvpvyzd4jjn08lw906635qwq98wv87sfqn0c4r5v75qy0jy996564l78ue90gl9vazgksdznyssheaze`
   then register it (`bean-pool-ops`, tag 7). Pool id `pool1f6zck3zr0lcj3tdl9szlyrw3g8vng5ykjrpsegge77eaxv3ytd9`.
   Exact shortfall was 43,787,156 lovelace.
3. **Delegate to the 20 pool ids** via the faucet's second form. This costs no ADA of ours — the
   faucet delegates its own stake. Both forms are reCAPTCHA-gated and rate-limited to ~1/24h per
   requester, so 20 delegations is ~3 weeks by hand. **Get an API key** — that is the real unlock and
   it is a conversation with the Leios team, not a technical problem. A human must tick the CAPTCHA;
   an agent must not enter the key.
4. **Then, and only then**, flip `cardano.bean.leios.w32.enforce` and expect `votes cast > 0`.
   Verify by σ and by `votes cast`, never by a faucet "success" response.
5. **Deploy master to mainnet** (post-slot), picking up #53/#48/#49.

## Open defects not yet started

- **#56** — `StakeDelegationCerts.java:407` has `case 0 ->` with no era gate, so bean admits and
  re-diffuses transactions no Dijkstra node can parse. Now a divergence risk only (nothing we
  produce emits tag 0), but the same applies to tags 1/5/6.
- **#54** — mempool revalidates once per replayed block during a cold fold (~33→76/sec, every pass
  `full=true`). Mechanism confirmed (rate collapsed to 0.43/sec when the replay ended); **provenance
  deliberately unattributed** — do not blame #204 without checking `a3b97000c`.
- **#35** — an empty stake distribution makes the σ threshold fail **open** chain-wide, because an
  absent issuer sets `leadershipApplicable=false`. Found while diagnosing #55.
- **#45** — restart costs a ~26 min cold fold; the UTxO overlay never resumes by design.

## Nothing is pushed — decide during or after the migration

| repo | state |
|---|---|
| `cardano-bean` | origin `github.com/angerman/cardano-bean.git`, **1,519 commits unpushed** |
| `zw3rk/nixops` | **no remote configured**; carries the mainnet deploy commit + tag |
| `bean-pool-ops` | **no remote configured**, 11 commits; needs the separate owner decision the plan calls for |

`bean-pool-ops` is not `bean-ops`. It holds `leios-keygen`, `query-pool-params`, the tag-7
registration builder, and the runbook scripts.

## Method notes that cost time today

- **`make check` was dishonest** — it reported `BUILD SUCCESSFUL` having executed 13 of 90 tasks.
  Now forces `--rerun-tasks --no-build-cache` and fails unless JUnit XML proves tests ran. Any green
  from before 2026-08-13 carries that caveat.
- **`installDist` needs `-PbeanCutSha=$(git rev-parse HEAD)`** or jars ship as `0.0.0-unpublished`
  and the deployed commit becomes unidentifiable from the box.
- **Never pipe `ls` through `head` when concluding a file is absent**, and never read a log tail
  across a restart boundary — scope by bytes. Both produced false findings today.
- **Two agents in one working tree collide.** Use `isolation: "worktree"`.
