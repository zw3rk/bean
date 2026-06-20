# cardano-bean — Metrics

A Cardano node, in Java 25, built in **~2 weeks** (2026-06-07 → 2026-06-20) with
Claude Code. This is the by-the-numbers evidence pack: the serious software
metrics first, then a few absurd-but-real numbers that are fun precisely because
they are true.

- **First commit:** 2026-06-07T11:32:31 (`9135bb9a`, *scaffold nix flake and Apache-2.0 project foundation*)
- **Latest commit:** 2026-06-20T14:26:21 (`1eae7e00`)
- **Active days:** 14
- **Commits on master:** 1,185 · **across all branches:** 2,537

*Source: `git log master` (first/last); `presentation_expose/raw/commit_count.txt`,
`commit_count_all.txt`.*

---

## 1. Commits per day

| Day | Date | Commits |
|----:|------|--------:|
| 1 | 2026-06-07 | 77 |
| 2 | 2026-06-08 | 83 |
| 3 | 2026-06-09 | 54 |
| 4 | 2026-06-10 | 158 |
| 5 | 2026-06-11 | 46 |
| 6 | 2026-06-12 | 109 |
| 7 | 2026-06-13 | 19 |
| 8 | 2026-06-14 | 98 |
| 9 | 2026-06-15 | 110 |
| 10 | 2026-06-16 | 37 |
| 11 | 2026-06-17 | 76 |
| 12 | 2026-06-18 | 50 |
| 13 | 2026-06-19 | **194** ← peak |
| 14 | 2026-06-20 | 74 |
| | **Total** | **1,185** |

- **Peak day:** 2026-06-19 with **194 commits** (the day after the first bean block
  (BEAN2) landed on the canonical chain — the day was spent hardening, soaking, and
  documenting).
- **Average:** 1,185 / 14 = **~84.6 commits/day** over active days.

*Caption: commits/day on master across the 14 active days.*
*Source: `presentation_expose/raw/commits_per_day.txt`.*

---

## 2. Java LOC growth over time (cumulative)

Per-day net change in `*.java` lines (insertions − deletions, summed from the
per-commit numstat), accumulated into a running total. This is a clean proxy for
"LOC over time" without per-day checkouts. The running total overshoots the final
`wc -l` (153,051 vs 147,302) because numstat double-counts file renames/moves and
counts lines in files later deleted — but the *shape* of the growth curve is
accurate.

| Date | Net Δ java lines | Cumulative java LOC |
|------|-----------------:|--------------------:|
| 2026-06-07 | +15,522 | 15,522 |
| 2026-06-08 |  +8,640 | 24,162 |
| 2026-06-09 | +21,091 | 45,253 |
| 2026-06-10 |  +7,781 | 53,034 |
| 2026-06-11 |  +4,899 | 57,933 |
| 2026-06-12 | +13,113 | 71,046 |
| 2026-06-13 |  +1,502 | 72,548 |
| 2026-06-14 | +18,525 | 91,073 |
| 2026-06-15 | +13,072 | 104,145 |
| 2026-06-16 |  +2,462 | 106,607 |
| 2026-06-17 |  +8,755 | 115,362 |
| 2026-06-18 |  +6,766 | 122,128 |
| 2026-06-19 | +15,779 | 137,907 |
| 2026-06-20 | +15,144 | 153,051 |

**Final live count: 909 Java files, 147,302 lines** (`wc -l` of all tracked
`*.java`). Net growth never went negative on any day — every day of the project
added more Java than it deleted.

*Caption: cumulative Java LOC by day (numstat-derived growth proxy).*
*Source: `presentation_expose/raw/git_log_numstat.tsv` (awk sum of ins−del over
`*.java` rows, accumulated); final total from `java_loc_total.txt` /
`java_file_count.txt`.*

---

## 3. Largest commits

By total lines touched (insertions + deletions):

