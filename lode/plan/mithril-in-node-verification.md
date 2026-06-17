---
type: Plan
title: "Plan — in-node Mithril snapshot verification (ADR-0013 track 1)"
---

# Plan — in-node Mithril snapshot verification (ADR-0013 track 1)

- **Status:** DONE — Tier 1 + Tier 2 implemented + the cardano-database Merkle-root
  content binding + stake>2^53 precision lock, all validated against real certs and
  **proven live** (`make snapshot → make node` on darwin). The in-node *download* it
  paired with shipped too ([ADR-0014](../decisions/0014-in-node-mithril-download.md)).
  Only deferred item: per-file MKProof membership ("Phase B"). The "Open questions"
  section below is **pre-implementation residue** — all resolved in the body.
- **Date:** 2026-06-15
- **Implements:** [ADR-0013](../decisions/0013-genesis-sync-and-bootstrap-trust.md)
  track 1 ("harden the snapshot trust in-node")
- **Builds on:** [research/mithril/native-mithril-support.md](../research/mithril/native-mithril-support.md)
  (the full native-client/signer study — this plan is its *verify-only* slice),
  [research/genesis-sync/README.md](../research/genesis-sync/README.md),
  [research/ledger/snapshot-format.md](../research/ledger/snapshot-format.md)

---

## Goal

Make bean **verify, in-process, that the ledger snapshot it boots from is
genuinely Mithril-certified** — *independent of how the files arrived* — and
**fail closed** if it is not. This closes the trust gap ADR-0004 accepted
("we depend on a trusted snapshot source") without implementing genesis sync.

