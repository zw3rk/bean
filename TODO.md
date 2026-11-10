# cardano-bean: TODO

> **Pre-release:** this file is the working queue and still carries operational detail (host names, paths under
> `bean-agent-work/`, rollback recipes). Rewrite it into a public-facing TODO as part of the naming and history
> remediation (step 5) before the open-source release. Relative paths `claude/…` and `grok/…` below are under
> `bean-agent-work/` (outside this repo). Moved here from `bean-agent-work/grok/TODO.md` on 2026-11-10.

The supervisor's work queue for cardano-bean (owner 2026-10-13: "queue in the todo tool, fallback grok/TODO.md";
owner 2026-11-10: the queue lives in this in-repo TODO.md, rewritten before the release). Restructured on **2026-11-04** (triage against the git refs below). Every fact of the old file is
kept: open work is in **Open queue**, owner rulings in **Decisions log**, finished or dropped entries in **Closed**,
deploy rounds in **Rounds**. The verbatim pre-triage text is `grok/TODO.md.bak-20261104-pre-triage` (never edit it).

Legend: `[queue]` open, not waiting on anyone. `[ask]` waits for an owner decision (the line says which).
`[step N]` = roadmap step. "re-verify" = the cited file:line or SHA is from an old tree; read it at the current ref
before acting.

Id namespaces: E1-E54, G95, Q1-Q11, P1-P6, T1-T11, L1-L5, F1-F4, N0-N5, R1-R7, D11-D27 and the protocol-parameter
ids A1-A3, B1-B5, C1-C5, D1-D4, W43-* are this file's own. `DEFECTS.md` uses its own groups (C, N, P, Q, S, T, V, A,
E, J, L, M, ZD); the remediation follow-ups X1-X69, Z-* and LF1-LF4 live in `grok/remedy/manifest.json`. DEFECTS.md
also has its own X1-X5 (refuted); its U1 is unverified and superseded by P25.

## Refs (2026-11-04, ~12:30Z)

- (Old header: integration branch and local master `bffcf2bd8`, last update 2026-10-15 11:20.)
- cardano-bean `master` = `ba99de90e` (2026-11-04 19:47 KST, plutus-uplc Wave 9). Other sessions commit there;
  read-only for this queue.
- `live/round17` = `2d43f6401` (worktree `/Users/angerman/Projects/iohk/bean-live-r1`) = r28 candidate.
  197 commits live-only, 128 master-only (`git rev-list --count`). Everything from r18 on (E45-E54) is live-only.
- darwin-2 Leios producer runs **r27 `e63494c47`** (ops `c960165`) + notify pipelining depth 64 (ops `7e5a144`).
  r28 `2d43f6401` is staged (ops `53facdf`).
- Mainnet node-1 runs `1f90b9f19` (zw3rk nixops `be628e6`), kept as LOCAL tag `live/node1-1f90b9f19`.
  Its 9 undeployed NDC-B22 backport commits are at local tag `archive/node1-b22-backport` (`652328b17`).
- Other branches: `fold/r28` (`ade946eee`) and `int/w44-r28` (= `2d43f6401`), both in live; `spike/wb-substitution`
  (`22483036b`, worktree `cardano-bean-wb-subst`, 50 uncommitted files, not ours); `relay-lib/e32-inbound-body-seam`
  (`95825a032`, unlanded); `tools/leios-cert-oracle` (`e277a44d5`, unlanded). Worktrees of other sessions:
  `/private/tmp/wt-p1b`, `wt-s1b`, `wt-wave8`.
- Ops repo bean-ops (`/Users/angerman/Projects/bitgongjakso/bean-ops-deploy`): live state on `ops/drop-dead-tunnel-peer`
  (darwin-2, head `53facdf`), `feat/flood-min-tx-share` (flood `71567a2`), `relay/v55-w42-plus-fix` (Fly relays) — none on
  bean-ops master. Unmerged: `relay/e32-eb-carriage-w42` (15), `fix/e28-preview-blockfetch` (7),
  `fix/relay-fork-switch-teardown` (3), `fix/relay-widen-protocols-at-auth` (1). `bean-ops-flood` has an uncommitted
  SINCE filter in `mempool-composition.sh`.
- Standing deploy authority (OWNER 10-29): darwin-2 Leios producer, Fly relays, dashboard. Mainnet and the snapshot
  nodes need a separate owner approval each time.

## Links

- Roadmap (owner list of 2026-11-04 + added steps 0, 1b, 4b, 4c, 5a; owner-decision table at the end):
  `bean-agent-work/claude/plan-2026-11-04-roadmap.md`.
- Live-node issues: `cardano-bean/ISSUES.md` (tracked on master). Close an entry only after a fix and a measurement.
  ISS-1: mainnet restart replay ran 3.7x slower on a repeat restart (OWNER 11-04: lower priority, off step 0).
- Code-review checklist: `cardano-bean/DEFECTS.md` (gitignored; 476 open confirmed: 58 critical, 157 high, 131
  medium, 130 low; M1-M8 one-reader, D1/T8/H1 disputed). Roadmap step 2. Do not copy items here.
- Failing-tests owner review (19 failures, 4 groups):
  `cardano-bean-wb-subst/lode/plan/2026-11-03-failing-tests-owner-review.md`. Roadmap step 3a.
- wb-substitution handoff: `cardano-bean-wb-subst/lode/plan/wb-substitution-handoff.md`. Roadmap step 3b.
- Locli BlockProp emissions (step 3b; implementation checklist, all boxes unchecked, nothing implemented):
  `cardano-bean-wb-subst/lode/plan/2026-11-04-locli-trace-events-todo.md`.
  Spec: `cardano-bean-wb-subst/lode/plan/2026-11-04-locli-trace-events.md`. Second gpt-6-astra pass (2026-11-04) is
  already folded into the boxes. D20 below is the wider trace-parity ambition and does not gate this list.
- History rewrite plan: `cardano-bean/lode/plan/2026-10-29-iohk-iog-naming-and-history-remediation.md` (step 5).
- Cleanup recovery lists (`git branch <name> <sha>`): `bean-agent-work/claude/cleanup-2026-11-03-refs.txt`,
  `bean-agent-work/claude/cleanup-2026-11-04-refs.txt`.
- Evidence, under `bean-agent-work/claude/leios-w43/`: `ebfill/` (EB fill, EbScan.java, blocks-*.csv),
  `certrate/` (certify rate), `forgelat/` (forge latency, txFacts A/B), `veto/` (E53), `reload/` (round runners,
  stage/install logs, `watch.log`), and `../suite/` (= `bean-agent-work/claude/suite/`, full-suite logs per sha).
  Also: `egress/`, `oracle/`, `flood-plutus/`, `flood-mintx/`, `forge-rate/`, `astra/`, `rca-dd/`, `watch/`,
  `rc-2026w44-analysis.md`, `PLAN.md` (w43), `offer-lead-count.md`, `DATA-SOURCES.md`.
- Older evidence: `bean-agent-work/claude/leios-w42/` (STATUS.md, DESIGN-*.md, haskell-ref/), `grok/status.md`
  (GATE-SCANS, PROOF-INTEG, PROOF-HEAD lines), `grok/reports/`, `grok/remedy/manifest.json`.
- Memory notes are under `~/.claude/projects/-Users-angerman-Projects-iohk-cardano-bean/memory/`.

## Now (2026-11-10 ~03:30Z; the owner's laptop goes offline ~06:30Z for a trip)

Old "Now" (11-04) is in `TODO.md.bak-20261110-pre-now`. Owner answers of 11-10:
`claude/defects-wave/decisions/DECISIONS.md` ("Answers"); Fable pre-screens: `decisions/group-*.md`; every agent
outcome and review: `claude/defects-wave/RESULTS.md`.

- **master = 3e999b58f** (not deployed): defects wave (d6447bb9e) + follow-up wave (clientnet, node-a, node-b,
  nits, genesis, ebtimers, leios, ledger, sweep-end profile). Full suite 22,347 / 0 failures. Security batch
  merged too (T2, M2, M3, B5 + Opus-requested B5 forge fix; full suite 22,363 with only the 2 pinned boot-harness
  assertions failing, patched and re-run 89/0). Not done from the follow-up lists: ZD180, w45a
  dynamic capacity, M8 (blocked: indexer refuses Dijkstra), D12/D13/E48 (check security branch).
- **darwin-2 preview + preprod = d6447bb9e** since 01:52Z (ops 006178e + 6e8cc99), opcerts re-issued
  (keys-preview-p984, keys-preprod-p1069), relay-auth re-minted 03:03Z (counter 2, to 2027-03-10). Both at tip,
  20/20 "opcert ok", relay egress UP. Rollback: b2f3930e1 + old key dirs + db clones `.pre-d6447bb9e-20261110T014910Z`.
  VERIFIED 03:29Z: preprod block 5394279 (slot 138597630, forged 03:20:30Z) is ON CHAIN (Koios) — first preprod
  block since the 09-16 wedge; preview block 4842255 (slot 127626618, 03:50:18Z) ON CHAIN too. FIRST CHECK ON RETURN: Koios block counts for all 40 pool slots since 03:04Z.
- **darwin-2 leios = 9f26ea570**, reloaded 02:01Z (sweep ended, ebMaxTxs=2000 kept) and 03:06Z (relay-auth
  counter 2). Next: E45 adaptive-EB shadow read 24-48 h -> standing approval to flip (DECISIONS round 2); deploy the
  ebPhaseTimers build with the flag on and measure the many-tx EB path (perf loop step 2).
- **Mainnet node-1 = 1f90b9f19** MONITOR, made every elected block in epochs 665/666. Next build = staged
  candidate from master after the gates; deploy after the 11-13 15:06Z slot, MONITOR posture (owner, round 1).
