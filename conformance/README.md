# Conformance with the Haskell node

Bean must behave identically to the Haskell `cardano-node` — not similarly.
A single disagreement about a hash preimage, a rounding direction, or the epoch
at which a proposal expires is a chain fork.

This directory catalogues the places where the Haskell implementation does
something a from-scratch implementation would not naturally do, and turns each
one into a test vector.

## Layout

| Path | What it is |
|---|---|
| `CATALOGUE.md` | Generated index: every finding, by severity and domain. Start here. |
| `catalogue/*.md` | The findings themselves, one file per domain. Authoritative prose. |
| `reviews/*.md` | The adversarial read-back of each catalogue against the Haskell source. |
| `PLAN.md` | Generated queue: which finding is worth a vector next, and why. |
| `ASSETS.md` | Generated inventory of golden data already committed to the Haskell repos. |
| `vectors/<domain>/<ID>.json` | Executable test vectors, one file per finding. |
| `MANIFEST.json` | Generated machine-readable index tying findings to vectors. |
| `VECTORS.md` | The vector file format and what each status means. |
| `generators/` | Scripts that regenerate ground truth from the Haskell sources. |
| `tools/` | The generator and the checking scripts. |
| `JAVA-TRAPS.md` | Where a faithful port is hard for reasons of language, not specification. |
| `testing.goal` | What behavioural equivalence means here, and how it would be falsified. |
| `testing.prd` | What the test suite must contain, and how each part is judged done. |
| `testing.plan` | The order to build it in, with dependencies and stopping conditions. |
| `adversarial/` | The same code read as an attacker would: what a hostile peer can send. |

## What counts as a finding

Not "the ledger charges a fee" — that is in the specification and anyone
implementing from the specification gets it right. A finding is a place where
the code and the obvious reading come apart:

- **Bug compatibility.** Behaviour kept because the chain already depends on it.
  The PlutusV1 language view is CBOR-encoded twice; the pre-protocol-version-3
  reward aggregation drops all but one reward per credential. Both are wrong on
  purpose and must stay wrong.
- **Version-gated behaviour.** A rule that changes at a protocol major, often
  mid-era. Conway spans majors 9, 10 and 11 and several checks differ across them.
- **Hash preimages.** Anywhere bytes are concatenated, ordered, or re-used
  as-received rather than re-encoded.
- **Ordering that becomes an index.** Redeemer pointers, certificate application
  order, the sort that decides which witness matches which script.
- **Arithmetic.** Rounding direction, integer division, fixed point where a
  reimplementation would reach for a `double`.
- **Failure predicates.** The exact boundary, and which rule reports it — a
  transaction that fails for the *right reason at the wrong altitude* still
  diverges when a client depends on the reason.

Severity is about consequence, not effort:

| Severity | Consequence |
|---|---|
| `CONSENSUS-CRITICAL` | Chain fork, or a valid block rejected. |
| `VALIDITY` | A transaction or block wrongly accepted or rejected — including a block the node was entitled to forge and did not. |
| `INTEROP` | Peers, clients or operator tooling break; the chain holds. |
| `COSMETIC` | Observable but harmless. |

Where a finding could plausibly take either of two grades, one rule decides it:

> A wire-format or state-machine error is `INTEROP` when its worst outcome is
> that the node cannot communicate — it fails to connect, stalls, or is
> disconnected. It is `CONSENSUS-CRITICAL` only when it causes a block or
> transaction to be *interpreted differently* than the rest of the network
> interprets it.

So a wrong multiplexer header bit or mini-protocol id is `INTEROP`: nothing
propagates, but the chain is untouched. A wrong hard-fork era index is
`CONSENSUS-CRITICAL`: a Conway header read as Babbage is chain data understood
wrongly, and an encoder using the wrong index emits blocks other nodes read as a
different era.

Two values occupy the severity field without being severities. `REFUTED` marks a
claim that was investigated and disproved; `FOLDED` marks one that is true but
now lives under another id. Both keep their original id, so nothing is
renumbered and no disproved claim gets rediscovered as new — and they are kept
apart deliberately, because "this was wrong" and "this moved" are different
things to tell a reader.

## Provenance

Every finding cites `file:line` in one of the sibling checkouts, read at these
revisions:

| Repo | Revision |
|---|---|
| `cardano-ledger` | `a8202cd7f3` |
| `ouroboros-consensus` | `0ce94ef21` |
| `cardano-node` | `a38eac60b` (11.1.0-34) |
| `ouroboros-network` | `4b3ab76`, read from the nix store |

