# Full-codebase adversarial review — 2026-09-08

**Review history:** the first pass below describes baseline `54d87a7f…`. The [additional depth review](#additional-depth-review--2026-09-08) adds **eight findings: four High and four Medium**, with local controls and separate verification. Sibling panes committed fixes to several first-pass findings during the follow-up. The original 25-entry register is historical evidence, not a claim that all 25 remain open at the latest HEAD. This follow-up does not audit those fixes for closure.

**Reviewed baseline:** `54d87a7f79c6277f0a9a7b3906cdbe2baf9658e7`, plus the nine pre-existing modified/untracked files listed below. This is a review of the working tree, not just the commit.

**Verdict:** the retained node has important validation and state-consistency defects despite a passing unit/property test closure. Most urgent is **A1: multi-peer adoption does not invoke the configured transaction/block ledger validator**. Independent defects affect leadership enforcement, local-forge adoption, protocol-version propagation, governance, script decoding, resource ownership, and test evidence. An enforcing single-peer configuration is not proof that the multi-peer configuration enforces the same rules.

This report is a repository-wide, risk-led assessment with detailed findings and explicit coverage. It is **not an exhaustive line-by-line attestation of every large module**, a formal proof, or a claim that all unlisted code is safe. The small input/crypto/mux/diffusion modules received complete executable-line review; the large node, ledger, storage, and protocol modules received inventory/search coverage and deeper review of critical paths and their callers. The coverage and remaining checks below are part of the conclusion.

## Scope and evidence standard

The scope is the 18 projects in `settings.gradle.kts`, plus build configuration, architecture policy, scripts, CI, conformance tooling, and supporting tests/resources. `CLAUDE.md` and the supplied agent guidance were read. No repository `CONTEXT.md` was found. Ignored sibling remnants such as wallet, sentry, operations, and unrelated application directories are outside the retained artifact family and were not audited. Third-party native library internals were not audited.

The existing Leios edits were included: `EbFoldingBlockSink.java`, `FullNodeMain.java`, `LeiosEbValidatingGate.java`, `LeiosProducerService.java`, `LeiosVoteClosureCheck.java`, `LeiosProducerServiceVoteClosureCheckTest.java`, the new `MissingInputStates.java` and `Regression_gateb_missing_input_states.java`, and `lode/reports/leios-signing-rate.tsv`. Their initial SHA-256 values were recorded outside Git and checked for drift. All eight source/test files remained unchanged at final review; the existing `leios-signing-rate.tsv` changed concurrently during verification and was left untouched. The findings do not depend on that live report's final contents. Review probes use temporary directories. No production source or existing test was edited for this review.

Three specialist passes contributed source review. The lead independently checked the highest-impact caller paths and reran the available local characterization probes. Some specialist turns were interrupted by the execution service; their uncompleted coverage is not represented as completed review. Earlier reports and comments were leads only. An old finding is not considered fixed or still open without a current-source check.

Severity means: **Critical** — a core trust boundary can admit invalid chain state in a supported configuration; **High** — consensus acceptance/rejection, derived ledger state, or sustained node availability is materially wrong; **Medium** — a narrower resource, integrity, operational, or assurance defect; **Low** — bounded diagnostic/API correctness. These are engineering priorities, not CVSS scores. Configuration preconditions are explicit. A local seam reproduction is distinguished from a full transaction, network, or production reproduction.

## Prioritized finding register

There are **25 grouped findings: 1 Critical, 15 High, 7 Medium, and 2 Low**. L6 groups five independent Flat regression cases; L4 groups two missing RATIFY predicates. Counts are work items, not a vulnerability-density metric. They exclude the unresolved leads and the unadjudicated inventory from earlier reports.

| ID | Severity | Problem | Evidence / activation |
|---|---|---|---|
| A1 | Critical | Multi-peer adoption omits ledger validation | Source/caller closure; `--peers` |
| A2 | High | Absent issuer skips leadership ENFORCE | Source; available settled distribution |
| A3 | High | Delayed forge callback applies an orphan | Local real-coordinator/recording-sink probe |
| A4 | High | Forked validator loses enacted protocol major | Local probe; candidate-validation path |
| A5 | High | Governance omits Dijkstra/EB transactions | Source; Dijkstra/Leios state delivery |
| L1 | High | Minimum fee omits script execution-unit charge | Source and pinned ledger rule |
| L2 | High | Explicit zero collateral loses presence | Source and pinned ledger rule |
| L3 | High | Declared treasury value is not compared | Source and pinned ledger rule; valid branch |
| L4 | High | RATIFY omits treasury/committee gates | Source; enactment-enabled path |
| L5 | High | Script wrapper/remainder policy differs | Local helper probe and pinned Plutus rule |
| L6 | High | Flat grammar/domain/limits differ | Five cases; local decoder controls plus pinned rules |
| L7 | High | Dijkstra/EB interval checked without a slot | Source; production EB validation path |
| L8 | High | Script-integrity hash binding is deferred | Explicit known capability gap; source/caller closure |
| W1 | High | Header envelope grammar is not enforced | Source; no full adoption reproduction |
| W2 | High | Leios producer retains all historical EB bodies | Source allocation/lifetime ownership; production EBs |
| W3 | High | CIP fetch response list has no aggregate bound | Source; provisional CIP wire path only |
| A6 | Medium | EB sidecar read bypasses CRC | Local open-store corruption probe |
| W4 | Medium | SDU read deadline cannot interrupt read | Source; transport timeout caveats |
| W5 | Medium | Native scratch retains superseded buffers | Source + JDK lifetime contract; platform workers |
| W6 | Medium | Relay probe exceeds requested deadline | Source; diagnostic/startup probe paths |
| O1 | Medium | JUnit gate accepts incomplete/no-run evidence | Paired local fixtures against the real gate |
| O2 | Medium | Bootstrap retains excessive chain metadata | Source; configured aggregator availability |
| O3 | Medium | Bootstrap body read has no deadline | Source + JDK HTTP stream contract |
| O4 | Low | Cdf long arithmetic overflows | Paired local API probe |
| O5 | Low | Tombstone interpretation overstates reuse | Source; owner's uncommitted diagnostic prose |

## Verification

- `nix develop -c make check GRADLE=gradle` — **PASS**, wall-clock limit 1,800 seconds. Gradle reported `BUILD SUCCESSFUL in 10m 5s`, **91/91 tasks executed**. JUnit: **1,264 XML files/suites, 8,310 tests, 37 skipped, zero failures/errors**. An independent `xml.etree.ElementTree` parse confirmed the totals: **8,273 non-skipped tests**. This includes the dedicated node boot harness and property suite, not `integrationTest`.
- `make conformance-check` — **PASS**, wall-clock limit 180 seconds: manifest fresh at 1,249 findings, 334 vectors well formed, 803 long hex literals structurally checked; the target also ran its reference-script-fee and genesis-hash generators. This checks catalogue/vector structure and the named generators, not all of Bean's behavioral parity with the reference node.
- The policy-check outcome is recorded in the final verification addendum below.
- `/tmp/NodeReviewProbe.java`, compiled by the specialist against the rebuilt project classes and rerun by the lead with JDK 25 — **completed**, demonstrating A3, A4, and A6 below. It uses real chain/coordinator/store classes and a small recording sink; it is not a signed-network-block test.
- `/tmp/bean-ledger-review-probes/LedgerProbe.java`, compiled against project classes and rerun by the lead with JDK 25 — **completed**. Paired controls demonstrate the Flat/string/constructor/wrapper behaviors recorded in the ledger section. These exercise production decoders and the wrapper helper, not a full node-to-node admission exchange.
- Temporary JUnit XML fixtures passed through the real `scripts/test/junit-evidence-check.sh` — reproduced O1. Healthy and failing controls behaved as expected.
- A temporary Java source probe of `Cdf` — reproduced O4, with a normal positive control.

The wrappers used Python `subprocess` with a process-group kill timer and captured full logs in `/tmp/bean-review-*.log`; long builds were not sent through a tail-only pipe. Existing check warnings include a test-source varargs warning and expected-looking shutdown diagnostics from boot fixtures. No failing assertion was inferred solely from those log messages.

`make integration-check` was not run: its closure includes live-network and externally supplied evidence/oracle tests, beyond this local source-and-unit review. No live node, production deployment, credential store, external signing service, or publication target was accessed. A cold artifact proof was not attempted without its accepted external artifact tuple. The smallest next useful checks are local, deterministic regressions for the confirmed findings, then the fixture-backed integration subset with live tests explicitly excluded or provisioned by the owner.

## Node adoption and state

### A1 — Critical: multi-peer following omits ledger validation

**Locations:** `node-app/src/main/java/com/zw3rk/bean/node/FullNodeMain.java:3382`, `:3455`, `:4583`; `node-app/src/main/java/com/zw3rk/bean/node/MultiPeerFollower.java:5046`, `:5097`; `node-app/src/main/java/com/zw3rk/bean/node/NodeBootstrap.java:192`; `node-app/src/main/java/com/zw3rk/bean/node/MultiForkUtxoSink.java:183`, `:436`.

**Evidence.** `FullNodeMain` constructs/configures `BlockValidator`, but passes it only to single-peer `FollowParams.withBlockValidator`. The `followMultiPeer` signature and its configuration do not receive it. Its branch builder checks fetched-block identity, body commitment/size, and configured Conway wire strictness, then creates `ReorgCoordinator.ForkBlock`. `ReorgCoordinator` assumes callers already validated the branch. The composed follow sink contains state applicators/enactors/mempool reconciliation, not a ledger validation stage. `MultiForkUtxoSink` converts bytes to `UtxoBlockDiff` and publishes the resulting fork; that is not a witness, value-conservation, or script check.

**Trigger and impact.** Select `--peers` and adopt a candidate whose header and body commitments pass but whose ranking-block transactions violate a ledger rule. Header integrity does not establish transaction authorization or value conservation. Phase-1/phase-2 enforcement configured on the otherwise unused validator cannot reject this candidate before canonical state changes. This is a source-proven omitted gate; a complete invalid-block network demonstration was not run. A2 is a separate weakening of the header admission boundary, not a prerequisite for A1: even a normally eligible producer must not be trusted to omit ledger validation.

**Remedy.** Validate every candidate branch against isolated state at its common ancestor before canonical publication. Thread the full enacted protocol, certificate, governance, reward, UTxO, and script context across its ordered blocks. Preserve monitor/enforce semantics explicitly, and make missing required validators fail configuration rather than silently select a weaker path. Do not simply run the live-tip validator against a competing ancestor state.

**Regression requirement.** Drive the production multi-peer construction and branch-commit seam. A header/body-consistent branch with a missing witness, unconserved value, or failing script must leave ChainDb and every derived sink unchanged in enforce mode; a corresponding valid branch must adopt. Include a fork with a valid prefix and invalid suffix, protocol enactment within the candidate, and compare the same blocks through single-peer and multi-peer paths.

### A2 — High: a known zero-stake issuer skips ENFORCE leadership checking

**Location:** `node-app/src/main/java/com/zw3rk/bean/node/PeerHeaderValidator.java:403–436`.

The code searches a present distribution for the issuer, then defines `leadershipApplicable = stake != null && currentEpoch <= settledFrontier`. An issuer absent from an available, settled distribution therefore gets `sigma = 0` **and** `checkLeadership = false`, even in ENFORCE. This conflates “distribution unavailable/not settled” with “distribution available and issuer has no stake.” The latter is a definite negative leadership verdict. Self-consistent operational-certificate/KES/VRF checks do not replace eligibility.

This admits headers through the leadership gate that an in-force zero stake should exclude. Candidate selection and body validation must each remain independently sound. The older report's combined permanent header-starvation scenario was not rerun here; this finding establishes the gate error without claiming its exact starvation duration or all of that older scenario.

Preserve the deliberate unsettled-frontier posture, but represent distribution availability separately from issuer membership. Test a settled distribution with an included winning issuer, an included losing issuer, an absent issuer, and a genuinely unavailable distribution, under OFF/MONITOR/ENFORCE. Monitor must report the same definite zero-stake failure that enforce would reject.

### A3 — High: delayed local-forge adoption can fold an orphan into canonical sinks

**Locations:** `node-app/src/main/java/com/zw3rk/bean/node/ProducerWiring.java:384`, `:1963–1977`; `consensus/src/main/java/com/zw3rk/bean/consensus/ForgeLoop.java:1337`; `node-app/src/main/java/com/zw3rk/bean/node/AdoptionSinkCoordinator.java:45`.

ForgeLoop appends the block before the later callback reaches `selfAdoptForged`. That helper blindly applies the supplied point/body; it does not check that the forged hash is still canonical. The adoption lock serializes sink calls, but neither binds append and fold into one transaction nor invalidates a delayed callback after a reorg.

The local probe appended a forge at slot 200, switched the real ChainDb/coordinator to a competing block at slot 190 from their common ancestor, and then invoked the delayed callback. The slot-guarded recording sink advanced to the orphan. Output: `ORPHAN chain-slot=190 sink-slot=200 sink-on-chain=false`. A lower-slot competing tip is relevant because it bypasses the existing slot-only idempotency guards. This demonstrates the ordering failure with real coordinators; full UTxO/governance mutation and an actual concurrent signed forge were not executed.

Use one adoption transaction/generation across canonical selection and derived state, and reject or reconcile stale callbacks under the same serialization boundary. Merely checking membership before taking the sink lock leaves another race. Test the exact delayed-callback schedule with latches and real state sinks, plus the normal still-canonical callback and reorg during callback processing. Verify mempool pruning does not confirm orphan transactions either.

### A4 — High: isolated block validation loses the enacted protocol major

**Locations:** `node-app/src/main/java/com/zw3rk/bean/node/BlockValidator.java:192–209`, `:304–322`, `:344`, `:438`; `node-app/src/main/java/com/zw3rk/bean/node/SinglePeerValidationWindow.java:170`; `node-app/src/main/java/com/zw3rk/bean/node/FullNodeMain.java:1875`.

`forkFor` copies enforcement flags and candidate state but never initializes the returned validator's `enactedProtocolMajor` source. It consequently falls back to the compiled default rather than the candidate's enacted major. The local probe returned `PV live=10 fork=11`. The value is consumed by ledger and script validation, including builtin/language availability, so this is a semantic difference, not just missing telemetry.

This finding applies to single-peer isolated candidate validation when the enacted major differs from the compiled default. In enforce mode it can change admission; in monitor mode it changes the reported verdict. The accessor probe establishes the lost configuration, while the exact downstream acceptance difference still requires the paired script regression below.

Capture the candidate's protocol major alongside the candidate protocol parameters; do not retain a changing live supplier in an isolated fork. Advance both coherently across candidate enactment. Tests must compare fork/live verdicts for a script gated differently at majors 10 and 11, test forks from an older ancestor, and test an enactment within a candidate. A direct accessor test alone would not protect the full behavior.

### A5 — High on Dijkstra/Leios: governance does not follow all applied transactions

**Locations:** `consensus/src/main/java/com/zw3rk/bean/consensus/runtime/GovernanceTracker.java:233–238`; `node-app/src/main/java/com/zw3rk/bean/node/NodeBootstrap.java:209–223`.

`GovernanceTracker.applyBlock` returns for every non-Conway block. The bootstrap composition inserts governance as a plain sibling; UTxO and ledger-state sinks can be EB-fold decorators, but governance does not receive their EB transaction closure. Thus advancing UTxO/certificate state across Dijkstra RBs or certified EBs does not imply that proposal, vote, and delegation state advanced with it. This is an existing era/closure coverage gap, reconfirmed at the current tree.

The confirmed scope is the views derived from `GovernanceTracker` and their consumers: `FullNodeMain.java:1827-1829` wires this tracker into the mempool and block validator. `LedgerAccountingGovernanceState` is a separate implementation; this finding does not assert that every governance representation omits these transitions. Enforcing errors during the ledger-state fold does not deliver the missing governance transaction stream.

Route the exact once-applied transaction stream to all relevant state trackers, preserving work reuse, transaction order, validity decisions, checkpointing, and rollback. Simply replacing `isConway()` with `isConway() || isDijkstra()` is insufficient: the decoder and EB delivery path also differ. Test a Dijkstra RB and a certified EB carrying governance/delegation changes, repeated references, fork rollback/reapply, and snapshot resume parity.

### A6 — Medium: EB sidecar reads do not verify the stored CRC

**Locations:** `storage/src/main/java/com/zw3rk/bean/storage/EbTxStore.java:225–242`; `node-app/src/main/java/com/zw3rk/bean/node/FullNodeMain.java:3708`; `node-app/src/main/java/com/zw3rk/bean/node/leios/LeiosSidecarClosures.java`.

Startup scanning and compaction check record CRCs, but `get` reads fresh disk bytes and calls `decode` without rechecking the checksum. Corruption between startup and use can therefore be returned as a valid closure. The probe stored `[1,2,3]`, altered a payload byte while leaving its CRC untouched, and read `EB corrupted payload returned=[1, 2, 99]` through the open store.

The defect is a local integrity/recovery failure; no claim is made that an ordinary network peer can directly change the sidecar. A changed encoded transaction can remain structurally parseable. Sidecar consumers should not have to rely on the chance that later decoding detects the corruption.

Check CRC over the record before decoding and verify its stored key matches the requested slot/hash. On corruption, return a distinguished error/miss according to the caller's recovery contract and reacquire authenticated bytes. Test fresh reads after bit flips, truncation, concurrent prune/retry, and unchanged valid records. This is a reverified carry-over from the earlier review, not a new discovery.

## Diagnostics, bootstrap, and verification tooling

### O1 — Medium: the JUnit evidence gate can succeed without complete execution evidence

**Locations:** `scripts/test/junit-evidence-check.sh:110–139`, `:173`, `:230`; `scripts/test/junit-evidence-check-test.sh`; root `Makefile:156–172`.

The gate sums the XML `tests` attribute, which includes skipped tests, and only requires that total to exceed zero. It also scans start tags with AWK rather than validating complete XML or requiring evidence in each discovered file. Three temporary fixtures demonstrate false success:

| Input | Actual gate result | Required result |
|---|---|---|
| One declared suite, `tests=1`, `skipped=1` | exit 0; `EXECUTED ... tests=1 skipped=1` | zero non-skipped execution must fail |
| One healthy suite plus one empty `TEST-*.xml` | exit 0; two files but one suite | unreadable/empty evidence must fail |
| Healthy suite plus a second start tag declaring success, with no closing XML | exit 0; both declared test counts included | truncated XML must fail |

Controls: a complete healthy suite passed; a complete suite declaring a failure failed; a start tag missing required count attributes failed. The problem is narrower than “the gate ignores failures,” and this review's real XML was independently parsed to avoid relying on it.

Parse each file as XML, validate complete structure/counts, and report/require `tests - skipped > 0` for the selected closure. Require the expected module/suite coverage as well: one real test is not proof that all configured tasks executed. Keep declared skip reasons, but do not let permission to skip become evidence of execution. Add the three negative fixtures and corresponding healthy controls to the gate self-test.

### O2 — Medium: per-certificate caps do not bound retained certificate-chain memory

**Locations:** `node-app/src/main/java/com/zw3rk/bean/node/mithril/MithrilAggregatorClient.java:55–56`, `:106–121`; `node-app/src/main/java/com/zw3rk/bean/node/SnapshotDownloader.java:106–108`.

Each metadata response may be 64 MiB. `certificateChainRaw` retains every raw response in an `ArrayList` until a genesis terminator, with only a 20,000-certificate count limit. It parses enough metadata to follow `previous_hash`, but neither verifies each link during collection nor tracks visited hashes or aggregate retained bytes. The caller writes the array only after the whole walk returns.

The product of these independent caps permits roughly 1.22 TiB of raw retained data, before parsing overhead. That is a bound calculation, not a measured memory or performance claim. A malfunctioning or hostile configured aggregator can exhaust a normal boot heap far before the count cap. This affects snapshot retrieval; it does not show a cryptographic trust-root bypass or an ordinary consensus peer changing the aggregator URL.

Add a cumulative byte ceiling and cycle detection, and stream bounded chain material to a private temporary artifact instead of retaining all raw certificates. Verify chain continuity as early as practical without treating unauthenticated links as authority. Test repeated predecessor hashes, many individually under-cap certificates exceeding the aggregate limit, a legitimate finite chain, and interrupted cleanup.

### O3 — Medium: Mithril response-header timeouts do not bound body reads

**Locations:** `node-app/src/main/java/com/zw3rk/bean/node/mithril/MithrilAggregatorClient.java:180–214`, `:235–248`; `node-app/src/main/java/com/zw3rk/bean/node/SnapshotDownloader.java:90–108`.

The HTTP request has a timeout, but uses `BodyHandlers.ofInputStream`; the method returns the stream after response headers. The following `InputStream.read` loop has a byte cap but no body deadline or cancel/close watchdog. Archive extraction likewise bounds bytes/entries/ratio, not elapsed read time. The source itself correctly describes the existing timeout as time-to-headers. The [JDK 25 body-handler contract](https://docs.oracle.com/en/java/javase/25/docs/api/java.net.http/java/net/http/HttpResponse.BodyHandlers.html#ofInputStream()) confirms that the full body need not have arrived when the response returns.

A stalled or indefinitely slow permitted endpoint can therefore hold snapshot bootstrap despite staying within byte budgets. No live endpoint was tested. Enforce an overall download deadline and an idle-progress policy with a mechanism that can close/unblock the stream. Test headers delivered promptly followed by a blocked body, slow but permitted progress, cancellation, and normal completion. Merely checking the clock before a blocking read has the same defect as W4.

### O4 — Low: `Cdf` overflows valid long samples

**Location:** `node-observability-api/src/main/java/com/zw3rk/bean/observability/Cdf.java:66–72`, `:145–148`.

The sum and the difference between adjacent samples are evaluated as `long` before conversion. The probe returned mean `-1.0` for `[Long.MAX_VALUE, Long.MAX_VALUE]`, and median approximately `Long.MIN_VALUE` for `[Long.MIN_VALUE, Long.MAX_VALUE]`; the normal control `[2,4]` returned mean `3.0`. This is a generic API/diagnostic defect, not evidence that current routine latency samples reach those extremes.

Use overflow-safe accumulation/interpolation with an explicit precision contract. Test signed extremes, large same-sign values, ordinary positive samples, and singleton/empty inputs. No performance improvement is claimed or proposed without measurement.

### O5 — Low: missing-input diagnostics overstate what a tombstone proves

**Locations:** uncommitted `node-app/src/main/java/com/zw3rk/bean/node/leios/MissingInputStates.java:37–48`; `LeiosProducerService.java:3305–3308`.

The new classifier reports Present/Tombstone/Absent correctly and explicitly warns that Absent does not prove an output never existed. However, its explanatory text says a Tombstone means a legitimate re-reference and a Bean false rejection. A tombstone only proves that the input was consumed in this view; a different conflicting transaction can use that same input. The classifier has no consumed-by transaction identity comparison establishing reuse of the same transaction. The rendered `spent` count is useful evidence, but the stronger conclusion is not supported by it.

Keep the raw classification. Describe `spent` as already consumed, and establish a same-transaction reuse identity before labeling the refusal a false rejection. Add a documentation/characterization example with one true re-reference and one distinct conflicting transaction sharing the spent input. This concerns the interpretation of the owner's uncommitted diagnostics, not an observed changed validation verdict.

## Specialist findings

The following sections integrate the independently reviewed input/network/native and ledger/VM findings. Their source-level conclusions, execution limits, and suggested tests are retained. Findings whose activation is limited to the provisional CIP wire or replay workers must not be generalized to every live-node mode.

### Input, network, diffusion, and native memory


### W1 — High: header validation does not enforce the header envelope grammar

Locations: `consensus/src/main/java/com/zw3rk/bean/consensus/HeaderValidator.java:288-295`; `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/chainsync/BlockHeader.java:270-276`.

`HeaderValidator.readHeaderFields` discards the declared length of `[header_body, kes_signature]`, reads only those two fields, and never requires complete input consumption. `BlockHeader.readPraosFields` captures the entire raw CBOR item, likewise ignores the outer length, and extracts body fields without validating the envelope or consuming the signature. These methods therefore do not reject a three-element outer header that contains a normal body and signature followed by an extra field. This is a grammar failure rather than a cryptographic failure: the verifier's KES input is the captured header body, which is unaffected by an extra outer field, while `BlockHeader.headerHash` hashes the entire captured envelope. The local Dijkstra golden specification explicitly defines two elements (`ledger-dijkstra/src/test/resources/golden/dijkstra.cddl:50`). Nested header-body, VRF-certificate, operational-certificate and protocol-version array lengths are also ignored, increasing the unvalidated structure.

Source-level reachability: `PeerHeaderValidator.forSnapshot` wires HeaderValidator at `node-app/.../PeerHeaderValidator.java:329`. `CandidateFragment.extend:217-221` relies on its injected verifier and records the hash after success. `FetchedBlockVerifier.verify` checks identity/body commitment, but its `BlockView.decode` uses the same `BlockHeader.decodeConway/decodeDijkstra` decoder, so those checks do not themselves restore the missing shape check. The signature remains a check of the body rather than of the outer shape.

Impact established: malformed header envelopes pass the structural stage and are not distinguished by the cryptographic inputs, while their identity bytes differ. A live chain-adoption effect has not been executed or asserted here; owner-level contextual and ledger gates must be covered in the integration regression. Do not describe an experimentally demonstrated chain split.

Remedy: one shared era-aware header parser should enforce the exact envelope, allowed body arity for that era/version, each nested record arity, field widths/domains, and full consumption. Preserve admitted nonminimal integer encodings and the original bytes for hashes. Tests: positive valid Conway and both supported Dijkstra layouts; negative extra/short outer fields, trailing raw bytes, wrong nested arities; exercise validator and fetched-block boundary with the same cases, followed by the owner adoption guard.

### W2 — High: the production Leios store retains every forged EB and its transaction bodies indefinitely

Location: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/leios/LeiosProducerStore.java:64,91-102`.

`publishEb` clones the transaction bodies and inserts every distinct EB into `ebs`. The class has no remove, clear, size, byte-budget, expiry, or slot-retention operation for that map. Draining the offer queue only removes notification records; it never releases the associated body. `markComplete` only changes a flag. Consequently the retained body set grows with all distinct EBs ever published during the process lifetime, regardless of whether they were certified, expired, fetched, or mirrored elsewhere.

This is on the production path: `FullNodeMain.buildLeiosProducerService:5470` supplies a new store; `LeiosProducerService.prepareOverflow:2726` calls `notifier.forgeFrom`; `LeiosProducerNotifier.forgeFrom:188` publishes the EB. `LeiosProducerService.mirrorForgedEbToDemo:3349` reads its transaction bodies into the separately managed demo store, without releasing the original store entry. The reservation state in the notifier is bounded, but its expiry/abort does not prune this different storage owner. The legacy `onForgeTick:2199` also publishes through this notifier.

Impact: sustained legitimate Leios production with distinct closures accumulates historical transaction bytes in heap until restart or exhaustion. No special invalid transaction or peer privilege is needed. The offer and vote deques are also unbounded, but the body-map retention alone establishes the defect regardless of notification consumption. No production growth rate was measured, so none is estimated.

Remedy: explicit slot/certification/rollback-aware retention with entry and byte ceilings; prune the CIP copy after safe mirroring or retain a bounded common body owner. Bound notification backlog separately. Tests: publish beyond retention with distinct EBs, expire/certify them, assert bytes and entry count settle while live references remain fetchable; exercise demo mirroring and aborted announcements.

### W3 — High when the CIP Leios fetch path is enabled: response collection is unbounded across messages

Location: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/leios/LeiosFetchClient.java:58-70`.

`fetchBlocks` appends every received `Block` to an ArrayList until `NoMoreBlocks`. It has neither a response-count limit tied to `ebHashes`, a cumulative byte budget, nor request-hash/deduplication validation during collection. Its timeout is restarted for each message, and the mux cap bounds only buffered undecoded bytes. Neither guard limits objects already retained in `blocks`. The protocol's own class documentation says one response per requested EB, but the client does not enforce this.

Source reachability: `node-app/.../leios/LeiosFollow.java:122` requests one EB and waits for this list; `network-protocols/.../api/LeiosObservationSession.java:564` invokes it for a batch. The observation session checks that each block was requested only after collection has completed, which is too late to protect collection memory. The ordinary BlockFetch client has explicit count, byte, and cross-session budget checks that this client lacks.

Impact: an upstream that continues delivering individually valid response messages can retain an unbounded number of decoded EBs/transaction bodies and prevent the operation returning. This is specifically the CIP-wire LeiosFetch path, whose own docs say pre-freeze/loopback tested; it must not be reported as the active demo-wire 18/19 fetch implementation. No live traffic was generated.

Remedy: validate a reply's hash and uniqueness before appending; allow at most the requested EB count; enforce cumulative and shared in-flight byte budgets. Ensure teardown happens on the first excess/unrequested reply. Tests: valid partial and complete batches, duplicate and unrelated EB, one extra response, aggregate bytes past budget, slow but bounded valid replies.

### W4 — Medium: StreamBearer's claimed absolute read deadline cannot interrupt the blocking read

Location: `network-mux/src/main/java/com/zw3rk/bean/network/mux/StreamBearer.java:63-79,95-97`.

The 60-second deadline is checked only before calling `InputStream.read`. If that call blocks beyond the deadline, no watchdog or remaining-time socket timeout interrupts it. If the final bytes arrive after the deadline, `read += n` can exit the loop without any deadline check, so the late frame even succeeds. Default outbound sockets use a 135-second read timeout (`Mux.java:206`); RelayServer changes inbound sockets to 300 seconds (`RelayServer.java:972`). Thus the advertised 60-second ceiling is not the actual blocking bound. N2C wraps socket-channel streams in StreamBearer (`NodeToClientSession.java:147`) without a TCP SO_TIMEOUT at this boundary.

There is a second inconsistency in the same implementation: it starts the clock before any frame byte has arrived. After a legitimate idle period over 60 seconds, delivery of a partial header can be rejected on the next iteration, while delivery of all header bytes in one read succeeds. This makes the decision depend on read fragmentation. Whether a given production session permits that idle period depends on its KeepAlive/agency policy; no observed field incident is claimed.

The regression `network-mux/src/test/.../Regression_ar404_bearer_per_sdu_deadline.java` uses an immediate-return one-byte InputStream and a 1 ns deadline. It proves that the pre-read check can fire; it does not test a blocking read or a late complete read.

Remedy: distinguish idle wait from an in-progress SDU deadline and enforce the remaining budget at the transport or with a watchdog capable of closing/unblocking the read. Test with controllable blocking streams/sockets, a late final chunk, and idle-then-fragmented normal delivery. Preserve independent agency time limits.


### W5 — Medium: platform-thread Ed25519 scratch retains every superseded message buffer

Location: `crypto-ffi-sodium/src/main/java/com/zw3rk/bean/crypto/sodium/SodiumEd25519.java:87-104` (allocation owner); `:128-129` (platform-thread use).

`Scratch` owns one `Arena.ofAuto()` and a message buffer. Each new maximum message length allocates a new exact-sized native segment in that same arena and drops only the previous segment reference. The ThreadLocal keeps the arena reachable for the lifetime of the platform thread. An automatic arena releases its regions together once the arena and its segments are unreachable; dropping the old segment variable does not free its allocation while that arena is live. This lifecycle follows the official [JDK Arena contract](https://docs.oracle.com/en/java/javase/25/docs/api/java.base/java/lang/foreign/Arena.html).

The retained native bytes are therefore the sum of successive record message sizes, rather than the current maximum. Repeated calls with unchanged size do not grow it. Virtual-thread calls use a fresh confined arena and are outside this finding. This is not an allegation of a measured production memory incident or a change to cryptographic correctness.

A concrete supported application path exists: `GenesisReplayMain.java:162` installs the sodium backend; `Phase2GenesisSoak.java:505-518` creates persistent platform workers and `:832` evaluates scripts on them; `plutus-uplc/.../BuiltinCrypto.java:104-109` passes the script's variable-length byte string to `Ed25519.verifyOrThrow`. Phase-2 replay therefore exposes more than the fixed 32/64-byte transaction/header signature messages. Live-node platform ownership for variable-size script messages was not fully traced, so do not claim that every live verification path has this retention behavior.

Remedy: separate message-buffer lifetime from permanent key/signature scratch. Release/replace a closeable message arena on growth, or use independently reclaimable message arenas without retaining old allocation owners; preserve thread confinement. If choosing geometric capacity growth, explicitly account for the arena's retained old allocations and define a maximum retained budget. Tests: a sequence of increasing message lengths on one platform worker, equivalent constant-size sequence, and virtual-thread calls; use an allocation/lifetime seam to assert old buffers are released instead of relying on a timing-sensitive GC/RSS assertion. Verify all signature verdicts remain identical.

### W6 — Medium: relay health probes ignore the requested exchange and startup deadlines

Location: `node-diffusion/src/main/java/com/zw3rk/bean/node/relay/RelayHealthCheck.java:141-162`; related `RelayProducerHealthGate.java:53-56,89-110`.

The `probe` API expressly says its `timeout` bounds the whole exchange (`:110-113`), but only TCP connect receives it. The handshake uses `HandshakeClient.DEFAULT_RESPONSE_TIMEOUT_NANOS` (60 seconds), and the subsequent ChainSync intersect uses `ChainSyncClient.DEFAULT_AGENCY_TIMEOUT_NANOS` (another 60 seconds). A quick TCP accept followed by a stalled handshake therefore uses 60 seconds even if the caller requested an 8-second exchange. A delayed handshake followed by delayed intersection can consume both fixed budgets.

This is used by production diagnostics at `FullNodeMain.java:3196-3202`, which supplies 8 seconds. The producer startup gate at `RelayClientWiring.java:195-215` supplies at most 8 seconds per probe and logs a configured startup ceiling. The gate probes fanouts serially and checks its startup deadline only after the entire check; it even returns a successful check before checking whether that deadline elapsed. Consequently unresponsive configured endpoints delay diagnostics and keep the producer waiting beyond its configured startup limit. This is a bounded operational liveness bug per individual handshake/intersection, not an asserted indefinite remote takeover or validation bypass.

Remedy: compute one monotonic deadline for the whole probe, pass remaining time to handshake/intersection and ensure connection/DNS cancellation fits the same budget. The startup gate should cap each probe and poll sleep by its own remaining budget and decide explicitly whether success after the deadline is admissible. Tests: local controlled transport with quick connect/slow handshake, quick handshake/slow intersect, serial fanouts, and healthy responses inside the budget. Keep these local and deterministic; no live-system testing is required.


## Ledger and UPLC parity


Upstream files were downloaded with Python `urllib.request` from `raw.githubusercontent.com/IntersectMBO`, with finite request timeouts, into `/tmp/bean-review-upstream`. GitHub's API resolved Plutus tag `1.67.0.0` to `48e9bf08f439e7223de713b5b71696fcd81cffc3`, and ledger `9edd1c66` to `9edd1c664054803348e5f9edfa13529e4e844284`. The latter is also `ledger-dijkstra/.../PinnedCddl.java:61`. The repo's builtin-availability resource instead pins Plutus `252301cbb76fab8b764f26338e9c0682275b05a4`; this difference was not silently ignored: `SerialisedScript.hs` is byte-identical between both Plutus revisions, and both `Versions.hs` revisions specify the same PV11 header/constructor limits. Remaining Plutus findings below use the selected immutable 1.67.0.0 revision. No moving branch was used as the oracle.


### L1 — High: minimum-fee enforcement omits the declared execution-unit charge

Bean: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ProtocolParams.java:344-358`; `LedgerValidator.java:921-948`. `minFee` adds only linear size and reference-script fees. Its signature cannot receive redeemers/execution units. `requireMinFee` directly uses that result. The block path calls it at `LedgerValidator.java:503`; mempool uses `requireFeeAndSize` at `Mempool.java:4329`. Execution-unit caps at `LedgerValidator.java:1102-1150` do not add their price to the fee.

Pinned rule: [Alonzo Tx.hs, lines 375-394](https://github.com/IntersectMBO/cardano-ledger/blob/9edd1c664054803348e5f9edfa13529e4e844284/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Tx.hs#L375) adds `txscriptfee` over the sum of all declared redeemer execution units. [ExUnits.hs, lines 185-190](https://github.com/IntersectMBO/cardano-ledger/blob/9edd1c664054803348e5f9edfa13529e4e844284/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/ExUnits.hs#L185) takes the ceiling of the combined rational memory and step price.

Established mismatch: a fee above Bean's size/reference minimum but below that minimum plus the declared script charge passes this fee check. Nonzero execution prices are already modeled in ProtocolParams. Actual script consumption is not the fee basis.

Remedy/tests: pass the witness redeemer totals into the shared fee check; accumulate exact integers/rationals and round the combined script charge once. Check zero redeemers, nonzero prices, fractional rounding, declared versus actually consumed budgets, multiple redeemers, and fee exactly at/below the resulting minimum in mempool and both block validity branches.

### L2 — High: explicit zero total collateral is treated as an absent field

Bean: `ConwayTx.java:327` initializes total collateral to zero; `:436-444` assigns key 17 without retaining presence. `LedgerValidator.java:790-813` compares declared total against collected collateral only when `collateral.total() != 0`.

Pinned rule: [Babbage Utxo.hs, lines 295-300](https://github.com/IntersectMBO/cardano-ledger/blob/9edd1c664054803348e5f9edfa13529e4e844284/eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs#L295) skips equality only for `SNothing`; `SJust 0` must equal the collected balance.

The local comment at `LedgerValidator.java:696-702` claims the residue is unreachable with positive fees. That reasoning reverses the missing check: a **positive** collected balance can satisfy the minimum collateral percentage while the submitted total is explicitly zero. Bean skips equality; upstream rejects the mismatch. A minimum-collateral check does not reconstruct field presence.

Remedy/tests: preserve absent versus present-zero through decode and Transaction.Collateral; check equality for every present value. Test omitted total with sufficient positive collateral (accepted), explicit zero with that same balance (rejected), matching positive total, and zero-balance cases under appropriate zero-fee/percentage fixtures.

### L3 — High: modeled current_treasury_value is not compared with ledger treasury

Bean: `ConwayTx.java:456-473` preserves key 21 and rejects values outside the signed model; `Transaction.java:51` carries it; `ScriptContextBuilder.java:842` exposes it to scripts. The inspected `LedgerValidator` block/admission rule sequences never compare it with the actual treasury, and the validator has no treasury-state input. Repository-wide production references lead to decoding, indexing, contexts, and failure serialization, not a comparison. `TreasuryValueMismatch` is implemented as a wire error type but is not emitted by the validation path.

Pinned rule: [Conway Ledger.hs, lines 360-364 and 442-454](https://github.com/IntersectMBO/cardano-ledger/blob/9edd1c664054803348e5f9edfa13529e4e844284/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs#L442) requires equality when the field is present, on the `IsValid True` branch. The codec's large-value rejection covers only values no legal treasury could match; ordinary in-range mismatches remain unchecked.

Remedy/tests: supply the pinned chain-account treasury to the Conway LEDGER-level validation context, including mempool snapshots, and compare before applying valid transactions. Preserve upstream's valid/invalid branch distinction. Test absent, exact match, in-range mismatch, and state changes across epoch boundaries. Source-level omission confirmed; no end-to-end adoption test was executed.

### L4 — High: RATIFY omits treasury and committee-term gates

Bean: `RatifyLoop.java:140-162` accepts based on delay, previous-action chain, and voting thresholds. Its scope comment explicitly treats `validCommitteeTerm` and `withdrawalCanWithdraw` as satisfied. `GovernanceEnactment.java:149` uses this fold. The outcome is no longer merely a pparam projection: `api/LedgerAccountingGovernanceState.java:381-401` returns deposits/removes enacted actions and applies withdrawals; `:627-645` installs new committee member terms. `LedgerState.java:2004-2032` subtracts an enacted withdrawal total without checking it against the available treasury.

Activation matters: recurring RATIFY in `FullNodeMain.java:1855-1862` applies candidate enactment only with `cardano.bean.ratify.enact=true`; otherwise it monitors. The treasury/committee mutations above belong to the accounting-provider governance-state path (`api/LedgerAccountingProvider.java:662`). They are not a demonstration that the default FullNodeMain configuration mutates its treasury through that same path. The finding concerns RATIFY verdicts and enabled enactment/accounting parity.

Pinned rule: [Conway Ratify.hs, lines 337-341](https://github.com/IntersectMBO/cardano-ledger/blob/9edd1c664054803348e5f9edfa13529e4e844284/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ratify.hs#L337) requires both gates. Lines 292-295 compare withdrawal total with the in-flight treasury; lines 369-382 limit proposed committee expiry by the current ratification epoch plus the active maximum term.

Established mismatch: sufficiently voted withdrawals above the remaining treasury and committee updates beyond the allowed term are marked enacted in Bean. A wrongly enacted delaying committee action can also defer later proposals; the omission is not restricted to a harmless unused action record.

Remedy/tests: thread the complete evolving enact state through RATIFY, including remaining treasury and active committee term limit; debit its ratification treasury as each withdrawal enacts. Test exact/over-available totals, two individually affordable withdrawals whose combined sum is too large, exact/one-epoch-over committee term, and the resulting enacted/carry/delay sets. Use the correct ratification epoch rather than the entering boundary epoch.

### L5 — High: recursive script-wrapper peeling differs from the pinned ledger deserializer

Bean: `Phase2Validator.java:738-763` accepts raw Flat and recursively removes any number of whole-buffer CBOR byte-string wrappers. At `:170`, this receives witness script content: `ConwayTx.java:1354-1378` already removed the witness-list item's byte-string container. Thus these are additional wrappers inside the serialized script, not the transaction witness container itself.

Pinned rule: [SerialiseViaFlat.hs, lines 28-32](https://github.com/IntersectMBO/plutus/blob/48e9bf08f439e7223de713b5b71696fcd81cffc3/plutus-core/plutus-core/src/Codec/Extras/SerialiseViaFlat.hs#L28) decodes exactly one CBOR byte string and decodes its contents as Flat. [SerialisedScript.hs, lines 254-272](https://github.com/IntersectMBO/plutus/blob/48e9bf08f439e7223de713b5b71696fcd81cffc3/plutus-ledger-api/src/PlutusLedgerApi/Common/SerialisedScript.hs#L254) tolerates **outer CBOR remainder** for PlutusV1 and V2 and rejects it for V3. That is separate from Flat-internal remainder, which the Flat decoder rejects for all languages.

Two distinct mismatches: raw or multiply wrapped script content is accepted by Bean's peeling helper although the ledger expects one wrapper; a valid one-wrapper V1/V2 serialized script with outer trailing bytes is not peeled by Bean's whole-buffer test and instead fails as raw Flat. The local claim that single/double wrapping both occur must count the witness container separately and cannot replace this exact boundary contract.

Remedy/tests: separate tooling normalization from ledger script deserialization. At the ledger boundary decode one wrapper, apply the language-specific outer-remainder policy, then perform strict Flat decoding. Matrix: raw, one, two and more wrappers; V1/V2/V3 outer remainder; inner Flat remainder; definite/indefinite CBOR according to the pinned CBOR decoder. Assert phase-1 deserialize failures separately from evaluation failures.

### L6 — High: Flat constants and structural bounds diverge in both acceptance directions

All locations below are in `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/UplcFlatDecoder.java`; each is a separate regression case under one deserializer-parity finding.

| Case | Bean source and established difference | Pinned oracle and remedial tests |
|---|---|---|
| Integer literal cap | `:117-125,248-270` stops at 586 seven-bit groups. The documented 4096-bit bound actually permits up to 4102 payload bits, but rejects further groups regardless of available script bytes. The comment conflates the BLS scalar-input limit with the general Integer constant domain. | `Flat/Instances/Base.hs:471-476` and `Flat/Decoder/Strict.hs:109-114,242-264` decode arbitrary Natural/Integer limbs with no such bit cap. Keep input/resource bounds at the correct admission boundary and avoid a new consensus literal limit. Test larger valid integer constants, boundary group counts, and genuine truncated integers. |
| Malformed UTF-8 | `:525-527` uses Java's replacement-decoding String constructor, so malformed bytes become replacement characters. | `Flat/Decoder/Strict.hs:293-299` uses `decodeUtf8'` and fails on malformed input. Use a decoder with REPORT error actions. Test valid multi-byte Unicode and malformed/truncated/overlong byte sequences at deserialization, including unused constants. |
| Filler | `:302-316` skips remaining bits/filler byte without reading them and can accept an absent filler at aligned EOF; `:567-573` similarly skips string alignment bits. | `Flat/Filler.hs:77-81`, `Flat/Decoder/Strict.hs:301-318`, and `Flat/Decoder/Run.hs:18-24` actually decode a zero-bit run terminated by one and require final consumption. Parse filler bits, do not merely advance a cursor. Test missing terminator, early terminator, missing aligned filler, valid padding, and byte-string alignment. Do not assume all upstream-accepted filler encodings are necessarily the encoder's shortest form. |
| PV11 constructor/type limits | `:405-409,461-475,666-672` bounds type tags only at 100000 and has no 1024-field constructor cap or PV-sensitive 32-node type-header cap. | `Common/Versions.hs:375-383` sets header=32 and constructor fields=1024 at PV11+, unbounded before; `Common/SerialisedScript.hs:199-232` applies both checks. Mirror these protocol-specific predicates. Test 1024/1025 fields and constant type sizes32/33 at PV10 versus PV11, with language/version availability held valid. |
| BLS constants | `:541-543` constructs G1/G2/MlResult constants from byte strings with no prohibition. | `Crypto/BLS12_381/G1.hs:75-79`, `G2.hs:62-66`, and `Pairing.hs:45-47` explicitly fail Flat decoding for those value types. Reject serialized BLS literal values; valid programs must obtain values through builtins. Test all three direct constants and constants nested in nonempty lists/pairs; retain valid builtin-created BLS values and valid empty typed containers where upstream admits them. |

Primary Flat sources: [strict primitives](https://github.com/IntersectMBO/plutus/blob/48e9bf08f439e7223de713b5b71696fcd81cffc3/plutus-core/flat/src/PlutusCore/Flat/Decoder/Strict.hs), [PV bounds](https://github.com/IntersectMBO/plutus/blob/48e9bf08f439e7223de713b5b71696fcd81cffc3/plutus-ledger-api/src/PlutusLedgerApi/Common/Versions.hs#L375), [G1 literal prohibition](https://github.com/IntersectMBO/plutus/blob/48e9bf08f439e7223de713b5b71696fcd81cffc3/plutus-core/plutus-core/src/PlutusCore/Crypto/BLS12_381/G1.hs#L75). The local 64-byte historical constant comment in upstream SerialisedScript is not used as evidence for a global Integer limit: the actual pinned checkConstant implementation checks type-header size, not literal byte size.

The ledger routes decode through `Phase2Validator.java:168-170` and catches all failures as redeemer evaluation failure at `:200-218`. Upstream calls deserialization in phase 1 (`SerialisedScript.hs:241-243`). Full correction should therefore restore both accepted syntax and error phase; do not assume that converting malformed scripts to an `is_valid=false` result is equivalent to rejecting the transaction before phase 2. No full transaction outcome was executed in this pass.

### L7 — High: Dijkstra/EB validation never checks the current slot against validity bounds

Bean: `ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/DijkstraLedgerValidator.java:313-345` receives no slot; it invokes `requireFeeAndSize` and `applyTransaction`, neither of which checks current-slot validity. The subtransaction helper at `:757-769` also lacks a slot. `validateDirectDepositsAndIntervals` concerns **account balance intervals**, not transaction validity intervals. The projection retains the transaction interval at `:1047`, so this is not a decoder omission.

Caller: `node-app/src/main/java/com/zw3rk/bean/node/localclient/LedgerHandleTxApplier.java:184-225` has a `slot` but only uses it to label the resulting handle at225, after slot-free validation at205. It is wired from `LeiosEbValidatingGate.java:367-380` with the announce slot. No current-slot check appears in this inspected closure path.

Pinned rule: [Dijkstra Utxo.hs, lines 344-353](https://github.com/IntersectMBO/cardano-ledger/blob/9edd1c664054803348e5f9edfa13529e4e844284/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxo.hs#L344) calls `validateOutsideValidityIntervalUTxO slot txBody`.

Remedy/tests: make the validation slot mandatory in the production Dijkstra/EB path and apply the pinned interval rule at the proper hierarchy level before any mutation. Test lower-bound equality, just before it, upper-bound equality, just below it, and omitted bounds through the actual EB gate. Confirm the Leios policy's intended validation slot when introducing the API; do not silently substitute wall clock for the supplied announce/context slot.

### L8 — High, explicitly deferred capability: script_data_hash is not enforced

Bean: `ConwayTx.java:413` discards key11 from the modeled transaction. `ConwayTx.scriptDataHash:151-163` extracts it, but production usage is `api/LedgerIndexingProjection.java:298`, an indexing path. Repository-wide callers of `ScriptIntegrity.scriptDataHash` and its language-view builder are unit tests; no live match against the supplied hash was found. This is additionally established by `StrictWireValidation.java:35-39`, which explicitly excludes the rule, and `node-app/.../DeferredRules.java:49-56`, which records the deferred live match. A hash helper and serialized failure type do not constitute validation coverage.

Pinned rule: [Alonzo Utxow.hs, lines 266-286](https://github.com/IntersectMBO/cardano-ledger/blob/9edd1c664054803348e5f9edfa13529e4e844284/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxow.hs#L266) compares supplied and computed optional script-integrity hashes; Conway routes to the Babbage UTXOW transition (`Conway/Rules/Utxow.hs:195`), which invokes that check at `Babbage/Rules/Utxow.hs:377-379`. Thus a changed redeemer/datum/language-view commitment is not bound by the existing Bean admission check even though the transaction body's own signature is verified.

Remedy/tests: retain exact original redeemer/datum bytes plus the supplied optional hash and resolve authoritative active language views, then compare the optional hashes at the phase-1 boundary for every applicable transaction. Test matched/mismatched hashes, missing/unexpected hash, changed redeemer data or declared budget, datum changes, language/cost-model changes, and relevant PV-specific failure forms. This is a known declared incompleteness, not a newly hidden implementation regression; it remains material to any claim of complete validation.


### Decoder probe results and their limits

The lead reran the existing temporary `LedgerProbe` after the full build. Results:

| Case | Bean result |
|---|---|
| Valid unit program | accepted |
| Same unit, removed final filler terminator | accepted |
| Valid string | accepted |
| String changed to malformed UTF-8 | accepted |
| Integer literal `2^4095` | accepted |
| Integer literal `2^5000` | rejected by the natural-number cap |
| Constructor with 1024 / 1025 fields | both accepted |
| One / two additional script CBOR wrappers, V3 | both accepted by peel-plus-decode |
| One wrapper followed by outer remainder, V2 | rejected by peel-plus-decode |

The script helper/decoder observations agree with L5/L6's source analysis. The probe does not claim that a bare constant or constructor is a successful validator, and does not test all reference-node failure phases. Regression fixes must also cover an otherwise valid script context and upstream phase-1/phase-2 placement. The BLS literal case and type-header-node boundary were source-verified, not exercised by this probe.

The temporary probes can be rerun in this review workspace with the pinned JDK path shown by the full check (or `java` inside `nix develop`):

```sh
java -cp "$(cat /tmp/bean-ledger-review-probes/classpath.txt):/tmp/bean-ledger-review-probes" LedgerProbe
java -cp "$(cat /tmp/bean-review-cp):/tmp/bean-review-probe" com.zw3rk.bean.node.NodeReviewProbe
java --class-path node-observability-api/build/classes/java/main /tmp/BeanReviewCdf.java
```

Those classpath/probe artifacts are temporary and are not part of the source deliverable. The observations, exact source boundaries, and required paired regressions are retained here so loss of temporary files does not turn the report into an unsupported reproduction recipe.

## Module coverage and independently parsed test counts

Production lines include comments and blanks; counts below use tracked Java/C/headers/Kotlin in `src/main` at the reviewed baseline. The untracked `MissingInputStates.java` is additional and was reviewed separately. The Rust ABI shim was reviewed separately. “Non-skipped” is a test result count, not unique properties or percent code coverage.

| Module | Production files / lines | Non-skipped tests | Skipped | Review depth |
|---|---:|---:|---:|---|
| `bean-platform` | 0 / 0 | 0 | 0 | BOM/dependency policy review; no production Java |
| `benchmark` | 10 / 2,176 | 13 | 0 | Harness/invocation and test review; no performance claims |
| `cbor` | 8 / 1,813 | 128 | 0 | Complete executable-line review; malformed-input boundaries |
| `consensus` | 68 / 15,734 | 580 | 0 | Header/fork-choice and runtime state-delivery paths; large-module sampling |
| `crypto` | 14 / 1,568 | 107 | 0 | Complete executable-line review |
| `crypto-ffi-sodium` | 8 / 2,475 | 70 | 5 | Complete Java executable-line and Rust ABI review; no library-internal audit |
| `ledger-byron` | 9 / 1,688 | 62 | 0 | Historical replay/delegation source review and unit tests; no chain replay |
| `ledger-conway` | 122 / 49,610 | 1,408 | 11 | Validation/fees/collateral/governance/script boundaries; large-module sampling |
| `ledger-dijkstra` | 13 / 3,112 | 137 | 0 | Validator/Conway projection/EB application review; deferred-feature contracts |
| `network-mux` | 9 / 2,137 | 65 | 0 | Complete executable-line review |
| `network-protocols` | 155 / 28,732 | 901 | 0 | Ingress/headers/fetch/handshake/Leios/relay paths; many codecs sampled |
| `node-app` | 241 / 75,811 | 2,562 | 18 | Production configuration, adoption/reorg/forge/Leios/mempool/bootstrap; large-module sampling |
| `node-diagnostics` | 30 / 8,787 | 225 | 0 | Mithril trust chain, snapshot/checkpoint, JSON/cost-model source paths |
| `node-diffusion` | 27 / 4,498 | 41 | 0 | Complete executable-line review |
| `node-observability-api` | 8 / 567 | 17 | 0 | API/logging/statistics review; Cdf paired probe |
| `plutus-uplc` | 25 / 10,088 | 1,512 | 3 | Decoder, language gates, evaluator/builtin seams and pinned parity; no exhaustive builtin proof |
| `storage` | 29 / 11,867 | 445 | 0 | Chain/reorg/EB CRC and persistence/snapshot ownership paths; not all crash schedules |
| `testkit` | 3 / 356 | 0 | 0 | Fixture/reject-harness review; no own test source set |

Cross-cutting review covered root/Gradle/Nix configuration, immutable artifact resolution/provenance, publication/staging guards, CI runner preflight and suite wiring, policy fixtures, JUnit evidence parsing, and conformance generator wiring. No live CI run or hosted-runner inventory was inspected. The checked-in workflow itself does not provision its declared Nix/gitleaks requirements; a successful static runner-contract fixture does not prove those hosted jobs are operational.

Positive controls inspected include bounded CBOR primitives, defensive byte copies, native width/lifetime guards, mux per-channel framing/ingress caps, archive traversal/symlink checks, snapshot selected-pair digest binding, pinned Mithril trust roots, and dependency ledger checks. These observations describe specific controls, not a blanket clean bill for their modules.

## Remaining review limits and remediation order

1. Close A1 before treating multi-peer following as an enforcing validator. Preserve candidate-state isolation and add end-to-end construction-site tests.
2. Close A2–A4 and the header grammar gap. Check canonical chain and all derived state as one invariant, not only individual method returns.
3. Close ledger/script parity gaps against pinned upstream behavior. Hardening must not narrow or widen the consensus acceptance set. In particular, “large,” “noncanonical,” or “unusual” is not sufficient grounds to reject a value the reference node accepts.
4. Complete governance delivery across Dijkstra and certified EB work reuse before using those state trackers as authoritative inputs to enactment or voting.
5. Add retention/deadline/CRC tests at the resource owner, then repair the JUnit evidence gate. Keep byte bounds, count bounds, time bounds, and aggregate ownership distinct.

The larger peer governor/DNS lifecycle, every mini-protocol state transition, complete historical Byron/era replay, all reward/governance transition combinations, crash schedules across every storage file, and full native ABI/cryptographic cross-library behavior are not exhaustively proven by this review. Broad tests and searches cover these families, but they do not substitute for dedicated model checking, fuzzing, differential replay, fault injection, and multi-process tests. No CPU performance finding is based merely on call counts; native allocation ownership and explicit storage/list bounds are reported without inventing production rates.

Earlier findings not expressly reverified here remain **unadjudicated**, not closed. In particular, the entire eighth-pass count/table must not be added to this report's totals. Some current parser/integrity issues overlap old reports; each current conclusion stands on the source and tests identified here.

The initial dirty Leios changes chiefly add diagnostic detail. Their passing tests do not close the separate vote-time work-reuse/base-state questions. A spent-input tally cannot establish those answers. Likewise, the intentional policy of folding a certified closure on certificate authority is not called a bug merely because a monitor disagrees; the consistency of that policy across all state consumers is the relevant property.

The repository's static readiness strings describe the retained ownership/policy boundary. They must not be read as a result of this correctness/security review or as a production consensus-readiness certificate.

## Final verification addendum

- `nix develop -c make policy-check` — **INCOMPLETE**, terminated by the 600-second process-group deadline (wrapper exit 124). Boundary/policy fixtures, provenance checks, native-access scope, and Java license checks reported success before termination. The final secret scan had no completion verdict in that run. Log: `/tmp/bean-review-policy.log`.
- `nix develop -c make secret-scan` — **FAIL**, make exit 2, completed inside the separate 900-second limit. Gitleaks scanned about 51.17 MB and reported 44 raw matches; the repository gate rejected **38 unreviewed fingerprints**: 37 under `conformance/`, plus `node-app/src/test/java/com/zw3rk/bean/node/NodeConfigTest.java:569`. It also reported a stale allow-list fingerprint at that test's former line 524. Log: `/tmp/bean-review-secret-scan.log`.
- These scanner matches are **not 38 established credential disclosures** and are not added to the code-finding count. The reported contexts include conformance public-key/hash fields, a fixture seed, and the synthetic UUID in `parsesTheTipSinkFlags`. Match provenance still needs explicit classification before a clean policy result can be claimed. No matched values, credentials, scanner raw JSON, or suppression changes are included in this deliverable. The smallest next policy check is to review the 38 fingerprints, correct only justified fixture/line-drift suppressions with matching digests, then rerun `nix develop -c make policy-check` with an adequate bounded deadline.
- Final source-reference and register checks found 25 uniquely numbered finding sections with the declared severity totals, no missing fully specified production-source paths, and no trailing whitespace. The eight pre-existing source/test files retained their initial SHA-256 values; the concurrently updated signing-rate TSV was preserved. The only review-authored repository change is this report. No finding has been represented as fixed.

## Additional depth review — 2026-09-08

### Scope, baseline, and result

This follow-up deepened the earlier sampled coverage of storage persistence, reward/epoch state, peer lifecycle, mempool eviction, and local query acquisition. It adds **eight verified findings: four High and four Medium**. Each has a synthetic local negative case and a positive control. The controls sometimes identify a working downstream guard; they are included to keep impact claims accurate.

**Moving working-tree baseline:** the prior report was committed as `f18896138fe5f8c999da94f6e7f39f6f254e919d`. A specialist recorded `3ff0a49c28fee3917d95bc64fa06bffac88a9ee2` during this pass. Sibling panes concurrently committed Cdf, EB sidecar, leadership, forked-protocol-version, collateral, and plotting fixes. The final source capture for this follow-up used HEAD `f090e8cbc2d281e8270cf3eb78e8df6b37085ad7`, plus the existing uncommitted Leios edits. Twenty-five key source files were hashed into `/tmp/bean-deep-final-evidence/source-hashes.json` before the final probe rerun. This was not an isolated checkout; shared source and test outputs could change. The final drift check below states what was actually observed.

The review authored only changes to this report. Existing dirty files and sibling commits were preserved. “No source edits by this review” must not be read as “no source changes anywhere during the session.” The first-pass finding register and test totals retain their original baseline. This follow-up does not claim that the sibling fixes close their findings, and does not combine historical counts into a current open-vulnerability total.

| ID | Severity | Verified defect | Activation / evidence limit |
|---|---|---|---|
| S1 | High | Continued operation after failed manifest publication exposes a spent output as present | Storage exception caught by checkpoint caller; real handle/store continuation and reopen probe |
| E1 | High | Checkpoint omits frozen reward fees and pending donations | TRUST resume enabled; real codec and next-boundary divergence |
| E2 | High | Current pool parameters replace frozen reward inputs | Adopted pool re-registration/retirement; real epoch-state probe with rollback control |
| P1 | High | One future advertised tip continues suppressing forging after the report becomes stale | Multi-peer producer with legacy OFF/MONITOR gate; helper/caller composition |
| S2 | Medium | Pruning past a wedged reader leaves a segment-ID gap that prevents reopen | Non-archival retention; existing in-flight-reader fault seam |
| P2 | Medium | Old async completion marks a replacement peer connection active | Retained governor public API; no current node-app caller established |
| R1 | Medium | Eviction leaves an invalid account-dependent survivor in the mempool | Full-validation capacity path; forge guard catches the demonstrated case |
| R2 | Medium | Acquired local query state is neither the requested point nor stable across requests | Live N2C server; real in-memory protocol session |

### S1 — High: continued operation after manifest publication failure can resurrect a spent output

**Primary locations:** `storage/src/main/java/com/zw3rk/bean/storage/LsmUtxoStore.java:630–637` and `:390–395`; `storage/src/main/java/com/zw3rk/bean/storage/RollbackUtxoStoreSupport.java:542–552`; `storage/src/main/java/com/zw3rk/bean/storage/LedgerHandle.java:111–129`.

**Behavior.** `flush` publishes its new run into the in-memory run list and advances `highestFlushedSlot` before persisting the manifest. It removes the flushed entries from the memtable only after all manifest publication operations succeed. The manifest operation moves the temporary file to `MANIFEST`, then forces its directory. If that last operation fails, the run is already in memory and the new manifest is already published, but the memtable still contains the same created outputs. The method propagates the error without either making this state safe for continued writes or poisoning the store.

`delete` assumes that a Present entry in the memtable has never been flushed, so it removes that entry without adding a tombstone. In the failed-flush state this assumption is false. A later spend therefore reveals the already-published run's old Present value. A subsequent successful flush publishes that run again. Reopening then returns the spent output as Present.

**Paired local evidence.** A temporary probe uses the actual `LedgerHandle` abstraction used by the node, rather than changing disk files or directly replacing ledger state:

1. Create a fresh LSM and a handle with an output-create diff at slot 1.
2. Fold the handle through slot 1. In the negative case, use the existing `MANIFEST_DIRECTORY_FSYNC` fault seam to throw `StorageException` after the manifest move and before the directory force. Retain the original handle when folding throws, as the real caller's assignment does.
3. Apply a spend/tombstone diff at slot 2, and successfully fold through slot 2.
4. Inspect the live store, close it, reopen it, and inspect again.

Normal case: Tombstone both live and after reopen. Failure case: Present both live and after reopen. Probe exited 0; this is an observed durable wrong UTxO answer, not merely a hypothesized crash ordering.

**Production caller closure.** `MultiForkUtxo.foldThrough:149–155` replaces the selected handle only after `LedgerHandle.foldThrough` returns. `MultiForkUtxoSink.persistUpTo:342–365` calls that fold on the selected fork. Its backing is `SnapshotUtxoLsm.SnapshotSettled`, whose put/delete/flush operations directly delegate to the LSM (`consensus/src/main/java/com/zw3rk/bean/consensus/utxo/SnapshotUtxoLsm.java:320–343`). The periodic checkpoint loop calls the sink at `FullNodeMain:891–898`, catches `RuntimeException` at `:906–912`, logs the flush error, and deliberately keeps the follow loop running. The real directory-force wrapper raises `RollbackUtxoStore.CorruptStoreException` for I/O failure; the broad RuntimeException catch still continues. There is no poison/readiness transition at this boundary. Thus a later block can spend a created output before a later checkpoint folds its spend. The ordinary single-view SnapshotUtxoLsm fold paths also use the same backing.

The failure requires a storage/publication exception and continued operation. No claim is made that an unauthenticated peer can directly cause a filesystem force failure, or that a full signed transaction containing a re-spend was exercised. The exact confirmed impact is a spent output exposed as present through the real UTxO storage/folding seam and retained on reopen.

**Fix direction.** Make post-publication failure semantics explicit. A safe minimal policy is to poison a store after an ambiguous flush publication error and prevent subsequent reads/writes until recovery reopens a coherent generation; the node must honor that poison rather than log-and-continue. A retryable policy needs to reconcile the published generation and memtable before exposing continued operations. Independently, the delete optimization must not treat memtable Present as proof that no run contains that key after a failed publication. Do not merely remove memtable entries in a broad finally block: failure before a durable manifest commit can then lose the only recoverable copy.

**Regression requirements.** Cover successful create → fold → spend → fold, plus each caught publication error followed by the same continuation. Verify both live lookup and reopen. Test actual `LedgerHandle` and periodic checkpoint exception handling. Existing `LsmUtxoStoreTest.flushCrashPublishesOnlyACompleteOldOrNewGeneration:255–296` immediately closes/reopens after each modeled crash; it does not cover a caught I/O error followed by continued operation on the same live instance.

### S2 — Medium: bounded pruning with a wedged reader leaves an unreopenable segment layout

**Primary locations:** `storage/src/main/java/com/zw3rk/bean/storage/ImmutableDb.java:416–430`, `:575–600`, `:655–661`, and `:870–881`.

**Behavior.** `dropSegment` first removes a segment's records and removes the segment from the owning map. If its in-flight reader count does not drain within the bounded wait, it deliberately leaves the descriptor and file behind. `pruneBelow` nevertheless continues deleting later eligible segments. The normal reopen path requires consecutive segment IDs. When an older leftover file precedes a successfully removed segment, there is now a hole that reopen rejects.

**Paired local evidence.** Create three segments with one record each (IDs 0, 1 and 2), using the normal append API. Prune below all three slots; active segment 2 must remain. In the negative case, call the existing `segmentForTest(0).pinInflightForTest()` seam before pruning to model a wedged reader. Close normally, then reopen.

- Normal: two records pruned; reopen succeeds, tip block 2.
- Wedged: two records reported pruned; reopen throws `discontinuous immutable segment ids: 0 then 2`.

The remaining files are segment 0 and segment 2: 0 was unhooked but deliberately not unlinked, whereas 1 was deleted. A graceful close writes a sidecar listing only segment 2. Reopen sees the extra segment 0, rejects the stale sidecar, and scans the disk files. That scan reaches the explicit segment-contiguity failure. No crash or external file alteration is needed.

The comment at `dropSegment:595–599` promises only a leaked file/descriptor while the store remains usable. That is true of the current process but false of subsequent reopen. The fault persists after the stalled read would eventually finish, because the retired segment has no remaining owner to schedule its deletion.

**Production caller closure.** `HistoryRetention.startPruner:109–137` installs a pruner for configured non-archival retention; its callback invokes `ChainDb.pruneBelow`, which calls `ImmutableDb.pruneBelow` (`ChainDb:1579–1585`). `Pruner.tick:91–113` considers the call successful and advances its horizon. Archival mode (the default) does not run this path. Pruning requires at least two eligible old segments after an oldest reader misses the drain bound. The probe uses the repository's exact wedged-reader seam; it does not claim to reproduce a physical sick disk or remote-triggered permanently blocked read.

**Fix direction.** Preserve a recoverable contiguous on-disk prefix during partial prune. For example, stop the prune batch before deleting newer segments if an older one cannot be retired/deleted, and keep explicit ownership of deferred retirements. Another design is a durable prune frontier/manifest that lets reopen identify old leftover files unambiguously. Do not merely weaken the scanner's general contiguity check; that would hide genuinely missing retained chain data.

**Regression requirements.** Extend `Regression_lowlvl12_dropsegment_bounded_spin` with a clean close/reopen after the timeout case, plus the normal prune control. Cover a reader that later drains and ensure deferred cleanup has an owner. The existing test checks bounded return, correct current-process indices and subsequent append, but not reopen.

### E1 — High when TRUST checkpoint resume is enabled: the accounting checkpoint omits two inputs that change the next epoch transition

**Locations.** `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerState.java:164-183,1310-1333,1800-1816,1869-1879,2347-2367,2443-2450`; `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerStateCheckpointCodec.java:107-134`; `node-diagnostics/src/main/java/com/zw3rk/bean/diagnostics/checkpoint/SettledLedgerCheckpointer.java:204`; `node-diagnostics/src/main/java/com/zw3rk/bean/diagnostics/checkpoint/LedgerCheckpointResume.java:196-201`; `node-diagnostics/src/main/java/com/zw3rk/bean/diagnostics/checkpoint/CheckpointVerifyingBlockSink.java:173-177`; `node-app/src/main/java/com/zw3rk/bean/node/FullNodeMain.java:702-713,2330-2349`.

The snapshot is advertised as a self-contained capture of non-UTxO-derived accounting state. It omits both `rewardFeeSnapshot` and `pendingTreasuryDonation`. The serializer cannot carry either because neither is a `Snapshot` field.

1. `restore()` replaces the frozen reward fee snapshot with the current live fee pot. A checkpoint cut after fees accrue therefore consumes some current-epoch fees in the next reward calculation, before the uninterrupted node would consume them. The following snapshot timing can become correct again, but that does not undo the earlier redistribution among treasury, reserves and reward accounts. The comment that the imprecision self-corrects refers to the snapshot scalar, not exact restoration of the monetary state.
2. A fresh restored instance has zero pending donations. Those donations have already been charged to transaction value and removed from UTxO. Rebuilding incremental stake from UTxO cannot recover this missing pot. The next boundary therefore omits a real treasury credit.

**Production closure and scope.** The settled writer encodes precisely this `snapshot()`. The resume helper creates a fresh `LedgerState` and restores precisely that decoded snapshot, then re-derives only incremental UTxO stake. `FullNodeMain` permits TRUST restoration only when `cardano.bean.ledger.checkpoint=true` and `cardano.bean.ledger.checkpoint.trust=true`, plus checkpoint consistency checks. The feature is default OFF; VERIFY keeps the fresh fold. This is not a default-mode assertion. The equal-point/digest checks cannot detect a field the payload never contains. VERIFY likewise compares the same lossy serialization and can report MATCH while these hidden values differ; testing only round-trip serialized equality cannot close this issue.

**Local reproduction.** `/tmp/BeanEpochProbe.java` uses the real public LedgerState methods and real CBOR checkpoint codec, against existing compiled project classes. Seed fee pot/frozen fee 10,000, accrue 700 fees, then codec-round-trip:

```
FEE before=10000 restored=10700 rewardFees=10000/10700
FEE boundary pots original=Optional[Pots[treasury=9643, reserves=1001357, fees=700]] restored=Optional[Pots[treasury=10213, reserves=1001487, fees=0]]
DONATION boundary treasury original=1700 restored=1000
BOUNDARY checkpoint control fee=true rewards=true
```

The donation branch seeds treasury 1,000, accrues a transaction's 700 donation, round-trips, then calls `tickEpoch()` on both instances. The no-new-fees/no-donations control preserves both reward fee input and the computed reward result. This is a synthetic accounting-state probe, not a signed transaction/block integration test; the fee example intentionally leaves reward accounts unregistered so their rewards route to treasury. The disputed behavior requires only legitimate nonzero fees/donations, not these particular reward constants.

**Primary rule.** [Shelley SNAP](https://github.com/IntersectMBO/cardano-ledger/blob/9edd1c664054803348e5f9edfa13529e4e844284/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Snap.hs#L87) stores `ssFee` at the boundary. [PulsingReward](https://github.com/IntersectMBO/cardano-ledger/blob/9edd1c664054803348e5f9edfa13529e4e844284/eras/shelley/impl/src/Cardano/Ledger/Shelley/LedgerState/PulsingReward.hs#L134) uses that stored fee input. [Conway EPOCH](https://github.com/IntersectMBO/cardano-ledger/blob/9edd1c664054803348e5f9edfa13529e4e844284/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Epoch.hs#L330) moves pending donations into treasury and clears them. These sources establish separate state inputs, not a requirement to reproduce Haskell's internal serialization.

**Remedy and regression requirements.** Persist both scalars in a new format version. Old snapshots lacking them must trigger an exact reconstruction or decline TRUST, rather than guess. Add forward-transition parity tests across a checkpoint made mid-epoch: with and without fees, with and without donations, with registered and unregistered reward recipients, and across a rollback/reapply boundary. Compare future reward maps and all pots, not just serialized `Snapshot` equality. Extend the verification projection to include every transition-relevant field.

### E2 — High: mutable current pool parameters replace the frozen pool parameters required by go-snapshot rewards

**Locations.** `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerState.java:332-337,503-537,602-605,1223-1237,1800-1816,2049-2056`; `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/RewardsCalculator.java:99-106,134-159,172-183`; `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/StakeSnapshot.java` and `StakeSnapshots.java:71-75`; `consensus/src/main/java/com/zw3rk/bean/consensus/runtime/LedgerStateTracker.java:481-483,649-661`; `node-app/src/main/java/com/zw3rk/bean/node/localclient/StakingQueryCodec.java:325-333`.

`computeRewardUpdate()` combines frozen `snapshots.go()` stake with one `poolParams` map. The map is seeded from the snapshot reward state, but every pool registration/re-registration immediately overwrites it. It also immediately overwrites `currentPoolParams`, while the system has no future-parameter state. `recordedRotate()` rotates stake snapshots only; it does not rotate pool reward parameters. Reaping a retiring pool deletes its reward parameters altogether even when the rewarded go snapshot still contains it.

This produces two direct discrepancies. A pool can change its reward account/pledge/cost/margin after the rewarded stake snapshot was frozen and Bean computes the historical reward using the new declaration. A pool that retired after the go snapshot was frozen loses its remaining reward row before that frozen snapshot stops governing rewards. The latter is explicitly acknowledged at `RewardsCalculator.java:104-106`; the former follows from the same lifetime mismatch. This concerns an otherwise valid pool certificate: it does not depend on bypassing phase-1 validation.

**Production closure.** The tracker applies decoded certificates through `applyStakeCerts()` and, at each epoch boundary, invokes `computeRewardUpdate()` followed by `tickEpoch(update)`. The returned reward amounts change account balances and pots. The normal journal restores overwritten parameters on rollback, but does not supply the missing historical versions while following the adopted chain. The N2C future-parameter map is always emitted empty, consistent with the missing model.

**Local reproduction and controls.** Seed epoch 10 with the same mark/set/go snapshot and one pool whose old reward account would receive 6,523. Compute the result, apply only a re-registration that changes its reward account, and recompute before any boundary:

```
REREG old/new reward before=6523/0 after=0/6523 epoch=10
ROLLBACK restores reward=true
RETIRED frozen go reward actual=0 retained-params-control=6523
```

The rollback control opens/commits a real ledger journal frame and rolls back to its parent: the entire reward `Result` again equals the original. The retirement case records 10 current-epoch blocks, schedules retirement for epoch 11, ticks, and compares Bean's result to the same calculator supplied with the pool parameters retained from the unchanged go snapshot. The latter comparison isolates the missing input; it is not an independent reimplementation of the reward formula. The probe applies certificate effects directly; it does not prove a signed full-block network delivery or quantify reward drift on a deployed network.

**Primary rule.** [Shelley POOL](https://github.com/IntersectMBO/cardano-ledger/blob/9edd1c664054803348e5f9edfa13529e4e844284/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Pool.hs#L264) stores re-registration parameters in `psFutureStakePoolParams` and cancels retirement; it does not overwrite the active pool row immediately. [PulsingReward](https://github.com/IntersectMBO/cardano-ledger/blob/9edd1c664054803348e5f9edfa13529e4e844284/eras/shelley/impl/src/Cardano/Ledger/Shelley/LedgerState/PulsingReward.hs#L94) obtains both stake and pool snapshots from `ssStakeGo`, then iterates those frozen pool snapshots at line 150. Thus the original go-snapshot pool row remains authoritative for that reward calculation.

**Remedy and regression requirements.** Model current, pending, and mark/set/go pool parameter lifetimes; retain frozen reward rows after live retirement until their snapshot expires. Persist and journal each relevant version. Test re-registration before and after reward calculation starts, repeated updates in one epoch, different reward accounts, changed pledge/cost/margin, retirement before the old snapshot ages out, cancellation of retirement, and rollback/reapply over each boundary. Preserve the existing cancellation/ordered-certificate controls; changing their semantics to match immediate activation would mask the defect.

### P1 — High — One unvalidated advertised tip can poison production gating until the retained future frontier expires or the holder resets

**Locations:** `node-app/src/main/java/com/zw3rk/bean/node/MultiPeerFollower.java:4173`; `node-app/src/main/java/com/zw3rk/bean/node/LiveEpochNonce.java:87`; `node-app/src/main/java/com/zw3rk/bean/node/ForgeSyncGate.java:302` and `:734`; live wiring `node-app/src/main/java/com/zw3rk/bean/node/FullNodeMain.java:2873`, caller `node-app/src/main/java/com/zw3rk/bean/node/ProducerWiring.java:1432`.

**Trigger and proof:** A connected follow peer supplies a ChainSync RollForward or RollBackward with a future advertised tip. The follower publishes the advertisement before header parsing or fragment validation. The value is a retained global maximum, with no peer ownership, expiration or reset on disconnect. A subsequent honest advertisement only refreshes the timestamp; it cannot reduce the maximum. The production OFF/MONITOR gate clamps this saved maximum to the *current* wall-clock slot at every evaluation. Its first `caughtUp` branch rejects any adopted tip more than 50 slots behind that value, independently of both signal freshness and whether a validated candidate is actually ahead.

This means one report, even from a peer later disconnected or banned, converts ordinary quiet gaps into missed leadership opportunities until the holder resets or the wall clock reaches the injected future frontier. If no other producer advances the chain after a >50-slot gap, the affected producer cannot itself end that gap. On an otherwise progressing network the same poison recurs at later long gaps; do not characterize it as an unconditional full network halt. It does not cause invalid block adoption. ENFORCE bypasses this legacy gate and is outside this exact finding. OFF is the unset-option default (`NodeConfig.java:172`).

The existing class comment acknowledges a *continuously* lying peer during a quiet interval. The verified defect is stronger: one far-future report persists without further attacker participation, and even an explicitly stale signal is still trusted by the first branch. A value well below Long.MAX_VALUE but years ahead has the same practical effect; MAX in the probe makes the retained maximum obvious.

**Offline paired reproduction:** Real LiveEpochNonce plus the production ten-argument ForgeSyncGate.legacyForgeSkip, synthetic valid SelectView at block 10/slot 100, no validated higher candidate. An honest advertised tip100 with wall151 produces NONE. A single future report followed by honest100 leaves maximum9223372036854775807; walls151,1000,1000000 all produce BEHIND_NETWORK with either freshness flag. ENFORCE returns NONE from the legacy gate. This is an executable helper/caller-composition proof, not a full socket session or real signed-block forge.

**Remedy:** Do not use an unvalidated global maximum as authoritative production evidence. Gate on a coherent snapshot of validated candidate chains; if advertisements remain a conservative secondary signal, track them per connection with freshness and removal, reject implausible future values on admission, and ensure honest expiry/reorg/disconnect can lower the effective frontier. Merely clamping on each read is insufficient. Preserve the intended protection against a validated ahead fork.

**Regression requirements:** Negative: one future advertised tip followed by disconnect/ban, honest lower tips and a >50-slot quiet gap must not indefinitely suppress the current canonical producer. Exercise fresh and stale timestamps, RollBackward and rejected-header delivery, repeated later quiet gaps. Positive: a real validated higher chain still suppresses stale-parent forging; healthy quiet-tip and unknown-tip cases can forge; ENFORCE behavior stays governed by its own documented gate.

### P2 — Medium — Stale governor job completion can mark a replacement connection active without activating it

**Locations:** `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/peerselection/PeerSelectionLoop.java:329`, `:413`, `:455`. Related address-only completion sites `:421` and `:427`. Retained facade wiring: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/api/PeerSelectionRuntime.java:96`, `:395` (tick-driven runner). Concrete activation-dependent transport: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/api/OutboundN2nCaptureTransport.java:884`.

**Trigger and proof:** `submitActivate` captures connection C1 but posts a completion containing only its peer address. Before that job completes, `reapDeadConnections` can remove C1 and clear all in-progress sets, permitting a new connection C2 at the same address. Local roots are immediately retryable, so no rediscovery or backoff circumvention is required. If the new connect completion reaches the actor before C1's delayed activation completion, `completeActivate(peer)` sees that address established and marks C2 active, although only C1's activation job ever ran. Normal governor ticks now see the active target satisfied and never activate C2.

**Observed paired reproduction:** A deterministic queued Executor reproduces the real dispatch/completion ordering without races, sleeps, reflection or networking. With one local root and targets known1/established1/active1: C1 is established with activation queued; C1 dies; actor reaps it and queues reconnect; execute reconnect first, then old activation; drain actor. Output is two connections, old activations0, new activations0, active1, pending jobs0. Another tick remains active1 with zero new activations. Control sequence with no intervening disconnect gives one activation and active1.

**Impact and scope:** Connection bookkeeping falsely reports the active target reached while the replacement has not started its heavy protocols. This matters for the retained PeerSelectionRuntime/OutboundN2nCaptureTransport API: concrete transport activation starts capture/protocol tasks. The runtime's lifecycle wrapper protects owned resources but does not attach a connection generation to the actor's completions. A current node-app or node-diagnostics caller of PeerSelectionRuntime was not found, so do not claim this is the ordinary MultiPeerFollower's live connection governor or a demonstrated node-wide outage. It is a confirmed bug in the retained public transport/governor API and a hardening requirement before using that path. The direct MuxConnectionManager activation hook is presently a no-op and does not prove a production capture incident.

**Remedy:** Associate each async operation and its completion with the captured connection identity or a monotonic per-address generation. Apply only if the current registry entry and in-progress operation still match. Do not let a stale completion clear the new generation's in-progress flag. Apply the same rule to activation, deactivation and close. Treat failed activation explicitly rather than making any completed Runnable a successful transition.

**Regression requirements:** Negative: exact deterministic C1-drop/C2-connect/late-C1-activate interleaving must leave C2 requiring a real activation; cover late deactivate and close completions too. Positive: ordinary activation occurs once, duplicate current-generation completion is harmless, a current-generation close still removes/terminates its own connection, shutdown still cleans all owned jobs and links.

### R1 — Medium: capacity eviction retains transactions whose account-state predecessor was removed

**Locations:** `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Mempool.java:2088-2106`, `:2135-2139`, `:2176-2207`; `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/RewardAccountView.java:226-244`; `node-app/src/main/java/com/zw3rk/bean/node/relay/MempoolTxProvider.java:198-246`.

The full-validation capacity path selects survivors and checks only whether their UTxO inputs resolve. It replays their UTxO effects without repeating the account-state rules. `beginAccountsPass(kept, candidate)` then replays the survivors' account effects as already valid; it validates the new candidate, not the survivors. This is insufficient when eviction removes an account-state predecessor without removing a UTxO ancestor.

A concrete example uses one registered reward account holding 100,000,000 lovelace. Held transaction A drains it; later B withdraws zero from the same account. They spend independent base inputs. Both are valid in order. Admit independent transaction C under byte pressure so A is evicted but B fits. B's input still resolves, so B remains held even though its zero withdrawal no longer drains the account. This is the eviction counterpart of the predecessor-loss case already handled by incremental revalidation.

**Paired local result:** the probe borrows the repository's existing `Regression_204_pass_local_account_overlay` fixture builders. A and B enter through public `Mempool.add`; C uses encoded standalone CBOR and public `Mempool.admit`.

| Case | C admission | A held | B held immediately | Held before / after revalidation | Forge retention |
|---|---|---|---|---|---|
| Capacity 1000, no eviction | Accepted | yes | yes | 3 / 3 | all three retained |
| Capacity 400, A evicted | Accepted | no | yes | 2 / 1 | invalid B dropped |

The negative case demonstrates an invalid held set while live chain account state is unchanged. **The existing forge-retention gate successfully drops B**, so this result does not establish invalid block production. A and B are validation-only model transactions without raw CBOR; the fixture does not exercise their wire diffusion. The real provider serves raw held transactions without repeating account validation, so diffusion of an equivalent raw survivor is a source-established risk, not an observed network result. Mempool/N2C availability and admission consistency justify Medium rather than claiming a block-validation bypass.

**Remedy:** revalidate every state-dependent survivor against the actual retained prefix before committing eviction, or decline eviction when the affected dependency closure cannot be established safely. Include withdrawal, registration, certificate and governance dependencies, not only UTxO readers. Replay must follow an accepted survivor verdict; it cannot manufacture the condition that makes that verdict valid.

**Regression requirements:** add a raw-transaction variant of A/B/C through admission and the provider, with and without capacity pressure. Assert B is removed or C is rejected before publication when A is evicted; preserve a valid zero-withdrawal when A remains. Cover registration-dependent withdrawals, governance/certificate predecessor loss, candidate rejection restoring the original set, and rollback re-admission. Retain the working forge control and the existing incremental-revalidation controls.

### R2 — Medium: LocalStateQuery acknowledges a point it did not acquire and serves changing state within one acquisition

**Locations:** `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/localstatequery/LocalStateQueryServer.java:96-103`, `:109-120`; `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/localstatequery/LocalStateQueryHandler.java:28-40`; `node-app/src/main/java/com/zw3rk/bean/node/localclient/LocalStateQueryDispatcher.java:684-701`; production server construction `node-app/src/main/java/com/zw3rk/bean/node/localclient/NodeToClientServer.java:263-266`.

Acquire and ReAcquire discard the supplied point and always send Acquired. The handler interface has no acquisition callback, point, or retained state handle. The dispatcher reads the live `NodeQueryState` for each query. As a result, acknowledging acquisition of a point does not bind the subsequent answers to that point, and advancing the node changes answers inside the same acquired session.

The [primary protocol contract](https://ouroboros-network.cardano.intersectmbo.org/ouroboros-network/protocols/src/Ouroboros.Network.Protocol.LocalStateQuery.Type.html) requires acquisition of the requested state or an acquisition failure. The [consensus query guide](https://ouroboros-consensus.cardano.intersectmbo.org/docs/howtos/inspecting_the_selection_of_a_node/) identifies the point query as reporting the acquired point. Supporting only a limited historical window is compatible with rejecting unavailable points; silently substituting the live tip is not equivalent.

**Paired local result:** two real Mux instances over in-memory pipes run the production LocalStateQuery server and dispatcher. A small `NodeQueryState` fixture has a tip at slot 100. The client asks to acquire an unavailable slot-999 point and receives Acquired. Two unchanged-state GetChainPoint queries agree at slot 100. The fixture advances to slot 101 without Release or ReAcquire; the next GetChainPoint returns slot 101. This is a protocol-session reproduction, not just two calls to the dispatcher. It uses no external socket or live node.

**Impact:** a local client can receive data for the wrong requested point, or combine answers from different states while relying on the acquisition contract. The individual ledger read lock prevents a torn read within its protected projection; it does not supply a snapshot across multiple requests. This affects local API correctness and transaction-building/diagnostic inputs, not direct chain consensus acceptance. The source openly documents current-tip-only support; the finding is the false acquisition guarantee, not the lack of unlimited historical queries.

**Remedy:** acquire a per-session coherent state handle and answer all queries from it until Release/ReAcquire/disconnect. Return the protocol's appropriate acquisition failure for unavailable points. Capture the ledger, chain point and era from one consistent position. Do not retain a global writer lock for an idle client's entire session. Release resources on every terminal/error path.

**Regression requirements:** acquired-tip queries remain stable as the live tip advances or rolls back; supported specific points return their actual data; unavailable/off-chain/too-old points fail acquisition; ReAcquire changes the snapshot only on success and drops the previous acquisition on failure. Cover two concurrent clients acquiring different points, epoch/era boundaries between queries, disconnect cleanup, and the unchanged-tip positive control. The separate documented Conway/Dijkstra compatibility policy is not needed to establish this finding.

### Additional coverage and rejected leads

The peer pass read the executable bodies of `PeerSelectionGovernor`, `PeerSelectionDriver`, `PeerSelectionLoop`, `PeerSelectionState`, `PeerConnection`, `CachingDnsResolver`, `SystemDnsResolver`, `ChainSyncClient`, `ChainSyncServer`, `BlockFetchClient`, `BlockFetchServer`, and `ChainSyncPipeline`. It followed targeted DNS transport/parser and address-filter paths, the governor facade's lifecycle wrapper, and MultiPeerFollower session ownership, reconnect/cleanup, warm/hot transitions, header rejection, and advertised-tip publication. MultiPeerFollower still did not receive an every-line attestation.

The storage pass traced publication, lookup/delete, recovery scans, descriptor ownership, pruning and durable-frontier contracts through `LsmUtxoStore`, `Manifest`, `UtxoRun`, `MemTable`, `LedgerHandle`, `MultiForkUtxo`, `Segment`, `ImmutableDb`, and `ChainDb`, then the actual settled-store, checkpoint and retention callers. It distinguished crash/reopen tests from caught errors followed by continued operation.

The epoch pass read the complete `RewardUpdate`, `RewardsCalculator`, `RewardParams`, `StakeSnapshot`, `StakeSnapshots`, and checkpoint codec implementations. It followed LedgerState's relevant certificate, reward, retirement, snapshot and journal methods; the tracker epoch caller; and checkpoint seed/write/resume/verify paths. The lead also examined mempool state-pass construction, capacity eviction, incremental/bounded reconciliation, forge retention and transaction serving, plus N2C query acquisition and read-state ownership. This is deeper targeted coverage, not proof of every reward formula, mini-protocol transition, or crash schedule.

Controls and leads that did **not** become findings:

- The checkpoint durable bound is correct: `ImmutableDb.tipSlot()` returns the durable tip. A deferred slot-20 append left the bound at slot 10 until `sync()`. The contrary initial suspicion was retracted after source inspection and a paired probe.
- Startup identity cursors already release their opened file channels. Active-segment torn tails are truncated and forced before reuse. Ordinary UTxO run files and their directory are forced before manifest publication. These existing protections do not fix S1, but should not be reported as absent.
- An LSM injection before the manifest rename leaves `MANIFEST.tmp`; the next flush refuses that residue. S1 instead injects after the rename, when continuation is possible. The different fault points cannot be conflated.
- Quorum `failOpenOrBan` does not adopt rejected headers; it changes holding/ban behavior. No new validation bypass was established there. Ordinary BlockFetch has per-batch count/byte caps and a shared budget; W3's separate Leios fetch omission must not be copied onto it.
- PeerSelectionLoop's legacy blocking `run()` may wait after a synchronous ForgetCold without a queued job, but the retained facade drives `tick()` on its own schedule. No live caller of that legacy loop was established. This is an unregistered compatibility lead.
- DNS response validation, cache churn, warm demotion with outstanding pipelined replies, and enacted reward-parameter refresh deserve further investigation. No new consequential failure was demonstrated for them in this pass, so they are not counted.
- The account-state eviction case is stopped by forge retention and by subsequent incremental revalidation. The checkpoint's VERIFY mode keeps the fresh fold, despite its incomplete comparison projection. Pool-parameter rollback restores the tested reward result exactly. These limit the respective findings; they do not negate the reproduced defects.

### Follow-up verification, provenance, and limits

**Existing targeted tests:** the following exact command completed with exit 0 under a 900-second process-group deadline:

```sh
nix develop -c gradle \
  :storage:test --tests '*LsmUtxoStore*' --tests '*VolatileDbTest' \
  :ledger-conway:test --tests '*LedgerStateCheckpointCodecTest' \
    --tests '*StakeSnapshotsTest' --tests '*Regression_204*' --tests '*MempoolPool01ModelTest' \
  :network-protocols:test --tests '*LocalStateQuery*' \
  :node-app:test --tests '*ForgeSyncGateTest' --tests '*LiveEpochNonceTest' \
    --tests '*LocalStateQueryDispatcherTest'
```

Gradle reported **BUILD SUCCESSFUL in 2m 12s; 57 actionable tasks, 8 executed and 49 up-to-date**. The review's own command and complete log were copied to `/tmp/bean-deep-final-evidence/targeted-command.json` and `targeted-tests.log`. The selected test tasks ran; these are pre-existing tests, not newly added permanent regressions. Other panes were also building and overwrote shared XML directories before the final count capture. Consequently **no per-test or suite total is attributed to this run**. The first pass's independently captured 8,310/37 totals remain evidence for that earlier run only.

**New characterization probes:** four temporary programs were independently recompiled and rerun by the lead after the source capture. All eight compile/run invocations returned **exit 0**, with 60-second limits per invocation. The final outputs reproduced the negative cases and controls reported above. They are synthetic local fixtures: no signed-network-block admission, deployed-node traffic, real database, physical disk failure, or production performance measurement was exercised. The root protocol probe uses in-memory pipes; the storage probe uses fresh temporary stores and repository fault seams. No production classes were replaced.

Exact final invocations are summarized below. `review_jdk` is `/nix/store/p0fy6lv6h3f4sbax86n6mh08fpzw34hf-temurin-bin-25.0.3/bin`; `review_cp` is the existing local classpath read from `/tmp/bean-review-cp`. Direct use of that JDK matches the Nix development environment used for the tests.

```sh
review_jdk=/nix/store/p0fy6lv6h3f4sbax86n6mh08fpzw34hf-temurin-bin-25.0.3/bin
review_cp="$(cat /tmp/bean-review-cp)"
"$review_jdk/javac" -cp "$review_cp" -d /tmp/bean-deep-final-evidence/root /tmp/bean-deep-root/DeepRootProbe.java
"$review_jdk/java" -cp "$review_cp:/tmp/bean-deep-final-evidence/root" DeepRootProbe
"$review_jdk/javac" -cp "$review_cp" -d /tmp/bean-deep-final-evidence/peer /tmp/BeanDeepPeerProbe.java
"$review_jdk/java" -cp "$review_cp:/tmp/bean-deep-final-evidence/peer" BeanDeepPeerProbe
"$review_jdk/javac" -cp ledger-conway/build/classes/java/main:cbor/build/classes/java/main -d /tmp/bean-deep-final-evidence/epoch /tmp/BeanEpochProbe.java
"$review_jdk/java" -cp ledger-conway/build/classes/java/main:cbor/build/classes/java/main:/tmp/bean-deep-final-evidence/epoch BeanEpochProbe
"$review_jdk/javac" -cp storage/build/classes/java/main -d /tmp/bean-deep-final-evidence/storage /tmp/bean-deep-storage-probes/StorageProbe.java
"$review_jdk/java" -cp storage/build/classes/java/main:/tmp/bean-deep-final-evidence/storage com.zw3rk.bean.storage.StorageProbe
```

The temporary programs, logs, classes and raw evidence are workspace-local, not committed artifacts. Their essential observations, prerequisites, controls and required regression cases are retained in this report. Epoch oracle files use immutable ledger revision `9edd1c664054803348e5f9edfa13529e4e844284`, with URLs and SHA-256 values in `/tmp/bean-deep-epoch-upstream/SHA256.json`. Those sources establish transition semantics; they do not imply that every deployed network has adopted every rule in that revision. The local-state-query contract uses the cited official protocol documentation.

**Checks not repeated:** no second full `make check`, live/external integration suite, cold artifact proof, or full policy scan was run in this follow-up. No application code was changed by this review, the relevant existing tests and local characterizations ran, and the first-pass policy scan already had an unresolved failure. That failure is not converted to a pass by a report-only commit. The smallest useful next work is to add the specified paired permanent regressions with fixes, run their owning module tests, then resolve the existing policy fingerprints and run the full local check/policy closure against a stable checkout. There is no outstanding service blocker to this bounded review deliverable.

Final review checks: all 25 captured source hashes still matched at HEAD `f090e8cbc2d281e8270cf3eb78e8df6b37085ad7` after the probe rerun. The eight additional finding IDs are unique; all fully specified production-source paths resolve. `git diff --check -- lode/reports/2026-09-08-full-codebase-adversarial-review.md` passed. Only this report is included in the review commit; no finding in this addendum is represented as fixed.

## Production-readiness blocker examination and implementation handoff

This examination was requested after the general project assessment. At its start, HEAD was `c7e54310401983fb469a6935c49f534f85f2e8ab`; the 25 source hashes captured for the additional review still matched. The lead reread the multi-peer construction, branch builder and pre-publication executor, isolated-validator preparation, local self-adoption helper, Dijkstra validator, fee and script-wrapper helpers, deferred-rule declaration, governance delivery, LSM publication/delete ordering, checkpoint restoration, reward-parameter update, forge sync gate, and JUnit evidence parser. No new defect or new reproduction is claimed by this section. It converts the existing evidence into implementation and closure criteria.

Opus was already beginning A1 when contacted. The user explicitly requested that Opus address the blockers as needed. A concrete instruction was sent to the identified Bean Opus pane, with production A1 first, the state-isolation constraints below, and the remaining sequence. This review owns documentation and examination; Opus owns implementation. This avoids concurrent edits to the production paths. The instruction concerns local hardening and verification within the retained node repository; it does not extend publication, deployment, credential, or live-system authority.

### What remains blocking, and what establishes closure

| Order | Blocker and finding references | Required implementation behavior | Closure evidence |
|---|---|---|---|
| 1 | Candidate admission: A1; header envelope W1 | Every enforcing multi-peer adoption validates the ordered branch before publication, against its exact ancestor and evolving candidate state. Shared header parsing enforces the correct era grammar and complete envelope consumption. | Real FullNodeMain construction reaches the validator. Negative missing-witness, value, script, malformed-header and invalid-suffix cases leave canonical chain and derived state unchanged. Valid controls adopt through each supported path. |
| 2 | Canonical chain and derived-state agreement: A3 | A delayed local-forge callback cannot apply an orphan. Canonical selection and sink publication share a checked point/generation and an explicit failure/recovery contract. | Deterministic delayed-callback/reorg schedules using real UTxO, governance, ledger and mempool consumers, including lower-slot and same-slot competing hashes; normal self-adoption remains correct. |
| 3 | Durable state and recovery: S1, E1, S2 | An ambiguous manifest publication cannot be followed by unchecked reads/writes. TRUST snapshots preserve every transition-relevant accounting value or decline exact resume. Partial pruning keeps a recoverable disk layout and owned deferred cleanup. | Catch-and-continue fault schedules as well as crash/reopen; spent outputs stay spent live and after reopen; mid-epoch checkpoint future rewards/pots match uninterrupted execution; wedged-reader prune reopens and later cleans up. |
| 4 | Epoch, reward and governance semantics: E2, L3, L4 | Reward calculations use the frozen pool rows for the rewarded snapshot, with correctly timed current/pending updates. Declared treasury comparison and applicable RATIFY predicates use authoritative evolving state. | Pinned reference cases for pool update/retirement, reward-account changes, exact/overdrawn treasury and committee terms; rollback/reapply and restart produce the same rewards, pots and enactment sets. L4's enactment flag remains an explicit precondition. |
| 5 | Transaction/script parity and era completeness: L1, L5, L6, L7, L8, A5 | Charge the declared execution-unit fee, enforce the exact script wrapper/Flat rules and failure phase, bind script integrity to original bytes and active language views, validate the supplied Dijkstra/EB slot, and deliver governance effects for all actually applied transactions. | Paired differential cases by era, enacted protocol major and script language; both acceptance and rejection match the pinned reference. Exercise mempool, block, EB and fork paths that claim support. Check repeated EB references and rollback for exactly-once effects. |
| 6 | Availability and resource ownership: P1, W2–W6, O2–O3; S2 where pruning is enabled | Untrusted advertisements cannot become permanent authoritative forge evidence. Long-lived owners bound/release retained work. Time and aggregate-byte budgets cover whole exchanges and bootstrap chains. Async peer completions are generation-bound (P2). | Controlled clocks/transports and resource-ownership assertions, healthy-load controls, peer disconnect/expiry, stalled bodies, bounded aggregate fetches and shutdown cleanup. P2 remains a retained-API defect without an established current node-app caller; W3 remains the provisional CIP path. |
| 7 | Public state contracts: R1, R2 | Eviction preserves state-dependent survivor validity before publishing the mempool. Local query acquisition binds a coherent session state and rejects unavailable points. | Raw A/B/C admission-and-serving fixtures plus no-pressure controls; acquired-state stability across advance/rollback, two clients, reacquire failure and disconnect. Preserve the working forge-retention guard. |
| 8 | Trustworthy verification and capability claims: O1 and unresolved policy evidence | The evidence gate parses complete XML, rejects missing/empty/malformed evidence and requires actual non-skipped execution. Capability claims distinguish enforcement, monitoring, unsupported state and persistence-only operation. | Positive healthy evidence and negative all-skipped/empty/truncated/missing-suite fixtures. A stable-checkout full check and resolved policy run are captured with exact command, revision, modes, result and run-owned XML. No aggregate test count is reconstructed from shared mutable output. |

The table groups implementation dependencies; it does not create additional findings or say every conditional feature must be enabled. A supported production configuration must either satisfy a rule's contract or explicitly refuse the unsupported enforcing capability. A temporary fail-closed restriction can contain a defect; it is not evidence that the underlying feature is semantically complete. Likewise, a monitor that records a bad candidate while admitting it is useful research instrumentation, not enforcement closure.

### A1-specific instructions that must survive implementation

`FullNodeMain.followMultiPeer` still did not receive the configured block validator at this examination. `MultiPeerFollower.branchBuilderFor` performed fetched identity/body/wire checks, then `ChainDbReorgExecutor` proceeded to `coordinator.reorg`. Adding a validator to a helper or testing `BlockValidator.check` alone will not close that production omission.

The exact branch context includes ancestor UTxO, reward accounts, certificate state, governance state, protocol parameters, and enacted protocol major. It must advance in branch order. The A4 fix captures the configured major as a value; a snapshot of a **live-tip** value does not by itself establish the historical ancestor's value. Candidate enactments must update the candidate's parameters and major coherently. `SinglePeerValidationWindow` exposes useful exact-anchor/state access, but its Conway preparation must not be assumed to implement Dijkstra or certified-EB validation.

If required ancestor state cannot be obtained, the enforcing path must return an explicit unavailable/refused result before canonical changes. It must not fall back to the live-tip validator or unchecked adoption. The commit must still be valid for the current parent/generation after body fetching and isolated validation. Cover normal, eager, reconnect and deep-reanchor callers that can reach the common executor, documenting any intentionally unsupported mode. A branch-validation success does not repair the individual ledger-rule omissions in orders 4–5.

### Working sequence and evidence ownership

1. Opus should finish A1's paired production-path regressions and implementation first, then address canonical publication and durable recovery. Keep changes in focused, recoverable commits. Test infrastructure repair can be an independent small commit if it does not compete for the same source or build output.
2. Complete epoch/script/era rules against the immutable oracle appropriate to the supported protocol version. Do not add stricter syntax limits merely because unusual inputs look hostile; consensus acceptance must match the reference. Persist and journal newly modeled state together with its transition logic.
3. Address resource and client-state defects at their actual owner. Keep the documented deployment/mode limits and the positive controls that bounded the original impact. No live incident root cause is inferred from a synthetic reproduction.
4. For every closure, record the finding ID, implementation commit, a failing-before/passing-after negative case, a valid positive control, the actual production entry point exercised, and remaining limitations. Distinguish a mitigation from a complete fix. Review the existing A2/A4/A6/L2/O4 fix commits before treating those historical findings as closed or redoing their work.
5. Use bounded Nix/project checks. For the full local closure, use `nix develop -c make check GRADLE=gradle` and `nix develop -c make policy-check` from a stable checkout with adequate wall-clock limits. Capture that run's XML before other work can replace it. Do not invoke the complete external/live integration closure merely to claim a larger test total; identify and run the appropriate local fixture subset under the repository authority.

No tests were rerun for this documentation-only examination: the examined implementations had not changed since their captured evidence, and Opus was starting the implementation work. The most useful next checks are the permanent regressions and owning-module tests for each fix. The earlier policy failure remains the last recorded policy result, not a current clean verdict. The documentation diff receives `git diff --check`; this section is committed independently of Opus's source changes.
