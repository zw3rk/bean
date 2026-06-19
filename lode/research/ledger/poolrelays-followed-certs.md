---
type: Research
title: "`poolRelays` stale: not updated from followed pool re-registration certs (#38)"
---

# `poolRelays` stale: not updated from followed pool re-registration certs (#38)

> Found 2026-06-18 by the relay self-check (`RelayHealthCheck`). bean's view of its own pools'
> registered relays is stale — it reflects only the bootstrap snapshot seed, not the re-registrations
> the node has since followed on-chain. Network-harmless (the chain is correct; peers discover us
> fine) but it misleads bean's peer discovery + self-diagnostics.

## Symptom

The `🩺 [relay]` self-check (49 passes over ~8 h, all identical) reports:

```
🩺 [relay] BEAN1 relay1.bean-pool.preview:3001 ✗ UNREACHABLE   ← stale placeholder
🩺 [relay] BEAN2..BEAN10 — no registered relay known yet
```

But the **cardano-node oracle** (`query pool-params`, epoch 1332, 100% synced) shows **all 10 pools
correctly registered with `x.zw3rkpool.com:3001`**, margin 0.05, metadata. So the on-chain relays are
fine — bean's `LedgerState.poolRelays` is wrong. (This corrected an earlier mis-diagnosis that the
on-chain relays were broken; they are not.)

## What is correct (proven)

- **Cert decode** — `Relay.decodeList` + `StakeDelegationCerts.decodeCertificates` (case 3, pool
  registration). The only existing test used an *empty* relay list; a new regression
  (`StakeDelegationCertsTest.decodesPoolRegistrationWithASingleHostNameRelay_realCardanoCliCert`,
  commit `e6ddcac5`) decodes a **verbatim cardano-cli cert** (relay `x.zw3rkpool.com:3001`, margin
  1/1, Conway tag-258 owners) and **passes** — relay + margin survive.
- **Apply** — `LedgerState.applyStakeCerts` → `putPoolParams` → `poolRelays.put(hex, relays)` (only
  when relays non-empty; never rolled back, never reset elsewhere). Correct in isolation.
- **Fold plumbing** — `LedgerStateTracker.applyTxBody` extracts certs (`fromTxBody`) and applies them
  for every valid followed tx; the live node logs **0** `skipping tx … failed to decode`.
- **Seed** — `FullNodeMain:1420` already calls `seedPoolRelays(loadStakePoolParams(snapshot))`. The
  snapshot-1329 simply has BEAN1's *old* relay and none for BEAN2–10 (their `x.zw3rkpool.com` reg is
  post-snapshot).

## So the gap is upstream of `putPoolParams`

The followed pool **re-registration** certs are not reaching `putPoolParams` with their relays, even
though the decode + apply are correct and no tx is skipped. Two remaining suspects, to pin with a
**full real re-reg tx body** (not just the cert):

1. `StakeDelegationCerts.fromTxBody` — the tx-body map walk (`forEachMapEntry`/`skipValue`) may
   mis-handle a field of a real build-raw/`transaction build` re-reg tx (Conway inputs are a tag-258
   set, etc.) and return empty certs → `applyStakeCerts` never called for it.
2. The multi-peer feed may not surface these specific blocks' txs to the tracker (same family as the
   σ-drift "follow can miss re-regs" that was *worked around* by snapshot-seeding the VRF keys, never
   root-fixed).

## Test + fix plan (+/- + regression)

- **Positive:** decode a **full** re-reg tx body via `fromTxBody` and assert the `PoolRegistration`
  (with relay) is extracted; apply it via `LedgerStateTracker` and assert `relaysOf(poolId)` returns
  the relay.
- **Negative:** a tx with no certs / a malformed cert array → no spurious pool registration; a
  re-reg with an empty relay list does not clobber a prior non-empty value.
- **Regression:** the exact failing path once pinned (a `fromTxBody` vector for a real re-reg, or a
  multi-peer-feed replay), asserting `poolRelays` tracks the followed re-reg.
- **Fix:** whichever of (1)/(2) is the culprit; if the feed, the deeper fix overlaps the σ-drift feed
  gap.

Note: a parallel symptom for the same feed gap is the **VRF keys** (σ-drift #35), worked around by
`seedPoolVrfKeys` from the snapshot. Relays have the analogous stale seed with no live update.
