# The codebase has a personality

*Evidence pack for "Zero to One in Two Weeks". Every item cites a file path,
commit, or line. No private key material is reproduced. Repo:
`/Users/angerman/Projects/iohk/cardano-bean`.*

---

## 1. Most "I have become the spec" file

**Winner: `ledger-conway/.../MaryValueEncoder.java`** — a value re-encoder whose
entire reason to exist is to be *indistinguishable from the Haskell ledger*.

> *"The result is byte-for-byte what the node would produce."*
> — `MaryValueEncoder.java:39`

The class doc has fully internalised cardano-ledger's `Ord` instance, down to a
distinction most people never notice:

> *"that `Ord` is **pure lexicographic unsigned-byte order** — shorter-prefix-less,
> **not** CBOR length-first canonical order. We therefore sort with
> `Arrays.compareUnsigned` at both levels."*
> — `MaryValueEncoder.java` class Javadoc

It has stopped describing Java and started describing Haskell's `Data.Map`
serialization. It *is* the spec now.

**Runner-up:** `ledger-conway/.../ConwayTx.java` (1153 lines) — *"Verified against
conway.cddl"* with the CDDL grammar pasted inline as the source of truth
(`ConwayTx.java:40+`). The whole module's job is to consume block bytes
*"verbatim … so the forge can splice it into a block body byte-for-byte (no
re-encoding)"* (`ConwayTx.java:64`).

**Honourable mention — most "byte-for-byte" obsessed codebase:** the phrase
appears in **30+ source/test files** (`grep -rniE "byte-for-byte|byte-identical|
byte-exact"`). A sample: `ScriptDataBuilder.java:32` (*"Correctness is
byte-for-byte"*), `AncillaryManifest.java:42`, `MemPackTxOut.java:305`,
`ExMemory.java:26` (*"they must match byte-for-byte or the [budget diverges]"*).

---

## 2. Most "this is fine" workaround / leniency

**Winner: the empty-multiasset decode — "unwedge follower."** The Preview block at
slot **114551628** carries an output value `[coin, {}]` (an empty asset map). The
CDDL says that's malformed; the Haskell ledger accepts it as plain ada; therefore
it is on-chain; therefore bean *must* accept it or crash-loop forever behind the
tip.

The regression test narrates the incident
(`Regression_preview_114551628_empty_multiasset_value.java`):

> *"bean's `ConwayTx.decodeValue` threw 'output value with an empty multiasset is
> malformed', which wedged the node follower (it could not decode the block and
> crash-looped, frozen behind the tip)."*

The fix arc is two commits, TDD-ordered:
- `1c56ff72 ledger: failing test — empty-multiasset output value wedges block decode`
- `bb462b99 ledger: decode an empty-multiasset output value as ada (unwedge follower)`

The lesson, recorded as project memory: *"Loosen over-strict decode, don't assume
the chain is wrong."*

**The whole family of "this is fine" leniencies** (each one a block that would
otherwise wedge the follower):
- Non-canonical integers — `CborReader.java:31`, *"Decoding is lenient about
  minimal-length form … such encodings appear on-chain"*; regression
  `Regression_preprod_noncanonical_integer`.
- Indefinite-length **strings** — a live Preview block at slot **114401367**
  carries one; an earlier reject *"wedged the follower on that block"*
  (`CborReader.java` doc; `Regression_cbor_indefinite_length_strings`).

**Most philosophical "this is fine":** `GovernanceTracker.java:130-137` —

> *"a failure to decode the governance/delegation content of a single transaction
> is caught and skipped — it must never propagate out and stall the follow loop …
> The governance state feeds future enactment, **not block validity**, so a
> best-effort skip is safe and far preferable to wedging the follower on one
> surprising transaction (cf. the non-canonical integer that stalled the
> catch-up)."*