Non-goals (deferred to the native-Mithril research doc): native *download* of
the snapshot, the Merkle proof over immutable files (bean doesn't load them),
and the Mithril *signer*. This plan is verification only.

---

## The precise trust gap today

`make snapshot` runs the external `mithril-client` binary, which *does* verify
the certificate chain + Merkle proof + ancillary signature **at download time**,
then discards the certificate. So bean's trust today rests on two unverified
assumptions:

1. **That the operator ran the verified download path** — bean re-loads
   `state`+`tables` from a directory and performs only structural decode + a
   self-consistency check (epoch agrees with slot). It never re-checks
   certification.
2. **That the directory was not hand-placed or tampered after download** — `make
   node SNAPSHOT=<dir>` loads whatever bytes are at that path with **zero**
   cryptographic verification.

So a tampered or substituted ledger-state would boot bean silently — exactly the
long-range-attack vector IOG's own Mithril advisory warns about
([GHSA-qv97-5qr8-2266](https://github.com/input-output-hk/mithril/security/advisories/GHSA-qv97-5qr8-2266)).

## What is signed (the load-bearing nuance)

From the genesis-sync research, confirmed against the Mithril advisories:

- The **stake-based BLS multi-signature** covers the **immutable block files**
  (message = digest over all immutable files except the last). **bean does not
  load these** — it follows via chain-sync from the snapshot point.
- The **ledger-state files bean *does* load** (`state` + `tables`, the
  "ancillary" set) are **NOT** in the multi-sig. They are protected by a
  **separate IOG Ed25519 key** (the `ANCILLARY_VERIFICATION_KEY`, added May 2025).

Therefore the two checks certify different things and must be reasoned about
separately:

| Check | Certifies | Crypto | Covers what bean loads? |
|---|---|---|---|
| **Ancillary Ed25519** | the `state`/`tables` bytes are IOG-signed | BouncyCastle Ed25519 (have) | **Yes — directly** |
| **STM certificate chain** | the immutable-DB beacon is stake-majority-certified | BLS12-381 via `Bls12381` (have) | Indirectly (the beacon the ledger-state corresponds to) |

This drives a two-tier plan: **Tier 1 directly certifies the bytes bean trusts**
and is cheap; **Tier 2 adds the stake-majority chain-of-trust** and is the
fuller guarantee.

---

## Tier 1 — verify the ancillary Ed25519 signature (near-term, cheap) — IMPLEMENTED

**Directly certifies the `state`+`tables` bean loads.** Needs only BouncyCastle
Ed25519 (already used for DSIGN) + the pinned ancillary verification key.

**Done (2026-06-15):** `node-app/.../mithril/` — `AncillaryManifest` (parse +
`computeHash`, anchored byte-for-byte to upstream `AncillaryFilesManifest`
vectors, incl. the Rust `BTreeMap<PathBuf>` component-wise ordering), `MithrilJson`
(minimal dependency-free parser), `MithrilAncillaryVerifier` (streamed SHA-256 file
checks + Ed25519 signature over `computeHash`, accepting both Mithril ProtocolKey
hex codecs), and `MithrilSnapshotVerification` wired into `FullNodeMain` before the
snapshot load — **fail-closed** when a manifest+key are present, a loud
"unverified" warning when absent, `--insecure-snapshot` / `BEAN_INSECURE_SNAPSHOT`
to skip, `--mithril-ancillary-vkey` to override the key. Exact signed-message and
codecs confirmed against upstream mithril (`ancillary_files_manifest.rs`,
`ancillary_verifier.rs`, `protocol_key.rs`).

**Manifest persistence — DONE (2026-06-15).** `fetch-snapshot.sh` persists
`ancillary.vkey` and the `ancillary_manifest.json`: it captures any leftover, else
queries the aggregator (`jq`) for the snapshot's ancillary archive and streams it
through `zstd -dc | tar -x ancillary_manifest.json` to extract just that ~1 KB
member. The manifest is the archive's last member, so this is a one-time ~486 MB
stream during `make snapshot` (no extra disk — only the tiny file is kept); it is
best-effort (a failure → boot warns "unverified", never breaks the fetch), and a
race guard discards a manifest that does not reference the downloaded ledger
slot(s) (if `latest` advanced mid-fetch). The verifier is proven against **real
Mithril data**: a vendored real manifest + the published pre-release-preview
`ancillary.vkey` (`src/test/resources/mithril/`) verify through bean's code
(`verifiesRealMithrilAncillarySignature`). With the manifest persisted, `make node`
is fail-closed end to end.

A future cheaper path (avoiding the second ~486 MB stream) is a mithril-client
keep-flag or folding the manifest fetch into Tier 2's native download.

Original work plan (for reference):
1. **Persist the ancillary signature + key at `make snapshot`.** Today
   `fetch-snapshot.sh` fetches `ancillary.vkey` and passes it to the binary, then
   throws it away. Persist alongside `state`/`tables`: the `ancillary.vkey` and
   the ancillary **signature** (resolve where it lives — see open questions).
2. **Verify at load** in the snapshot-load path (`SnapshotLoader` /
   `FullNodeMain`), before `loadChainPoint`/UTxO load: reconstruct the
   ancillary signed message (the digest the IOG key signs over the ancillary
   file set), Ed25519-verify against the pinned `ancillary.vkey`. Fail closed.
3. **Pin the key.** Bundle the mainnet/preprod/preview ancillary vkeys (with a
   `--mithril-ancillary-vkey <path>` override), fetched/refreshed via
   `make snapshot`. Bundling avoids a boot-time network dependency; document the
   rotation procedure.

Effort: **~1 week** (the crypto is free; the work is the message construction +
the load-path wiring + persisting the artifacts).

## Tier 2 — verify the STM certificate chain (fuller guarantee)

**Adds the stake-majority chain-of-trust** back to the pinned genesis vkey. The
BLS primitive **already exists** — `Bls12381` in `crypto-ffi-sodium` exposes
G1/G2 add, scalar-mul, multi-scalar-mul, hash-to-group (G1+G2), `millerLoop`,
`finalVerify`, and aggregate helpers (the M5 BLS12-381 work; the 2026-06-09
research doc predates it and wrongly assumed a new `crypto-ffi-blst` module was
needed). Mithril uses **minimal-pubkey-size BLS**: pubkey in G1 (48B compressed),
signature in G2 (96B), message hashed to G2 — all covered by the existing surface
(`g1Uncompress`, `g2Uncompress`, `g2HashToGroup`, `millerLoop`, `finalVerify`,
`g1AddAggregate`/`g2AddAggregate`).

Work (a verify-only subset of the native-client research doc's Phase 4):
1. **Persist the certificate** for the snapshot at `make snapshot` (fetch
   `GET /certificate/{hash}` + walk `previous_hash` to genesis, or persist the
   chain). Store as JSON next to the snapshot.
2. **STM verification (`mithril-stm` Java package, verify-only):** per
   certificate — recompute each signer's lottery indices, BLS-verify each
   individual signature, aggregate, verify the multi-signature against the
   `aggregate_verification_key`, and check the `protocol_message` (incl.
   `next_aggregate_verification_key` linking to the next cert). Walk to the
   genesis certificate and verify its self-signature against the pinned
   `genesis.vkey`.
3. **Link the beacon to the loaded state.** Establish that the certified beacon
   (epoch + immutable_file_number) corresponds to the ledger-state bean loaded —
   so Tier 2 actually backstops Tier 1 rather than certifying an unrelated
   artifact. (Resolve exactly how the ancillary digest ties to the cert's
   beacon — open question.)

Effort: **~2–3 weeks** (no new crypto module; the work is the STM protocol math
— lottery/stake-threshold/aggregation — + the cert data model + chain walk).
Validate each step against the Rust `mithril-stm` output with golden vectors.

**DONE (2026-06-15)** — see [../research/mithril/stm-verification.md](../research/mithril/stm-verification.md)
for the source-grounded spec. Tier 2 is implemented + validated against vendored
**real** pre-release-preview data, all `node-app/.../mithril/`:
- data model + `ProtocolMessage.computeHash` = the `signed_message` (matches a real cert);
- the precision-critical **lottery** (`Lottery`, exact Taylor-over-rationals, vs an
  independent impl over 2000 cases — ports mithril-stm's own proptest);
- **BLS min-sig verify + eval + batched aggregate** (`MithrilBls`, over `Bls12381`:
  empty-DST pairing, `Blake2b-128` scalars + MSM);
- **AVK Merkle batch-path** (`MithrilMerkle`, validated by a ported tree-build +
  Octopus path-gen across leaf counts);
- **`MithrilStmVerifier`** — the full `ConcatenationProof::verify` orchestration;
  the aggregator serves the AVK + `multi_signature` as **hex-of-JSON** (not the
  binary codec), parsed with `MithrilJson`. **A real certificate's multi-signature
  verifies end-to-end** (`MithrilCertificateTest.verifiesRealCertificateMultiSignature`);
- **`MithrilCertificateChain`** — genesis Ed25519 verify (real genesis cert +
  published vkey), per-cert STM, AVK chaining (same-epoch + boundary `next_avk`),
  `verifyChain`/`verifyChainJson`; wired **fail-closed** into the boot path
  (`MithrilSnapshotVerification`, consuming a persisted `certificate-chain.json` +
  `genesis.vkey`). `make snapshot` persists the genesis vkey + walks the chain
  tip→genesis.

**Hardening + differential (2026-06-15):**
- **Protocol-parameter chaining** — the STM verify no longer trusts the cert's
  self-reported `k/m/phi_f` (which an adversarial cert could weaken to `k=1,
  phi_f=1`): `linksTo` chains the params (same-epoch equality; boundary
  `computeHash() == prev.next_protocol_parameters`), rooted in the genesis. The
  `ProtocolParameters::compute_hash` formula (`SHA-256(k_be64 ‖ m_be64 ‖
  phi_f_U8F24_be32)`) is verified byte-for-byte against real data. Plus
  `current_epoch` must match the cert's epoch.
- **`MithrilJson` depth cap** — the untrusted-input parser rejects pathological
  nesting (DoS) instead of `StackOverflowError`.
- **Differential vs real data** — a real **mainnet** cert (58 signers, 237-leaf
  AVK, 49-value batch path, k=1944/m=16948/phi_f=0.2) verifies end-to-end
  (multi-signer batched-BLS + multi-leaf Merkle + non-preview params), and a real
  **epoch-boundary** pair verifies the boundary AVK + param chaining.
- **Beacon binding** — the verified tip cert's Cardano-database beacon
  (`immutable_file_number`) must equal the immutable file the IOG-signed ancillary
  manifest carries, so the stake-certified cert is bound to the bytes bean loads.

**Live chain verify proven (2026-06-15).** Walked the real preview chain from the
latest snapshot's certificate to the era-genesis: **202 certs, ~3 min** (the
chain to genesis is a few hundred certs, NOT thousands — the `make snapshot` walk
is practical). bean's `MithrilCertificateChain.verifyChainJson` then verified that
**full real chain end-to-end** (`verifyChainJson=true` over all 202 certs — every
per-cert STM multi-signature, every same-epoch + ~200 epoch-boundary AVK/param
link, terminating at the genesis Ed25519 signature). So the chain-of-trust verify
is proven on real full-scale data, not just vendored fixtures. (One-off
validation; the time-varying 202-cert chain is not vendored.)

**Full verification E2E on real files (2026-06-15).** Assembled a real preview
snapshot from a bounded ~486 MB ancillary download (ledger state + immutable tail +
manifest) + its 202-cert chain + the pinned vkeys, and ran `verifyOrWarn` over it:
**all four checks passed on real files** — the ancillary FILE-hash (real SHA-256 of
`state`/`tables`/immutable) + Ed25519 signature (9 files), the certificate chain to
the genesis vkey, and the beacon binding. The E2E **caught a real beacon-binding
off-by-one**: the ancillary archive carries the last/still-being-created immutable
file (`beacon + 1`), not the certified beacon's own (the last file is excluded from
the certified Merkle root). Fixed (`ancillaryImmutableMatchesBeacon`, regression
`MithrilSnapshotVerificationTest`); confirmed on two real snapshots (26577↔26578,
26580↔26581). So the verification LOGIC is now proven end-to-end on real data.

**Live `make snapshot → make node` on a real node (2026-06-15).** Proven on
`aarch64-darwin-1`: `make snapshot NETWORK=preview START=26581` fetched a real
bounded ~1.3 GB preview snapshot (tail immutable + ledger + ancillary) and persisted
the manifest, vkeys, and the 202-cert chain; `make node` then ran `verifyOrWarn` at
boot through the actual CLI and **all checks passed fail-closed** — `✓ Mithril
ancillary signature verified (9 files)`, `✓ Mithril certificate chain verified to the
pinned genesis vkey`, and the beacon binding (manifest immutable **26582** == cert
beacon **26581** + 1 — the live confirmation of the `+1` fix; the old `==` check
would have aborted here), after which the node followed the chain. This run also
surfaced + fixed a macOS `make node` bug: the recipe invoked `run-node.sh` via its
`#!/usr/bin/env bash` shebang, and SIP strips `DYLD_*` when exec'ing the protected
`/usr/bin/env`, so the libsodium-path lookup came up empty → CRY-1. Fixed by invoking
it through the dev-shell `bash` (commit *node: fix `make node` on macOS*).

**Maximal content binding — DONE (2026-06-15).** Beyond the beacon binding, bean now
recomputes the certified **cardano-database Merkle root** and requires it to equal the
tip certificate's signed `cardano_database_merkle_root` (`MithrilSnapshotVerification
.bindDigestsToCertificate`). The tree is the upstream **Merkle Mountain Range** (ckb
v0.6.1): one leaf per immutable file = the ASCII of its `lowercase_hex(SHA-256(file))`
digest, ordered by number then `.chunk < .primary < .secondary`, node combine =
**Blake2s-256**(left‖right), peaks bagged right-to-left (`MithrilMmr` + `crypto.Blake2s`
+ `CardanoDatabaseDigests`). This is upstream `mithril-client`'s `download_and_verify
_digests` "Phase A": a bounded-fetch client verifies the root from the small per-file
**digests list** (≈9 MB, no file bodies) — `make snapshot` persists the beacon-specific
`cardano-database-digests.json`. Validated on real data: the MMR golden vector
(`golden-1..5` → `3bbced…`) and a **live recompute** over the real 79,749-entry preview
digests reproducing the cert's signed root `1c06470d…` at beacon 26582
(`MithrilMmrTest`, `CardanoDatabaseDigestsTest`). (Per-file MKProof membership —
"Phase B" — would bind bean's individually-held immutable files, but bean loads the
ledger snapshot and follows forward rather than trusting those bytes; deferred.)

**Stake > 2^53 — precision regression-locked (2026-06-15).** `MithrilJson` keeps
integral lovelace stakes (per-signer + the AVK `total_stake`) exact as `Long`; the
verifier consumes them as `long` (Lottery over exact `BigInteger`, AVK `stake_be64`).
No real Mithril cert exceeds 2^53 today (registered total ~4.4e15; it is the
Mithril-signer stake subset, not total Cardano stake), so this is forward-looking — a
parse-precision regression (`MithrilJsonTest`) locks exactness for when it grows past
2^53 (9.0e15), where a `double` would round.

---

## Where it sits / UX

- **Load path:** a `MithrilVerifier` invoked from `SnapshotLoader`/`FullNodeMain`
  *before* trusting the snapshot. **Fail closed** by default.
- **Flags:** `--mithril-verify` (on by default once shipped), with
  `--insecure-snapshot` to skip (devnets, hand-built snapshots, the
  conway-devnet cross-check). The escape must log loudly.
- **`make snapshot`:** additionally persist the certificate(s) + ancillary
  signature + vkeys into the snapshot dir so verification needs no network at
  boot.
- **Reuse:** Tier 2's STM package is the same code a future native client/signer
  (research doc) would use — build it verify-only first, extend later.

---

## Open questions (resolve before coding)

1. **Ancillary signed-message construction** — exactly what bytes the IOG
   ancillary Ed25519 key signs (a digest over which files, in what order?), and
   **where the signature is carried** (in the `.tar.zst`, a sidecar, or the
   aggregator API). Inspect a real downloaded snapshot (bean already has
   `db/preview-stale/.../{meta,state,tables}` — check `meta`, 69 bytes) and the
   `mithril-client` source.
2. **Beacon ↔ ledger-state linkage** — how the ancillary digest / `meta` ties to
   the certificate's beacon, so Tier 2 demonstrably backstops the exact bytes
   loaded (not just "some immutable DB was certified").
3. **Genesis & ancillary vkey provenance** — bundle vs fetch; rotation cadence;
   per-network values. (The shell script fetches them from GitHub today.)
4. **STM parameter source** — the `k`/`m`/`phi_f` and per-signer stake come from
   the certificate metadata; confirm they are themselves covered (the
   protocol-params-not-certified issue was patched —
   [GHSA-724h-fpm5-4qvr](https://github.com/input-output-hk/mithril/security/advisories/GHSA-724h-fpm5-4qvr)).
5. **`.tar.zst` for cert persistence** — if the ancillary signature lives inside
   the archive, persisting it needs zstd (FFM `libzstd`, per the research doc).

---

## Recommendation

Ship **Tier 1 first** — it directly certifies the bytes bean boots from, the
crypto is already present (BouncyCastle Ed25519), and it closes the
hand-placed/tampered-ledger-state hole with ~1 week of work. **Tier 2** follows
as the stake-majority chain-of-trust, reusing the existing `Bls12381` binding
(no new crypto module), and seeds the verify-only core of a future native
Mithril client. Sequence both behind a fail-closed `--mithril-verify` default
with an explicit `--insecure-snapshot` escape for devnets.
