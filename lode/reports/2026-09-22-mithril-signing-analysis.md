---
type: Report
title: "Mithril signing analysis: why the mainnet producer has never sealed a certificate"
---

<!--
Copyright 2026 zw3rk pte. ltd.
Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
SPDX-License-Identifier: Apache-2.0
-->

# Mithril signing analysis — zero sealed certificates in 22 days (2026-09-22)

**Node:** host `node` (node-1), `zw3rk-bean.service`, `--mithril-sign --mithril-aggregator
https://aggregator.release-mainnet.api.mithril.network/aggregator --mithril-party-id
pool1utqhj9g53a5cwg7tyd8neky7jvjlgzuf470adc0e69cp5uuquzx`
**Source:** branch `fix/leios-vote-seed-on-subscribe`, HEAD `22ca59b37`
**Method:** read-only. Source read; `gradle test --tests '*Mithril*'` run locally (205 tests, 0
failures); read-only GETs against the public mainnet aggregator; upstream mithril source consulted for
the epoch offsets. Neither live node was touched. Every conclusion is tagged **CONFIRMED** (mechanism
verified in code or data) or **PLAUSIBLE** (consistent, not fully verified).

## Verdict

**bean's Mithril signer is broken, by exactly one off-by-one.** It is *not* correct-but-ineligible: the
pool is registered every epoch, its stake is large enough to win ~1.6 lottery indices per message
(P ≥ 1 index ≈ 80 %), and every other stage of the signing pipeline — AVK, seed parts, protocol
message hash, lottery, BLS signature, wire format — reproduces byte-for-byte against live mainnet
certificates. The single defect is that the loop looks its own per-epoch BLS key up under the wrong
epoch label: it stores keys under the aggregator's *recording* epoch (`E+1`) but retrieves them with the
*registered-during* offset (`C−2`), so at signing epoch `C` it compares **last epoch's key** against
**this epoch's signer set** and concludes `NOT_ELIGIBLE` every tick, every epoch. Fixing that one line
(`MithrilSignerLoop.java:137`, or equivalently `:527`/`:592`) would let bean sign the one message it
can currently sign — `MithrilStakeDistribution`, once per epoch. Becoming a *meaningful* signer
(hundreds of certificates per epoch) additionally requires implementing `CardanoTransactions`.

## The 31-second transition, explained — CONFIRMED

The tick interval is 30 s (`MithrilSignerLoop.Config.defaults()`, `MithrilSignerLoop.java:226`, wired
at `MithrilSignerService.java:170`). The state line is logged *after* `tickInner()` returns
(`MithrilSignerLoop.java:389-399`), so consecutive transitions are one tick plus that tick's HTTP time
apart — 31–32 s.

`REGISTERED → NOT_ELIGIBLE` is not a de-registration. It is the **first evaluation of the signing path**
after a registration tick:

