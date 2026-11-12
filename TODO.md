# cardano-bean: TODO

Work items for cardano-bean: open defects and features, follow-ups, the release checklist. Operational state
(what runs where, rollbacks, deploy rounds, credentials, the decisions log and closed history) is kept outside the
repo, in `bean-agent-work/grok/TODO.md`. Items may still name build hosts or `bean-agent-work/` paths: rewrite this
file into a public-facing TODO during the naming and history remediation (step 5), before the open-source release.

Legend: `[queue]` open, `[ask]` waits for an owner decision, `[step N]` roadmap step, `[release]` release checklist.

## Follow-ups from the 2026-11-10 waves

- [done] ZD180: all pools of a producer share one forge-body pre-build and the speculative shadow (master
  3b60c3add, Opus-approved). Not live yet: ships with the next darwin-2 build.
- [done] w45a: upstream dynamic mempool capacity as the default, recomputed on parameter changes and committee
  refreshes, quorum-gated EB reservation; a lowered budget refuses admission instead of evicting (master
  3b60c3add). Open: the quorum gate does not reach relays (no committee tracking there); ex-units and ref-script
  dimensions.
- [queue] Indexer Dijkstra (OWNER 2026-11-11; M8 done with it): `LedgerAccountingProvider` folds major 12 with a
  stated certified closure and Dijkstra's EPOCH order (slice 1 + M8 option A, Opus-approved). Consumer: kalxas
  bean-index (`LedgerAccountingProjection`), which reads only frontier, `withdrawals()` and `boundaries()`. Still
  open: sub_transactions levels (per-level views; every level's withdrawals must reach `withdrawals()`) and
  direct_deposits (refused fail-closed today); decoder version 12 for Dijkstra bodies (needs a history scan); a real
  magic-164 differential oracle (needs a DB fixture). Review nits: the order switch hangs on the process-global
  `LeiosPrototype` (fail closed or document); Dijkstra treasury floors at 0 and `withdrawalsByCredential` sums with
  `Long::sum`; `txIx` restarts at 0 after the closure. kalxas, when it adds Dijkstra: call
  `apply(block, witnessSets, certifiedClosure)` and map major 12 to the Dijkstra body format (its `bodyFormat` maps
  every major > 8 to CONWAY and falls back to PRE_CONWAY for era DIJKSTRA with an unknown major).
- [done] D12 follow-up: the MONITOR worker judges first-leg withdrawals against the tracker's boundary view
  (`BoundaryViewHandle`, newest one kept; none for frames that folded a certified closure) (master 3b60c3add). The
  same handle is the primitive ZD8's ENFORCE leg needs (C5 precondition, still open).
- [done] E32 inbound body seam (`LeiosVoteSource` block/txs/blockTxsShape on the public listener; a faulting source
  is a miss, not a violation charged to the peer) and the Leios cert oracle check (now asserts every certificate
  verifies and every control is rejected) (master 9201e7e7e, Opus/Sonnet reviewed). Inert until a caller wires a body
  source. Nits open: `blockTxsShape()` should return Optional so "unknown" falls back to the per-host registry (the
  fixed shape applies listener-wide); javadoc on concurrent calls and peer-controlled chunk bitmaps; the cert oracle
  scripts' `seats-current.tsv` vs `seats-<epoch>.tsv` naming and missing README.
- [queue] A magic-164 history scan tool (no Mithril CDN for 164): needed before deploying master's Leios-only
  decoder/verdict changes (legacy-shape refusal at fetch, F5 structural cert check, M2 key-14 script guard).
- [queue] C5 preconditions: ZD8 option B (judge the boundary-crossing leg on a ticked view; today ENFORCE adopts a
  fork wholly past an epoch boundary with no block judged) and stop counting BOUNDARY_UNJUDGED as validated.
- [queue] Forge-gate log wording: `ProducerWiring` logs `⚒️  not leading slot S: … behind a validated peer chain …`
  from `mayForge`, the per-slot chain gate that runs BEFORE the leadership check, so it fires on ordinary slots
  (node-1: 5,275 lines in 8 days next to 5/5 forged; preview 183 / preprod 68 per ~day). Reads as missed leader
  slots. Reword to "forge gate: …" (or log it only on a leader slot) and count gate verdicts on /metrics.
- [queue] Producer heap at restart: preprod crash-looped on 2026-11-12 at -Xmx3g (fast-restart replay of ~465k blocks
  pushes the heap past 3 GB); -Xmx5g is stable (~3 GB heap / ~4 GB RSS). Measure the replay peak and size the
  darwin-2 producers (and the node-1 unit) from the measurement; or bound the replay's heap use.
- [queue] Restart cost = fast-restart replay, not boot: preview on a2ad0ae51 (2026-11-12 12:49Z) listened after ~40 s but
  replayed 300,032 settled blocks for ~20 min (done 13:08:54Z) and missed its 13:01 and ~13:07 leader slots. The
  ">400 s leader gap" deploy rule assumes a fast restart: size the gap to the replay (measure it per network; node-1's
  replay is longer) or make the replay cheaper (checkpoint the live UTxO/sigma so a restart does not refold ~300k blocks).
- [queue] `-Dcardano.bean.plutus.shadow=true` hangs phase-2 (found by the node-1 phase-2 gate, 2026-11-12):
  `Phase2Validator.compareTierToBaseline` compares two closure results structurally through their nested
  environments (`CekMachine.java:564-569`) with no memo, so the cost is exponential (one mainnet script at 100% CPU
  for >12 min; thread dumps in bean-agent-work/claude/gates/p2gate/logs/P2-threads-{1,2}.txt). The same compare
  reports equal bytestring / data / BLS results as different (array identity, 3 false lines). Verdicts are
  unaffected and production runs shadow off, but the switch cannot serve as a rollout backstop until fixed:
  compare by value with a visited set / depth bound, and a regression on a deep-closure script.
- [queue] Review nits left open: ZD58 header bound per slot (lags a governance increase) and cached follower reads;
  HeaderMonitor lacks HDR27-1; ZD8 closure leg cut by announce-slot epoch; ZD9 end-to-end test; ZD61 persistUpTo
  serves a possibly inexact settled handle; ZD130 shadow compares outside the lock; `SnapshotGovStateLoader:846`
  signed term compare (ZD131 sibling); `ShelleyGenesisInjection` still refuses the `"file"` initialFunds form.

## Release checklist (open-source release, scheduled ~end of November 2026)

OWNER 2026-11-05: check these before the release. Nothing has started yet. Each item has to be verified on the
release candidate, built from master after the step-1b merge and the step-5 rewrite. A plan or doc saying it works is
not enough. Source paths are in `cardano-bean`.

- [release] **Mithril fully working, client and server.**
  - The in-node download, i.e. the client, has to bootstrap from a Mithril snapshot and verify it.
  - The full signer, i.e. the server, has to sign and serve.
  - Check both on preview, preprod and mainnet.
  - Refs: `lode/decisions/0014-in-node-mithril-download.md`, `lode/plan/bean-native-mithril.md`,
    `lode/plan/mithril-in-node-verification.md`, `lode/plan/2026-10-04-mithril-full-signer-implementation.md`,
    `lode/plan/2026-09-22-mithril-retrieval-offset-fix.md`.
- [release] **Ultra-fast turbo sync: mainnet from genesis.**
  - A full from-genesis mainnet sync, with full historical validation.
  - Measure wall time and the final ledger state, and compare that state with chain truth across epoch boundaries
    (memory `deploy-gate-must-compare-ledger-state-across-epochs`).
  - Refs: `lode/decisions/0013-genesis-sync-and-bootstrap-trust.md`,
    `lode/decisions/0018-genesis-sync-full-historical-validation.md`,
    `lode/decisions/0027-from-genesis-phase2-soak.md`, `lode/plan/turbo-p2p-sync.md`,
    `lode/plan/turbo-snapshot-residue.md`, `lode/handoff/2026-07-19-turbo-snapshot-residue.md`,
    `lode/plan/sync-from-genesis.md`, `lode/plan/from-genesis-sync-future-work.md`,
    `lode/plan/2026-10-07-fast-sync-node-default.md`.
  - Related memories: `fast-path-is-the-default`, `genesis-sync-status`.
  - Open flake: `Regression_b127_q28_turbo_bounds_the_chunks_it_holds_in_bytes`, the TurboChunkSync budget test.
- [release] **History truncation: running in constant space.**
  - Evict fully settled history from the chain store, with tuning knobs.
  - Verify disk use stays bounded over a long run, and that the knobs are documented in USAGE.
  - Verify that rollback, chain-sync and serving still work within the retained window.
  - Refs: `lode/decisions/0020-history-truncation.md`, `lode/plan/history-truncation.md`.
  - Memory `history-truncation-impl` says the work was on branch `history-truncation-2`. That branch was deleted in
    the 11-03 cleanup because it had landed; check it is on master.

## Open queue

### Leios forge, EB and certification (darwin-2)

- [queue] [step 0] E51 our certify rate. Eligible-cert ours 37% vs others 96%; 87 misses all no-cert-ready/below-tau;
  bean's own tally never reached tau (`certrate/`). Cause: bean kept ONE LeiosNotify RequestNext outstanding; upstream
  pushes each vote as MsgLeiosVotes [v] and DROPS it when no request is outstanding (NodeToNode.hs:634/:675 FIXME);
  Haskell clients pipeline 100. Fix `e94a80a34` + `3bbc1a6bf` (default off) in r25. A/B running (see Now).
- [queue] [step 0] E53 forge veto. Fix in r28 (`31cb0c88d` ChainDb.appendCount-based selfForged, competingCandidate
  evidence, 12-block blind tail, PARTITION same rule, reworded forge-gate line; `c1430fa04` review fixes + strict
  txFacts parse; `ade946eee` own relays = --relay/--relay-health + pool-registered relays excluded, one-block
  sibling not "holding"). Replay: 6/7 original incidents no longer fire, 2/3 PARTITION reconnects gone; 10-31 06:58
  (own block 1 s old, 165 s drought) still vetoes (intended). Review dispositions (all
  FIXED before r28, re-review APPROVE): F1 stale height-race sibling -> competing chain needs >=2 blocks after the floor
  (`0a7d9bc12`); F2 slower brake -> classifyDrought: COMPETING_CHAIN and PEERS_FROZEN keep the 7-block bar, only
  PEERS_HOLD_OUR_BLOCKS waits for the 12-block tail (`0a7d9bc12`), own relays excluded from "holding" (`ade946eee`);
  F3 veto let go after a PARTITION reconnect -> evidence held until the delivery epoch changes (`0a7d9bc12`); F4 doc;
  F6 strict txFacts parse + on(default)/on(explicit) (`d723e6779`); F7 follow-loop + ChainDbAppendCountTest tests. Close after r28 runs and the
  veto/PARTITION counts stay sane. Analysis: `veto/` (SUMMARY.txt). Origin (11-03): slot 1406786 at 06:46:26Z logged
  "bean tip block 62654 is AHEAD of the network on a PRIVATE FORK (sustained delivery-drought)" after a real 162 s gap
  (62653 @1406623 06:43:43 -> 62654 @1406785 adopted 06:46:26.163). CORRECTION: it was NOT a leader slot (the mayForge
  gate runs every slot). 10-29 19:29 -> 11-03 07:08: AHEAD/PRIVATE-FORK veto fired 7 times, 0 on leader slots, 0 real
  forks. Defects: (a) race: tip read mid-adoption-bracket vs the delivery stamp written after -> the network's own block
  counted as selfForged (ForgeSyncGate.aheadOnPrivateFork ~:430, ProducerWiring.java:3939-3971, MultiPeerFollower.java:3707
  QUIET_IMPLAUSIBLE_EXPECTED_BLOCKS=7); (b) no positive fork evidence: a natural >=160 s Poisson gap fires it (~13 expected
  per 17.5k blocks); (c) the same predicate drives PARTITION forceReconnectAll (fired 3x on natural gaps: 10-31 06:58,
  11-01 17:14, 11-02 16:42).
- [queue] [step 0] E54 certifying forge latency. Done pending the r27 24 h read (Now). Found on r25 (8 h): certifying
  (mode=certify+eb) 32 forges 282-969 ms, median ~460 (2 lost), poisonFilter 108-712 ms; plain/prebuilt-hit 63 forges
  2-45 ms (0 lost); plain/miss 23 forges 248-364 ms (1 lost). Cause (`forgelat/`): the "poisonFilter" phase contained
  OptimisticSet.rebaseOnto, O(held x closure) via Collections.disjoint (622-tx closure 108 ms ... 2,565 -> 712 ms). Fixes:
  `1d3e847bc` linear (bench 20k held: rebase 253 -> 9.7 ms; certifying EB build 272 -> 28 ms); `3aff5d827` safety net
  `-Dcardano.bean.forge.certifyingEbBudgetMs=400` (cert-only past budget); `f5d668d27` rebase= field and pre-build outcome
  lines (r26); `2f3510a00` budget from slot start, 8 checks, saturation; `422a712d8` certifying prebuild on a second
  low-priority worker forge-prebuild-certifying (certifyAheadReason side-effect free, EB-only key + byte-identical closure
  check, adaptive lead max of last 8 +20% +50 ms in [400,1000] ms, budget excludes pending/reconcile gate waits; props
  prebuildCertifying and prebuildAdaptiveLead default ON, prebuildMaxLeadMs=1000; bench hit 0.16-0.39 ms vs fresh 75 ms);
  `1569c6334` review M1 (adaptive lead pinned at 1000 ms after one slow build) + L1-L4 (r27). Levers left: plain/miss
  ~285 ms = ref-script UTxO lookups scaling with the 20k mempool (r23 10k: 134 ms); txFacts covers part of it.
- [queue] E35 adaptive EB sizing (OWNER idea 10-29): cap our EB at min(own AIMD cap, k x running median of certified
  network EBs); raise on certify, cut multiplicatively on tally << tau; EWMA, floor, ceiling; shadow first, then flip.
  Hypothesis confirmed 10-29 12:4xZ (ebMaxTxs=2000 -> 2 of 3 of our EBs certified, 0.856 and 0.760). Shadow controller
  landed on live only: `a31b6c47b`, `00a56c813`, `fe4597c65`, `c2bb171f4`, `2101112a2`, `de7cbeb8b` (2026-10-30).
  Paused while the joint sweep runs (OWNER 11-03: keep the sweep). Before r25: 0/11 of our >2000-tx EBs certified (vs
  65/149 <500). r25: joint draws hit their targets (bound=txs, bytes within ~10 KB, incl. 8261 txs/1.97 MB and 7658/1.77
  MB), protocol trims 0, ebCompose p50 37 ms (at 20k under mixed 30-61 ms); first >2000-tx EB certified (2162 txs); the two
  ~8k-tx EBs (1419522, 1422829) missed (n=2: supports "voters can't validate a huge EB in the vote window"). Decide after
  the sweep.
- [queue] E32 rest. Certification works now (r25: 5 of 7 eligible certified; E50; E51 in flight). Left: (a) the relay's
  LeiosClosureCarry speaks W36 vs our W42 backhaul (arming LEIOS_EB_CARRY_DIR would stop votes, carry 0 EBs); public
  :3003 is votes-only; no MsgLeiosBlockOffer -> bean-ops `relay/e32-eb-carriage-w42` (15 commits, unmerged) and
  the inbound body seam (on master 9201e7e7e; roadmap decisions 2 and 6). (b) "bean never embeds others' certs"
  (LeiosVoteTally.java:805-870 evidence rule, proven bits miss tau; fail-closed by design): opt-in full-vote embedding
  per pool exists on live (`6279fd26a`, canary on JAVA3 `ec9cb7824`, follow-up `565cc335a`). [ask] whether to relax
  the default.
- [queue] E9 boundary vote drops (pre-existing, seen on dac4f5f12 and 0c56c96d1): right after each epoch boundary
  bean logs a burst of 'vote UNRECOVERABLE ... a committee member signed but at another seat' for an RB announced near
  the end of the old epoch (06:00 on 10-27: 65 lines in 4 min, rb f3a8c9c64d24; 18:00 on 10-26: 33; 00:00: 22). Seat
  shifts by a few (127->124, 66->64) look like the other epoch's committee indexing. Check which epoch's committee
  upstream (consensus 840e789b/7ff142d5) uses for an EB announced in epoch E and voted after the E+1 boundary. Count
  first. Re-verify on r28.
- [queue] E14 re-forge follow-ups (Fable approve on 7a71985f6; re-verify on live): (a) MEDIUM closure-before-header
  ~ms window: the ChainDb append signals ChainSync before the commit callback publishes the EB; a bean peer pulling at
  announce+0 can miss and retry one rung later (DemoLeiosFetchServer no-reply on miss). Fix: bounded ~50 ms wait on a
  miss for a point >= tip slot, or stage the EB into both stores before the append without the offer + evict on abort.
  (b) commit catches RuntimeException only; catch Throwable after the append. (c) tests: reservation stays committed
  after a swallowed publish failure; preparation-failure abort path; announceSlotByEbHash and the demo store after the
  retry commit. (d) a retry refused for KES_EXPIRED/ERA/BLOCK_TOO_LARGE is labelled TIP_MOVED.
- [queue] E15 forge pre-build / pending-wait / timer follow-ups (Fable APPROVE; integrated d203e9c97, live 10-28;
  re-verify, E54 rewrote parts of pre-build). Pre-build: (a) ForgeRetention.retainForgeable logs directly, so its lines
  fire at pre-build time (~400 ms early on a hit, twice on a miss); route through the caller's sink. (b) an empty held
  set caches an empty body: return null from prebuildCompute. (c) aSourcesRepublicationIsAMiss should name the reason.
  Pending wait: (d) the "empty block on the new tip" fallback never fires on the multi-peer path (ReorgCoordinator
  brackets every adoption, reorgInFlight=true) — E40 fixed the forward-only case; check the rest. (e) feed the build
  reserve from cache-miss builds only (a pre-build hit leaves it at 150 ms). (f) ENFORCE: gap>=2 at entry returns a skip
  before LateForgeSpinner can wait; return Outcome(tip,false). (g) break the wait on interrupt (busy-spins to the
  deadline at shutdown). (h) loosen the 50 ms bound in aRetryOfTheSameSlotDoesNotWaitOrCountAgain. Timers: (i)
  ebTail/packPre absorb small unlabelled steps (doc only).
- [queue] E18 astra findings (gpt-6-astra via codex, read-only on 505cea4b1; `astra/answer.md`; line numbers from
  505cea4b1, re-verify): (a) exact: tally overlay Input -> refScriptSize instead of entryOf (LedgerValidator.java:3683,
  :8109); (b) conditional: per-tx ref-script measure cached at admission (never cache "unavailable" as 0; keep pv<=10
  vs >=11 accounting; Mempool.java:7545 computes refScriptsBytes only on the !seamClaimed branch); (c) [ask]
  BlockPacker skips an oversize tx and continues (BlockPacker.java:189, BlockPackerTest:51) and the EB skips ex-unit
  overflow (LeiosProducerNotifier.java:335), where upstream partitionMempool takes the longest prefix; (d) bug, STILL
  on 2d43f6401: RelayBlockPushClient.run discards the decoded ack (`channel.receive(RelayBlockPush::decodeAck, ...)`
  then `acked++`, :118), so every reply counts as acked; (e) split append_ms (ForgeLoop.java:1561 spans ChainDb.addBlock
  AND the EB announcement commit); (f) EB closure bytes/hash cache keyed by full served tx bytes + wire generation
  (7-15 ms); (g) pre-build: record "discarded during compute" separately (ForgeBodyPrebuild.java:205 shows as
  miss(none)). txFacts (`788080759`) may cover (a)/(b): check.
- [queue] E20 EB announcement commit can block the forge thread ~0.8 s (0f9274efb, slot 898447, 2026-10-28 09:34:07Z):
  append=831.8 ms = commit 831.7 ms (backlog/monitor/locked 0.0, gc 4.0; gc.log pauses 1.8-3.0 ms, so not GC). The RB
  header was out (relay pulled at +41 ms); the EB is fetchable only after the commit (LeiosAnnouncement::commit ->
  LeiosProducerNotifier publish / LeiosProducerService ~3371), so EB fetchers on header arrival miss it (cf. E14a), and
  the forge thread is held. Normal commits 5-21 ms. Timers landed (perf/e20-eb-commit-timers `47296d494` = live
  `3fcf1c8b5`, master `38047df1f`); no split measurement recorded since. The 355-892 ms empty-body appends were E21
  (fixed). Next: read the commit split on live.
- [queue] E36 forged on a stale tip (10-29): 3 of 4 misses since 10:05Z were our blocks built before a network block
  reached darwin-2 (989950, 990425, 990759); tip-delivery p95 3.8 s at 11:08Z under flood + EB carriage. No fix commit
  found. Later classifications (E40: 3 near-slot races in 24 misses; E53: 18 forgeable-gate + 1 restart in 19; r25 8 h:
  3 same-slot battles) show no separate stale-tip class. Close if r28 shows none.
- [queue] E30 (Fable 10-29, belt gap): ForgeRetention.missingMempoolProducer (~786-799) and Mempool.externalReadInputs
  (~8274-8281) skip inputs produced by an earlier level of the same Dijkstra hierarchy, but the ledger resolves every
  level against the UTxO before the hierarchy (Dijkstra/Rules/Utxo.hs:388-389, SubUtxo.hs:247 at a8202cd7f3).
  Admission refuses such hierarchies today; remove the skips with tests. E26 follow-up `e29de0569` says "no
  intra-hierarchy skip" for the pre-sign re-check: check whether these two sites are still open.
- [queue] E31 (Fable 10-29): the EB overflow share gets no retainForgeable re-judge in production (ProducerWiring
  ~2186-2191); an EB tx with a lost reference input rides the EB. Pre-existing. Re-verify.
- [queue] E34 `db/leios/eb-txs/eb-txs.dat` was 14.3 GB and growing on 10-29: every observed EB is kept
  (uncertified-EB collection waits). Check the retention policy and disk headroom on darwin-2 (`~/bean/disk-guard.keep`).
- [queue] E42 rest: the adoption bracket's remaining forward cost is endBatch flush p50 222 + apply p50 21 ms (p90 173)
  at 10k. At 20k (r25) reconcile p50 489 / p90 628 ms: p90 is above the 600 ms E27 forge wait -> watch for empty-body
  forges; measure before raising txcount again (OWNER 11-03).
- [queue] E24 LOW led-slot-outcomes accounting: at slot 907213 (12:00:13Z, 13 slots into epoch 42) the gate's "tip
  loses the equal-height VRF tiebreak" skip wrote a chain_veto row for all 20 pools with eligible_led empty, although none
  of them led the slot (not in leadership-42.ics). Only write led-slot rows for slots a pool leads.
- [queue] E1 LATE_ANNOUNCE follow-ups (Fable, after `16909ea10`): a deadline-slot sighting with no closure or a late
  closure still books votable; bean-side follow lag also books LATE_ANNOUNCE (vote-preceded-announce could separate
  it); bean's vote window includes the deadline slot, upstream ends at its onset (W1 governed window may cover the
  last point: check).
