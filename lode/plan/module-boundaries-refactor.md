---
type: Plan
title: "Module-boundaries refactor — restore native confinement + consensus separation"
---

# Module-boundaries refactor — restore native confinement + consensus separation

> **Purpose.** Converge the codebase back onto two boundaries the original design
> ([CLAUDE.md](../../CLAUDE.md) §Module architecture) called for and the
> implementation drifted off. This is a **pure, behaviour-preserving refactor** —
> `git mv` (history-preserving) + package/build rewrites, **no functional
> change**. The value is restored *enforced* boundaries + truthful docs, not new
> features.
>
> **Decisions:** [ADR-0008](../decisions/0008-confine-native-access.md) (native
> confinement) · [ADR-0009](../decisions/0009-extract-consensus-module.md)
> (consensus extraction).
>
> **Status: DONE** (the checkboxes below are the original handoff plan, kept as the
> execution record). Both refactors shipped: `crypto-ffi-sodium` and `consensus` are
> real modules in `settings.gradle.kts`; the native-downcall code (`SodiumVrf`,
> `Bls12381`, `SchnorrBip340Native`) lives in `crypto-ffi-sodium`; `crypto` is pure-JVM;
> `--enable-native-access` is per-module (not blanket in buildSrc); and `ledger-conway`
> no longer depends on `crypto-ffi-sodium`. The two *mechanical* `make verify-rules`
> gates are now in place too: `native-access-check` (`scripts/check-native-access.sh`)
> and `dep-direction-check` (`scripts/check-dependency-direction.sh`) — so the
> boundaries are script-enforced, not just documented.

---

## 1. Why

Two architectural guarantees eroded as modules were consolidated (surfaced in the
stock-take after the 2026-06-09 review and the
[2026-06-10 audit](../audit-2026-06-10.md)):

1. **Native access is not confined.** The native VRF (`SodiumVrf`) lives in the
   shared `crypto` module, and `--enable-native-access=ALL-UNNAMED` is granted to
   *every* module via the buildSrc convention plugin. The intended property —
   native code (and the flag) confined to a leaf, so native-safety review has a
   small fixed surface — is gone. ([ADR-0008](../decisions/0008-confine-native-access.md))
2. **Consensus is fused into the ledger.** Praos `HeaderValidator`,
   `LeaderElection`, `BlockForge` (and their fixed-point math) live in
   `ledger-conway`; `ForgeLoop` in `node-app`. Ledger and consensus are distinct
   layers; the fused `ledger-conway` is the codebase's largest module and is
   forced to compile against the VRF/KES. ([ADR-0009](../decisions/0009-extract-consensus-module.md))

These are **architectural/boundary** issues — deliberately *not* what the audit's
per-file findings catch. They are complementary work.

## 2. Verified findings (re-runnable — confirm before starting)

The whole plan rests on four facts established read-only. Re-verify after the
audit lands (file paths may shift):

| # | Fact | Why it matters | Re-check |
|---|------|----------------|----------|
| 1 | Only `SodiumVrf.java` does native downcalls; `Blake2b` only *accepts* a `MemorySegment` (BouncyCastle hash, no `dlopen`) | Concern 1 is a **one-file** extraction | `grep -rlE "Linker\|SymbolLookup\|crypto_vrf" crypto/src/main` ⇒ `SodiumVrf` only |
| 2 | `--enable-native-access=ALL-UNNAMED` is in the convention plugin | the flag reaches *every* module | `grep -n native-access buildSrc/src/main/kotlin/cardano-bean.java-conventions.gradle.kts` |
| 3 | Single back-edge: `Mempool` → `BlockForge.RawTx` | the only thing blocking the consensus split | `grep -n BlockForge ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Mempool.java` |
| 4 | `FixedPoint`/`NonIntegral` used only by `LeaderElection` (not rewards) | they move *with* consensus | `grep -l "NonIntegral\|FixedPoint" ledger-conway/.../{RewardsCalculator,LeaderElection}.java` ⇒ `LeaderElection` only |

## 3. Target architecture (end state)

