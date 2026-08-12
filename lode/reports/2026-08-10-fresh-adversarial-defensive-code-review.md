# Fresh adversarial defensive code review — 2026-08-10

Status: review complete; remediation not authorized or started.

Readiness boundary: `READY_ZW3RK_NODE_ONLY`. Legal readiness remains
`READY_OWNER_SPECIFIC_NOTICE_ASSEMBLY`.

## Executive result

This fresh review found no verified Critical issue after independent challenge. It found 14 High,
10 Medium, and 4 Low issues. Five High issues affect normal retained-node paths without an optional
feature: contextual block numbering, bootstrap witnesses, script-purpose completeness, execution
budget summation, and snapshot generation identity. Three more High issues affect the normal
snapshot/storage path: selected snapshot bytes are not bound to the verified manifest, primary
transaction decoding accepts consensus-invalid shapes, and the production Path LSM has a weaker
crash protocol than the existing secure-directory backend.

The most urgent result is not one isolated parser check. Several authoritative transitions use a
weak proxy instead of the exact identity they need:

- a parent hash instead of `(parent hash, parent block number, parent slot)`;
- “some reference input exists” instead of “the required script hash resolves”;
- file modification time instead of snapshot generation identity;
- “listed files verified” instead of “the selected state and tables are listed and verified”; and
- appended instead of forced when publishing a durable frontier.

Two initial Critical proposals were reduced to High during challenge. A missing bootstrap witness
or a malicious snapshot can make Bean forge, adopt, or serve invalid state, but this review did not
show that honest Cardano nodes accept the resulting invalid block or that canonical public-chain
funds can be stolen.

## Review identity and preservation

- Repository: `/Users/angerman/Projects/iohk/cardano-bean`
- Branch: `fix/204-incomplete-withdrawal-drain`
- HEAD: `233c1f1ca1d487d37ea8d2d867b814b59fe1bd91`
- Applicable instructions read before review: root `AGENTS.md`, root `CLAUDE.md`.
- `CONTEXT.md`: none exists in the repository.
- Pre-existing dirty paths preserved and not used as review authority:
  - modified `lode/reports/2026-08-10-adversarial-defensive-code-review.md`;
  - untracked `lode/handoff/2026-08-10-adversarial-review-remediation.md`.
- No production code, existing test, dependency, configuration, or prior report/handoff was changed.
- This report and its new handoff are the only authorized review writes.

The review covered the whole retained tree, not only the current branch diff. It did not inspect
ignored credential/state directories. It did not test live peers, public services, production
systems, or third-party systems.

## Scope and module inventory

The Gradle tree contains 18 retained projects, about 790 production source files, and about 1,860
tracked text/source files.

| Area | Projects and authoritative responsibilities | Primary untrusted inputs / boundaries |
|---|---|---|
| Wire and codecs | `cbor`, `network-mux`, `network-protocols` | Mux frames, CBOR terms, headers, blocks, transactions, ChainSync, BlockFetch, TxSubmission2, N2C requests |
| Consensus | `consensus`, consensus-facing parts of `node-app` | Peer candidate fragments, header crypto, chain selection, forging, rollback, mempool reconciliation, Leios announcements |
| Ledger | `ledger-byron`, `ledger-conway`, `ledger-dijkstra`, `plutus-uplc` | Tx bodies, witnesses, UTxO, value, certificates, withdrawals, governance, scripts, redeemers, datums, era transition |
| Storage | `storage`, storage wiring in `node-app` and `node-diagnostics` | Immutable/volatile chain, mmap/raw UTxO, LSM runs/manifests, checkpoints, snapshots, crash/recovery boundaries |
| Node boundary | `node-app`, `node-diffusion`, `node-diagnostics`, `node-observability-api` | Operator flags/env/paths, N2N/N2C sockets, relays, metrics, Mithril archive/state, local diagnostics |
| Crypto | `crypto`, `crypto-ffi-sodium` | Hash/sign/verify inputs, KES evolution, VRF, BLS signer state, native library boundary |
| Build/test | `bean-platform`, `benchmark`, `testkit`, Gradle/Make/Nix/scripts | Dependency closure, release boundary, fixtures, readiness checks |

No tracked wallet, swarm/relay owner implementation, control-plane, sentry, ClickHouse, indexer,
analytics, or owner-operations source was found. The installed distribution closure check also
excluded all 22 forbidden downstream project JARs and shaded split utilities.

## Trust, state-machine, concurrency, and persistence inventory

- N2N and N2C sockets accept peer/client-controlled CBOR. Mux byte caps, per-protocol state
  machines, timeouts, and peer isolation are separate gates.
- ChainSync headers move through contextual validation, candidate fragments, chain selection, body
  fetch, block validation, `ChainDb`, ledger/UTxO sinks, mempool reconciliation, and forge gates.
- Transaction submission moves through wire decode, size/witness limits, phase 1, phase 2, UTxO and
  account overlays, diffusion, selection, and block construction.
- Snapshot boot crosses an HTTPS/archive boundary, Mithril manifest/certificate verification,
  operator-selected state/tables, raw UTxO cache, durable overlay, ChainDb replay, and derived
  stake/nonce/governance state.
- Durable state spans append-vs-force, file-vs-directory durability, rename ordering, sidecar
  identity, checkpoints, mmap indexes, LSM generations, volatile `k` windows, and crash recovery.
- Concurrency boundaries include per-peer virtual threads, block-fetch batches, selection/forge
  caches, ChainDb settler/syncer daemons, mempool monitor and lock-free serving snapshots, replay
  workers, Leios queues, and optional signer loops.

## Method and independent challenge

The review first inventoried modules, boundaries, and authoritative state. It then followed
peer/operator/file-controlled data into validation, selection, ledger mutation, persistence, and
recovery. Fresh-context independent reviewers covered consensus/network, ledger/codecs,
storage/build/diagnostics, and bootstrap/operator/optional services. They did not read the existing
dirty Lode review documents. A second fresh-context wave challenged the combined candidates,
searched for higher-layer gates, merged overlaps, and recalibrated severity. The primary reviewer
then independently source-traced every retained High finding and ran the bounded checks below.

The challenge rejected two Critical ratings, narrowed an overbroad Leios decoder claim to older
codecs, limited the LSM crash finding to the production Path backend, limited sidecar corruption to
writable open, and merged duplicate UTxO enumeration into the snapshot-generation root cause.

## Findings summary

“Default” means reachable in the retained normal node when the named input/path exists. “Optional”
means an explicit feature/tool must be enabled. High optional findings are not production-default.