- [queue] E3 stale-tip forge skip (2026-10-24 10:19Z, slot 555558): the tip arrived at slot start before the mempool
  caught up. Count how often, then consider an empty body instead of a skip (E40 `emptyOnUnreconciled=true` may cover).
- [queue] E23 forge optimisation program (OWNER 10-28: all of them; round 1 off master 1e08dff3b; each: Sonnet -> review ->
  Fable -> full suite -> ff master; deploy = cherry-pick onto the live line). Round 1 landed (E21, item 2 prebuild-eb, E20
  timers), item 4a and item 1 landed (see Closed). Open: items 3/4b (shadow first) — status not recorded; find the plan
  the items refer to and check.

### Leios protocol and parameters (w43/w44 follow-ups)

- [ask] E45 W4 adaptive endorsements: with auto+config+no caps bean runs SHADOW (opt-in
  `-Dcardano.bean.forge.ebAdaptive=upstream`), a deviation from upstream. OWNER TO CONFIRM. Flip criterion: shadow scale
  ≈ estScale. Later owner decision: after shadow data, drop the explicit caps to follow the network?
- [queue] E45 V2 tx-submission (tolerance const_MAX_TX_SIZE_DISCREPANCY = 32, ON@2f1c154f V2/Types.hs:128): live pin
  config.json:154 = TxSubmissionLogicV1. Switch to V2 only after measuring intake
  on darwin-2 (a re-pin to the w44 config would switch it).