- **Deploy gates still owed for a4564aefc:** full-history decode scan (d6447bb9e: preview, preprod AND
  mainnet clean, 0 findings, darwin-5 `~/bean-farm/logs/ndcgate-scans-d6447bb9e852.log`); Byron rescan at
  c110ef2dd clean (mainnet + preprod); magic-164 history scan for the new legacy-shape refusal + F5 structural
  check (no tool for 164 via Mithril — needs the node's own chain or a ChainSync scan); Plutus phase-2 replay
  (ZD27); governance cross-epoch compare; snapshot digests on node-1/darwin-2/preview; producer checkpoint
  resume; >= 3 preview boundaries on the candidate. Watch item: a `--leios` node WITHOUT a mempool override now
  sizes 2.18 MB instead of 24 MiB (Fly relays at their next redeploy).
- **Mithril preprod shadow (release critical path): STARTED 2026-11-10 05:21Z** (OWNER yes; ops 4780c7c, tag
  darwin2-ops-20261110T052117Z): preprod signer = BEAN1 (pool1f888…), preprod aggregator, MSD sign + CSD shadow.
  First read: "registered signer for epoch 325", "shadow MATCH CardanoStakeDistribution {321}", NOT_ELIGIBLE until
  325 (expected). Gate (plan): CSD >= 2 preprod epochs byte-exact. CTx/CDB stay OFF until the preprod backfill
  lands: running on darwin-5 since 05:23Z, `~/bean-farm/mithril-backfill-preprod-d6447bb9e852` (chunks 0..6412,
  log `~/bean-farm/logs/mithril-backfill-preprod.log`, digest list verified via 130-cert chain; --genesis-hash
  d4b8de7a… = official preprod ByronGenesisHash). On return: MithrilStoreVerifyMain on the work dir
  (--network preprod --ctx-certificate <hash>), stop preprod, copy ctx-ranges.{bin,ckpt} + cdb-digests.bin{,.crc}
  into /Users/angerman/db/preprod/mithril/, set ctx/cdb mode=shadow, restart (runbook lode/runbooks/mithril-full-signer.md §3-5).
- **Deferred to after the trip (OWNER 11-10 "start the four missing items later"):** ZD180 (shared pre-built body
  across pools; live forge -> Opus), w45a dynamic mempool capacity (release parity), M8 (blocked: owner to decide
  whether the indexer should fold Dijkstra at all; else close n/a), D12 follow-up C (hand the MONITOR worker the
  tracker's boundary view; also serves ZD8's ENFORCE leg = the C5 precondition).
- **Credential calendar:** opcerts preview/preprod + node-1 ~2027-02-05; relay-auth all three 2027-03-10.
- **Rename (step 5):** after the follow-up wave (owner); prerequisites in `decisions/group-ops-live.md` OPS-13; the
  zw3rk UID was added to key 6A303B6131E529AC on 2026-11-10 (keyserver.ubuntu.com + keys.openpgp.org; GitHub copy
  updated by the OWNER and checked via api.github.com/users/angerman/gpg_keys: zw3rk.com VERIFIED) — done.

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
  `relay-lib/e32-inbound-body-seam` `95825a032` (roadmap decisions 2 and 6). (b) "bean never embeds others' certs"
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

### Mainnet node-1 and deploy gates

- [ask] node-1 next deploy (any redeploy needs separate owner approval; nixops colmena; never near the one elected slot
  per epoch). Put together: (1) `1f90b9f19` lacks X68 (HIGH liveness: bean refuses negative/bignum quorum terms both
  trees accept below decoder v12; t069 `c15a94146`/`48593c743`) and X53 (seed pool VRF; t053 `3854e4681`); 9 B22
  backports sit undeployed at `archive/node1-b22-backport`. (2) node-1 runs BEAN_ENFORCE_VALIDATION=0, so the F4 pinned
  roots and E2 script-plan enforcement stay off there: run enforce on, or pin roots regardless of posture? (3) A build
  with LF1 deployed WITHOUT --leios changes the public producers (mempool capacity falls to the stock value, no eb-txs
  store, no Leios sinks). (4) r28 txFacts default ON reaches mainnet builds. (5) The "full later" gate: a replay "from
  Shelley" through the block-path rules CANNOT run (no tool feeds a pre-Conway block to BlockValidator/LedgerValidator;
  the node boots from a Conway snapshot), so rules gated on majors 2-10 (S4's pre-Alonzo case) cannot refuse history on
  the producer. What can run: decode scans over all history; the block-path rules over a Conway span from a ledger
  snapshot (MonitoredRuleSoakMain or the parity harness; node-1's snapshot epoch 644 to tip ~390k blocks ~13 h at 8
  blocks/s in the 12 GB slot). Not covered by data on hand: the bootstrap span (major 9) for P15, Byron bootstrap
  witnesses on the block path (C2: the soak tool does not enable the check). (6) the mainnet-only commit `cb511794`
  ("the producer asks the mempool for the forge state of the slot it forges") is not on master (roadmap 1b.6).
- [queue] Counts and replays owed before a producer gets the stricter builds (status not recorded since 10-15):
  X54 A/B phase-2 count (pid 38667, 12 GB slot, 644-661; at epoch 654 0 divergences, 0 InvalidReturnValue); X56 and X61
  counts were withdrawn for ONE combined count H1 at the integration head (worktree bean-blockpath-head = 3a646c135 +
  count-tool commits 4c352857e 93d217200 (cherry-picks of cb68a25ff 45abd950d), branch proof/blockpath-count-head,
  cp-h1 frozen = 93d217200, `run.sh h1 H1` pid 40886, waits for X54's slot). Read when H1.meta gets rc=:
  `python3 $B/read.py $B/H1.json --epochs` vs L1.json; classify every finding by rule (ByteString overflow / Integer out of
  bounds / writeBits / FieldNotSupported / Extraneous / NoCostModel / slice / shift / value constant /
  InvalidReturnValue). Covers X56 X61 X59/X58 (41 mainnet scripts with sliceByteString + >64-bit literal) X66 (40,292
  candidate txs) X60. Find the run dir `$B` (no H1/X54 result found in `grok/status.md` or `grok/data`). Withdrawn then: the X56 wait (pids
  90928/90950 killed, note in X56.meta) and the X61 queue (queue-x61.sh pid 38575, touched X61.stop).
  Also owed: X19 phase-2 history replay; gate X21 (a full mainnet import run; how to feed it was an open owner question).
  (T5 X22 X36 S7 P34 T3 T4 accounting replay: DONE, PROOF-HEAD.)
- [queue] Leios deploy gates named in October; darwin-2 has run builds with them since 10-27 at the latest, so check
  whether they ran: P8/X49 replay the stored magic-164 chain through the block-path hierarchy judge (deferred shapes
  refuse under ENFORCE); E2/X50 count magic-164 or set `-Dcardano.bean.script-plan.enforce=false` in the Leios unit; b090
  containment: (1) replay magic-164 through the Dijkstra judge (31 valid dataset samples were refused by bean's Dijkstra
  decoder: fee or invalid_before >= 2^63, credential-keyed account_balance_intervals under W36, top-level keys 24/27
  under W35), (2) no producer ever logged an 'RB tx (body bean cannot decode)' drop.
- [queue] T8 evidence gap that let the 10-13 drift through: no gate compares the ledger state of a build with the old
  build or with the chain over SEVERAL epoch boundaries. Add one (reward balances and stake distribution against chain
  truth after >= 3 boundaries) to the deploy gates. [step 2.6]; memory `deploy-gate-must-compare-ledger-state-across-epochs`.
- [queue] T9 replay on node-1 slowed from 190 to 11 blocks/s (10-13): the mempool admits relayed transactions during the
  replay and every replayed block revalidates all of them (85-90 ms per block at 114 held). Related: ISS-1 (repeat
  restart 3.7x slower, main thread CPU-bound).
- [queue] T10 `cardano-cli query treasury` makes bean close the connection; no log line prints the pots per epoch.
- [queue] T4 node-1 heap: the old live build peaked at 24,171 MiB of 24 GB with exit-on-OOM armed; measure the current
  build there (ISS-1 run 2: heap_used 8.9-9.2 GiB of 10.9 GiB committed).
- [queue] T5 `make check-bean-pool-shutdown` in zw3rk nixops fails in pure mode (unlocked input 'hive', reads an absolute
  path); passes with `--impure` / `colmena eval --impure tests/bean-pool-shutdown.nix`. Fix the target.
- [queue] T6 whole-grammar audit of the block-path and header-path decoders against the RELAYS' release (not only the
  newer pin): `TxPartGrammar`, `PlutusDataGrammar`, `PParamUpdateGrammar`, `PraosHeaderCodec`. (CBOR dataset
  conformance is done at fd9340a31 per memory; this audit against the relay release is not recorded.)
- [queue] T7 tip reporting provider for node-1 (off since 10-13; owner set `pooltool = false`).
- [queue] ZFS snapshot `tank/bean-db@pre-6841f04d5-20261013T020022Z` on node-1 was "KEPT until the next deploy"; the next
  deploy (1f90b9f19) happened. Owner's host: ask before removing.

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

### Tooling, flood and ops

- [queue] E39 follow-up: bean-ops WeaveRunner has the same connectionsPerWallet bug as the shawl flood had (unused live).
- [queue] Reload tooling: `run-7562.sh` used `date -v` (BSD only; the PATH date is GNU) -> empty egress windows. Use
  portable date math in new runners.
- [queue] [step 4b] bean-ops-flood: commit the uncommitted SINCE filter in `mempool-composition.sh`.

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

## Decisions log (newest first)

- OWNER 2026-11-09: order of the next work. (1) merge fix/triage-24 (Gate B count-vs-enforce decision pending),
  (2) full-history SCRIPT_WELL_FORMED rescan, (3) rc-2026w45 adaptations (on go), (4) roadmap step 2 DEFECTS.md,
  (5) steps 4b/4c ops consolidation + doc sweep, (6) step 5 naming/history remediation (after the plutus-uplc pin
  merges), THEN the release checklist: history truncation (constant space), Mithril client+server, mainnet
  from-genesis turbo sync. Watch the darwin-2 Leios disk meanwhile (certified closures grow a few GB/day; the watch
  alerts under 15 GiB free); truncation moves earlier only if that runway gets short.

Owner decisions unless marked (Claude). Times as recorded.

- 2026-11-04 OWNER roadmap (`plan-2026-11-04-roadmap.md`, memory `history-rewrite-decisions-2026-11-04`): step 5 purges the
  PoolTool key, RE-SIGNS commits+tags (owner adds the zw3rk UID to key 6A303B6131E529AC first), FORCE-PUSHES and replaces
  origin tags; identity flips AFTER the rewrite; live-node builds kept as LOCAL tags (node-1 `live/node1-1f90b9f19`;
  darwin-2 live line after 1b); step 0 is ours; ISS-1 lower priority, off step 0; step 4c docs sweep added.
- 2026-11-04 OWNER: KEEP the EB composition tuning flags in code (ebComposition, ebSelection, ebTxCountRange,
  ebClosureBytesRange, ebJointTxBytes, ebMaxTxs/ebMaxClosureBytes, ebCompositionSeed) with sensible defaults (verified =
  upstream: unset = fifo mempool order, no count/byte cap beyond protocol maxEndorserBlockTxsSize/ReferencesSize; joint
  per-tx bounds 220-16384). When the sweep ends, drop ALL FIVE supervisor lines incl. ebMaxTxs=2000 and the profile lines.
- 2026-11-04 OWNER "yes, and cleanup everything folded": fold/r28 (txFacts default ON, E53 positive fork evidence,
  AdoptionPhaseTimersTest fixture repair); pipelining A/B at depth 64; fold the cleanup.
- 2026-11-03 ~22:40Z OWNER: (a) txFacts A/B NOW; (b) certifying-variant prebuild on a SECOND thread + ADAPTIVE lead.
- 2026-11-03 ~05:25Z OWNER: flood MIN_TX_SHARE=0.5 (burn est ~4 ADA/s, ~60 h; withdraw the 297k rewards when runway <
  1 day); mempool txcount 10000 -> 20000 and measure (forge phase timers + reval) before going higher. Keep
  mempool.ingest.cap >= txcount (MempoolBoot warns; 2026-08-29 all-local wedge).
- 2026-11-03 ~05:08Z OWNER: "Deploy the certify+announce fix once the nits are fixed".
- 2026-11-03 OWNER sweep: KEEP the sweep and sample the whole protocol space (<=2 MB closure, <=~8.5k refs). Joint mode
  overrides ebMaxTxs=2000 per EB by owner choice.
- 2026-11-03 OWNER (E49 step 1): yes, read-only EB-fill measurement. Steps 2-3 (more injection points: darwin-5 + Fly
  relays; direct dials to registered pool relays) load other operators' machines = scope change; only with approval.
- 2026-11-03 OWNER: CLEANUP of worktrees and branches.
- 2026-11-02 ~08:40Z OWNER (E47): keep `-Dcardano.bean.fromgenesis.rbPlutus` OFF; gather evidence with "Flood mix +
  Haskell oracle"; oracle path = relay via the laptop for now (ssh -L <local sock>:~/leios-ref/node.socket darwin-5 +
  ssh -R <darwin-2 sock>:<local sock> darwin-2; flags `-Dcardano.bean.phase2.oracle.socket=<darwin-2 sock>`
  `-Dcardano.bean.phase2.oracle.magic=164`; oracle submissions are REAL); egress: drop budgetMbps=off after 1 day of
  meter (~11-03 05:45Z) -> upstream default 250 Mb/s.
- 2026-11-02 OWNER "Upstream default, meter first" (egress W3): code default ON like upstream; deploys pass
  `-Dcardano.bean.egress.budgetMbps=off` with `-Dcardano.bean.egress.meter=true` until >= 1 day of meter data + the
  express-debt clamp; mainnet keeps off in its nixops config until measured there.
- 2026-11-02 OWNER "Count, then flip" ratify.enact on snapshot nodes (full enactment shadow vs chain truth, clean_epochs
  >= 3 before flipping the default).
- 2026-11-02 OWNER "Align to tip+1": the mempool judges validity at tip+1 like upstream (Common.hs tickLedgerState
  succ), never the wall clock. MAINNET deploy of this is separate (nixops, away from the elected slot).
- 2026-11-02 OWNER (rc-2026w44): "Make sure we adapt to all of them. Especially following protocol parameters; and
  around the egress scheduler. We might still retain overrides, but should default to protocol parameters!"
- 2026-11-02 OWNER E44: "Fix the gap generally". E42 Fix 2: "Implement + deploy".
- 2026-11-02 (Claude) W6 H1: guard RB Plutus behind `-Dcardano.bean.fromgenesis.rbPlutus` default off + phase-2 shadow
  count (count-first rule); owner confirmed at 08:40Z. (Claude) E46 L1: contain-and-disable except VirtualMachineError.
  (Claude) W4 auto+config+no caps -> SHADOW: owner to confirm (open ask).
- 2026-11-01 OWNER E40: deploy after review.
- 2026-10-29 OWNER: standing deploy authority (darwin-2, Fly relays, dashboard). E35 adaptive EB sizing (owner idea).
- 2026-10-28 OWNER G95: forge every leader slot, 95%+ on the live leios node. OWNER E22: drop 65.108.201.x, Fly
  carries everything (owner deleted the A record in Cloudflare). OWNER E23: all of the forge optimisations. OWNER OK for
  the E25 relay redeploy (done 23:44Z).
- 2026-10-26 OWNER Q/A (W43): Q1 accept w43 as an alias of W42 (boot banner says so); Q3 mirror upstream's fixed 3 s + 4 s
  vote window and log when keys 41/42 say otherwise (superseded 11-02 by the governed window, W1); Q4 key 45 above the wire
  limit: keep the last valid limits and alarm (ask IOG which release raises it); Q5 count how often 3600 holds back an
  offer, then set `--leios-min-offer-lead 1200` at the next reload (done). Q2 (supervisor): keep the darwin-5 reference on w42.
- 2026-10-26 (supervisor, standing "accept what upstream accepts" rule) W43 EB_TOO_BIG: the header check uses the
  enacted key 45; forge/fetch/vote keep the limited value; count the gap.
- 2026-10-26 OWNER Q/A (params): (1) darwin-2: load nothing now; check whether any magic-164 proposal touches keys 49-56
  (live dac4f5f12 lacks PLT5-1), hotfix build only if one does (checked 05:10Z: none; log history genesis..epoch 32; only
  enactment epoch 24 keys 45/46; watch pid 70070 `claude/leios-w42/proposals-check/watch.sh`). (2) next batch: B1 shadow
  (design note first). (3) B2: serve B1 with the followed keys as enacted and deferred keys at genesis values, logging a
  count when an enactment makes one stale; later: followed = 34, 35, 40-48, the major, sigma's 5, 6, 8-11, 29, 38, AND
  49-56; before B2 build the rc-2026w41 Haskell node as reference (done as w42 on darwin-5). B4: count-only next, design
  note first.
- 2026-10-25 OWNER Q/A: pick A1-A2, D1, then C1-C3. C1: phase 1 then phase 2; refusal count-first (default-off
  property); sidecar ledger-checkpoint.params v1; TRUST resume without sidecar refused (fresh fold). Owner goals: a clear
  error message; start from genesis with the proper initial parameters from the config; reload them properly from a
  snapshot and across restarts; follow newly enacted parameter changes.
- 2026-10-17 (standing ruling, no question) J4: d93c6546 eraMaxLanguage = PlutusV3, w41 = PlutusV4 -> keep the deferral,
  do it in w41 batch 7c. T15 = implement sub-level certificates following d93c6546; X38 part 1 mirror upstream (record
  ppKeyDeposit), part 2 no change (10-14 17:30). Type-4 reference scripts at W36 follow d93c6546 (X50).
- 2026-10-15 ~10:00 KST OWNER Q/A: J4 W41 mempool "Build the seam now" (Dijkstra admission seam, multi-level held tx,
  then N2C errors 16-24 following 505fa722; note the relays number tag 17 differently). X67 "Model it as consensus does"
  (research the HFC horizon at both revisions, pass it into the context builders, upstream error; count before a producer).
- 2026-10-15 ~09:25 KST OWNER Q/A: node-1 DEPLOY GO for 1f90b9f19 (deploy/node1-minimal) "right after the slot" (10-16
  19:42:25 UTC; start about 19:50 UTC), boot path "present store, refold", UNATTENDED allowed ("run it and report"; no
  second deploy without the owner).
- 2026-10-14 19:40 KST: unknown dijkstra-genesis keys: "Warn, keep running" (ignore like Haskell, one boot warning naming
  the key) -> LF4b.
- 2026-10-14 16:10 KST: A14 "Complete: side-effect-free query". A21 "Carry unsigned 64-bit". P37 "Reuse the import fold's
  coin map". T19 "Pass the setting through".
- 2026-10-14 13:05 KST (import residue, `reports/import-residue-design.md`): Mithril certificate chain is the import
  authority: "Yes, on by default" (mismatching chunk refused; fold rules stay). Uncertified blocks: "Stop at the certified
  tip" (node follow takes the rest; magic-164 imports nothing). Peer tool: "Per chunk, before storing" -> b162.