| Lines | Files | Hash | Date | Subject |
|------:|------:|------|------|---------|
| 24,462 | 8 | `614aa0a2` | 06-15 | node-app: multi-peer flush on reaching the peer tip (fixes tip-edge freeze) |
| 24,452 | 7 | `df509c6f` | 06-15 | chore: untrack artifacts/ soak output (now gitignored) |
| 11,994 | 2,006 | `9610e161` | 06-12 | plutus-uplc: vendor current upstream conformance corpus (999/999) |
| 7,456 | 45 | `26a2b62c` | 06-09 | ledger-conway: M5.3 phase-2 validator bridge + plutus-uplc dep |
| 6,992 | 32 | `25e1ef5d` | 06-14 | M5 phase-2 — ScriptContext encoder + mempool enforcement |
| 5,774 | 59 | `d66eb05f` | 06-19 | style: google-java-format sweep (principles-cleanup) |
| 4,398 | 36 | `6b03ae6b` | 06-09 | wallet: Phase 1 — CSS theme, sidebar, layout, import dialog |
| 4,354 | 1,011 | `ce2b91cf` | 06-12 | plutus-uplc: real Plutus cost model — 999/999 budget conformance |
| 4,340 | 6 | `f1ce0da0` | 06-09 | plutus-uplc: parser, CEK evaluator, builtin implementations |

By files changed: `9610e161` (2,006 files — the vendored UPLC conformance corpus)
and `ce2b91cf` (1,011 files — the cost-model goldens) dominate; both are
*vendored upstream test vectors*, not hand-written code. The largest **code**
commit is `26a2b62c` (45 files, 7,456 lines — the phase-2 validator bridge).

*Caption: top commits by lines and by files changed.*
*Source: `git_log_numstat.tsv`, parsed with awk (sum ins+del per commit).*

---

## 4. Most-edited Java files

How many distinct commits touched each `*.java` path (top 15):

| Commits | File |
|--------:|------|
| 86 | `node-app/.../node/FullNodeMain.java` |
| 49 | `ledger-conway/.../LedgerValidator.java` |
| 49 | `ledger-conway/.../ConwayTx.java` |
| 40 | `plutus-uplc/.../Builtins.java` |
| 35 | `node-app/.../NodeFollower.java` |
| 35 | `ledger-conway/.../LedgerValidatorTest.java` |
| 35 | `ledger-conway/.../SnapshotLoader.java` |
| 28 | `plutus-uplc/.../CekMachine.java` |
| 27 | `plutus-uplc/.../UplcParser.java` |
| 27 | `ledger-conway/.../Mempool.java` |
| 26 | `plutus-uplc/.../ConformanceTest.java` |
| 23 | `bean-wallet/.../ui/WalletUiApp.java` |
| 22 | `plutus-uplc/.../UplcAst.java` |
| 22 | `node-app/.../localclient/SnapshotUtxo.java` |
| 22 | `ledger-conway/.../ConwayTxTest.java` |

`FullNodeMain.java` is the live-follow orchestrator and the busiest file by a wide
margin (86 commits) — it is where networking, ledger, consensus, and N2C all meet.

*Caption: most-frequently-edited source files (commit-touch count).*
*Source: `git_log_numstat.tsv`, awk dedup of `*.java` paths per commit.*

---

## 5. Module sizes

Live Java in each Gradle module (`git ls-files '<m>/**/*.java' | xargs wc -l`):

| Module | Java files | LOC |
|--------|-----------:|----:|
| node-app | 240 | 37,269 |
| ledger-conway | 159 | 33,705 |
| bean-index | 122 | 14,479 |
| plutus-uplc | 41 | 14,424 |
| network-protocols | 123 | 13,696 |
| bean-wallet | 71 | 12,571 |
| consensus | 39 | 4,642 |
| storage | 14 | 3,002 |
| ledger-byron | 16 | 2,086 |
| benchmark | 18 | 2,068 |
| tx-fuzzer | 11 | 2,016 |
| crypto-ffi-sodium | 11 | 1,870 |
| cbor | 12 | 1,864 |
| crypto | 15 | 1,707 |
| network-mux | 14 | 1,583 |
| ledger-api | 2 | 177 |
| testkit | 1 | 143 |
| buildSrc | 0 (Kotlin DSL) | 0 |
| **Total (Java)** | **909** | **147,302** |