- [queue] E45 W3 egress nits: dead-name DNS kept forever, DNS burst on mainnet, egressUncharged untested. Mainnet keeps
  egress off in its nixops config until measured there (OWNER 11-02). Bean deviation to keep in mind: keep-alive bound
  10 s on credit (upstream lets it lapse); worst case 2000 conns -> 40 kB. P7 forge burst: local-root block 8 ms, closure
  119 ms, rest block 190 ms.
- [queue] E45 W5 not done: closure-validation steps/mem totals (5.3).
- [queue] E45 W2 next lever (not setup): SWEEP NO_EB_REPLY 664/h + CONNECT_FAILED 105/h are wasted dials. Also fix
  bean's EB_ABSENT comment: upstream LeiosFetch drops the whole connection on a request for unknown data
  (ExnLeiosUnknown*).
- [queue] E45 W6 notes (W6 fixed BEAN-AR-20260818-23, from-genesis mempool pparams frozen at genesis): verify that W42
  voters run scripts; document that cap-refused script txs inflate
  admitted_never_carried. Mainnet delta of tip+1 (expired tx stays until the next block; invalid_before tip+2..wall
  refused): deploy to mainnet separately via nixops, away from the elected slot.
- [queue] E45 optional: adaptive endorsements beyond W4; local chain-sync certifying-block gap.
- [queue] E44 rest: tip+1 (`7af305976`) made the prompt expiry eviction inert everywhere (ticker not started). OWNER 11-02:
  keep for now, remove later. Max-age (`maxAgeSlots`, default 0) has the same gap, unchanged. Review F1 (every eviction
  bumps publishGeneration, discards the prebuilt body, resets N2N peer cursors; baseline prebuild hit 111/134 = 83%) only
  matters if the eviction is re-enabled.
