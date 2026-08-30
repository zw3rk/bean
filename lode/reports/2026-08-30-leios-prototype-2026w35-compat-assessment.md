# prototype-2026w35 (2026-08-30) — what it changes, and what bean must do

**Scope:** compatibility assessment of cardano-bean (branch `work/leios-mempool-cpu`, HEAD
`b3ef51bd7`) against the Leios prototype release **prototype-2026w35** on magic-164 ("musashi").
**Method:** primary source is the release changelog plus the exact source the release pins,
read at those revisions — not the stale local checkouts.

## Revision ground truth

| What | Revision | How obtained |
|---|---|---|
| `ouroboros-leios` release commit | `e8594e1` ("Release prototype-2026w35", 2026-08-30) | fetched `origin/main` |
| pinned `ouroboros-consensus` (branch `leios-prototype`) | **`1820edf5e`** (w35) vs `0e39915c7` (w34) | `flake.lock` at each release commit; both fetched into the local checkout |
| pinned `cardano-node` (`leios-prototype`) | `6a540bd43` (w35) vs `3e1bec021` (w34) | `flake.lock`; range read via `gh api compare` |
| pinned `cardano-ledger` | `f3104f00` — **unchanged from w34**; identical to the local `cardano-ledger-leios` checkout | consensus `cabal.project` at both pins (no diff) |
| pinned `ouroboros-network` | `4b3ab7664` — **unchanged from w34** | same |

The local `ouroboros-consensus-leios` checkout (`6dc84b8`) and `ouroboros-leios` (`5592a6b`)
were stale; every claim below is against the pins above. The local `cardano-ledger-leios`
checkout happens to be exactly the pinned ledger.

---

## Part A — what actually changed

Changelog headline: *"Completes the Leios protocol pipeline with faster and more robust EB
diffusion, transactions validated before an EB is voted for, and a Leios database that no
longer stalls the node."*

Two framing statements govern everything else:

> **Requires a state wipe:** the LeiosDb schema changed with no migration, so an existing
> `leios.db` is not readable by this version. Delete your local state and re-sync from
> genesis, or sideload from the IOG relays.

> No serialization or wire-format change, so this is not a network respin — w34 peers stay
> interoperable and only the local database has to go.

The "no wire change" claim is **verified at source level**, not taken on faith: the consensus
`cabal.project` is byte-identical between the w34 and w35 pins (same `ouroboros-network`, same
`cardano-ledger`, same `typed-protocols`), and the demo-wire functions bean mirrors —
`hashLeiosEb`, `encodeLeiosEb`, `leiosEbBytesSize`, `hashLeiosTx`, `minCertificationGap = 10`
(`LeiosDemoTypes.hs`) — are identical at both pins.

Itemised (consensus range `0e39915c7..1820edf5e`, ~110 commits):