| ID | Severity | Type | Reachability | Finding |
|---|---|---|---|---|
| BEAN-ADR-20260810-01 | High | correctness/security | public producer snapshot boot | Verified manifest does not bind selected state/tables |
| BEAN-ADR-20260810-02 | High | correctness/reliability | default snapshot node | Raw base, overlay, and fold lack one snapshot-generation identity |
| BEAN-ADR-20260810-03 | High | consensus/availability | default single-peer; stronger with `--peers` | Child block-number succession is not enforced |
| BEAN-ADR-20260810-04 | High | ledger/security | default full validation | Bootstrap-address inputs need no bootstrap witness |
| BEAN-ADR-20260810-05 | High | ledger/security | default full validation | Any reference input disables missing-script checks; input sets can overlap |
| BEAN-ADR-20260810-06 | High | ledger/correctness | default full validation | Required Plutus redeemers are not proven complete; datum completeness is also absent |
| BEAN-ADR-20260810-07 | High | ledger/correctness | default block path; submission decoder also preserves false | Non-Plutus `is_valid=false` is trusted instead of rejected |
| BEAN-ADR-20260810-08 | High | availability | default remote tx admission | Aggregate ExUnits can overflow before the pre-CEK cap |
| BEAN-ADR-20260810-09 | High | codec/ledger | default decode paths | Primary decoders accept consensus-invalid TxOut/auxiliary shapes |
| BEAN-ADR-20260810-10 | High | storage/reliability | default Path LSM | Manifest/run crash protocol lacks directory durability and full writes |
| BEAN-ADR-20260810-11 | High | availability | optional Leios | EB state, queues, and disk index retain for process lifetime |
| BEAN-ADR-20260810-12 | High | crypto/key lifetime | optional Mithril signer | Period-0 KES copy defeats forward erasure |
| BEAN-ADR-20260810-13 | High | availability/egress | optional Mithril signer | HTTP response caps occur after buffering and redirects are automatic |
| BEAN-ADR-20260810-14 | High | ledger/correctness | optional from-genesis replay | Byron replay mutates without witness/value/OBFT enforcement |
| BEAN-ADR-20260810-15 | Medium | bootstrap policy | public followers/manual bundles | Public follower is warning-only; manual “strict” roots can be self-selected |
| BEAN-ADR-20260810-16 | Medium | storage/recovery | default ChainDb | Appended-but-unforced blocks are published as settled/durable |
| BEAN-ADR-20260810-17 | Medium | storage/integrity | default writable ImmutableDb | Same-size sidecar/segment corruption is trusted |
| BEAN-ADR-20260810-18 | Medium | arithmetic/hardening | malicious invalid block | Invalid-collateral `long` arithmetic can wrap |
| BEAN-ADR-20260810-19 | Medium | availability | optional snapshot tools | Certificate-chain and turbo HTTP bodies lack cumulative/pre-allocation caps |
| BEAN-ADR-20260810-20 | Medium | reliability | optional snapshot download | Download publishes directly into the final mixed directory |
| BEAN-ADR-20260810-21 | Medium | functionality | optional Mithril signer | Signing epoch is used where retrieval epoch `C-1` is required |
| BEAN-ADR-20260810-22 | Medium | liveness | optional Leios demo producer | EB sidecar `fsync` runs before KES signing |
| BEAN-ADR-20260810-23 | Medium | codec/availability | TxSubmission2 and optional Dijkstra/demo Leios | Counts/keys are bounded too late or narrowed by casts |
| BEAN-ADR-20260810-24 | Medium | local recovery | default-off ledger checkpoint | Fixed temp, unbounded read, and incomplete durable publication |
| BEAN-ADR-20260810-25 | Low | local safety | diagnostic API only | UTxO inspection follows links and opens mutable storage |
| BEAN-ADR-20260810-26 | Low | disclosure/config | optional metrics | “localhost” metrics binds wildcard |
| BEAN-ADR-20260810-27 | Low | peer isolation | normal relay during local reorg | Local BlockFetch disappearance is charged to the peer |
| BEAN-ADR-20260810-28 | Low | process/maintainability | CI/readiness | Readiness omits available runtime/API boundary checks |

## High findings

### BEAN-ADR-20260810-01 — selected snapshot bytes are not bound to the verified manifest

**Invariant.** Strict boot must load exactly the `state` and `tables` bytes named by the verified
manifest and rooted in the correct network trust anchors.

**Evidence.** `MithrilAncillaryVerifier.java:84-109` verifies only manifest entries.
`MithrilSnapshotVerification.java:93-135` verifies that manifest but never proves that the caller's
selected state/tables are entries. `SnapshotBundleLoader.java:63-80` then independently reads the
selected `state` and sibling `tables`. `SnapshotDownloader.java:130-135,163-178` chooses the highest
numeric `ledger/<slot>` directory, including an unlisted one.

**Reachability and impact.** A party that controls downloaded archive bytes or the local snapshot
tree can add a higher unlisted ledger directory beside a valid signed bundle. Strict verification
succeeds on listed files and Bean loads arbitrary initial ledger state. A public producer can then
derive incorrect UTxO/parameters/stake and forge invalid blocks. This is not reachable by an
ordinary N2N peer. Confidence: High. Severity: High, not Critical, because honest Cardano nodes
still reject invalid output from the poisoned Bean node.

**Minimal remediation.** Make verification return an immutable verified bundle containing resolved
state/tables paths and their manifest identities. Reject selected paths that are absent, outside
the base, linked, duplicated, or mismatched. Make the downloader select only a signed ledger pair.

**Tests.** Negative: valid signed `ledger/100` plus unsigned `ledger/101` must fail strict download
and boot; selected state/table symlinks must fail. Positive: each manifest-listed real state/tables
pair loads under its matching network anchors.

### BEAN-ADR-20260810-02 — snapshot base, overlay, and live fold lack one generation identity

**Invariant.** Raw base, index, overlay, checkpoint, base point, network, schema, and source tables
must describe one durable generation; enumeration must emit each out-ref exactly once with overlay
precedence.

**Evidence.** `SnapshotUtxoStores.java:155-171` reuses `utxo.idx/dat` solely when index mtime is at
least tables mtime. `:188-197` reopens the fixed overlay when its point file exists, without binding
it to the new base. `RawUtxoStore.java:115-167` truncates/publishes the live pair without a generation
commit. `SnapshotUtxoLsm.java:860-911` emits base entries unless tombstoned, then emits every live
overlay entry; an overlay Present for the same out-ref is emitted twice. `FullNodeMain.java:676-688`
resets only an overlay ahead of the base; an older overlay under a newer base remains. The existing
`Regression_156_sigma7_seed_double_visits_overlay_over_base.java:136-239` directly characterizes
the duplicate and doubled stake.

**Reachability and impact.** Reusing a DB directory across valid snapshots with preserved/older
mtimes can attach stale base or overlay state. A crash during rebuild can expose a mixed data/index
pair. A present overlap permanently double-credits derived stake until one spend subtracts only
once. Queries, phase 1, pool distribution, leader validation, and forging can diverge. Operator
snapshot replacement or crash is sufficient; no attacker is required. Confidence: High.

**Minimal remediation.** Publish a content-addressed generation manifest containing tables digest,
network, base point, format, raw-pair identity, and overlay identity. Build in a fresh sibling
generation, force files and directory, and atomically select it. Reset/rebase the overlay on any
identity mismatch. Use one merge iterator with exact out-ref deduplication and overlay precedence.

**Tests.** Negative: snapshot A cache followed by different B with equal/older mtime rebuilds;
mismatched overlay rejects/resets; faults between data/index/manifest publication reopen old or new,
never mixed; base+overlay Present visits once and a later spend returns stake to zero. Positive:
identical generation reopens without rebuilding; base-only, overlay-only, tombstone, volatile, and
same-out-ref precedence all remain live.

### BEAN-ADR-20260810-03 — block-number succession is not enforced before adoption