- [queue] W43 nits (Fable APPROVE on 0c56c96d1): (1) the sidecar origin is adopted unchecked when the base is under the
  ceiling (refuse origin.epoch > baseEpoch; run the raw-45/46 equality on every seed with a history); (2) USAGE line: a
  pre-v2 ledger-checkpoint.params is refused once (fresh fold), not a fault. Re-verify.
- [queue] W43-OPS-2: held-back and sent offers are neither logged nor counted -> add
  `bean_leios_offers_{sent,held_by_lead}_total`. Also fix runbook :220 and USAGE.md:329 for the 1200 offer lead
  (re-verify whether done).
- [queue] W43 Q4: key 45 above the 600,000 B wire limit: bean keeps the last valid limits and alarms (owner); ask IOG
  which release raises the limit.
- [queue] W43 Q6: CIP-164 PR #1296 head 7b9b55cb signs the raw 32-byte hash; w43 and bean sign the 34-byte CBOR form.
  Not asked; offer the owner a draft review comment.
- [queue] E46 nits: FROM_EPOCH passthrough for `make ratify-shadow-check`, `.1` overwrite, map key order fails closed.
- [ask] E46 RATIFY-enact shadow (`5c0885df5`, `28b6a8732`, live since r19): useful only on snapshot nodes
  (preview/preprod/mainnet). Deploying there needs OWNER approval. OWNER 11-02: "Count, then flip" ratify.enact on
  snapshot nodes (clean_epochs >= 3). This also carries D2 below. The shadow: RatifyMonitor tap -> RatifyEnactShadow
  worker; exact in-node evidence (cost models via script_data_hash, deposits), one-way bounds, per-epoch CSV +
  `scripts/ratify-shadow-check.py` (Koios); kill switch `-Dcardano.bean.ratify.shadow=false`. The flip changes only
  non-major pparams, reward params (rho/tau/a0/nOpt), ProposalDepositIncorrect and maxBlockExUnits rules. No auto truth for
  leios (CSV only).
- [ask] D2 keys 0-39 are deferred behind `-Dcardano.bean.ratify.enact` (off on live; owner decision WS76 F2, 2026-10-01,
  soak first). To follow them: HE-B1 soak against a node oracle (needs B3), zero disagreements over >= 3 boundaries,
  then flip on magic-164. On leios E46 counts only (served=none).
- [ask] E48 Gate B: under ENFORCE the ahead-state case no longer does the bounded park (probe-verified). Record this
  before any enforce flip (owner). Follow-up [queue]: point-pinned account reads (or re-fold the tracker only to the UTxO
  frontier).
