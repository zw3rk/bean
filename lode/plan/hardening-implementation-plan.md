# Hardening Implementation Plan — cardano-bean

**Status**: Active  
**Kickoff**: 2026-06-10  
**Branch**: `master` (commit `0605e66`)  

---

## §1 — Setup (Day 0)

### Per-person worktree (never share a tree)

```bash
git worktree add ../bean-<task> -b work/<task> master
cd ../bean-<task>
```

Each person works in their own worktree. Sharing a worktree caused the
last team's phantom "Gradle hangs" — lockfiles and incremental compilation
collide when two processes touch the same build directory.

### Warm the build (cold is slow, not hung)

The first Gradle invocation downloads dependencies and resolves the module
graph. Give it 5 minutes:

```bash
nix develop -c gradle build --offline   # once deps are cached
nix develop -c gradle build             # first time (fetches deps)
```

After the warm-up, incremental compilation is fast (~10s).

### cardano-cli (for live gates only)

```bash
nix develop -c make verify-n2c-cli   # fetches cardano-tools, extracts cardano-cli
# cardano-cli 10.15.1.0 lands in /tmp/cardano-tools/cardano-cli
```

The binary comes bundled with `cardano-node` inside the `cardano-tools` zip
from the IOG Hydra. See `scripts/oracle.sh` for the nix build recipe.

---

## §2 — Working Agreement

1. **Test/vector first; never edit a test or expected value to make it
   pass** — escalate instead. The test defines correct behaviour.
2. **The oracle defines "correct"** — canonical PluC, cardano-base,
   ouroboros-network, and the Cardano Blueprint are authoritative.
   Vibe-coded expected values from other nodes are not truth.
3. **Own worktree per person** — avoids branch-thrash and phantom build
   failures.
4. **🔴 tasks are senior-paired** — crypto, consensus, budget, and
   cost-model semantics must be reviewed before merge.
5. **Log every vendored fixture** in `SOURCES.md` (pinned SHA + license)
   before committing. The audit trail is part of the deliverable.

---

## §3 — The Four Gates

Every change passes four gates before merge:

| Gate | What | Command |
|------|------|---------|
| **Red** | A failing test exists that demands the new behaviour | Write the test, run `nix develop -c gradle :<module>:test --tests "<test>" --offline`, confirm FAILED |
| **Green** | Minimal code passes the test | Implement, run test, confirm PASSED |
| **Verify** | Full suite + rule checks pass | `nix develop -c make test && nix develop -c make verify-rules` |
| **Milestone** | Conformance, live gate, or cross-check validated | Depends on workstream — see §4 exemplars |

---

## §4 — Ordered Workstreams

### Workstream 0 — Rails (1 person, senior, Day 1)

**Prerequisite for all other workstreams.**

| ID | Task | Effort |
|----|------|--------|
| **R1** | ArchUnit tests encoding ADR-0008 (native confine) — build-breaking test that `storage` and `crypto-ffi-sodium` are the only modules with `--enable-native-access` | 2h |
| **R2** | ArchUnit test encoding ADR-0009 (consensus) — build-breaking test that `ledger-conway` does not depend on `consensus` | 1h |
| **R3** | JVM hardening flags: `--illegal-native-access=deny`, `-Xmx+ExitOnOutOfMemoryError`, `-Xss4m` in convention plugin | 1h |
| **R4** | Gradle dependency-verification enabled (checksum lock for BouncyCastle) | 1h |
| **R5** | JaCoCo code-coverage floor: 70% line coverage, build-breaks on regression | 2h |

**Output**: `buildSrc/.../HardeningPlugin.java`, verified by `make verify-rules`.

### Workstream A — Fixtures (1 junior, after Rails)

**Goal**: Vendor all reference test fixtures, light up the conformance corpus.

| ID | Task | Fixture source |
|----|------|---------------|
| **A1** | Wire `plutus-conformance` corpus — conformance vectors from PluC | `~/Projects/zw3rk/pluc-claude-code/data/` |
| **A2** | Vendor handshake test vectors from Blueprint CDDL | `lode/research/specs/cardano-blueprint.md` |
| **A3** | Vendor crypto golden vectors (KES, VRF, Ed25519) from cardano-base | `/Users/angerman/Projects/iohk/cardano-base` |
| **A4** | Vendor snapshot conformance fixtures (Mithril Conway) | `lode/research/ledger/snapshot-format.md` |
| **A5** | `SOURCES.md` — pinned SHA, license, provenance for each fixture | lode/research/test-fixtures/ |

### Workstream B — UPLC Hardening (junior + senior pairing for 🔴)

**Goal**: Make the evaluator bullet-proof: conformance, budget, security.

| ID | Task | 🔴? |
|----|------|-----|
| **B1** | Fix evaluation failure sentinel — `CekException` with location info, never `null` returns | 🔴 |
| **B2** | Budget overflow guards — `ExBudget` multiplication/addition overflow detection | 🔴 |
| **B3** | Per-builtin slope+intercept cost models from protocol parameters | 🔴 |
| **B4** | `case` statement parser support (largest conformance gap, ~120 failures) | |
| **B5** | Fuzz harness: random UPLC programs → compare budget + result against PluC | |
| **B6** | De Bruijn convention correctness — conformance alignment | |
| **B7** | Adversarial input: truncated flat encoding, huge integers, nested delays, deep recursion | |