**Read this carefully — it is narrower than it sounds.** `GovernanceTracker` is a
`BlockSink` that keeps the *governance enactment state* (proposals / votes /
vote-delegation certs) current so the RATIFY/ENACT engine has live inputs. The "skip"
swallows a failure to decode a transaction's *governance content for that bookkeeping*
— it does **not** drop the transaction from ledger/UTxO validation or from state (that
is a separate path: `BlockValidator` / `LedgerValidator`). So this is best-effort
*governance-state* tracking that degrades gracefully, not the node ignoring a
transaction. (For the node's real enforcement posture — monitor vs enforce — see the
"Enforcement posture" note in `presentation_expose.md` §2 and `tests.md`.) The catch
block literally prints `"governance: skipping tx whose proposals/votes
failed to decode: "` and carries on. This is fine.

**Most institutionalised "this is fine":** an entire `--admission-mode
strict|lenient` flag (`FullNodeMain.java:195`, `:362`) where LENIENT means *"log
every non-accepted submission … invalid txs are logged, not dropped"* — a
"passive-sentry door" (`LocalNodeMain.java:40`).

---

## 3. Most elegant abstraction

**Sealed interfaces + exhaustive pattern-matching `switch`** — the project's
declared default for sum types (CLAUDE.md: *"Sealed interfaces model sum types …
never `instanceof` chains"*), and it actually delivers. `grep -rln "sealed
interface"` finds them used exactly where they should be — every mini-protocol's
message type is a sealed sum:

- `network-protocols/.../chainsync/ChainSyncMessage.java`
- `.../blockfetch/BlockFetchMessage.java`
- `.../txsubmission2/TxSubmission2Message.java`
- `.../handshake/HandshakeResult.java`
- `.../localstatequery/LocalStateQueryMessage.java`
- `bean-wallet/.../core/BuildResult.java`, `.../state/WalletAction.java`
- `bean-index/.../ingest/ChainEvent.java`, `.../Pattern.java`

A protocol state machine modelled as a sealed hierarchy decoded by an exhaustive
`switch` is the single cleanest "use the platform, don't transliterate Haskell"
win in the repo.

**Runner-up:** `Builtins.evaluateBuiltin` (`Builtins.java:62+`) — one giant
exhaustive `switch (builtin)` over the `BuiltinFunction` enum dispatching all 101
Plutus builtins. Ugly in size (see §5/§4), elegant in shape: the compiler proves
every builtin is handled.

---

## 4. Most terrifying abstraction

**Winner: `consensus/.../FixedPoint.java` + `NonIntegral.java`** — a hand-built
34-digit fixed-point arithmetic substrate whose only purpose is to reproduce
Haskell's `Data.Fixed` rounding *exactly*, so the Praos leader check agrees with
the ledger **bit-for-bit in the razor-thin boundary band**.

> *"`Data.Fixed` rounds **toward negative infinity** (Haskell `div`) … so
> `floorDiv` is used throughout — **never** `BigInteger.divide`, which truncates
> toward zero."*
> — `FixedPoint.java` class Javadoc

> *"natural log via a continued fraction … and the early-exiting Taylor comparison
> of `e^x` … it must match the reference's algorithm and rounding exactly
> (review M-5). Recursion in the Haskell source is rendered as bounded loops
> here."*
> — `NonIntegral.java` class Javadoc

What makes it terrifying is the stakes-to-subtlety ratio: a single
truncate-vs-floor mistake on a value like `ln(1 − f)` (which is negative, so the
rounding *direction* matters) silently makes you elect — or fail to elect — a
slot leader differently from the rest of the network. The horror is documented
calmly, which is somehow worse.

**Runner-up:** `crypto/.../Sum6Kes.java` — a sealed-interface implementation of
the `Sum6KES Ed25519 Blake2b_256` Merkle-tree key-evolving signature scheme. Per
CLAUDE.md's crypto policy this is *"our composition"* of a *"documented MMM scheme
— not a primitive"* — i.e. the one place the rule-10 "never roll your own crypto"
line is walked right up to, deliberately, with a citation.

---

## 5. Most boring-looking file that did heroic work

**Winner: `cbor/.../CborReader.java`** (543 lines). It looks like the most boring
file in any codebase — a CBOR decoder, a solved problem since RFC 8949. Its
Javadoc reveals it is load-bearing for the *entire node's survival on the live
chain*:

> *"a chain-following decoder must accept what `cborg` produces … an earlier reject
> of indefinite-length strings, audit item CBOR-5, wedged the follower on that
> block."*
> — `CborReader.java:26-44`

It is "streaming, zero-copy … over a MemorySegment … the same reader serves wire
decoding and on-disk reads" — and every leniency it grew (§2) was paid for by a
real block at a specific slot that briefly took the node offline. The most boring
file is the one that has been bitten the most.

**Runner-up:** `MemPackTxOut.java` — a TxOut codec whose comment at line 305
notes that getting the integer encoder wrong meant *"diverging byte-for-byte from
the node"* on `query utxo`; regression `Regression_mempack_txout_bignum_uint64`.

---

## 6. Most useful / most emotionally-loaded log line

**Most emotionally-loaded:** `BlockValidator.java:242` —

```
"⚠ block phase-2 divergence at slot "
```

This is the line that prints when bean's Plutus evaluator disagrees with a block
the network already accepted as valid. Every occurrence is a small existential
crisis ("the chain says yes, I say no — who's wrong?"), and it is precisely the
line that keeps phase-2 enforcement in monitor mode (roadmap §9.2). Its siblings:
`"⚠ block phase-1 divergence at slot "` (`:288`) and the doom-line
`"adopted block fails phase-1 at slot "` (`:298`).

**Most quietly triumphant:** `BlockValidator.java:264` — `"✓ GOV agree"` vs
`"⚠ GOV diverge"` on the same line. A binary verdict on whether bean's governance
rules match reality, every block.

**Most useful (operationally):** `HeaderMonitor.java:450` —

```
"[hdrmon] NONCE-VERIFY at slot %d vs %s (per-block η evolution vs the node):"
```

This is the diagnostic that cracked the cross-boundary nonce saga: per-block η
evolution compared against the oracle node, slot by slot.

**Best emoji-driven UX:** `LeadershipScheduleEmitter.java:108` — `"📅 epoch %d:
%s (%s…) σ=0 → 0 leader slots"` — a calendar emoji telling you, gently, that your
pool has no stake and will never lead.

---

## 7. Most optimistic commit message

**Winner:** `24f45670 consensus: from-genesis TPraos VRF verification — η₀
cracked (M8.2)`. "**η₀ cracked**" is the sound of someone who has just defeated
the Shelley genesis nonce after a long fight. (Project memory corroborates: *"the
'VRF puzzle' was leadership, not the VRF."*)

**Strong contenders:**
- `3a28e072 node: trustless from-genesis N2N sync orchestrator — works live` —
  the two most optimistic words in systems programming: *works live*.
- `796b8607 sync: overlap pipeline + batch fsync — 62 -> 327 blk/s from-genesis`
  — a 5× number in a single subject line.
- `1a6adbb7 docs: record the 3.48x full from-genesis validation (37.5 min, 0
  violations)` — *0 violations* is the whole job, stated as an aside.
- `d75366e6 sync: self-healing header stream — reconnect + re-intersect on drop`
  and `28b709d6 …self-healing fetch worker pool` — "self-healing" twice in one
  day is peak optimism.

**Most honest anti-optimism (for contrast):** `a635a54d sync: revert low-RTT
header probe — it hung startup for minutes`. The same `/goal` energy, pointed at
its own mistake.

---

## 8. Most heroic test name

`git ls-files '*Test.java' '*IT.java'` + `Regression_*`. The hall of fame:

- **`DevnetForgeAsPoolIT`** — the M3.5 gate as a test: forge a block as a
  registered pool and prove a stock node would adopt it. The doc
  (`DevnetForgeAsPoolIT.java:38`): *"our validator agrees with a stock node
  byte-for-byte."*
- **`Regression_nonce_duplicate_block_double_fold`** — names the exact bug
  (re-delivered blocks double-counted into the evolving nonce) in the filename.
- **`BeanSigmaDriftReplayIT`** — replays the real on-chain chain to hunt a
  drifting σ; its log lines are tagged `[σ-drift]` throughout
  (`BeanSigmaDriftReplayIT.java:137+`).
- **`N2nProviderFuzzTest` / `N2nConsumerFuzzTest` / `AdversarialFollowTest` /
  `AdversarialInputTest`** — the "assume the peer is hostile" suite.
- **`Regression_value_conservation_coin_overflow`** — Javadoc: the check is
  *"latent while phase-1 was monitor-mode; load-bearing once [enforced] on
  adversarial network input."*
- **`PreprodGenesisVrfIT`** — `:99`: *"VRF must verify from the preprod Shelley
  η₀."*

The naming convention itself is heroic: `Regression_<slug>` files read as a
catalogue of *every way the real chain has surprised a fresh node* —
`empty_multiasset`, `noncanonical_integer`, `ns8_segwit_header_arm_offset`,
`peersharing_ipv4_octet_order`, `babbage_collateral_balance_ada_only`.

---

## 9. Notable comments that link code → `lode/` research (the discipline)

The "code comments link to spec, `lode/` links to source + upstream spec"
discipline (rule 2) is visibly enforced. Examples where a source comment cites a
specific research doc:

- `CborReader.java:34` → `lode/research/cbor/non-canonical-integer-leniency.md`
- `ExMemory.java:26` → `resources/cost-model/README.md` (the cost-model goldens)
- `UplcFlatDecoder.java:156` — explains a decode-leniency *divergence* inline.
- `Regression_preprod_noncanonical_integer.java:34` →
  `lode/research/cbor/non-canonical-integer-leniency.md`
- The consensus comparator is grounded in `lode/research/consensus/REVIEW.md`,
  whose flag *"The `Down` inversion is load-bearing and counterintuitive"*
  (REVIEW.md:25) is the kind of note that prevents silently following minority
  forks.

---

## 10. The funniest / most quotable lines — the absurdity of "build a Cardano node in Java in two weeks"

1. **The whole CLAUDE.md crypto policy table** is a deadpan list of "things we
   swore we would never write" right next to "things we wrote anyway, carefully":
   *"We **never** implement a cryptographic primitive"* … followed by KES
   (*"our composition … not a primitive"*) and BLS12-381 (*"Replaced an earlier
   hand-rolled pure-Java tower-field implementation — a rule-10 violation that
   could not match IETF hash-to-curve or the optimal-ate pairing."*) — a confession
   that they did, briefly, roll their own pairing-friendly curve, and it didn't go
   well. (`CLAUDE.md`, Crypto policy.)

2. **CLAUDE.md, on Byron:** *"we … never implement Byron or other legacy eras."*
   Reality: the `ledger-byron` module exists, with `00abe57d ledger-byron: Byron
   OBFT block-signature verification` and ADR-0018 (*"sync from genesis — full
   historical validation"*). Two weeks was enough time to break your own promise
   about scope.

3. **`a635a54d sync: revert low-RTT header probe — it hung startup for minutes`**
   — the one-line tragedy of a clever optimisation.

4. **`NonIntegral.java`:** *"Recursion in the Haskell source is rendered as
   bounded loops here."* — the entire "idiomatic Java, don't transliterate
   Haskell" philosophy compressed into nine words, while doing exactly that to a
   Taylor series.

5. **`MaryValueEncoder.java:39`:** *"The result is byte-for-byte what the node
   would produce."* — the project's mission statement, hiding in a comment about
   sorting asset names.

6. **`GovernanceTracker.java:136`** (full quote in §2): catching *"one surprising
   transaction"* and skipping it rather than wedging — "surprising transaction"
   being the politest possible name for "a block on the live chain that broke our
   assumptions again."

7. **The σ / η notation everywhere.** Commit subjects and log tags casually use
   `σ-drift` (`d0658f1a`, `10a41540`), `η₀ cracked` (`24f45670`), `σ=0 → 0 leader
   slots` (`LeadershipScheduleEmitter.java:108`). The codebase speaks fluent Greek
   because the Praos paper does.

8. **`roadmap.md` opening:** *"⚠ STALE — read §9 first."* A roadmap that warns you
   it has already outrun itself — because at ~85 commits/day, it had.

---

## UNKNOWN / not investigated

- Whether any single comment explicitly jokes about the "two weeks" framing in
  prose — searched (`grep -rniE "two weeks|from scratch|half of cardano"` in
  `*.java`) and found **no** in-source two-weeks joke; the absurdity lives in the
  commit log and CLAUDE.md, not in code comments. Marked UNKNOWN for any
  in-source explicit time-frame humour.