**Invariant.** A child must match the parent hash, use a later slot, and have exactly
`parent.blockNo + 1`; overflow must fail before validator state or selection caches change.

**Evidence.** Default forward adoption is at `NodeFollower.java:964-990`; its linkage helper checks
only the parent hash at `:1048-1052`. `HeaderMonitor.java:369-477` checks crypto/opcert/leadership but
not contextual height. `ChainDb.java:403-433` checks hash and slot only. Multi-peer
`CandidateFragment.java:147-184` and `PeerHeaderValidator.java:359-488` omit the same relation;
`ChainOrder.java:70-74` prefers the supplied higher number and `MultiPeerFollower.java:3879-3943`
publishes it before body fetch. `ImmutableDb.java:215-240` rejects the gap only during later
settlement. `SinglePeerValidationWindow.java:203-230` proves the exact check exists, but only for
buffered fork reorgs.

**Reachability and impact.** A legitimate scheduled leader can sign a parent-linked, later-slot
header with `N+2` or `Long.MAX_VALUE` and provide a matching body. This requires leader signing
capability, not a relay-only peer. Default single-peer accepts the volatile tip. Optional multi-peer
also lets a header-only candidate dominate selection and suppress forging before body fetch. Later
honest heights lose to the inflated number, while settlement retries the non-contiguous front and
can reach backpressure. Confidence: High.

**Minimal remediation.** One contextual extension validator must be used by followers, candidate
fragments, `ChainDb.addBlock`, and fork-switch preflight. Candidate fragments must carry trusted
anchor block number and slot.

**Tests.** Negative: crypto-valid `N+2`, repeated `N`, `Long.MAX_VALUE`, first child after snapshot,
and internal branch gap leave candidate, cache, forge decision, ChainDb, indexes, and sinks unchanged.
Positive: `N+1`, valid snapshot successor, exact-height reorg, and replay/idempotent delivery pass.

### BEAN-ADR-20260810-04 — bootstrap-address inputs bypass bootstrap witnesses

**Invariant.** Every bootstrap-address input needs a structurally valid witness whose signature,
key, chain code, and attributes bind it to the spent Byron address; malformed addresses must not
share the same sentinel.

**Evidence.** `ConwayTx.java:1220-1224` consumes and discards witness-set key 2.
`Addresses.java:66-77` maps both bootstrap and malformed-short addresses to null credential.
`LedgerValidator.java:1235-1259`, especially `:1242-1244`, skips requirements for null. `Witnessing.java:47-70`
checks Shelley vkey witnesses only. Snapshot and block outputs reach this representation through
`ConwayOutputCodec.java:46-57` and `LedgerValidator.java:1826-1841`. Several tests explicitly use a
`0x80` no-credential output as witness-free funding, showing the behavior is established in fixtures.

**Reachability and impact.** Live Cardano UTxO can contain bootstrap addresses. Remote submission
can make a Bean producer admit/diffuse/forge a spend with no bootstrap witness; a malicious leader
can make a Bean follower accept the same phase-1 transition. Honest nodes reject it, so this review
does not claim canonical-chain theft. Confidence: High. Severity corrected from proposed Critical
to High.

**Minimal remediation.** Preserve typed bootstrap witnesses, add a discriminated address type, and
verify exact Byron witness/address binding with the existing crypto library. Do not hand-roll crypto.

**Tests.** Negative: absent, wrong, swapped, malformed, duplicate, and bad-signature bootstrap
witnesses through mempool and block paths; short/invalid/CRC-bad addresses must fail decode. Positive:
real valid bootstrap address/witness fixtures and ordinary Shelley key/script addresses pass.

### BEAN-ADR-20260810-05 — unrelated reference inputs launder missing scripts

**Invariant.** Every needed script hash and purpose must resolve to the matching witness or matching
reference output; spending inputs and reference inputs must be disjoint.

**Evidence.** `LedgerValidator.java:1379-1399` returns before comparing needed/provided hashes when
`usesReferenceScripts` is true. `:1490-1506` defines that as any reference input or any spent output
with any reference script. `:1456-1469` computes needed hashes. `Transaction.java:67-75` collapses
read inputs, while the defined `BabbageNonDisjointRefInputs` error at `ConwayApplyTxErr.java:432-440`
has no live emitter. Exact Plutus reference resolution already exists at
`Phase2Validator.java:655-684`, but it is not used for phase-1 completeness. Native reference script
bodies are not retained in `UtxoEntry.java:39-47,104-130`.

**Reachability and impact.** A remote transaction can spend a script output, omit the script and
redeemer, and add any existing unrelated reference input—or repeat the spend as a reference input.
Default full mempool and followed-block phase 1 accept the missing script. The same issue reaches
mint, reward, certificate, governance, and Dijkstra guard needs. Bean can forge/adopt a block honest
nodes reject. Confidence: High.

**Minimal remediation.** Replace the global boolean with an authoritative provided-script map keyed
by hash and type. Reject input-set intersection. Preserve and evaluate native reference bodies.

**Tests.** Negative: same input in both sets, unrelated ordinary reference, wrong-hash native/Plutus
reference, and missing script for every purpose. Positive: exact Plutus reference plus redeemer and
exact satisfied native reference pass; exact native false fails.

### BEAN-ADR-20260810-06 — required Plutus artefacts are not proven complete

**Invariant.** Each required Plutus purpose must have the exact redeemer pointer. A hash-datum spend
must have its matching datum. Supplemental datums must be limited. These checks precede evaluation.

**Evidence.** `Phase2Validator.java:108-112` returns valid when the redeemer list is empty, then
`:121-195` evaluates only supplied redeemers. No live rule compares required purposes to pointers,
although `ConwayApplyTxErr.java:707-720,809-816` defines missing/supplemental errors.
`ScriptContextBuilder.java:1198-1236` returns null for an unresolved spending datum and `:1241-1243`
converts it to unit. The independent challenge confirmed missing-redeemer reachability; datum
exploitation has medium confidence because no focused positive script fixture was run.

**Reachability and impact.** With its Plutus script present but required redeemer absent, a remote
transaction passes phase 2 as valid. A missing hash datum can be substituted with unit for a script
that accepts it, while upstream rejects before evaluation. Bean can diffuse/forge invalid
transactions and miss equivalent block divergence. Confidence: High for redeemers, Medium for the
datum subcase.

**Minimal remediation.** Derive one exact purpose plan `(tag,index,scriptHash,datum requirement)` and
use it for phase 1, phase 2, mempool, block, and Dijkstra paths.

**Tests.** Negative: absent/wrong/duplicate pointer for all six purposes; missing/wrong/extra datum.
Positive: exact pointer, inline datum, exact hash datum, legal supplemental datum, and native-only
transactions without redeemers.

### BEAN-ADR-20260810-07 — non-Plutus false validity tags are trusted

**Invariant.** Standalone submissions are valid transactions. In a block, a non-Plutus transaction
has a trivially successful phase 2 and cannot declare `is_valid=false`.

**Evidence.** `ConwayTx.java:81-116` accepts and preserves the standalone bool. `Mempool.Tx.decode`
keeps it at `Mempool.java:140-150`; `validateInAccountsPass` evaluates phase 2 only when
`hasPlutus()` at `:2683-2717`; `toRawTx` preserves false at `:189-194`. On the block path,
`LedgerValidator.java:455-516` logs validity divergence only when `hasPlutus`, then `:492-495`
routes every false tag directly to collateral application. `BlockValidator.java:373-386` has the
same artefact gate.

