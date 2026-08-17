---
type: Report
title: "Pre-publication review — defect catalogue and owner-residue log"
date: 2026-08-17
status: findings
audience: publication-migration coordinator and owner
publication: private-transition-only
base: fix/pooltool-test-api-key @ c74b7131d
---

# Pre-publication review — defect catalogue and owner-residue log

> **Transition-only document.** It names private owner repositories, hosts, and a credential
> disposition. Keep it in the restricted source repository. Do not carry it into the public
> Cardano Bean tree or history.

Scope: a fresh in-depth review of the retained node codebase at `c74b7131d` (13 parallel
subsystem reviews, every High claim re-verified against source), plus a complete inventory of
owner references — Kalxas, Bitgongjakso/Bean Ops, ZW3RK, and related identities — in the tracked
tree **and the full Git history**. Companions, both committed on
`review/adversarial-post-e39230ff2`:

- `lode/reports/2026-08-17-adversarial-review-post-e39230ff2.md` — the range review whose 28
  findings Part A.0 tracks.
- `lode/reports/2026-08-17-publication-residue-review.md` — the tree-residue review whose claims
  Part B re-verifies at this HEAD.

---

---

# Remediation status — 2026-08-17

Everything below was fixed on `fix/pooltool-test-api-key` in this session unless marked otherwise.
Each fix is TDD'd (a failing case first, then green) and committed separately with its evidence.

**Verified at the end of the sweep**, with stale JUnit XML deleted first and `--rerun-tasks` forcing
re-execution, counts read from the XML rather than the console (a green `check` in this repo is not
by itself evidence):

| | |
|---|---|
| Executed tests | **7,288 across 16 modules — 0 failures, 0 errors** |
| `make policy-check` | passes end-to-end, both readiness markers |
| `git diff --check` | clean |

(`testkit` reports zero tests because it is a `src/main`-only test-support library.)

## Closed

- **A-BLOCK-01** `sliceByteString` overflow · **A-HIGH-01** ECDSA verkey width · **-02** strict UTF-8 ·
  **-03** blockNo succession · **-04** equal-height commit veto · **-05** header-state rewind on
  rollback · **-06/-07/-08** from-genesis wedge, fail-open store, turbo resume budget · **-09**
  duplicate cert signers · **-10/-11** Dijkstra duplicate body keys and per-level UTXO rules ·
  **-12** Conway credential shape · **-13** treasury-sum overflow · **-14** HeaderMonitor fail-closed
  and honest banner · **-15** blank comma-list flags · **-16/-17** flat Constr/Case version gate and
  Word64 tag.
- Mediums/Lows across every module, plus the Part B residue sweep: `musashi`, `darwin-2`, `kleioscan`,
  `crimsonpool`, `clickhouse`, `fly.io`, `6PN`, `BEAN1`–`BEAN10` labels, owner hosts/IPs,
  machine-local paths, the `[sentry]` diagnostics, all 69 stale `CLAUDE.md` citations, and the
  `--pooltool-*` surface (renamed vendor-neutral; see the cross-repo note below).
- Part B **S-1** (operator-key ignore rules committed), **S-7** (personal SCM coordinate), the stale
  README artifact tuple, all **99 dangling `lode` links**, and the policy gates: **A-MED-02**
  (`policy-check` fail-open), **A-MED-03** (native-access gate wired), the tautological CI sentinel,
  version provenance, `make install-hooks`, `make secret-scan`.
- **diagnostics API boundary** — closed in two halves. The *gate* half: the old check audited one
  checked-in sample consumer and never the consumer this repository actually builds, so it could not
  fail for the reason it existed; it now diffs `node-app`'s real coupling against a manifest **both
  ways**. Auditing that coupling turned up a 21st coupled type the import-only diff could not see —
  `node-app`'s own `MithrilMerkle` reaches this module's by fully-qualified name because the simple
  names clash — so fully-qualified uses are audited too, and that type is declared.
  The *architectural* half: 8 of the then-20 declared types sat in `internal` packages while being
  the de facto API. They moved to `json`, `phase2`, and `snapshot`, siblings of the `checkpoint` and
  `mithril` packages that already held node-facing types. **No visibility changed in the move** —
  every type kept its exact access modifier, and the snapshot cluster's package-private seams stayed
  package-private by keeping their only callers in the same package. `internal` now holds one class
  and, enforceably, has no consumer outside the module.
  A new sibling gate, `scripts/check-node-diagnostics-type-visibility.sh`, asserts the structural
  property the manifest diff cannot: every `public` type must account for itself as an external
  facade, a declared `node-app` coupling, or an enumerated module-private type, and nothing outside
  the module may name an `internal` package. Its 12 fixtures pin the rejections, including a newly
  `public` internal class — the case a gate that cannot fail would miss. The external-consumer gate
  also stopped naming forbidden packages in a list (which would have let `json`/`phase2`/`snapshot`
  through unremarked) and now rejects any subpackage reach by shape.
  **Residual, now enumerated instead of latent:** three types are `public` only because Java has no
  module-internal tier without JPMS — their callers live in another package of the same module.
  They are listed with per-type reasons in
  `config/architecture/node-diagnostics-module-private-types.txt`, and the gate fails if that set
  grows, if an entry loses its cross-package caller, or if anything outside the module binds one.
  A `module-info` would still have to export all three, so it would bind external consumers without
  changing that count.

## Corrections to this catalogue, established while fixing

Nine findings were wrong or incomplete as written; each correction is recorded inline above and
committed beside its fix. The recurring lesson: **a review that is not re-verified at fix time
propagates its own errors into the code.** Notably, four of this catalogue's proposed remedies would
have made things *worse* — rejecting uint64 coins at the decode boundary, tightening
`LeiosBlsStake`'s indefinite array, failing loudly on an unexpected cost-vector length, and hiding
the `node-diagnostics` internal classes — and were correctly refused.

## Open, with reasons

| Item | Why it is not done |
|---|---|
| **A-MED-09** pre-Conway pparam epoch boundary | **CLOSED** (`237328a37`), and the stated blocker was itself wrong. The local `cardano-ledger` checkout has a stale *HEAD*, but it *contains* the pinned `LeiosSpecPin.LEDGER_COMMIT` (`9edd1c6640`), and `Ppup.hs`/`Upec.hs`/`Newpp.hs` all read cleanly from it via `git show <rev>:<path>` — "the checkout is stale" was never a reason not to ratify. Ratified: the update's `epoch` field is the **vote** epoch, not the effect epoch, and *both* submission windows collapse to "in force from `voteEpoch + 1`". Re-verified independently on 2026-08-18, including RED-before/GREEN-after on the committed regression. Residue: `Phase2CostModelTracker.fromGenesis` passes `bootstrapEpoch = -1`, which leaves the scalar fold inert on that one path — separate defect, see below. |
| **A-MED-26** per-language builtin availability gate | **CLOSED** (`5d2078957`). It was first committed *unwired* — the gate existed, every production decode path still called the ungated overload, and the wiring was left as a handoff note. The parallel adversarial review caught that, not this sweep (`BEAN-AR-20260818-05`); both `Phase2Validator` decode sites now pass the protocol major. The lesson is recorded here on purpose: "available at the call site" is not "wired". |
| **A.0** seven ADR branches | **CLOSED as reviewed.** Branches 1-6 are merged (each shows zero commits ahead of HEAD), and branch 7 `fix/leios-w32-epoch-schedule-from-genesis` is correctly the *only* one still unmerged — the review's verdict was DROP, because taking its side silently reverts `-18` while leaving branch 2's guard and its five passing tests in the tree as dead code, and master's javadoc already carries its commit-message substance. The branch ref is left in place; "drop" means do not merge it, not destroy it. C1 was hand-merged (branch 4's `TxIngestActivity` wholesale, branch 1's `samples()` dedup discarded, `everFed`/`claimHardBackstop` re-applied by hand) and the 2026-08-18 adversarial review re-audited that resolution blob-by-blob and found it clean. The stale bundle pin the review flagged (`549411804`) was corrected to `9816c8b1a` in `0edb1e68c`. |
| **P-2..P-5** architecture TSVs | **NOT blocked after all — this row was wrong.** The plan asks for a neutral provider-only manifest with the combined inventories kept "only in the restricted migration archive", and this repository IS that archive because it retains full history. Only columns 4-6 (`consumer_owner`/`consumer_project`/`consumer_path`) carry owner identity. Being derived now, together with the coupled `NetworkProviderMigrationLedgerTest` rewrite and the denylist→allowlist conversion. |
| **P-1** `ops/darwin-2` | **ASSIGNED to the operator** (owner decision, 2026-08-18: "I'll have the operator investigate this"). Nothing is deleted here until they report. Open, and the reason narrowed **twice**. Not "destroys the only copy" (the files are in history). Nor "Bean Ops does not have it": the migration archive marks the row `approved` with a destination commit/hash recorded, so the plan's import gate is satisfied for it. The actual blocker is `F1` in the migration coordinator's rulings — the supervisors **pin different bundles** and R8 *deliberately left that pin to the owner*, recording the divergence rather than a recommendation. At HEAD it is a **three-way** split, not the two-way one the archive froze: Bean Ops `b10d18f08`, this repo `549411804` (branch-1 only, predating branches 2-6 and this whole sweep), and darwin-2 actually running `9816c8b1a`. The review's "drop `d0e1bc8e4` and pin post-merge" was not carried out, so the real answer is likely a *fourth* pin built from post-merge `master`. Deleting here leaves the oldest pin as the surviving copy, and a deploy at `9816c8b1a` or later must discard `db/leios/utxo*` generations. Separately, the Bean Ops tree the archive cites (`b099e17a75f6`) is not reachable from this machine, so the semantic merge cannot be performed here regardless. The three unreviewed scope-creep files **were** removed (`28fd08ffc`). See `lode/runbooks/owner-gated-publication-actions.md`. |
| **S-2** rotate the exposed PoolTool key | **The key has never left this machine — measured 2026-08-18, and it changes the risk.** A remote *does* exist (`github.com/angerman/cardano-bean`) and the repo *has* been pushed — `refs/remotes/origin/master` sits at `143c96175` (2026-07-16), with two `update by push` reflog entries. But the key was introduced at `39665d1d1` on **2026-07-20**, four days *after* that push, and all **8** commits that touch the value are unreachable from `origin/master`. So it was never published, and the truncation premise "hasn't been pushed anywhere" is wrong about the repository yet right about the key. Two consequences: in-place truncation is **not needed** for this — the plan's Phase-4 fresh-root export already yields a history-free public artifact — and it would now cost a force-push (`origin/master` is an ancestor of HEAD) plus dangling `bean-migration-archive`'s `source_commit`/`source_blob_oid` provenance rows, which nothing else can resolve. **CLOSED as WON'T ROTATE** — owner decision, 2026-08-18: "We do not want to rotate the pooltool key!" Defensible on the measurement above: the key was never published, so there is no third party to revoke it from. Accepting that changes what the fix *is* — the credential stays live, so the residual risk is no longer exposure but **accidental publication**, and one command does it. `make secret-scan` reads only the tracked tree at HEAD, where the value is gone, so it is green and stays green while 7 key-bearing commits sit inside the range a plain `git push` would send to the configured `origin`. Every gate reported clean one command away from publishing a live credential. **Compensating control** (`scripts/check-push-secrets.sh`, installed by `make install-hooks`): a pre-push gate that scans the pushed *commit range* rather than the tree, refuses when it carries the credential shape, names the offending commits, and fails closed if its tooling or ruleset is missing. Five fixtures pin both directions — a clean range must pass, or a gate that always fires gets switched off and takes the real protection with it. Overridable only through an explicit `BEAN_ALLOW_SECRET_PUSH=1`, which warns that it publishes the key. **Standing constraint:** the key must not reach a published artifact; the Phase-4 fresh-root export is the route that satisfies this, and the gate enforces it in the meantime. **But the "in no tracked file" claim was false when written, and is only true as of `2026-08-18`:** the runbook documenting the exposure quoted the key IN FULL, in the very table cell asserting no tracked file held it. Redacted. Worse, `make secret-scan` passed on that tree the whole time — the key is a bare UUID and gitleaks' default ruleset has no rule matching one, verified empirically (a file containing `pooltool_api_key=<uuid>` yields **zero** default-ruleset findings). The gate certifying "tracked tree clean" was blind to precisely the secret this repository is on record as leaking. Closed by `.gitleaks.toml`, matching the shape in credential context rather than the value — so it also catches the *successor* key, which is the half that outlives rotation. |
| **S-3** stale gitleaks rows | **CLOSED**, as a direct consequence of S-4. The 6 rows that pointed at `vyfi-lp-summary.json` inside the capture directories went dead the moment those directories were removed, and were pruned from `.gitleaksignore` and `.gitleaksignore.sha256` in the same commit — 13 rows down to 7. The 7 that remain all point at live findings in bean's own sources (`LeiosVotingKey`, two genesis fixtures, the σ-158 research note, and the reviewed synthetic UUID in `NodeConfigTest`). Nothing here needs manual tracking in future: `--write-digests` refuses to record a digest for a row with no current finding, and verify mode reports such a row as prunable. |
| **S-4** raw third-party API captures | **CLOSED** (owner decision, 2026-08-18: "All of these are kalxas related, and should be in the kalxas repo, not in the cardano-bean repo"). Removed **114** files — exactly the count this catalogue recorded — across 13 directories: 7 × `source-authority-recheck-*` (Spectrum/Splash/VyFi response bodies, raw headers, digests), 6 × `public-mempool-recheck-*`, and `local-verification-only-*` (a WingRiders backfill log). The tracked tree the scanner walks fell from 37.4 MB to 32.9 MB, matching the 4.4 MB this row attributed to them. **Deliberately kept:** `2026-07-17-landing-rate-rca` — the `pp-`/`pv-` prefixes are preprod/preview forge winners, tip gaps and orphan tracking, i.e. bean's own measurements, not a third-party capture. No `vyfi`/`splash`/`spectrum`/`wingriders` artifact remains tracked anywhere. They are still in git history, so the kalxas repo can take them from there; only HEAD is cleared. |
| `MithrilSignerLoop.stopAndJoin`, `SnapshotUtxoLsm` map-header byte-exactness, `EbTxStore` retention wiring | **All three CLOSED** — this row's "the first two remain" is stale. `stopAndJoin` bounds the wait, interrupts the tick, and returns whether the thread actually exited (leaving the field set on timeout so `start()` cannot spawn a second signer alongside a live tick). `encodeUtxoMap` now switches to an indefinite map header above the 23-entry threshold **and** sorts by `Ord TxIn` — the key order is as load-bearing as the container form, because cardano-ledger's UTxO is a `Data.Map`, so iterating the caller's `LinkedHashMap` diverged on any reply with more than one entry even when every key and value was right. |

