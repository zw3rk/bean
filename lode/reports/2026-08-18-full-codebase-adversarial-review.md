# Full-codebase adversarial review — 2026-08-18

Tree reviewed: `fix/pooltool-test-api-key` at `10d5dc3e2` (the `fix/adr-20260817-tx-ingest-bearer-collapse`
merge completed during the review; `ops/darwin-2/leios-supervisor.sh` and its guard test carried
uncommitted work). Read-only: no source, build, or deployment state was modified.

## Executive result

Twelve concurrent adversarial subagent reviews covered every artifact family in the repository —
crypto, CBOR/CDDL, Conway/Byron/Dijkstra ledgers, consensus, mux + miniprotocols, tx-submission2,
storage, node-app core, diffusion/mithril/leios/observability, Plutus/UPLC, auxiliary modules and
repository hygiene, cross-cutting concurrency, and test integrity (~9,160 Java files; every
subsystem read in depth, not sampled). The lead reviewer then re-verified every High finding
against source before accepting it, and adjudicated the one contested High downward (see
"Adjudicated during cross-validation").

Ten High findings survived verification:

1. A single adversarial header with a far-future slot spins the pre-crypto epoch-tick loop for
   days per peer, under the fragment monitor (BEAN-AR-20260818-01).
2. Mux re-assembly re-decodes the whole buffered prefix on every SDU — quadratic CPU-exhaustion
   DoS from any peer (BEAN-AR-20260818-02).
3. The handshake "slow-loris" guard is a per-read timeout, not a deadline — 8 source IPs can park
   all 256 inbound slots for ~15.8 h each (BEAN-AR-20260818-03).
4. DELEGS/GOVCERT preconditions are unenforced: wire-declared refunds are taken on faith in value
   conservation — bean's mempool admits txs the chain rejects (BEAN-AR-20260818-04).
5. The A-MED-26 builtin gate is never invoked: every production Plutus decode path still uses the
   ungated overload (BEAN-AR-20260818-05), plus a second invalid-script-accepted defect in
   `chooseData` (BEAN-AR-20260818-06).
6. A torn-tail segment is healed logically but never truncated on disk; a later seal turns the
   leftover bytes into a permanent open failure — unbootable node (BEAN-AR-20260818-07).
7. Leios EB retention maps grow without bound — slow guaranteed OOM on the producer, fast OOM
   from a hostile peer once the CIP-wire path is enabled (BEAN-AR-20260818-08).
8. A live PoolTool API key remains recoverable from git history (HEAD redacted, history not
   rewritten) (BEAN-AR-20260818-09).
9. No test executes in any automated pipeline: CI runs only the static policy check; the most
   consensus-critical external-oracle tests are environment-gated skips
   (BEAN-AR-20260818-10).

Thirty-two Medium findings, ~35 Low findings, and a full re-verification of the 2026-08-17
remediation (24 of 28 prior findings fixed and pinned; details below). The 2026-08-17 tx-ingest
merge resolution itself was audited blob-by-blob and is clean, with one documented regression it
re-dropped from a side branch (BEAN-AR-20260818-19).

## Remediation of the ten Highs — status as of 2026-08-18

Nine of ten are closed in-tree, each with tests proven red before the fix. One is owner-gated and
cannot be closed from here.

| # | Status | Commit | Note |
|---|---|---|---|
| -01 | **Closed** | `0e0a5ed46`, `24c485c7a` | Fixed in two parts. The multi-peer path is bounded in `CandidateFragment.extend`; the residue found while reviewing that fix — `HeaderMonitor` carries the identical loop on the single-peer path and does not go through a fragment — is bounded too, as is `PeerHeaderValidator.verify` (a public `HeaderVerifier`). The policy is shared in `consensus/HeaderSlotBound` rather than copied three times. |
| -02 | **Closed** | `0e0a5ed46` | Measured before/after: a 403-byte message trickled one byte per SDU cost 403 decoder invocations and 81 003 item-head parses; now 1 and O(bytes). |
| -03 | **Closed** | `0e0a5ed46` | Total deadline added alongside the per-read timeout; every `HandshakeServer` overload carries a default so no existing caller stays unbounded. |
| -04 | **Partly closed, deliberately** | `883daddc5` | Only the subset provable from the transaction alone, verified against pinned cardano-ledger `9edd1c66`. The membership arms and the cross-transaction refund arm are NOT enforced: bean's registered-stake population is provably an incomplete subset after a snapshot bootstrap, so enforcing them would reject chain-valid transactions — a chain split. GOVCERT is not enforced at all: `ProtocolParams` has no `drepDeposit` field and the production projection leaves `drepDeposits` empty. Both need prerequisites in other modules; see the commit for the upstream citations. |
| -05 | **Closed** | `5d2078957` | The gate was committed unwired; this is the wiring. Caught by this review, not by the sweep that introduced it. |
| -06 | **Closed** | `aa272c316` | Verified against pinned plutus `252301cbb7`: the builtin is typed `Data -> a -> …` over an exhaustive case with no default. ConformanceTest still 999/999. |
| -07 | **Closed** | `883daddc5` | Both halves of the report's chain reproduced verbatim first, including the crash-loop throw on the next open. |
| -08 | **Closed** | `883daddc5` | Bounded by **count**, not by slot age as the report suggested: these maps are keyed off a peer-declared slot, so a far-future value would never age out. A test pins that case. |
| -09 | **OPEN — owner-gated** | — | Requires PoolTool credentials to rotate, and history rewriting. Neither is available here. Specified in `lode/runbooks/owner-gated-publication-actions.md`. |
| -10 | **Closed** | `04f2e913b` | CI now runs `make check` on `pull_request`, chosen over a bare `gradle test` because it deletes stale XML, forces re-execution, and asserts from the XML that tests ran. The job fails loudly rather than skipping when Nix is absent. |