**Reachability and impact.** Despite a challenge suggestion that submission is always true, the
production decoder preserves peer-supplied false and no subsequent non-Plutus check rejects it.
Mempool state applies the regular transaction while forge bytes carry false; block semantics consume
collateral. A malicious leader can also submit the false-tag block directly. This creates local
state/forge divergence and invalid blocks. Confidence: High.

**Minimal remediation.** Reject false standalone submissions, derive forge validity locally, and
compare declared/computed validity for every block transaction.

**Tests.** Negative: false key transaction with/without collateral in mempool and block; phase-2
valid Plutus marked false. Positive: true key transaction and genuinely phase-2-failed Plutus marked
false consume only valid collateral.

### BEAN-ADR-20260810-08 — ExUnits summation wraps before CEK protection

**Invariant.** The exact nonnegative sum of redeemer CPU/memory budgets must be at most protocol
limits before any script evaluation.

**Evidence.** `ConwayTx.java:1290-1325` decodes Word64 budgets into signed `long`.
`LedgerValidator.java:826-854` uses unchecked `+=`; two `Long.MAX_VALUE` values wrap negative and
bypass the `>` cap. `Mempool.java:2694-2717` relies on this cheap cap before CEK while holding the
synchronized admission monitor. `Phase2Validator.java:160-171` then gives each redeemer its declared
budget.

**Reachability and impact.** A remote submitted transaction with two overflowing redeemers and a
costly/nonterminating script can receive near-unbounded CEK budgets and stall all mempool traffic.
The 1 MiB transaction cap does not bound execution steps. Confidence: High.

**Minimal remediation.** Reject unsupported unsigned values, reject negative decoded budgets, and
sum with checked subtraction or `BigInteger` before CEK.

**Tests.** Negative: two maxima, independent CPU/memory overflow, raw `2^63`, and max+1 all reject
without evaluator invocation. Positive: exact limit and normal multi-redeemer sum evaluate.

### BEAN-ADR-20260810-09 — primary transaction decoding accepts invalid wire states

**Invariant.** Mandatory fields, exact shapes, address grammar, auxiliary-data grammar, hashes, and
full consumption must be enforced by the primary decoder on both submission and block paths.

**Evidence.** `ConwayOutputCodec.java:212-245` defaults a missing address to empty and value to zero,
without presence/duplicate enforcement. `Addresses.java:54-77` maps empty/malformed to network `-1`
and null credential; `LedgerValidator.java:877-889` rejects only known mismatched networks.
`ConwayTx.java:94-99,183-215` accepts broad auxiliary CBOR and returns on unrecognized shapes.
`Mempool.java:2777-2790` checks only hash/presence, while `LedgerValidator.applyBlockTransaction`
at `:455-516` does not run equivalent auxiliary hash/grammar checks. `StrictWireValidation.java:26-73`
contains additional exact checks but defaults off; Dijkstra is excluded from parts of it.

**Reachability and impact.** A remote transaction can create a value-bearing output with no valid
address and later spend it witness-free, or carry matching-hash but invalid auxiliary data. Bean can
forge/adopt a block upstream rejects. Confidence: High for missing TxOut fields/address; High for
the absent block auxiliary checks; Medium for every auxiliary grammar variant.

**Minimal remediation.** Put exact era grammar in one primary decoder. Use a discriminated address
type and mandatory-field builder. Keep optional strict validation only as diagnostics, not as the
consensus gate.

**Tests.** Negative: missing/duplicate address or value, empty/short address, bad bootstrap CRC,
unknown required shape, scalar/random auxiliary data, malformed tags, trailing data, and hash
mismatch on both paths. Positive: valid Shelley/bootstrap outputs, legal non-minimal integer forms
known to be accepted upstream, and valid metadata/native/Plutus auxiliary forms.

### BEAN-ADR-20260810-10 — production Path LSM has an incomplete crash protocol

**Invariant.** A committed LSM generation must force run files and their directory, fully write and
force the manifest, atomically rename it, force the directory, and only then delete old runs.

**Evidence.** Run files are forced at `UtxoRun.java:135-219,317-404`, but the Path path does not
force the parent directory. `Manifest.java:63-80` uses one unchecked `FileChannel.write`, forces the
temp, renames, but does not force the directory. Compaction/deletion at
`LsmUtxoStore.java:675-706,908-918,1041-1053` can remove old runs without Path directory durability.
Normal node reachability is `SnapshotUtxoStores.java:188-197`. The secure/provider variants already
force directories and are not affected.

**Reachability and impact.** Power loss can restore an old manifest after old runs have durably
disappeared, or a short write can publish a truncated manifest. The overlay then cannot reopen,
causing production recovery failure. Confidence: High.

**Minimal remediation.** Route production through the existing secure-directory backend; use a
write-fully loop and one crash-order implementation. Retire the weaker Path persistence branch.

**Tests.** Fault at every force/rename/delete boundary and inject short writes. Reopen must see the
complete old or new generation. Positive lookup/scan/flush/compaction must be byte-equivalent across
backends before the Path branch is removed.

### BEAN-ADR-20260810-11 — Leios state has no retention frontier

**Invariant.** EB bodies, closures, votes, arrival order, subscriber lag, and durable records must
share a bounded certification/settlement retention horizon.

**Evidence.** `LeiosRelayStore.java:50-59,78-103,217-258` retains EBs, transactions, markers, order,
and unbounded subscriber queues. `LeiosProducerStore.java:63-115,199-219` retains EBs/closures/queues.
`LeiosProducerService.java:125-179` retains correlated maps/sets. `EbTxStore.java:58-62,115-122,217-235`
keeps an append-only file and process-lifetime index. Enabled Leios wiring is reachable from
`FullNodeMain.java:371-386`.

**Reachability and impact.** Valid remote Leios traffic, local production, or one slow subscriber
grows heap/disk and restart scan cost for process lifetime. Confidence: High. This is optional
Leios, not public Cardano default.

**Minimal remediation.** One owner advances a finalized horizon and prunes every correlated store,
queue, and disk segment atomically. Disconnect/coalesce bounded laggards.

**Tests.** Publish more than the horizon with a stalled subscriber, settle/prune, and prove bounded
memory/index/queue/disk plus correct active-window fetch, rollback, certification, and restart.

### BEAN-ADR-20260810-12 — optional signer retains the period-0 KES secret

**Invariant.** After KES evolution, no component may retain or reconstruct spent-period material;
all secret copies must be explicitly destroyed.

**Evidence.** The forge evolves and zeroizes its key at `ForgeLoop.java:253-263,1341-1360`.
`MithrilSignerKeyCustody.java:37-42,52-57,114-131,196-210` separately serializes and retains a
pristine period-0 key and reconstructs earlier material. `MithrilSignerLoop.java:280-285` stops only
the thread; historical BLS entries also remain.

**Reachability and impact.** Enabling the signer on a producer defeats the forge's forward-erasure
property. A later heap/core disclosure can recover period-0 KES state. This review did not access a
secret or test extraction. Confidence: High.