- 2026-10-14 12:30 KST: C5, F4, F5 "Count first, then flip" (as E2). X20 forward-extension judge (Leios): "Thread the
  closures" (no hold of the live fold). T5 "Frozen set, refold" (accounting checkpoint format bump). P34 "Mirror the
  node" (a tick that skips an epoch changes nothing).
- 2026-10-14 11:10 KST (Leios flag): SCOPE "Dijkstra era and Leios together": boolean --leios / BEAN_LEIOS=1, default
  off; off = Conway node, ceiling 11, Leios wire NONE, Dijkstra data refused at intake; refused on public magics. MEMPOOL
  without the flag: "Make it configurable. Default to the same the stock cardano-node does." W41: "Start w41 now".
- 2026-10-14 10:10 KST: LEIOS "We should have the leios prototype behind a flag for now --leios or something. And run
  the leios testnet node with that flag. But it should be in the same build. Also check the latest leios prototype,
  there might have been new releases!" (decides P7, E17, Q6 and every Dijkstra-only rule). X22 accounting projection
  "Stand-alone, shared tally" (same tally code as the node, inputs frozen one boundary back, enacts at E+2). C7 import
  store: "Rule on, also close the residue, and note down the performance degradation and memory useage for a later
  investigation to improve/optimise through other safe/proper means." E2: "Count first, then flip" (counting run over
  the Conway span; flip only on zero disagreements).
- 2026-10-14 07:10 KST OWNER: "continue!" after the weekly usage limit.
- 2026-10-13 19:15 KST: T6 "Full rule" (genesis-key membership and the delegate signature in the pre-Conway fold).
  P5/T7/P28 "Take the node's decisions" (the accounting projection stops ratifying by itself). b003 review points "Both":
  refuse an untracked format-4 governance checkpoint; start DRep activity at the Conway translation on a from-genesis
  fold (X10). P10 "Hold the switch" (the branch judge folds endorser-block contents when held, else fetches and waits).
- 2026-10-13 18:20 KST: DEPLOY CUT "Minimal now, full later" (minimal branch = 6841f04d5 + ratification fix + bignum fix
  + mempool re-check after the 10-16 19:42 UTC slot; the integration head one epoch later after scans and a from-Shelley
  replay; ASK before each deploy). CONTAINMENT "Refuse on any decode error" (full parity with the Haskell node; decides N1,
  N3, P2). PIN VS RELAYS "Accept what either accepts" (E4: read extraConfig.initialFunds; L2 closed). C7 IMPORT STORE
  "Complete the fold" (seed the genesis UTxO, keep addresses, persist, enforce the three rules).
- 2026-10-13 OWNER Q/A: KEEP the 6841f04d5 build through the slot of 10-14 06:04:37 UTC; FIX DEPLOY AFTER THE SLOT OF 10-16
  19:42 UTC, carrying the bignum fix and, if ready, the mempool re-check; ASK AGAIN BEFORE IT RUNS. Copy of node-1's
  Mithril snapshot (slot 192842902) allowed, read-only (to `data/node1-snapshot-s192842902/`).
- 2026-10-13 OWNER (Q/A): judge fixes "both"; heap: compact on-heap plus an off-heap strategy, usable side by side.
  Deploy 6841f04d5 as proposed; schedule read over ssh allowed. node-1 settings: VRF-key binding `monitor`; multi-peer
  ledger gate MONITOR (default); `--metrics-bind 0.0.0.0`; tip reporting off (`pooltool = false`). DEFECTS.md: triage
  first (R3); DEFECTS.md is mine to fix (231 confirmed open, 3 disputed, 6 dropped before a reader, U1; may grow).
  Remediation plan (`grok/plans/2026-10-13-remediation-workflow.md`): build hosts aarch64-darwin-1/3/4/5.lan allowed;
  muse as reader and implementer; 4 writers at a time on this laptop; tick fixed items in DEFECTS.md with the commit id.
- 2026-10-13 OWNER DIRECTIVE: queue in the todo tool (fallback this file); decisions through the Q/A tool.
- 2026-10-01 OWNER WS76 F2: ratify.enact keys 0-39 deferred (soak first).
- Parked by the owner (undated): upstream report of the dataset's header-type error: "Not now". Publication
  (cherry-pick onto the fresh root, secrets check, ask before each push): only on request — superseded for step 5 by the
  11-04 force-push decision; nothing is pushed until then.

## Closed

### Closed in the 2026-11-04 triage

Refs: `L` = on live/round17 (ancestor, or a rebased copy with the same subject), `M` = on master.

- R2b node-1 on 6841f04d5 (10-13 02:01:17 UTC, tag `deploy/node-1/20261013T020117Z`, health watch
  `grok/node1-health-watch.sh` -> `logs/node1-health.log`): superseded. node-1 runs 1f90b9f19 since the 10-16/17 window
  (owner GO 10-15). Drift cause (reports/rca-reward-drift-A.md): recurring RATIFY treated no DRep as expired
  (GovernanceBoot.java:1499, ad1616ed3): enacted 2 of 6 actions at the 645 boundary, missed the NewCommittee at 654; the
  payout entering 649 was 1.4e-5 short for everyone; committee stale since 654; treasury too high. The old build was not
  exact either. Parameters equal the network's.
- R7 ratification parity: done. b003 (P27 E11 T17) merged; real-data proof passed three times. Gate: a fold from the
  slot-192842902 snapshot across 644-654 enacting 1, 6, 5, 1, 0, 0, 1, 0, 0, 0, 1 like the chain. PROOF-INTEG on
  7f187215e: 1,467,828 of 1,467,828 balances equal (node-1 snapshot, epochs 644-655, compared with chain truth at slot
  197877024). PROOF-HEAD on a4bff6753 (+ dumps = 136118ab0957): enactments equal,
  pots/mark 0 diff, 1,467,828/1,467,828 rewards, DRep tally exact (`reports/proof-integration-head.md`). Closed the owed
  accounting replay for T5 X22 X36 S7 P34 T3 T4. X51 pool-param rows: artefacts.
- R5 remediation wave 1 (`grok/plans/2026-10-13-remediation-workflow.md`, `grok/remedy/manifest.json`): 238 of 240
  confirmed items ticked by t073 (10-16 23:30Z); C5 F5 stay open (above). Superseded by roadmap step 2: DEFECTS.md now
  has 476 open confirmed items after nine passes.
- N0 remediation workflow: done (manifest 240 items: 231 confirmed, 3 disputed, 6 never verified; reader workspace
  `bean-remedy-ws/`; farm on darwin-1/3/4/5 `grok/farm/`; calibration at 63ac62738 = 12,278 tests, 0 failures, 5 min each).
- R1, R3, R4: done 10-13 (R1 real-span pair f1 on 63ac62738 PARITY OK, 143 items, conventional 35.6 min, stage 44.7 min,
  `reports/profile-judge-heap-f1.md`; R3 DEFECTS triage: 0 of 79 block, 7 unreachable on node-1 (T12, N4, A10, N30, P9,
  N34, Q9), `reports/defects-triage-{A,B,C,D}.md`; R4 trace parity research 282c30b62: 217 statements, 200 confirmed by
  two verifiers, 17 settled from source).
- D27, D25, D24, D23: decided 10-13 (see Decisions log). D16 containment posture flip = D27; merged b090 `1b361080e`
  (L, M). D26 P10 + L2: decided (P10 "Hold the switch", b095; L2 by "accept what either accepts"). D22 T6: decided "Full
  rule", b105 merged in t020. D21 C5 F5 P8 F4 C25: decided 10-14 12:30; P8 merged t039 69fb8a979; F4 flipped t046b
  e49a7dc16 (L, M); C25 t024 9bb271d81; C5/F5 counts stay open.
- Q6-adjacent A14 and the agents of 10-14 (import residue design -> b162 merged t028 13719c5ec; Leios flag research
  `reports/leios-flag-research.md` -> LF1-LF4 merged, LF3 closed earlier: P7 35bce8137, E17 656191586, Q6 1c4feb360; X23
  probe `reports/x23-dijkstra-shapes-in-conway.md`; block-path count `reports/blockpath-count-run.md`; w41 delta
  `reports/leios-w41-delta.md`): done.
- W41 step 9 (enable) and "may W41 arm before Plutus V4 (J4)": obsolete. W35/W41 retired 10-17; generation is
  auto-detected (16-key W36 / 24-key W42); the network runs w42/w43/w44.
- T11 Mithril signature at the epoch 662 boundary (2026-10-16 21:44 UTC) "will likely be rejected": obsolete (the
  boundary passed; outcome not recorded).
- L1 the two governance proposal rules (`InvalidGuardrailsScriptHash`, `MalformedProposal`): present in
  LedgerValidator/GovStateChecks on L and M (MalformedProposal from b035d004b, 10-14; DEFECTS L1 ticked t050 c4041ecdc).
  Re-verify against upstream in step 2.
- A1, A2 (a2358d8a3, 10-25; L, M): enact message names the array and the followers, once per key per boundary (epoch 24
  had logged 12 lines for 2 keys, 6 passes); the metric `bean_enact_skipped_update_keys_total` (merged 65c62796a) counts
  distinct (epoch, key) and its HELP is reworded. D1 (a2358d8a3; tests + BitSet 417b76625): master already mapped 49-56 under W42 (PLT5-1,
  5f69051de, 10-23); the live dac4f5f12 did not until a reload.
- B1 (e95305dca, 10-26; L, M; 9a4bd89c4, 15055cf23, 5a1f9d9d7; Fable approve x2; 468 tests): one from-genesis parameter
  state, the full W42 array (54 entries). Boot line GENESIS-PARAMS: built=1 width=54 ... ratify=4+23absent mempool=14
  n2c=9+23absent leios=0 ref_script_caps=0; default on (`-Dcardano.bean.genesisparams.shadow=false` switches it off).
  Finding: the from-genesis mempool held 14 zero/unset entries (min-UTxO, prices, ref-script fee, ExUnits caps,
  collateral, maxValSize) -> fixed by E45 W6. Haskell match 96a10c699, 375c8c47f, 8a32b6127: 54/54 byte-identical at epoch
  33 (cost models in upstream's length-threshold form, Encoder.hs lengthThreshold 23 at 9df9f98c). Design
  `claude/leios-w42/DESIGN-genesis-params.md`; live genesis iohk-nix d68984be.
- B4 count-only (cbf4a2672, 10-26; L, M; c83fb271c, a57ed912c, 11ee63872, ba13e09db; 809 tests): async shadow at
  Mempool's two validate sites (`claude/leios-w42/DESIGN-mempool-count.md`). Flip open above.
- C1 (phase 1 b5e3201b9: b50c036be, f092645cd, 824b932a6; phase 2 da55f9d5a: ba734bbd5, e9ea0765f, 5f99c44c5; L, M; 237
  tests). Design `claude/leios-w42/DESIGN-param-restore.md`. Phase 1: PARAM-RESTORE table line, authority gauge, logged
  candidate throws, producer refusal on genesis fallback (count first). Phase 2: ledger-checkpoint.params sidecar +
  snapshot-array seeding + discardAfter. Correction 10-25: the live from-genesis node arms no ledger checkpoint; every boot
  refolds the chain with both schedules wired (LedgerStage ~696-735; live restarts replayed 16300-21514 blocks in 23-36 s),
  so a restart re-crosses epoch 24; not blocking a darwin-2 reload; the gap is real for snapshot boots and TRUST resume.
- W43 (0c56c96d1, L, M; f1d72ad6d..0c56c96d1; 2256 tests, only E5 failing): rc-2026w43 = ouroboros-leios 07e857b1,
  consensus-only (840e789b -> 7ff142d5); no code change needed to boot/follow/forge/vote. Live on darwin-2 10-27 01:56Z.
  Batch worktree bean-w43-followups (f1d72ad6d..41e811a17). Plan work items (`PLAN.md`): W43-OPS-1, W43-0 naming, W43-1 sweep F3-F8 through B1/B4/schedules (main), W43-2. W43-OPS-1
  counted (`offer-lead-count.md`: bean's gate = upstream's, offer iff ebSlot >= immutableTip + lead,
  LeiosOfferDiscipline.mayOffer vs LeiosDemoLogic.hs:2326-2358 at 7ff142d5; immutable lag 2116-3345 slots over
  10-25T02:59Z..10-26T08:57Z, median 2659; 3600 would hold back every offer, 19 forged / 3452 received EBs; 1200 none; no
  loss then: 3003 had no inbound peers, the 4003 backhaul was votes-only). Fable request-changes: (1) HIGH a snapshot/TRUST
  base above the ceiling clamped to the GENESIS limits (restart shrinks 308000 to 40000); (2) rejection counter counted
  later unrelated enactments; (3) EB_TOO_BIG header verdict (supervisor decision under "accept what upstream accepts":
  header check uses the enacted key 45, forge/fetch/vote keep the limited value, count the gap). Round 1 f67673783 (header
  parity confirmed at PolyPraos.hs:700-711), round 2 0c56c96d1 (sidecar payload v2 carrying the fold base: baseEpoch, raw
  and kept 45/46; v1 refused by validate predicate 5).
  Confirmed 10-27 02:03:42Z: 6 announcements, 5 EBs received, 100 votes cast, 476 received.
- E4 HANDOVER.md (leios-w42) listed grok's dead watch pids 279/288 (live ones then 49869/49950): obsolete (grok watches
  die with the grok session; memory `grok-watches-die-with-grok-session`).
- E7 flaky equal-height abandon tests = E41: fixed `b86f27206` (L as `280aeac31`; not on M). Root cause: Map.of iteration
  order with two exactly tied peers (since 628a48a42).
- E10 forge packer overshot maxBlockBodySize (slot 825175 13:12:55Z on 10-27: mempool=10000 packed=353 body=90104B
  ebOverflow=9647, EB b2d981efd6c0 announced with 7792 refs 284715 B, then 91159 > 90112; ~3 B per tx of uncounted CBOR
  headers): fixed `ce1ffc8f5`
  (L; M as 8966c2b15), live 2440e5ede.
- E11 forge skipped 'plain RB would end the open EB' (817aafd66 rule; 12:55-13:33Z on 10-27 14 of 16 leader slots, 1
  empty body, 1 E10 refusal; before the flood 01:56-12:55Z 126 skipped, 63 forged): `4edb80c7d` (L; M as 4c5c1c37d):
  decline is opt-in, default forges like upstream; live 2440e5ede.