```
cbor ─────────────── (leaf)
crypto ───────────── pure JVM: Ed25519, Blake2b, Bls12381, Secp256k1, SchnorrBip340, Sum6Kes, OperationalCert
crypto-ffi-sodium ── NEW leaf: SodiumVrf only — the SOLE native-downcall module   [--enable-native-access]
storage ──────────── (mmap later → flag here when it lands, ADR-0006)
network-mux       ← cbor
network-protocols ← cbor, crypto, network-mux, testkit
plutus-uplc       ← cbor, crypto, testkit
ledger-conway     ← cbor, crypto, plutus-uplc          (pure ledger; NO native, NO consensus)
consensus ── NEW  ← ledger-conway, crypto, crypto-ffi-sodium, storage, network-protocols, testkit
                    (LeaderElection, HeaderValidator, BlockForge, FixedPoint, NonIntegral, ForgeLoop, SlotClock)
node-app          ← consensus, ledger-conway, network-protocols, storage, crypto-ffi-sodium   [native at runtime]
bean-wallet       ← cbor, crypto, ledger-conway, network-protocols   (no native — drop its flag)
```

All edges point downward. The native dependency reaches only `consensus` (VRF
in leader election / header validation) and `node-app` at runtime.

## 4. Key decisions (see the ADRs for rationale)

- **Straddler `SnapshotLoader` + `Nonce`/`PraosNonces`:** **Option A** — keep them
  in `ledger-conway`, `consensus` reads downward. Low churn, keeps the loader
  whole, avoids audit-sensitive edits. Option B (split into `consensus`, purest)
  is a documented follow-up. (ADR-0009.)
- **Ordering:** Concern 1 (native) **first** — small, de-risks, lands the
  native-access-scope gate. Concern 2 then *removes* `ledger-conway`'s
  transitional native dep as a visible win.
- **Back-edge fix:** extract `BlockForge.RawTx` → standalone `RawTx` in
  `ledger-conway` *before* moving `BlockForge`.

## 5. §0 — The hard gate (satisfied as of 2026-06-10)

This refactor `git mv`s files across `crypto/*`, `ledger-conway/*`, `network-*`,
`plutus-uplc`, `storage`, `cbor`, `testkit` and rewrites packages/imports
repo-wide, so it must not run concurrently with other large in-tree edits. The
audit that was the blocker has **landed** (`22db583 audit: fix all 89 findings`),
so the gate is satisfied. The durable rule remains:

- **Start only from a clean `git status`** (no other uncommitted in-tree work).
- Work on a dedicated branch `refactor/module-boundaries` off current master.
- The docs-only items in Phase 0 (ADRs, CLAUDE.md, the enforcement checks) are
  already done.

## 6. Phased todo

### Phase 0 — Gate · branch · baseline · enforcement (docs done; gates can precede)
- [x] 0.1 Write ADR-0008 + ADR-0009; fix CLAUDE.md module section *(done — this handoff)*.
- [ ] 0.2 **GATE:** confirm `git status` clean (audit merged); branch `refactor/module-boundaries`.
- [ ] 0.3 Record baseline: `nix develop -c make build test verify-rules` all green; snapshot the dep graph + native-access scope as "before".
- [ ] 0.4 Add a **dependency-direction check** (parse `build.gradle.kts`, assert only the §3 edges) + a **native-access-scope check** (only `crypto-ffi-sodium`/`storage`/app carry the flag). These are the mechanical gates the whole exercise restores.

### Phase 1 — Concern 1: extract `crypto-ffi-sodium`, scope the flag (ADR-0008)
- [ ] 1.1 (red) Land the native-access-scope check — fails today (blanket `ALL-UNNAMED`).
- [ ] 1.2 Create `crypto-ffi-sodium` module (`settings.gradle.kts` + `build.gradle.kts`, native-access on its test task).
- [ ] 1.3 `git mv` `SodiumVrf.java` (+ FFM bindings + `SodiumVrfTest`) → new module, package `com.zw3rk.bean.crypto.sodium`.
- [ ] 1.4 Repoint VRF consumers (`ledger-conway` *temporarily*, `node-app`) to depend on `crypto-ffi-sodium`.
- [ ] 1.5 Remove blanket `--enable-native-access` from the convention plugin; grant narrowly (crypto-ffi-sodium test, node-app run). **Coordinate** removing `bean-wallet`'s if it has no VRF use.
- [ ] 1.6 `nix develop -c make build test verify-rules` green → scope check green → commit.

