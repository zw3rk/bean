---
type: Research
title: "Adversarial smart-contract corpus (phase-2)"
---

# Adversarial smart-contract corpus (phase-2)

**Goal.** When we reach Plutus **phase-2** validation (M3+), our script
evaluator must be watertight. We will assemble — early, so sourcing isn't a
scramble later — a corpus of **adversarial / malicious / edge-case** scripts and
phase-2 test cases, so that every known class of on-chain exploit and every
evaluator edge case is covered by a test *before* we trust our validation.

This is deferred (phase-2 is out of scope until M3+), but the **sourcing and
licensing decisions are made now** and recorded here. Vendoring rules from
[fixture-sources.md](fixture-sources.md) apply; provenance goes in
[SOURCES.md](SOURCES.md).

## Vulnerability classes to cover (test taxonomy)

Derived from the public Cardano/Plutus security literature; each becomes a
positive *and* negative test once we have an evaluator:

- **Double satisfaction** — one payment satisfying two validators.
- **Datum / redeemer confusion**, "trust no UTxO" — unvalidated assumptions
  about an input's datum/owner.
- **Infinite mint / token-name confusion** — minting-policy gaps; wrong
  `CurrencySymbol`/`TokenName` checks.
- **Missing signature / wrong-signer** checks.
- **Unbounded value / datum size** — DoS via oversized datum or many-asset value.
- **Budget / step exhaustion** — `ExBudget` CPU+mem accounting, `SatInt`
  overflow truncation (2^63−1), step-counter slippage near limits.

## Sources (license decided up-front)

| Source | What it gives | License → how we use it |
|---|---|---|
| **plutus-conformance** negatives (`…/uplc/evaluation/**` with `evaluation failure` / `parse error` expected) | Erroring/malformed UPLC, builtin edge cases | **Apache-2.0** → **port directly**; primary corpus |
| Plutus budget goldens (`*.uplc.budget.expected`; `plutus-core/cost-model/`) | ExBudget accounting; exhaustion | **Apache-2.0** → port directly |
| **Plutonomicon** "Common Plutus Vulnerabilities" | Curated vuln catalog | **MIT** → reimplement as our own tests, attribute |
| **tweag/cooked-validators** | Attack *tooling*: auto-applies datum-hijacking / double-satisfaction mutations to tx sequences | **MIT** → template for a Java **mutation harness** (methodology, not copy) |
| **Anastasia-Labs/aiken-design-patterns**; **aiken-lang/aiken** | Correct patterns ⇒ implied anti-patterns | MIT / Apache-2.0 → derive cases, attribute |
| **MLabs** security guide; `mlabs-haskell/plutus-use-cases` | Vuln guide + sample code | Editorial / Apache-2.0 → derive tests |
| **vacuumlabs/cardano-ctf** (a.k.a. `Invariant-0/cardano-ctf`) | Purpose-built vulnerable contracts (double-satisfaction, "bank" series) | **GPL-3.0 → DO NOT vendor.** External oracle / study only |
| **vacuumlabs/audits** (PDF reports); Vacuumlabs blog series | Real audit findings, taxonomy | Editorial/PDF → mine for classes, write our own tests |
| **MinSwap ↔ WingRiders** post-mortem (Mar 2022) | Real LP/pool-NFT drain bug | Narrative → reconstruct as a regression case |
| **IntersectMBO/plutus-script-evaluation** | Real mainnet eval events (near-budget edge cases) | License **unverified** → verify before any use |

## Reuse policy (critical)

- **Apache-2.0 / MIT** sources (plutus-conformance, Plutonomicon,
  cooked-validators, aiken, MLabs samples) → port or derive **into our test
  source**, with attribution in [SOURCES.md](SOURCES.md).
- **GPL** (`cardano-ctf`) → **never** copied into our Apache-2.0 tree. Run our
  evaluator against it **out-of-tree** as an external oracle, or read it to
  design our own (cleanroom) cases.
- **Editorial / PDF / narrative** (audits, blogs, post-mortems) → these are
  *descriptions*; we author original tests from the described behaviour. Do not
  paste text.

## OPEN

- **OPEN (M3+):** build the phase-2 mutation harness (cooked-validators-style)
  that, given a valid tx, generates adversarial variants and asserts our
  evaluator rejects them.
- **OPEN:** verify `plutus-script-evaluation`'s license before considering it.
- **OPEN:** track the canonical Plutus cost-model + protocol-param budget limits
  per era (they change at hard forks) so exhaustion tests stay accurate.