**19 Gradle modules** total (the 17 Java modules above + `buildSrc` + the root
build). Dependencies flow strictly downward (enforced by `dep-direction-check`).

*Caption: per-module Java file count and LOC, sorted by size.*
*Source: `git ls-files '<m>/**/*.java' | xargs wc -l` per module.*

---

## 6. Tests

| Metric | Count |
|--------|------:|
| Test files (`*Test.java` / `*Tests.java` / `*IT.java`) | 362 |
| `@Test`-annotated methods | 1,945 |
| `@ParameterizedTest` methods | 8 |
| `@Property` (jqwik property tests) | 22 |
| Regression test files (`regression/Regression_*.java`) | 44 |

That is **~1,975 individual test methods across 362 files** — roughly **1 test
file for every 2.5 source files**, and a regression test for every bug class
found (rule 9: every bug ⇒ a failing test before the fix). The 44 regression
tests read like a changelog of every wire/ledger/Plutus corner case the live
network threw at the node (empty multiasset values, non-canonical integers,
de-Bruijn off-by-one, double-folded nonces, inline-datum spending, …).

*Caption: test inventory.*
*Source: `grep -rho '@Test' --include='*.java' | wc -l`;
`git ls-files '**/regression/Regression_*.java' | wc -l`; `test_file_count.txt`.*

---

# Tongue-in-cheek but real

Every number below is computed from the repo. They are funny *because* they're true.

## 7. Lines of Java per adopted block

The project's first block adopted onto the **canonical Preview chain** was forged by
pool **BEAN2**: height **4,393,074**, slot **115,095,930**, 2026-06-18 03:05:30 UTC
(`8bb143b0…`). At that moment the codebase was 147,302 lines of Java.

> **147,302 lines of Java to mint 1 block.**

The full koios sweep across all 20 bean-operated pools (BEAN1–10 + JAVA0–9) finds
**12 adopted blocks total**, from 7 producing pools (all BEAN; the JAVA pools and
BEAN4/5/6 have landed none). So amortised:

> **~12,275 lines of Java per adopted block** (147,302 ÷ 12).

*Source: `presentation_expose/raw/koios_first_adopted_block_sweep.txt`;
`java_loc_total.txt`.*

## 8. Commits per adopted block

1,185 commits on master, 12 adopted blocks on the canonical Preview chain:

> **~99 commits per adopted block** (1,185 ÷ 12).

*Source: `commit_count.txt`; `koios_first_adopted_block_sweep.txt`.*

## 9. "block" said 1,969 times before there was one

The word **"block" appears 1,969 times** in the Java source. The network adopted
the project's *first actual block* on **Day 12** (2026-06-18, BEAN2; Day 1 = the
first commit, 2026-06-07). For eleven days the code talked about blocks the public
network had never kept.

> **1,969 references to "block" in the code; the network adopted its first one on Day 12 of 14.**

*Source: `presentation_expose/raw/block_mentions_count.txt`; `koios_pool_blocks.txt`.*

## 10. TODOs still standing at victory

A 147k-line node, shipped to a live network, with **5 TODO/FIXME/HACK markers in
all of Java** — and 3 of the 5 grep hits are *false positives* (method names like
`mapsHostRelayToDomain`, `ipv4ConvertsToDottedSocketAddress`, and a `.sum()` call
that happen to contain the substring). The genuine survivors:

| # | File:line | The TODO |
|---|-----------|----------|
| 1 | `node-app/.../localclient/SnapshotUtxo.java:263` | "TODO: Build an address index to enable sub-linear" (by-address UTxO scan is O(table)) |
| 2 | `network-protocols/.../chainsync/ChainSyncResponder.java:42` | "(the S18 TODO)" — a tracked chain-sync responder refinement |

So: **2 real TODOs** survived to the live-block milestone (out of 5 grep hits).

*Source: `presentation_expose/raw/todos_hacks.txt` (5 lines);
`todos_hacks_count.txt`.*

## 11. Modules built to produce one block

> **19 Gradle modules** compiled and wired together to forge a single Cardano block.