### Phase 2 — Concern 2: extract `consensus` (ADR-0009)
- [ ] 2.1 (prereq) Extract `BlockForge.RawTx` → standalone `RawTx` in `ledger-conway`; repoint `Mempool` + `BlockForge` → kills the only back-edge. Test green, commit.
- [ ] 2.2 (red) Extend the dependency-direction check: forbid `ledger-conway → consensus`; assert consensus's edges.
- [ ] 2.3 Create `consensus` module (deps: ledger-conway, crypto, crypto-ffi-sodium, storage, network-protocols, testkit).
- [ ] 2.4 `git mv` `LeaderElection`, `HeaderValidator`, `BlockForge`, `FixedPoint`, `NonIntegral` (+ tests, incl. `LeaderElectionProperties`) → `consensus`, package `com.zw3rk.bean.consensus`.
- [ ] 2.5 Move `node/forge/ForgeLoop.java` (+ `SlotClock` if separate) node-app → consensus; node-app now depends on `consensus`.
- [ ] 2.6 Fix imports repo-wide; **drop `ledger-conway`'s temporary `crypto-ffi-sodium` dep** (confinement payoff: pure ledger no longer compiles against native).
- [ ] 2.7 `nix develop -c make build test verify-rules` green; direction check green → commit.

### Phase 3 — Reconcile docs + make the gates permanent
- [ ] 3.1 Finalize CLAUDE.md module table + native line to the §3 end state; update `lode/research` module-responsibility notes.
- [ ] 3.2 Mark ADR-0008 / ADR-0009 status **Accepted (implemented)**; run `make docs` to refresh the index.
- [ ] 3.3 Wire the dependency-direction + native-access checks into `make verify-rules` / `lint` (permanent enforcement).
- [ ] 3.4 Log `Builtins.java` (2166 lines) split as a separate tech-debt item — *out of scope here*, just recorded.

### Phase 4 — Prove no behaviour changed
- [ ] 4.1 `nix develop -c make ci-local` green on the branch.
- [ ] 4.2 Re-run the live regression oracles — **M3.5** (a stock cardano-node adopts our forged block on the Conway devnet) and **M4.5** (a stock `cardano-cli` submits a tx through bean's socket). These are the strongest proof the consensus/native moves are behaviour-preserving. See [../runbooks/preview-spo-production.md](../runbooks/preview-spo-production.md) and [../research/devnet/conway-devnet-and-crosscheck.md](../research/devnet/conway-devnet-and-crosscheck.md).
- [ ] 4.3 Confirm scoped `--enable-native-access`: no native-access warnings from modules that shouldn't have it; the node still loads the libsodium VRF at runtime.
- [ ] 4.4 Merge to master (no `--force`); update the task tracker.

## 7. Verification strategy

The existing test suite is the spec — nothing here changes behaviour, so **green
tests at each commit are the safety net.** Add the two mechanical gates
(dependency-direction, native-access-scope) so the boundaries can't silently
re-erode. The M3.5 + M4.5 live cross-checks (Phase 4.2) are the end-to-end proof
because they exercise forging (consensus + VRF + KES) and the N2C submit path
against a stock cardano-node / cardano-cli oracle.

## 8. Risk & rollback

- Each phase is a separate, behaviour-preserving commit on a branch. If a step
  goes red, `git revert` it; `git mv` preserves history.
- **Biggest risk:** repo-wide import churn and the `SnapshotLoader` straddle —
  mitigated by Option A (don't touch the loader) and by doing the small native
  extraction first.
- **Coordination risk:** colliding with concurrent large in-tree edits —
  mitigated by the §0 clean-tree gate (the audit that was the immediate concern
  has landed). Also coordinate `bean-wallet`'s native-access removal with its
  maintainers.

## 9. Definition of done

- `crypto-ffi-sodium` and `consensus` exist; the §3 dependency graph holds.
- `crypto` and `ledger-conway` are free of native (`--enable-native-access`)
  dependencies; the flag is carried only by `crypto-ffi-sodium`, `storage`, and
  the app at runtime.
- Dependency-direction + native-access-scope checks are part of `make
  verify-rules` and green.
- `make ci-local` green; M3.5 + M4.5 live gates re-pass.
- CLAUDE.md + ADRs reflect the final reality; `make docs-check` green.
- No behaviour change; no banned commit trailers; no `--force` push.