1. Tick *N* (aggregator's `/epoch-settings.epoch` has just advanced to `C`): `registrationEpoch = C+1 ≠
   registeredEpoch` → `return register(...)` (`:414-419`). `register()` POSTs the key labelled `C+1`
   (`:478` → `MithrilSignerKeyCustody.registerSignerBody(registrationEpoch, …)`, keystore file
   `<db>/mithril-signer/bls-epoch-<C+1>.key`, `MithrilSignerKeyStore.java:69-91`) and returns
   `REGISTERED` (`:496-500`) **without evaluating the signing path**.
2. Tick *N+1*, 30 s later: `signMithrilStakeDistribution(C)` computes `retrievalEpoch = C − 2`
   (`:527`), loads the key labelled `C−2` (`:528`, `MithrilSignerKeyCustody.loadedVerificationKey`,
   `MithrilSignerKeyCustody.java:190-207`), builds the signer set from `/epoch-settings.current_signers`
   (`:533` → `LiveSignerContext.registeredSignerSet`, `LiveSignerContext.java:162-195`) and finds the key
   absent → `NOT_ELIGIBLE` (`:535`). `signCardanoDatabase` does the same (`:592-600`). The combined
   outcome is `NOT_ELIGIBLE` (`rank()`, `:701-711`).
3. Nothing in that comparison changes until the next epoch boundary, so the state is stable for five
   days.

### Why the key labelled `C−2` is the wrong key

bean labels a key with the epoch it **POSTs** in the registration body, which is the aggregator's
recording epoch: `registrationEpoch = epochSettings.epoch() + SIGNER_RECORDING_OFFSET(1)`
(`MithrilSignerLoop.java:112, :415`). So a key posted while the aggregator is at epoch `E` is labelled
`E+1`.

Upstream (mithril-common `entities/epoch.rs`): `SIGNER_RECORDING_OFFSET = 1`,
`SIGNER_RETRIEVAL_OFFSET = −1`, `SIGNER_SIGNING_OFFSET = 2`. The stock signer saves its protocol
initializer under `epoch.offset_to_recording_epoch()` (`E+1`, mithril-signer `runtime/runner.rs`) and
loads it for signing under `epoch.offset_to_signer_retrieval_epoch()` (`C−1`, mithril-signer
`services/epoch_service.rs`). **Store at `+1`, load at `−1`.** bean stores at `+1` and loads at `−2`.

`SIGNER_SIGNING_OFFSET = 2` is real, but it is measured from the epoch *during which* one registers
(`E`), not from the label one posts (`E+1`): a key posted as `E+1` during `E` signs at `E+2 = (E+1)+1`.
The javadoc at `MithrilSignerLoop.java:114-136` conflates the two — it says the round's `registered_at`
"is also the round number a signer itself posted at registration". It is not; the posted number is
`registered_at + 1`. The aggregator's own handler states this (mithril-aggregator
`http_server/routes/signer_routes.rs`): *"The given epoch is the epoch at which the signer registered,
the store works on the recording epoch, so we need to offset"* → `get_signers(epoch.offset_to_recording_epoch())`.

### Live aggregator evidence (read-only GETs, 2026-09-22) — CONFIRMED

| `GET /signers/registered/{E}` | envelope | parties | equals `epoch-settings(657)` | bean present |
|---|---|---|---|---|
| 653 | `registered_at 653, signing_at 655` | 240 | — | yes, stake 1 834 523 759 006 |
| 654 | `registered_at 654, signing_at 656` | 242 | == `current_signers` (0 diff, same set as 655) | yes |
| **655** | `registered_at 655, signing_at 657` | 242 | **== `current_signers` exactly** | yes, stake 1 833 179 553 098 |
| 656 | `registered_at 656, signing_at 658` | 243 | == `next_signers` exactly | yes |
| 657 | `registered_at 657, signing_at 659` | 206 (round still filling) | — | yes (posted 2026-09-21 21:47:20) |
| 658 | HTTP 404 | | | |

So at signing epoch 657 the signer set in force is the round bean registered in **during 655**, i.e. the
key bean **labelled 656**. The loop loads label **655** — the key posted during 654, which signed at 656.
Distinct per-epoch keys are confirmed: bean's `verification_key` differs between `current_signers`
(`7b22766b223a5b3136332c34…`) and `next_signers` (`7b22766b223a5b3136302c31…`). Round 658 is 404 because
`{E}` means "registered during E", which is exactly the semantics bean's javadoc misreads.

### Corroboration from the live log — CONFIRMED mechanism, PLAUSIBLE interpretation

`CARDANO_DATABASE_UNAVAILABLE` is only reachable **after** the membership check passes
(`MithrilSignerLoop.java:592-600` precede the digest at `:605-618`). It appears exactly twice in 20 days
— 2026-09-11 21:45:35–21:47:40 and 2026-09-16 21:46:10–21:48:23 — both times in the ~2-minute window
after bean's local epoch advanced but before the aggregator's `/epoch-settings.epoch` did (the
`REGISTERED` line marks when the aggregator caught up). In that window `current_signers` still belongs
to aggregator epoch `C−1` = round `registered_at C−3`, which **does** contain bean's label-`C−2` key. Two
off-by-ones cancel, membership passes, and the digest fails on the snapshot store. Outside that window
membership fails. This is the live fingerprint of the defect. (Why the MSD half of those ticks did not
report `SIGNED`/`LOTTERY_LOST` is discussed under F7.)

## Answers to the questions

**Q1 — what `NOT_ELIGIBLE` means.** Not a lottery outcome (that is `LOTTERY_LOST`, `:554`/`:639`) and not
"the aggregator does not list us". It is one of two local checks in both entity paths: (a) no key exists
under label `epoch − 2` in memory or on disk (`:528-530`, `:593-595`); (b) a key exists but its 96-byte
vk is not in the party list built from `/epoch-settings.current_signers` (`:533-535`, `:598-600`). On
the live node, keys for every label since ≤653 exist (bean registered every epoch), so (b) is the
branch firing. **CONFIRMED** for the mechanism; **PLAUSIBLE** that it is (b) rather than (a) — `ls
<db-dir>/mithril-signer/` would settle it (expect `bls-epoch-654.key` … `bls-epoch-658.key`).

**Q2 — the one-tick flip.** Above. Registration epoch vs retrieval epoch confusion, yes — but the
registration side is right (the aggregator accepts it every epoch); the retrieval side is off by one.
`Regression_mithril_signing_uses_retrieval_epoch_key` (see F2) encodes the wrong offset by construction.

**Q3 — is the pool too small?** No. Mithril's lottery normalises by the **registered** signers' total
stake (`MithrilSingleSignature.java:127-129` passes `avk.totalStake()`; upstream `ClosedKeyReg.total_stake`),
not by whole-network stake. Registered stake is ≈ 4.24 B ADA of ≈ 21.4 B, so bean's σ is 4.3 × 10⁻⁴,
not 8.6 × 10⁻⁵. With mainnet `k = 1944, m = 16948, phi_f = 0.2`:

| round (signs at) | stake / registered total | φ(σ) = 1 − 0.8^σ | E[indices per message] | P(≥ 1 index) |
|---|---|---|---|---|
| 655 (657) | 1 833 180 / 4 240 086 518 ADA | 9.65 × 10⁻⁵ | **1.63** | **80.5 %** |
| 656 (658) | 1 833 130 / 4 193 109 240 ADA | 9.76 × 10⁻⁵ | 1.65 | 80.9 % |
| 657 (659) | 1 833 418 / 3 876 086 511 ADA | 1.06 × 10⁻⁴ | 1.79 | 83.3 % |

(Even against whole-network stake it would be E = 0.32, P ≈ 28 % — never zero.) With the entity types
bean implements today the ceiling is **one** message per epoch (`MithrilStakeDistribution`), so a
correctly working bean would appear in ≈ 0.8 certificates per 5-day epoch. `CardanoTransactions`
messages (~720 per epoch, every 30 blocks) would raise that to ≈ 580 certificates per epoch. **CONFIRMED**
by arithmetic from the aggregator's published parameters and stakes; the lottery formula bean uses is
the exact upstream rearrangement (`MithrilLottery.java:51-85`, verified by the subagent replaying all
1956 indices of a real mainnet certificate: 1956/1956 win, with `msg ‖ root` ordering; `root ‖ msg`
gives 4/1956).

**Q4 — is the eligibility check reached?** Yes, every tick. The continuous `computed epoch NNN's seed
parts locally (no certificate sealed yet)` log (`LiveSignerContext.java:294-299`) is emitted from
`openSeedParts` (`:235-251`), which precedes the membership check; the open-message check therefore
succeeds and the loop proceeds to `:528-535`. `NO_OPEN_MESSAGE` and `CARDANO_DATABASE_UNAVAILABLE`
appear only in the boundary lag window (F7). **CONFIRMED.**

**Q5 — the HTTP failures.** Incidental. `aggregator.epochSettings()` at `:414` throws → the catch at
`:432-435` returns `ERROR`; no loop state is touched (`registeredEpoch`, the dedupe markers and the
keystore are unchanged), so the next tick resumes exactly where it was. The 13-minute `ERROR` on
2026-09-17 12:57–13:10 (stack at `HttpSignerAggregatorClient.java:137`, a non-200 on
`/epoch-settings`) is an aggregator/network outage with no lasting effect; the ~2-minute `ERROR`s at
the 2026-09-05/06/16 boundaries coincide with the aggregator's own epoch transition. A mid-round
restart re-POSTs the identical key and the 409 is treated as registered (`:479-494`). **CONFIRMED**
that state is preserved; **PLAUSIBLE** attribution of the individual failures (the journal lines
`mithril: signer tick failed` carry the HTTP status).

**Q6 — would a signature verify?** Yes — see "Signing path correctness" below. **CONFIRMED** against
live mainnet certificates, independently of the subagent.

## Findings

Severity: HIGH = prevents any certificate; MEDIUM = operational or latent post-fix defect; LOW = hygiene.
Effort: S = hours, M = days, L = weeks.

**F1 — HIGH — Retrieval label off by one. CONFIRMED.**
`MithrilSignerLoop.java:137` (`SIGNER_RETRIEVAL_OFFSET = 2`), used at `:527` and `:592` for the *key*
lookup. Keys are labelled with the recording epoch `E+1` (`:112, :415, :478`;
`MithrilSignerKeyCustody.java:250-264`). The key in force at signing epoch `C` is labelled `C−1`.
`LiveSignerContext.registeredSignerSet` (`LiveSignerContext.java:164`) correctly fetches round
`/signers/registered/{C−2}` for the *stakes* (that endpoint's `{E}` is "registered during E", proven by
the `signing_at == C` assertion at `:166` passing live) — so the two uses of the same constant need
different values: `−2` for the round, `−1` for the key label. The minimal fix is to look the key up
under `epoch − 1` (or to label keys with `epochSettings.epoch()` instead of `+1` and keep `−2`
everywhere). Effort S. This alone ends 22 days of `NOT_ELIGIBLE`.

**F2 — HIGH (test gap) — the suite encodes the wrong offset. CONFIRMED.**
`Regression_mithril_signing_uses_retrieval_epoch_key.java:81, 97, 119` hand-mints the key under label
`C−2` and puts *that* key in the mocked signer set; its mock aggregator reports `epoch == signingEpoch`
(`:129-131`) so the loop registers under `C+1`, and no test ever checks that the key the loop *registered*
is the key it later *retrieves*. `MithrilSignerLiveWiringTest.java:239-245, 759-763`,
`MithrilSignerOfflineLoopTest.java:195, 292, 412` and
`Regression_mithril_closed_message_submission_is_terminal.java:59, 76` seed fixtures the same way. All
205 Mithril tests pass (`nix develop -c gradle --no-daemon --offline :node-app:test
:node-diagnostics:test --tests '*Mithril*' --tests '*mithril*'` → BUILD SUCCESSFUL, 39 classes, 205 tests,
0 failures, 2 skipped) because they are self-consistent with the defect. The missing test: drive the
loop through a real epoch sequence — aggregator at `E` (register, label `E+1`), advance bean and the
aggregator to `E+2` with `current_signers` containing the key the loop *posted* — and assert `SIGNED`.
Effort S (with F1).

**F3 — MEDIUM — the certificate seed-parts source is dead in production. CONFIRMED.**
`HttpSignerAggregatorClient.latestCertificateMessage` (`HttpSignerAggregatorClient.java:102-123`) parses
`/certificates` list items with `MithrilCertificate.fromJson`, which requires `multi_signature` to be a
string (`MithrilCertificate.java:153`, `str()` throws at `:181-186`). Live list items carry
`aggregate_verification_key, epoch, hash, metadata, previous_hash, protocol_message, signed_entity_type,
signed_message` — no `multi_signature`, no `genesis_signature`, no `metadata.signers`. Every item throws,
is skipped (`:118`), and the method returns empty, so `computeSeedParts` runs on every tick and logs
"(no certificate sealed yet)" while dozens of the epoch's certificates exist. No functional harm today:
the locally computed parts are byte-exact (below). Cost: a misleading log, two extra `/epoch-settings`
+ `/signers/registered` fetches per tick, and a comment (`:104-107`) that is no longer true. Fix: make
`multi_signature`/`genesis_signature` optional for list items, or read only `epoch` + `protocol_message`
there. Effort S.

**F4 — MEDIUM — ~15 MB and 11 GETs per 30-second tick against the public aggregator. CONFIRMED.**
`/epoch-settings` is 2 960 075 bytes (measured). A steady-state tick fetches it **five** times:
`:414`, then `computeSeedParts` (`LiveSignerContext.java:263`) and `registeredSignerSet` (`:163`) once each
for MSD and again for CardanoDatabase — plus `/`, two `/certificates` (33 KB) and four
`/signers/registered/*` (22 KB). `getJson` (`HttpSignerAggregatorClient.java:127-143`) has no cache and
no `Accept-Encoding`. ≈ 15 MB × 2880 ticks ≈ 43 GB/day, ≈ 32 000 requests/day, for a loop that does
nothing. Fix: fetch `/epoch-settings` once per tick and pass it into the context (the interface already
receives `epoch`), and de-duplicate the two entity paths' shared fetches. Effort S.

**F5 — MEDIUM (latent, post-fix) — any 4xx is terminal for the epoch. CONFIRMED mapping, PLAUSIBLE impact.**
`submitSignature` (`MithrilSignerLoop.java:662-680`) treats every `4xx` (`AggregatorHttpException.isClientError`,
`AggregatorHttpException.java:43-45`) as "message closed" and sets the dedupe marker. The aggregator maps
`CertifierServiceError::NotFound → 404`, `AlreadyCertified | Expired → 410 Gone`, other → 500
(mithril-aggregator `http_server/routes/signatures_routes.rs`). A 404 means "no open message for this
entity yet *and* the signature could not be authenticated" — retryable, not terminal. After F1, bean
will sometimes sign the epoch's MSD **before** the aggregator opens it (2026-09-16: bean's first
post-registration tick at 21:49:56, MSD `initiated_at` 21:50:02); the aggregator buffers such a
signature (202) only if it authenticates (`buffered_certifier.rs`: `NotFound` **and**
`signature.is_authenticated()`). With a correct AVK it should; if it does not, the 404 kills the epoch's
only signable message. Fix: treat only 410 as terminal; retry 404 next tick (the dedupe marker already
prevents duplicate 201s). Effort S.

**F6 — LOW — registration costs a tick in a 1–2 minute window. CONFIRMED timing.**
`register()` returns before the signing path (`:419`). Real MSD windows (`metadata.initiated_at →
sealed_at`): 652–655 `:48:02 → :50:03` (2 min), 656 `21:50:02 → 21:51:03` (1 min), 657 `21:47:43 →
21:49:43` (2 min). bean detected the aggregator's flip at 21:47:45 / 21:47:40 / 21:49:25 / 21:47:20
(654–657); its first signing tick would have been 21:48:16 / 21:48:12 / 21:49:56 / 21:47:52 — inside
the window in 3 of 4 epochs, 6 s before initiation in the fourth (see F5). Signing in the same tick as
registration, and/or a shorter tick (10–15 s) around the boundary, removes the margin risk. Effort S.

**F7 — LOW — the boundary lag window mixes aggregator-epoch and bean-epoch state. CONFIRMED mechanism.**
For ~2 minutes each boundary bean's `signingEpoch` is `C` while `/epoch-settings` is still `C−1`. In
that window `registeredSignerSet(C)` joins `current_signers` of aggregator epoch `C−1` (round `C−3`'s
vks) with round `C−2`'s stakes (`LiveSignerContext.java:176-193`), and `computeSeedParts(C)` joins
`next_signers` of `C−1` (round `C−2`) with round `C−1`'s stakes (`:264-286`). Adjacent rounds differ by
0–5 parties (653→654 +2, 654→655 ±0, 655→656 +3/−2), so the join sometimes throws and sometimes builds
a chimeric AVK (vks from one round, stakes from another). Today this is what lets membership pass in
the window (the `CARDANO_DATABASE_UNAVAILABLE` evidence). Given `rank()` (`:701-711`) — `LOTTERY_LOST`
(5) and `SIGNED` (6) would have outranked `CARDANO_DATABASE_UNAVAILABLE` (3) — the MSD half of those
ticks most likely won the lottery, POSTed a signature over a wrong AVK root, received a 4xx, and was
masked as `ALREADY_SIGNED` (2). **PLAUSIBLE**; `journalctl -u zw3rk-bean | grep "rejected by the
aggregator"` around 2026-09-11 21:45 and 2026-09-16 21:46 would confirm or refute it. Post-fix the window
is harmless (membership fails, `NOT_ELIGIBLE` for two minutes) but the cleanest fix is to skip the
signing path unless `epochSettings.epoch() == signingEpoch`. Effort S.

**F8 — LOW — lottery parameters read from a deprecated field. CONFIRMED (subagent).**
`SignerAggregatorClient.java:147-155` reads `signer_registration_protocol` (OpenAPI: `deprecated:
true`, semantically the *registration* parameter set) and `MithrilSignerLoop.java:428` feeds it to the
lottery. Identical to the certificates' `metadata.parameters` on mainnet today (`k 1944 / m 16948 /
phi_f 0.2`), so no divergence. Prefer the open message's / latest certificate's parameters. Effort S.

**F9 — LOW — `cardano_database_merkle_root` is never pinned against a real certificate. CONFIRMED (subagent).**
`MithrilImmutableTrioByteExactTest` pins per-file bytes and `MithrilMmrTest` pins the upstream MMR
golden, but no test folds them into a root and compares to a live `CardanoDatabase` `message_parts`.
Irrelevant on the snapshot-bootstrapped producer (it cannot sign CardanoDatabase at all). Effort S to
add once a from-genesis store exists.

**F10 — LOW — observability.** The two `NOT_ELIGIBLE` branches are indistinguishable, and the state line
carries no reason. Logging the label looked up, whether a key was found, the set size, and (when found)
the `signer_index` would have made this a 5-minute diagnosis. Effort S.

## Signing path correctness (Q6) — CONFIRMED against live mainnet data

A subagent audited the cryptographic path with independent Python re-implementations replayed against
real certificates; I re-derived its two load-bearing claims myself from today's aggregator data:

- **AVK.** `MithrilAvk.build` (`MithrilAvk.java:100-128`): sort by (stake asc, vk bytes asc), leaf
  `vk96 ‖ stake_BE64` (`:72-80`), Blake2b-256, `n + nextPow2(n) − 1` heap, absent child `H([0])`.
  Rebuilding the epoch-657 AVK with bean's production recipe (`current_signers(657)` vks ×
  `/signers/registered/655` stakes) gives root `19459ef3…56eb4f`, 242 leaves, total
  `4240086517529773` — **byte-identical** to the live epoch-657 certificate's
  `aggregate_verification_key`. bean's `signer_index` would be 87.
- **Protocol message.** `ProtocolMessage.computeHash` (`ProtocolMessage.java:129-136`) = SHA-256 over
  `key ‖ value` in `PartKey` declaration order (`:49-61`). Reproduces the real epoch-657 MSD
  certificate's `signed_message`; alphabetical order does not.
- **Seed parts.** `computeSeedParts`'s recipe (`next_signers(657)` × round 656 stakes) reproduces the
  MSD-657 certificate's `next_aggregate_verification_key` byte-for-byte (243 leaves, total
  `4193109239932507`, `"hasher":null` included); `next_protocol_parameters` = `cc6da4ed…e578` =
  `MithrilSeedParts.protocolParametersHashHex(1944, 16948, 0.2)` (pinned in `MithrilSeedPartsTest`).
- **Lottery.** `Blake2b-512("map" ‖ msg ‖ index_LE64 ‖ σ)` (`MithrilBlsVerifier.java:79-86`), `ev` read
  little-endian, exact-rational Taylor comparison with error factor 3 (`MithrilLottery.java:51-85`),
  indices `0..m−1` (`MithrilBls.java:130`), denominator = registered total. 1956/1956 indices of a real
  mainnet certificate win under bean's check.
- **BLS.** blst min-sig, `msgp = msg ‖ avkRoot` (`MithrilBls.java:127`, mirrored by
  `MithrilStmVerifier.java:89-90`), empty DST, PoP `k1 ‖ k2`. The aggregator accepting bean's
  registration every epoch (it verifies the PoP and the KES signature over `vk ‖ pop`) is ground truth
  for scheme, DST and PoP layout.
- **Wire.** `/register-signatures` = `entity_type, party_id, signature, indexes, signed_message`
  (`MithrilSignerWire.java:328-338`), `signature` = hex of `{"sigma":[…],"indexes":[…],"signer_index":N}`
  (`:239-252`), MSD beacon `{"MithrilStakeDistribution": E}`. Matches upstream `openapi.yaml` and the
  single signatures embedded in real certificates. Including `signed_message` is what allows the
  aggregator to authenticate and buffer an early signature (F5).

Conclusion: if F1 is fixed, the signature bean POSTs would verify and be aggregated. Nothing else in the
pipeline needs to change for `MithrilStakeDistribution`.

## What would have to change to seal a certificate

Ordered; each step is independently useful.

1. **Fix the key-label offset** (F1) — look the key up under `epoch − 1` at `MithrilSignerLoop.java:527`
   and `:592`, keep `−2` for the round in `LiveSignerContext.java:164, :264`, and rewrite the
   `SIGNER_RETRIEVAL_OFFSET` javadoc (`:114-136`) to separate "registered during" from "posted as".
   Rewrite the four fixtures in F2 and add the epoch-sequence regression. **S.** Expected result:
   bean appears in the epoch's `MithrilStakeDistribution` certificate ≈ 80 % of epochs — one certificate
   per five days.
2. **Make 404 retryable, 410 terminal** (F5) and **sign in the registration tick / gate on
   `epochSettings.epoch() == signingEpoch`** (F6, F7). **S.** Removes the boundary-race losses.
3. **Fetch `/epoch-settings` once per tick** (F4) and **tolerate list-item certificates** (F3). **S.**
   Cuts aggregator traffic ~5× and makes the primary seed-parts source live.
4. **Implement `CardanoTransactions` signing.** The bulk of mainnet certificates (one every 30 blocks,
   ≈ 720 per epoch). Message = `cardano_transactions_merkle_root` (a Merkle-map of per-block-range
   Merkle trees over transaction hashes, upstream `mithril-common/src/crypto_helper/merkle_map.rs` and
   `signable_builder/cardano_transactions.rs`) + `latest_block_number`, over the beacon the aggregator
   advertises (`cardano_transactions_signing_config: security_parameter 100, step 30`). bean has the
   blocks; the work is the byte-exact prover and an open-message beacon source. **L (weeks).**
   Expected result at this stake: ≈ 580 certificates per epoch.
5. **`CardanoStakeDistribution`** — Merkle root over the epoch's (pool, stake) distribution. bean has σ,
   but the code's own B2 note records ppm-level differences from the aggregator's recorded stakes; a
   byte-exact match is not assured. **M**, with that risk.
6. **`CardanoDatabase`** — needs a from-genesis `ImmutableDb` on the producer (it is
   snapshot-bootstrapped, hence `CARDANO_DATABASE_UNAVAILABLE`). Operational: re-sync from genesis or
   the M8 plan. **M**, plus F9's pinning test.

"Nothing to do, the pool is too small" is **not** the truth: at current stake the pool should win
indices in four of every five messages.

### Operator checks that need no code change

- `ls -l <db-dir>/mithril-signer/` — expect `bls-epoch-654.key … bls-epoch-658.key`; the vk of
  `bls-epoch-656.key` is the one in `epoch-settings(657).current_signers`, `bls-epoch-655.key` the one
  the loop actually loads.
- `journalctl -u zw3rk-bean | grep -E "mithril: (submitted|.*rejected by the aggregator|registered
  signer|signer tick failed)"` — the `rejected by the aggregator (HTTP …)` lines around 2026-09-11 21:45
  and 2026-09-16 21:46 decide F7; the `tick failed` lines carry the HTTP statuses behind Q5.

## Coverage

**Examined.** All of `node-app/src/main/java/com/zw3rk/bean/node/mithril/` relevant to signing
(`MithrilSignerLoop`, `LiveSignerContext`, `MithrilSignerService`, `MithrilSignerKeyCustody`,
`MithrilSignerKeyStore`, `SignerAggregatorClient`, `HttpSignerAggregatorClient`, `AggregatorHttpException`,
`MithrilSingleSignature`, `MithrilBls`, `MithrilAvk`, `MithrilSeedParts`, `MithrilSignerWire`, `Lottery`,
`BeanMithrilChainObserver`), the verifier side in `node-diagnostics` (`MithrilStmVerifier`,
`MithrilLottery`, `MithrilBlsVerifier`, `ProtocolMessage`, `MithrilMerkle`, `MithrilCertificate`), the
tests named in F2 plus `MithrilSeedPartsTest`, `SignerAggregatorClientTest` and the `live-652` fixtures;
git history of the loop (the `−2` offset landed 2026-08-30 in `da1caba8a`, merged `9883e3e98`). Tests:
205 Mithril tests run locally, 0 failures, 2 skipped. Aggregator (read-only): `/`, `/epoch-settings`,
`/signers/registered/653–659`, `/certificates`, 26 individual `/certificate/{hash}` (bean appears in the
`metadata.signers` of none), `/artifact/mithril-stake-distributions`. Upstream mithril: `entities/epoch.rs`,
signer `runtime/runner.rs` + `services/epoch_service.rs`, aggregator `signer_routes.rs`,
`signatures_routes.rs`, `services/certifier/buffered_certifier.rs`, `entities/signed_entity_type.rs`.

**Not examined.** The live journal beyond the excerpt supplied and the live keystore directory (both
would upgrade Q1's branch and F7 from PLAUSIBLE to CONFIRMED); the exact `is_authenticated` predicate in
the aggregator's signature authenticator (F5's buffering path); the individual HTTP statuses behind the
2026-09-05/06 boundary `ERROR`s; the snapshot download / ancillary verification side of the Mithril
code (`MithrilAggregatorClient`, `MithrilAncillaryVerifier`, `MithrilArchive`, digesters), which is not
on the signing path; `make policy-check` (RED for a pre-existing unrelated gitleaks allow-list, per the
task brief). No source file was modified; neither live node was touched.

## Evidence appendix

- `/epoch-settings` (2026-09-22): `epoch 657`, `signer_registration_protocol {k 1944, m 16948, phi_f 0.2}`,
  `cardano_transactions_signing_config {security_parameter 100, step 30}`, 242 `current_signers`,
  243 `next_signers`, bean present in both; body 2 960 075 bytes.
- `/signers/registered/{E}` envelopes and party sets: table above; bean's stakes 1 834 523 759 006 (653),
  1 832 313 577 163 (654), 1 833 179 553 098 (655), 1 833 129 893 922 (656), 1 833 417 970 242 (657).
- MSD certificates: 652 `21:48:02→21:50:03`, 653 `21:48:02→21:50:03`, 654 `21:48:02→21:50:03`,
  655 `21:48:03→21:50:03`, 656 `21:50:02→21:51:03`, 657 `21:47:43→21:49:43` (all UTC, `initiated_at →
  sealed_at`); `total_signers` 178 / 182 / 185 / 182 / 116 / 155; bean in none.
- Lottery arithmetic: `phi = 1 − (1 − 0.2)^(stake/total)`; `E[indices] = m·phi`; `P(≥1) = 1 − (1 − phi)^m`.
- Test command: `nix develop -c gradle --no-daemon --offline :node-app:test :node-diagnostics:test
  --tests '*Mithril*' --tests '*mithril*'` → `BUILD SUCCESSFUL in 2m 30s`, 39 classes, 205 tests, 0
  failures, 0 errors, 2 skipped.
