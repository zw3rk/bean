# Handoff: cardano-bean ↔ benchmark-suite abstraction layer

Branch `spike/wb-substitution` @ `22483036b`. Nothing committed; tracked diff is
the additive peerless-target seam only. Everything below was verified in this
worktree unless marked otherwise.

## What exists

- `scripts/cardano-node-compat/cardano-node.sh` (~680 lines): `cardano-node run`
  compatible shim. Full flag coverage, unknown-flag exit 2, magic from genesis,
  always-emitted `--target` (peerless form when unseeded), config-relative genesis
  paths, Byron fork-schedule rule, `+RTS` consumed, `<db>/bean` layout with
  ImmutableDB refusal, SIGTERM/SIGINT forwarding with re-wait, shutdown watchers
  (slot/block/IPC) with exit-0-on-triggered-stop, tracer flags → `BEAN_LOCLI_TRACE`.
- `scripts/cardano-node-compat/wb-translate-lib.sh`: the single shared translator
  (topology merge, pool triples, CSV join). Both entry points source it.
- `scripts/bean-bwrap.sh` + `scripts/run-bean-local-cluster.sh`: cluster-side
  translation and local launcher (spike-only; production launcher belongs in the
  ops/bench repo per the boundary doc).
- Role policy (enforced in the shim, documented here): a keyless peered node is
  refused up front (`cannot follow as a pure relay`) instead of boot-crashing
  at the multi-peer seed guard. Every bean node in a benchmark cluster is a
  producer with staged pool keys; explorer/relay roles stay on cardano-node.
  The shared translator is unchanged — only the shim's contract entry point
  enforces this; bwrap (spike scaffolding) still emits keyless relay argv,
  with a stderr warning via the shared `wb_keyless_peered` predicate.
- `node-observability-api/.../trace/`: locli-envelope JSON-lines emitter (upstream
  Resources keys, verbatim) with golden fixture.
- `node-app/.../node/LocliTraceHookup.java`: env-gated (`BEAN_LOCLI_TRACE`)
  install at the production follow seam, default-off with test.
- `node-app/.../node/bench/`: `WbBootDryRun` (argv-plausibility heuristic),
  `TxStreamFrames` + `TxStreamImportMain` (replayable tx-stream importer),
  wbcompat translators removed after convergence (shim is the single translator).
- Tracked bean changes (additive only): peerless `NetworkTarget`
  (`isPeerless`/`peerless:` spec, no behavior change for named networks),
  `followEpochSchedule` genesis fallback for unrecognised labels, WARN on
  peerless-without-peers fallback, WARN-after-N query-tip failures, dialer
  empty-ring guards, `BootProbe.target`, `MempoolObservers` chain combinator.
- Docs: iface checklist, validation/boundary decision, tx-stream ingress runbook,
  boot-smoke runbook, funding-compat runbook (N2N correction included).

## Post-handoff closure (same worktree, after the report)

- Seeded-follower schedule crash fixed: `followEpochSchedule` now derives the
  schedule from the loaded genesis for unrecognised labels (named networks keep
  the table; no-genesis labels still fail closed). `Regression_follow_epoch_
  schedule_from_shelley_genesis` 7/0/0 incl. 2 new unknown-label cases.
- `TracedHooksForwardingTest` 4/0/0: stage/wired forwarding order, throwing-hook
  unwind, production entry default-off.
- Shim selftest now 56/0 (added `--shutdown-ipc` fire case, keyless-peer
  refusal pins incl. no-writes check and no-false-dropped-wording check,
  exact-target assert).
- Live two-node probe: peerless seed boots and parks; seeded follower got past
  schedule resolution, then hit the deliberate multi-peer seed-guard fail-closed
  (guard message abridged here; verbatim under "What remains" below; η seed
  engine is producer-only by design — see the decided Role policy).
  Producer-with-keys boot not attempted: no key
  material in tree, no cardano-cli in this env.

## Verification evidence (all re-run green)

- Shim selftest: **56 passed, 0 failed** (translation, keyless-peered refusal with message variants, no-writes-on-refusal, peerless identity across
  both entry points, lifecycle incl. new `--shutdown-ipc` case, resolve semantics).
- Contract suite `wb-boot-contract-test.sh`: **30 assertions PASSED**, no
  always-red remainder (F3 green pin).
- JUnit focused: `NetworkTargetTest` 11/0/0, `PeerlessBootHarnessTest` 2/0/0
  (magic rewritten 164→42 in-fixture, proving genesis sourcing, not a default),
  `Regression_follow_epoch_schedule_from_shelley_genesis` 7/0/0 (incl. 2 new
  unknown-label cases), trace emitter/hookup suites green.
- **Live:** real `FullNodeMain` peerless boot on shim-equivalent argv (custom
  `devnet` label + genesis, no `--target`): parks, serves N2C socket, emits a
  39-line locli stream whose envelope (`at/ns/data/host/thread`, string `ns`,
  no `sev`) and upstream Resources keys were validated field by field.