- [queue] E47 follow-ups: count a resubmitted-and-carried tx as recarried (depth-16 rollback 11-02 18:01:36: f7098b51
  and child 08bc7d6b; bean never re-admits rolled-back txs, so the 4200-slot horizon still finalises it). Class-a setup tx 15824bcc and lock d9c14bbc#0 were
  the 11-02 triage cases. The DROP-ON-REVALIDATE text "input spent on-chain" is inaccurate: the code checks only absence from the working UTxO
  (Mempool.java:5944); reword "input not in UTxO". Flood mix class d (low-weight failing script to bean only) is not
  enabled: check which Opus review points (H1 one d admission spoils every bean EB while it sits in the mempool: cap 1,
  TTL ~120 slots, detect forged d; H2 d cap in-memory only: persist latch; H3 offline-admitted d still goes live; M1 mix
  masks NOACCEPT; M2 d wrong-reason refusals counted + takes whole rate; M3 config errors kill the flood; M4 no live
  cost-model check / carriage watchdog / smaller in-flight; L1 refInputs cost params ignored; L2 fuel inflation; L3 nits)
  the later flood commits (`7b841bc`, `e6e2643`, `71567a2`) closed before enabling d. Rollout plan: a:1 at 0.1 tx/s,
  gate on oracle bean_admits_node_refuses=0 and carried>0, then b/c (done), d last.

### Ledger and protocol parameters

- [queue] [step 2] C5 and F5 (DEFECTS ids): held for a live-deploy count by owner ruling ("count first, then flip").
  The only 2 of the 240 first-wave items not ticked (t073). C5 data point (10-15): node-1's old build's gate divergent
  counter climbed ~20/h of ~185 judged/h (steady, not an alarm). F5 counts from the Leios producer log under --leios.
- [queue] Remediation X backlog whose merge is not recorded in this file (check statuses in `grok/remedy/manifest.json`):
  X2-X5 (b106, the mempool re-check follow-ups: X2 X4 mempool delegation certificates and forge re-check with ticked
  accounts; prepared, never launched), X12 (b101 sibling ratio readers), X14, X15 (minimal-branch report), X25 MIR patch
  (held: apply only gated to the tool path or after a 3-network replay), X32 (half done in b170), X34, X37, X43, X46 (w35
  sub-level certificates: validate and discard, low), X47, X48, X62 (W36 V1-V3 Dijkstra refusals, Leios flag only), X63
  (V4 cost model not seeded, query bytes). X65 was NOT_A_DEFECT.
- [queue] B2 (decided 2026-10-26: B1 + followed keys, deferred keys at genesis with a stale count; owner later:
  followed = 34, 35, 40-48, the major, sigma's 5, 6, 8-11, 29, 38, AND 49-56). STILL TODO on `2d43f6401`:
  `GenesisParamState.FOLLOWED_KEYS` = {34,35,40-48}; set the owner's set. Serve B1 on N2C GetCurrentPParams (today
  ChainNodeQueryState supplies none and the dispatcher serves ConwayProtocolParams.pparams(): mainnet Conway, 31 entries,
  protocol version 10.0); serve only what validation uses (L-ENACT2). Partly covered since: E45 W6 FromGenesisParamFollower
  puts the from-genesis mempool on the network's enacted pparams (`baac49e05`, boot line PPARAMS-SOURCE source=network).
  The r19 boot logs "genesis-params DISAGREE x61" (pre-existing GENESIS-PARAMS shadow): classify the 61.
  Original plan: before B2 build the rc-2026w41 Haskell node (cardano-node 715b8d2a: ledger 505fa722, consensus 5cc95f4c,
  cli 40f41676), sync magic-164, match B1 byte for byte (done as w42 instead). Background: the live network is prototype-2026w42 (iohk-nix d68984be MinNodeVersion 11.1.0.164-prototype-2026w42):
  cardano-node 2d6a2a66, ledger 9df9f98c, consensus 840e789b. Reference node darwin-5 `~/leios-ref` (pid 39027 on 10-26, synced); B1 is
  byte-identical to it at epoch 33 (54/54 after `8a32b6127`). Evidence `claude/leios-w42/haskell-ref/`.
- [queue] B3 RATIFY seed from B1 (54 entries), so its candidate is comparable with the network byte for byte (needed by
  the HE-B1 soak, D2). RATIFY's holder was mainnet constants + conway keys 25-32 (nOpt 500 vs 150, ExUnits mem, no cost
  models): its own 31-entry conway-genesis copy (GovernanceBoot K-ENACTSEED).
- [ask] B4 flip: count-only merged (`cbf4a2672`); B1/B4 are live on darwin-2 since 0c56c96d1 (10-27). Read the real
  counts, then ask the owner to flip (mempool onto B1 after zero disagreements). Validation change for the flip:
  SnapshotLoader picks sources by array width (>32 ref-script caps, >34 stride/multiplier, >35 maxPledgeLeverage); prove
  wide and narrow decode equal on live genesis first. Today "Babbage/Conway-era additions absent => those checks inert".
  The darwin-2 flood cost measurement of B4 is pending too. Design: async shadow at Mempool's two validate sites, pure rule
  probe under G and B1 (enacted view), would-reject / would-admit per rule, local vs relayed origin; no live probe tx;
  phase 2 out (B5). Nits (Fable re-review, approve, cbf4a2672): probe_disagrees counted
  in judged_total AND skipped_total{probe_disagrees} (drop it from skipped_total); close() should clear the queue; USAGE.md
  lacks the PROBE-DISAGREES line; a real CertState-wired UnRegStaking case for probe_disagrees once B4Rig can build one;
  DESIGN-mempool-count.md not updated for unmeasured / probe_disagrees.
- [ask] B5 phase-1 block monitor (BlockValidator) on the from-genesis path: StorageStage builds it only on the snapshot
  path. Build it from B1 in monitor mode? (E45 W6 H1 notes the same gap: no BlockValidator on from-genesis.)
- [queue] B1-F (Fable, approve on e95305dca; re-verify): (1) a re-crossing of the same epoch on another fork that changes
  a disagreement's value pair is counted but not logged (the (epoch, who, key) dedupe runs before the pair check in
  GenesisParamShadow.observe); (2) one INFO line per boundary with the disagreeing counts, for nodes whose metrics are not
  scraped; (3) Regression_b1_epoch24...:318-319 does not prove the version tap (the stored-chain regression does); (4) no
  test boots LedgerStage.build over a chain with a 45/46 proposal; (5) GenesisPParamsTest @AfterEach resets the
  prototype to default instead of the prior value; (6) since 1a9c8c8a2 (Codex R48-PARAM-1)
  ValidationStage.enactedUpdatesSink rethrows after delivering to both schedules, so LedgerStage.withShadow skips
  shadow.onEnacted for that boundary; call the shadow in a finally; (7) (Fable on 8a32b6127) GenesisParamState's
  fold-level try/catch serves a key-18 update with non-int vector elements raw, uncounted; validate key-18 values with
  CostModels.decode in enact() and let the fold failure count; (8) vendor the real epoch-24 proposal's update map bytes
  (the test hand-writes minimal ints) and record the LSQ capture command for the Haskell fixture (lsq_query.py,
  haskell-ref/README.md).
- [queue] C2 rest: serving a W42 snapshot's array as-is is NOT verified (DijkstraW41Parameters: "a 46-entry array stays
  46 entries"). Seeding from the array and the previous array is in (da55f9d5a; SnapshotLoaderLeiosParamsTest).
- [queue] C3 rest: missing a boot-harness TRUST resume and a Leios snapshot boot (no fixture); the served array is not
  asserted. Regression: cross an enacting boundary, restart from the checkpoint and from a snapshot, assert the
  parameters in force and the served array equal the enacted ones. (Covered: refold
  Regression_paramrestore_refold_rebuilds_the_schedule; ParamRestoreTest / ParamScheduleRestoreTest on synthetic states.)