**Minimal remediation.** Share a narrow current-period KES-sign operation with the forge; never copy
or serialize period 0. Add explicit destruction and bounded BLS-key retention.

**Tests.** After evolution to N, signer custody cannot sign a prior period and contains no base
serialization; stop zeroizes all retained arrays. Current-period block forging and registration
still work.

### BEAN-ADR-20260810-13 — optional signer HTTP limits are post-allocation

**Invariant.** Every response, including errors and POSTs, must be capped in bytes while streaming;
each redirect must satisfy one explicit same-origin/public-HTTPS policy.

**Evidence.** `HttpSignerAggregatorClient.java:43-57` enables `Redirect.NORMAL`, contrary to its
no-cross-host contract. `:116-151` uses `BodyHandlers.ofString`; GET checks `String.length` after
buffering/status and POST has no cap. The initial URI is not passed through the snapshot client's
public-host policy.

**Reachability and impact.** An opt-in configured/compromised aggregator can exhaust the producer
heap or redirect signed protocol submissions to another HTTPS host. No secret key bytes are in the
HTTP body, so this review does not claim key exfiltration. Confidence: High.

**Minimal remediation.** Disable automatic redirects. Validate initial and each hop. Use a shared
max+1 streaming reader for every method/status.

**Tests.** Negative: oversized fixed/chunked GET, POST, and error bodies; cross-host/internal
redirects. Positive: exact cap, normal JSON, and documented allowed same-origin behavior.

### BEAN-ADR-20260810-14 — optional from-genesis Byron replay is not trustless validation

**Invariant.** Before mutation/persistence, Byron history needs exact decoding, OBFT/header
authentication, input completeness, witness/address binding, and nonnegative value conservation.

**Evidence.** `ByronTx.java:92-148` skips unsupported witness/input tags and does not prove exact
shapes. `ByronUtxoReplay.java:96-119` removes resolved inputs and adds outputs without witness or
conservation enforcement. `MultiEraReplay.java:324-365` batch-verifies only SegWit witnesses and
`:501-521` mutates Byron UTxO while merely counting dangling inputs. `ByronBlock.java:44-46` records
OBFT leadership verification as future work.

**Reachability and impact.** Optional fresh from-genesis/turbo replay can accept a selected malicious
Byron prefix and carry inflated outputs into Shelley. This is not the normal Mithril snapshot path.
Confidence: High on code behavior, Medium on intended product severity because source labels parts
staged/deferred.

**Minimal remediation.** Do not call the path trustless or persist results until the complete Byron
transition is fail-closed. Otherwise explicitly limit it to trusted/offline diagnostics.

**Tests.** Negative inflation, dangling input, missing/wrong/swapped signature, unknown tags,
witness-count mismatch, and OBFT failure must leave UTxO/store unchanged. Positive real Byron
fixtures must replay through transition.

## Medium findings

### BEAN-ADR-20260810-15 — snapshot policy and trust-root ambiguity

`NodeBootstrap.java:67-89` makes only public producers strict; public followers use `WARN_ONLY`.
Missing manifest/chain/digests warn and continue at `MithrilSnapshotVerification.java:109-112,151-156,195-210,291-300`.
Manual strict boot accepts an override/adjacent ancillary key at `:116-129` and adjacent genesis key
at `:151-171`. The broad “all normal roots are mutable” hypothesis was rejected: the official
downloader uses fixed per-network endpoints and overwrites extracted roots with bundled keys at
`SnapshotDownloader.java:53-58,106-110,154-160`.

Invariant: public-network verification anchors must be network-pinned; insecure/custom roots need a
separate explicit policy. A poisoned follower can serve bad N2C state but cannot forge directly.
Confidence: High. Remediation: strict for all public snapshots; bundled-root equality on public
networks; explicit custom-network escape hatch. Tests: unsigned public follower fails; arbitrary and
wrong-network roots fail; valid matching roots and explicit dev custom roots pass.

### BEAN-ADR-20260810-16 — ChainDb exposes an unforced durable frontier

Production settlement uses `immutable.append(..., false)` at `ChainDb.java:349-355`; the settler
marks sync owed and removes volatile state at `:668-684`. `awaitSettled` has no force barrier at
`:754-779`, `settledTip` calls the immutable tip durable at `:1210-1218`, and force runs on a one-second
syncer at `:795-812`. Ledger/nonce/overlay checkpointers consume that frontier.

Invariant: “settled/durable” means power-loss durable. Power loss can lose a tail already named by a
forced checkpoint. Restart validation generally rejects/realigns it, so independent challenge
reduced this from consensus corruption to Medium recovery/availability. Tests must latch force and
prove no frontier/checkpoint publication before it; after force, reopen must preserve it. Preserve
adoption throughput: benchmark force-per-block versus explicit durable batches before simplifying.
Power loss or force failure is the required condition; no peer capability is needed. Confidence:
High.

### BEAN-ADR-20260810-17 — writable ImmutableDb trusts same-size sidecar corruption

Writable open takes `loadIndex` without audit scan at `ImmutableDb.java:170-199`; validation at
`:797-913` checks IDs, sizes, offsets, and ranges but not record identity. Reads trust offsets at
`Segment.java:153-167` and `ImmutableDb.java:452-470`. Default node opens writable. Read-only mode
already discards/scans the sidecar and is not affected.

Invariant: a sidecar is a hint, never authority without content binding. Same-size bitrot/tampering
can serve a wrong record. This requires local disk corruption, so severity is Medium. Test a complete
same-length record mutation with unchanged sidecar; writable reopen must reject or rescan. Unchanged
data retains a measured fast path.

### BEAN-ADR-20260810-18 — invalid-collateral arithmetic uses wrapping `long`

`LedgerValidator.java:543-645` uses unchecked input sums, `returned + total`, subtraction, and
percentage products. `ConwayOutputCodec.java:263-269` stores Word64 coin in signed `long`. This can
wrap on malformed extreme values. Independent challenge rejected a Critical/High public-state claim:
normal total ADA and protocol parameters bound ordinary operands. Treat as Medium hardening unless a
focused raw vector proves upstream-accepted reachability.

Invariant: coin/collateral arithmetic is exact unsigned/wider arithmetic. Tests: wrap vector,
boundary sums/products, exact equality, and state unchanged; normal collateral remains positive.

### BEAN-ADR-20260810-19 — optional bootstrap HTTP has incomplete cumulative bounds

`MithrilAggregatorClient.java:106-121,179-249` caps each certificate but retains up to 20,000 without
a total-byte budget or cycle set. `HttpChunkSource.java:67-76` buffers an unbounded byte array, with
eight default turbo fetchers at `TurboChunkSyncMain.java:51-57,106-113`. These are optional download
tools, so challenge reduced them from High to Medium.

Invariant: per-response, cumulative, count, and concurrent bytes are bounded before allocation.
Tests: under-cap certificates exceeding total and a two-node cycle fail early; fixed/chunked turbo
bodies stop at max+1; normal finite chain and exact-size chunk pass.
Reachability requires the optional downloader/turbo mirror and a malicious or faulty configured
server. Confidence: High.

### BEAN-ADR-20260810-20 — snapshot download publishes in place