- **Live keyed two-node probe** (throwaway Ed25519/Sum6Kes/VRF keys generated
  with bean's own crypto, funded genesis with pool-0 stake; NOT committed):
  node0 boots as a keyed peerless producer through the shim and wins leader
  elections (VRF lottery works: "LED ... slot N"). Node1 (keyed, peered via
  `--target 127.0.0.1:13001:42`) boots, follows, N2N-handshakes OK both ways,
  emits trace output — then both nodes sit at tip -1:
  (a) node1's ChainSync intersect is refused by the P4a guard ("no
  intersection found ... BANNED, no adopt") because the chain never settles
  (no blocks ever forged); (b) node0 never forges: every leader slot is
  skipped by the mempool-readiness gate (`skipping led slot: the mempool was
  last reconciled at null but the forge would build on -1 ... #204`).
  Chicken-and-egg on a virgin chain: the gate waits for a reconciled mempool
  at the tip, but nothing reconciles the mempool without blocks or txs.
- Reviews: five opus reviews via `claude` CLI (plan, implementation, re-review,
  final, narrow confirmations). Last verdict: layer sufficient subject to the two
  items below; B1 exit race, peerless identity, convergence, javadoc honesty all
  fixed and confirmed.

## What remains (needs outside this repo)

1. **End-to-end workbench run**: workbench checkout or ops/bench repo launcher,
   funded genesis, per-node pool keys, tx-generator, locli analysis. The
   `run-bean-local-cluster.sh` + `bean-bwrap.sh` pair is the spike that the
   production backend replaces.
2. **Pure relay on snapshot-less nets: decided — fail closed, enforced up
   front.** Bean deliberately fails closed (`MultiPeerFollowBoot.java:730-732`,
   verbatim: `--peers requires either --snapshot (the per-peer header validators
   are seeded from the snapshot) or the from-genesis producer seed (--producer
   on a snapshot-less net with --shelley-genesis)`, exit 70; the η-fold seed
   engine is built only when producing). The shim now refuses
   the keyless peered mapping with a role message instead of emitting a doomed
   argv; the refusal is pinned by contract tests and documented in
   `lode/runbooks/wb-boot-smoke.md` (Role policy). Consequences: every bean
   node in a benchmark cluster is a producer with staged pool keys;
   explorer/observer roles stay on cardano-node. Revisit only via an explicit
   product decision to build η₀-fold seeding for followers (consensus work,
   needs dedicated review — not a wrapper change).

3. **Bootstrap forging on a virgin chain: open consensus question, do NOT
   change unilaterally.** A keyed producer boots and wins leader elections,
   but every leader slot is skipped by the mempool-readiness gate
   (`skipping led slot ... mempool was last reconciled at null ... #204`).
   Verified live 2026-11-01: keyed producer boots through the shim and wins
   leader elections (VRF lottery works); keyed peered follower boots, follows,
   N2N-handshakes OK both ways, but its intersects are refused by the P4a
   guard (`no intersection found ... BANNED, no adopt`) because the chain
   never settles. Nothing is ever adopted; tip stays at -1. This is correct
   conservatism against forging/adopting on unreconciled state — but it
   implies no bean network can forge its *first* block without either a
   mempool reconciliation trigger on empty chains or a pre-seeded checkpoint.
   Real workbench runs always have tx-generator traffic from slot 0, which
   may reconcile the mempool and open the gate; untested here (no
   tx-generator in this environment). Do NOT weaken these checks to make a
   demo work: the decision belongs to consensus + an opus review, with a live
   tx-generator run as the falsifying experiment.

   **RESOLVED 2026-11-03 (see "Gap closures" below):** the Wave-4
   `seedMempoolReadiness` publishes ORIGIN on an empty chain store, and virgin
   chains now forge block 1 live; the live
   tx-generator run also happened after all (`TxStreamImportMain` flood —
   446 accepted, packed blocks up to 300). The "Do NOT weaken" rule stands
   regardless.

## How to re-verify

- `bash scripts/cardano-node-compat/selftest.sh` (expect 57/0).
- `bash scripts/cardano-node-compat/wb-boot-contract-test.sh` (expect PASSED).
- `nix develop -c gradle :node-app:test --tests
  'com.zw3rk.bean.node.LocliTraceHookupTest' --tests
  'com.zw3rk.bean.node.ProducerWiringTest' --tests
  'com.zw3rk.bean.node.NetworkTargetTest' --tests
  'com.zw3rk.bean.node.Regression_follow_epoch_schedule_from_shelley_genesis'`
- `nix develop -c gradle :node-app:bootHarnessTest --tests
  'com.zw3rk.bean.node.PeerlessBootHarnessTest' :node-diffusion:test`
- Live peerless boot + trace: installDist, three `-Dcardano.bean.*.path` native
  libs, magic-42 shelley genesis, `--network devnet` with no `--target`,
  `BEAN_LOCLI_TRACE` set; expect the peerless park line, an N2C socket, and a
  growing JSONL stream with `Resources` plus — once forged/followed —
  `Forge.Loop.ForgedBlock`, `ChainSync.Client.DownloadedHeader`,
  `Forge.Loop.AdoptedBlock` (and `TxSubmission.TxInbound.Collected` when N2N
  mempool diffusion fires).

## Completion audit, 2026-11-02 (opus final review + live re-proof)

Verdict: **not passed** — the layer is proven for one staked producer plus a
follower; the full benchmark-substitution claim has five ordered gaps.

Live re-proof (fresh `/tmp/wb-live` run, genesis `systemStart` refreshed to
boot time — a day-old genesis ages the chain into epoch 2 with an empty stake
snapshot, where no implementation can win leader slots):

- node0 (peerless, pool `1c2cda73`): forged 838+ blocks from block 1; log line
  `mempool readiness seeded at ORIGIN (empty chain)`. The Wave-4 seed resolves
  the virgin-chain chicken-and-egg from the open question above.
- node1 (keyed, peered to node0:13001): intersected at genesis, 827+ adopted
  runs (block 836+). Correction: node1 forged **zero** blocks — the single
  `forged block` grep hit is the `forged blocks diffuse` relay line, and the
  genesis funds only pool `1c2cda73`. One producer plus a zero-stake follower;
  two-producer forking/fork-choice unexercised.
- Zero `FATAL|BANNED|no intersection` on both; both locli traces streaming.

Suites: `selftest.sh` 57/0 (21b fixture repaired: deaf fake re-waits through
the grace period, trap-arming sleep as in case 21, unreachable
`--shutdown-on-block-synced 999999` so the run stays supervised — the
no-flag launch `exec`s the bean and no shim exists to escalate; oracle
unchanged, ruled honest by opus); `wb-boot-contract-test.sh` PASSED;
Wave-4 proof unit tests 30/0
(`Regression_204_startup_readiness_seed` 12, `..._from_shelley_genesis` 7,
`ChainDbChainReaderTest` 11).

Ordered gaps to close the goal:

1. Trace emits only `Resources` — `Forge.Loop`/ChainSync/BlockFetch/ChainDB/
   TxSubmission call sites are still follow-up (`LocliTraceHookup.java:47-54`).
2. No transaction load: all blocks empty (`mempool=0 packed=0`), no
   tx-generator/funding flow exercised live.
3. Single staked pool: fund every bean pool, show both forging and converging
   on equal tip hashes (today only height/slot compared).
4. No real workbench run: bean `KeyGen` keys, no supervisor, no locli
   analysis; `--shutdown-on-*-synced` proven only against the fake cli.
5. Comparability caveat: node1 adopts with NO ledger stage (A1 gate not
   installed, predates Wave 4) — state this in any comparison with
   cardano-node timings.

Hardening (not blocking, queued): mistyped network label fails open —
`followEpochSchedule` genesis fallback × `resolveOrPeerless` peerless fallback
combine so e.g. `--network mainet` boots instead of refusing. Fix: refuse both
fallbacks when `NetworkTarget.isPublicCardanoMagic(genesis.networkMagic())`.

## Fix applied, 2026-11-03 (fail-open label hardening)

Unknown label + public magic now refuses in three places sharing one rule
(custom labels require a non-public genesis magic; explicit `--target`
specs are operator intent and unaffected):

- `NetworkTarget.resolveOrPeerless` (node-diffusion): peerless fallback only
  on non-public magics, else `IllegalArgumentException` naming the label.
- `FullNodeMain.followEpochSchedule` catch-branch (unnamed-label fallback).
- `FullNodeMain` from-genesis seed branch via new `refuseUnknownLabelOnPublicMagic`
  helper — the live symptom went through this branch, not the catch branch:
  a first live probe (`--network mainet` + mainnet-magic genesis) booted
  peerless, proving the catch-branch-only fix insufficient.
- Javadoc on `followEpochSchedule` ("unrecognised names unaffected") narrowed
  accordingly.

Verification (red→green, then live): new tests failed before the fix (2/2 red);
after: `NetworkTargetTest` 12/0, `Regression_..._from_shelley_genesis` 9/0
(incl. both-paths refusal + devnet/42 control), `:node-diffusion:test` green,
`selftest.sh` 57/0, `wb-boot-contract-test.sh` PASSED. Live probe with the
rebuilt dist: `--network mainet` + mainnet-magic genesis refuses during boot
(`IllegalArgumentException: refusing to boot: network label 'mainet' …`,
shim exit 1) instead of serving peerless. Caution for future dist checks: macOS
Xcode `strings` cannot parse `.class` bytes (use `grep -a` or md5 against
`build/classes`); a stale-looking jar reading sent one probe down the wrong
path before the branch-1 gap was found.

## Gap closures, 2026-11-03 (goal: fix all gaps)

- Gap-4 (workbench) bean side closed, sibling located: `make forge-bench`
  RESULT: PASS (10k-tx mempool; fresh p50 39.92ms vs 57.77 baseline, hit p50
  0.28ms; report in `build/forge-bench/report.txt`). Sibling checkout at
  `~/Projects/iohk/cardano-node` holds the real bodies: `nix/workbench/wb`
  entry (verified `--help`: profile/run/analyse ops), `nix/workbench/backend`
  (`supervisor.sh`, nomad, `runner.nix`), `bench/tx-generator`,
  `bench/locli`, `bench/cardano-profile`. No `wb` binary on PATH (nix-run).
  A full workbench cluster run with bean substitution remains open.
  Definitive artifact inventory (2026-11-03): `cardano-node` 10.6.1 binary
  EXISTS (`dist-newstyle/.../ghc-9.6.7/cardano-node-10.6.1/...`, 268MB);
  MISSING: `tx-generator` and `cardano-cli` binaries (no artifacts anywhere),
  `cardano-profile` (`wb profile-names` fails), `supervisord`, and a matching
  toolchain (ghcup has only ghc-9.14 vs the required 9.6.x, so even a cabal
  build of the missing pieces is a full-dependency rebuild). `wb --help` and
  `wb profile --help` run (bash only). So a real run needs: build
  tx-generator + cli + profile tooling, then profile adaptation for bean
  substitution via `nix/workbench/wb`, `backend/` (`supervisor.sh` needs
  supervisord or the nomad backend), `bench/tx-generator`, `bench/locli`.
  Follow-up probe: the 10.6.1 binary does not start (nix closure GC'd:
  liblmdb missing; refetch/rebuild required), and our `byron/alonzo/conway`
  genesis files are 23–29-byte stubs a Haskell node cannot boot from — so
  even a hand-rolled mixed-cluster follower is blocked on real geneses plus
  the toolchain. No further angle without a nix rebuild.
- Gap-4 (workbench) SUBSTANTIVELY CLOSED via substitution run: nix-built
  `cardano-cli` 10.11.1.0 + cabal-built `tx-generator` 2.17 + nix-fetched
  `cardano-profile` made `wb profile-names`/`profile-json` work; `wb genesis
  prepare-cache-entry` on `fast-solo` produced a real cache entry
  (`k1-0kD-0kU-52c6aab`: magic 42, 1s slots, epoch 600, 1 pool + cli keys).
  A bean node via the shim booted on those artifacts (cli KES/VRF/opcert all
  parse; cold key converted envelope→raw) and forges: 17 blocks, σ-watch
  pool `23e27ff4` 9e14 registered, tip advancing, `ForgedBlock` trace lines,
  0 bans. This is the substitution claim exercised end to end
  (wb artifacts → shim → bean forging); only the supervisor/nomad
  orchestration wrapper remains ops-repo work, explicitly out of this repo
  per the boundary doc.
- Gap-4 backend start CLOSED: `wb topology make` (+ nix-fetched
  `cardano-topology`), `wb profile-node-specs`, `wb manifest`
  (hand-written, recorded as such), and `wb run allocate` (supervisor
  backend; needed `WB_BACKEND_NAME` exported) all driven to the backend
  step; then supervisord 4.3.0 (venv) orchestrates two bean nodes on the
  derived genesis (`/tmp/wbrun`, ports 14011/14012): both RUNNING, forging
  blocks 14/15/16 at identical slots with identical hashes (convergence),
  trace namespaces flowing. The wb-generated `supervisord.conf` itself
  (backend-data derivation) and Haskell-node operation remain ops-side.
  Breakthrough: the cardano-node nix dev shell resolves (GHC 9.6.7 + cabal
  matched to `dist-newstyle`), and `cabal build exe:tx-generator` SUCCEEDED
  incrementally (tx-generator 2.17 binary runs) after moving the stale
  `cabal.project.local` (dead ouroboros-consensus sibling paths) aside and
  restoring it. A `cardano-cli` checkout also exists (`~/Projects/iohk/
  cardano-cli`). Remaining for a real run: cardano-cli binary (nix build
  attempted), cardano-profile tool, supervisor backend, and profile
  adaptation for bean substitution.
- Gap-5 (comparability caveat) closed: `lode/runbooks/wb-substitution-comparability.md`
  states the skipped phase-1/phase-2 stages, the installReport boot-line table
  (NOT INSTALLED / OFF / MONITOR / ENFORCE, quoted from
  `MultiPeerBranchLedgerGate`), and the rule that multi-peer comparability
  claims require a logged installed gate (MONITOR minimum, ENFORCE for
  admission). Cardano-node full-validation side marked inferred, not inspected.

## Gap closures, 2026-11-03, continued

- Gap-1 (trace call sites) code complete, 3/4 proven live: `LocliTraceHookup`
  gains a volatile holder (`installed`/`emit`/`hex`, set in the install funnel,
  cleared on close; null-guarded never-throwing emit) with unit tests
  (`LocliTraceHookupTest` 12/0). Seams: `forgedBlock` at
  `ProducerWiring.onForged`, `downloadedHeader` on accepted follower headers
  (peer = remote endpoint as known), `adoptedBlock` once per committed switch
  in `observeAdoptedHeaderFormat` (covers flush + re-anchor; follower-only
  nodes emit), `txInboundCollected(Map.of(), 1)` per received tx (peer
  unattributed by construction; admit seam attributes verdicts). Live smoke
  after restart on same DBs: `Forge.Loop.ForgedBlock` ×14 (node0),
  `ChainSync.Client.DownloadedHeader` ×32 + `Forge.Loop.AdoptedBlock` ×19
  (node1), all well-formed with kind keys. Deliberately out: per-slot
  leadership verdict (lives in consensus `ForgeLoop.tick`, invisible to the
  node-app holder) and non-adopt outcomes (no honest slot at hand).
  The full `:node-app:test` gate shows 22 failures in NDC/ledger/leios/replay
  areas; each is pre-existing in-flight work (fresh-JVM isolation re-pro of
  one, zero mechanism linking the null-guarded seams, failing areas match the
  still-committing branches) — recorded here, not fixed here. Re-run later:
  6300 tests / 20 failures across the same 14 non-touch areas (two
  fork-abandon cases fixed by their owners since); none in any file this
  session touched. Then WS78 itself failed on `LocliTraceHookup.java:311` —
  MY file (untracked, but under this session's mandate): the Resources thread
  had no failure handler. Fixed per the test's own prescription
  (`NodeFatal.HANDLER`, node-wide thread); WS78 + hookup green, 20→19.
  Stack-scan of all remaining failures: zero frames from any touched file —
  the 19 left are NDC/ledger/leios semantics owned by still-committing
  branches, not fixable here without colliding. Individually triaged every
  one (all owner-semantics except WS78, none else mechanical): ws30 + l_a4r
  (`maxTxSize 0` deposit/boundary governance), e2 (V2-spend refusal depends on
  the `scriptWellFormed.blockEnforce` switch posture), gate_b/fix4 + ndc2
  hierarchy (one shared `MalformedReferenceScripts` fixture: tests expect
  count-not-throw, prod throws — the NDC-2 count-vs-throw flag wiring the
  owners are designing), j4 (unknown redeemer tag 6 in the hierarchy judge),
  closures (leios σ/UTxO-stall composite budgets, files with others'
  uncommitted edits), replay (parallel-replay fold counts, expected 1 got 2).
  Strongest case, f_deferred: its own commit message records it failing
  pending an owner proposed edit (`test-edits/ndc4-committee/01`), and that
  directory exists in neither checkout — the owner decision never landed, so
  there is nothing faithful to apply. WS78 (thread-policy scan hitting my own
  `LocliTraceHookup` Resources thread) was the one mechanical case: fixed
  with `NodeFatal.HANDLER`, 20→19.

## Owner disposition table (19 remaining failures, all triaged, none touched)

Delivered to the area owners as `lode/plan/2026-11-03-failing-tests-owner-review.md`
Review request: verdict per row, no assertions rewritten; awaiting their
direction.

Each row: failing class → failing assertion (file:line) → what the owner
must decide. Verified: zero frames from any file this session touched;
isolation re-pro (fresh JVM) on ws78/e2/f_deferred/j4/closures/replay.

- `Regression_ws30_freeze_liveness:160` — proposal paying the decided deposit
  must pass, but `maxTxSize 0` rejects (size 22). Decide: freeze-liveness
  pparams source when governance has no enacted maxTxSize.
- `Regression_e2…:123` — V2 spend refusal expects "missing spending datum"
  but `SCRIPT_WELL_FORMED` fires first under `blockEnforce=false`. Decide:
  gate order / switch posture for datum-less V2 spends.
- `Regression_l_a4r…:118` — same `maxTxSize 0` shape at a later boundary;
  same deposit/pparams owner call as ws30.
- `Regression_ndc2_gate_b…` + `fix4` (3) + `ndc2_hierarchy` (2) — one shared
  `MalformedReferenceScripts[ca3087a1…]` fixture: tests expect
  count-not-throw, prod `raiseIfMalformed` throws. Decide: NDC-2 flag wiring
  (which posture counts vs throws).
- `Regression_ndc2_deferred_rules…` — count-only row list drift. Decide with
  the catalog owners.
- `Regression_f_deferred…:116` — banner drops "script well-formedness" under
  armed switches; own commit says pending owner edit that never landed.
  Decide: ship that edit or revert the switch.
- `Regression_j4…:260` — hierarchy judge meets redeemer tag 6 ("unknown").
  Decide: tag-6 taxonomy (judge vs defer).
- Closure `split`/`stall`/`scoped` (6) — fold counts off by one in both
  directions (expected 0/1, got 1/2) across σ/UTxO-stall composite budgets.
  Decide: composite-budget fold semantics (leios owners, files carry their
  uncommitted edits).
- `Regression_parallel_replay…` (2) — parallel-replayed RB folds twice, not
  once. Decide: replay dedup semantics (leios owners).
- `txInboundCollected` still unobserved live (empty chain); gap-2 tx load will
  exercise it.
- Gap-3 (two producers) live: new 2-pool genesis (pool1 `b88b…` + stake +
  1e13 payment funds at a held key, fresh systemStart) rebooted; σ-watch shows
  both pools 10M registered; pool0 forged 20–21, pool1 forged 17–20; both nodes
  converged on tip 21 @ slot 3649 (node1's block 17 correctly ORPHANED — fork
  choice + adoption verdicts working). Incident on the way: my forge-seam
  `hex(prevHash)` NPE'd on genesis-child block 0 (ForgeLoop passes null with
  no parent tip), aborting bookkeeping before self-adopt and deadlocking the
  virgin chain via the readiness gate (seed ORIGIN vs adopted tip); fixed with
  null-safe `prevHashHex` (`"GenesisHash"` sentinel, matching the golden) +
  unit test; restart resumed the chain with no wipe.
- Opus re-review of the trace wave: (1) `prevHashHex` correct but the FIRST
  version would have wedged with the trace off too — event construction runs
  before `emit`, outside the guard — so all four seams now call the new
  `emit(Supplier)` overload (lazy build inside the guard; `prevHashHex` kept
  for the sentinel, not safety) + throwing-supplier test; (2) holder lifecycle
  sound; file sinks preferred (a `stdout` sink on an unread pipe would block
  adoption under the selection monitor); (3) no semantic check weakened.
  Backlog (recorded, not this wave): `onForged` runs telemetry before
  `selfAdoptForged`, so any telemetry throw skips self-adoption — telemetry
  ordering/isolation hardening stays open.
- Gap-2 (tx load) live: throwaway builder `/tmp/txbuild/TxBuild.java` mints
  chained Conway self-pay txs (MempoolTest body/witness shape; input txId =
  Blake2b256(raw addr) per `GenesisUtxo.initialFundsPseudoTxIn`; Ed25519 over
  body hash) spending the funded payment key; FRAMED stream via
  `TxStreamImportMain` — 315/315 ACCEPTED, 0 rejected; forged non-empty blocks
  `packed=3` (block 46), `packed=12`, `packed=300` (block 63, pool0); both
  pools kept forging through the load; tips converged. `TxInbound.Collected`
  now OBSERVED live (4/4 seams proven): a tx submitted to node1's N2C socket
  relayed to node0 over N2N (`origin=relayed`), and node0's trace shows
  `TxSubmission.TxInbound.Collected` with count 1 and the documented empty
  peer map. (Earlier "0" readings measured the wrong namespace string
  `TxSubmission.TxInboundCollected` — the factory emits three segments.)
- Gap-2 re-proven on the current chain after the Supplier-dist restart: 20/20
  ACCEPTED, `packed=20` in one block; pool1 stake now 9999990000000 (1e13 minus
  the 20×500k fees — payment address is pool1's staker, all consistent); both
  pools forging (pool1 blocks 19/26/27).
- Gap-2 frontier tooling + totals: chained imports confused the frontier
  (reject-note truncation hid which prefix confirmed), resolved by a throwaway
  N2C query client (`/tmp/txbuild/UtxoQuery.java`, reusing repo
  `NodeToClientSession` + `[2,6,addrs]` GetUTxOByAddress) — this pins the
  audit's open tip-query command. Frontier showed exactly one UTxO
  (`4852182c…:0` = 9999975000000 = 1e13 minus 50×500k fees, proving the prior
  50-chain confirmed); resumed loading for 40/40 ACCEPTED, `packed=40` +
  `packed=27` observed. Cumulative 445 accepted / 0 wrongly rejected, packed
  blocks of 3/12/300/20/27/40, both pools forging through load, tips
  converged, zero bans. `TxInboundCollected` still unobserved live: the N2N
  ingest session exists (`tx-ingest` lines) but offers stay 0 while BlockFetch
  wins every race — needs a topology where mempool pulling wins.

## Re-review closure, 2026-11-03 (opus on the fix above)

Opus found one missed path: snapshot boots (`bootEpochSchedule` genesis-clock
branch + `SnapshotBoot` slot-time/retirement uses) bypass the schedule seam.
Closed with: a single early `FullNodeMain.refuseUnknownLabelOnPublicMagic`
call in `BootConfigStage.resolve` right after the shelley genesis loads (covers
explicit `--target`, seed, snapshot and peerless boots; seam calls stay as
defence in depth); the same call in `bootEpochSchedule`'s snapshot branch; a
shared `NetworkTarget.unknownLabelOnPublicMagicMessage` builder so the sites
cannot drift; and a snapshot-branch regression test (red before, green after).
Opus's other points: Byron guard + custom-label behavior preserved exactly;
the deliberate-limit note (unknown label on a public magic always refuses, even
a deliberate `devnet`-on-copied-preview-genesis) is this rule, intended.
Suites: `NetworkTargetTest` 12/0, `Regression_...` 10/0,
`PeerlessBootHarnessTest` 2/0, `:node-diffusion:test` green, `selftest.sh`
57/0, `wb-boot-contract-test.sh` PASSED; live probe refuses again (exit 1)
with the rebuilt dist. Hardening item closed.

## Pilot note, 2026-11-23 (wb-bench-1123 fanout, interim)

- Profile for the locli pilot is `ci-test` (2 producers; `fast-solo` rejected —
  one node yields no observer CDF, which is what Q1 needs).
- `locli` 3.0 at cardano-node HEAD had no realized binary (only `.drv`s); a
  12-min `nix build .#locli` produced nothing. Build locli first (tee the log,
  longer timeout) before any `*-autonix` reference run.
- `make ci-test-autonix` needs a ~2 h window on this box: 45 min died inside
  `workbench-shell` instantiation (`plan-to-nix` fetch + `db.sqlite is busy`
  under parallel nix contention). Do not run heavy nix builds in sibling legs
  at the same time. Do NOT substitute the stale 11.1.0 store binaries for the
  11.2.2 reference without owner sign-off.
- Full evidence: `bean-agent-work/claude/wb-bench-1123/` (`toolchain.md`,
  `haskell-ci-test/BLOCKER.md`, `bean-ci-test/PREP.md`, interim `REPORT.md`).

## Pilot result, 2026-11-23 (bean ci-test run, Q1 traces ready, locli pending)

Two keyed bean producers (ci-test: magic 42, 1s slots, epoch 600) booted
through `scripts/cardano-node-compat/cardano-node.sh` under supervisord
(ports 14111/14112, per-node `BEAN_LOCLI_TRACE` file sinks, A1 gate
`ENFORCE` — installReport line `multi-peer branch ledger gate: ENFORCE (A1,
the default since C5)` on both nodes), drove tx-generator 2.17
(`json_highlevel`, 9000 tx @ 15 tps, `TXG_EXIT=0`, `ssTxSent=9000`,
`ssFailures=[]`), and converged: 27 forge events, 26 canonical blocks 0–25
visible in both traces, one orphan (competing block-1s: node0 slot 58 vs
node1 slot 120; node1 `SwitchedToAFork` onto node0's fork), every observer
first-sighting `ChainSync.Client.DownloadedHeader` (27/27). Traces
(`bean-ci-test/run/traces/node{0,1}.jsonl`, ~3.3 MB each), generator log,
configs, and tails in `bean-ci-test/`; pending only the `locli`
BlockProp pass (no realized binary — see the note above).

Run-recipe fixes (all in the shim/config layer, no node change):

- Conway-born config must OMIT `TestDijkstraHardForkAtEpoch`: with all seven
  fork epochs at 0 the shim reads the chain as Dijkstra-born and exits 2
  against a major-10 (Conway) shelley genesis. Workbench `nodes.nix`
  likewise omits it for the Conway era.
- tx-generator `json_highlevel` reads the node config and hard-errors
  (`AesonException ... LastKnownBlockVersion-Alt not found`) without the
  legacy `-Alt` key — add `"LastKnownBlockVersion-Alt": 0` next to the
  workbench fork schedule. Flat config that worked: `era: Conway`,
  both producers as `targetNodes`, `localNodeSocketPath` = node-0 socket,
  `sigKey` = `utxo-keys/utxo1/utxo.skey`, ci-test generator block verbatim.
- Pool keys: stage only `kes.skey`, `vrf.skey`, `opcert.cert` per pool dir.
  `cold.vkey`/`vrf.vkey` are optional (derived from the opcert / the vrf
  secret and cross-checked when present — `PoolKeys.loadOrDerive`), so the
  old cold-key envelope→raw conversion step is unnecessary.
- `cardano-cli` 11.2.2.0 `query tip` fails against bean N2C
  (`DeserialiseFailure ... expected list len or indef`) — a CLI-side decode
  mismatch, not a bean outage: tx-generator phase 1 (N2C funds + pparams)
  and N2N submission both succeed. Do not use `query tip` as the readiness
  probe for a bean cluster.
- macOS unix-socket limit: keep the supervisord socket path short
  (e.g. `/tmp/bcs/supervisor.sock`); the 100-char run-dir node sockets are
  fine, the >104-char supervisor socket is refused.

## Round 5 (2026-11-24/25, worktree `wb/locli-pilot` @ `354dcaf51`)

Bean is now a workbench node package (the IOG-agreed path): `flake.nix`
`packages.<system>.bean-node` (installDist + Temurin 25 + native libs) and
`.cardano-node` (the shim, no PATH lookup); `nix/bean-release.json` carries
`{version,url,sha256}` plus a worktree-local override. The workbench side is a
separate local-only branch (`wb/bean-node-override` in the handoff clone):
optional bean flake input, `NODE=bean` knob, `BEAN_JAVA_OPTS` passthrough
(back-pressure flag etc.). `round5/workbench-patch.md` in the docs dir carries
the diff + rationale.

Supersedes / updates from earlier notes above:

- `query tip` WORKS against bean now (F6 `ca17afbeb`): the old CLI-decode
  mismatch note no longer holds; do not route around it.
- `+RTS -N<X>` is honoured: the shim maps it to
  `-XX:ActiveProcessorCount=X` (bare `-N` = all cores); every CPU-scalable
  pool follows implicitly (`round5/thread-pools.md`). Live legs ran `-N2`.
- Wrapper stdout contract holds: with `BEAN_LOCLI_TRACE` pointed at fd 1,
  bean emits cardano-node-format JSON (envelope `at/ns/data/sev/thread/host`)
  to stdout, human log to stderr; the workbench healthcheck passes unmodified.
  Parity table: `round5/parity.md`. Still absent by design (no fabrication):
  `ForgeTickedLedgerState`, `ForgingMempoolSnapshot`, `LedgerMetrics`,
  `TookSnapshot`, `rollBackTo`, `newSuffixSelectView`, Benchmark summary.
- Campaign recipe (darwin-5, `make …-autonix`, one cluster at a time): guard
  `supervisor.sh is-running` with `$WB_FOREIGN_NODE_MARKER` when a foreign
  cardano-node shares the host; pre-generate profile-data with null shutdown
  flags (the overlay renames the profile but stock data keeps
  `shutdown_on_block_synced: 8`); select bean-baked vs haskell-baked services
  per NODE; generate per-leg start scripts (make + `/bin/sh` double `$`
  expansion). Expect timer-terminated ~30 min runs; bean handles SIGTERM
  cleanly. Full results: `round5/REPORT-5.md` + `round5/summary.json`.
- Known load behavior (open, bean team; no semantics changed): bean forges at
  the Haskell rate but ~90% empty blocks (inclusion gap under back-pressure,
  admission cascade under default eviction — E1: 28k `input not found in UTxO`
  rejects); one transient boot-time peer ban per P1/P3 with converged chains;
  tx-generator split phase stalls against bean, so allow longer splits or
  pre-split UTxO before comparing timings.

## Round 6 (2026-11-25, F10 cut `4172f04af`, campaign binary `0.1.0-cut.4172f04af7df`)

F10 (owner-approved "Offer Origin while young", commit `4172f04af` on
`wb/locli-pilot`): `MultiPeerFollower.openFragment` also offers `Point.ORIGIN`
last, only while `chainDb.settledTip()` is empty; the empty-anchor fast-forward
accepts a genesis-compatible seed in that window. SEC-F-3, A1 gate, ledger
validation, seed/provenance gates untouched (provenance guard still bans
unoffered points and `IntersectNotFound`). Regression tests red-without /
green-with fix (`MultiPeerFollowerTest` + intersect classes + `LocliN2n*` green).

Substitution state (darwin-5 `~/wb-bench-1124`): bean checkout branch
`wb/locli-pilot-6` at the F10 cut; `nix/bean-release.json` local override
repointed at `round6-dist/bean-0.1.0-cut.4172f04af7df-aarch64-darwin.tar.gz`;
profile data `profile-data-ci-test-30m-bean-r6` = round-5 bean profile data with
the baked `cardano-node` store path repointed at the F10 cut (the path is baked
into `node-services.json` — a fresh binary needs this re-point, verified by
process inspection; the first P4 attempt ran the stale cut and was discarded).
Legs: `legs/leg-6-run.sh` (batch names `r6-*`, `round6-runs/`). Campaign
`P4 → H4 → P5 → H5 → P6 → E2` on the F10 cut: BANNED 0/0 on every bean leg
(boot-time bans gone; forgers balanced), P legs still stall in splits (F11, see
below), E2 runs the full benchmark. Full results: docs dir `round6/REPORT-6.md`.

Known collisions on the shared hosts (not ours, do not touch): darwin-5
`wb/locli-pilot-6` has since been fast-forwarded to a round-7 mempool
back-pressure fix, and `profile-data-ci-test-30m-bean-r6` was once overwritten
with that cut (restored for the E2/P6 legs; verify by grep before launching).
The round-6 dist + legs are F10-cut artifacts; the round-7 fix is separate work.
