---
type: ADR
title: "ADR-0014: In-node Mithril snapshot download"
---

# ADR-0014: In-node Mithril snapshot download

- **Status:** Accepted (implemented) — `make snapshot` downloads + lays out the
  certified snapshot in-node; proven live (preview ancillary + 203-cert chain, no
  `mithril-client`) → `make node` re-verifies the full chain-of-trust. Phase-B per-file
  MKProof membership is the only deferred item.
- **Date:** 2026-06-16
- **Related:** [ADR-0013](0013-genesis-sync-and-bootstrap-trust.md) (snapshot
  bootstrap is the chosen trust model), [ADR-0004](0004-conway-snapshot-bootstrap.md)
  (bootstrap from a Conway snapshot),
  [../plan/mithril-in-node-verification.md](../plan/mithril-in-node-verification.md)
  (the in-node *verification* this builds on),
  [../research/mithril/](../research/mithril/)

## Context

bean already owns the **verification** half of a Mithril client — the security-
critical cryptography: the STM aggregate-BLS multi-signature, the certificate
chain-of-trust to the pinned genesis vkey, the AVK Merkle tree, the ancillary
Ed25519 signature, and the cardano-database Merkle-root content binding
(`MithrilSnapshotVerification.verifyOrWarn`, called fail-closed at boot). All of it
is validated byte-for-byte against real upstream data.

The **download** half is still external: `scripts/fetch-snapshot.sh` curls a
platform-specific signed `mithril-client` binary (plus `curl`, `jq`, `zstd`, `tar`)
and pulls the certified snapshot from the aggregator. So `make snapshot` is not
self-contained, depends on a non-JVM binary that must be obtained per-platform, and
adds five shell-tool dependencies.

Crucially, because bean **re-verifies fail-closed**, the download is *untrusted
plumbing* — a download bug degrades to "boot aborts," never "trusts bad state." And
bean only needs the **ancillary** (ledger `state` + `tables`): it loads that and
**follows forward** via chain-sync, never replaying the immutable DB. So the in-node
scope is far smaller than `mithril-client cardano-db download` (no immutable-range
machinery, no `utxo-hd snapshot-converter` — `SnapshotLoader`/`MemPackTxOut` read the
restored mem-flavor directly).

A grounded survey confirmed: bean has **zero** HTTP and **zero** compression code
today; the FFM-native pattern exists (`crypto-ffi-sodium`); deps resolve from
mavenCentral (gradle-cached for offline). The one genuinely missing capability is
**zstd decompression** (the archives are `.tar.zst`).

## Decision

Implement in-node Mithril snapshot download, **ancillary-first**, reusing the
existing verification:

1. **Aggregator REST client** over the JDK's `java.net.http.HttpClient` (no new
   dependency): the cardano-database artifact, the certificate chain (walk
   `previous_hash` to genesis, parallel on virtual threads), and the digests list.
   Parsed with the existing `MithrilJson`. Replaces `curl` + `jq`.
2. **Archive pipeline** via an **external Java compression library** —
   `org.apache.commons:commons-compress` (`TarArchiveInputStream`) over
   `com.github.luben:zstd-jni` (`ZstdCompressorInputStream`). Stream
   HTTP → zstd → tar → disk (the ancillary is hundreds of MB; never buffer it).
   Replaces `zstd` + `tar`. (The owner approved an external Java compression
   library, so we take the canonical robust stack rather than FFM-binding `libzstd`
   or hand-rolling a zstd decoder — rule 10 governs *crypto*, not compression.)
3. **Verification reuse** — the cert chain, ancillary Ed25519, and Merkle-root-from-
   digests are already bean's; the downloader additionally re-`SHA-256`s each
   extracted ancillary file and checks it against the (cert-verified) digests list
   (per-file content binding without an MKProof — the full list makes the root the
   proof).
4. **Trust anchors bundled** — the genesis + ancillary vkeys ship per-network as
   resources (pinning the genesis vkey in the binary is the correct trust model;
   fetching it over HTTP, as the script does today, is the weak link).
5. **Persist** the manifest, vkeys, certificate chain, and digests exactly where
   `MithrilSnapshotVerification` expects them, then let the unchanged boot path
   re-verify fail-closed.

## Consequences

- `make snapshot` becomes self-contained on the JVM: no `mithril-client` binary, no
  `curl`/`jq`/`zstd`/`tar` shell-outs; portable anywhere bean's JVM runs.
- Two new (non-crypto) runtime JAR dependencies (commons-compress, zstd-jni). This
  is the first deviation from "runtime deps are crypto-only" — justified: the snapshot
  archive format is zstd, decompression is not security-sensitive (bean re-verifies),
  and a vetted library beats a hand-rolled zstd decoder.
- bean tracks the aggregator REST + archive layout (V2 cardano-database), which
  evolves — mitigated by the small surface (ancillary + 3 JSON routes) and by
  re-verification catching any drift as a clean failure, not silent corruption.
- The legacy `fetch-snapshot.sh` stays as a fallback / cross-check until the in-node
  path is proven live.

## Alternatives considered

- **FFM-bind `libzstd`** (the libsodium/blst pattern) — avoids a JAR but adds a native
  dep + jextract surface; rejected now that an external Java library is approved.
- **Pure-Java zstd (aircompressor)** — no native, but a zstd *reimplementation* with
  format-completeness risk on real CDN frames; rejected for correctness — zstd-jni is
  the official `libzstd`.
- **Keep shelling to `mithril-client`** — the status quo; rejected for the
  self-containment + portability goals (but retained as a fallback).
- **Full immutable-DB download + snapshot-converter parity** — unnecessary: bean
  follows forward and reads the mem-flavor directly.