CBOR codec, crypto, native-FFI crypto, mux, network protocols, storage, the Conway
ledger, Byron ledger, a ledger API seam, consensus, a UPLC/Plutus evaluator, the
node app, a wallet, an indexer, a tx-fuzzer, a testkit, and a benchmark harness —
all to put one 80-byte VRF proof and a KES signature on the wire.

*Source: `presentation_expose/raw/gradle_modules.txt` (19 `build.gradle.kts`).*

## 12. Most optimistic commit & the boldest class name

**Most optimistic commit subjects** (real, on master):

- `24f45670` — *"consensus: from-genesis TPraos VRF verification — **η₀ cracked** (M8.2)"*
  — declaring a cryptographic nonce "cracked" (in the good sense — replayed
  correctly from genesis).
- `f664d5e5` — *"docs(ledger): record the genesis-replay snapshot cross-check —
  **M8.10 gate PASSES**"*
- `3a28e072` — *"node: trustless from-genesis N2N sync orchestrator — **works live**"*
- `c4633e35` — *"docs(fuzzing): mark P-U4 (UPLC fuzzer) **done**; status → implemented"*

**Boldest class name:** `bean-wallet/.../ui/HeroBanner.java` — the node ships with
a class literally named `HeroBanner`. Runners-up in the swagger department:
`GenesisVrfReplay`, `BlockForge`, `ForgeLoop`, and a whole `forge/` package
(`BlockProducer`, `ForgeService`, `ProducerService`).

*Source: `git log --oneline master`; `git ls-files '**/*.java'`.*

## 13. Lines of crypto we did NOT write

cardano-bean's **rule 10 is LOCKED: we never implement a cryptographic
primitive.** Every primitive comes from a vetted library, and the spec for that is
in `CLAUDE.md` (the crypto-policy table):

| Primitive | Borrowed from (not ours) |
|-----------|--------------------------|
| Blake2b-256 / -224 | BouncyCastle `Blake2bDigest` |
| Ed25519 sign/verify | BouncyCastle `Ed25519Signer` + libsodium (live verify) |
| Ed25519 **batch** verify | **ed25519-dalek** `verify_batch` via FFM |
| VRF (ECVRF draft-03) | **libsodium-vrf** via FFM (`crypto_vrf_ietfdraft03_*`) |
| secp256k1 ECDSA / Schnorr | BouncyCastle EC / native libsecp256k1 |
| BLS12-381 (G1/G2, pairing, hash-to-curve) | **blst** (supranational) via FFM |

The entire `crypto` module is **1,707 lines** and `crypto-ffi-sodium` is **1,870
lines** — and *neither contains a hand-rolled primitive*. They are compositions
(KES `Sum6KES` over BouncyCastle Ed25519 — a documented scheme, not a primitive)
and thin FFM bindings to libraries cardano-base itself uses, so they are
byte-identical to the reference node by construction. The project even *deleted* an
earlier hand-rolled pure-Java BLS12-381 tower-field implementation precisely
because it was a rule-10 violation that couldn't match IETF hash-to-curve.

> The hardest, most security-critical code in a blockchain node — the crypto — is
> the code cardano-bean was most disciplined about **not** writing.

*Source: `CLAUDE.md` §"Crypto policy (rule 10) — LOCKED"; module LOC from
`git ls-files`.*

---

## Appendix — headline numbers at a glance

| Metric | Value |
|--------|------:|
| Calendar span | 14 days (2026-06-07 → 06-20) |
| Commits (master / all branches) | 1,185 / 2,537 |
| Avg commits/day (active) | ~84.6 |
| Peak commit day | 194 (2026-06-19) |
| Java files / LOC | 909 / 147,302 |
| Gradle modules | 19 |
| Test files / `@Test` methods | 362 / 1,945 |
| Regression tests | 44 |
| TODO/FIXME/HACK markers (genuine) | 5 grep hits (2 real) |
| UPLC conformance | 999/999 (100%) |
| First adopted block (BEAN2, canonical) | height 4,393,074 · 2026-06-18 03:05 UTC |
| Total adopted blocks (all 20 pools) | 12 (7 producing pools, all BEAN) |
