---
type: Research
title: "Leios upstream diversity — Dijkstra pool-relay record format + the σ-collapse discovery floor (#110 / P1.3)"
---

<!--
Copyright 2026 zw3rk pte. ltd.
Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
SPDX-License-Identifier: Apache-2.0
-->

# Leios upstream diversity — Dijkstra pool-relay record format + the discovery floor (#110 / P1.3)

**Status:** landed on local `master` and darwin-2 launch wiring (source-backed addendum
2026-07-05). The original implementation branch was `task-110-leios-upstream-diversity` off
`ff673d54c`; commit `d5df8e24c` ff-landed the record-format pin, opt-in stake-independent diversity
floor (`--ledger-peer-min-distinct`), regression coverage, and darwin-2 leios launcher wiring. Later
deploy-lockstep `59ab02f23` includes that commit in the deployed bundle stack. See
[lode/plan/forge-adoption-diffusion-improvement-plan.md](../../plan/forge-adoption-diffusion-improvement-plan.md)
§P1.3.

## The RCA premise, corrected against the live node

P1.3's written premise was: *"`--ledger-peers` finds no distinct upstreams because all magic-164
stake advertises that one relay in the peer snapshot — the multi-peer follow degenerates to a single
upstream."* Checked against the **live leios producer** (darwin-2, bundle `7ae6c3c69`, an **ancestor
of master** — master carries everything it runs plus 14 commits) this is **partly stale**:

- The from-genesis fold sees **36 pools** at epoch 35 (`🌐 from-genesis multi-peer … 36 pools`).
- The governor peer set is built **purely from ledger-peer discovery** — PeerSharing defaults **off**
  (`NodeConfig.java:345`) — and the node is observed **following 10–14 distinct** SPO relays with
  distinct IPs/ports (`188.151.158.35:3031`, `152.53.17.13:3010`, `73.54.73.48:3010`, …), resolving
  **~500 pool-relay DNS names** per reconcile (`[dns] … n≈588 ok≈534`).

So the on-chain **Dijkstra pool registrations DO carry distinct SPO relays, and bean already parses
and follows them.** What the stale comment conflated is the **`peer-snapshot.json` bootstrap**
(the ouroboros-leios big-ledger peer snapshot — one relay for 100% of stake, hub-and-spoke) with the
**on-chain pool-registration relays** (36 diverse pools). They are different sources; the floor
operates on the latter.

**The real, residual gap** is the one #110's fix targets structurally: the ledger-peer sample is
**stake-weighted** (`sqrt(σ)` for the all-ledger draw), and on a from-genesis Dijkstra net the σ
fold **under-credits SPO stake** (the P3.1 σ≈0 storm — EB-carried delegations dropped on the RB-only
fold; see [from-genesis-utxo-eb-gap.md](from-genesis-utxo-eb-gap.md)). When σ collapses toward one
pool, `LedgerPeers.selectAll` draws `count` copies of that pool's relay and the resolved set
collapses to a **single upstream** — no corroborating peer, so `bestCandidateBlockNo` reflects only
one hub and the P1.1 VRF gate has nothing better to compare the (possibly stale) tip against.

## The Dijkstra pool-relay record format (pinned)

The relay grammar is **unchanged from Conway** and is what bean already decodes. Dijkstra removes
certificate **tags 0/1** (`stake_registration`/`stake_deregistration`) at decode
(`DijkstraTx.requireNoRemovedCertificateTags`) and **delegates every surviving tag — including
`pool_registration` (tag 3) — to the reused Conway cert decoder**, so the relays field flows through
the exact same path. From `cardano-ledger` `eras/conway/.../conway.cddl` (no local `dijkstra` era
tree yet — the Dijkstra CDDL is a moving Musashi target, but the relay arms have not changed):

```
port             = uint .le 65535
ipv4             = bytes .size 4
ipv6             = bytes .size 16
dns_name         = tstr .size (0..128)
single_host_addr = (0, port/null, ipv4/null, ipv6/null)
single_host_name = (1, port/null, dns_name)      ; an A / AAAA host
multi_host_name  = (2, dns_name)                 ; an SRV host
relay            = [ single_host_addr // single_host_name // multi_host_name ]
pool_params      = ( …, relays: [* relay], … )
pool_registration = (3, pool_params)
```