`SnapshotDownloader.java:61-65,83-110,140-169` extracts/writes directly to the final DB root, leaves
partial output on failure, and selects across old and new ledger children. `MithrilArchive.java:130-162`
writes archive entries to final paths. This overlaps findings 01/02: a stale higher directory can be
selected and an interrupted refresh can mix generations.

Invariant: failed refresh leaves the prior verified generation untouched; completed refresh appears
atomically. Tests fault every phase and prove old/new-only visibility. Remediation: fresh sibling
staging, full verify/force, then atomic version pointer/directory selection.
Failure requires an interrupted/failing optional download or a pre-existing mixed root. Confidence:
High.

### BEAN-ADR-20260810-21 — optional signer uses epoch C instead of retrieval epoch C-1

`MithrilSignerLoop.java:84-92` states the retrieval offset, but `:293-320,380-420,440-503` uses the
signing epoch for registered set, verification key, stake, and BLS secret. Tests build same-epoch
fixtures and mask it. The result is `NOT_ELIGIBLE` or a wrong AVK/key after warm-up, not node
consensus corruption. Confidence: High; Medium functional severity.

Use distinct `RegistrationEpoch`, `SigningEpoch`, and `RetrievalEpoch` types. Negative test supplies
different C and C-1 keys; only C-1 may submit. Positive entity beacon remains C while C-1 key/stake
verifies.

### BEAN-ADR-20260810-22 — demo EB persistence is before KES signing

`ForgeLoop.java:1004-1022` reserves overflow before body/header signing at `:1103-1145`.
`LeiosProducerService.java:1017-1046,1194-1212` mirrors it; `LeiosRelayStore.java:90-103` invokes the
observer synchronously; `EbTxStore.java:148-164` calls `force(true)`. Dijkstra-v2 demo wire plus
overflow is required. A slow disk can spend the leader slot before signing. Confidence: High.

Keep in-memory closure publication synchronous, but move durable sidecar work to a bounded
post-ChainDb-append writer. Test a blocked persistence observer does not delay sign/append; later
release must meet the documented durable boundary; abort must not publish a false canonical record.

### BEAN-ADR-20260810-23 — selected list/count/key checks occur too late

`TxSubmission2.java:225-239` materializes definite/indefinite lists before server limits at
`TxSubmission2Server.java:107-150`; the 721 KiB mux cap limits severity. Modern `LeiosCbor.java:110-137`
does reject before allocation, so the broad modern-Leios hypothesis was rejected. Older
`EndorserBlock.java:121-133` and `DemoLeiosFetch.java:286-311` loop declared counts under a 16 MiB
mux cap. `ConwayBlockBody.java:208-246` preallocates from a Dijkstra transaction count, and
`DijkstraTx.java:214-305` narrows full-width keys to `int`.

Invariant: exact arity/key domain and message-specific item caps apply during decode before
allocation. Tests cover definite/indefinite limit+1, tiny body with huge count, 32-byte IDs, aliased
`2^32+k` keys, exact limits, and legal Dijkstra 3-element forms.
TxSubmission2 is default N2N but byte-capped; Dijkstra/demo paths are optional. A peer controls the
declared lists/counts. Confidence: High.

### BEAN-ADR-20260810-24 — optional ledger checkpoint file handling is unbounded/incompletely durable

`LedgerCheckpointStore.java:119-179` uses shared `ledger-checkpoint.tmp`, `Files.write`, rename with a
non-atomic fallback, no file/directory force, follows the final path, and `readAllBytes`. The feature
is default off at `LedgerCheckpointResume.java:73-101`. Checksum/point validation fails closed, so
missing fsync alone loses an optimization rather than corrupting ledger state; the material risks
are local oversized-file OOM and writer races.

Use the common bounded atomic-blob primitive. Tests: sparse/oversized file rejects before
allocation; two writers use unique temps and publish one complete value; injected crash reopens old
or new; valid checkpoint resumes.
Reachability requires the default-off checkpoint feature plus a local oversized/corrupt file,
concurrent writer, or crash. Confidence: High.

## Low findings

### BEAN-ADR-20260810-25 — diagnostic UTxO inspection is not read-only

`UtxoDiagnostics.java:136-147,199-240` follows overlay/directory links and opens writable
`ImmutableDb`; close writes/forces the index at `ImmutableDb.java:408-428`. No production caller was
found. Replace it with bounded `openReadOnly`/no-follow helpers already modeled by `EtaDiagnostics`.
Test target tree and mtimes are unchanged for valid, corrupt, missing, oversized, and symlink paths.
An operator-selected path or local link is required. Confidence: High.

### BEAN-ADR-20260810-26 — optional metrics binds wildcard

`MetricsServer.java:42-44` uses `new InetSocketAddress(port)`, while `FullNodeMain.java:983-992`
advertises localhost. Metrics default off. Bind loopback by default and require an explicit address
for remote scraping. Test socket local address, loopback reachability, and explicit remote opt-in.
Reachability requires `--metrics-port` and a network route to the host. Confidence: High.

### BEAN-ADR-20260810-27 — a local BlockFetch race is charged to the peer

`BlockFetchServer.java:172-218` preflights points but not stable bodies; a body disappearing after
`StartBatch` throws at `:144-160`, and the generic catch at `:104-124` records a peer violation.
`ChainDbChainReader.java:163-179` is a live lookup. Latch preflight, locally roll back, then prove no
peer violation and the chosen local-race response. Impact is an honest-peer disconnect/false metric.
An ordinary local volatile reorg during serving is sufficient. Confidence: High.

### BEAN-ADR-20260810-28 — readiness does not compose available boundary checks

`.github/workflows/ci.yml:13-24` runs only `make policy-check`. `Makefile:21-38` does not invoke
`check-local-node-distribution-closure.sh` or `check-node-diagnostics-supported-api.sh`; both passed
when run directly. Add a hermetic `boundary-check` and make readiness depend on it. A forbidden-JAR
fixture must fail; the current retained distribution and supported diagnostics consumer must pass.
The risk is process/boundary regression accepted by CI, not runtime remote exploitation. Confidence:
High.

## Simplification and clarity backlog

These are proposals, not authorized edits. “Safe cleanup” retains behavior. “Redesign” changes
admission, persistence, or retention and starts with characterization tests.

### Safe cleanup, ordered by safety/value

1. **One contextual chain-extension predicate.** Preserve exact parent hash/number/slot, replay
   idempotency, snapshot first-child, and reorg behavior. Characterize all positive paths before
   replacing four partial checks. Expected reduction: four independently drifting predicates to one
   typed transition; roughly 30–60 lines and several invalid state combinations removed.
2. **One `DurableAtomicBlob` for small sidecars.** Preserve old-or-new visibility, checksums, no-follow,
   and crash recovery. Contract-test full write, file force, atomic rename, directory force, unique
   temp, and bounded read. Expected reduction: ledger/nonce/manifest/signer/checkpoint temp/rename
   state machines collapse to one implementation; dozens of error branches removed.
3. **One bounded HTTP/redirect reader.** Preserve under-cap JSON/archive behavior and explicit public
   URI policy. Apply max+1 streaming, total budget, cycle detection, and manual redirects. Expected
   reduction: three clients' distinct post-buffer checks and redirect rules become one boundary.