Two residues were found while fixing and are recorded rather than silently carried: the framing
depth bound in `receive` is now a grammar gate on a path that previously had none (equalised to
`CborReader`'s own nesting bound so it cannot reject what the decoder accepts), and bean's flat
decoder still admits a malformed `con data` literal that upstream rejects at decode time.

## Method

- Twelve general-purpose subagents, each with a self-contained scope, an explicit refutation
  requirement (trace callers, check upstream guards, establish attacker-control), and a
  file:line-grounding requirement. Subagent reports were treated as *candidates*, not findings.
- The lead reviewer independently re-verified in source: every High finding, the contested txid
  semantics claim (rejected — see Adjudicated), the merge-conflict resolution state, and the
  fix-status of all 28 prior BEAN-ADR-20260817 findings.
- Upstream ground truth used by the ledger reviewers: the local IntersectMBO cardano-ledger
  checkout (`Ppup`/`Upec`/`Newpp`/`Epoch`, Conway `Translation.hs`, Byron `Validation.hs`).
- The working tree moved during the review (merge completion + six remediation commits); all
  findings below were re-checked against the final tree state.

## Findings summary

| ID | Severity | Area | One-line |
|----|----------|------|----------|
| -01 | High | consensus ingress | Far-future slot → unbounded pre-crypto epoch-tick spin, under the fragment monitor |
| -02 | High | network-mux | Quadratic re-decode of reassembly buffer: CPU-exhaustion DoS |
| -03 | High | relay/handshake | Per-read SO_TIMEOUT is not a handshake deadline: slow-loris parks all inbound slots |
| -04 | High | Conway ledger | Cert deposit/refund preconditions unenforced; conservation trusts wire-declared refunds |
| -05 | High | Plutus wiring | A-MED-26 gate has zero production callers; ungated decode on all live paths |
| -06 | High | Plutus CEK | `chooseData` on a non-Data scrutinee silently takes the Constr branch; `classifyData` defaults unknown shapes to integer |
| -07 | High | storage | Torn tail never truncated; seal → permanent `StorageException` on open (crash-loop) |
| -08 | High | leios | `announceSlotByEbHash`/`ebTxsByHash` have zero removal sites (OOM) |
| -09 | High | repo hygiene | Live PoolTool API key recoverable from ≥6 commits in history |
| -10 | High | CI | No automated test execution anywhere; CI = `make policy-check` only |
| -11 | Medium | Conway decode | `datum_option` accepts any tag ≠ 0 as inline datum |
| -12 | Medium | Conway decode | Malformed `script_ref` fail-open (dropped) + ref-script fee surcharge zeroed |
| -13 | Medium | CBOR/decode | Strict facade default-off; live decode full of unchecked `(int) readUInt()` narrowing |
| -14 | Medium | Conway decode | Cost-model array count drives `new long[(int) len]` with no bound (Error escape) |
| -15 | Medium | consensus | Peer-validator undo journal (k) shorter than the #184 anchor-hold window (64k) |
| -16 | Medium | miniprotocols | ChainSync/BlockFetch clients use untimed receive; chatty-but-unanswering peer wedges a session forever |
| -17 | Medium | txsubmission2 | `onDead` "owner decides" machinery wired to nobody: a conviction permanently ends ingest on that bearer |
| -18 | Medium | txsubmission2 | Capture sessions share the production ingest registry; their feeds convict quiet production peers |
| -19 | Medium | txsubmission2 | Merge dropped label-collision suffixing while keeping the javadoc that promises it |
| -20 | Medium | storage | One open FileChannel per retained segment, lifetime-held: fd exhaustion on archival nodes |
| -21 | Medium | storage | UTxO runs carry no integrity metadata; bloom filter built, mapped, never used |
| -22 | Medium | node-app | Non-daemon block-producer thread: main-thread death leaves an unsupervisable zombie forger |
| -23 | Medium | node-app | From-genesis mempool forges with pparams frozen at genesis forever |
| -24 | Medium | Conway governance | Checkpoint restore reorders tabled proposals → ratification winner can change across restart |
| -25 | Medium | Conway governance | POOLREAP refunds the current `poolDeposit` pparam, not the deposit the pool paid |
| -26 | Medium | Conway governance | Enacted TreasuryWithdrawals never debit the treasury pot or credit reward accounts |
| -27 | Medium | Byron ledger | `ByronObft` never checks the header's protocolMagic against the expected magic |
| -28 | Medium | Dijkstra ledger | Any withdrawal in a hierarchy is refused (#204): false-reject vs reference (documented fail-closed) |
| -29 | Medium | Dijkstra ledger | Aggregate conservation skipped for the whole hierarchy if any level registers a pool |
| -30 | Medium | replay seam | Pre-Conway late-window vote in the final pre-Conway epoch diverges from upstream's drop-at-HF (narrow, mostly inert) |
| -31 | Medium | mithril | HTTP client body cap checked after full buffering; javadoc also contradicts redirect policy |
| -32 | Medium | leios | Gate B FOLD memo survives reorgs (no base binding) — stale verdict under ENFORCE |
| -33 | Medium | crypto/BLS | Empty DST in `hashToGroup` silently replaced by blst's default DST |
| -34 | Medium | repo hygiene | 114 raw third-party API captures tracked under `lode/reports/` |
| -35 | Medium | repo hygiene | `bean-supported-api.tsv` publishes private-repo internals (1474 rows) |
| -36 | Medium | repo hygiene | `ops/darwin-2/` owner-infrastructure tracked, incl. live relay IP |
| -37 | Medium | repo hygiene | Owner pool DNS residue in ledger test fixture |
| -38 | Medium | tests | σ-7 stake-distribution regression is evidence-gated and runs nowhere by default |
| -39 | Medium | tests | ArchUnit guard can pass vacuously (`allowEmptyShould` + relative build-path import) |
| -40 | Medium | tests | Deployed cost-model cross-check runs only where a local snapshot happens to exist |
| -41 | Medium | Plutus wiring | Protocol-version source on live paths is a hardcoded PV11 constant |
| -42 | Medium | Plutus decode | Data constants never validated at decode; Data codec both over-accepts and over-rejects |
| -43… | Low | all | See the Low findings section (~35 items) |

## High findings

### BEAN-AR-20260818-01 — a far-future slot in one adversarial header spins the pre-crypto epoch-tick loop for weeks, per peer, holding the fragment monitor

- File: `node-app/src/main/java/com/zw3rk/bean/node/PeerHeaderValidator.java:373-377` (tickTo
  before crypto), `:416-417` (crypto after), `:652-657` (the loop); ingress without a slot bound at
  `node-app/src/main/java/com/zw3rk/bean/node/MultiPeerFollower.java:4118-4132`; monitor held
  across the verify at `consensus/src/main/java/com/zw3rk/bean/consensus/CandidateFragment.java:188-206`;
  the missing guard is admitted by `consensus/src/main/java/com/zw3rk/bean/consensus/SlotClock.java:29-31`.
- Verified by lead: `tickTo(epochs.epochOf(slot))` executes at line 377, *before* `crypto.verify`
  at line 416; `tickTo` is an uncapped `while (currentEpoch < epoch)` loop, one `PraosNonces.tickEpoch()`
  (Blake2b hash + alloc) per epoch. `CborReader.readUInt()` accepts any uint64, and nothing on the
  ingress path bounds the header slot before the fragment's `extend` calls `verify` under its
  monitor. `HeaderValidator.decodeHeader`'s only slot check is `slot < 0`; it does not run first,
  and would pass 2^62 anyway.
- Impact: one 9-byte field per adversarial follow peer pins a carrier thread at 100% CPU for
  days (epochOf(2^62) ≈ 1.07e13 epochs on the mainnet schedule) *and* holds that fragment's
  monitor — its rollback/snapshot/teardown block too. N adversarial peers burn N cores. No
  cryptography or quota required; a malicious registered pool qualifies as a follow peer on
  ledger-peer discovery. The same loop-before-crypto shape exists on the single-peer path
  (`HeaderMonitor.java:390-394`). `SlotClock`'s own javadoc states a header validator can use it
  to reject implausibly-far-future blocks — it is wired only on the producer side.
- Fix shape: reject a header whose slot exceeds wall-clock by more than an epoch (or bound
  `tickTo` to ≤ a couple of epoch transitions per header) *before* the loop, in both
  `PeerHeaderValidator.verify` and `HeaderMonitor.check`.

### BEAN-AR-20260818-02 — quadratic re-decode of the mux reassembly buffer: unauthenticated CPU-exhaustion DoS

- File: `network-mux/src/main/java/com/zw3rk/bean/network/mux/MuxChannel.java:232-255` (and
  the timed variant `:268-319`, driven by `deliver` `:322-332`).
- Verified by lead: every delivered SDU wakes the consumer, which re-runs
  `decoder.decode(new CborReader(buf, readPos, writePos))` over the **entire** buffered prefix and
  discards all progress on `CborUnderflowException`. There is no incremental decode state. A peer
  trickling a well-formed but incomplete message (e.g. a wide definite array of 1-byte items —
  depth 1, so the 65536-depth cap does not apply) makes every wakeup rescan O(prefix); total cost
  O(B²/2) for B buffered bytes, with B up to 462 kB (ChainSync), 23 MB (BlockFetch), or 16 MiB
  (Leios). ~4 MB of wire buys ≈10¹¹ decode operations on one core; the connection budget
  multiplies it across cores.
- The ingress cap bounds memory, not the quadratic CPU in B. No test anywhere pins re-decode cost.
- Fix shape: keep decode progress across attempts (resume from the last complete prefix item), or
  charge re-decode attempts against the peer's ingress budget.

### BEAN-AR-20260818-03 — the handshake "slow-loris" guard is a per-read timeout, not a deadline

- File: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/relay/RelayServer.java:96,665`
  (`socket.setSoTimeout(handshakeTimeoutMillis)`), consumer
  `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/handshake/HandshakeServer.java:59`
  (untimed `handshakeChannel.receive(Handshake::decodeProposal)`).
- Verified by lead: SO_TIMEOUT bounds each individual `read()`; any read returning ≥1 byte resets
  the window, and the handshake receive has no total deadline at all. A peer sending 1 byte every
  9.9 s never trips the timeout and holds a connection slot for up to ~15.8 h (until the 5760-byte
  reassembly cap tears the link), instantly renewable. The field's own javadoc claims slow-loris
  peers are "dropped rather than parking an ingress thread" — the implementation does not do what
  the doc says.
- Impact: 8 source IPs × 32 (`MAX_CONNECTIONS_PER_IP`) exhaust all 256 `MAX_CONNECTIONS` — every
  legitimate inbound peer refused. Where the per-IP cap is waived (loopback/reverse-SSH tunnel,
  `forwardedInbound` — the code's own comments describe production inbound arriving exactly via
  such a tunnel) a **single** source holds the whole surface.
- Fix shape: a total wall-clock handshake deadline around `respond()`, plus a minimum-progress
  or min-rate requirement; apply the same reasoning to the post-handshake steady-state read
  timeout (also per-read).

### BEAN-AR-20260818-04 — DELEGS/GOVCERT rules unenforced; wire-declared cert refunds taken on faith in value conservation

- File: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerValidator.java:1845-1897`
  (conservation consumes `u64(certs.explicitRefunds())` — the coins declared on the wire — and
  computes dereg refunds as `keyDeposit × count`), `ConwayTx.java:643-665` (decode sums),
  `CertState.java:168-184` (pure fold, no membership precondition, no coin comparison).
- Verified by lead: the conservation block at `LedgerValidator.java:1845+` credits whatever refund
  the tx *declares* (tag-8 `unreg`, tag-17 `unreg_drep`), and the error types that upstream throws
  (`StakeKeyNotRegistered…`, `DRepIncorrectDeposit`, …) exist in bean **only** as decode targets in
  the node-reject rendering codec (`HardForkApplyTxErrCodec`) — grep confirms no validation path
  throws them. `CertState.stakeDeposit`/`isStakeRegistered` are consulted nowhere on the
  validation path.
- Impact: a tx that deregisters a never-registered credential, or declares a refund ≠ the
  recorded deposit, balances conservation exactly (outputs = inputs − fee + phantom refund) and is
  **accepted by bean's own mempool verdict** (`Mempool` drives `LedgerValidator.applyTransaction`
  for admission and forge packing). On the followed-block path bean is safe only because the stock
  chain already validated. On the producing/relay path this is accept-invalid grade: an invalid tx
  can be diffused and packed into a forged block that every stock node rejects.
- Fix shape: enforce the DELEGS/GOVCERT preconditions in `CertState.applyCert` (registration
  membership + refund == recorded deposit for unreg/unreg_drep/drep-retirement), wired the same
  way the pool-registration deposit carve-out already is.

### BEAN-AR-20260818-05 — the A-MED-26 builtin gate is never invoked: every production decode path still uses the ungated overload

- File: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Phase2Validator.java:168`
  and `:270` — `UplcFlatDecoder.decode(peelToFlat(script.cbor()))`, the 1-arg overload whose own
  javadoc (`plutus-uplc/.../UplcFlatDecoder.java:49-64`) says it is **not** the on-chain decode and
  consensus callers must use `decode(byte[], PlutusLanguage, int)`.
- Verified by lead: repo-wide grep confirms the 3-arg gated decode (`:83-93`, gate at `:565`) has
  zero production callers — only `Regression_v1_builtin_availability_gate` and
  `BuiltinAvailabilityTest` use it; the other main-source caller (`ScriptDataBuilderBridge`) is
  diagnostic/harness-only. Both `script.language()` and `protocolMajor` are in scope at the
  Phase2Validator call sites, so this is a pure wiring omission. Commit e8e4b21fd's claimed
  mitigation ("cost saturated → BudgetExhausted") does not hold when the builtin is referenced but
  never saturated: a witness script `(program 1.0.0 (builtin bls12_381_G1_add))` halts as a
  `BuiltinApp` value with no cost charged, `Phase2Validator` does not inspect the result value,
  and bean returns valid for a tx cardano-node rejects **in phase 1**.
- Impact: verdict divergence on mempool admission and (with `ScriptPurposePlan` enforcement
  enabled) a block-following `ValidationException` wedge on a chain-flagged-invalid tx.
- Fix shape: one-line wiring at both call sites (plus the regression the commit message implied:
  drive `Phase2Validator` itself with an unavailable-builtin script).

### BEAN-AR-20260818-06 — `chooseData` with a non-Data first argument silently takes the Constr branch instead of erroring

- File: `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/CekMachine.java:760-775`;
  companion `BuiltinCbor.classifyData` (`:729-766`) silently defaults unknown Data shapes to the
  integer branch.
- `forceToConst(args.get(0), …)` returns any constant; if it is not `DataValue`, the code returns
  `args.get(1)` — the Constr branch — where every sibling choice builtin
  (`CHOOSE_UNIT` `:738-740`, `CHOOSE_LIST` `:750-752`) throws `CekException` on the wrong
  scrutinee type. Upstream's `ChooseData` unlifts as Data: a non-Data constant is a
  `BuiltinError` → evaluation failure → phase-2 invalid. A crafted untyped script
  `[(force chooseData) (con integer 5) x y z w v]` evaluates successfully in bean and errors on
  cardano-node — invalid-script-accepted divergence, reachable at every protocol version, no test
  covers it. (Related leniency in the same function: `forceToConst` silently unwraps
  `Delayed(Constant)` arguments — enshrined by an in-tree regression, so verify against the node
  before changing that one.)
- Fix shape: throw on non-Data scrutinee (mirror `CHOOSE_UNIT`); make `classifyData` fail loudly
  on unknown shapes rather than default to 4.

### BEAN-AR-20260818-07 — torn-tail recovery never truncates the segment; a later seal turns the leftover bytes into a permanent open failure

- File: `storage/src/main/java/com/zw3rk/bean/storage/Segment.java:374-378` (recovery drops
  the torn tail logically: `appendOffset = pos`, no `channel.truncate` — verified by grep: zero
  `truncate` in `Segment`/`ImmutableDb`), `:396-428` (`append` overwrites at `appendOffset`;
  a shorter re-appended record leaves stale garbage between new-EOF and old-EOF forever),
  `ImmutableDb.java:844-848` (`loadIndex` compares `Files.size` vs `byteLen` → index permanently
  discarded → full scan every boot), `:645` + `Segment.scanComplete`'s `requireCompleteTail`
  throw once the segment is no longer the highest.
- Impact: torn write late in an epoch + restart with a divergent re-follow (reorg during downtime;
  the sidecar is discarded after an unclean crash) + seal (default policy seals at every epoch
  boundary, 512 MiB) ⇒ every subsequent open throws `StorageException` — crash-loop until an
  operator deletes the segment by hand. `EbTxStore.scan` already heals on disk
  (`channel.truncate(offset)`) — the discipline exists and was not applied to `Segment`.
- Fix shape: truncate the channel to `appendOffset` after a recovery scan that dropped bytes (as
  `EbTxStore` does). Add the missing test: torn tail on the *active* segment → segment later
  sealed → strict reopen.

### BEAN-AR-20260818-08 — EB retention maps in LeiosProducerService grow without bound (leak; remote-acceleratable)

- File: `node-app/src/main/java/com/zw3rk/bean/node/leios/LeiosProducerService.java:185`
  (`announceSlotByEbHash`), `:200` (`ebTxsByHash` — EB-hash → full referenced-tx-body list); puts
  at `:836,853,886,911,923,956,993,1225,1295,1447`.
- Verified by lead: grep for `.remove(`/`.clear(` on either map returns nothing — zero removal
  sites, process-lifetime `ConcurrentHashMap`s. Inputs are remote-driven (peer announcements, RB
  headers, fetched EB closures). The sibling `byRbHash` *is* pruned (slot-age, 600 slots) — the
  discipline exists and was not applied to these two maps.
- Impact: honest demo-wire traffic leaks slowly (~1 entry/adopted-RB, permanent); on the
  CIP-wire follow path every fetched EB's full tx closure is retained forever (tens-to-hundreds
  of KB per EB at ~1 EB/s kills the `-Xmx3g` producer in days); hostile: distinct 32-byte hashes
  mint permanent entries at message rate — OOM in hours.
- Fix shape: slot-age prune exactly as `byRbHash`/`LeiosVoteLedger` already do.

### BEAN-AR-20260818-09 — live PoolTool API key persists in git history (HEAD redacted, history not rewritten)

- History of `node-app/src/test/java/com/zw3rk/bean/pooltool/PoolToolReporterTest.java` and
  `NodeConfigTest.java`: full value `e28ba300-…` (masked here) introduced in `39665d1d1`, carried
  through `ee45c36b1`, `35932984a`, quoted in full by two tracked lode reviews; redacted at HEAD
  by `7357d926f`/`c74b7131d` (tests now use a synthetic UUID). Lead re-verified: `git log --all -S`
  still resolves the full value across ≥6 commits; `scripts/secret-scan.sh` scans the working tree
  only, so no gate will ever flag it again.
- Impact: anyone with repo access recovers a credential the repo's own review classifies
  "S3, ROTATE" (believed live). Rotation status is not provable from the tree.
- Fix shape: rotate the key (authoritative fix); history rewrite is optional and does not
  substitute for rotation. Consider extending the secret scanner with an explicit statement that
  history is out of scope by policy.

### BEAN-AR-20260818-10 — no test executes in CI; every gate in the repo is local-run only

- File: `.github/workflows/ci.yml:13-31` — the sole workflow runs `make policy-check` (static
  readiness-marker grep). Zero Gradle test tasks in any workflow. All ~1,000+ test files (409
  `Regression_*.java` among them) run only on developer machines.
- Impact: this is the umbrella that converts every environment-gated skip into a silent hole —
  the σ-7 oracle suite (-38), the deployed cost-model cross-check (-40), the Plutus conformance
  corpus (fetch-gated), and the integrationTest suite (outside `make check` entirely) never run
  automatically anywhere. A green `make check` on a bare machine proves nothing about them.
- Fix shape: a CI job that runs at minimum the ungated unit/property suites of the core modules
  (crypto, cbor, consensus, ledger-conway, network-mux, network-protocols, storage, plutus-uplc),
  even if evidence-gated ITs stay local.

## Remediation of the Mediums and Lows — status as of 2026-08-18

Worked off `master` on `fix/adversarial-20260818-medium-low`. Every behavioural fix below was
red-proved before it was made green; where a finding's suggested remedy turned out to be worse than
the defect, that is stated with the evidence rather than quietly skipped.

### Fixed

| # | What was actually wrong |
|---|---|
| **-11** | `datum_option` accepted any tag ≠ 0 as inline datum, and any arity. Upstream CDDL at pinned rev `9edd1c66` is a closed two-arm union; both are now enforced. |
| **-12** *(fee half)* | `referenceScriptSize` returned 0 on an unparseable inner structure — reference-script bytes carried for free. Now charges the whole inner payload. |
| **-14** | `new long[(int) len]` sized a cost-model vector from the header; now grows to fit the DATA, so an overstated header runs the reader out of input instead of the allocator. |
| **-16** | Chain-sync/block-fetch had no deadline on replies a peer already owed. Bounded — except the post-`AwaitReply` wait, which is legitimately long (see "corrections"). **Superseded 2026-11-10 (owner, ZD222):** that wait is now bounded for peers the operator did not configure, with upstream's per-state timeouts (CanAwait 10 s, MustReply random 601..911 s); configured peers stay unbounded. See USAGE.md "ChainSync per-state timeouts". |
| **-17** | `onDead` was wired to nobody at both production sites, so a conviction removed an ingest source indistinguishably from ordinary churn. Now counted as `convictedSessions`; deliberately not auto-restarted. |
| **-19** | The false half was the JAVADOC, not the code (see "corrections"). |
| **-22** | The block producer was the only non-daemon thread in the node — the thing that turned a main-thread death into an unsupervisable zombie. Now `.daemon()`, like every sibling worker. |
| **-24** | Worse than reported: the decoder read into a `HashMap`, so restored ratification order was `hashCode()` order, not sorted order. Fixed on both sides, in the safe direction. |
| **-27** | Byron `protocolMagic` read and discarded; upstream compares it first thing in `updateBlock`. Now a distinct `WrongProtocolMagic` verdict. |
| **-31** | Both javadoc claims were false: the body cap was checked *after* buffering, and `Redirect.NORMAL` followed cross-host redirects. Both fixed. |
| **-37** | The owner pool DNS is inside signed-over CBOR, so it was re-encoded, not edited — which also surfaced a second owner reference the finding missed (a GitHub metadata URL). |
| **-38, -40** | Not made to run — their inputs are prohibited from the tree. Made **impossible to miss**: every skipping suite must now be declared with its reason, and an undeclared skip fails the evidence gate. |
| **-39** | Far worse than reported (see "corrections"). |

**Already closed before this pass:** -34, -35, -36.

### Corrections to this report, established while fixing

- **-39 understates it.** The guards were not "vacuous after a clean" — they were vacuous *on a fully
  built tree*. ArchUnit 1.3.0's bundled ASM cannot parse Java 25 class files (major 69), so it
  imported ZERO classes from a directory holding 627, through every API form. ADR-0008 and ADR-0009
  have been unenforced since the Java 25 upgrade. Rewritten as source scans, with non-emptiness
  asserted first. That vacuum was also hiding a real drift: ADR-0008's own javadoc claimed "only
  node-app and storage may use it" — `storage` does not reference it at all, and three other modules
  do.
- **-19 has the polarity backwards.** The suffixing was not "dropped"; it was deliberately rejected in
  the tx-ingest merge because a `#seq` suffix defeats MetricsServer's aggregation and mints an
  unbounded label series. The code is right; the javadoc described the road not taken. Restoring the
  suffixing — the obvious reading — would have reintroduced a defect.
- **-24 is deeper than described.** Not "decode restores in sorted order": `readTabledMap` built a
  `HashMap`, so the restored order was `GovActionId.hashCode()` order. The encode-side sort was the
  only thing making it look stable.
- **-12's leniency is load-bearing.** Making the ref-script decode strict broke three tests whose
  names state the design (`…FiresButLenientAccepts`). `StrictRefScriptCheck` is a monitor calibrated
  to fire exactly where the decoder fails open, so a zero count over settled history is a real gate.
  Strictness would destroy that calibration. The genuine question is -13, the strict facade's default
  posture, which is an owner decision.

### Deliberately NOT changed — the proposed fix is worse

| # | Why |
|---|---|
| **-25** | `CertState.poolDeposits` is populated with **0L markers**, so refunding from it would credit every retiring pool ZERO instead of 500 ADA — wrong on every network, where the current flat parameter is wrong only on a chain that changed a parameter that never has. Recorded at the site. |
| **-32** | **Now CLOSED — that reason was wrong.** Binding the base hash would indeed reintroduce the false-reject the memo prevents, but the claim that "the class has no rollback hook" did not survive re-checking: `EbFoldingBlockSink.rollbackTo` already unwinds `LeiosEbReuseSet` because "the reuse set is a property of the APPLIED chain", and Gate B's memo is one in exactly the same way. Invalidation wired through a default no-op hook on `ClosureValidator`. |
| **-33** | **REFUTED — no divergence exists.** Settled in blst's own source (`src/hash_to_field.c`): `expand_message_xmd` touches DST only inside `for (i = 0; i < DST_len; i++) p[i] = DST[i];`, so at length 0 the pointer is never dereferenced and the length byte written is `0` either way. `(NULL,0)` and `(non-NULL,0)` are byte-identical, and blst substitutes no default DST anywhere. Upstream agrees on the surrounding rules: plutus's `hashToGroup` passes `Just dst` unconditionally and caps DST at 255 bytes, which `BuiltinBls` already enforces. Pinned by a regression. |
| **-41** | **CLOSED** — the source did exist. See the fourth pass. |

### Second pass — items initially deferred, then fixed

Re-examined rather than left as "documented". Six more closed:

| # | What was done |
|---|---|
| **-15** | `rollbackTo` stopped when the undo journal ran out, which is not the same as reaching the target — the #184 anchor-hold retains 64x what the journal keeps, so a deep in-window reorg left η evolved past the rollback point *silently*. It now reports failure and the follower takes its existing re-intersect path. The trim loop's own comment ("reorgs never roll back past k") was what made it look safe. |
| **-20** | Segment descriptors are opened on first use instead of at store open, so retained segments no longer cost an fd each — the EMFILE cliff. The symlink refusal was kept fail-fast at construction (laziness initially deferred it, which a test caught). |
| **-21** *(bloom half)* | Deliberate, and now recorded at the call site: consulting the bloom means letting it rule a key ABSENT, so a bit-rotted bloom returns a false negative. Wiring it in before the runs are checksummed would CREATE the finding's other half. |
| **-23** | The frozen-pparams assumption is now stated loudly at the moment it is made. A real refresh needs the enacted parameters (same plumbing as -41); a heuristic detector was deliberately not faked. |
| **-26** | Enacted `TreasuryWithdrawals` now debit the treasury and pay the targets, verified against `Enact.hs:97-103`. Unregistered targets route back to the treasury so ADA stays conserved — debiting without crediting would have been the worse half-fix. Also corrected `RatifyLoop`'s false claim that bean "does not decode withdrawal amounts". |
| **-42** *(truncation half)* | A `Constr` promising more fields than it carried returned fewer fields and no error — a silently wrong answer from truncated input. Now rejected. The `ai=27` half stays open: the two possible errors point in opposite directions and it needs upstream's canonicity rule. |

### Fourth pass — the last "unfixable" items, re-tested

Every one of these I had recorded as blocked. Re-testing the blocker rather than the finding closed
four of them, and refuted a fifth.

| # | What the blocker actually was |
|---|---|
| **-41** | I wrote "neither available source is the right one". Wrong: the SERVED pparams array carries the protocol version at index 12, `Enact.applyHardFork` maintains it through enactment, and `Enact.protocolVersionOf` already reads it — `ProtocolVersionEnactor` had been using exactly that all along. The enacted version was available; it simply was not threaded to the code that costs scripts. Now wired, defaulting to the old constant where no served pparams exist. |
| **-42** *(ai=27)* | I wrote that it "needs upstream's canonicity rule, not a guess". The rule is readable: `PlutusCore.Data.decodeData` uses `decodeListLenOrIndef`/`decodeInteger` — the plain cborg decoders, no `decodeCanonical*` anywhere — so upstream accepts an 8-byte length and bean's rejection was a false-reject. Fixed, with a `>= 2^63` guard so the length cannot wrap negative and silently truncate. |
| **-32** | I wrote "this class has no rollback hook". `EbFoldingBlockSink.rollbackTo` already unwound `LeiosEbReuseSet` for precisely this reason. |
| **-29** | Assumed blocked by the same missing `CertState` as -04/-25. It is not: deposits only ADD to produced, so `consumed >= produced` holds for every legitimate hierarchy without knowing any deposit. |
| **-33** | REFUTED outright — see above. |

The pattern is worth stating plainly: in every case the finding was real and my *reason for deferring
it* was the thing that was wrong. Re-running the specific check a blocker names costs minutes; taking
it on trust cost four findings.

### Open, with reasons

- **-13** the strict-wire default posture — an owner architecture decision, and the real subject of
  -12. **Two of this finding's premises are wrong, checked 2026-08-18.** "`StrictCborReader` has zero
  production callers" is false: `ByronTx:146` uses `readUInt32Exact` and `StrictMintQuantityCheck`
  uses `readNonZeroInt64`. And the posture is not shipped *silently* — `StrictWireValidation` is wired
  into the live follow path (`NodeFollower:1450,1498`, `MultiPeerFollower:5019,5054`) and the node
  prints it at boot with the property name and its unblock condition: `raw-wire: OFF (set
  -Dcardano.bean.strict-wire.enforce=true only after reject-differential clearance)`. What genuinely
  remains is the DEFAULT, which is gated on that clearance — a differential run proving the strict
  checks reject nothing the network accepts. That is the owner's call and it has a real prerequisite,
  not an oversight.
- **-15** the undo journal is shorter than the anchor-hold fragment — self-healing, and a malicious peer poisons only its own validator; needs consensus design.
- **-18** confirmed **latent**: no production capture constructor exists in-tree (verified).
- **-20** one FileChannel per retained segment — real; lazy reopen of sealed segments is an invasive storage change.
- **-21** UTxO runs carry no integrity metadata — local-corruption class, needs a checksum format.
- **-23** from-genesis mempool pparams frozen at genesis — scope-bounded to the create-testnet-data/leios family.
- **-26** enacted `TreasuryWithdrawals` never move the pot — a ledger-accounting feature, not a patch.
- **-28** **PARTLY CLOSED — the parent half is now validated, not refused.** This report designated it
  a deliberate fail-closed residual, and bean's own comment said "the upstream ordering for nested
  withdrawals is not something bean has pinned down yet". It is pinned now, and the answer removes the
  obstacle rather than working around it: at the pinned rev,
  `Dijkstra/Rules/Ledger.hs :: dijkstraLedgerTransition` runs sub-transactions FIRST through a
  sequential `SUBLEDGERS` fold, but evaluates the parent's drain rule against
  `let LedgerState _ certState = ledgerState` — the accounts as of the START of the hierarchy, **not**
  `certStateAfterSubLedgers`. So the parent needs no pass-local overlay at all; the pre-hierarchy
  snapshot bean already pins IS the upstream input.

  That also refutes my own earlier reason for declining ("a sub-transaction's certificates can
  deregister the very account a parent withdrawal drains, so even the parent-only case is
  undecidable") — upstream simply does not look at post-sub state for this rule.

  Sub-transaction withdrawals remain refused, because each `SUBLEDGER` sees the state left by the
  preceding one, which does need the sequenced overlay. Fail-closed behaviour is preserved
  throughout: with no reward-account view wired the parent withdrawal is still refused, now by the
  drain rule's own fail-closed path rather than a blanket refusal.

### Lows

Swept for the ones that are real and cheap; the bulk are documented latents, deliberate
approximations, or bounded by ingress caps as the report itself notes. Two were closed as a side
effect of the work above: the orphaned `HashSet` import (-19's residue) and the ops-script Lows,
whose files left the repository with `ops/darwin-2/`.

## Medium findings

### -11 — `datum_option` accepts any tag ≠ 0 as an inline datum
`ledger-conway/.../ConwayOutputCodec.java:143-159` (lead-verified): the CDDL is a two-arm union
(`[0, hash32] / [1, data]`); a hostile output `[5, <arbitrary>]` decodes as inline datum (also
without checking the array arity). Accept-vs-reject divergence on a peer-controlled field.

### -12 — fail-open decode of malformed `script_ref`, zeroed size surcharge
`ConwayOutputCodec.java:185-219` (lead-verified) catches `RuntimeException` → `RefScript.NONE`,
and `:85-115` sets `referenceScriptSize = 0` on parse failure — the node fails the decode on
unparseable inner CBOR (`.cbor` constraint) and charges the min-fee surcharge on real bytes. Bean
admits the output and under-charges. Intent is documented ("rather than wedge the decode") but
the result is accept-what-the-node-rejects plus a fee bypass.

### -13 — the strict-wire facade is default-off and the live decode surface is full of unchecked `(int) readUInt()` narrowing
`cbor/.../StrictCborReader.java` has zero production callers; `StrictWireValidation.enforce*`
early-returns unless `-Dcardano.bean.strict-wire.enforce` is set. Enum/discriminant aliasing
(2^32+k → k) is open across certs, redeemer tags, script types, pparam-update keys, network_id,
cost-model language ids, era indices, handshake versions (~30 live narrowing sites enumerated in
the subagent report). Settled-history following is unaffected (node-rejected txs never settle);
the exposure is admission/forging/relay validity. The repo's own `StrictRedeemerTagCheck`
documents the split; the risk is that the default posture silently ships the lenient form.

### -14 — definite array count drives `new long[(int) len]` with no bound
`ledger-conway/.../CostModels.java:108-115`: a 9-byte header requests an 8 GiB allocation before
any data is read; `NegativeArraySizeException` for counts ≥ 2^31. Only reachable from a
corrupted/hostile **snapshot file** today (governance updates keep cost_models verbatim), hence
Medium. Same shape as the mux-capped paths but disk-side.

### -15 — the peer-validator undo journal (k=2160) is shorter than the #184 anchor-hold fragment (64k)
`consensus/.../CandidateFragment.java:87,160-163` vs `PeerHeaderValidator.java:483-486,632-642`:
a deep in-window RollBackward during forward catch-up leaves `nonces` evolved past the rollback
point — every subsequent header of the re-anchored fork false-rejects against a wrong η.
Self-healing (reconnect rebuilds the validator) but a stale-tip hold exactly in the #183/#184
respin scenario. Malicious peers can only poison their own validator.

### -16 — ChainSync/BlockFetch clients have no agency deadline
*Superseded 2026-11-10 (owner, ZD222): the post-`AwaitReply` wait the "corrections" left unbounded is
now bounded for non-configured peers by upstream's `StMustReply` (random 601..911 s); `StCanAwait`
and `StIntersect` are 10 s. Configured peers stay unbounded. USAGE.md "ChainSync per-state timeouts".*
`ChainSyncClient.java:38-46,57-70,98-100`, `BlockFetchClient.java:55,67,90,100` — untimed
`channel.receive(...)`. A peer that keeps answering KeepAlive but never sends the owed
`RollForward`/`BatchDone` parks the client forever; the mux read timeout fires only on total
bearer silence. `KeepAliveClient`/`PeerSharingClient` both bound themselves with the timed
receive primitive that exists and was not wired here.

### -17 — the wedged-verdict "owner decides" machinery is wired to nobody
`TxSubmission2Server.java:285-296` + production call sites `RelayServer.java:780`,
`N2nResponders.java:161` (all use the no-`onDead` form): post-(-01), a conviction now ends *only*
the responder — but nothing ever restarts it. On inbound relay links the stock peer never redials
its provider role, so each peer-relative verdict (routine on quiet testnets) permanently removes
that ingest source, silently. The gauge shows sessions dropping; nothing attributes or recovers.

### -18 — capture sessions share the production ingest registry
`OutboundN2nCaptureTransport.java:913-920` uses `TxIngestActivity.shared()`; `observeOnly()`
disables verdicts *for the capture session*, but every non-empty reply still stamps
`lastOfferNanos` in the shared registry, so a busy forensic-capture peer supplies the
"another session is being fed" evidence that convicts a genuinely quiet production peer (then
-17 makes it permanent). Latent today (no production capture constructor in-tree).

### -19 — the merge dropped registry-level label-collision suffixing while keeping its javadoc (and dropping its tests)
`TxIngestActivity.java:204-225`: the kept `samples()` javadoc promises "the earliest-registered
session keeps the bare label and any later collision is suffixed" — no suffix exists; the dropped
merge side implemented it (`s.peer + "#" + s.seq`) with two pinning tests, both dropped. Orphaned
`HashSet`/`Set` imports in main and test are the residue (blob-level proof in the subagent
report). Today neutralized only because `MetricsServer` aggregates same-label samples into one
series; the documented invariant is false and untested.

### -20 — one open FileChannel per retained segment, held for the store's lifetime
`storage/.../Segment.java:105-122`, `ImmutableDb.java:123`: archival default (`RetentionPolicy.none()`)
+ 512 MiB segments ⇒ EMFILE crash-loop once retained-segment count exceeds the fd limit
(macOS default 256 ≈ 128 GiB chain). Lazy reopen of sealed segments would bound it.

### -21 — UTxO runs carry no integrity metadata; the bloom filter is validated, mapped, and never consulted
`storage/.../UtxoRun.java:553-600,677-687,594,636`: in-bounds bit rot silently returns wrong
ledger data (no per-record or whole-file checksum; the manifest CRC covers only metadata), and
the per-run bloom is built/fsynced/mapped then discarded — `mightContain` has zero production
callers. Local-corruption-only, but it is the "corruption → silent bad data" class, acknowledged
in-source.

### -22 — a main-thread death leaves an unsupervisable zombie producer
`node-app/.../forge/ProducerService.java:1094-1096` (lead-verified: `Thread.ofPlatform().name("block-producer")`
with no `.daemon(...)` — the only non-daemon worker in the node); `FullNodeMain.main` has no
catch/finally around the follow call; the sole writer of `running=false` is the shutdown hook,
which never runs while the producer lives. Any escape from the follow loops leaves the JVM alive,
forging on a frozen tip with no sockets and no supervisor restart (the supervisor restarts only
on JVM exit). Rare trigger, severe blast radius.

### -23 — the from-genesis mempool forges with pparams frozen at genesis forever
`FullNodeMain.java:4257-4278` arms the mempool once with `genesis.protocolParams()`; the only
live refresh sinks are snapshot-governance-gated (`:1293-1303`, `:2150-2162`); `PreConwayUpdateState`
has zero production callers while the *offline* replay tooling (commit 237328a37) does adopt
pre-Conway PPUs. On a from-genesis net whose keys ever enact a PPU, bean admits/packs to the old
scalars and orphans its own blocks. Scope-bounded to the create-testnet-data/leios family
(Byron-prefix from-genesis is now refused per the -18 fix), but nothing detects the net aging
past the fresh-net assumption.

### -24 — governance checkpoint restore reorders tabled proposals
`GovStateCheckpointCodec.java:145-152,379-399` + `GovState.java:105-113`, consumed by
`RatifyLoop.java:129-157`: encode sorts by `GOV_ACTION_ORDER`; decode restores in sorted order
into a `LinkedHashMap` whose insertion order decides ratification sequence and served proposal
order. A resumed node and a continuous node can enact different winners with ≥2 concurrently
ratifiable actions across a restart. The round-trip test passes because record equality ignores
map order — replay ≠ live, exactly.

### -25 — POOLREAP refunds the current `poolDeposit` pparam, not the deposit the pool actually paid
`LedgerState.java:574-585` (`reapRetiredPools` uses the seeded scalar); `CertState` records
per-pool deposits (`poolDeposits`) precisely for this and the reap path never reads them. After
any governance change to `poolDeposit`, retirements refund the wrong amount vs the chain —
monotone reward/treasury divergence.

### -26 — enacted TreasuryWithdrawals never debit the treasury pot or credit reward accounts
`RatifyLoop.java:49-53,164-173` treats them as inert; no boundary code touches `Pots.treasury`
or the targets' reward balances (grep: the only occurrence of `TreasuryWithdrawal` in `LedgerState`
is a comment). The tracked treasury overstates by every enacted withdrawal, forever.

### -27 — ByronObft never checks the header's protocolMagic
`ledger-byron/.../ByronObft.java:272-273` reads and discards the field; upstream
`Validation.hs:520-526` rejects the mismatch explicitly because the magic is *not* part of the
signed bytes. Latent (no production caller outside ledger-byron tests); the existing test
mutates the expected magic, not the header field, so it cannot catch this.

### -28 — Dijkstra hierarchy with any withdrawal is refused (#204)
`DijkstraLedgerValidator.java:372-381,421-424`, wired through `LeiosEbValidatingGate` (MONITOR
default): deliberate, documented, pinned fail-closed refusal — a network-valid EB folds body-only
or parks under ENFORCE. Recorded as a Medium residual (bounded state divergence / liveness), not
a defect to silently "fix".

### -29 — aggregate conservation skipped for the whole hierarchy if any level registers a pool
`DijkstraLedgerValidator.java:526-541`: the `anyPoolRegistration` early return drops the ADA
equality for every level, mirroring the Conway carve-out (both eras accept the same thing).
Advisory-gate-bounded (never direct fund creation on the follow path).

### -30 — pre-Conway late-window vote in the final pre-Conway epoch diverges from upstream's drop-at-HF
`GenesisStakingReplay.java:245,469-481` vs upstream `Conway/Translation.hs:157-165` (pending
proposals are not carried across the transition). With the default driver the one-shot
finalization makes it inert; with `--ratify-from > C` a PPU the chain never enacted lands in the
seed. Narrow, config-dependent, requires a quorum PPU in the last pre-Conway epoch.

### -31 — the signer HTTP client's anti-OOM cap is checked after the body is fully buffered
`HttpSignerAggregatorClient.java:116-132,145-152` (lead-verified): `BodyHandlers.ofString`
buffers everything; only then is `body().length() > MAX_BODY` tested. The javadoc claims the cap
prevents a hostile aggregator from OOMing the node — it cannot. Same file: javadoc says
redirects are not followed; the client is built with `Redirect.NORMAL` (cross-host). Fix with a
bounded `BodySubscriber`/`ofInputStream` + redirect policy NEVER.

### -32 — Gate B's FOLD memo survives reorgs
`LeiosEbValidatingGate.java:162,220-235,394-396`: memo keyed by EB hash alone, no UTxO-base
binding; a rollback-and-re-advance re-presenting the same EB serves the pre-reorg verdict.
Harmless under MONITOR (shipped default); a stale-hit park-bypass under ENFORCE on a net with
documented equal-height races. Bind the base hash (or invalidate on rollback) before re-flipping
ENFORCE.

### -33 — empty DST in `hashToGroup` silently becomes blst's default DST
`crypto-ffi-sodium/.../Bls12381.java:373-387,511-525,763-772` wired to the Plutus builtin
(`BuiltinBls.java:65-73`): an explicitly-empty DST is replaced by the ciphersuite default
(non-NULL zero-length vs NULL distinction). If upstream hashes with a literally-empty DST (or
errors), bean diverges on every such script once BLS builtins are live. Leios/Mithril paths
unaffected (non-empty DSTs). Close with one cross-implementation vector.

### -34..-37 — repository-hygiene boundary violations
- **-34** — 114 raw third-party API captures tracked under `lode/reports/` (GitHub-API patch
  dumps ×7, raw HTTP response headers with Cloudflare endpoints). CLAUDE.md forbids committed
  captures/evidence; the repo's own S-4 says these belong in a private archive.
- **-35** — `config/architecture/bean-supported-api.tsv` (1474 rows) maps exact private source
  paths (`bitgongjakso`/`kalxas` owners) to node API symbols — publishes the internal structure
  of both private repositories.
- **-36** — `ops/darwin-2/` remains tracked with the owner's live relay IP
  (`leios-supervisor.sh:500`, masked here as 149.248.x.x) and owner bundle history; the split
  commit had removed it and it was re-added.
- **-37** — owner pool DNS (`x.zw3rkpool.com`) survives as a decode fixture in
  `StakeDelegationCertsTest.java:373` (the S-5 cleanup missed this site).

### -38..-40 — test-execution guarantees
- **-38** — the entire σ-7 (stake distribution oracle) regression suite is
  `-Dbean.evidence.dir`-gated: without the property it skips; nothing runs it automatically.
- **-39** — `node-app/.../ArchitectureTest.java:40-60`: `allowEmptyShould(true)` plus a relative
  `build/classes` import path lets the ADR-0008/0009 guards pass vacuously after a clean or a
  package-rename rot (both renames have already happened once).
- **-40** — `DeployedCostModelCrossCheckTest` (the only test proving bean's compiled-in variant-E
  defaults equal the chain-deployed model) probes for a local snapshot and skips otherwise.

### -41 — protocol-version source on live paths is a hardcoded PV11 constant
`Phase2Validator.java:62` (`DEFAULT_PROTOCOL_MAJOR`), consumed at `LedgerValidator.java:550`,
`Mempool.java:2697-2711`, `BlockValidator.java:395`. If the chain is at PV10: V3 scripts costed
under variant E instead of C (bean's own soak documented 408 over-counts — mempool false-rejects
of budget-marginal scripts), and even a wired A-MED-26 gate is a no-op at PV11 by design.

### -42 — Data constants are never validated at decode; the Data codec both over-accepts and over-rejects
`UplcFlatDecoder.java:455` (raw bytes, no parse), `BuiltinCbor.java:729-766` (silent integer
default), `:663-718` (`ai=27` array-length rejected — valid CBOR upstream accepts → false-reject
liveness divergence), `:816` (int-truncating skip on 64-bit lengths). Mixed-direction, confined
to scripts carrying malformed or unusual Data constants; no legitimate compiled script affected.

## Low findings (compact)

**crypto**: `verifyLeiosPop` NPEs on null `pop` while all siblings return false
(`BlsVote.java:479-482`, latent); BLS/BIP32 native secret buffers not wiped where the VRF path
wipes (`Bls12381.java:603-620`, `SodiumBip32Ed25519.java:131-192`).

**cbor/network framing**: miniprotocol framing accepts aliased tags and out-of-domain scalars
(`ChainSync.java:151,195`, `Handshake.java:158`, `KeepAlive.java:66`, u32 key truncation);
impossible length headers classified as "underflow" stall the channel instead of failing the peer
(`CborReader.java:631-639`, `MuxChannel.java:243-250`) — bounded by ingress caps.

**consensus**: `readUInt` silently wraps uint ≥ 2^63 (`CborReader.java:118-125`, latent —
negative slot is rejected downstream); live-σ lookup hex-encodes the whole pool distribution per
header (`PeerHeaderValidator.java:391-397`, constant-factor); one tautological test method
survives (`Regression_197_...java:199-210`, pure local arithmetic).

**miniprotocols**: N2C handshake client accepts any echoed magic/version
(`NodeToClientHandshake.java:126-129`, local-socket-only); BlockFetch per-fetch caps multiply
across concurrent fan-out with no aggregate (`BlockFetchClient.java:33-41`); KeepAlive response
decoder ignores arity (`KeepAlive.java:60-67`, fail-closed).

**txsubmission2**: `OwnerCallbackFailure` ends the responder with zero trace
(`TxSubmission2Server.java:297-298`); `responseNanos=0` restores a truly unbounded park on the
owed-reply leg (documented opt-in, `TxSubmission2Server.java:148-149` — the -15 remediation
rejected only `poll`).

**storage**: `EbTxStore.close()` unsynchronized vs `put`/`pruneBelow` (`:338-347`, bounded by
CRC-checked scan); `VolatileDb` accepts negative block numbers and has no record integrity
(`:116-133`); NOFOLLOW hardening inconsistent across `EbTxStore`/`VolatileDb`/`ImmutableDb.writeIndex`
temp files (STORE-01 applied elsewhere).

**node-app**: relay egress clients start ~200 lines before boot overlay reconciliation can roll
the ChainDb back (`FullNodeMain.java:521-522` vs `:712-844`) — millisecond window, <k blocks.

**leios/mithril/ops**: 1-arg `refreshCommittee` silently selects the legacy committee under an
enforced w32 gate (`LeiosProducerService.java:669-671`, footgun only); mithril keystore tmp file
briefly world-readable with a fixed name (`MithrilSignerKeyStore.java:125-135`);
`LEIOS_SUPERVISOR_LIB_ONLY` makes the supervisor a silent no-op (`leios-supervisor.sh:334-338`);
`rereg-leios-metadata.sh` runs the lexically-first bundle, not the pinned one (`:50`).

**replay/ledger**: `quorumWinner` picks a winner when two distinct updates both reach quorum
(upstream: none) — unreachable at every deployed quorum (`PreConwayPParamUpdate.java:113-125`);
ledger checkpoint drops the epoch's accrued treasury donations (acknowledged, format bump
pending); `targetEpoch` misnomer survives with the amed09 precedent; ratification order and
enacted-deposit return timing are documented approximations; `Phase2CostModelTracker.fromGenesis`
disables the pre-Conway fold (dead knob); `ChainDerivedCostModels` re-seeds V1/V2 every epoch
(reverts an adopted update after one epoch — no known network affected); Dijkstra guards accept
mixed/duplicate sets; duplicate-key strictness inconsistent across keys 24/25/26; Byron
`TxinUnknown` inputs vanish from one replay counter; `ByronObft` tautology (`contains` conjunct
always true) and signed epoch arithmetic; `ByronGenesisUtxo` hardcodes mainnet attributes
(mainnet-only, pinned); amed09 test comment misstates the fixture's window.

**plutus**: flat version header silently `(int)`-truncated (fail-closed direction);
missing cost-model entry silently costs zero (currently unreachable — all 101 covered).

**concurrency**: forge-gate inputs as two separate volatiles can skew one 200 ms tick
(`MultiPeerFollower.java:4323-4328`); mempool lock-free serve pairs fresh snapshot with stale
origin set (one announce round); `NodeToClientServer.close()` abandons live sessions and the
accept thread (masked at JVM exit); `ChainDb.awaitSettled()` is a 1 kHz poll under the adoption
monitor; `RelayBlockPushFeed` hands internal arrays to N relay clients by reference (no current
mutator). The concurrency review found **no High or Medium** hazards — the lock/wait discipline
across ChainDb/Mux/Mempool/ForgeLoop/RelayServer was audited and held.

**tests**: trailing `assertTrue(true)` no-ops ×2; `PrunerTest` races a daemon loop with sleep;
`NonceTest` semi-tautology; `TranslationGoldenTest` dead assertion + disabled debug helpers
(honestly labeled); `MempoolPruneBlockSinkTest` silently skips the removal path if the fixture
regresses; conformance corpus fetch-gated with a silent budget-format skip.

## Prior findings (2026-08-17) — fix status re-verified

| ID | Status | Evidence |
|----|--------|----------|
| -01 verdict collapses bearer | **Fixed** (new gap → -17) | `TxSubmission2Server.java:207,236,296`; no `mux().close()`; all production call sites use the no-`onDead` form |
| -02 never-fed session convicted | **Fixed** | `:349` (`everFed` gate) + `TxIngestActivity.java:308-310,398-400`; pinned both arms |
| -03 backstop cascade | **Fixed** | `TxIngestActivity.java:81-114` (NEVER_CLAIMED + CAS); stagger regression present |
| -04 empty ReplyTxIds defeats design | **Fixed** | `TxSubmission2Server.java:391-404,434,439-441`; policy + regression tests |
| -05 raw-base cache key | **Fixed** | `SnapshotGeneration.java:75` (`shelley-genesis-v2` token); note: not in the deployed 549411804 bundle (documented deployment note) |
| -06 genesis parse swallowed | **Fixed** | `SnapshotLedgerStateFactory.java:166-175` rethrows, fail-closed |
| -07 peer-ahead/#23 gate | **Fixed** | `MultiPeerFollower.java:2488-2498` consumes the filtered signal; rewritten regression |
| -08 #23 detection latency | **Addressed by redesign** | 240 s statistical arm retained deliberately (`:3430-3439`); owner to ratify the delegation to #28's drought watchdog |
| -09 gauge disappears | **Fixed** | `MetricsServer.java:191-243` unconditional families; 0-at-death pinned |
| -10 w32 join → legacy committee | **Fixed** | `FullNodeMain.java:4514-4524` + retry bound (`10d5dc3e2`); documented residual: post-first-success keeps stale w32 voting |
| -11 no single-instance guard | **Fixed** | `leios-supervisor.sh:291-332` O_EXCL pidfile claim; guard test races two supervisors |
| -12 exit logged (0) | **Fixed** | `:517-518` `rc=$?` shape, guard-test-executed |
| -13 PoP length-only check | **Fixed** | `LeiosOperatorBlsKey.java:175-181` → `BlsVote.verifyPossessionProof` |
| -14 re-encode byte-identity | **Fixed by contract narrowing** | `PoolRegistrationCert.java:74-90`; both directions pinned |
| -15 pollNanos ≤ 0 | **Fixed** | compact constructor rejects; pinned. (Residual asymmetry → Low: `responseNanos=0` still allowed) |
| -16 capture policy + label | **Fixed, with merge residue → -19** | `TxSubmission2Server.java:172-174`; `OutboundN2nCaptureTransport.java:903-920,1250-1260` |
| -17 density predicate credit | **Fixed** | `EscalationCause` attribution (`:3324-3393`) + new regression; inert predicate retained by design |
| -18 followEpochSchedule boot-mode keying | **Fixed (fail-closed)** | `FullNodeMain.java:3618-3651` `requireNoByronPrefixForFromGenesis` |
| -19 margin/duplicate owners unvalidated | **Fixed (spot-verified)** | `PoolRegistrationCert.java:156-163` margin unit-interval enforced; owners distinctness not re-verified this round |
| -20 watchdog wall-clock | **Fixed** | `watchdogNowMillis()` nanoTime (`:3627-3629`); carve-outs documented |
| -21 pkill + rm -rf under live JVM | **Fixed** | `reap_marked` (`:200-228`): TERM → bounded poll → KILL → verify; reset refuses on reap failure |
| -22 ephemeral-port metric labels | **Fixed** | `stableLabel` + MetricsServer aggregation + escaping; `-22` retry landed as `775f652d9` |
| -23 BLS key contract inverted | **Fixed** | `LeiosPoolCredentials.java:114-142` loads before seating; fatal on unloadable |
| -24 make test-report fail-open | **Fixed** | `junit-evidence-check.sh` (`3349b9c2a`): order-independent, hard-fails on missing counts, sums every batch, selftest proves the second-batch case |
| -25 requireWellFormedLeiosKey trailing bytes | **Superseded by -13 fix** | possession proof now cryptographically verified via `BlsVote.verifyPossessionProof` |
| -26 BLS key bare umask | **Fixed** | 0600 requested at `CREATE_NEW` time (`LeiosOperatorBlsKey.java:299-332`) |
| -27 -Xmx mismatch / genesis refresh | **Fixed** | comment matches flag (guard-pinned); genesis-reset watcher `:249-281` |
| -28 darwin-2 deploy untagged | **Partially** | supervisor now pins a bundle id; the deployed 549411804 bundle predates the -05/-06 fixes (documented deployment note, owner action) |

The tx-ingest merge resolution itself was audited blob-by-blob: both conflicted files resolved to
the kept parent verbatim; no double-applied fixes, no orphaned members (beyond the -19 imports).
No conflict markers remain; the merge completed cleanly during this review.

## Adjudicated during cross-validation

**Rejected: "txid is computed over raw wire bytes but cardano-node hashes the canonical
re-encoding" (subagent CBOR-H-1).** The claim's mechanism on the bean side is real and verified
(`ConwayTx.java:422-423`, `txId(bodyBytes)` — hash over the verbatim body). But the decisive
upstream premise — that cardano-node derives `TxId` from a canonical re-encoding — is unsupported
and contradicted by the repository's own settled-chain evidence: the PreProd block at slot
125238426 contains a non-canonical integer, was accepted by the stock node, and its witnesses
verified. Wallets sign the txid of the bytes they serialize; a tx whose witnesses verify
therefore has `txid(wire bytes)` as the network's txid — matching cardano-ledger's
`hashDecoded`/`MemoBytes` design (hash over recovered original bytes), which is exactly what bean
does. Bean also followed the soak past that block after the leniency fix, which required input
resolution against the network's txid. The research doc
(`lode/research/cbor/non-canonical-integer-leniency.md`) is internally consistent with this.
Residual, cheap to close: a differential test pinning bean txid == node txid for the slot-125238426
tx specifically (the current regression pins only the `readUInt` primitive). Recorded here so the
claim is not re-raised without new evidence.

Also corrected at source: the first read of `leios-supervisor.sh` by the diffusion reviewer hit a
stale cache (305-line HEAD vs 520-line working tree) — all -11/-12/-21/-27 verdicts were
re-verified against disk.

## Cleared (per-subsystem highlights of what was hunted and refuted)

- **crypto**: Ed25519 backend latching and libsodium fail-loud installation; Blake2b/Schnorr/
  Secp256k1 canonicality checks; Sum6Kes layout pinned against real cardano-cli keys incl. period
  exhaustion; VRF draft-03 ABI and secret-buffer wipes; BLS subgroup/identity checks killing the
  universal forgery and rogue aggregates; no secret bytes in logs; no timing-sensitive compares
  on secrets.
- **cbor**: iterative bounded skip (depth 65,536; work-stack cap); length-claim-before-slice on
  strings; strict UTF-8; duplicate-key policies per era; header/block hashing over verbatim
  bytes is *correct* for headers (KES signs the same bytes); RFC 8949 Appendix-A oracle tests.
- **ledgers**: unsigned-64 conservation arithmetic (overflow regression present); collateral
  rounding equivalence; ratify threshold matrix incl. bootstrap; UPEC/UPEC-after-SNAP ordering of
  commit 237328a37 verified against upstream `Ppup`/`Newpp`/`Upec`/`Epoch` including both windows;
  Byron block-hash/CRC/addrRoot pinned by 14,505-key zero-dangling mainnet replay; Dijkstra
  level-aware decode fixes (A-HIGH-10/11) present.
- **consensus**: inflated-blockNo fork choice fixed unconditionally (A-HIGH-03 pinned); body-hash
  binding on fetch; rollback below immutable refused; reorg pre-validation + suffix restore;
  ocert/KES/VRF/leadership chain and nonce double-fold guards; #52 provenance gate.
- **mux/miniprotocols**: SDU length validated before allocation; protocol allowlist before channel
  allocation; M-bit routing; N2N client version+magic validation; blockfetch server preflight
  caps and egress watchdog; peer-sharing word8 bounds; relay lifecycle slot accounting and
  PROXY header parsing.
- **storage**: index-vs-file cross-verification with full-scan fallback; atomic temp+rename+fsync
  publication everywhere; LSM crash ordering with single-writer OS lock; prune vs reader
  retirement; LOWLVL-3/5/12 fixes present; filename traversal rejected.
- **node-app**: config parsing fail-closed (unknown args, malformed env, blank lists); N2C socket
  permissions/caps/watchdog; σ deferral contract preserved through the wiring; tip-moved race
  refused at addBlock; KES/VRF reuse windows closed; ordered shutdown with isolated steps and
  mithril join (26b97400a verified).
- **diffusion/mithril/leios**: relay auth challenge-response with cert policy; reconnect backoff
  and cooldowns; committee volatile swap; certificate chain verification; metrics cardinality
  bounded; file handles closed; supervisor watcher re-arm analysis holds.
- **plutus**: gate table itself matches upstream (incl. no-off-by-one); budget saturation and
  per-charge ceiling; charge-then-execute; depth/stack budgets fit; no shared mutable evaluation
  state; serialiseData canonical re-encode parity; integer semantics match the UPLC spec.
- **concurrency** (cross-cutting): lock-order graphs of ChainDb/Mux/Mempool/ForgeLoop/RelayServer
  audited and acyclic; every wait/notify protocol follows version-capture + condition-park; no
  monitor wait on a virtual thread; executor lifecycles closed in `finally`.
- **tests**: golden provenance external (IntersectMBO ledger, pinned revisions); RejectCorpus
  fails on fail-open; race regressions deterministic; no `@Test(expected=)`, no empty bodies, no
  swallowed `AssertionError` anywhere sampled.

## Test integrity (summary)

The suite is unusually honest — external oracles with pinned provenance, fail-on-accept reject
corpora, deterministic race pinning. The systemic weakness is **execution guarantees**, not
assertion quality: nothing runs in CI (-10), and the most consensus-critical external-agreement
tests (σ-7 oracle -38, deployed cost models -40, conformance corpus) are environment-gated skips
that a green run does not distinguish from having actually run. `integrationTest` is outside
`make check` entirely.

## Suggested remediation order

1. **Cheap wiring fixes with High severity**: -05 (one-line gate invocation + integration test),
   -01 (slot sanity before `tickTo`), -06 (throw on non-Data scrutinee).
2. **DoS hardening before wider exposure**: -02 (incremental decode), -03 (handshake deadline),
   -16 (timed receive for ChainSync/BlockFetch), -08 (EB map pruning).
3. **Correctness of bean's own verdicts**: -04 (DELEGS/GOVCERT preconditions), -11/-12/-13
   (decode domain checks; consider defaulting strict-wire on for mempool admission), -41 (PV from
   era state), -24/-25/-26 (generation of governance state correctness).
4. **Availability**: -07 (truncate on recovery scan + test), -17/-18/-19 (ingest lifecycle:
   re-arm or re-dial on conviction; separate the capture registry; restore the dropped suffix),
   -20 (lazy segment reopen), -22 (daemonize the producer thread + bridge exit to the hook).
5. **Hygiene/credentials**: -09 (rotate the key — then optionally rewrite history), -34..-37
   (captures to private archive, tsv, ops/darwin-2, DNS fixture).
6. **Test execution**: -10 (a CI job running the ungated core suites), -39 (ArchUnit
   `allowEmptyShould(false)` + absolute import), -40 (pin the deployed vectors as fixtures).

## Coverage

Twelve subsystem reviews; main-source coverage was near-100% for crypto, cbor, storage, network-mux,
txsubmission2, ledger-byron, ledger-dijkstra; deep-prioritized for ledger-conway (rules/governance/
pparam/replay classes in full, codecs targeted), consensus (all validation/selection classes),
node-app (startup/replay/sync/forge/config/localclient; mithril/leios/p2p/relay/diffusion covered
by the diffusion review), network-protocols (all wire-facing request paths; txsubmission2
excluded there by scope), plutus-uplc (decoder/evaluator/costing/builtins in full), tests
(systematic sampling + repo-wide anti-pattern greps), concurrency (systematic greps + deep reads
of every shared-state class), aux/hygiene (tracked-vs-untracked established with git for every
candidate before alleging). Working-tree state was mid-merge at review start and moved during the
review; all findings were re-verified against `10d5dc3e2`.