Two decoders consume this, both **defensive / fail-soft** (unknown discriminants consumed and
ignored; nil-port entries dropped; both IPs of a dual `single_host_addr` split into two dialable
addresses):

- **`Relay.decodeList`** (`ledger-conway`) → typed `Relay.{Address,Host,Srv}`. This feeds the
  **governor** path: `LedgerState.applyPoolRegister` writes `poolRelays[poolId] = params.relays()`,
  read by `LedgerPeerSource` → `GovernorPeerProvider`. **This is the discovery input the floor
  guards.**
- **`ConwayTx.decodeRelay`** (`ledger-conway`) → `host:port` strings on `Cert.PoolRegister.relays()`,
  used by the from-genesis `LedgerPeerHarvest`.

Real-record evidence: the live magic-164 follow decodes ~500 of these without error and dials the
resulting hosts (`152.53.17.13:3010`, `:3031`, `:6001`, …) — the record format is exercised in
production, not just synthetically. A byte-vector regression is pinned in
`Regression_110_leios_pool_relay_discovery` (single_host_addr ipv4 / single_host_name / multi_host_name,
plus an unknown-arm skip).

## The fix — an opt-in, stake-independent diversity floor

- `LedgerPeers.distinctRelays(pools, limit)` — a deterministic, **stake-independent** enumeration of
  the distinct registered relays (dedup by value, bounded). It contributes a σ=0 pool's relay that
  the sqrt weighting would draw with probability zero.
- `LedgerPeerDiscovery.discover(…, minDistinct)` — after the stake-weighted sample+resolve, if fewer
  than `minDistinct` distinct addresses resolved, top up from `distinctRelays` until the floor is met
  or the registered relays are exhausted. The stake-weighted picks keep their order (added first);
  the floor only backfills. Fail-open on unresolvable relays.
- `GovernorPeerProvider.governorPeers(…, minDistinctUpstreams)` applies the floor to the **all-ledger
  fill** only (the big-ledger backbone stays stake-selected), clamped by the target budget.
- `--ledger-peer-min-distinct N` (`NodeConfig`, env `BEAN_LEDGER_PEER_MIN_DISTINCT`), default **0**.

**Non-regression:** `minDistinct <= 0` short-circuits **before** touching `distinctRelays`, so the
return value, RNG consumption and resolver calls are byte-identical to the legacy path.
preview/preprod omit the flag ⇒ 0 ⇒ unchanged (guarded by
`GovernorPeerProviderTest.diversityFloorZeroIsByteIdenticalToTheDefault` and
`Regression_110…previewPreprodPathIsUnchangedWhenFloorOff`).

**Wired for leios only:** `ops/darwin-2/bean-node.sh` + `leios-supervisor.sh` add
`--ledger-peer-min-distinct 5`.

## Acceptance

- Record format decodes to a `host:port` set (all three arms + unknown-arm skip) — regression part (a).
- Ledger-peer discovery yields **≥3 distinct** upstreams from a synthetic degenerate-σ multi-pool set
  where the default (floor off) collapses to one — regression part (b); floor unit tests in
  `LedgerPeerDiscoveryFloorTest` / `GovernorPeerProviderTest`.
- preview/preprod path byte-identical with the floor off — regression part (c).

## What is NOT claimed / next steps

- This does **not** fix the σ under-credit itself (that is **P3.1 / #167** — the EB-aware fold). The
  floor makes discovery robust to it; correcting σ so the *stake-weighted* sample is trustworthy is a
  separate lever.
- Live acceptance ("`bestCandidateBlockNo` tracks the KleioScan tip within a few slots") is still an
  operational check; the source/deploy wiring landing alone is not proof of the target win-rate.
- The Musashi Dijkstra CDDL is a **moving target**; the parse is fail-soft on unknown relay arms, but
  a future era that reshapes the `pool_params` layout around `relays` would still need the Conway/
  Dijkstra cert decoder updated (it already drains trailing fields defensively — ADR-0012).