4. **One read-only diagnostics adapter.** Preserve verdict math and bounded inspection; use
   `ImmutableDb.openReadOnly`, no-follow point reads, and no writes. Expected reduction: mutable-open
   mode and about 30–50 lines of duplicate disk handling disappear.
5. **One Make boundary target.** Preserve local build/test commands and readiness strings. Compose
   distribution closure and diagnostics API fixtures. Expected reduction: one authoritative CI
   readiness path instead of scripts that can silently be skipped.

### Behavior-changing redesign, ordered by risk/value

1. **Authoritative ledger purpose plan.** A strong type holds needed script, resolved provider,
   redeemer pointer, and datum requirement. Phase 1, phase 2, mempool, block, and Dijkstra consume it.
   Preserve all six script purposes, reference scripts, native evaluation, valid redeemers/datums,
   and positive Plutus liveness. Expected reduction: `usesReferenceScripts`, `hasPlutus`, duplicate
   hash scans, and several fail-open states collapse to one plan.
2. **Content-addressed snapshot generation.** Bind verified state/tables, raw pair, overlay,
   checkpoint, point, network, and schema. Preserve fast reopen of an identical snapshot and all
   overlay/query/replay behavior. Expected reduction: mtime, point-file, directory-name, and
   caller-selected-path heuristics become one identity and one publication state machine.
3. **Use only the secure-directory LSM backend.** First prove Path/provider functional equivalence
   and crash-old-or-new behavior. Expected reduction: hundreds of lines/branches across run,
   manifest, deletion, and compaction persistence; one weaker crash state machine disappears.
4. **One explicit durable ChainDb frontier.** Preserve async adoption throughput, `k` rollback, and
   bounded shutdown. A forced batch advances the durable frontier; checkpointers can consume only
   that frontier. Benchmark before considering the simpler force-each-settlement variant. Expected
   reduction: “appended”, “settled”, and “durable” stop being contradictory states.
5. **One Leios retention owner.** Preserve active-window fetch, late but bounded subscribers,
   certification, rollback, and restart. Expected reduction: multiple process-lifetime maps/queues
   become `O(horizon)` and one coordinated prune transition.
6. **Strict primary era decoders and strong address/coin types.** Preserve accepted on-chain
   non-minimal CBOR and era-specific Conway/Dijkstra envelopes. Replace null/malformed address
   sentinels and signed-Word64 ambiguity. Expected reduction: optional post-decode strict scans and
   unreachable invalid record states disappear.

## Positive behavior and liveness that must not regress

- Valid `N+1` headers, snapshot successors, bounded reorgs, trusted re-anchors, and duplicate
  delivery remain live; body fetch and forge gates do not wait on unrelated peers.
- Correct Byron bootstrap witnesses and ordinary Shelley vkey/native witnesses pass. Valid native
  and Plutus reference scripts work for every purpose.
- Valid Plutus transactions retain exact redeemer ordering, datum resolution, cost model, execution
  units, validity interval, and script-context behavior. Exact ExUnits limits pass.
- Valid key-only standalone transactions remain `is_valid=true`; genuine phase-2 failures consume
  collateral and do not apply regular inputs/outputs.
- Valid upstream-accepted CBOR leniency remains, including known non-minimal integers and accepted
  empty-multiasset representation. Conway four-element and Dijkstra three-element transactions
  remain byte-faithful.
- Identical verified snapshot generations reopen without a multi-gigabyte rebuild. Correct overlays
  resume only with the matching base/checkpoint. Each UTxO appears once with overlay precedence.
- Crash recovery sees a complete old or new generation, never a mixture. Adoption remains
  asynchronous and does not block on multi-minute rebuilds or per-block global formatting.
- In-memory Leios EB closure remains immediately fetchable after announcement/header publication;
  disk persistence leaves the pre-sign path and bounded retention does not prune the active window.
- Mithril signer uses the correct current KES period and retrieval epoch; under-cap aggregator
  traffic remains functional. Explicit dev/custom-network workflows remain possible and loud.

## Rejected hypotheses and meaningful non-findings

- No Critical issue remained after independent challenge. Proposed canonical fund theft through
  missing bootstrap witnesses was rejected because honest Cardano validation rejects the block.
- Official snapshot downloads do copy bundled network-specific trust roots after extraction. The
  self-rooted issue is constrained to manual/operator-selected boot and the separate selected-file
  binding defect.
- Modern `LeiosCbor` applies list caps before allocation. The late-cap issue is limited to named
  TxSubmission2 and older/demo/Dijkstra codecs.
- Secure/provider LSM persistence forces parent directories; only the production-reachable legacy
  Path branch has the reported crash gap.
- Read-only ImmutableDb diagnostics rescan nonempty segments; only writable open trusts the sidecar.
- Mithril archive extraction has entry, per-entry, total, compression-ratio, and normalized-path
  bounds. `MithrilAggregatorClient` manually validates redirects for archive/data downloads; the
  signer client is a separate weaker implementation.
- Mux frames have known protocol IDs, byte caps, CBOR depth bounds, write watchdogs, and close
  wakeups. BlockFetch client bounds count and cumulative bytes.
- `FetchedBlockVerifier` binds body, body hash, header, era, slot, and offered block number. The
  defect is parent-to-child number succession.
- `failOpenOrBan` does not adopt a rejected header. Candidate atomic snapshots, hash linkage,
  `k`-depth checks, and commit guards were not disproved.
- Normal Conway/Dijkstra value conservation uses `BigInteger`. Only invalid-collateral `long`
  hardening remained.
- `CborReader` rejects truncation, invalid position advances, sign-bit container counts, and uses an
  iterative bounded skip. No new UPLC recursion/depth or crypto/FFI memory-safety defect was found.
- Native libsodium is required by production entry points. No new hand-rolled cryptography was
  introduced or recommended.
- N2C socket permission handling, dependency locking/verification, reproducible archives, release
  fail-closed targets, and retained distribution closure passed review.
- Mempool has a 1 MiB predecode tx cap, 1,024 vkey-witness cap, and orders its declared ExUnits check
  before CEK. The finding is the unchecked aggregate arithmetic, not absence of those gates.

## Bounded commands and outcomes

All build/test commands used Nix offline mode, Gradle offline mode, one worker, and wall-clock
timeouts. No fuzzer or build was left unbounded.

Read-only inventory and preservation commands included `pwd`, `git status --short --branch`,
`git branch --show-current`, `git rev-parse HEAD`, `git diff --stat`,
`find . -name AGENTS.md -o -name CONTEXT.md`, `rg --files`, targeted `rg -n`, and bounded `sed`/`nl`
source reads.

```text
timeout 120 make policy-check
```

Passed; printed `READY_OWNER_SPECIFIC_NOTICE_ASSEMBLY` and `READY_ZW3RK_NODE_ONLY`.

```text
timeout 120 scripts/check-no-nul-bytes.sh
timeout 120 scripts/test/no-nul-bytes-test.sh
```

Passed; 1,863 tracked text/source files checked.

```text
timeout 120 nix --offline develop -c gradle --version
```

Passed: Gradle 9.4.1, Java 25.0.3.