Protocol-version gates used to live in `Cardano.Ledger.HardForks`. That module
is gone; the predicates now live in each era's `Era.hs`. Anything citing
`HardForks.hs` is either historical or stale — treat it as suspect.

## One writer per file

This tree is built by many agents at once, and the files are large. Two rules,
both learned by breaking them:

**A catalogue file has one writer at a time.** While an agent owns a file,
nobody else edits it — not to fix a citation, not to correct a provenance note.
That happened here: a coordinator edit to `18-decoder-boundaries.md` landed
between an agent's write and its next read. The agent's work survived only
because it replaced text by exact match and aborted when the match failed. A
fuzzy or offset-based edit would have silently destroyed one side, and the
result would have looked perfectly well-formed.

**Corrections travel to the owner, not into the file.** If you find an error in
a file someone else is writing, report it and let them apply it. The generator
cannot detect a lost paragraph — `make conformance-check` verifies structure,
not content, so an overwrite passes every check in this repository.

The same episode produced two further lessons, both the error this catalogue
exists to catch, and both about the repository rather than the ledger.

First: an agent saw a correction appear shortly after another agent's message
and concluded that agent had written it. It had not. **Sequence is not
causation**, and a post-hoc inference stated as a finding is the failure mode the
review passes exist to remove.

Second, and sharper: a different agent then searched for the repository, the
branch and four commits, found none of them, and reported that the work might
not exist. All of it existed. It had searched `cardano-ledger` and `cardano-node`
— the two read-only trees — while the work lives in a third repository it never
looked in, and it ran `find` at a depth shallower than the file's path.
**Absence of evidence from a bounded search is not evidence of absence.**

That agent did the one thing that made the error recoverable: it stated its
bounds explicitly — which repositories it searched, to what depth, and that a
repository elsewhere would not appear — and said it was not asserting
fabrication. Anyone reading it could see immediately where to look next. A
negative result with its bounds attached is useful; the same result stated flatly
would have been worse than silence.

Which is the rule this whole catalogue runs on, applied to itself: **state what
you checked, how far, and what would settle the rest.**

With one refinement, from that agent's own retraction: it had written the caveat
when reporting to its peer, then opened its report to the coordinator with the
flat conclusion. **A caveat that does not survive into the conclusion is not a
caveat** — the conclusion is the only place it matters, because that is the part
that gets acted on. The same defect appears in findings: an honest limitation
buried in the body under an overstated title is an overstated finding. Put the
bound where the claim is.

## Review verdicts

Every finding carries a `**Verified**` bullet recording what a second agent found
when it read the claim back against the Haskell source.

| Verdict | Meaning |
|---|---|
| `CONFIRMED` | The claim holds. A sharpened `file:line` citation does not change this — the claim was right. |
| `CORRECTED` | The claim was wrong in substance and has been rewritten. |
| `REFUTED` | The claim is false. The finding keeps its ID with severity `REFUTED` so it is not rediscovered as new. |
| `UNVERIFIABLE` | Could not be settled from the sources at hand. The finding says what evidence would settle it. |
| `NEW` | Added during review, from a gap the first pass missed. |
| *(absent)* | Not yet reviewed. Do not build a vector on it. |

A review is evidence, not authority. Where applying one has turned up a bad
citation, an unreproducible value, or a grade that does not match the code, the
catalogue records what was actually verified and says so on the finding —
`SCR-56` is graded against its review for exactly that reason.

## Ground truth

Expected values are only worth what their provenance is worth. `VECTORS.md`
defines the four levels; in short:

1. Copy from a Haskell golden file where one exists. `tools/check_golden.py`
   lists which of the catalogue's claimed golden paths actually resolve on disk,
   ranked by how many findings cite them.
2. Otherwise run the Haskell. Neither `ghc` nor `cabal` is on `PATH` here, but
   `nix` is: `cd ../cardano-ledger && nix develop -c cabal repl <package>`.
3. Otherwise compute the value from an unambiguous primitive — `tools/blake2b.py`
   reproduces any vector whose preimage is a stated byte string.
4. A value read off the source by hand is marked `GROUND_TRUTH_PENDING` and is
   **not** authoritative until re-derived by one of the above.

## Working on this

```sh
make conformance-index                               # regenerate CATALOGUE.md + MANIFEST.json + PLAN.md
make conformance-check                               # fail if stale, or if a generator stops reproducing its golden
python3 conformance/tools/plan_vectors.py            # what to write a vector for next
python3 conformance/tools/check_golden.py            # resolve the catalogue's claimed golden paths
python3 conformance/tools/inventory_assets.py        # re-scan the Haskell repos for golden data
python3 conformance/tools/blake2b.py 256 80 80 a0    # reproduce a hash preimage
python3 conformance/tools/cbor_inspect.py FILE       # dump CBOR structure: definite/indefinite, tags, key order, offsets
```