- E12 flood loop false 'duplicate wrappers' reap (187 reaps in flood-forever.log): fixed in bean-ops `59428af` (pids_matching
  ignores children; loop scripts tracked in `ops/darwin-2/flood/`); on `feat/flood-min-tx-share` and
  `flood/tooling-pad-bytes`, not on bean-ops master (step 4b).
- E17 forge body latency: superseded by E54 and txFacts. Facts: fresh build total 202-259 ms (refScriptBudget 92-118,
  ebRefScriptCap 84-102, retainForgeable 12-18, EB reservation 27-42); base-UTxO lookups ~87% of the walks (each input
  resolved 4x). f76612593 (L; M as 9288eedd4; slot 889564): RB walk 10291 lookups / 70.9 ms (was 20022 / 101), EB walk 1073 / 11.8 ms
  (was 19633 / 84), fresh body 144 ms; the predicted ~-50 ms was WRONG (~-30 ms: removed lookups were cache-warm repeats, 5
  -> 7 us). Lookup split on 505cea4b1 (slot 882627): RB walk 10000 txs / 20022 base lookups / 101.2 of 118.2 ms; EB walk
  10000 / 19633 / 84.4 of 93.9 ms (~5 us per lookup). Then-next step was a per-build parent-lookup cache incl. misses (1069
  chained-tx misses, ~11 us each); on a pre-build hit the slot cost was EB reservation ~50 ms + append ~18 ms. Append split
  2fbbf4d2d (L; M as 1e29a745a); the 6 of 114 slow appends (355-892 ms, empty bodies) were E21. Pre-build first hit at
  882627 (block left +64 ms, was 240-290).
- E19 forge latency safeguards `6e8460ad1` (M; L as 4cfb80da1): work-count budgets, profile contract (`make
  producer-profile-check SUPERVISOR=...`), ForgeFastPaths boot line, LoopClock tests, `make forge-bench`, `make forge-slo`.
  Low follow-ups open above.
- E21 empty-body forge waited for the follower's adoption apply (slot 901230 10:20:30Z append=149.5 ms = monitor, ended the
  same ms the follower logged "adopted run ... slot 901228"; ReorgCoordinator.reorgReportingGuarded ~:187 held
  synchronized(chainDb) across the guard re-check and the whole sink fan-out; all 7 slow appends since 23:48Z were
  empty-body forges right after an adoption): fixed `a750c1cc7` (L; M as eb0184c7a) "a forge append no longer waits
  for a follower's sink fan-out" + review follow-ups `4fa461538` (L; M as 54ecf6c32). Branch fix/e21-adoption-lock
  (67f468018) deleted 11-03.
- E22 relay DNS: done 10-28 12:45Z (x/y.zw3rkpool.com -> Fly only; socat units bean-wg-fwd-3001/3002 on x86_64-linux-1
  stopped; they pointed at a dead WireGuard peer). bean-ops d2df5a9 dropped the dead 127.0.0.1:31003 peer. Fly bean-relays:
  sin, fra, iad started (nrt, gru stopped, sjc gone), meshed; producer links to fra:4003; ~50 downstream :3003
  connections. Old A record 65.108.201.x refused 3000-3003 (NixOS firewall admits 22/80/443/8282).
- E23 round 1 + items 1 and 4a landed: fix/e21-adoption-lock (above), perf/item2-prebuild-eb `5bd679156` (L as 3733a528a,
  M as 7c48b8d2c; flag `cardano.bean.forge.prebuildEb` default off), perf/e20-eb-commit-timers `47296d494` (L as
  3fcf1c8b5, M as 38047df1f), perf/item1-tx-forge-facts `c34c709cd` (L as 34ca945fa, M as 9524378ce), perf/item4a-rearm-
  prebuild `2ebe5474b` (L as 5071ac3ac, M as 3bc334b5d). Items 3/4b open above.
- E25 relay fork-switch teardown (every teardown storm coincided with a same-height fork switch at the relay:
  12:52:39-46, 13:09:40, 13:41:44-45 on 10-28): fixed as bean-ops `relay/v55-w42-plus-fix` da1c355 (7857922 = v55
  byte-for-byte), image registry.fly.io/bean-relays:relayfix-v55-da1c355; sin 22:47Z, iad 23:07Z, fra ~23:43Z on 10-28;
  rollback image deployment-01M5KGWB6M9QJMQDJZZR0RHMX2. Review branch fix/relay-fork-switch-teardown (7c66c52) unmerged
  (step 4b). The leak item stays open above.
- E26 forge pre-sign re-check did not re-resolve REFERENCE inputs: fixed (0535d7b57; follow-ups e29de0569 on L = d1ba172af
  on M); live darwin-2 10-29 02:49Z.
- E27 #204 veto when the mempool reconcile lags a parent adopted <1 s before the slot (7 of 20 misses 14:28-22:38Z):
  reconcile wait 600 ms, profile 09ef03dd2 (L), code 55f385dd6 (M; L as 46dce388e); live 10-29 00:20Z.
- E28 relay preview block-fetch callback rejections (15,289 put failures / 30 min -> 0): bean-ops 0c65a4c live on all 3
  relays 10-29 01:30-01:54Z. Branch fix/e28-preview-blockfetch (7) unmerged (step 4b).
- E29 relay Leios vote counters frozen on fra/iad: fixed (4b9803538 on M; L as f0e41a3a8); live darwin-2 10-29 02:49Z.
- E32 core: 0 of 448 own EBs certified (10-27 20:31Z..10-29); darwin-5 fetched 0/134 of our EB bodies (95% of others');
  only our 20 pools (~9.6% stake) voted, tau=0.75; EB txs (~8.5k) never confirmed, only the RB body (~400 txs). Fixes: producer
  serveFull=true (45aefafa6, live 10-29 08:13Z), relay bean-ops 8353299 / cut 95825a032974 on fra (armed) + sin; offer
  latency (perf/eb-closure-offer-latency b8b676fdf; L as 5051754fd, M as 132e79985); then E50/E51. Rest open above.
- E33 forge append waited 8157 ms on the Leios demo-store monitor (slot 963187): fixed b378755c1 (M; L as 39823834b) +
  follow-ups 0108647d7 (M; L as 058927228).
- E39 bean-wallet `pool query-registration --all` 'N2C handshake failed' on 35750c9a6 (10-30; the dashboard kept its
  cached 151-pool registry): not a handshake change; the shawl flood opened max(1, 64/wallets) sessions per wallet = 140
  sessions against the node's N2C cap of 64 (NodeToClientServer.MAX_CONNECTIONS), so ~76 flood wallets and every other
  local client were refused (~3.4/s). Fixed bean-ops-flood flood/n2c-session-pool 74efeed + a965e5e (shared pool capped
  at 56, 8 kept for tools; Opus APPROVE after F1-F3), ff'd onto flood/tooling-pad-bytes, live 10-31 01:21Z (jar d85f64ea;
  rollback *.bak-20261031b-pre-pool and leios-diffuse.sh.bak-20261031-pre-pool, then restart the generator).
- E40 forge misses 10-30 00:29Z..10-31 01:46Z (452 led, 428 made = 94.7%; 16 same-slot losses, 3 near-slot races, 5
  near-slot races were 46025 vs a block 1 slot earlier, 46351 vs one 2 slots later, 47446 vs one 5 s earlier; 5
  forgeable-gate skips after the 600 ms wait, "last reconciled at null", despite emptyOnUnreconciled=true). Confirmed
  hypothesis: the multipeer adopted-run path opened the REORG bracket even for a forward-only run, so reorgInFlight
  blocked the empty-body fallback. Fixed `1a6f29da9` + `fc711748d` (L only; Opus APPROVE; F1 producer thread waits on the
  adoption lock after an empty forge, no regression; F2 javadoc), live 11-01 05:55Z as 1d8247e66 (OWNER: deploy after
  review). The next finding (a no-op rollbackTo still ran reAdmitDrainedAbove + a full revalidate, MempoolPruneBlockSink
  ~L750) became E42.
- E41 = E7, above. E42 adoption bracket (round17 n=276: p50 953 ms, p90 1.14 s, p99 5.2 s, max 28.7 s; slot 1235998
  lost to a real depth-19 reorg): Fix 1 `c6f88678d` (reAdmit p50 475 -> 1.2 ms; bracket p50 1025 -> 620), Fix 2
  `a5831044d` (p50 620 -> 276 ms, p90 732 -> 402; the 3 non-forward real reorgs still revalidate, p50 551; kill switch),
  N1/N3 tests `480de1c9b` (all L only; N3b found E44). Rest open above.
- E43 interrupt closed the EB tx store channel (two node-wide FATALs 11-01 07:06Z, 09:31Z, exit 70, ~3 min down each;
  slot 1244039 JAVA6 09:33:59Z lost): a losing closure-fetch race attempt was interrupted in EbTxStore.append ->
  FileChannel.write -> ClosedByInterruptException closed the shared channel -> StorageException -> fatal. Fixed
  `2843a6173` (L as `1655e556d`: channel I/O on store-owned threads) + WS78 handler `e04042bb3` (L only); 0 FATAL since.
  Audit open above.
- E44 mempool kept wall-clock-expired txs: `f6560d19c` + `6d7dd2476` (L only), live 11-02 02:35:22Z; boot said "wall clock
  not wired: inert" on the from-genesis leios node; then tip+1 made it inert everywhere. Rest open above.
- E45 rc-2026w44 adaptation (published 11-01 21:39Z, ouroboros-leios 12998e99; `rc-2026w44-analysis.md`; rc-2026w43 tag
  re-cut to 63d75a54): all workstreams on L only, live from r18/r19. W1 governed vote window `ce41a269b` + `fedd146fe`;
  W2 closure-pull timers + links `7223c1397` -> `b39ed11f2` -> `cc5fb8a2a` -> `01c19fe9d`; W3 egress `c54e44266`,
  `da77253cb`, `aae9451fc`; W4 adaptive endorsements `266571ce0` + `4eb7377da`; W5 N2C CertRB inlining `63f24069b`,
  `9e4a9dc84`, `f98677831`; V2 tx-submission `24629df70`, `619a6785d`, `136d2bc74`, `62476a48c`, `3bf8d598f` (V2 size
  check COMPATIBLE: bean advertised received - 2 on every shape, tolerance 32); W6 from-genesis pparams + tip+1 `baac49e05`,
  `7af305976`, `8dbd21826`, `629942b31`, `6aadc84da`; config reader `fc591b67a`. Facts: book.play still served w43 config
  on 11-02 01:38Z. W1: the only live change moved the window end from end of slot announce+7 (~onset+8 s) to onset+7 s
  (6/2209 = 0.3% of our votes fell in that band); bad override refuses boot (W44VoteWindowOverrideBootHarnessTest). W4 sim:
  bean scale 0.26-0.70 vs upstream 0.83 before the participation fix. W5: a CertRB adopted with a conceded closure
  disconnects local clients at that block (concession -> disconnect stays, fail-closed, agreed); H1 spurious
  CertRbWithoutEbTxs at the tip fixed by the bounded fold wait (`-Dcardano.bean.n2c.certRbClosureWaitMillis=120000`).
  V2: +2 needs no deploy order (all live beans accept size+2 since 0e608b948; Fly relays only push upward); loopback
  V2-pipelined 393-401 tx/s ≈ V1-pipelined. W6 shadow: 790,305 txs judged epochs 58-59 under the enacted view,
  would_reject=0 (phase2=off); forge maxBlockExUnits had been 0. r18 boot lines: node config config.json; txsub V1 (from
  config); PPARAMS-SOURCE source=network; tip+1 (eviction inert); egress OFF + meter 60 s; vote window governed;
  reuseLinks=true; eb-sizing fixed-caps/upstream off; RB Plutus out. Open follow-ups above.
- E46 ratify-enact shadow `5c0885df5` + `28b6a8732` (L only; review M1 indefinite cost-model lists, M2 E+1 drops, M3
  datum-only siMatch fixed). Deploy ask open above.
- E47 egress item: DONE. Meter 11-02 (163 x 60 s since 05:44Z): p50 2.1, p99 5.2, max 6.2 Mb/s (~2.5% of 250); baseline
  21:59-22:59Z p50 1.81 p99 4.54; 05:44-23:00Z (594 samples) p50 1.72 p99 4.85 max 6.64, gate.max 0.11 ms, over[1ms]=5.
  r23 first hour: before (budget off) n=60 p50 1.42 p90 3.61 p99 7.13 Mb/s, after at 250 p50 1.67 p90 3.40 p99 5.11;
  budget.max 0.00 ms, over[] all 0 -> the scheduler never engaged; no regression.