### Workstream C — Network Hardening

**Goal**: Resilient multi-protocol node — SDU, mux, mini-protocols.

| ID | Task |
|----|------|
| **C1** | SDU reassembly buffer overflow protection |
| **C2** | Multiple CBOR messages in a single SDU — decode and handle correctly |
| **C3** | Protocol timeouts: BlockFetch timeout, ChainSync AwaitReply timeout |
| **C4** | KeepAlive cookie validation (16-bit truncation) |
| **C5** | Tx-policy: full Conway phase-1 validation in mempool admission | 🔴 |
| **C6** | Concurrent peer disconnection — clean up mux resources without data-race |

### Workstream D — P2P (deferred, senior-owned only)

Not in scope for the hardening sprint. Requires Ouroboros mini-protocol
version negotiation and peer discovery — separate design ADR needed.

---

## §5 — Task Card Template

```markdown
### Task: [ID] — [Title]

- **Owner**: [name]
- **Worktree**: `work/[task-id]`
- **Gate 1 (Red)**: [test name] — `gradle :<module>:test --tests "<test>" --offline`
  - Failing commit: `[sha]`
- **Gate 2 (Green)**: [fix description]
  - Passing commit: `[sha]`
- **Gate 3 (Verify)**: `nix develop -c make test` — `BUILD SUCCESSFUL` ✓
- **Gate 4 (Milestone)**: [conformance/cross-check result]
- **Fixture sources** (if applicable): `lode/research/test-fixtures/SOURCES.md`
- **Escalation**: [why, if blocked]
```

---

## §6 — Two Fully-Worked Exemplars

### Exemplar 1: Wire plutus-conformance corpus + fix evaluation failure sentinel (A1 + B1)

**Gate 1 (Red)**:
```java
// plutus-uplc/src/test/.../ConformanceTest.java
@Test void conformanceVectorsPass() {
    // This test FAILS: 824 tests, ~481 failures
    // Expected: all pass after fixing the sentinel + format issues
    ConformanceTest.runAll();
}
```

**Gate 2 (Green)**:
```java
// plutus-uplc/src/main/.../CekMachine.java
// Before: return null on evaluation failure
// After: throw new CekException("evaluation failure at <location>", term, stack)
// Conformance tests now match: null return → CekException caught and compared
```

**Gate 3 (Verify)**: `nix develop -c make test` — all conformance tests match PluC ± format diffs.

**Gate 4 (Milestone)**: Conformance pass rate improves from 42% → target 80%.

### Exemplar 2: ArchUnit ADR-0008 guardrail (R1)

**Gate 1 (Red)**:
```java
// buildSrc/src/test/.../ArchitectureTest.java
@Test void onlyStorageAndCryptoFfiHaveNativeAccess() {
    // Reads module build.gradle.kts files, fails because all modules
    // currently inherit --enable-native-access from convention plugin
    var modulesWithNative = scanForNativeAccessFlag();
    assertThat(modulesWithNative).containsExactly("crypto-ffi-sodium", "storage");
}
```

**Gate 2 (Green)**:
```java
// buildSrc/.../cardano-bean.java-conventions.gradle.kts
// Remove: jvmArgs("--enable-native-access=ALL-UNNAMED")
//
// crypto-ffi-sodium/build.gradle.kts
// Keep: jvmArgs("--enable-native-access=ALL-UNNAMED") (test task only)
//
// storage/build.gradle.kts
// Add: jvmArgs("--enable-native-access=ALL-UNNAMED") (test task only)
```

**Gate 3 (Verify)**: Architecture test passes. `make test` — all existing tests green.

**Gate 4 (Milestone)**: ADR-0008 is mechanically enforced. Any PR that adds `--enable-native-access` to another module breaks the build.

---

## §7 — Pitfalls the Last Team Hit

| Pitfall | Fix |
|---------|-----|
| **Gradle "hangs"** — sharing worktrees causes lockfile collisions | Per-person worktree (§1) |
| **Editing expected values** — test said `(con bool True)` but evaluator returned `(con bool False)`, so someone changed the test to expect `False` | §2 rule 1: escalate, don't edit |
| **Vibe-coded correctness** — copied expected values from a Go node that had known bugs, made our evaluator match the bugs | §2 rule 2: PluC/Blueprint is the oracle |
| **Circular imports** — `ledger-conway` imported `consensus` in a test, breaking the module boundary | ArchUnit guardrails (R2) catch this at build time |
| **`out.index()` doesn't exist** — Transaction.Output is a record without an `index` field; use loop counter for UTxO refs | Read the record definition before coding against it |
| **`BlockView` package drift** — lives in `...blockfetch.BlockView`, not `...network.protocols.BlockView` | Use IDE navigation or `find -name` |

---

## §8 — Escalation Rules

1. **Blocked >30 min** → post in team channel with: task ID, what you tried, the exact error.
2. **Test vs. oracle mismatch** → flag to senior; do not edit the test.
3. **Design ambiguity** (e.g., "should the budget overflow return Error or saturate?") → check PluC source, then escalate if still unclear.
4. **Native code / FFM issues** → senior-only; do not touch `SodiumVrf` or `libsodium` without pairing.
5. **`make verify-rules` fails after your change** → your PR is blocked. Fix it before asking for review.