Edit `catalogue/*.md` and `vectors/**`; never edit `CATALOGUE.md`, `MANIFEST.json`
or `PLAN.md` by hand.

## The adversarial pass

The catalogue proper was built by asking *what would a reimplementer get wrong?*
`adversarial/` asks a different question — *what would an attacker send?* The two
overlap but are not the same, and the second one was not asked systematically the
first time through.

| File | What it holds |
|---|---|
| `THREAT-INDEX.md` | The existing findings re-cut by threat rather than by subsystem, with an honest split between what is genuinely attacker-reachable and what merely sounds it. |
| `sweep-ledger.md` | A fresh read of the ledger's decoders and rules from the attacker's side. |
| `sweep-consensus-network.md` | The same for the mini-protocols, chain selection, the mempool and storage. |

The threat classes are divergence under hostile input, crash rather than reject,
resource exhaustion, integer behaviour, protocol abuse, and economic asymmetry.

Divergence is the one that matters most here, and it is peculiar to this project:
a hostile peer wins by finding an input the Haskell accepts and Bean rejects, or
the reverse. Every leniency the catalogue records — a decoder that tolerates
trailing bytes, an ordering the specification leaves open but the code depends
on, a value hashed as received rather than re-encoded — is an input an attacker
can use to make two honest nodes disagree. That is why *being stricter than the
Haskell is not safer*; it is a different way of being wrong.

The rule these files exist to enforce: **match the Haskell's acceptance set
exactly, including where it is more permissive than the specification.**

### What the pass found

61 new findings across the two sweeps, and a re-cut of the existing catalogue
that judged 106 of its findings genuinely attacker-reachable. Four results are
worth knowing before reading any of it.

**Counting adversarial findings by keyword does not work.** Of 142 findings a
keyword sweep flags, 86 are not attack surface — the largest group being the
highest-severity arithmetic in the catalogue, which is consensus-critical and
entirely unattackable because nobody chooses the stake distribution. Meanwhile 50
findings that *are* reachable use no adversarial vocabulary at all, and they are
the most consequential ones. This codebase describes its attack surface in the
vocabulary of encoding, not of attacks.

**Rational fields decode more permissively than anyone would guess.** Before
protocol version 12, `30([-1,-2])` and `30([2^65,2^66])` both decode to exactly
`1/2`, indistinguishable from `30([1,2])`: arbitrary-precision components, only a
zero denominator rejected, then reduction that normalises the sign, and only then
the bound check. Any other order of those steps splits the chain on one ordinary
pool-registration certificate. See `ADV-L-03` — this was not in the catalogue.

**Chain selection is a fold, and the two orders are different relations.**
`comparePraos` takes the configured tiebreaker flavour, restricted to a five-slot
window from Conway; the `Ord` instance hard-codes the unrestricted one. Since
startup selection goes through `Ord`, a restart is not a fixed point. See
`ADV-N-01`..`03` and `SEL-07`.

**Being stricter is its own failure mode, and it is the expensive one.** The
group where a node more correct than the Haskell drops honest peers and eclipses
itself fires in normal operation rather than under attack, and both sweeps
independently rank it above any single attack for a from-scratch implementation.

## Two rules learned the hard way

**A number that appears only in a source comment is not ground truth.** The
ledger documents min-UTxO for a 67-byte output as 978597 lovelace
(`Babbage/TxOut.hs:684-691`). That figure is arithmetically impossible —
978597/4310 is not an integer — and the formula gives 978370. The first draft of
this catalogue copied it. Recompute every figure.

**Being more correct than the Haskell is a bug.** The fixed-point `exp'` in
`libs/non-integral` differs from exact mathematics by 3.1e-11, and `ln'` by
1.7e-26. Those errors are consensus. An implementation that reaches for
`BigDecimal` or `Math.exp` computes a better answer and a different chain. See
`vectors/rewards/RWD-45.json`.

## Where to start

`PLAN.md` ranks what is worth pinning next. In general, prefer a finding that is
consensus-critical, applies to Conway or Dijkstra, already has committed Haskell
golden data, and has survived a review — those give a trustworthy vector for
little effort. Leave anything still marked `NOT REVIEWED` alone until a second
pass has read it back against the source.