1. **EB transactions are validated before a vote is cast** — [consensus#2235], closes
   [leios#1016] ("Prototype: EB validation", now closed). New
   `validateEbClosure` (`ouroboros-consensus/src/ouroboros-consensus/LeiosVoting.hs`):
   before signing, the voter loads the closure from LeiosDb, resolves its input UTxO, ticks
   the announcing RB's ledger state to the EB's slot, and applies **every tx with full
   validation** (`applyTx … Intervene`); a TxCache hit downgrades to `reapplyTx`
   (state-dependent checks only). Any failure ⇒ `EbTxsInvalid`, **no vote**. `Intervene` is
   deliberate: the era's `applyTx` must NOT rewrite a tx's declared `isValid` flag — a
   mismatch fails closed, because (quoting the code) *"the apply path … runs with
   `ValidateNone` and branches on the declared flag"*.
2. **The apply path did NOT change.** `applyLeiosClosure`
   (`ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Leios.hs`)
   still folds a certified closure with `STS.ValidateNone` ("TODO: Ask ledger for an
   'applyTxNoValidation'"). Validation moved to the quorum, not to application.
3. **`L_hdr`/`L_vote` gates are wall-clock now** — w34's `lHdrWaitSlots = 3` /
   `lVoteWindowSlots = 4` (slot counts against the current slot) became `lHdrWait = 3`s /
   `lVoteWindow = 4`s (`NominalDiffTime` from the **announcing slot's onset**), and the
   deadline is re-judged by the clock *after* validation. Inbound vote acceptance
   (`LeiosVoteState.addVote`) still enforces **no** timing window — dedup, committee
   membership, BLS signature only — so this is voter-local behaviour, not a wire rule.
4. **Fetch rewrite + TxCache** — [consensus#2237], [consensus#2188]: two-tiered EB
   prioritisation by certification window, aggressive fetching from BigLedgerPeers, an
   in-memory SipHash-2-4 hash-table `TxCache` consulted (then the mempool) before issuing
   fetch jobs. Same wire messages; different request *patterns and volume*. New tracers
   (`TraceLeiosFetchDecision`, `TraceLeiosBodyHits`, `FetchArrivalBytes`, arrival ages).
5. **LeiosDb fixes** — [consensus#2245] + `BEGIN IMMEDIATE`, page_size fix, bounded WAL, and
   a new waiting-txs index (**the schema change** behind the state wipe). EB body inserts:
   median 1.6 s → ~90 ms of real work; nodes died under lock contention, "taking
   certification down … for the rest of the run". `TraceLeiosDbBusyRetry` / `…Stuck`.
6. **Syncing robustness** — [consensus#2252], should fix [leios#998]: an EB announcement the
   node cannot date (PastHorizon while far behind) is **ignored, not held against the peer**;
   announcements are dated against the volatile tip; `TraceLeiosAnnouncementPastHorizon`.
   Also in range: ChainSync `MsgRollForward`s are now processed as EB announcements too
   (`acc90d5`), so announcements no longer depend solely on LeiosNotify.
7. **The LeiosWibble is gone** (`37ebad8` "Undo the LeiosWibble"): the w30 on-arrival repair
   of "mishapen" Dijkstra blocks — body's tx-sequence re-encoded *indefinite* while the
   header committed to the *definite* hash — is deleted from `decodeDiskHfcBlock` (which also
   backs the wire codec). Rationale: *"We have respun since and meanwhile also safeguard
   against this situation in consensus layer (until its fixed in ledger)."* The remaining
   safeguard is encode-side: `encodeShelleyBlockWorkaroundLedgerIssue5937`
   (`…/Shelley/Ledger/Block.hs`, present in **both** w34 and w35), so upgraded nodes do not
   *emit* reframed bodies. [ledger#5937] is closed upstream, but the pinned ledger
   (`f3104f00`) predates the fix — hence the retained encode workaround.
8. **Tooling** — [node#6660], [leios#1022]: `tx-firehose --color RRGGBB|auto` tags every tx
   with an RGB colour in **metadata label 1022**; new `mempool-monitor` walks one node's
   mempool over N2C **LocalTxMonitor** and reports colour composition. Both ship in the
   release archive. The changelog TIP: these are what *"the upcoming mempool-fragmentation
   experiment runs on"*.
9. **Metrics hygiene** — [node#6665]: EB-announcement CDFs only populate once in sync.
10. **CLI** — `cardano-cli node issue-pop-BLS` removed; a Dijkstra
    `stake-pool registration-certificate` derives vkey + PoP from `--bls-signing-key-file`.

**No ledger-rule, CDDL, genesis, or protocol-parameter change** (pinned ledger unchanged;
`testnet/config/` unchanged between release commits). The cardano-node range is tooling and
tracers only.

---

## Part B — compatibility verdicts

| # | Change | Verdict for bean | Evidence |
|---|---|---|---|
| 1 | Wire/serialization | **already compatible** — nothing to do | pins unchanged (`cabal.project` diff empty); `hashLeiosEb`/`leiosEbBytesSize`/`hashLeiosTx`/`minCertificationGap` identical at both pins; bean mirrors exactly these (`node-app/...leios/LeiosProducerService.java` `prepareOverflow`, `network-protocols/...leios/EndorserBlock.java`) |
| 2 | LeiosDb state wipe | **unaffected** — stock-node-local; bean has its own stores | bean never reads a stock `leios.db`; no re-sync, no genesis change, no HF boundary for bean |
| 3 | Vote-time EB validation | **bean silently diverges from the new protocol norm** | bean **is voting live** (darwin-2 probe, read-only: `votes cast=836…848`, vote-ledger `votable=468 voted=424 (90.6%)`) and its vote gate checks *availability only*: selected-tip-is-announcer + window + **closure held** + once-per-pool (`LeiosProducerService` class javadoc, conditions 1–4). `LeiosVotingLoop.java` states validation "is the caller's responsibility" — no caller does it. Gate B (`LeiosEbValidatingGate`, `-Dcardano.bean.leios.eb.enforce`, MONITOR) runs only on the **fold** path (`EbFoldingBlockSink`), after certification. **Failure mode:** post-rollout, bean's committee weight is among the only remaining votes an invalid EB can collect — bean's votes work against the exact fix w35 ships, and keep the witness-bypass (our 2026-08-29 disclosure) alive to the extent of bean's stake. |
| 4 | Wall-clock vote gates | **already compatible** | bean: `[announce+3, announce+7]` slots (`LeiosParams(lHdr=1, lVote=4, …)`, `FullNodeMain.devnetLeiosParams`) ≡ upstream onset+3 s…+7 s at 1-second slots; inbound `addVote` has no window check, so sub-slot drift cannot invalidate bean's votes |
| 5 | Fetch rewrite/TxCache | **unaffected on the wire; operational load shift** | same messages; expect more aggressive/prioritised fetching against bean (BigLedgerPeer bias, `c162ce6`) right after rollout, coinciding with IOG relays re-syncing from a wipe. Bean's multisource closure fetch + stall-repair work is the right posture; review `LeiosResourceLimits` serve-side headroom |
| 6 | Vote-loop timing (validation eats `L_vote`) | **unaffected in code; expect observable shifts** | peers' votes will arrive later in the window (upstream measured ~1.5 s for a ~13.5k-tx closure even all-cache-hit); under the 400 tx/s stress test expect later `certs ready`, more missed certifications by peers, new miss-classes in bean's vote-ledger |
| 7 | LeiosWibble removal | **compatible, but bean is now MORE lenient than the network** | bean heals 67555-class bodies on ingress and serves the committed framing on egress (`DijkstraNonSegregatedBody.bodyMatchingCommitment`; `BlockView.canonicalBareBlock` — "apply on the BlockFetch-serve egress"). Egress is exactly right for w35 peers. **Failure mode (low likelihood):** if any peer ever again emits a definite-committed body reframed indefinite (both w34 and w35 carry the encode-side 5937 workaround, so only a non-stock/buggy peer could), bean *adopts* a block every w35 peer *rejects* — bean forks alone. The heal today fires **silently** (no log/counter); the 30 MB darwin-2 log tail shows no heal markers because none exist to show |
| 8 | #2252 announcement dating | **already compatible; net benefit** | bean windows announcements in slots (no wall-clock horizon query — cannot hit PastHorizon) and its LeiosNotify handling is non-fatal by design (`DemoLeiosNotifyServer` non-fatal responder). Benefit: syncing stock peers no longer drop bean over bean's own announcements ([leios#998] class) |
| 9 | tx sizes on the wire (`verifyReturnedTx`, advertised = wireSize−4) | **not touched by this release** | full-range diff grep for size identifiers hits only LeiosFetch *test* files; `TxSubmission2Server.verifyReturnedTx` (accepts {size, size+2}) stays correct; the third accounting on magic-164 remains unexplained |
| 10 | `issue-pop-BLS` removal | **unaffected** | zero references in the bean repo; on-chain registered keys unchanged; only future registration *workflows* use the new CLI form |
| 11 | tx colours (label 1022) + mempool-monitor | **unaffected; opportunity** | metadata is opaque to bean's mempool/forge; bean implements N2C LocalTxMonitor (`network-protocols/...localtxmonitor/`), so the released `mempool-monitor` should work against bean — worth proving before the mempool-fragmentation experiment |
| 12 | armed flags | **none invalidated by w35**; one already dead locally | `-Dcardano.bean.leios.w32.enforce=true` is still on the darwin-2 command line but the flag was deleted from source in `ab691be79` ("delete the pre-w32 committee path") — a harmless no-op at `b3ef51bd7`. The mempool/forge flags (`atCapShedOldest`, `shedThrough`, `txsub2.ingest.pipeline`, `txcount`, `maxAgeSlots`, `poisonBench`, `emptyOnUnreconciled`) are untouched by the release |

**Nothing in w35 requires a bean re-sync, a genesis change, or a hard-fork boundary.**

### The disclosure (2026-08-29 witness-bypass) — what w35 changes

`lode/reports/2026-08-29-leios-certified-eb-witness-bypass-disclosure.md` needs an update:

- **Recommendation 1 (vote-time validation) is implemented** in w35, verbatim in spirit:
  `validateEbClosure` validates the closure against the announcing RB's ledger state before
  the vote, failing closed — including on `isValid`-flag mismatches (`Intervene`), with the
  code explicitly citing the `ValidateNone` apply path as the reason. [leios#1016] closed.
- **Recommendation 2 (apply-time validation) is NOT implemented** — `applyLeiosClosure`
  still `ValidateNone` at the w35 pin. A certified-but-invalid closure would still apply.
  The residual trust anchor is now "a w35 quorum would not have certified it".
- The guarantee is only as strong as the *voting stake that validates*. Until magic-164's
  quorum is on w35 — **and while bean's own ~90%-participation votes validate nothing** —
  certified-invalid EBs remain possible.
- Timeline note: the changelog and PR land 2026-08-29/30, contemporaneous with our
  disclosure. Whether it responded to the disclosure or was parallel work
  ([leios#1016] predates it) is not determinable from here and does not matter for posture.

**Gate B posture:** keep `-Dcardano.bean.leios.eb.enforce=false` (MONITOR) for now. The
enforce flip becomes attractive once (a) magic-164's voting quorum is demonstrably on w35
(Gate B disagreements on *newly certified* EBs should fall to zero on their own — that is
the observable), and (b) the open orphan-run RCA (bean's fold divergence, BadInputsUTxO
refolds) is closed, since enforce turns any bean-side false reject into a parked follow.

---

## Part C — actions, ranked

**MUST (correctness / protocol alignment):**

1. **Validate the EB closure before voting.** Wire Gate B's validator (the
   `LeiosEbValidatingGate` phase-1 machinery `EbFoldingBlockSink` already uses) into the
   vote path in `node-app/...leios/LeiosProducerService.java` (`tryVoteRespin`), between
   "closure held" and the cast: verdict INVALID ⇒ no vote (traced, vote-ledger-classified).
   Size: **M** — the validator exists; the work is handing it the announcing-tip ledger
   handle and keeping it inside the 4-second window at 400 tx/s (upstream took ~1.5 s for
   13.5k txs *with* a validated-tx cache; bean should reuse its Gate B verdict cache or add
   a per-tx validated set). Risk: **medium** — a slow or false-negative validator turns
   into missed votes; ship with a monitor mode first (validate, log, still vote) for one
   soak, then flip to gate. This is the release's own direction of travel, and after the
   rollout bean is otherwise the weak link in the guarantee.
2. **Update the witness-bypass disclosure** with the w35 facts above (vote path fixed at
   pin `1820edf5e`; apply path still `ValidateNone`; residual = non-validating voters).
   Size: **S**, no risk. Also revisit the Gate B section of the disclosure per the posture
   note.

**SHOULD (take advantage / observability):**

3. **Heal telemetry for the wibble class.** `BlockView.canonicalBareBlock` and the ingress
   accept-either verify (`DijkstraNonSegregatedBody`) rewrite silently. Add a counter + one
   INFO line when a received body does NOT hash to its committed framing (i.e. the heal
   actually fired). If it never fires post-rollout, tighten ingress to w35 strictness
   (reject → refetch) and keep the egress normalisation. Size: **S**. Risk: none for the
   telemetry; the strictness flip only after evidence.
4. **Define the Gate B enforce-flip precondition** as a written gate (quorum-on-w35
   observable + orphan-run RCA closed), so the flip is a decision, not a debate. Size: **S**.
5. **Prove `mempool-monitor` interop against bean's LocalTxMonitor** (and decide whether to
   colour bean's own stress-test txs via label 1022) before the announced
   mempool-fragmentation experiment. Size: **S**. A failure here would make bean invisible
   in the experiment's tooling.
6. **Serve-side headroom review** (`LeiosResourceLimits`, closure/EB serving concurrency)
   ahead of the w35 fetch rewrite + relay re-sync wave. Size: **S** (read + maybe bump).

**OPTIONAL:**

7. Drop the dead `-Dcardano.bean.leios.w32.enforce=true` from the darwin-2 launcher at the
   next *planned* restart (no restarts now — stress test in flight).
8. Align bean's vote-window arithmetic to wall-clock-from-onset for exact parity with
   upstream semantics (behaviourally identical at 1 s slots; cosmetic).
9. Trace-name parity (`TraceLeiosEbValidated`, `TraceLeiosVoteScheduled`,
   `TraceLeiosFetchDecision`, …) for cross-node dashboards.

**Explicitly NOT needed:** any wire/codec change, any re-sync or state action on bean, any
genesis/config update (`testnet/config` unchanged), any change to the mempool flags for
compatibility reasons.

---

## Part D — testnet timing

What the changelog **states**: w35 is *"not a network respin — w34 peers stay
interoperable"*; each stock node upgrade needs a local `leios.db` wipe plus re-sync from
genesis or sideload from the IOG relays; the mempool-fragmentation experiment is "upcoming"
and runs on the w35 tooling (SPOs are asked to try it "before the experiment starts").

What follows for us: **no coordinated restart, no reset, no hard fork, and no bean state
action.** Adoption will be a rolling upgrade; expect a window where relays are re-syncing
(wiped state) — transient EB/closure serving gaps that bean's multisource fetching already
tolerates — and where the voting set is mixed w34/w35 (validation guarantee not yet in
force).

What the changelog does **not** say, and we therefore do not know: *when* the IOG relays
and producers flip, and whether musashi's ~biweekly-reset cadence interacts with it. No
respin is *required*; whether one *happens anyway* for other reasons is not stated.

---

## Could not determine

- **Rollout date** for w35 on magic-164's IOG relays/producers (changelog silent).
- **Whether any reframed (67555-class) bodies exist on the current instance** — bean's heal
  is silent today (hence action 3). All known instances predate the respin.
- **Origin of the `advertised = wireSize − 4` tx-size accounting** — nothing in the w34→w35
  range touches tx-submission size accounting; still an open, unrelated finding.
- **Bean's exact committee weight** — i.e. whether bean's non-validating votes alone could
  carry an invalid EB over τ = 3/4 after the rollout; needs a stake-distribution snapshot.
- **Upstream's long-term intent for the apply path** — `ValidateNone` + "TODO:
  applyTxNoValidation" remains; whether apply-time validation (disclosure recommendation 2)
  is planned is not visible in this release.
- Whether [consensus#2235] was prompted by our disclosure or parallel work.

[consensus#2235]: https://github.com/IntersectMBO/ouroboros-consensus/pull/2235
[consensus#2237]: https://github.com/IntersectMBO/ouroboros-consensus/pull/2237
[consensus#2188]: https://github.com/IntersectMBO/ouroboros-consensus/pull/2188
[consensus#2245]: https://github.com/IntersectMBO/ouroboros-consensus/pull/2245
[consensus#2252]: https://github.com/IntersectMBO/ouroboros-consensus/pull/2252
[leios#998]: https://github.com/input-output-hk/ouroboros-leios/issues/998
[leios#1016]: https://github.com/input-output-hk/ouroboros-leios/issues/1016
[leios#1022]: https://github.com/input-output-hk/ouroboros-leios/issues/1022
[node#6660]: https://github.com/IntersectMBO/cardano-node/pull/6660
[node#6665]: https://github.com/IntersectMBO/cardano-node/pull/6665
[ledger#5937]: https://github.com/IntersectMBO/cardano-ledger/issues/5937