- E47 evidence work (11-02): magic-164 carried ZERO script txs (bean_phase2_differential_total all 0; the flood was padded
  plain txs), so passive counting could never qualify the rbPlutus flip -> flood Plutus mix (bean-ops-deploy
  feat/flood-plutus-mix 92675e5/4d6ed93/a888505 on flood/tooling-pad-bytes a965e5e; live flood = ShawlRunner --pattern
  shawl, N2C to bean only; genesis has no V2 cost model). Trial 10:06-10:3xZ (c1a35c0 inert, backups
  *.bak-20261102-pre-plutus): every class-a spend refused by bean, UTXOW 13 PPViewHashesDontMatch: genesis cost models are
  stale; live (darwin-5 cardano-cli 11.3, epoch 61 = epoch 33) V1 332 / V2 332 / V3 350 / V4 251, maxTx mem 16.5M. Bean
  RIGHT. Run 2 (7b841bc, `--plutus-pparams` darwin-2:~/bean/leios-flood/pparams-live.json): setup carried 11:18:22 (~17 min
  congestion latency); class a 72/30/42/24 (offered/accepted/rejected/carried); differential agree=34 dangerous=0
  safe_direction=0; oracle agree_valid=28; all 13 oracle refusals = parent not yet on chain (11 AllInputsAreSpent
  [[7,[[3]]]], 2 BadInputs on setup#0). Triage 287123de: not a self double-spend; rollback 11:20:47 (block 59567) dropped the
  child in bean while Haskell nodes kept and later carried it -> admitted_never_carried counted too early -> `b43185f65`.
  Flood `e6e2643` (watchdog 3600 from parent carried, spend ownership 2x window, capacity backoff 30 s, own a-script
  90988e15 + migration) 82/82; mix a:2,b:1,c:1 at 0.15 tx/s since 11:55:34. Evening 21:55Z: mix a 727/302/425/298, b
  161/68/93/64, c 174/71/102/65; rejects 616 capacity / 4 gone / 0 other; EBs byte-bound (kept 90-1192 txs at
  ebMaxClosureBytes 1.15-1.9 MB); flood ~6-9 tx/s accepted; fuel 909k, spendable 892k. Oracle `838a88d1e` (reply deadline
  10 s via watchdog close -> MuxChannel.closeChannel; connect bounded by the 10 s N2C handshake; counters
  timeouts/connect_failures/backoff_skipped), `4afc50ceb`, `33ada725d` node_lacks_inputs; laptop relay up 11-02 08:39:41Z
  (N2C handshake to darwin-5 v23 magic 164 verified from darwin-2). All L only. Rest open above.
- E48 Gate-B DISAGREEMENT false alarm (RCA 11-02 ~22:15Z): tx f1f4e2f6 (entry 687 of EB 1dfa57b4, single level, key-25
  direct deposit 5 ADA -> stake e0844a34) is VALID: account deregistered by b7cdf8d2 (EB ann 1337124), re-registered by
  5a1f3555 (ann 1337211), deposit (ann 1337343), deregistered again by a69378bc (ann 1338362, after the cert). On boot
  FromGenesisCertStateReplay re-folds the account tracker to the TIP, then SettledSinkReplay replays from 1337324 through
  Gate B, whose fold path reads LIVE reward accounts/cert state (LeiosEbValidatingGate.java:476-482, :552-553). Rule
  requireDirectDepositAccounts matches 9df9f98c Entities.hs:310-312. Fixed `eef7808a8` (Kind
  UNJUDGED_ACCOUNT_STATE_AHEAD; signal LedgerStateTracker.appliedPointLockFree >= cert slot; fold path only; regression from
  the 4 real txs `rca-dd/fixture-txs.txt`) + `f78dae9fe` (failing-rule allow-list, mutant + ENFORCE tests) (L only), live
  r23. Rest open above.
- E49 flood reach (11-03 ~03:10Z "flood more aggressively / push into other pools' mempools?"): the flood is bound by EB
  space, not by injection (bean's mempool at its 10,000-tx cap ~45 MB; flood offered 1.11M, accepted 303k). Step 1 done
  (`ebfill/`, 15.2 h, 2396 RBs via N2C chain-sync EbScan.java): others' EBs are FULL (closure p50 1.987 MB vs
  maxEndorserBlockTxsSize 2,000,000; 57% within 5% of cap); direct pushes would add at most ~30 MB/h (~26%), mostly at
  night -> not the main lever; steps 2-3 not pursued. Network certified closures 118 MB/h; ~half of RBs certify (ceiling
  314 MB/h). Ours: closure p50 1.16 MB = the size-sweep flags then (supervisor :1513-1516 ebClosureBytesRange=1000000-2000000,
  ebTxCountRange=64-8500, ebSelection=mixed; 345f7a21a). Vote-path size fix `e1a64f583` (r24; declined windows had left
  size 0, so the 02:50Z "91 EBs < 250 KB" histogram was polluted; e.g. rb 1ce3c9b0 showed txs=0 while 487 txs were
  fetched).
- E50 our certifying RBs never announced an EB (52/52; upstream 1131/1131 do, Forge.hs:794-836): fixed `099e23f85` (bean
  predicts the rebase, OptimisticSet.rebaseOnto; est +3.4 EBs/h), `e2fc79ecc`, `3ea8591a0`, `a0bf7b1c0`, `0498d302e`;
  r24 hour: all 3 certifying forges fell back cert-only ("closure entry 0/N does not decode (TxEnvelope$Malformed:
  standalone tx envelope has 4 elements; expected 3)") -> decode fix `341c62cc2` (L only). r25: certify+announce 5/5,
  4 of our RBs certify AND announce; r25 8 h 32/32.
- E52 EB size overshoot (<=1 B/tx, 70/189): rode feat/eb-sweep-joint `64bd1e117` (served-byte EB caps) in r25; protocol
  trims 0.
- G95 forge 95%+ of leader slots: MET. Baseline 33% (pre-flood), 0.6% (flood) on 10-28; 10-29 19:29 -> 11-03 07:08
  1764/1783 = 98.9%; r25 8 h 115/118 (97.5%); r26 2 h 43/43; r27 3 h 31/31. Ceiling under the flood ~90-93% for any node
  (f=0.05, Delta 1-2 s) and ~96.5% after unwinnable same-slot ties (E40). Suspects named on 10-28 and since worked: leader
  slot right after another pool's block (TIP_TOO_STALE while the S-1 block is validated but not adopted -> E21/E27/E40),
  slot battles, private-fork episodes (09:46Z cluster: 7 orphans never seen by the network), forge latency (body_build
  76-259 ms, KES sign 0.14 ms -> pre-build, E17, E54). Measure: `forge-rate/rate.log`. Kept as the standing bar.
- Cleanups: 2026-11-03 (OWNER ask): cardano-bean 60 -> 3 worktrees, 125 -> 6 branches; everything deleted was an
  ancestor of live f51edf8da / master or landed by identical subject; bean-ops removed flood-plutus, bean-ops-flood-pool,
  bean-ops-plutus worktrees + 3 merged flood branches (recovery `cleanup-2026-11-03-refs.txt`). 2026-11-04: removed
  worktrees int-w44-r26/-r27, certifying-forge-latency, /private/tmp/{bean-19-rerun,wt-p1,wt-s1}; deleted branches
  int/w44-r26/-r27, perf/certifying-forge-latency, deploy/node1-b22 -> tags `live/node1-1f90b9f19` (verified from jar
  stamps) + `archive/node1-b22-backport`; bean-ops removed 4 merged migration/* worktrees + branches (recovery
  `cleanup-2026-11-04-refs.txt`). Kept: live/round17, spike/wb-substitution, relay-lib/e32-inbound-body-seam,
  tools/leios-cert-oracle; bean-ops live branches + 4 unmerged relay branches + bean-ops-flood (dirty) + luna/*.
- Done 10-12..10-13: decoder program (12 fixes, scans clean); PD-VRF switch; FS-W3 parity harness; FS-J1; TF-1; FS-P1;
  FS-P2; seat-order fix 1eb0fa23a; FS-J2 fb4c72e77; FS-W0 timers 432f7a437; FS-W4b 63ac62738; conventional profile and heap
  histogram (details in `grok/status.md`).
- Protocol-parameter program (added 10-25 by the Claude supervisor session; verified then on master 0430bff78 and the live
  log; background `claude/leios-w42/STATUS.md` sections "Source fix merged, read 2026-10-24T12:50Z" and "Correction to the
  12:50Z pparams paragraph"): A1 A2 D1 B1 B4 C1 done (above); B1 Q2 = infer era path + log; Q3 answered (overlay accepted).
- WS78 MempoolParamShadow worker failure handler: `32431f511` (M; L as 2440e5ede).
- AdoptionPhaseTimersTest load flake ("other < 25% of total", AdoptionPhaseTimersTest.java:260; r23/r24/r25 1/8 each under
  6x `yes`): fixture repair `46321e9d7` (warm-up; 8/8 under load); not in the r28 failures.
- ProducerProfileContractTest flake (log-uniform ebTxCountRange draw from SecureRandom, fdc48fb4a): seed pinned in
  `4eb7377da`.
- E54 caution "a slot-start budget of 400 ms would cut every certifying EB that waited for reconcile": resolved in
  `422a712d8` (the budget excludes pending/reconcile gate waits).
- Profile drift (6 keys drifted r20-r24 because the reload did not run `make producer-profile-check`): the reload runner now
  runs the check first (`run-2d43.sh`).
- `check-r24.sh` read node.log only (missed a rotated forge): `check-r25.sh` reads archives.

### Rounds (darwin-2 Leios producer unless noted)

| Round | Build | Live (UTC) | Ops / tag | Rollback | Key result |
|---|---|---|---|---|---|
| — | 0c56c96d1 (W43) | 10-27 01:56Z | bean-ops fed41ab, deploy/darwin2-leios/20261027T015736Z | dac4f5f12 | offer lead 1200; 02:03:42Z 6 ann, 5 EBs, 100 votes cast, 476 received |
| — | 2440e5ede | 10-28 23:47Z (E10/E11) | | | 10-28 01:28Z sample: 25 led, 25 forged, 21 landed (84%): 3 VRF races lost (864492 vs 864491, 864721, 865863), 1 TIP_MOVED (866783) |
| — | d203e9c97 / 505cea4b1 | 10-28 04:30Z / 05:06Z | | | phase timers; 505cea4b1 slot 882627 lookup split |
| — | 0f9274efb (leios/live) | 10-28 | | | E20 slot 898447 commit 831.7 ms |
| — | 9b0223624 (E21, E20 timers, item 2 off) | 10-28 14:27:54Z | bean-ops 24d0f12, darwin2-ops-20261028T142656Z | cardano-bean-0f9274efb-darwin-arm64; db clone db/leios-prereload-20261028T142757Z | ran early (zsh `[` lacks `\<`); next leader 14:32:24Z |
| relays | da1c355 (E25) | 10-28 22:47-23:43Z | relayfix-v55-da1c355 | deployment-01M5KGWB6M9QJMQDJZZR0RHMX2 | teardown storms gone |
| — | 09ef03dd2 (E27 600 ms) | 10-29 00:20Z | | | |
| relays | bean-ops 0c65a4c (E28) | 10-29 01:30-01:54Z | | | put failures 15,289/30 min -> 0 |
| — | e29de0569 (E26, E29) | 10-29 02:49Z | | | |
| — | 45aefafa6 (serveFull) | 10-29 08:13Z | relay bean-ops 8353299 / cut 95825a032974 fra + sin | | darwin-5 fetches our EBs; first offer +138 s, tally 0.09 |
| — | 35750c9a6 | 10-30 | | | E39 seen; EB closure sweep 1-2 MB |
| flood | 74efeed + a965e5e | 10-31 01:21Z | jar d85f64ea | *.bak-20261031b-pre-pool | N2C cap fixed |
| r17 | 1d8247e66 (E40) | 11-01 05:55Z | d50e3fe, darwin2-ops-20261101T055105Z | | suite 20369, 6 failures (4 known + 2 Map.of flakes); bracket n=14 p50 684 ms, p90 1.87 s, max 3.06 s |
| — | 5862cd0ad (E42 timers) | 11-01 08:19Z | | | n=149: total p50 1025; reAdmit p50 475 (readmitted=0 149/149), revalidate 246, apply 23, flush 255; lockWait 0 |
| — | c6f88678d (E42 Fix 1) | 11-01 09:54Z | | | n=153: reAdmit 475 -> 1.2 ms; bracket p50 1025 -> 620, p90 1157 -> 732 (predicted ~550) |
| — | e04042bb3 (E42 Fix 2, E43, WS78) | 11-01 12:03Z | ee02825 | c6f88678d | n=156: p50 620 -> 276, p90 732 -> 402 (predicted ~330); 13/13 forged; E43 1h07m 0 FATAL |
| — | 6d7dd2476 (E44) | 11-02 02:35:22Z | ea1c67c, darwin2-ops-20261102T011515Z | e04042bb3 | suite 20336, 6 failures; first leader 02:42:46Z forged (27 ms) |
| — | 7223c1397 (W2 timers) | 11-02 04:24:23Z | 3d7d275, darwin2-ops-20261102T031454Z | | suite live-r22 20343/4; baseline 1462 pulls: RACE n=429 p50 205/p90 409 (311 SERVED, 110 INCOMPLETE), DIRECTED n=89 p50 258/p90 491, SWEEP n=764 p50 93/p90 402 (559 NO_EB_REPLY, 134 SERVED), OFFER n=59 p50 0; ~70-85 MB/5 min fresh dials |
| r18 | 469f40a44 | 11-02 05:43:20Z | 82a2690, darwin2-ops-20261102T054317Z | 7223c1397 | suite 20631/3, bootHarness 86/1; first forge 05:50:02Z (50 ms); W2 hour: forge 12/12; DIRECTED 110/110 on LINK; fresh-dial bytes 740 -> 476 MB/h (-36%); dial count 1289 -> 1286; per-EB first-pull->served p50 1068 -> 1124, p90 1745 -> 2041 (speed-up hypothesis RETRACTED); egress meter 2.35 Mb/s |
| r19 | b8faba24f | 11-02 07:28:50Z | 46931fc, darwin2-ops-20261102T072841Z | 469f40a44; db clone db/leios-prereload-20261102T072850Z | suite 20738/4; bundle sha256 0b8af6a1...; first forge block 58946 07:38:50Z (12 ms); RATIFY-ENACT-SHADOW armed; genesis-params DISAGREE x61 at boot |
| r20 | 8e0d53d1e | 11-02 09:08:32Z | 3dac60d, darwin2-ops-20261102T090825Z | b8faba24f + drop oracle flags; db clone ...T090832Z | suite 20742/4; oracle armed 09:11:51Z (oracle-d5.sock, magic 164, timeoutMs 10000); first forge block 59258 09:20:00Z (12 ms) |
| r21 | 90e65e453 | skipped | | | suite 4 known; staged only |
| r22 | ebaf58791 | 11-02 12:05:30Z | f15cee5, darwin2-ops-20261102T120524Z | 8e0d53d1e; db clone ...T120530Z | pre-reload (r20 10:55-12:05): differential agree 105, dangerous 0; oracle agree_valid 90, bean_admits_node_refuses 17; evening 21:55Z: tip = darwin-5 (slot 1374545); forge 514/525 = 97.9% (misses 1351568 15:26 same-slot loss to d62c90d2, 1366858 19:40 rival at 1366857, both height 60903 = slot battles) |
| r23 | 75627c661 | 11-03 05:53:23Z | 085cd65 | ebaf58791 / re-add egress line | suite 20763/4; tarball sha 361bf5b7...; egress ON 250; first hour FATAL 0, forged 19 |
| r24 | 45f9ac94b | 11-03 07:39:14Z | 91d047b, darwin2-ops-20261103T073904Z | 75627c661 + caps 10000; db clone ...T073914Z | suite 20782 (4 known + 2 timer flakes); tarball sha 7b4922b8...; txcount 20000; hour: 9/9 forged, E50 fell back cert-only (4-element closure), mempool 19,087 / 21 MB, reconcile p50 498 / p90 578 / max 1639 ms (+55% vs 10k), forge 8-29 ms |
| flood | 71567a2 (min-tx) | 11-03 07:48:17Z | jar f97fb2e6 | *.bak-20261103-pre-mintx + start-flood.sh with PLUTUS_* | ~1,050 minimal offered per 180 s, 42-120 accepted, mean 222-227 B |
| r25 | f51edf8da | 11-03 10:04:21Z | a8b809f (joint, 64-9000) | 45f9ac94b + drop joint + 64-8500; db clone ...T100421Z | first candidate c2a8723b8 (= 45f9ac94b + feat/eb-sweep-joint ee6009eab + pipelining 3bbc1a6bf + profile catch-up; ProducerWiring conflict noCertifyingEb vs appliedEbBytesAt, both kept; suite 20826); f51edf8da adds 341c62cc2, suite 20827; bundle sha 73f3d9e6; hour: 14/14, certify+announce 5/5, our eligible 7 certified 5; 8 h: 115/118 (97.5%), certifying 282-969 ms median ~460 -> E54 |
| r26 | 0daf19dc9 | 11-03 18:49:42Z | c72da83 | f51edf8da | 2 h: 43/43; certifying 290-360 (median ~305); poisonFilter 2-5 ms; rebase p50 0 / max 63 |
| r26+txFacts | 0daf19dc9 | 11-03 22:56:10Z | 70ac015 (profile 0d353da6d) | drop flag | see Now |
| r27 | e63494c47 | 11-04 02:13:48Z | c960165 | 0daf19dc9 or prebuildCertifying=false | first candidate 3f335d607 (suite 20851/4, review M1 sent back); e63494c47 suite 20867/4, re-review APPROVE; see Now |
| r27+pipe | e63494c47 | 11-04 10:57:54Z | 7e5a144 | drop notifyPipelineDepth; db clone ...T105754Z | A/B running |
| r28 | 2d43f6401 | staged; runner after 15:10Z | 53facdf | e63494c47 | candidates 26cdc3ad9 (suite 20874/4; E53 review sent back) and c1430fa04 (20881, 4 known + b127_q28); 2d43f6401 suite 20884/5 (4 known + b127_q28) |

Mainnet node-1: 6841f04d5 on 10-13 02:01:17Z (tag deploy/node-1/20261013T020117Z); 1f90b9f19 in the 10-16/17 window
(bundle 21 jars, nixops be628e6, shutdown eval SIGINT, 120 s, exit 130; system h1331mkiwixp...; cron one-shot bcbae363 for
steps 7-11; log `logs/deploy-node1-1f90b9f19.log`). Its slots then: 10-14 06:04:37 forged block 14065957 (diffused to all three relays); 10-16 19:42:25 UTC = slot 200613454
  (leadership-661.ics); epoch 662 slots
10-17 12:10:12, 10-18 16:20:05, 10-20 00:19:59, 10-20 11:01:59, 10-21 18:19:17, 10-21 20:36:09 UTC.

### Remediation trains 2026-10-13..10-17 (merged into the line that became master; details in `grok/status.md`)

| Train | Merge | Tests | Content / ticked |
|---|---|---|---|
| t013, t014 | 43f3e57d7 | 13,096 | Q10 E4 J7; T8 Q15 (125 of 240) |
| t015, t016b | — | | N38 P35 Q31 Q32 Q24 Q25 C28 C29 C30; X10 part 1, P10, X1 mkCons |
| t017, t018 | — | | X7 X11 X8; b091 import fold complete, X9 (C7 not ticked then) |
| t019 | 1b361080e | | b090 containment flip (N1 N3 P2); decode scans clean on three networks |
| t020 | 822d0b3b0 | 13,496 | b107 C12 C13; b113 C3 E1 E3 N9 Q1 A10; b104 P5 T7 P28; b105 T6 (150) |
| t021 | 31335d7d3 | | N28 N21 P33 P38 Q28 C32 F3 N31 (158) |
| t022 | 80210384b | | P12 P6 Q5 V7 |
| t023 | dadaa91ad | 13,566 | S7 |
| t024 | 9bb271d81 | 13,891 | N35 N36 P39 Q26 N37 Q29 C25 (170); X13 X18 X19 X24 |
| t025 | — | | b170 Q30 X33 (X32 half) + b151b-q33 016bc1ae3 |
| t026 | RED | | candidate 687ab5cd4; RealNetworkGenesisSeedTest pins sha256(provider.checkpoint()), T5's format bump changes only that hash; repair e237d61c8 (branch remedy/t026-golden, Fable approved) -> t029; X40 flake once |
| t027 | f0b5833c7 | 14,001 | C11 E8 E9 Q7 Q8 T9 A15 P17 P19 P20, E15 (pin 6ee0db6ad); LF1 (184) |
| t028 | 13719c5ec | | C7 (three fold rules + Mithril authority), X30 |
| t029 | 1b4f25873 | 14,066 | T5 P34 Q18 T20 J11 J12 L4 V2 A23 (V3 already fixed by d4dda50a2) |
| t030 | — | | b180 P7 E17 Q6 E16 P16 N17 N18 (d93c6546), b182 X26 |
| t031 | 47d5cd5ae | | X22 X36 (accounting checkpoint format 4) |
| t032 | f8f887980 | 14,182 | Q2 Q4 T1 A11 A7 A8 E6 (208); X16 (scans on proof/b114-scan a0a90a7e40a1 = 9ccb49ff3 + b114) |
| t033 | 71de040e8 | | A21 T19 |
| t034 | 76f8a4ab9 | 14,253 | Q20 Q21 Q22 A19 A14 P37 + J10 (pin 486ce0a9a; b184 had returned NEEDS_OWNER_TEST_EDIT at a7346af91 with J10 ALREADY_FIXED, pin 99402ffd4) (217) |
| t035 | a8e731ce6 | 14,303 | T3 T4 (219); LF2 |
| t036 | 4d440d2ce | 14,334 | T15 P32 (221); X42 |
| t037 | 02dc89db3 | | X45 (call-site patch d40b280e1) |
| t038 / t039 | RED / 69fb8a979 | 14,354 | fixture repair 6794f782b; P8 (222) |
| t040 | b6d9bea92 | 14,385 | w41 batches 0+1 |
| t041 | 7e7c1fb4c | 14,425 | F6 (223); LF4b, X38, w41 step 2 |
| t042 | 30c965da7 | 14,448 | E7 J2 J3 Q9 V1 T12 (229); X23 |
| t043 | 5eb69a6fa | 14,536 | w41 steps 3, 7a, 7b |
| t044b | 9f0544ee9 | | w41 steps 4, 7c; X31 |
| t045 | bf42b5ff6 | | E2 flip (230) |
| t046 / t046b | RED / e49a7dc16 | 14,615 | fixture a172904e9 (bootHarnessTest override); F4 (231) |
| t047 | — | | w41 step 5 (scans clean) |
| t048 | 63de099cb | | F4 docs |
| t049 | a4bff6753 | | w41 steps 6, 8 |
| t050 | c4041ecdc | 14,743 | T14 L1 Q16 Q17 P29 P30 (237) |
| t051 | 08c250c91 | | X52 |
| t052 | 5851ae1d8 | | w41 key-8 wiring |
| t053 | 3854e4681 | | X53 (e643 0 pools, e655 1, e658 0) |
| t054 | b88d74c24 | 14,777 | X54 |
| t055, t056 | a2feb7869, 9b564bd77 | | Plutus V4 P0, L1 |
| t057 | 5f44a66c9 | | PV4 E1 |
| t058, t059 | cac9f2cab, 8d719e15a | | PV4 L2, X50; PV4 E2 |
| t060-t062 | 93db1b326, ca37bca99, fa31a66ad | | PV4 L3, E3, L4 |
| t063 | 808bb2a78 | | X56 X57 (mainnet PV 11: plutus 1.68 bounds bytestrings at 64 KiB, integers at 2^262143, writeBits at 4096 under variants D/E; relays plutus 1.63 = 1.68 bounds) |
| t064 | 509f06ba1 | | PV4 E5+L5 |
| t065 | aef382c7d | 16,890 | PV4 E4 (1009/1009 conformance 1.71; old corpus 999/999) |
| t066 | 8c0e58e66 | 16,919 | X61 X55 L6 |
| t067 | 3a646c135 | 17,014 | X64 X59 X58 X66 X60 |
| t068 | e0be2938e | 17,039 | J4 W41 parts 1, 4, 5, 6b |
| t069 | c15a94146 | 17,076 | X20 + X68/X69 |
| t070 | bf3ffcdbb | 17,089 | Z-REFWIT, Z-EBRESCAN, Z-DUPASSET, Z-LEADOFF, Z-NOSYNCRATE, Z-ROLLSPLIT |
| t071 | 3082b5585 | 17,096 | X67 TimeTranslationPastHorizon |
| t072 | e52c0813d | 17,107 | Z-W36GUARD + part 6a 5663fb336, Z-DJINVALID 7782a05f7, Z-P2DECL |
| t073 | 3af6890e1 | 17,119 | J4 mempool seam 4a49b426e, held tx 0d43d3d73, N2C tags 16-24; J4 ticked: 238 of 240 |
| t074 | 732ca9adf | 17,159 | wave 2: Z-DATACOST/Z-SKIPCBOR c1c39763e, Z-CTXERRP2/Z-CTXCLAMP 0db98aeca, Z-RDMNEG 9addb65ac, Z-MINTDOM dcbd01ebd, Z-DJTXID e203784b8, Z-CBORGOVALIAS/Z-BYRONCRED a0770341b, Z-GENTXERA aa0c58d83, Z-BLOCKEXU 33f389fe2, Z-BYRONCOIN/Z-ERAALIAS/Z-DECODENPE 77d3c726f, Z-BYRONHDR 478123c62, Z-VRFTHROW 0e5c7e75, Z-DEMOKEYS 606374f4a, Z-HDRTRAILING |
| t075 | 8029ac4ae | 17,197 | wave 3: Z-SETTLEFENCE 8b22ad134, Z-GENESISWEDGE 52f04a5a7, Z-BFPREBODY/Z-TXIDLEN/Z-MANIFESTSYM 5d11cd69b, Z-MUXFRAME/Z-PROXYIPCAP fce635bbd, Z-TXSREQNO c5cf9ae48, Z-WITDOS/Z-ACCOUNTSPASS d920c4ceb, Z-UTXOWHOLE/Z-FOLDLOCK 032be771e, Z-FORGEHOTSPIN 14c0695bc, Z-MITHRILCPU/Z-STMINDEX/Z-ANCHASH/Z-MITHRILOOM e85932d39, Z-COUNTMODE/Z-COSTMODEL |
| t076 | eec45e527 | 17,220 | wave 4 (b302, b303, ...; `grok/status.md` WAVE-4) |

Scans and counts of that wave: decode scans for 05729ccf69b8 (mainnet chunks 0..9270, preprod 0..6302, preview 0..28984) CLEAN (mainnet 14,059,401 blocks / 126,259,862 txs; preprod
5,284,640 / 7,081,321; preview 4,752,899 / 7,004,180); clean again for b114 (a0a90a7e40a1), b190 (fc7eb60053d1), b224
(ba884abf1601), b240b (caca05660); minimal branch deploy/node1-minimal 1f90b9f19 all gates PASS
(`reports/deploy-minimal-node1.md`); block-path count L1 (pid 58602, ~9 h in the 12 GB slot) 362,494 mainnet blocks / 3,760,701 txs, epochs 644-661, ZERO
divergences (`reports/blockpath-count-run.md`); F4 60/60 snapshots accepted with the pin (`reports/f4-pinned-roots-count.md`);
X23 probe: at 822d0b3b0 and 1f90b9f19 the mempool admitted a Conway tx with a leios_key slot, a tag 19, even a bare [19],
the forge packed it and the follow adopted it (Haskell refuses at decoder 9); b2880476e (b114) closed shape 1, tag 19 below
decoder 12 closed in b190 (t042). Reach on node-1 (committed nixops e1189cc): N2N on wg0 only, relays stock cardano-node. Plutus V4 spec `reports/plutus-v4-spec.md`.

### Gotchas and process rules (keep)

- Never SendMessage a running agent (it starts a second instance). On an interruption do NOT use resumeFromRunId; read
  each worktree, relaunch with `continue_note` or `prior`.
- A batch runs the whole test task of every dependent module; dependent runs include `:node-app:bootHarnessTest`.
- Commits go through `nix develop -c git commit` (gitleaks hook); check `git log -1` before starting a train.
- Running `scripts/check-producer-profile.py` in bean-live-r1 leaves `scripts/__pycache__` and the stage script then
  refuses "source repository must be clean" -> use PYTHONDONTWRITEBYTECODE=1.
- A "-D..." text inside the BUNDLE line's trailing comment is parsed as a flag by check-producer-profile.py: never write
  -D flags in BUNDLE comments.
- Run `make producer-profile-check` against the bean-ops supervisor before every reload; grep the 'forge fast paths'
  boot line after it; `make forge-slo` on the live CSV after an hour.
- Read rotated archives (`node.log.<ts>.gz`) in round checks; never read the whole >5 GB node log.
- Stale gradle test JVMs on farm hosts: kill only your own worktree's (10-14: pid 31204 of b230 on darwin-3).
- Laptop screen locked or asleep: new ssh logins to the farm are refused; only live shared masters (ControlPersist 15 min)
  work.
- File overlaps between concurrent batches: if the train says "DOES NOT APPLY", merge the first, then give the second a
  correction round on the new head.
- OPS (b194, LF1/LF2): without --leios a node no longer reads a dijkstra-genesis, refuses Dijkstra data at every intake
  and refuses tag-19 certificates; the Leios producer MUST run with --leios.
- Usage limits killed every running agent on 10-13 (~15:35 KST and ~23:30 KST, weekly) and 10-14 (~16:50 KST).
  Tranches were about a dozen batches; implementers commit per item; `remedy-batches-3.js`/`-4.js` can start a batch at
  its review from `remedy/impl-results/<batch>.json`. Trains t001 to t011b: logs `logs/farm-TRAIN-*.log`.
- History decode scans: `farm/farm-gate-scans.sh` (host logs ~/bean-farm/logs/gate-scans-<sha>.log) with watcher
  `farm/farm-gate-watch.sh <host> <sha>` (two hours per arming: re-arm it).
- Reload watchers on the laptop write `reload/watch.log`, `watch-clock.log`, `watch-events.log`.
- [done] FUEL 2026-11-04 14:10Z (ANSWERED, OWNER: "there is continuous funding of the wallets" — the +~402k is expected; not an undercount): real wallet balance (bean-wallet, 142 addresses) = 1,307,864 ADA, 56,157 UTxOs; on 11-02 it was 905,713 ADA / 102,475 UTxOs. Every family grew: FLOOD 518k->599k, JAVA 134k->214k, BEAN 128k->199k, LISP 60k->144k, KALX 55k->142k, RESERVE 9.9k same. Stake rewards 392,163 ADA (11-02: 296,755) = not withdrawn. Source of the +~402k unexplained (owner/another session funding? 11-02 undercount?). The flood's own "spendable" counter swings 759k-1.45M and overstates; the fuel monitor reads it (re-armed 14:10Z). Gotcha: keys-leios *.addr files have no trailing newline -> concatenate with `cat f; echo`.
- [queue] PIPELINING A/B RESULT 2026-11-04 15:00Z (certrate/pipe-ab-1500.txt): ours eligible-cert 85% (11/13, ~4 h, 183 blocks) vs baseline 36% (14/39); others 83% vs 90%; certify-decisions no-cert-ready 2/19 (was 26/61); FATAL 0; 0 ExcessiveRequests; mux "terminated PEER" 33 (4 h on) vs 136 (4 h before); 9 links reconnected once, 3 flaky peers 8-14. NEXT: keep the flag on; make notifyPipelineDepth=64 the code default in the next round (r29), then drop the supervisor/profile line. Re-read on a longer window (n=13 is small) at the r28 24 h read.
- [queue] r28 LIVE 2d43f6401 15:12:40Z (ops 53facdf; rollback e63494c47). FATAL 0, first adoption 15:16:51; cmdline joint/9000/20k/txFacts/pipelining 64. Watch: forge-gate veto lines (expect ~0) and PARTITION fires (expect fewer); r28 24 h read ~15:12Z 11-05 together with pipelining long-window and the certifying prebuild.
- [queue] DISRUPTION CHECK 2026-11-04 10:59-22:59Z (grok --yolo, claude/leios-w43/disruption/report.md): no halt of EB production/delivery/chain. Network-wide certification dip 12:00-14:00Z at the epoch-70 boundary (others' eligible-cert 90% -> 44% -> 22% -> 83%; our vote% 93.4/91.5) — not caused by our changes (sits between pipelining 10:57Z and r28 15:12Z; did not recur at the 18:00Z epoch-71 boundary). 3 missed leader slots (12:55:30 forgeable-gate after a depth-42 rollback, 13:06:13 and 17:08:23 tip-moved); window forging 184/187. Longer-window pipelining read: ours eligible-cert hours 14-22 = 40/71 = 56% (baseline 36%), others ~89% -> real gain but gap remains (the 85% 4 h read was small-n). Follow-ups: (a) "Conway decoder refused this tx body (unknown transaction_body key 23/25)" ~300 lines right after each boot (h11, h15), none later — find the path (memory containment-ends-refuse-block-on-decode-error); (b) 23:01:37Z one adoption logged 23x in 1 ms + depth-29 rollback (just after the window).
- [queue] ASTRA (codex gpt-6-astra, terra/luna for grunt work) RCA dispatched 2026-11-04 ~23:20Z: brief + output claude/leios-w43/astra-epoch70/ (report.md, final.md, run.log). Questions: epoch-70 vote/cert dip 12-14Z (bean vs network, darwin-5 reference view), post-boot "Conway decoder refused tx body key 23/25", 23:01:37Z duplicate adoption + depth-29 rollback, reload cost. Reboots 11-03 05:53 -> 11-04 15:12: 8 boots, ALL planned reloads (r23, r24, r25, r26, txFacts, r27, pipelining, r28); no crash restarts.
- [queue] ASTRA RESULT (claude/leios-w43/astra-epoch70/report.md): epoch-70 dip 12:30-13:30Z was NETWORK-WIDE (darwin-5 Haskell reference: median max tally 89% -> 56%/53% -> 86%; on-chain other producers certify 18-46%). Votes were ABSENT, not late (seats by +7 s 129 -> 68/63 -> 121). bean's own misses: closure validation overran the vote window ("declined:window-elapsed-during-check"), validation p95 ~4-5 s, max 25.1 s, e.g. 106-tx EB with perTx p99 537 ms. Inferred: shared expensive tx validation across voters (not proven). HYPOTHESIS TO CHECK FIRST: our flood's Plutus mix (class b budget-heavy loop, PLUTUS_MIX a:2,b:1,c:1) or joint-sweep EB composition put expensive script txs into EBs at 12:30-13:30 -> every voter overran -> network-wide cert loss; check the tx classes in the slow EBs (RBs 6482a9b42f0d, b85de039a253, 4e179221d1a1, 414716650589) vs the flood plutus log. Other findings: post-boot "Conway decoder refused key 23/25" = expected Conway->Dijkstra fallback during the CertState replay (identical 336 lines every boot; not a decode outage) -> demote to debug/counter. 23:01:37Z: MultiPeerFollower.java ~4896/5291 counts a no-op SWITCHED (trusted-seed preference on an already-held branch) as an adoption 22x -> fix accounting. Reload cost 224-282 s adoption gap, 185-191 s of it the CertState rebuild from local history -> snapshot/resume is an owner decision. Also: 2 misclassified NO_CLOSURE_TIMEOUT rows; vote-check timers needed (decode/phase1/phase2/apply).
- [queue] E55 (HIGH, correctness) ASTRA tx RCA (claude/leios-w43/astra-epoch70/tx-rca.md): LedgerHandleTxApplier.java:366-371 (CON7-1) resolves only spending inputs (level.inputs()) before DijkstraPhase2.hasPlutus/evaluate -> a tx whose Plutus script comes via a REFERENCE input skips phase 2 on the EB-closure application/voting path (fail-open: offline negative test accepts a mismatched is_valid). Confirmed by coordinator in source at 2d43f6401. Fix agent on fix/phase2-reference-inputs (+ audit every hasPlutus/evaluate caller, counter for count-first). Rollout = owner decision.
- [queue] E56 epoch-70 dip cause (measured mechanism): 163 distinct 16,135-byte reference-script txs (1 Plutus V3 ref script 206 B, 6.6M mem / 4B steps, 8 spends, 180 reference inputs each holding 1,024 native assets, 1 output to one common enterprise address, fee 1.537755 ADA, TTL slot 1531224) from an UNKNOWN external submitter (not our flood: no address/input/ref/collateral matches; flood calibration differs). bean cost ~0.5 s/tx = phase-1 UTxO decoding of the 180 asset-rich ref outputs (immutable asset-map construction, Map.copyOf ~705 ms vs HashMap 12 ms). 74 slow EBs (17 >4 s), the heavy class in 74 EBs from 34 other pools, none certified 12:30-13:30; settled 12:35-13:53Z (158 in RBs, 5 via a certified EB). Fix candidates: asset-map representation, reuse decoded ref outputs within/across closures, validation cache (upstream reapplyTx semantics), earlier check start, cooperative cancel. Also EbScan.java's Dijkstra body parser was wrong (rb_txs) — use the RCA's corrected scan.
- [queue] OWNER 2026-11-05: E55/E56 pipeline via CODEX ("always offload as much work as we can to codex for now"): (1) astra lists similar classes (cost pathologies A + correctness omissions B) -> astra-epoch70/classes.md; (2) codex gpt-6.1-terra implements +/-/regression + performance tests and the proper fixes for all classes incl. the phase-2 reference-input bug, branch from MASTER HEAD (so master can fast-forward); (3) astra reviews; (4) ff-merge into master. Then the live line needs it too (1b merge or cherry-pick for darwin-2). The opus fix agent was stopped; its partial test + real tx fixture saved in astra-epoch70/handoff-partial/. Rollout (enforce vs count-first) still an open owner question.
- [queue] OWNER 2026-11-05: E55/E56 fixes ROLL OUT (enforcing) once terra's implementation is reviewed by astra and ff-merged to master — not count-only first. Direction: "at some point we should just roll out from master" -> after this fix lands on master, prefer the roadmap step-1b merge (live <-> master) so darwin-2 deploys from master; avoid more live-only rounds.
- [queue] E55/E56 TERRA (codex gpt-6.1-terra) implementing on fix/e55-e56-validation-classes (worktree .claude/worktrees/e55-e56, from master 2b7de5c4b) per astra-epoch70/classes.md (13 cost classes A1-A13, path matrix B1-B6, shared TxInputPlan/resolver + one script-plan/validity decision). Brief astra-epoch70/brief-terra-impl.md; report impl-report.md. Then astra review -> ff master -> rollout (enforcing) -> step 1b.
- [queue] MASTER DRIFT RESOLVED 2026-11-05 (terra, claude/leios-w43/master-drift/report.md): NOTHING was removed from master — the features were only ever ADDED on the live line after it diverged. Merge (step 1b) must carry them over with wiring + tests. Original note: master LACKS (astra phrased it as REMOVED) the E48 account-ahead/unjudged-fold path (r23 fix, live) and DELETED Phase2InclusionDifferential + Phase2SubmitOracle (+2 oracle tests) that run live on darwin-2 (rbPlutus evidence). The step-1b live<->master merge must decide: keep master's removal or restore the live behaviour. Owner decision before 1b.
- [queue] STEP 1b STARTED 2026-11-05 (OWNER: "bring everything from live into master that's not in master yet"): codex gpt-6.1-terra merging live/round17 2d43f6401 into master 3971f5e97 on int/master-live (worktree .claude/worktrees/master-live); 197 live-only, 136 master-only; completeness.tsv per live-only commit; full suite vs both lines' known failures; profile check. Brief/report: claude/leios-w43/master-live/. Then astra review -> coordinator ff master -> darwin-2 deploys from master. E55/E56 terra rebases onto the new master at its stage 5.
  - 1b merge committed: int/master-live de312b9ed (merge c96ce3e46 + "leios: install egress policy before relay startup"); suite 21,548 tests / 24 failures = exactly master's baseline (master itself has 24 known failures); E48/oracle/E53/budget/prebuild focused tests pass; profile 62 keys OK. Completeness proof pending for 109/197 live-only + 50/77 master commits -> terra resumed. Then astra review -> ff master.
  - E55/E56 terra: 4 commits fbe8d5039..afa490fbc on master 3971f5e97 (resolver + staged account effects + regressions failing on 2b7de5c4b); found an unreadable-reference-script = empty-collection defect (fixing); resumed for stages 2-5.
  - 1b completeness DONE: 197/197 live-only (65 clean, 130 adapted, 2 superseded), 77/77 master commits survive; no missing change; de312b9ed unchanged; master 3971f5e97 still ancestor. Astra HARDEN review of the merge dispatched (master-live/review-brief.md -> review.md). On APPROVE: ff master -> build from master -> darwin-2 reload from master (profile check, leader gap).
- [queue] 2026-11-05 master FAST-FORWARDED to de312b9ed (live/round17 merged; old master = local tag archive/master-pre-live-merge 3971f5e97). Astra merge review (master-live/review.md): no merge defect; BLOCK on deploy qualification: R1 `make check` stops at GovernanceTrackerDelegationRollbackParityTest (also on old master); 24 baseline failures (same set as old master) need triage; R2 stale fixtures (Regression_parallel_replay_skipped_the_eb_gate, Regression_closure_split_verdict_sigma_folds_what_utxo_conceded vs master's predecoded empty-closure dispatch; LeadershipScheduleProviderTest/ProducerServicePrebuildTriggerTest vs a832fe4a2 f=1 zero-sigma membership). darwin-2 stays on r28 (live) until master is qualified. Sequence (one heavy job at a time — host hit load 70): (1) terra E55/E56 rebase onto de312b9ed + A1/A2; (2) terra qualification (fixtures, triage, make check); (3) astra review of E55; (4) build+deploy from master.
- [queue] OWNER 2026-11-05: DEPLOY MASTER NOW after astra approves E55 (accept the merge-qualification block for the testnet): build from master (+ E55 ff), suite must match master's 24-failure baseline, reload darwin-2 at a leader gap, 24 h close watch, keep r28 (2d43f6401) bundle for instant rollback. In parallel: terra qualification (stale fixtures R2, triage 24 baseline failures, make check green). E55 branch 82315e243 (16 commits on de312b9ed) under astra review (review-e55.md). A1/A2 perf fixes split off (blocked on host load; maybe run benchmarks on darwin-3/4 build hosts).
- [queue] CODEX GONE FOR GOOD (OWNER 2026-11-05: ran out, will not be renewed; was thought to return 2026-11-10) — astra E55 review died after tests, no review file. OWNER 2026-11-05: Claude Opus subagent does the E55 HARDEN review (brief astra-epoch70/review-e55-brief.md -> review-e55.md); later work (master qualification, A1/A2) to grok where possible.
  - E55 Opus review (astra-epoch70/review-e55.md): BLOCK. F1 HIGH false refusal: Dijkstra guard native script (tag 6) as a REFERENCE script counted missing (ConwayOutputCodec keeps hash only; DijkstraPhase2.addNativeProviders :940-956 needs a tree) -> refuses valid txs on vote/mempool/block(enforce). F2 two broken tests (invalid fixtures). F3 ValidationCostProbe volatile read in AssetId.equals/hashCode (hot loop) -> static final gate. F4 counters not exported, mempool WARNING no txid/rate limit, block counter double count. F5 soak unjudged never fails. F6 (master, existing) unsatisfied guard ref scripts never evaluated -> backlog (decoder change + history scans). Fixes dispatched to grok --yolo (grok-fix-e55-brief.md); then Opus re-review.
  - E55 re-review (Opus): APPROVE-WITH-NITS at ba9afc6ad (F1-F5 fixed; nits: benchmark/A1 tasks don't set -Dcardano.bean.validationCostProbe=true; no probe-on test; F5 --unjudged-max default unlimited + unused; branch-gate refusals uncounted; F6 backlog). Rollout stop signal: bean_phase2_*_refusals_total block counter > 0 on normal traffic. master moved to d027b11bd (wb-substitution landed: 04d82ebf0 + 2 follow-ups, another session) -> E55 rebased clean to 966dc2339; WIP AssetDictionaryComplexityTest parked in astra-epoch70/handoff-partial/a1/. Full suite running (e55-966dc2339). Next: ff master -> stage bundle from master -> ops BUNDLE -> reload (leader gap, r28 rollback) -> 24 h watch.
  - E55 suite 966dc2339: 21,622 tests / 26 failures = master baseline 24 + b127 (known flake) + W42Dev6ClosureGateTest.w42ClosureFoldsAValidEntryAndACollateralEntry: fixture's collateral entry is a SCRIPTLESS is_valid=false tx = ValidationTagMismatch (PassedUnexpectedly) upstream; E55 now correctly refuses -> fixture repair (failing script) + companion test, dispatched to grok (grok-fixture-brief.md).
- [queue] 2026-11-05 MASTER = 74b557992 (live merge + wb-substitution + E55 correctness fix: 21 commits + W42Dev6 fixture repair). Opus re-review APPROVE-WITH-NITS; suite 966dc2339 = master baseline + b127 flake + W42Dev6 (fixed in 74b557992, 27/27 related). live/round17 ff'd to master (deploy worktree bean-live-r1 now builds master). Staging bundle 74b557992 -> darwin-2; then ops BUNDLE + reload (leader gap; rollback r28 2d43f6401); 24 h watch with stop signal bean_phase2_*_refusals_total (block) > 0.
- [queue] OUTAGE 2026-11-05 08:06-~08:17Z: first master build 74b557992 reload; supervisor REFUSED to launch (free 4.8 GB < 8 GB guard). Fixed by removing 43 old bundle tarballs (+7 GB) and 15 old db/leios-prereload-* clones (+2 GB; kept 3 newest); JVM up 08:13:37 on 74b557992. ROOT: eb-txs.dat 54 GB growing ~13 GiB/day; uncertified-EB collection never ran ("waits for the from-genesis re-fold", no "collected" line ever) -> ~10 h to the guard, ~1 day to a full disk. URGENT Opus agent on fix/e34-ebtx-collection. Ops follow-ups: reload-generic must check free disk BEFORE stopping the old JVM; prune prereload clones/tarballs automatically (keep N).
- [queue] OUTAGE #2 2026-11-05 -> 2026-11-08 12:21Z: darwin-2 disk 100% full (eb-txs.dat 70.3 GB) -> ALL three producers (preview, preprod, leios) and both supervisors died. Recovery 11-08: removed ~80 unreferenced bundle dirs (323 MB each; list in ~/bean/pruned-bundles-20261108.txt; read-only JDK files need chmod u+w) -> 27 GB free; cleared stale locks (leios supervisor.lock pid 27208, supervise.pid 95824); restarted leios-supervisor + bean-supervise at 12:21Z: preview+preprod on b2f3930e1, leios on 74b557992. Remaining: 27 GB at ~13 GiB/day -> E34 fix (fix/e34-ebtx-collection 7f6b96ce2..85845ed89: collector frontier was the pruner's 0 floor; bounded lock-free rewrite; in-place drain; 10 GiB floor) needs Opus review + deploy within ~2 days; delete the 2 remaining db/leios-prereload-* clones (they pin eb-txs blocks so truncation frees nothing); stop reload-generic.sh cloning db (line 35 cp -cR) or keep 1; reload must check free disk before stopping the JVM. Retention (OWNER Q 11-08): uncertified EBs droppable once the announcing RB's child is settled (E34 fix rule); certified closures = chain history, kept like blocks (immutable LeiosDb upstream), retire with history truncation (EbTxStore.pruneBelow); certified share grows ~2-3 GB/day -> darwin-2 needs truncation or more disk.
  - 2026-11-08 OWNER: delete stale dirs -> removed preprod.aside/.wedged (Jul), bean-ab-*/bean-test-* (Jun), preprod-dlnew/fresh, dl1332/1333/1340, snapshot/snapshot-1329, w36-gate: free 26.8 -> 42.8 GB. Kept preprod-reseed-20260715 (bean-node.sh) and staging (leios-supervisor). OWNER: deploy E34 as soon as approved. Truncation answer: --history-retention (default archival) also truncates EBs (EbTxStore.pruneBelow, same horizon as ImmutableDb), but the from-genesis leios node rebuilds CertState from local blocks at boot -> needs a checkpoint path before truncation can be enabled there.
  - 2026-11-08 E34 DEPLOYED: master f84dcd188 (E34 4 commits + review F3 arm-after-genesis-replay + F4 stale-snapshot read; review-e34.md APPROVE-WITH-NITS; suite 21648 tests / 24 baseline failures, none new) live on darwin-2 leios at 22:30:41Z via ops 28aeb92 (tag darwin2-ops-20261108T223034Z, unsigned: gpg pinentry timeout, OWNER "skip the signing"). Drain at 22:36:44Z: 72.75 GB -> 30.78 GB, dropped 27,514 uncertified records in 228 s, no forge stall (forges at 31/17 ms during it), 0 closure misses, FATAL 0. Free 80.4 GB. Certified share is ~30.6 GB (estimate was 22-25). Flood running 18.3 tx/s accepted. Rollback 74b557992 only after merging any eb-txs.dat.drain. reload-generic.sh now in ops repo (pre-stop 12 GiB check, CLONE opt-in). Open E34 nits: F5 garbage ratio 0.25-0.5 (rewrite I/O ~9x garbage), F6 corrupt survivor stalls drain, F7 test gaps; certified growth needs history truncation on leios (from-genesis CertState replay blocks it; needs a checkpoint path).
  - 2026-11-09 DEPLOYED 9f26ea570 on darwin-2 leios 06:51:38Z (ops 1edbdec, tag darwin2-ops-20261109T065131Z): E34 nits F5 (garbage ratio default 0.25, property cardano.bean.ebTxs.compactGarbageRatio) / F6 (CRC-corrupt survivor skipped+counted) / F7 tests (Sonnet-implemented, Claude-reviewed) + OWNER settable header protocol minor -Dcardano.bean.forge.protocolMinor default 67 (fffd9b6ce; log shows "protocol 12.67"). Suite 21574 tests / 24 = baseline; NEW flake TierParityTest.regionTierAgreesWithBaseline (L3 region install, passes alone 31/31; load-sensitive) -> backlog. Reload lessons: run long reload runners under `caffeinate -dis` (laptop sleep killed ssh 2x); deploy.sh needs committed ops tree + unsigned tag env when pinentry times out.
- [done] 2026-11-09 08:30Z NOTIFY PIPELINE DEFAULT 64: master 193d9f5a6 (ff) makes -Dcardano.bean.leios.notifyPipelineDepth default 64 (absent/true/garbage=64; 0/1/false/negative=1; >100 clamps). Suite 21664 tests, 24 failures = baseline set. NOT deployed (live already sets 64 explicitly; no runtime change). NEXT at a later reload: drop the explicit -D line from the supervisor/profile. OPEN: 64 is a margin choice under upstream's 100, only depth measured; a per-minute window low-water gauge would show whether bursts exhaust it (instrument before trying 100).
- [queue] 2026-11-09 TRIAGE-24 (integration branch fix/triage-24, worktree ../bean-triage24): all 24 baseline failures diagnosed; none is a live accept/refuse bug. 8 fixture repairs (9d0d7581d) + 5 well-formedness kill-switch patches (6a0d9a1bb) Fable-approved and committed; closure doubles (4 patches) + probe e6e7d046e Fable-approved, to apply; rule-order fix 1f063f0e5 + banner 2f91f2854 under independent review. Backlog: (a) EbFoldingBlockSink.applyDecoded CON-4 else branch (~:1314) does not register an announcer whose predecode carries EB bodies; unreachable today (all originators use the 2-arg apply), harden by registering facts.announced() there too. (b) 44aaf87ec SCRIPT_WELL_FORMED graduation: no explicit owner sign-off found and no record of the full-history well-formedness rescan Fable asked for (decoder changed 10-23..25); rescan before relying on enforcement for mainnet. (c) j4: below W42 bean refuses redeemer tag 6 at decode, upstream decodes it; scoped to non-Leios Dijkstra, pinned by the owner's twin test.
- [ask] 2026-11-09 rc-2026w45 (analysis leios-w43/rc-2026w45-analysis.md): no MUST changes, no respin; SHOULD: w45 alias, no-EB-without-reachable-quorum gate, new adaptive-endorsements controller (shadow). Awaiting owner go for the behaviour changes.
- [done] 2026-11-09 09:40Z TRIAGE-24 merged: master b5dd6d653 (ff fix/triage-24), full suite 21676 tests / 0 failures. The 24-failure baseline is gone; any suite failure from now on is new.
- [queue] 2026-11-09 DEFECTS WAVE (OWNER: clear the roadmap before the rename, max concurrent Sonnet agents): DEFECTS.md split (done entries -> DEFECTS.done.md, both excluded via .git/info/exclude; backup claude/suite/DEFECTS.md.bak-20261109). 13 batch agents over ZD1-237 + C5/U1/F1-F6/M1-M8 (brief + id lists in claude/defects-wave/); PF1-129 skipped (perf, instrument first). Also running: Gate B always-counts SCRIPT_WELL_FORMED (OWNER decision 11-09), w45 alias + no-EB-without-quorum gate, w45 adaptive-endorsements controller (shadow), SCRIPT_WELL_FORMED history rescan, step 4b ops consolidation (no push; bean-ops-deploy untouched). Step 4c doc sweep after the code batches merge. Then: Opus/Fable reviews per batch (test-edit patches -> Fable), integrate on one branch, full suite, ff master. darwin-3 remote test slot failed (nix caches unreachable + Kotlin build-logic error); Gradle stays one-at-a-time locally.
- [done] 2026-11-09 SCRIPT_WELL_FORMED full-history rescan at master b5dd6d653 (darwin-5 farm, ndc-gate-scans.sh, MithrilHistoryDecodeScanMain -Dcardano.bean.scan.scriptWellFormed=true): preview 0..29520 4,838,749 blocks / 7,051,305 txs; preprod 0..6405 5,384,037 / 7,540,459; mainnet 0..9375 14,171,580 / 127,113,953 — 0 findings everywhere. Closes the missing re-scan behind the 44aaf87ec graduation. Summaries: darwin-5 ~/bean-farm/scans/ndcgate-<net>-b5dd6d65381c/scan-summary.json. NOTE: the defects wave adds further DECODER commits; the integrated sha needs its own scan before deploy.
- [done] 2026-11-09 23:40Z defects wave round 2 on master: ff to 59d3e605e (int/defects-wave = 14 batch branches + 9 Fable-approved test patches + master docs 9cf7ba95a). Full suite on aa05852d6: 22,126 tests / 0 failures. NOT deployed: deploy gates still owed (history scan of the integrated sha for the decoder commits; governance cross-epoch compare; snapshot digests node-1/darwin-2/preview; producer checkpoint resume). Round 3 (diffusion-diag 690955974 + widened relay4 patch, consensus-storage-plutus) next. Owner-decision pre-screen by 3 Fable reviewers running (claude/defects-wave/decisions/).
- [done] 2026-11-10 01:49-01:53Z darwin-2 PREVIEW + PREPROD -> master d6447bb9e (OWNER approved; ops 006178e + 6e8cc99, tags darwin2-ops-20261110T014858Z / T015242Z). Found first: preprod wedged since 2026-09-16 (b2f3930e1 NativeScriptDecoder CborException at slot 133902219; master decodes it, preprod scan of d6447bb9e clean) and ALL 40 opcerts expired (preview keyPeriod 96-102, preprod 88) -> neither network had forged for weeks; node-preview.log (Jun 30) is STALE, live preview log = ~/bean/node.log. Opcerts re-issued by Claude on darwin-2 (OWNER asked): selftest re-issue of BEAN1 at old params reproduced both live certs byte-identically; new dirs ~/bean/keys-preview-p984 (counter 1, = on-chain 0 + 1) and ~/bean/keys-preprod-p1069 (counter 2; JAVA5 counter 1, never forged on preprod); fresh KES keys; cold.skey read in place, never copied or printed. Cutover: supervisor stopped, SIGTERM by LISTEN pid, APFS db clones db/preview.pre-d6447bb9e-20261110T014910Z and /Users/angerman/db/preprod.pre-d6447bb9e-20261110T014910Z, BNP1 praos-nonce moved aside, supervisor restarted. First boot refused: master needs --shelley-genesis (K-KPARAM) -> official files (blake2b-256 preview 363498d1..., preprod 162d29c4...) at ~/bean/genesis/. Boot 01:52:43Z: 20/20 "opcert ok" on both, preprod folded past the 09-16 wedge. ROLLBACK: bean-node.sh BUNDLE b2f3930e1 + KEYS old dirs (old opcerts are expired anyway) + restore the db clones (master writes BNP2/MANIFEST v2). Relay push 149.248.207.x:4001/4002 drops ~60 ms after connect (pre-existing, also on b2f3930e1): open. Mithril preprod shadow NOT enabled (readiness: no preprod CTx/CDB stores, no --mithril-* flags, signer milestone S3.3 not started) -> after return.
- [done] 2026-11-10 02:01:38Z darwin-2 LEIOS: joint EB sweep ENDED (OWNER 11-10: certification falls with tx count; ours 75-88% below 2k txs, ~1% above 4k). Same bundle 9f26ea570; ops 41a58a5 (in 006178e/6e8cc99 deploys, tag darwin2-ops-20261110T020138Z) drops ebComposition/ebTxCountRange/ebClosureBytesRange/ebSelection, KEEPS ebMaxTxs=2000 (E32 cap; binds now that joint is off). Profile branch ops/sweep-end-profile ee72edd7f (+ Fable-approved ProducerProfileContractTest edit pending merge). Boot check: FATAL 0, live cmdline ebMaxTxs=2000, sweep flags gone, free 70 GB, eb-txs.dat 36.9 GB. Rollback: ops 1edbdec. Next: E45 adaptive-EB shadow read 24-48 h (standing approval to flip on criterion), then the ebPhaseTimers perf loop (branch followup/ebtimers). Reload-runner fix: final gap recheck 380 s (race with the 400 s loop check).
- [done] 2026-11-10 03:03-03:06Z RELAY-AUTH re-minted on darwin-2 (preview/preprod expired 2026-10-03 -> relay closed every producer session ~60 ms after connect, no diffusion: preview block 4842105 @127622502 never reached the chain; leios would have expired 2026-11-17). BEAN1 cold key, counter 2, expires 2027-03-10, self-test: cold secret derives cold.vkey + verifies the old certs. Old files kept as relay-creds/<net>/relay-auth.{skey,cert}.expired-20261110. preview+preprod restarted 03:03:47Z -> relay-egress UP 4001/4002; leios JVM reloaded 03:06Z (same bundle 9f26ea570, runner run-relayauth.sh) -> cert counter=2 loaded, egress 4003 UP, FATAL 0. Runbook calendar updated (bean-ops a38e71b). NEXT DUE: opcerts preview/preprod ~2027-02-05; node-1 opcert ~2027-02-05; relay-auth all three 2027-03-10.

## In-repo checklists (the previous root TODO.md)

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