- [queue] C4 (Fable, on phase 1): the candidate-failure counter counts per boundary crossing (reorgs and every boot's
  refold re-cross); RatifyMonitor.enactedParameterUpdatesForEpoch swallows the same throw silently (sigma's path); the
  counter is exported only when a schedule exists (non-Leios nodes never see it); thread the replay's folded count
  instead of re-asking holdsFromGenesis; the fallback reason is wrong when no replay was attempted (shelleyGenesis absent
  or no ledgerStateTracker).
- [queue] C5 (Fable, on phase 2; "C5" here is the param item, not the DEFECTS id). RefScriptCapSchedule.discardAfter
  re-push FIXED by 1a9c8c8a2 (Codex R48-PARAM-2). Left: a checkpointer pass between LedgerStage and ValidationStage can
  write a checkpoint without a current params sidecar (next TRUST resume refused once, self-heals). Untested:
  indefinite-length pparams array in leiosParamsOf; an array with -1 caps. Nits (approve on da55f9d5a): (1) the
  previous-array paths disagree: an unreadable or mistyped ConwayGovState[4] is dropped with a WARNING
  (ParamRestore.previousLeiosParams) while one that reads but fails derive aborts the boot (seedBase); make both abort,
  or both fall back and report non-authoritative. (2) comment at LeiosParamsSchedule.checkRestore: the genesis-base dry
  run equals the real restore only while derive's guards are per-field. (3) pre-existing: install derives only the final
  fold, so an intermediate inForce entry that fails derive but is later overridden throws only at paramsFor(that epoch).
  The candidate-failure count never decreases, so a failure on a rolled-back fork withholds the params sidecar until
  restart (one extra fresh fold).
- [queue] D3 after B1: LeiosParamsSchedule and RefScriptCapSchedule read from the one state instead of their own
  overlays (removes the "applied in one place, dropped in another" class). On 10-25 there was no one state: mempool =
  shelley-genesis scalars only, RATIFY = its own 31-entry copy, Leios = LeiosParamsSchedule, ref-script caps =
  RefScriptCapSchedule (mempool since moved onto the network's pparams by E45 W6).
- [queue] D4 rollback across an enacting boundary reverts the one state (WS58/WS59 rules); test it.
- [queue] A3 (Fable low, on a2358d8a3) follower registration: the from-genesis replay registers 34/35 and 40-48 when it
  builds the sink (LedgerStage ~717-721), before it knows a RATIFY monitor exists; move registration to the
  setEnactedParameterUpdatesSink install sites. Sigma registers reward keys 8-11/38 even when it has no reward params
  (maxSupply == 0 rotation); split the registration. Neither can produce a wrong message today.
- [queue] E2 minPoolMargin (key 39, 0.015 on magic-164): no check found on `2d43f6401` (key named in Enact.java:189,
  GenesisPParams.java:130/185, StockShapes.java:134). Verify whether the W41/W42 POOL rule enforces it at cardano-ledger
  505fa722 / 9df9f98c.
- [queue] E13 σ divergence under the flood (10-28): epoch-40 stake distribution, bean freeze-perpool vs the darwin-5
  Haskell reference (GetStakeDistribution2 via haskell-ref/lsq_query.py, fixed for multi-segment replies): 131 of 150 pools
  identical; all 19 of OUR pools (the flood wallets' stake) are higher in bean by ~600 ADA each (ours: ref
  19,203,667,869,044 = 9.04%, bean 19,215,171,054,172); totalActive bean 212,344,380,890,906 vs ref 212,332,411,912,620.
  Likely flood txs (mostly folded via certified EB closures) not fully reflected in bean's σ fold for the 18:00Z
  snapshot. Leadership effect negligible (threshold ~0.06% high); find the missing spends. Re-measure on r28.
- [queue] T1 hard-fork version bound: bean refused major above 12 or a minor that is not a Word32 (as conway 1.23); the
  relays (cardano-node 11.0.1, conway 1.22.1) accept major 13 and any minor; reachable only through an is_valid=false
  tx. Posture is set by the standing rule "accept what either accepts". DEFECTS T1 was ticked in t032 (`f8f887980`,
  b114): check whether it is this item, then close.
- [queue] T3 forge stamps the protocol major from the live parameters and throws if they are unavailable at forge
  time (`ProducerWiring.forgeProtocolMajorSupplier`): a missed block instead of a fallback. Re-verify.
- [ask] T2 a Java Error on the MONITOR gate worker halts the node (exit 70). Decide whether a monitor-only worker should
  ever halt a producer. Precedent (Claude, E46 L1): contain-and-disable except VirtualMachineError.
- [queue] L2 Leios prefetch marks announced EBs certified (retention only; read-only resolver fix). Re-verify.
- [queue] L4 `TxSubmission2Server.txIdOf` decode-failure handling (now at TxSubmission2Server.java:923 on live).
  Re-verify.
- [queue] L5 committee seats built from an unordered map in `LedgerAccountingGovernanceState.committeeState` and
  `GenesisStakingReplay.liveCommittee` (no written bytes found to depend on it; not traced fully).
- [queue] Q5 fork path (`AnchoredBranchLedger`): a fork whose first leg starts an epoch is judged against the balances
  from before the payout; a reachable false refusal under ENFORCE. Failing test described in FS-J2.md.
- [queue] Q6 read-only decided-outcome query on `RatifyMonitor`, to remove the judge's abstentions on
  governance-credited accounts and the treasury. A14 "side-effect-free RATIFY query" merged (b193, t034 `76f8a4ab9`):
  check whether the judge uses it, then close.
- [queue] Q8 Leios: `tickedView` omits the certified EB closure for a CertRB that starts an epoch (Low). Re-verify.
- [ask] Remediation follow-ups still to ask (from 10-17): X17 b-e (genesis seed edges; need owner design), X28, mempool
  capacity under --leios.

### Relays and diffusion

- [queue] E25 relay leak = no external hot follower (CONFIRMED 10-28 on the bean-relays diffusion CSVs,
  /data/relay-diffusion-leios.csv on fra/iad/sin): of our 119 forged blocks since 05:07Z, 5 had ext_pulls=0 on all
  three machines (only the 2 mesh pulls), and 4 of those 5 are exactly the 4 relay-leak losses (898109, 901230, 901824,
  910382); every block with >=1 external pull landed (median 6). The relay had the block within 0.42 s on all machines.
  Heartbeat ext-parked was 0 in 14% (fra), 29% (iad), 81% (sin) of heartbeats over 41 min. Next: correlate ext-parked=0
  windows with relay events (heap drains, restarts, disconnect storms); levers: be a better upstream, more independent
  paths, ask the hub operators to local-root our relay. Noise to fix: bean dials its own relay as a ledger peer ~3/min
  and drops it (93.216.15.x, 118 of 154 short sessions). Earlier leak blocks after teardown storms: 910382;
  913796/913888/913907 (10-28; storms fixed by E25 da1c355). External hot-promotion of our relay is emergent (memory
  `relay-diffusion-hotpeer-gap`). Next: capture the next relay-leak loss live from fly logs.
- [queue] E37 single point of failure: ALL our blocks, EBs and votes leave darwin-2 over one link (--relay
  149.248.207.x:4003 -> anycast -> fra). When it is down, all 20 pools go silent at once (dashboard: 1,602 of 3,404 RBs
  in 24 h had none of our votes at darwin-5, all-or-nothing; windows = E29 + keep-alive flapping; none since 13:00Z
  10-29). Add a second --relay (RelayClientWiring already loops over relays) and/or block push; arm EB carriage on the
  second relay too.
- [queue] E38 relay `:relay-runtime:test` has 6 pre-existing failures (also at v55 7857922): BlockFetchTelemetryTest x2
  (preflight count one short), N2nRespondersTest (8 public seams vs 6 reviewed), RelayBoundaryValueTest (protocol set now
  includes 19), RelayHeartbeatLeiosTest (vote-count suffix), Regression_producer_backhaul_stall_redials (20 s timeout,
  undiagnosed). Decide test vs code per case; never weaken.
- [queue] E16 MultiPeerFollower fast-evicts BOTH configured roots every ~2 min (hub down 32%, tunnel 74% of 5.2 h on
  10-28; Haskell never churns local roots). Hygiene only; no forge-rate effect measured (slot 878084 hypothesis REFUTED:
  hub evicted at forge -> ref adopt p50 0.93 s, 1/17 lost; hub up -> p50 0.90 s, 6/60 lost; data
  `forge-rate/hub/hubsplit.py`). Origin: slot 878084 (10-28 03:54:44Z, BEAN9) forged at +199 ms, relay pulled it, but the
  reference first heard the EB 34 s later (via 152.53.17.x:3010) after the network's own 38823 at 878116. Other stalls
  with the hub up: 871932 124.6 s, 871990 67 s, 872008 49 s (02:12Z). The 127.0.0.1:31003 tunnel peer is retired since r18.
- [ask] [step 4b] bean-ops relay branches: `fix/relay-fork-switch-teardown` (3; the E25 fix runs as
  `relay/v55-w42-plus-fix` da1c355), `fix/e28-preview-blockfetch` (7; E28 runs as 0c65a4c), `relay/e32-eb-carriage-w42`
  (15), `fix/relay-widen-protocols-at-auth` (1). Also check what the Fly relays actually run (memory: live relay built
  from a dirty checkout with an uncommitted W42 vote wire).

### Tests and flakes (step 3a)

The 4 known suite failures on live are ChainDbCloseDrainRetryTest, Regression_l_a4r, Regression_ws30 and
W42Dev1LiveMusashiGenesisBootHarnessTest. Owner review groups: NDC-2 count-vs-throw (7), governance deposit/boundary
pparams (2), enforcement posture and taxonomy (2), Leios composite budgets and replay (8).

- [ask] [step 3a] E8 BLOCKER for deploying master: from 38f730205 (zcode5 S7/S8, EbFoldingBlockSink pre-decoded
  pass-through; master only, NOT on live) eight closure-fold tests fail on master 55d227d70:
  Regression_closure_verdict_scoped_to_one_composite_application (2), _closure_split_verdict_sigma_folds_what_utxo_conceded
  (2), _closure_stall_unbudgeted_composite_budget (2), Regression_parallel_replay_skipped_the_eb_gate (2); each counts two
  folds or two 3-arg applies where one is expected ('the closure was never obtained, so neither half folded it: expected
  0 but was 1'). All pass at 0c56c96d1; the first and last class pass at 38f730205^ and fail at 38f730205. = owner
  review group "Leios composite budgets and replay (8)" (files carry uncommitted edits: find the owner first). The 1b
  merge brings 38f730205 into the live line: resolve before deploying the merge.
- [ask] [step 3a] E6/E6b fixture failures (E6 confirmed 10-26: they fail identically at e1b2d51e0, before da55f9d5a, and
  3/3 at cbf4a2672; E6b triaged on master 55d227d70): (a) Regression_l_a4r_ahead_later_boundary and
  Regression_ws30_freeze_liveness: 'tx size 22 exceeds maxTxSize 0' (T25 governed-zero maxTxSize, 747a58481; a full 31+
  array carries governed maxTxSize 0, now enforced). Our analysis: fixture bug; give the fixture array a real maxTxSize.
  = owner review "governance deposit/boundary pparams (2)". (b) ChainDbCloseDrainRetryTest.
  closeDrainRetriesAFailingSettleAndSettlesEveryBeyondKBlock: NoSuchElement at :131 reads immutable.tip() on the
  ImmutableDb that db.close() closed (7d022bfeb retires closed segments); a probe that reopens the store passes every
  assertion (tip 2, 4 attempts, settler stopped). Fix: reopen the store before asserting. (c) l_a3
  (Regression_l_a3_delayed_self_adopt_never_folds_an_orphan): from 9b78f6487 the forge path held the chainDb monitor
  through adoptLocal, so the test's 'switched and parked on the adoption lock' point was unreachable; it does NOT fail in
  the r28 suites (E21 `a750c1cc7` changed that lock). Check on master. (d) Regression_net6_n2c_server_hardening failed once
  under a 4-worker suite, passed alone: load flake.
- [ask] [step 3a] E5 W42Dev1LiveMusashiGenesisBootHarnessTest.liveGenesisEpochOfAdoptedSlotsIsTheSameOnEveryBootPath
  (`:node-app:bootHarnessTest`, since a2358d8a3): "a dijkstra-genesis with 16 top-level keys declares no supported Leios
  generation: only the 24-key rc-2026w42 dijkstra-genesis.json is supported (W42)". Fallout of dropping pre-W42 Leios;
  the fixture needs the 24-key genesis. (It passed once in the 6d7dd2476 suite.)
- [queue] Regression_b127_q28_turbo_bounds_the_chunks_it_holds_in_bytes failed in BOTH r28 full suites (c1430fa04,
  2d43f6401) but never in r20-r27; passes alone, 4/4 under load, and with the whole node.sync package; r28 changes no
  sync/TurboChunkSync/ChainStore/ImmutableDb file. The test sleeps 500 ms then asserts others<=1
  (Regression_b127_...java:184-188) -> timing race exposed by the suite's JVM/test grouping; investigate (could be a real
  TurboChunkSync budget race). Earlier X40 flake on the same test family (Regression_b127_q28, 10-14/10-15).
- [queue] E41 optional product tidy: MultiPeerSelection.bestPeer abandon loop (L166-175) keeps the first entry on a tie;
  sort it by key like phase 1.

### wb-substitution locli trace (step 3b)

The work is the checklist, not the narrative spec. All boxes are unchecked. Nothing is implemented. Each box is
source-located and says why locli needs it. Do not emit stand-in events or timestamps. Worktree
`cardano-bean-wb-subst`, branch `spike/wb-substitution`.

- [queue] [step 3b] Implement `cardano-bean-wb-subst/lode/plan/2026-11-04-locli-trace-events-todo.md`. Spec:
  `cardano-bean-wb-subst/lode/plan/2026-11-04-locli-trace-events.md`. The second gpt-6-astra review (2026-11-04) is
  already in the boxes (self-fetch suppression, retained-prefix and deep-reanchor adoption, rollback revalidate
  removals, rollback re-admit as AddedTx). This is the locli subset for the workbench spike. It does not answer D20.

### Performance backlog (instrument, measure, then change; OWNER 10-14)

- [queue] P1 a thread is started per script evaluation (about 240 per second in the profile).
- [queue] P2 `Credential.hash()` clones in the comparators of `LedgerStateCheckpointCodec.encode`.
- [queue] P3 the parity run spends minutes in its own digests at each comparison point (harness only).
- [queue] P4 from FS-P1: the settled checkpointer folds the replay a second time; mempool sink cost on replay; the
  governance tracker re-decodes every block.
- [queue] P5 streaming for `LedgerStateCheckpointCodec` and `GovStateCheckpointCodec`.
- [queue] P6 memory pressure on this laptop: separate its cost from the code's (a run with the machine quiet).
- [queue] Mithril chunk check on import (10-14, b162): chunk tool no measurable cost (SHA-256 on the fetch threads); peer
  tool 0.68-0.72 of the unchecked rate on Byron (check phases 1.6-2.0 s of 10.6-13.8 s); one chunk held (largest 35.4
  MB), transient twice that (ImmutableBlock clones the body) plus a duplicate decode: first candidates. Timers:
  `-Dcardano.bean.sync.certify.timers=true`. Report `reports/remedy/b162-import-authority.md` step 5.
- [queue] Import fold with the witness rule on: 2,538 / 3,097 / 3,445 blocks/s against 4,324 / 4,396 / 4,431 off (same
  build f194f609a, same real span); off-heap 2,684,354,560 against 1,610,612,736 bytes (80-byte against 48-byte slots).
  Split in `reports/remedy/b091-import-fold.md` "Measurements" (signatures 2.3-3.6 s, UTxO 0.5-1.7 s, value+witness
  0.05-0.46 s). Ideas NOT measured: a separate credential column so the UTxO phase keeps its 48-byte table; one signature
  set per transaction instead of a hash set. OWNER: "improve/optimise through other safe/proper means" (not by switching
  the rule off).
- [queue] N3 blocks 1..1,000 "store burst" (78 ms per block): not covered by a recording; record from the start.
- [queue] N4 judge fixes (owner: both): (a) UTxO lookup over the per-block overlay chain, counter for layers walked
  first; (b) Plutus cost model built once per parameter change. Re-verify against current code.
- [queue] N5 heap (owner: "compact on-heap, and devise an off-heap strategy too. Ideally so we can use both as
  needed"): compact stake index behind a seam that also admits an off-heap backend; off-heap strategy as a design for the
  owner.
- [queue] Q7 a synchronous judge runs the epoch transition twice per boundary (12 to 20 s here).
- [queue] Q11 snapshot boot decodes the pool distribution twice (settled seed and validator seed); unmeasured.

### Fast sync (`lode/plan/2026-10-07-fast-sync-node-default.md`; DIRECTIVE 10-07: fast path default)

Re-verify each against the plan and current code; these date from 10-13.
- [queue] Q1 W5: performance from the measured split (the judge first; see D1 of that plan).
- [queue] Q2 W6.
- [queue] Q3 W7: the default flip. Gate: PARITY OK on the merged head (R1) and the plan's other gates.
- [queue] Q4 W8, W9.
- [queue] Q9 a boot that resumes from the ledger checkpoint after a stage is not tested.
- [queue] Q10 parity gate could compare the `.file.` items at labels other than H.
- [ask] D11 plan decisions still open: D3, D4, D5, D8 (preview catch-up off-box with live peers), D9 (min peers).
- [ask] D12 MONITOR worker at an epoch boundary: keep abstaining on first-leg withdrawal amounts (as merged), or take the
  view at hand-off (one more epoch transition on the adoption thread, 12 to 20 s here).
- [ask] D13 handoff without a nonce file above the tip (closes the narrowed kill window of FS-W4b; changes FS-W4's
  assertions, so it needs a reviewed test patch).
- [queue] N2 fix the watcher of `fs-final-real.sh` (it matched a wrong pid). Low; check whether the script is still used.

### Hygiene and low follow-ups

- [queue] E43 audit of shutdown-only interrupt exposures: ImmutableDb Segment reads, SecureDirectory forceDirectory,
  Mithril stores interrupted at shutdown.
- [queue] E19 low follow-ups: the recheck bound has 3.3% headroom (re-derive when the recheck changes);
  check-producer-profile parses every non-comment line, not just the launch (so a "-D..." inside the BUNDLE line's
  trailing comment is parsed as a flag); the pending-block wait and TIP_MOVED bound are not driven by LoopClock; a
  non-hit pre-build in the bench leaves no report.txt.
- [queue] F1 FS-W0: timer `stop()` inside try blocks whose catch counts a refusal; untested timer plumbing; null timers
  accepted; `fs-w0-real.sh` jcmd PATH.
- [queue] F2 FS-W4b: the ordering test reads `FollowStage.java` as text.
- [queue] F3 `BlockValidator.java` keeps growing: 4,098 lines on `2d43f6401` (was > 2,000 on 10-13). Split.
- [queue] F4 lows of the decoder batch, PD-VRF, FS-J1, FS-P1, FS-P2, TF-1 (in their review reports).
- [queue] L3 `InboundN2nListener` bind-address setting (two tests still exposed to the port-steal flake). No bind setting
  found in InboundN2nListener on `2d43f6401`.
- [ask] [step 4] the shared stash (6 entries): `stash@{1}` = 'b090-flip-wip' on remedy/b090-containment (old note: drop
  0a0781c8f by sha after checking); the others may belong to other sessions.

### Older owner asks (from 10-13; re-ask or drop)

- [ask] D20 trace parity: which level of ambition, if any (envelope and the analysis-tool subset as JSON lines; full
  chain-following and forging groups; forwarding to cardano-tracer). Research R4
  `lode/research/reference-nodes/cardano-node-trace-parity.md` (282c30b62). The locli subset for the workbench spike is
  already specified and is not this ask. Implementation checklist (unchecked):
  `cardano-bean-wb-subst/lode/plan/2026-11-04-locli-trace-events-todo.md`. Spec:
  `cardano-bean-wb-subst/lode/plan/2026-11-04-locli-trace-events.md`. See the step 3b queue item.
- [ask] D14 audit rows 4 and 7.
- [ask] D15 the 47 Dijkstra header entries.
- [ask] D17 Mithril full signer: preprod shadow (a deploy).
- [ask] D18 lid-close sleep setting of this laptop (agents stall when it sleeps; memory `agent-stalls-are-the-laptop-sleeping`).
- [ask] D19 run data under `grok/data`: which may be deleted. Was 65 GB on 10-13; 19 GB on 2026-11-04 (`du -sh`).

## Checklists

### E34 leadership conformance

- [x] Fix scheduled leadership for zero-stake distribution members at `f = 1`; cover direct and scheduled election, certificates, and the `f < 1` control.
- [x] Add independently sourced E34 primitive and exponential comparator boundary regressions.
- [x] Add independent fractional-stake leader threshold boundary vectors.
- [x] Add an applicable independent complete Praos schedule fixture, with provenance. TPraos scheduling is not exposed by Bean’s schedule API.
- [x] Run affected checks and obtain independent Astra review before fast-forward merge to master.

### Locli BlockProp emissions

Checklist `lode/plan/2026-11-04-locli-trace-events-todo.md`. Spec
`lode/plan/2026-11-04-locli-trace-events.md`.

- [x] Emit the checklist seams. The last `gpt-6-astra` review (`codex exec -m gpt-6-astra`, xhigh, read-only) returned RIGHT after the emitter moved ahead of relay clients. `LedgerMetrics` stays silent until both utxo size and `fragmentChainDensity` exist. The workbench shim, peerless boot, and bench tools stay off this commit.
- [ ] Run the Q11 locli BlockProp smoke. `locli` was not available, so that box stays open.