```text
timeout 600 nix --offline develop -c gradle --offline --no-daemon --max-workers=1 \
  --dependency-verification strict :node-app:test \
  --tests 'com.zw3rk.bean.node.mithril.MithrilSignerLiveWiringTest' \
  --tests 'com.zw3rk.bean.node.mithril.MithrilArchiveTest' \
  --tests 'com.zw3rk.bean.node.mithril.regression.Regression_boot01_mithril_bounds_and_ssrf' \
  --tests 'com.zw3rk.bean.node.MithrilSnapshotVerificationTest' \
  --tests 'com.zw3rk.bean.node.sync.HttpChunkSourceTest' \
  --tests 'com.zw3rk.bean.node.perf.MetricsServerTest'
```

Passed in 16 seconds; 48 tasks. These positive tests do not cover the newly designed negative cases.

```text
timeout 1800 nix --offline develop -c gradle --offline --no-daemon --max-workers=1 \
  --dependency-verification strict check
```

Stopped at `:consensus:test`: 456 tests, one failure. A positive synthetic checkpoint fixture uses a
one-byte point hash and now fails the 32-byte checkpoint identity invariant.

```text
timeout 1800 nix --offline develop -c gradle --offline --no-daemon --max-workers=1 \
  --dependency-verification strict --continue check
```

Completed in 7m07s with exit 1. Consensus had the same one failure. `node-app` ran 1,993 tests: 10
failed, 18 skipped. Eight failures used invalid synthetic checkpoint identities. The fast-restart
fixture used the three-argument `ChainDb` constructor that intentionally has no recovery validator,
so it failed closed rather than resuming volatile data. `MempoolTxProviderLockFreeServeTest` failed
one timing threshold.

```text
timeout 600 nix --offline develop -c gradle --offline --no-daemon --max-workers=1 \
  --dependency-verification strict :node-app:test \
  --tests 'com.zw3rk.bean.node.regression.Regression_fast_restart_volatile_window_resumed_from_disk' \
  --tests 'com.zw3rk.bean.node.relay.MempoolTxProviderLockFreeServeTest'
```

Six tests ran. The fast-restart stale-constructor fixture failed again; the lock-free timing test
passed on rerun, so it is classified as flaky rather than a deterministic defect.

```text
timeout 600 nix --offline develop -c gradle --offline --no-daemon --max-workers=1 \
  --dependency-verification strict :consensus:test \
  --tests 'com.zw3rk.bean.consensus.utxo.regression.Regression_156_sigma7_seed_double_visits_overlay_over_base.anOverlayDisjointFromTheBaseSeedsEachOutputExactlyOnce' \
  --tests 'com.zw3rk.bean.consensus.utxo.regression.Regression_156_sigma7_seed_double_visits_overlay_over_base.anOutputLiveInBothBaseAndOverlayIsSeededTwice'
```

Passed. The positive disjoint control visits once; the negative characterization confirms the same
out-ref is currently visited twice.

```text
timeout 120 scripts/check-local-artifact-publication.sh
timeout 120 scripts/check-node-diagnostics-supported-api.sh
timeout 600 nix --offline develop -c gradle --offline --no-daemon --max-workers=1 \
  --dependency-verification strict :node-app:installDist
timeout 120 nix --offline develop -c scripts/check-local-node-distribution-closure.sh \
  --bundle node-app/build/install/node-app
```

All passed. The distribution check excluded all 22 forbidden project artifacts. An initial host-only
closure invocation could not run because the host shell has no `java`/`jar`; the Nix invocation is
the valid result.

Parallel reviewers also ran bounded focused storage/diagnostics/observability tests. Their combined
storage test command reached its 240-second timeout without a reported failure; it is not counted as
a pass.

## Checks skipped or blocked

- The full `check` result is blocked by the exact existing synthetic fixture failures above. This
  review did not modify those positive fixtures because owner authorization is still absent.
  Invalid checkpoint identities occurred in `Regression_genesis_overlay_stale_resume`,
  `Regression_genesis_rebuild_reconnect_no_rewind`, `Regression_genesis_resume_ahead_realigns`,
  `Regression_genesis_resume_benign_lag_resumes`, and
  `Regression_optc_checkpoint_bounded_to_durable_tip`, plus the consensus positive fixture. The
  separate fast-restart failure is the constructor/recovery-validator mismatch described above.
- No new malicious regression fixture was added because review phase is read-only. Exact negative
  and positive designs are specified with each finding.
- No live-cardano oracle, network, peer, aggregator, DNS, or production-system check ran. Network
  access was outside the safety boundary. Nix and Gradle ran with `--offline`.
- No unbounded fuzzing, power-loss injection, filesystem crash emulator, long replay corpus, or
  ignored local state/secret scan ran. Crash-consistency findings are source/call-order traces.
- Optional from-genesis, Dijkstra/Leios, and Mithril signer paths received static and focused test
  review, not a live end-to-end environment test.

## Phased remediation plan — requires owner authorization

1. **Phase 0: regression seams only.** Add negative and positive tests for IDs 01–10 before changing
   behavior. Keep the existing synthetic-positive fixture decision separate. No fixture should be
   weakened to make a broken program pass.
2. **Phase 1: consensus and ledger admission.** Fix 03, 04, 05, 06, 07, 08, and 09. Use one contextual
   chain transition and one authoritative ledger-purpose plan. Run focused module tests, then full
   offline `check`, plus positive liveness cases.
3. **Phase 2: snapshot and storage identity.** Fix 01/02 and route the Path LSM through the proven
   secure backend for 10. Add crash-point and generation tests. Migrate by rebuilding caches and
   resetting mismatched overlays; never silently reinterpret old state.
4. **Phase 3: durable frontier and local stores.** Fix 16/17/24 with an explicit forced frontier,
   sidecar content binding/rescan, and the common atomic-blob primitive. Measure startup and
   settlement throughput before deleting caches or forcing every block.
5. **Phase 4: optional surfaces.** Fix signer key lifetime/HTTP/epoch, Leios retention/pre-sign I/O,
   downloader publication/bounds, Dijkstra/demo codecs, and from-genesis posture before those
   features are promoted.
6. **Phase 5: low-risk boundary cleanup.** Loopback metrics, read-only diagnostics, BlockFetch local
   race attribution, and composed readiness target.

## Owner decisions required before implementation

1. Authorize Phase 0 regression tests and production changes, or select a smaller first tranche.
2. Separately authorize or reject updates to the synthetic positive fixtures that currently block
   full `check`; that authorization has not been inferred from this review.
3. Decide whether every public-network follower must fail closed on unverifiable snapshots, and
   whether custom roots are allowed only for explicit custom/dev networks.
4. Approve a snapshot-generation migration that rebuilds raw caches and discards overlays whose
   base identity is unknown.
5. Confirm support posture for live bootstrap-address UTxO and optional trustless Byron replay.
6. Define the Leios certification/settlement retention horizon and slow-subscriber policy.
7. Choose the ChainDb durability objective after benchmarks: explicit forced batches or the simpler
   force-each-settlement design.

## Safety statement

This review touched only the local repository, local build outputs, and bounded local tests. It did
not access, reveal, copy, or test credentials or secrets. It did not contact production systems,
peers, third-party systems, public services, or networks. It did not create deployment tooling,
exploits, persistence, evasion, or exfiltration. It did not commit, push, publish, deploy, or create
remote resources.