### The 2026-08-18 adversarial review's ten Highs

A parallel full-codebase adversarial review (`2026-08-18-full-codebase-adversarial-review.md`) landed
after this catalogue and found ten further High findings, including two this catalogue got wrong:
`A-MED-26` was committed unwired, and a defect class this sweep had not looked for at all — three
pre-authentication DoS surfaces. **Nine of the ten are now closed**, each with tests proven red
first; the tenth is the PoolTool key (`S-2` above), which is owner-gated. That report carries the
per-finding remediation table and the reasons for the one finding (`-04`) deliberately fixed only in
part, because the rest would mean guessing a ledger rule and a wrong rejection on the follow path is
a chain split.

## Two changes that need a coordinated edit in another repository

1. **Metrics now bind loopback by default.** `bean-pool.nix` must add `--metrics-bind <vSwitch addr>`
   in the same deploy or the mainnet Prometheus target goes down silently.
2. **The tip-sink SPI provider id and option keys changed.** The out-of-tree provider must match, or
   reporting disables itself — loudly, on stderr, which is why no compatibility shim was added.

---

# Part A — Defects to fix before publication

Method: 13 subsystem reviewers over the node family; every High/Blocker claim below marked **[V]**
was re-verified by me against source (quoted lines), **[A]** is agent-verified only and flagged for a
confirming read before the fix. Severity: **Blocker** = corrupts chain state / loses blocks / exposes
a secret; **High** = reachable correctness/liveness/consensus defect; **Medium** = needs unusual
conditions; **Low** = hygiene.

**Coverage.** All 13 subsystem reviews have now delivered; the three that died on the provider session
limit were resumed and completed (ledger-conway, node-app boot/config + localclient, plutus-uplc).
**Residual gaps, all narrower than a whole module:**

- **ledger-conway `src/test` vacuity sweep** — the sub-reviewer's report was lost with the session
  that died; re-run. Also unreviewed in that module: `Mempool` beyond the admission/validate path,
  `LedgerSnapshotCodec`/`Reader`, `HardForkApplyTxErrCodec`, `ScriptContextBuilder`,
  `LedgerIndexingProjection`, `RatifyLoop`/`GovernanceEnactment`.
- **node-app `p2p/` (9 files), `relay/`, `bench/`, `genesis/`** — delegated, never returned.

**The phase-2 DoS question deferred by the 2026-07-15 review is now closed** (see A.5): the cost model
came out clean on both the undercharge and overcharge axes, with each of the three plausible
DoS/split vectors traced to a concrete bound and quantified. A-MED-26 is a *decode-gate* gap the cost
model is currently masking, not a cost-model defect.

## A.1a New findings — BLOCKER

- **A-BLOCK-01 [V] — `sliceByteString` overflows its bounds check and crashes, rejecting a transaction
  the network accepts.** `plutus-uplc/Builtins.java:398-429` narrows both arbitrary-precision index
  arguments with truncating `BigInteger.longValue()` (`:404-405`), then bounds-checks with
  `if (start + count > bs.length)` (`:422`) — **signed overflow**. For
  `sliceByteString 1 9223372036854775807 <13-byte bs>`: `1 + (2^63−1)` wraps to `Long.MIN_VALUE`,
  which is not `> 13`, so `count` survives unclamped and `new byte[(int) count]` (`:426`) becomes
  `new byte[-1]` → `NegativeArraySizeException`. That is a `RuntimeException`, so
  `CekMachine:628-630` → `CekState.Error` → `Phase2Validator:197-218` marks the redeemer **failed**,
  while the reference evaluator (arbitrary-precision `Integer`) clamps to the tail and the script
  **succeeds**. Bean therefore computes `is_valid = false` for a transaction the network accepts —
  block rejection / chain split. A second divergence from the same root: `start = 2^64` truncates to
  `0`, so bean slices from offset 0 where the reference returns the empty bytestring.
  **Reachability: the cheapest of any finding in this review** — one three-argument builtin call with
  one large integer literal, no special context, from any Plutus script on mainnet. **No test covers
  it**: `BuiltinsTest:373-407` uses only `1/2`, `-1/2`, `1/100`, and conformance `sliceByteString-05`
  uses a value below 2^63 that short-circuits at the `start >= length` check.
  **This exact discipline already exists in the same module** — `BuiltinBitwise.java:95-102` compares
  the full `BigInteger` before narrowing, with a comment naming this bug class ("a silent
  accept↔reject flip on a live V3 chain"); `sliceByteString` was missed by that sweep, and it is the
  sole remaining narrowing site (`indexArray`, `dropList`, `indexByteString`, `integerToByteString`,
  `replicateByte` were all audited clean). **Fix:** compare `BigInteger`s before narrowing, per the
  `BuiltinBitwise` pattern; add the overflow and ≥2^64 cases as tests.

## A.1 New findings — High (consensus / liveness reachable)

Grouped by reachability. **Tier 1 = mainnet Praos/Plutus path** (highest priority). **Tier 2 =
network-follow / from-genesis sync** (bean's live producer depends on these). **Tier 3 =
Leios/Dijkstra/Musashi path** (flag- or testnet-gated today, but ships in the artifact).

### Tier 1 — mainnet consensus path

- **A-HIGH-01 [V] — ECDSA secp256k1 accepts a 65-byte key ⇒ phase-2 accept-set split.**
  `Secp256k1.java:111/169-177` (`ensureUncompressed` accepts both 33- and 65-byte keys) + caller
  `plutus-uplc/BuiltinCrypto.java:122-161` (never checks `publicKey.length`). Upstream Plutus pins the
  ECDSA verkey to **exactly 33 bytes** and raises a script **ERROR** on a malformed key; bean returns
  `True`. A Plutus script passing a valid 65-byte `0x04‖x‖y` key + matching low-S sig validates on
  bean but phase-2-fails on the network — attacker-controlled, reachable on mainnet (ECDSA enabled
  since Vasil). The Schnorr twin correctly enforces 32-byte x-only. **Fix:** reject `length != 33`
  before delegating; add positive/65-byte-negative tests.

- **A-HIGH-02 [V] — invalid UTF-8 in a text string is silently accepted (U+FFFD) ⇒ accept-what-the-
  network-rejects.** `cbor/CborReader.java:185,191` uses `new String(bytes, UTF_8)`, which substitutes
  replacement chars instead of failing; cborg (cardano-node) fails the whole decode on invalid UTF-8.
  Consensus-path consumers: `ledger-conway/ConwayTx.java:254` (tx-metadata text, whose 64-byte limit is
  then measured on the *replaced* string), `:833/:838` (pool relay DNS), `:891/:906` (pool metadata
  URL), `Governance.java:590` (anchor URL). Bean can admit/forge a tx the network rejects. **Fix:**
  decode with a strict `CharsetDecoder` (`REPORT`) and throw `CborException` on malformed input; add an
  invalid-UTF-8 reject test (none exists in `cbor/src/test`).

- **A-HIGH-12 [V] — every Conway credential decoder treats an unknown type tag as a *key* credential
  and ignores the array arity.** `ConwayTx.readCredentialValue:760-765` (`r.readArrayHeader();` return
  discarded; `new Credential(type == 1, hash)` ⇒ tags `2 … 2^64-1` all become key-hash), replicated at
  `DelegationCerts.java:173-178`, `StakeDelegationCerts.java:581-586`, `Governance.java:533-537`,
  `SnapshotGovStateLoader.java:307`, `SnapshotLoader.java:1296`. Upstream
  `Credential.hs:289-297` ends in `k -> Plain.invalidKey k` and `matchSize` enforces arity exactly, so
  cardano-node **fails the whole tx decode**. A stake_deregistration with credential `[2, <28B>]` is
  admitted by bean, routed into `requiredKeyWitnesses`, and re-diffused; a 3-element `[0, h, x]` leaves
  `x` to be eaten by the cert-level `skipItems` drain, silently mis-parsing the certificate stream.
  **Mainnet-reachable via ordinary stake certificates** — this is the same defect class the Dijkstra
  reviewer found (A-MED-15), and the coordinator's follow-up question confirmed Conway shares it. It is
  the one unguarded tag in a file whose every sibling discriminant (`readDRep`, voter/proposal types,
  `Role.of`, `Vote.of`) throws on an unknown value. **Fix all six sites together.**

- **A-HIGH-13 [V] — a treasury-withdrawal sum overflows and false-rejects a chain-valid block.**
  `Governance.decodeTreasuryWithdrawals:513,520` accumulates into a plain `long` (`total[0] += coin`,
  no `addExact`), and `CborReader.readUInt:96-104` has **no range check** — its own javadoc states
  values ≥ 2^63 "appear as negative longs" (contrast `readInt:119-121`, which throws). Two entries of
  `0x8000000000000000` wrap the total to exactly `0`; upstream's unbounded-`Integer` `Coin` sums to 2^64
  and accepts the proposal on chain. `requireGovernanceProposals` then throws `ZeroTreasuryWithdrawals`
  — and I verified it is called from **`applyBlockTransaction`** (private method at `:472`, call at
  `:536`), not merely mempool admission (`:1210`). So the block carrying the proposal is **rejected by
  bean and accepted by the network**: the live BP forks off. Attacker cost is one `govActionDeposit`. A
  single entry ≥ 2^63 also yields a negative `totalWithdrawal` and a negative coin in the Plutus V3
  `txInfoProposalProcedures` map. Note `requireValueConservation` was explicitly hardened against
  exactly this class (unsigned `BigInteger` `u64()` sums, with a regression); the governance path never
  got the same treatment. **Fix:** unsigned-`BigInteger` accumulation, and reject uint64 ≥ 2^63 at the
  coin decode boundary.

- **A-HIGH-16 [V] — the flat decoder accepts `Constr`/`Case` with no UPLC-version gate ⇒ bean accepts a
  script the node rejects.** `UplcFlatDecoder.java:244-262` handles tags 8/9 unconditionally, and
  `decodeProgram:75-76` reads the version then **never passes it** to term decoding
  (`decodeTermBody(FlatReader, boolean)` takes no version). A flat `(program 1.0.0 (constr 0))` is
  rejected by cardano-node at script deserialization; bean decodes it, charges the finite
  `cekConstrCost` leaf present in every deployed V3 vector, evaluates to a `ConstrApp`, and — since a
  validator succeeds iff it evaluates without error and the ledger never inspects the result value
  (`Phase2Validator:185-187`) — returns **valid**. Fail-open divergence. The rule is known and
  implemented on the *textual* path (`UplcParser.java:1228-1232`: "constr requires UPLC version >=
  1.1.0"), just absent from the on-chain path — and `decode` takes bytes only, with both
  `Phase2Validator` call sites (`:168`, `:270`) passing no language/version. **Fix:** thread the
  decoded version (and the script's Plutus language) into term decoding and reject 1.1.0-only terms.
- **A-HIGH-17 [A] — a legal `Word64` `Constr` tag is rejected ⇒ bean rejects a valid transaction.**
  `UplcFlatDecoder.java:245` decodes the tag via `readNaturalLong`, which throws above 63 bits
  (`:140-150`). Upstream's `Constr` tag is a `Word64`, so `(program 1.1.0 (constr 18446744073709551615))`
  evaluates fine upstream and dies at decode in bean → redeemer failed → tx invalid → chain split. The
  `U-7` comment justifying the 63-bit bound lists de Bruijn index / builtin index / version — all
  genuinely small — and the `Constr` tag inherited a bound one bit too narrow. `UplcAst.java:90` already
  models the tag as an unbounded `BigInteger`, so only the decoder's guard blocks it.

### Tier 2 — network-follow / sync path (bean is a live mainnet producer here)

- **A-HIGH-03 [V] — an inflated `block_number` header wins fork choice.** `HeaderValidator.java:229`
  reads and **discards** `block_number` (KES/VRF/leadership are validated, blockNo never is);
  `SelectView.java:59` copies `header.blockNo()` verbatim; `ChainOrder.java:72-73` compares blockNo
  **first** (longest-chain). The only succession check, `ChainExtension.isExtension:67`
  (`childBlockNo == parent.blockNo()+1`), runs solely when `requireExactBlockNo` is true, and
  `CandidateFragment.extend:180-181` passes the owner-gated `enforceExactChainExtensions` flag —
  **default OFF** (`EnforcementPosture.resolveExactChainExtensions:69-71`; legacy constructors pass
  `false` at `CandidateFragment.java:135`). Any pool with a single elected slot can forge a KES/VRF-
  valid header extending the honest tip but stamping `block_number = tip + 10^6`; it passes the
  verifier, wins `preferCandidate` clause 1, and bean adopts a 1-block fork it can never leave (honest
  blocks at `tip+1,tip+2,…` always lose clause 1). Low-stake adversary → bean follow wedge/split.
  **Fix:** validate `parent.blockNo+1` on the default path (flip the flag on, or enforce succession in
  `HeaderValidator`/candidate admission unconditionally).

- **A-HIGH-04 [A] — equal-height self-abandon is reverted at commit.**
  `MultiPeerFollower.stillPreferredAtCommit:4386-4389` re-evaluates the **strict** Praos order as the
  FOLLOW-5 commit guard — the exact predicate whose falseness routed the switch through the #171/#175
  equal-height abandon clause in the first place (`MultiPeerSelection.java:134-157`), so
  `ChainDbReorgExecutor.java:521-531` returns KEPT and bean never abandons its private equal-height
  fork. This is the forge-on-private-fork lock-in class (#114 100%-orphan strand) the feature exists to
  close. `reanchorStaleOwnForkTo` (Fix 1) was given a `()->true` bypass on purpose; the equal-height
  path was not. Regression tests assert only `bestPeer(...)` return, never driving the winner through
  `executeReport` — the commit veto is untested. Deployed under `--abandon-equal-height-fork`.

- **A-HIGH-05 [A] — single-peer RollBackward doesn't rewind the HeaderMonitor ⇒ wrong η.**
  `NodeFollower.java:730-761` rolls back ChainDb + ledger sink but never rewinds `HeaderMonitor` η/opcert
  state; `HeaderMonitor.java:384-386`'s `slot <= lastFoldedSlot` guard then skips folding the
  replacement fork's headers, so the evolving/candidate nonce keeps the rolled-off VRF contributions and
  the self-computed η(E+1) fed to the producer (`liveEpochNonce()`) is wrong — the #198 η-reorg-fold-
  corruption class, fixed for `PeerHeaderValidator` (undo log) but left open on the `--target` single-
  peer path that darwin-2 uses. Corroborated by project memory [[leios-ep17-eta-reorg-fold-corruption]].

- **A-HIGH-06 [A] — from-genesis sync wedges on a KeepAlive-only peer.**
  `sync/FromGenesisSync.java:749` → `BlockFetchClient.java:69-71`: all protocol receives are untimed
  (`MuxChannel` parks in `awaitUninterruptibly`), and the sync's own 20 s KeepAlive prober keeps bytes
  flowing so the 135 s socket timeout never fires — a peer that answers KeepAlive but stops serving
  BlockFetch/ChainSync holds its fetch slot forever; worker muxes aren't registered for shutdown close,
  so shutdown can hang too.

- **A-HIGH-07 [A] — from-genesis `ChainStore` is fail-open.** `sync/ChainStore.java:135` appends blocks
  **unconditionally** after logging `[CLINK]` chain-link and witness violations (class doc claims "a
  break is counted, never silently accepted" — it is accepted into the permanent resumable ImmutableDb);
  fetched blocks are never verified against the requested header points. One bad peer poisons the store;
  the next run resumes from the poisoned tip. The #200 fix was applied only to the residue path
  (`ResidueLedgerStore.applyAndStore:178-185` halts correctly).

- **A-HIGH-08 [A] — `TurboResidueCatchUp` folds past the settled boundary** (opt-in
  `BEAN_TURBO_RESIDUE=1`, default off). `sync/TurboResidueCatchUp.java:224`: on restart-resume the pass
  budget uses a this-run counter (0) while the header stream resumes at the ChainDb tip, so turbo folds
  `H−S` blocks into the reorgable volatile window and seeds follower validators with η derived from
  volatile headers. No restart-resume test exists.

- **A-HIGH-14 [V] — a failed `HeaderMonitor` construction is swallowed to `null` while the startup
  banner still claims enforcement, and the producer silently self-maintains η.**
  `FullNodeMain.java:586-588` catches `RuntimeException` into `System.err` and leaves
  `headerMonitor = null`; construction is additionally skipped entirely for any magic outside
  {1, 2, 764824073} (`if (systemStart.isPresent())` at `:565`). `EnforcementPosture.banner:102` computes
  `headerSingle = enforce ? "enforce (halts)" : "monitor"` **without ever consulting whether the monitor
  exists**. Consequences on a live single-`--target` producer, all silent: no Praos header validation on
  the follow path; the G3 tip-divergence forge gate skipped (`ProducerWiring:1275`); and
  `resolveFollowEpochNonce(null, …)` returns null so `BlockProducer:191` takes the self-maintained-η
  branch, folding only bean's own blocks — **every forged block then carries a wrong η and is
  rejected**, while the operator reads "enforce (halts)". Same overclaim shape for `blockValidator`
  (null unless three snapshot inputs are all present, `:514`, banner still prints "phase-1 : follow
  enforce"). This is the [[leadership-schedule-eta-fail-open-201]] failure mode reachable from a
  swallowed exception. **Fix:** fail closed when `enforceValidation` and the monitor cannot be built;
  make the banner report actual wiring.

- **A-HIGH-15 [V] — `--peers ""` silently stops the producer forging, forever.**
  `NodeConfig.java:495`: `case "--peers" -> peers = List.of(args[++i].split(","));` with no blank
  filtering. Java's `String.split` returns a one-element array containing the empty string for empty
  input, so `peers.isEmpty()` is **false**: the node takes the multi-peer path with one unconnectable
  peer `""`, passes `null` instead of `headerMonitor` to the producer (`:2721`), and installs
  `LiveEpochNonce` as the η source (`:2452`). No peer can ever be dialed, so no adoption publishes an η
  → `forEpoch()` returns null → `NO_ETA` → **nothing is ever forged**, with no error, on an invocation
  that would have forged normally on the single-peer path. Realistic trigger: `--peers "$PEERS"` in a
  supervisor script where the variable is unset. The adjacent `--pool-keys` (`:501`) filters
  `isBlank()`, so the need was understood and applied to one of four comma-list flags (`--relay`,
  `--relay-health` share the shape; `--relay-health ""` additionally arms a gate whose failure path
  calls `System.exit(1)`). **Fix:** blank-filter all comma-list flags; reject an all-blank `--peers`.

### Tier 3 — Leios / Dijkstra / Musashi path (gated today; ships in the artifact)

- **A-HIGH-09 [V] — `EbCertVerifier` counts duplicate signers ⇒ one member forges a quorum cert.**
  `EbCertVerifier.java:103-124` (and `verifyFa`): `signers = certificate.persistentVoters()` is a List;
  `reachesQuorum`/`signedStake` sum stake **per element** with no distinctness check, `allMembers` only
  bounds-checks, and duplicate keys are aggregated into the BLS check. A member with stake `s < τ·total`
  lists its own id `k` times with `aggregated_vote_sig = k·σ₁`; `e(k·σ₁,g2)=e(H(m),k·pk)` verifies.
  `LeiosCertificate.decode` imposes no uniqueness. **Latent:** the live Musashi path is the bitfield
  `LeiosVoteTally.verify` (immune — bitfields can't express duplicates); this is the **published
  CIP-0164 §5 verification API**. No duplicate-signer test exists. **Fix:** reject non-distinct signers.

- **A-HIGH-10 [A] — `DijkstraTx.decodeBody` has no duplicate-key detection** for the 5 Dijkstra body
  keys (14 guards, 23 sub_transactions, 24/25/26). `ledger-dijkstra/DijkstraTx.java:237-293` last-wins on
  a repeated key while every Conway-shared key rejects duplicates and upstream's sparse decoder rejects
  any duplicate. `{…,14:guardsA,14:guardsB}` drops guardsA's witness obligations; the txId still covers
  the original bytes → accept-what-the-network-rejects. Musashi-only.

- **A-HIGH-11 [A] — Dijkstra sub-transaction path skips the UTXO rule set.**
  `ledger-dijkstra/DijkstraLedgerValidator.java:379-439`: `validateWithSubTransactions` runs only
  `requireFeeAndSize` (parent) + `requireInputsAndWitnesses` (per level) + double-spend + aggregate
  conservation — **never** `applyTransaction`, so min-UTxO, maxValueSize, output/body network-id,
  collateral-limit, ex-units, and stateless-governance checks run for **no level, including the
  parent**. A parent tx with a sub-tx and one below-min-UTxO (or wrong-network) output is accepted;
  without the sub-tx key the same parent is rejected. Class javadoc claims those checks are enforced.
  Musashi-only.

## A.2 New findings — Medium

- **A-MED-01 [V→Med] — Mithril pinned trust-root is default-OFF even for a mainnet producer.**
  `EnforcementPosture.java:78-80` + `MithrilSnapshotVerification.java:198-216`: under
  `--enforce-validation`, STRICT snapshot verification authenticates only the *internal consistency* of
  on-disk trust artifacts, never their authenticity against the binary-bundled root (a self-consistent
  forged bundle passes). The in-code doc (73-77) says this is a **deliberate staged flip** "default-OFF
  until its public-network differential has zero false rejects" — consistent with the repo's
  monitor→enforce discipline; bean's own `SnapshotDownloader` is not the injection vector (it copies the
  bundled vkeys), so exposure is an external `fetch-snapshot`/writable `--db-dir`. **Actionable:** the
  pre-publication decision must ratify/flip this default for mainnet producers, **and** fix the
  misleading success log at `MithrilSnapshotVerification.java:195` ("✓ verified to the pinned genesis
  vkey", printed even when nothing was pinned).
- **A-MED-02 [V] — `make policy-check` fails open on a missing file.** `Makefile:37-40`:
  `@! grep -R -E '<forbidden>' … gradle.properties …` — a missing/unreadable listed file makes grep exit
  2, `!` flips it to 0 = PASS, masking a real forbidden-token match in the *other* listed files.
  `gradle.properties` (line 38) has **no** `@test -f` guard (lines 28-34 guard the other six). Same
  fail-open class as the known -24 `test-report` bug, in the **primary publication authority gate** that
  prints `READY_ZW3RK_NODE_ONLY`. **Fix:** guard `gradle.properties`; replace `! grep` with an explicit
  match-count assertion.
- **A-MED-03 [V] — ADR-0008 native-access gate is enforced by nothing.**
  `scripts/check-native-access.sh` (claims "mechanically enforced, not just documented") is invoked by no
  Makefile target, CI step, or Gradle file (verified: CI runs only `make policy-check` + a tautological
  sentinel). Native-access creep in `buildSrc`/any module would pass undetected. **Fix:** wire into
  `policy-check` + add a `scripts/test` fixture. (Reported as High by the reviewer; downgraded to Medium
  as an enforcement gap with no active exploit.)
- **A-MED-04 [A] — `PeerHeaderValidator.rollbackTo` under-rewinds past the retained undo log.**
  `PeerHeaderValidator.java:633-650`: a rollback deeper than `maxHistory=2160` exhausts `steps` and stops
  with η state above the rollback point intact, while `lastFoldedSlot` is rewound so re-delivered headers
  re-fold onto corrupt state — reachable because the #184 anchor-hold retains up to `64×k=138,240`
  uncommitted headers, and the #110 deep-rollback ban requires a *stored* target. → deterministic VRF
  false-rejects → bans / #77 fail-open noise.
- **A-MED-05 [A] — #184 anchor-hold retention ceiling is an OOM path.** `CandidateFragment.java:86,
  157-160`: `CATCHUP_RETENTION_MULTIPLIER=64` ⇒ up to 138,240 headers/peer (~140 MB at ~1 KB raw bytes
  each); ~20 hot peers during a stuck-adopt catch-up ≈ multi-GB against the deployed `-Xmx3g`. The "hard
  ceiling" is above the heap.
- **A-MED-06 [A] — follow stall watchdogs fire on the first busy tick after a quiet gap.**
  `FollowStallWatchdog.java:63-74`: only a `tipVersion` change resets `lastProgressMillis`, so #28
  delivery-drought and #177 peer-ahead reuses fire immediately when their gate first turns true after any
  ordinary long inter-block gap — contradicting the documented "must hold continuously past the window"
  semantics. #177's variant tears down all diffusion duplexes (`forceReconnectAll`) on 8 s of lag.
  `LivenessWatchdog` implements the correct gate-reset; the reused machine doesn't.
- **A-MED-07 [A] — single-peer 12 s stall watchdog races the un-byte-bounded 32-block fetch.**
  `NodeFollower.java:136,359-381,912-960`: on a slow link where 32 heavy Leios blocks take >12 s, the
  peer-ahead-armed watchdog force-closes the mux mid-fetch every connection → zero progress forever until
  the operator overrides `-Dcardano.bean.follow.stall.millis`. Multi-peer path is byte-capped; this one
  isn't.
- **A-MED-08 [A] — `MultiEraStakingReplay` drops phase-2-invalid-tx collateral from σ.**
  `replay/MultiEraStakingReplay.java:157` skips `is_valid=false` txs entirely, dropping collateral
  consumption and collateral-return from the from-genesis stake fold — the #159 class the live
  `LedgerStateTracker` fixed. mark/set/go snapshots diverge from live-follow on any such chain.
- **A-MED-09 — `GenesisStakingReplay` applies pre-Conway pparam updates at the wrong epoch
  boundary. REAL, and CLOSED in `237328a37`; source-confirmed 2026-08-18, no longer `[A]`.** The root
  cause was a misnamed record component: the pre-Conway `update = [proposals, epoch]` field is the
  epoch the proposal **votes in**, not the epoch it takes effect in, but bean read it as a target
  epoch and keyed its pending map by it. Because `applyBlock` runs `advanceEpochTo` (which drains)
  *before* `foldPreConwayUpdates` (which records), a main-window proposal landed under an
  already-drained key and was **never applied at all**; a late-window proposal (field = `e+1`) applied
  **one epoch early**. `ChainDerivedCostModels` shared the misreading, so a cost-model PPU went live
  *mid-epoch* and the rest of the proposing epoch was phase-2-evaluated under a model the chain had
  not yet enacted.
  **Upstream rule**, at the pinned `LeiosSpecPin.LEDGER_COMMIT` = `9edd1c664054803348e5f9edfa13529e4e844284`:
  `Ppup.hs:177-199` (`ppupTransitionNonEmpty`) splits on `getTheSlotOfNoReturn` (`Slot.hs:106-113`,
  `pointOfNoReturn = firstSlotNextEpoch *- Duration (2 * stabilityWindow)`) and admits exactly two
  windows — `slot < tooLate` requires `curEpochNo == targetEpochNo` and files the proposal in
  `sgsCurProposals`; otherwise it requires `succ curEpochNo == targetEpochNo` and files it in
  `sgsFutureProposals`. `Upec.hs:84` then adopts `nextEpochPParams` at the boundary while
  `Newpp.hs:100-106` (`updatePpup`) promotes `sgsFutureProposals` into `sgsCurProposals`. Both windows therefore land at **`voteEpoch + 1`** —
  they differ only in how long the proposal waits, which is why no `stabilityWindow` plumbing and no
  window discrimination are needed on the replay side. Note upstream does **not** discard a
  late-window proposal, so "record only when the field equals the current epoch" would have been a
  second bug.
  **Fix**: key both folds by `voteEpoch + 1` and drain a `NavigableMap` oldest-first at-or-before the
  boundary, so a bounded map cannot strand a proposal. Adoption stays *after* the snapshot rotation,
  matching upstream (SNAP runs on the pre-adoption `pp`; only then does UPEC install `pp'`).
  **Evidence**: `Regression_amed09_preconway_ppu_adoption_boundary` (3 tests) over a real on-chain
  fixture — a Preview Alonzo block at slot 86600 (epoch 1) carrying all seven Preview genesis
  delegates proposing an identical update with epoch field `1`, which is itself on-chain confirmation
  that the field is the vote epoch. Observables are real served values. With the pre-fix keying
  restored, all three fail: main window `expected: <90112> but was: <65536>` (never applied), late
  window `expected: <65536> but was: <90112>` (an epoch early), cost model `expected: <true> but was:
  <false>` (enacted mid-epoch). Green after: node-app 2246 tests, 0 failures, forced re-execution.
  **Residue, deliberately not fixed** — a *different* defect that happens to sit on the same code:
  `Phase2CostModelTracker.fromGenesis:147` passes `bootstrapEpoch = -1`, and
  `GenesisStakingReplay:523` sets `firstRatifyEpoch = bootstrapEpoch + 1`, so the fold's gate
  (`:207`, `epochs.epochOf(slot) < firstRatifyEpoch`) becomes `epoch < 0` and `foldPreConwayUpdates`
  is unreachable on that path — the scalar half of the seed stays at genesis values there. It is
  confined to the phase-2 soak (the real driver passes a snapshot epoch, so the fix does land on the
  σ-bearing path), and cost models on that path come from `ChainDerivedCostModels`' own now-correct
  fold plus the Conway gov tracker, not from these scalars. Not fixed here because the gate is a
  decode-cost optimisation whose correct predicate is "pre-Conway", which `GenesisStakingReplay`
  cannot currently see — changing it is a behaviour change on a σ-adjacent path and needs its own
  finding, not a drive-by.
- **A-MED-10 [A] — several from-genesis-sync concurrency/robustness gaps:** `FromGenesisSync`
  `threads` ArrayList mutated concurrently (`:188`, CME after multi-hour sync); check-then-act per-peer
  conn cap (`:869`); deterministic header-decode failure retried at the same point forever with no log
  (`:264`, the leios-w32 header class); hedge threshold 24 unreachable under the 13/19 in-flight
  semaphore (`:100`, inert straggler mitigation).
- **A-MED-11 [A] — Byron OBFT verifies the in-block delegation cert, not ledger delegation state.**
  `ledger-byron/ByronObft.java:138-154,177-186`: never tracks the delegation map, never checks
  `delegationEpoch` vs block epoch, and signs under the embedded cert's issuer instead of the header
  genesis-key field — so a re-delegated genesis key's old (still crypto-valid) blocks verify forever, and
  header/cert issuer mismatch is mis-attributed. Affects hostile alternate-history serving during
  from-genesis sync.
- **A-MED-12 [A] — Byron `ByronUtxoReplay` claims value conservation it never enforces.**
  `ledger-byron/ByronUtxoReplay.java:96-120`: a value-creating tx is applied silently and the negative
  surplus is folded into `totalFees` (which can go negative / wrap on ≥2^63 coins). Class doc claims
  conservation is enforced.
- **A-MED-13 [A] — `LeiosSortition` denominator is `2^127` typo'd to `125`.** *(CORRECTION, `19acbd5fb`:
  the claim "No test pins the numeric value" was **wrong** — `LeiosSortitionTest.
  denominatorReplicatesTheUpstreamXorLiteral` already existed. It was kept untouched and strengthened
  with an explicit `!= 2^127` assertion plus the lockstep rationale, and the expression rewritten to
  the literal `125` with the upstream XOR form quoted, so a well-meant "repair" now fails loudly.)*
  `consensus/LeiosSortition.java:54`: `BigInteger.valueOf(2 ^ 127)` is Java XOR = 125 (intentionally
  mirroring an upstream Rust typo, documented "PIN-AT-BUILD"). Non-persistent voter eligibility is
  quantized to 125 buckets; if upstream fixes the typo, bean's sortition silently diverges. No test pins
  the numeric value. FA/non-persistent path is test-only today.
- **A-MED-14 [A] — `LeiosHeaderFormatDetector` never resets on reorg.**
  `consensus/LeiosHeaderFormatDetector.java:89-95`: `observe` is forward-only with no rollback hook, so K
  adopted-then-reorged 12-field headers latch `shouldForgeV2()` true and the producer forges born-orphan
  v2 headers a 10-field canonical chain rejects until the window scrolls clear.
- **A-MED-15 [A] — Dijkstra credential decode ignores arity and type tag.**
  `ledger-dijkstra/DijkstraGuards.java:103-107` (+ `AccountBalanceIntervals`, `RequiredTopLevelGuards`):
  `readArrayHeader()` return discarded, and any `type != 1` is treated as a key-hash credential though
  the CDDL admits only `[0,keyhash]/[1,script_hash]`. `[2,hash]` → accepted as key-hash; `[0,hash,junk]`
  → desync. Musashi-only. (Same `type==1` pattern exists in ledger-conway — out of the reviewed scope,
  worth a look when that module is re-run.)
- **A-MED-17 [A] — two live-fold accounting omissions in `LedgerState`, each with a correct twin in the
  same module.** (a) `applyTransaction:758-800` never moves a transaction's `treasury_donation`
  (tx_body key 22) into the treasury pot, though `ConwayTx` decodes it and `requireValueConservation`
  charges it — so the live follow's treasury drifts permanently low by Σ donations, while
  `api/LedgerAccountingProvider.java:689` does it correctly (`pendingTreasuryDonation`). (b)
  `applyInvalidTransactionCollateral:813-828` never accrues collected collateral into the fees pot, so
  the epoch reward pot is under-funded by the collateral of every phase-2-failed tx and **every pool is
  under-paid**; `LedgerAccountingProvider.java:729-731` gets it right (`accrueFees(collateralFee)`).
  Two in-repo paths, one correct each time ⇒ wiring omissions, not design choices.
- **A-MED-18 [A] — a duplicate key in the `withdrawals` map is summed instead of rejected.**
  `ConwayTx.sumWithdrawals:918-940` has no `seen` set (contrast `decodeInputs`, which does), so
  `{A: 10, A: 10}` yields two `Withdrawal` entries and a conserved total of 20. Upstream's `Withdrawals`
  newtype derives `DecCBOR` from `Map`, and `decodeMap` selects `decodeMapEnforceNoDuplicates` at
  decoder version ≥ 9 (Conway is 9) — so cardano-node **drops the tx at decode**. Bean admits and
  diffuses it. `ConwayCbor.forEachMapEntryNoDuplicateKeys`'s javadoc explicitly scopes itself away from
  value maps "where the node's decoder is not SparseKeyed"; that rationale is **wrong for withdrawals**.
- **A-MED-19 [V] — the metrics server binds all interfaces while telling the operator it is on
  localhost.** `perf/MetricsServer.java:45` uses `HttpServer.create(new InetSocketAddress(port), 0)` —
  the wildcard-address constructor — so `--metrics-port 9100` exposes the producer's tip/adoption/
  propagation telemetry unauthenticated on every network the host is on, while `FullNodeMain:1006`
  prints `📈 live metrics on http://localhost:%d/metrics`, inviting the operator to skip a firewall
  rule. **Fix:** bind `InetAddress.getLoopbackAddress()` (or make the bind address explicit and say so).
- **A-MED-20 [A] — `parseIntEnv` swallows `NumberFormatException` and silently degrades the node.**
  `NodeConfig.java:617-626` returns the default with no log or throw, while the identical CLI flag uses
  a throwing `Integer.parseInt` (`:489`). `BEAN_METRICS_PORT` malformed (`"9100/tcp"`, an unexpanded
  `${PORT}`) ⇒ `0` ⇒ `LiveMetrics`/`MetricsServer`/summary loop are never constructed and **no line says
  so** (the confirmation printf is inside the `if`) — a Prometheus scraper silently sees a down target
  on a live BP. Same silence for pipeline depth, ledger-peer floor, churn interval, forge-slots-behind.
  The file's own `AdmissionMode.parse` javadoc states the opposite policy ("fails loudly rather than
  silently running the wrong policy"). Related: `NodeConfig` does no range validation, so `--listen 0`
  silently skips the inbound `RelayServer` and every forged block orphans (`:488`, Low).
- **A-MED-21 [A] — the N2C server accepts and admits transactions ~2000 lines before the settled
  replay completes.** `FullNodeMain:983` calls `localClient.start()`; `ParallelSettledReplay.rebuild`
  runs at `:3125` (historically ~28 min) and `seedMempoolReadiness` only at `:3157`. A tx submitted in
  that window is phase-1-validated against a pre-replay UTxO view, so an output already spent in the
  settled residue still resolves — the tx is admitted, N2N-diffused, and can be forged into a block
  every stock node rejects. The code states the invariant precisely at `:3153` and leaves the submission
  surface open across the interval in which it does not hold.
- **A-MED-22 [A] — shutdown hook has no exception isolation.** `FullNodeMain:1010-1053` runs five
  failure-capable steps unguarded; a transient `persistUpTo` throw (which the periodic path at `:926-929`
  explicitly guards and retries) kills the hook thread so `chainDb.close()`, `ebTxStore.close()` and
  `rawUtxo.close()` never run — unclean ImmutableDb close, unflushed last-k sidecar and #193 EB sidecar,
  staler resume next boot. Related Low: multiple unordered shutdown hooks (`:1479`, `Main:103`) let the
  Mithril signer read a closing `ImmutableDb`.
- **A-MED-23 [A] — `NodeToClientServer:128` deletes whatever sits at the socket path** with no
  socket-type check (`Files.deleteIfExists`), and the path is *derived* from `--db-dir` when `--socket`
  is absent (`FullNodeMain:367`) — so a crossed path variable silently destroys a settled chunk file.
- **A-MED-24 [A] — N2C staking queries read live mutating ledger state with no lock.**
  `SnapshotNodeQueryState` (tags 10/16/17/19/20/22/37), `ChainNodeQueryState`, `LedgerStakeQueries`
  read `LedgerState`/`StakeSnapshots` from per-connection virtual threads while the follow thread folds;
  `LedgerStateTracker.ledgerState():637` synchronizes only the *reference* fetch, and both classes
  document "not thread-safe" / "locking is the caller's responsibility". `query stake-snapshots` during
  a `rotate()` can return a torn mark/set/go triple as authoritative stake; `stake-distribution` can
  throw `ConcurrentModificationException` or report an inconsistent distribution; `stake-address-info`
  can report a registered credential as **unregistered** during a map resize. The governance path shows
  the correct pattern (synchronized getters over copy-on-write immutables).
- **A-MED-25 [A] — Leios/Dijkstra N2C edges:** `MempoolTxMonitor:34` hardcodes the Conway era index so
  `tx-exists` answers **false** for a held Dijkstra tx on magic-164; `LeiosDualLedgerState.certify:152-167`
  prunes losing EB forks but never removes them from `ebForkByHash`, so `hasEb()` lies (misleading
  `unknown parent fork` failure) and the map grows unbounded for the process lifetime.
- **A-MED-26 [A] — no per-language builtin-availability gate; a cost-vector length accident is the only
  thing preventing a wrong verdict.** `UplcFlatDecoder.decodeBuiltinIndex:452-462` accepts any canonical
  tag `0..100` regardless of the script's Plutus language version, so a **V1** script referencing tag 51
  (`serialiseData`, V2+) or 54 (`bls12_381_G1_add`) is rejected by cardano-node at deserialization but
  decoded and evaluated by bean. The verdicts coincide *today* only because bean's V1 param order carries
  332 names while mainnet deploys a shorter V1 vector, so those leaves are `MAX_BOUND`-padded silently
  (`CostModelFromFlat.java:366-373`), the cost saturates, and `BudgetExhausted` fails the redeemer. If a
  deployed V1/V2 vector ever supplies those positions with finite values, bean returns **valid** where the
  node rejects. Nothing validates vector length or asserts which leaves were padded, and no test uses a
  short vector. (Measured: for a 166-length V1 vector the padded tail begins exactly at the V2+ builtins.)

  **CORRECTION and status (2026-08-17, coordinator, verified against source):** the *cost-vector
  length* half of this finding is **not a defect** — do not "fix" it. `CostModelFromFlat` pairs to the
  shorter of names/values deliberately, matching upstream `tagWithParamNames = zip paramNames
  ledgerParams`: Haskell `zip` truncates, so ignoring a surplus IS upstream behaviour, and the
  `maxBound` pad for a short (prefix) vector is upstream behaviour too. Both are already documented in
  the class javadoc and the `param-order/plutus-V*.txt` headers, and both are already pinned by
  existing tests (`surplusValuesBeyondTheNameListAreIgnored`,
  `shortVectorFillsTheTailWithMaxBoundWithoutCrashing`). Rejecting either would have introduced a
  fail-closed divergence — bean refusing a legitimately-deployed vector.

  The **actionable core is only the per-language availability gate**, and it remains **OPEN** because
  it needs two things this repo does not currently have: (a) the language threaded into
  `UplcFlatDecoder.decode(byte[])`, which is a cross-module API change reaching the `Phase2Validator`
  call sites in ledger-conway; and (b) an *authoritative* per-language builtin availability table.
  Bean's own cost-model param order cannot serve as that oracle — it over-includes (the V1 order
  carries `serialiseData`, a V2+ builtin), which is precisely why the masking exists. **Do not guess
  the table:** an over-tight table rejects valid scripts, which is a worse divergence than the
  currently-masked over-acceptance. Next step is to source the availability data from the pinned
  upstream `Default/Builtins.hs` `builtinsAvailableIn`/version guards, then gate at decode.
- **A-MED-16 [A] — replay/diagnostic Mediums:** `MultiEraReplay.java:487` silently absorbs unresolved
  segwit-era inputs with no `danglingInputs++` (the σ-7 detection channel reports 0 while the UTxO
  diverges); `OverlayLeadership.java:110` epoch-first-slot wrong on Byron-prefixed nets (mainnet offset
  172,800; Preview-only tested); `Phase2GenesisSoak.java:769` carried UTxO applies nothing for invalid
  txs; `MempoolContentionMain.java:66-115` prints bogus zero-latency rows before its exhaustion check
  throws; `node-diagnostics` "supported API" gate can't constrain real consumers (public `internal.*`
  classes ship in the jar).

  > **CORRECTION (2026-08-17, established while fixing, commit `e5e19b80a`).** The "make the
  > `internal.*` classes package-private" remedy is **not achievable as stated**: all nine have a
  > genuine cross-module (`node-app`) or same-module cross-package caller, and Java has no
  > module-internal visibility tier without JPMS, so hiding them breaks the build. What was done is
  > the achievable subset (13 `REF_*` constants, 8 of 10 cost-vector fields and 3 of 4 accessors in
  > `AuthoritativeCostModels`; two dead-public constants in `EpochCostModelTable`).
  > **The architectural finding therefore stands OPEN:** the gate still cannot stop a real downstream
  > consumer from importing internal wiring types. Closing it needs either a JPMS `module-info.java`
  > for `node-diagnostics`, or moving the genuinely-shared types into a published API package and the
  > rest behind a boundary the gate can enforce — a design decision, not a visibility edit.
  >
  > Also corrected: the suggested predicate-4 case ("a settled tip beyond the checkpoint's successor
  > with a store gap") is **structurally unreachable** through a real `ChainDb`, because
  > `ImmutableDb.append` hard-rejects a non-contiguous append. The added test pins the reachable
  > failure mode instead — a settled store that has not yet reached the claimed point.

## A.3 New findings — Low (selected; full list in the per-module review outputs)

Crypto: `SodiumEd25519.verify` catches `Throwable→false` (OOM on a valid witness → "invalid"; consider
`Med`); `SodiumEd25519/Blake2b/Bip32` never call `sodium_init()`; `Bip32Ed25519`/`blstKeygen` free secret
buffers unwiped (LOWLVL-10); `LeadershipScheduleProbe` variable-time `Arrays.equals` on the VRF secret;
`BlsVote.verifyLeiosPop(pk,null)` NPEs against its "never throws" contract; `genCertFa` unenforced
non-empty lists. Storage: `ChainDb.next(null)` can skip block 0 on first settle; `ImmutableDb.writeIndex`
no fsync; `EbTxStore` unbounded (no retention); `RollbackUtxoStoreSupport` ThreadLocal open/close leak;
`Segment`/`ImmutableDb` writable opens follow symlinks. Consensus: `ForgeLoop.kesStatus` unchecked
long→int narrowing (telemetry only); `LeiosVotingLoop`/`LeiosBlsStake` dedup/indefinite-array edges.

> **CORRECTION (`19acbd5fb`) — `LeiosBlsStake.fromRegistration` must NOT be tightened.** Accepting an
> indefinite-length array for the on-chain `leios_key` is **correct**, not lenient: upstream decodes
> records through `decodeRecordNamed` → `decodeListLenOrIndef`
> (`cardano-ledger-binary/.../Decoding/Decoder.hs:579-587`), which accepts an indefinite array
> terminated by a break, and bean's own registration decoder
> (`ledger-conway PoolParameters.requireWellFormedLeiosKey`) accepts it too, storing the verbatim
> bytes this bridge later reads. Tightening only the consensus copy would admit the registration into
> the ledger and then throw at committee-build time — strictly worse than today. A characterization
> guardrail (`LeiosSeatCommitteeTest.anIndefiniteLengthLeiosKeyIsAcceptedLikeTheDefiniteForm`) now
> prevents the two decoders being tightened out of lockstep silently.
Network: `LeiosCertificate` pre-size allocation bomb (no live caller); Leios responders wired fatal on
the shared bearer.

> **CORRECTION (2026-08-17, established while fixing, commit `bd7dfa795`).** Two claims above need
> amending. (1) The `N2nResponders` half of the fatal-responder finding was **wrong**: that file never
> used `startResponder` — its Leios responders run on bare `Thread.ofVirtual()` and nothing closed the
> mux, so they were already non-fatal. Its real defect was different: an unchecked throw dying on a
> virtual thread with **no peer attribution**. `RelayServer` did have the reported fatal wiring. (2)
> `LeiosCertificate` is **not** dead code — `decode` has no `src/main` caller, but the class is live
> (`EbCertifier`/`FaEbCertifier`/`ForgeLoop`/`EbCertVerifier` build and consume it) and it is the
> CIP-0164 Appendix B codec the wire freeze will use, so it was bounded rather than deleted.
> Additionally flagged at fix time, unfixed and NOT verified as defects: `PeerSharing.decodePeerList`
> and `DijkstraNonSegregatedBody.readTransactions` loop over uncapped declared counts too, both
> practically bounded (a 5,760-byte ingress cap and already-received body bytes respectively).

Byron/CBOR: `ByronTx` era-tag/6.24-tag/index-width leniency; `StrictCborReader.
readUInt16Exact` doc still invites the SPEC-UNSOUND uint16 TxIn-index check (no caller today);
`ByronAddress` no trailing-byte check. Forge: `MithrilSignerKeyCustody` KES window bounds vs structural 64
not genesis 62 (liveness only). Follow: empty-suffix "SWITCHED" counted as a real delivery; WP11 heal
gap-skips past `MAX_HEAL_BLOCKS` with a success log; RollBackward-to-ORIGIN silently ignored; non-watchdog
wall-clock policy sites. Build: `ci.yml` tautological boundary sentinel; orphaned governance scripts;
dangling `.git/hooks` symlinks; gitleaks never run in CI. Conway: `readUnitIntervalAsDouble:802-810`
converts pool `margin` through IEEE-754 and maps a zero denominator to `0.0` (most operator-favourable)
instead of rejecting — harmless today because the exact `Ratio` reader feeds the reward path, but the
lossy and exact readers sit in one file for one wire field; `Governance.readUnitInterval:545` and
`RatifyThresholds.readUnitInterval:140` disagree on tag-30 strictness, so only one can match the node.
N2C: `networkId` published non-volatile *after* the volatile ledger bind, so a boot-race
`query pool-params` can emit a testnet-flagged reward address (`0xE0` on mainnet) — free fix, reorder;
`UtxoCodec` and `OverlayCheckpoint` are dead code shadowing the live private duplicates in
`SnapshotUtxoLsm:1108-1176` (a fix to the visible file would change nothing); definite-length map header
breaks byte-exactness vs the stock node above 23 entries.

## A.4 Test-integrity findings

Recurring theme confirmed across modules: **regression tests that assert the wrong stage.** The
equal-height abandon tests (A-HIGH-04) assert only `bestPeer(...)` return, never driving the winner
through the commit veto that reverts it. The #28/#177 watchdog tests (A-MED-06) test `busy=false` in
isolation and never flip busy true (which would fire instantly). `EbCertVerifier`/`DijkstraTx` have **no
duplicate-key/signer test** (A-HIGH-09/-10). The serial-vs-parallel replay fold equivalence runs on a
zero-transaction 3-block fixture. `cbor/src/test` has **no invalid-UTF-8 case** (A-HIGH-02). These are
not vacuous-by-construction (the earlier `falsePositiveBudget…` class) but vacuous-by-coverage: the guard
exists, the test never reaches it. Each fix in Part A must add the missing case (TDD, per project rule).

Two more of the same shape: `StrictTxArityCheckHarnessIT:260-274` **builds the envelopes it then
asserts are accepted** — `reconstructEnvelope` hardcodes `writeArrayHeader(4)`, so every input is
arity-4 by construction, only the acceptance branch is reachable, and the test would pass unchanged if
the arity band were widened to anything containing 4; its "zero divergence over settled history" claim
rests on a 1092-byte one-block corpus. And no test covers any of A-HIGH-14/-15 or A-MED-20/-22
(`N2cWiringTest` has exactly one test).

## A.4a Recommended fix order

1. **A-BLOCK-01** (`sliceByteString`) — cheapest to trigger of anything here, no test coverage, and the
   fix pattern already exists three files away in `BuiltinBitwise`.
2. **A-HIGH-13** (treasury overflow) and **A-HIGH-12** (credential type tag) — both mainnet-reachable
   consensus divergences in ledger-conway; -13 forks the live producer, -12 spans six sites.
3. **A-HIGH-14 / A-HIGH-15** — silent producer-liveness failures on the box that is currently forging.
4. **A-HIGH-02** (invalid UTF-8) and **A-HIGH-16 / A-HIGH-17** (flat decoder version gate and `Word64`
   tag) — decode-boundary accept/reject splits; -02 and -16 are fail-open, -17 is fail-closed.
5. **A-HIGH-01** (ECDSA key length) — one-line guard plus tests.
6. **A-HIGH-03** (blockNo succession) — needs a posture decision, not just a patch: flip the flag or
   enforce unconditionally.
7. Everything else by tier, with the A.4b posture-string pass folded into whichever change touches
   each site.

Note that items 1–5 are all **decode/evaluate boundary** defects of one family: an arbitrary-precision
or unbounded wire value narrowed, truncated, or leniently accepted at a boundary where the reference
implementation is strict. A single focused sweep over every remaining narrowing and lenient-accept site
at the wire boundary would be a better investment than six independent patches.

## A.4b Cross-cutting pattern worth naming

Five separate findings share one shape: **a guard exists and is correct, but its default or its
wiring turns it off, while an operator-facing string still claims it is on.** A-HIGH-03 (blockNo
succession behind a default-OFF flag), A-HIGH-14 (null monitor, banner says "enforce"), A-MED-01
(Mithril pinned root default-OFF, log says "verified to the pinned vkey"), A-MED-03 (native-access gate
wired to nothing, header says "mechanically enforced"), A-MED-19 (wildcard bind, message says
localhost). Individually each is defensible as staged enforcement; collectively they mean **the
node's own startup output is not evidence of its posture**, which is exactly what an operator and a
publication reviewer will read it as. Recommend one pass that makes every posture string derive from
the actual wired object, plus an explicit decision record for each default-OFF gate.

## A.5 Cleared areas (examined, sound)

Chain-selection comparator (Praos clause order, restricted-VRF tiebreak — matches upstream bit-for-bit);
leader election / VRF threshold / `NonIntegral` / `FixedPoint`; **PraosNonces η evolution** (freeze test
identical to upstream); HeaderValidator KES/VRF/opcert chain (except the blockNo gap, A-HIGH-03);
**the σ-7 duplicate-outRef class is fixed and pinned** (`forEachLiveOutput` single-visits); LSM durability
protocol (3-file+dir fsync commit point, single-writer lock); undo-log below-frontier rollback;
resume-checkpoint fail-closed; ChainDb APPEND-THEN-REMOVE / deep-reanchor fence; all Mithril cert-chain /
STM / BLS verification (faithful to upstream, real tamper tests); snapshot download hardening (SSRF,
zip-bomb, path-traversal, symlink); mux framing/demux, ChainSync/BlockFetch/handshake/PROXY bounds; the
full BLS/VRF/KES/Ed25519/Schnorr crypto core (subgroup+infinity checks, rc checks, Sum6Kes forward-secure
zeroization, `LeiosVotingKey` gold-standard key I/O); `CborReader.skipValue` bomb-hardening and zero-copy
no-prealloc decode; the Dijkstra structural asymmetry and aggregate-conservation arithmetic; the build
system's cold-cut/artifact-ledger/exclusiveContent chain and the 30 distribution scripts' internals.
**The BlsVote demo-hack** (`FIXME: REMOVE THIS`) is confirmed **key-provenance-only** — the pairing check
itself is sound; demo-wire votes are forgeable because the secret is derived from the public pool id,
reachable only on the magic-164 demo wire, and the production CIP-0164 and registered-key PoP paths are
separate and unaffected.

**plutus-uplc — the phase-2 cost model is clean on both axes** (this closes the "phase-2 DoS"
territory deferred by the 2026-07-15 review). Quantified, not asserted: the cost-model reconstruction is
structurally exact (V1/V2 = 332 names ↔ 332 leaves, V3 = 350 ↔ 350, zero orphans either way, so no
chain-supplied coefficient is discarded and no leaf silently keeps a vendored default); the zero-cost
builtin fallback is unreachable (all five variant JSONs carry exactly 101 entries, and the
bean-name↔JSON-key map is a perfect bijection over all 101 canonical builtins); the
`ExMemory.memUsage(ProtoPair) → Long.MAX_VALUE` sentinel never reaches a size-dependent cost function
(every pair-consuming builtin is `constant_cost` on both axes in variant E); budget arithmetic saturates
rather than wrapping (`SatInt` bounds correct); and the superlinear-work-under-linear-charge vector in
`serialiseData`/`equalsData` was measured — work overtakes charge only above ~284,000 `Data` nodes
(~850 KB), while `maxTxSize` caps it at ~5,460, so at the reachable maximum the charge exceeds the real
work by ~50×. Also cleared: recursion is bounded by explicit depth caps on a fixed 128 MiB stack (not
`-Xss`), with `MAX_DATA_DEPTH` carried consistently by all four `Data` walkers; the flat decoder is
robust on truncated/hostile input (no spinning list loops, trailing bytes rejected, non-canonical
builtin tags rejected at decode); the declared-length allocation trap in the `Data` CBOR decoder is
closed *before* allocating; division/modulo sign-and-zero semantics match `mpz_fdiv_q`/`mpz_mod` on all
four builtins; `serialiseData` is canonical and deterministic; `BudgetExhausted` cannot be laundered
into a plain script error, and charge-before-execute ordering is in place; `Phase2Validator` catches
`Throwable`, so an evaluator crash fails only that redeemer. **The conformance harness genuinely runs
and asserts** — 999 cases × 3 files, all committed, with 724 numeric budgets asserted exactly on both
CPU and memory and the 275 non-numeric goldens asserted through the exception path; no fixture is
silently skipped. Crucially, the follow-up audit for **other** missing crypto length checks came back
**negative**: Ed25519, Schnorr, the six hashes, and the whole BLS surface (including `g1/g2Uncompress`
length validation before any native call, DST ≤ 255, CIP-133 scalar bounds) are all correctly guarded —
A-HIGH-01 is the lone instance.

From the ledger-conway review, the highest-stakes Conway machinery came back **sound and matched
against pinned upstream**: value/asset conservation (unsigned-`BigInteger`, so the 2^64 false-balance is
genuinely closed), the LED-10 in-tx pool-deposit dedup, Conway-strict `positive_coin`/`nonZeroInt64` and
policy/asset-name bounds, all wrong-length-hash rejections, `decodeInputs` duplicate handling and the
`decodeSet`/tag-258 strictness, redeemer last-wins dedup, `requireExUnits` ordered *before* phase-2 (so a
declared 2^63 budget cannot spin the CEK), the full Babbage collateral rule set part-for-part, exact
`Ratio` reward arithmetic with correct guard ordering and denominators, epoch-boundary SNAP-before-
POOLREAP ordering, the #156 POOLREAP delegation cleanup, `StakeSnapshots.distributionOf` (σ-7/WP12 —
denominator summed before the pool filter, matching `calculatePoolDistr'`), `IncrementalStake`'s
symmetric produce/consume (so the σ-7 duplicate-outRef class cannot recur here), the complete
`LedgerState` undo journal, LED-2 wire-order cert folding, the #204 withdrawal-drain rule (fails
closed), witness/script-needs collection, CIP-19 address handling, and the whole governance ratification
stack (vote tallies, thresholds, bootstrap phase, enactment). On the boot side: the N2C server's
hostile-local-peer robustness (protocol-id framing, connection semaphore, race-free handshake watchdog),
Mithril verification's layered fail-closed posture, the `--protocol-major` public-network refusal, and
the fail-fast paths for malformed retention/genesis/network specs.

## A.0 Prior findings: all 28 have staged fixes, none merged

Every `BEAN-ADR-20260817-*` finding from this morning's adversarial review has a fix or an
explicit disposition on one of seven branches. **None is on `master`.** The leios producer
(darwin-2) runs bundle `9816c8b1a`, which contains the defective range and none of the fixes;
`fix/adr-20260817-tx-ingest-bearer-collapse` additionally pins a candidate bundle `549411804`.

| Branch (ahead of master) | Findings addressed |
|---|---|
| `fix/adr-20260817-tx-ingest-bearer-collapse` (9) | 01, 02, 03, 04, 15, 16 |
| `fix/adr-20260817-genesis-snapshot` (3) | 05, 06, 18 |
| `fix/adr-20260817-watchdogs` (5) | 07, 08 (documented, latency deliberately not restored), 17, 20 |
| `fix/adr-20260817-metrics-evidence` (3) | 09, 22, 24 |
| `fix/adr-20260817-leios-bls-cbor` (7) | 10, 13, 14 (documented), 19, 23, 25, 26 |
| `fix/adr-20260817-ops-supervisor` (5) | 11, 12, 21, 27, 28 |
| `fix/leios-w32-epoch-schedule-from-genesis` (1) | 18-adjacent (follow-path epoch schedule from genesis) |

Action: merge order matters — the tx-ingest branch removes a defect that is **live on the leios
producer's block-egress path** (ADR-01/-02). These fix branches are themselves unreviewed; review
at merge time.

## A.1 New findings — Blocker / High (verified against source)

*(pending subsystem reports)*

## A.2 New findings — Medium

*(pending subsystem reports)*

## A.3 New findings — Low

*(pending subsystem reports)*

## A.4 Test-integrity findings

*(pending subsystem reports)*

## A.5 Cleared areas

*(pending subsystem reports)*

---

# Part B — Owner-reference log ("this repo should be ONLY the node")

All numbers measured at `c74b7131d` on 2026-08-17 unless marked "all refs". The migration plan
(`lode/plan/cardano-bean-publication-doc-migration.md`, untracked) already routes every class
below; this is the current, exact inventory.

## B.1 The two names you asked about, exhaustively

### `kalxas` — 916 tracked lines outside `lode/`, in 8 files

| Location | Count | What it is |
|---|---|---|
| `config/architecture/bean-supported-api.tsv` | 901 | consumer-owner rows naming `bean-index`, `com.kalxas.*` source paths |
| `config/architecture/network-provider-migration.tsv` | 14 | same shape |
| `network-protocols/.../api/NetworkProviderMigrationLedgerTest.java` | 3 | **live test asserting owner counts** — `Map.of("bitgongjakso", 4L, "kalxas", 14L)`; deleting the TSVs without rewriting this test breaks `check` |
| `buildSrc/.../OwnerDependencies.kt` | 2 | `KALXAS_ROOT = "kalxas-cardano-data"` |
| `config/architecture/zw3rk-node-runtime-forbidden-projects.txt` | 2 | denylist naming the removed projects |
| `scripts/check-local-node-distribution-closure.sh`, `scripts/generate-local-node-distribution-evidence.sh` | 2 | emit the proof string `ZW3RK_ONLY_EXCLUDES_ALL_BITGONGJAKSO_KALXAS_PROJECT_JARS_AND_SHADED_UTILITIES` into generated evidence |
| `scripts/test/local-node-distribution-test.sh` | 6 | asserts on those exact strings |

Plus **~150 `lode/` files** mention Kalxas products (bean-index, ClickHouse, sentry, KleioScan,
analytics) — 1,533 owner-term lines inside `lode/` total; per the plan these documents are split,
sanitized in place, or moved to the Kalxas repository.

### `bitgongjakso` — 468 tracked lines outside `lode/`, in 6 files

Same file set: `bean-supported-api.tsv` (457), `network-provider-migration.tsv` (4),
`NetworkProviderMigrationLedgerTest.java` (3), `OwnerDependencies.kt` (2 —
`BITGONGJAKSO_ROOT = "bitgongjakso-cardano-operations"`), the two distribution scripts (2).

**Fix shape for both:** replace the combined TSVs with a neutral provider-only public API
manifest + owner-side manifests kept outside this repo; rewrite
`NetworkProviderMigrationLedgerTest` in the same change; replace the forbidden-projects denylist
with a positive allowlist; restate the closure-proof string positively; drop the two constants
from `OwnerDependencies.kt`.

## B.2 Full owner-term inventory, tracked tree at HEAD (outside `lode/`, outside the two TSVs)

| Term | Lines | Highest-value sites |
|---|---|---|
| `musashi` | 187 | owner-named Leios network across javadocs, test names, config keys (incl. `FullNodeMain.java:155` prototype marker) |
| `sentry` | 98 | 3 classes: generic vocabulary (keep/reword), audit IDs `SENTRY-4/-9` + 2 regression test classes (rename, keep property), removed-module enumerations in `scripts/` (replace with allowlist). `FullNodeMain` emits a user-visible `[sentry]` log prefix |
| `BEAN[0-9]` | 49 | private pool labels with real pool-id prefixes (`BeanSigmaDriftReplayIT.java:74-78`, `LeadershipScheduleEmitterTest`, `ForgeSyncGate`, `MultiPeerFollower`, …) |
| `pooltool` | 47 | third-party product surface: `--pooltool-*` flags, `BEAN_POOLTOOL_*` envs, `pooltoolApiKey/NodeId/Platform` in `NodeConfig.java`; rename to the neutral tip-event-sink seam (`TipEventSinkV1` already exists) |
| `darwin-2` | 35 | host identity in javadocs/test names + `ops/darwin-2/` itself |
| `zw3rk` | 34 | ~20 javadoc provenance notes + `x.zw3rkpool.com` in `NodeConfig.java:333`, `StakeDelegationCertsTest`, `Regression_38_...`; `node:/home/zw3rk/bean-db/…` rsync paths in three `Regression_156_*` tests |
| `bean-index` | 29 | 22 javadocs in ledger-conway/consensus/network-protocols |
| `kleioscan` | 14 | owner explorer in comments/tests |
| `bean-wallet` | 11 | javadocs + publication-script denylists |
| `crimsonpool` | 4 | `crimsonpool.com` + real pool hash in `Regression_114`, `LeaderElectionTest:131` |
| `clickhouse` | 2 | `README.md:7`, `AGENTS.md:7` (the "what's absent" enumerations) |
| `fly.io` | 1 | `ProxyProtocolHeader.java:28` (+ 6PN topology javadocs in `RelayServer`, `RelayAuth`; 12 `6PN` lines) |
| `colmena` | 0 | clean |

Owner network identity in retained source (from the residue review, re-confirmed):
`149.248.207.219` (live relay) in `MultiPeerFollower.java:2247` + 4 test files;
machine-local `/Users/angerman/...` absolute paths — **50 lines in 36 tracked files**, including
8 integration tests hard-wired to a private snapshot directory and an agent-worktree name.

Path-gate violations at HEAD: **`ops/darwin-2/README.md` + `ops/darwin-2/leios-supervisor.sh`**
(the review branch adds 3 more files there). `README.md:35-42` still carries the stale
self-referential artifact tuple; `buildSrc/.../cardano-bean.local-publication.gradle.kts:63`
still bakes the personal `github.com/angerman` SCM coordinate into every published POM.

Documentation integrity at HEAD: 99 dangling relative links (54 targets, many leaking removed
product names); 69 stale `CLAUDE.md` citations from Java; 37 references to moved material
(`ops/darwin-2`, the two TSVs); 11 unresolved `FIXME/CLAUDE:` prototype markers.

## B.3 History ("…including all of its history!")

Measured today across **all refs** (5,997 commits, 11,377 distinct historical paths):

- **1,156 commit messages** contain owner terms (kalxas, sentry, darwin-2, zw3rk, deploy, …).
- **230 tags**, all operational: 102 `darwin2-ops-*` (host identity in the tag *name*),
  115 `deploy/*`; all annotated+signed — rewriting invalidates signatures.
- **~1,730 historical paths** belong to removed owner projects: `bean-index` (840),
  `relay-runtime` (146), `cloud` (128), `bean-wallet` (125), ten `sentry-*` modules (~260),
  `node-ops-*` (101), `presentation_expose` (43), `dex-pending` (23), `relay-app` (16),
  `tx-fuzzer` (15), `kalxas-*` (14), `bean-commons` (10), `ops` (9).
- Blob-level (measured 2026-08-13 by the migration plan, unchanged in kind): 6,020 history-only
  blobs at **retained** paths contain owner terms — a path-based `filter-repo` cannot clean this.
- Author/committer identity is clean: everything is `moritz@zw3rk.com` (plus synthetic
  `cut08@example.invalid` and 14 `moritz.angermann@gmail.com` entries; no `zw3rk.com`).

**Conclusion (re-confirmed, not new): no in-place rewrite can sanitize this history. The plan's
Phase 4 fresh-root construction is the only viable path, and these numbers are the evidence.**

## B.4 Secrets disposition

1. **PoolTool API key `e28ba300-…` (S3, ROTATE):** introduced `39665d1d1`, survived the split
   commit `ee45c36b1`, present in every tree from then until `c74b7131d` replaced it with a
   synthetic UUID at HEAD. It remains in thousands of historical trees (and is quoted in the
   committed residue review). Treat as exposed the moment any history leaves the restricted repo;
   rotation is cheap — do it regardless.
2. **`keys/` (live pool signing keys for BEAN1-10/JAVA0-9) was never committed** — verified
   against all 11,377 historical paths. But it is ignored **only** by `.git/info/exclude`
   (local-only); the committed `.gitignore` does not cover `keys/`, `wallet/`, `devnet/`,
   `snapshots`, `reports/`, `.cache/`, `node-app/db`. **This is the highest-severity residue
   item (S-1): fix before any export or fresh-root step.**
3. Historical `.skey` files are only the synthetic `dev2bean` devnet fixtures (test-only pool
   keys); Mithril `.vkey` files are public verification keys. Both fine.
4. Stale gitleaks allowlist: 7 of 11 entries point into `lode/` material that is routed away
   (6 × `vyfi-lp-summary.json`, `sigma-undercount-158-rca.md`). The NodeConfigTest entry was
   correctly removed at HEAD. Remove the stale rows and rescan when the documents move.
5. ~~114 files / 4.4 MB of raw third-party API captures under `lode/reports/` (Splash/Spectrum/VyFi
   bodies + raw HTTP headers)~~ — **REMOVED 2026-08-18** (S-4). All 114 deleted from HEAD by owner
   decision: they are kalxas material and belong in the kalxas repository. Still in history, so kalxas
   can take them from there.
6. 21 untracked pre-cut module directories (~6,400 files of stale build output incl. owner-cut
   JARs) still sit on disk — not a Git risk (`**/build/` is committed-ignored), but delete before
   any tree export.

## B.5 Reproduction

```sh
# tracked-tree residue (non-lode)
git grep -nIiE 'kalxas|bean[- ]?wallet|bean[- ]?index|sentry|clickhouse|relay[- ]?swarm|relay-fly|darwin-?2|zw3rk|bitgongjakso|pool[- ]?tool|musashi|kleioscan|crimsonpool|BEAN[0-9]+|fly\.io' -- ':!lode' ':!ops'
# history: messages / tags / paths
git log --all --format='%H%x09%s' | grep -icE '<same pattern>|deploy|colmena'
git tag | grep -cE '^(darwin2-ops-|deploy/)'
git log --all --format= --name-only | sed '/^$/d' | sort -u | grep -iE '(^|/)(ops|bean-wallet|bean-index|bean-commons|relay-app|relay-runtime|sentry[a-z-]*|kalxas[a-z-]*|dex-pending|node-ops[a-z-]*|tx-fuzzer|presentation_expose|cloud)(/|$)'
# ignore-gap (S-1)
for p in keys wallet devnet reports snapshots .cache node-app/db; do printf '%-14s ' "$p"; git check-ignore -v "$p"; done
```
