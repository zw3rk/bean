# Master remediation checklist — every known open item

Generated 2026-09-24 from `2026-09-21-full-codebase-adversarial-review.md` (both of its inventories)
merged with `2026-09-23-remediation-checklist.md` and the items found since.

**Why this file exists.** The 09-23 checklist carries 56 of the review's ~112 findings, asserts 16 P4
items it never lists, drops the fix state of six closed ones, and produced at least one remediation
step that would have been dead code (L-RSS → `requireTransactionCaps`, which has no Conway caller).
Working it top-down silently skips ten open High findings. This file is the complete set; the 09-23
checklist remains useful for the per-item remediation prose it does carry.

**Status column** from the review: `C` confirmed at source, `C/P` confirmed mechanism with one
plausible link, `P` plausible. Severity is the review's, except where a later pass corrected it
(noted inline).

---

## Fixed (this session)

- [x] **K-VRFBIND** — Critical — header VRF key never bound to the registered `vrfKeyHash` — `fa5481c24`
- [x] **L-CERT** — Critical — certified EB folded on the header bit alone — `964a9fe52` + `ba51f1742`; residual **L-CERTFOLLOW** below
- [x] **MI-STMIDX** — Critical (re-graded from Med-High) — STM lottery index lower bound absent — `af802b4c7`
- [x] **MI-ARCHLINK** — High — archive extraction through a pre-planted directory symlink, destructive via `deleteIfExists` — `ec6452e2c`
- [x] **L-RSS / RUL-03** — CONSENSUS-CRITICAL (filed Med-High) — `maxRefScriptSizePerTx` unenforced — `22f6c661d`; residual **RUL-81** below
- [x] **M-ISVALID** — High — peer-controlled wire `is_valid` stored and forged into `invalid_transactions` — `f91ecfea0`. The owner decision it was blocked on is RESOLVED: the `ScriptValidityTagTest` characterization test, which asserted the defect as an expectation, was inverted with approval.

## Fixed earlier, with residuals that are still open

- [x] **L-VOTE** — `d2e08f133` — complete, no residual
- [x] **L-GOV** — `7f26c82f2` — residual **K-GOVGUARD**
- [x] **L-GB** — `30399b0f1` + `91ade5874` (UTxO axis) — residuals **L-PARTIAL**, reward overlay
- [x] **L-W35** — `ef54ebd75` — residual **D-IDXRANGE**
- [x] **L-SLOT** — `91ade5874` — residual **R-GATEBSLOT**
- [x] **M-BATCH** — `281477e7d` — residual **M-BATCH2**
- [x] **L-FEE** — both residuals closed: **L-FEE-DJ** (`393d76b5e`) and **L-EXU** (`2e8d1712e`). (was: PARTIAL)
- [x] **L-RAT** — residual **L-ENACT2** closed (`b336adcce` + RatifyMonitor path `e4e046972`). (was: PARTIAL)
- [x] **N-TXS** — residual **L-BODY10S** closed (`5f1fd9541`). (was: PARTIAL)

---


## High — from the review's prioritized register (17)

- [x] **M-ISVALID** — High — `C` — **FIXED `f91ecfea0`** (ledger-conway 1606/0; owner-approved inversion of the `ScriptValidityTagTest` characterization test) — Peer-controlled wire `is_valid` stored and forged verbatim into `invalid_transactions`  
      _ledger-conway / consensus · activation: default, any peer_  
      Admission refuses `is_valid=false` unconditionally (it was behind the default-off
      `cardano.bean.script-plan.enforce` gate) and derives the stored validity locally; `add(Tx)`
      owes the same invariant; `Mempool.Tx.toRawTx()` yields no forge input for a transaction not
      locally established valid, which is the fail-closed backstop at the one boundary every forge
      path crosses. `BlockForge.body` is deliberately unchanged — it is an encoder and the Dijkstra
      w35/w36 round-trip depends on it honouring `RawTx.valid()`.  
      **Owner decision outstanding:** `ScriptValidityTagTest.standaloneFalseIsRejectedOnlyWhenOwnerGateIsEnabled`
      asserts the pre-fix behaviour (gate cleared ⇒ Accepted) and now fails. It was not edited;
      renaming it and inverting that assertion is a deliberate change to a test's meaning.
- [x] **M-FORGEDEP** — High— `C` — **FIXED `f0e62aca5`** — withholdDescendantsOfWithheld runs after every pre-pack filter and before both packing and the EB overflow split. The review's suggested fix alone was incomplete: ebOverflowShare would still have put the orphaned child into bean's own EB — Forge dependency oracle receives the *filtered* snapshot; a child of a TTL- or EB-reserved parent is packed → `BadInputsUTxO`  
      _node-app / ledger-conway · activation: default (TTL); Leios producer (EB)_
- [x] **K-KPARAM** — High — `C` — **FIXED `e4a4597be`** (k now from genesis; owner decision: fails closed for EVERY network, see the blocking deploy item) — k compiled to 2160; magic-164 k = 108, Preview 432 → 20× / 5× over-deep rollback, no deep-fork ban  
      _consensus / node-app · activation: default, non-mainnet_
- [x] **F-P2MULTI** — High— `C` — **FIXED `1bbd5ea63`** — the --peers gate now evaluates phase-2 against the ancestor state, block by block; the banner now states per row what the multi-peer path actually does. Default stays MONITOR (no enforce flip). See the blocking pre-deploy latency item — Phase-2 never evaluated on `--peers`; banner prints `phase-2 : follow enforce (halts)`; caveat vanishes when the ledger gate is armed  
      _node-app · activation: default `--peers`_
- [x] **L-REFUND** — High — `C` — **FIXED `7137663f3` + `989c101`** (ledger-conway 1635/0, consensus 674/0, node-app 2725/0, ledger-dijkstra 196/0; owner-approved magnitude repair of the `ar04` cross-tx refund fixture in `243541a90`) — Cross-tx `unreg_cert` refund credited unbounded to value conservation → arbitrary mint in bean's view  
      _ledger-conway · activation: default_  
      The refund rule is now two-tier: compare against the **recorded** deposit where the
      projection names it (upstream's `checkInvalidRefund`, exact), else against the
      protocol parameter (the bound). The projection already existed — `CertState`'s
      `stakeDeposits`/`drepDeposits`, seeded from the snapshot's `DState` accounts via
      `SnapshotLoader.loadAccountDeposits` → `LedgerState.seedStakeDeposits` and folded from
      followed certs — but `LedgerStateTracker.certStateForValidation`, which `FullNodeMain`
      wires into BOTH hot paths, flattened every deposit to a `0L` membership marker on the
      way out. The bound alone was wrong in both directions: it passed an under-parameter
      refund no account had deposited, and it false-rejected the chain-valid deregistration a
      governance DECREASE leaves behind. The fallback is retained deliberately — an
      unconditional "no record ⇒ reject" is the #156 wedge class, strictly worse than the
      bound — and "registered, amount unknown" is carried as `CertState.DEPOSIT_UNKNOWN`,
      not `0L`, which would read as "deposited nothing" and reject every honest refund.
      Residual, not fixed here: the snapshot carries DRep deposits (`DRepState`'s
      `drepDeposit`) but `SnapshotGovStateLoader` skips the field, so after a snapshot boot
      every pre-snapshot DRep falls to the bound. Safe, just not yet exact.
- [x] **L-COLW** — High — `C` — **FIXED `6dba1a688` + `f1d2c6dde`** (ledger-conway 1614/0; also fixed an opposite-direction bug — Dijkstra was demanding witnesses for REFERENCE inputs) — Collateral inputs contribute no vkey-witness need unless the *Byron* bootstrap gate is on  
      _ledger-conway · activation: default_
- [x] **L-PPFREEZE** — High — `C` — **FIXED `b88316704`** (StakeSnapshot now freezes poolParams; checkpoint v6→v7, older blobs still decode so no wipe; ledger-conway 1621/0, node-app 2725/0) — Rewards computed from *live* pool params, not the frozen `go` snapshot's  
      _ledger-conway · activation: default; every pool re-registration_
- [x] **P-CTXERR** — High — `C` — **FIXED `29b50e8b9`** (typed ContextError channel; era-gated per cardano-ledger — Alonzo drops Byron, Babbage restricts, Conway drops the refscript restriction; ledger-conway 1629/0, plutus-uplc 1522/0, ConformanceTest 999/0 unchanged) — V1 ScriptContext translation fabricates (inline datum / ref script / ref input / Byron output) where the reference fails the tx  
      _ledger-conway · activation: default; V1, Byron any version_
- [x] **P-FORCE** — High — `C` — **FIXED `ade0e776d`** (merged `b28a07083`; plutus-uplc 1522/0, ConformanceTest 999/999 unchanged, independently re-verified) — Builtin over-force / under-apply errors deferred to saturation or halt; a discarded mis-forced builtin succeeds  
      _plutus-uplc · activation: default, all versions_
- [x] **P-DATACOST** — High — `C` — **FIXED `1ba501bb6`** (per-model read-mask: a size no cost function reads is never computed; charge byte-identical, proven by a mask-soundness sweep over every builtin of every variant; measured 4210 µs → 1.8 µs per `unConstrData` costing on a 1.1 KB / 300-deep Data; plutus-uplc 1529/0, ConformanceTest 999/0 unchanged) — Constant-cost Data builtins do an unbudgeted O(bytes×depth) re-decoding walk  
      _plutus-uplc · activation: default; mempool + follow_
- [x] **D-BVEC** — High— `C` — **FIXED `41867a445` + `2262fe284`** — StrictBlockVectorCheck is now unconditional (b==w, aux/invalid indices in range), per Alonzo BlockBody/Internal.hs:220-244; owner-approved inversion of 3 StrictBlockVectorCheckTest asserts and h06, plus 24 synthetic fixtures that carried N bodies and 0 witness sets. Real-chain guard 7/0 throughout — Segregated body vectors not length-checked; short witness vector padded with an empty set  
      _ledger-conway · activation: default follow_
- [x] **D-AUX** — High— `C` — **FIXED `d4bce74e9`** — block path now enforces the aux-data hash binding; the 64-byte metadatum bound is gated to PV>2, because at PV2 an over-long leaf is canonical Shelley history — `auxiliary_data_hash` and metadatum bounds enforced only in the mempool, never on the block path  
      _ledger-conway · activation: default follow / Gate B_
- [x] **N-SINK** — High— `C` — **FIXED `636358d78`** — inbound reassembly bounded per bearer; loopback deliberately not per-source capped (all ~23 real peers arrive as 127.0.0.1 via the reverse SSH forward) — ~119 MiB never-drained mux reassembly per inbound connection; per-IP cap waived for the loopback forward  
      _network-mux / network-protocols · activation: inbound public N2N_
- [x] **N-PROMO** — **FIXED (producer half) `623d8f453`, merged `6ff0dbc82`.** The relay's pre-auth link was confirmed in bean-ops `RelayUpstreamListener.serve` (current checkout, NOT the deployed revision). Bean starts initiators (protocol 4, KeepAlive, block push) only after the first relay message outside {HANDSHAKE, RELAY_UPSTREAM_AUTH}; no promotion within 30 s → re-dial with zero protocol-4 sends. DEPLOY GATE: confirm the deployed relay sends post-auth traffic promptly, else bean re-dials forever and sends no votes. Relay follow-ups: pin the contract with a bean-ops test; auth timeout overlaps the RELAY-7 preemption wait; adopt `PRE_AUTH_PROTOCOLS`. (was: High — `C/P` — Producer sends `MsgInit` on protocol 4 before the relay can promote its allowlist — the recorded mux-4 kill  
      _node-diffusion · activation: relay backhaul_
- [!] **L-VOTEID** — High — `C` — **BLOCKED ON A FRESH FIXTURE** (regression committed, `ff64d2138`; fix is 2 hunks, measured and reverted). Owner 2026-10-01: measure, then apply. WS60 re-measure: the magic-164 fixture's `beanStake` column is a frozen 2026-07-15 log literal from a chain since respun twice, so no σ fix can move it; on it the fail-closed fix loses 5 of 30 signers (seats 26,33,35,36,37; 63.95% < τ), with exact σ it loses 0 (76.13%, cert verifies). Applying also breaks 6 existing tests (owner approval needed). **Owner 2026-10-01: offline replay** — the current build syncs magic-164 from genesis locally (follow-only, from the public Leios relay; the darwin-2 copy ran at ~0.7 MB/s on the producers' uplink and was stopped), verifies every on-chain cert under bean's committee, counts signers lost under fail-closed, and builds a small committed fixture (also the L-CERT-C4 fixture). Fix applied only if 0 lost; the 6 test edits need separate approval. WS72 (`reports/WS60.md`, `reports/WS72.md`) — `voter_id` unauthenticated; recovery scan accepts a re-stamped vote → invalid cert or suppressed own certification  
      _consensus/leios · activation: magic-164, any peer_
- [x] **L-VFLOOD** — **FIXED `545612bfc` + `0acd830d1` + `c7491aa91` + `c8be9c7c7`, merged `08b8de836`.** Recovery scan split at the final exponentiation: one pairing per vote plus GT equality per key. Independent crypto review SATISFIED; `validG1` is the load-bearing guard, `validG2` defence in depth. (was: High — `C` — O(committee) BLS pairings per junk vote; 65 536 per message; on the drain thread under the RB monitor  
      _consensus / network-protocols · activation: magic-164, any peer_
- [x] **L-GOVPARAM** — **FIXED `f9eab6a77`, merged `08b8de836`** — Leios parameters follow enacted changes per epoch. (was: High — `C` — Leios params (committee size, τ, EB limits) read once from the genesis file; enacted changes ignored  
      _node-app · activation: magic-164_

## Medium-High — from the review's prioritized register (15)

- [x] **L-EXU** — Med-High— `C` — **FIXED `2e8d1712e`** — requireExUnits hoisted above requireMinFee AND the minimum computed in BigInteger; the reorder alone is insufficient because maxTxExUnits is unset on tool params and requireFeeAndSize runs no cap. Also fixed the same escape in the tiered ref-script term — **New in bb245a21f:** block path prices ex-units before capping → `ArithmeticException` escapes (single-peer wedge) or negative minFee  
      _ledger-conway · activation: default; SPO block_
- [x] **L-FEE-DJ** — **FIXED `393d76b5e`, merged `47d428c9e` (green 9,374)** — both Dijkstra sites price execution units from the witness set, as upstream `getConwayMinFeeTx`. (was: Med-High — `C` — L-FEE not applied on the Dijkstra path (Gate B): 2-arg `requireFeeAndSize` prices no script term  )
      _ledger-dijkstra · activation: magic-164_
- [x] **L-ENACT2** — **FIXED `b336adcce`, merged `d8ce43bcf` (green 9,535)** — the computed outcome is persisted before fan-out and replayed to every consumer on retry; N2C-served pparams written last. RatifyMonitor opt-in path + mempool protocol-major seeding in progress on `fix/drep-deposits`. (was: Med-High — `C` — L-RAT retry no-ops after a partial fan-out; validator/mempool stay on stale pparams, boundary marked done  )
      _node-app · activation: default, snapshot boot_
- [x] **L-PRET** — Med-High— `C` — **FIXED `f639d1353`** — and the review's pparam index is WRONG: it says key 8, but 8 is nOpt and eMax is 7 (SnapshotLoader:329-331). Key 8 would have bounded retirement against the desired-pool-count (500 on mainnet) instead of eMax (18) — Pool-retirement epoch bound never validated; `ProtocolParams` has no `eMax`  
      _ledger-conway · activation: default_
- [x] **L-RWPP** — Med-High— `C` — **FIXED `87fa4fb3c`** — reward params staged by the epoch they take effect: a change enacted entering E first reaches the reward update at E+1→E+2, matching upstream prevPParams. Checkpoint reconciled with L-CKPT into ONE v8 (round-trip test proves both extensions; v2–v7 still load; a v7-labelled stream with the new entry is refused) — ρ/τ/a₀/nOpt frozen at boot; no enact sink refreshes them  
      _ledger-conway / node-app · activation: default; latent until enacted_
- [x] **L-RATFRZ** — Med-High— `C` — **FIXED `ad1616ed3`** — worse than reported: a snapshot boot started with an EMPTY registered-DRep set, so every pre-snapshot DRep was missing from the live distribution. Seeded from VState; the monitor can under-ratify but not over-ratify — Live RATIFY tallies a live DRep distribution against a snapshot-frozen electorate; unknown DRep = expired; feeds deposit return → σ  
      _ledger-conway / node-app · activation: default, snapshot boot_
- [~] **D-BSIZE** — Med-High — `C` — **COMPARAND FOUND (WS63) `bc21bf0f4`, fast-forwarded (stack suite 10,151/0): the declared size is the length of the bytes `block_body_hash` commits to — summed verbatim segments (segregated), or for a non-segregated Dijkstra body the received bytes if they hash to the header, else the definite rewrite (upstream `blockBodySize` over the same `MemoBytes` it hashes: `Shelley/Rules/Bbody.hs:251-273` at `a8202cd7f3` and `d93c6546`, `Dijkstra/BlockBody/Internal.hs:118-119`). Equal to declared on all 28 Shelley-family repo fixture blocks and 6,213 real blocks (4,014 magic-164, 1,081 mainnet, 963 preprod, 155 preview); received length fails rb-67555, definite length fails 1,120/4,014 magic-164. COUNT-ONLY `MonitoredRule.BLOCK_BODY_SIZE` (`-Dcardano.bean.blockBodySize.blockEnforce`, default off) at the `--target` and multi-peer fetch boundaries. Enforcing it is a separate owner decision (the deferred-rules banner test must change then).** Earlier: **PARTIAL `e57e82268`**: ceiling now binds the ACTUAL body, closing the under-declaration bypass. The finding's `declared == summed segments` half is FALSIFIED by real fixtures (rb-67555 declares 66007 vs a 66006-byte body) and stays OPEN — shipping it would wedge magic-164. — Declared `block_body_size` never compared with the actual body (`WrongBlockBodySizeBBODY` absent)  
      _network-protocols · activation: default follow_
- [x] **D-HDRARITY** — **FIXED `396d9e205` (+ owner-approved fixture update `1b48a389f`: #119 tests moved to 12-field headers), merged `940977d77` (green 9,518)** — both live header decoders enforce every array arity (header 2, vrf_cert 2, ocert 4, protocol_version 2, header_body 10|12, ns8 pair), the union of cardano-ledger and ouroboros-consensus-leios; all real header/block fixtures still decode. (was: Med-High — `C/P` — Live header decoder discards every array arity; bean's own `PraosHeader` rejects the same bytes  )
      _network-protocols / consensus · activation: default follow_
- [x] **D-POP** — **FIXED `e298bdc9c` + `59ba66094` + review changes `9007d0da2`, merged `d02b46d87` (green 9,518)** — one shared rule verifies the tag-19 PoP at admission, block apply (chain-valid only, as upstream CERT under Phase2Valid) and Gate B; verifier resolved and self-tested at boot. Independent crypto review: SATISFIED-WITH-CHANGES (applied). No network decodes tag 19 yet (cardano-ledger #6048 open). (was: Med-High — `C` — Tag-19 PoP verified only in Gate B; mempool and block apply store the key unverified; javadocs claim otherwise  )
      _ledger-conway / node-app · activation: magic-164_
- [x] **L-POPDST** — **FIXED `2e5db21e6`, merged `d02b46d87`** — verify under `LeiosPopDst.forPrototype(active)`; W36/W38/W38a pins traced to cardano-base `fbfb3f05` (POP_SUITE). Independent crypto review: SATISFIED; confirmed empirically by third-party nodes seating our POP_SUITE-proved pools. (was: Med-High — `C` — Gate B PoP rule resolves the DST from a property defaulting to `SIGNING_SUITE`; W36 committee uses `POP_SUITE`  )
      _crypto / node-app · activation: magic-164 unless `-D…pop.dst=pop`_
- [x] **L-BODY10S** — Med-High— `C` — **FIXED `5f1fd9541`** — the standing thread's EB body fetch is budgeted — Standing notify thread still blocks 10 s on `fetchBlockOrNull` (N-TXS not closed)  
      _network-protocols · activation: magic-164_
- [x] **S-IMM-CRC** — Med-High — `C` — **FIXED** (verify-on-first-read with a per-entry latch; per-read cost measured at 10-30x the read it guards) — ImmutableDb has no content integrity; the index hash is never checked against the bytes; restart replay trusts it  
      _storage · activation: default; media fault_
- [x] **S-IMM-DIRSYNC** — Med-High— `C/P` — **FIXED `f3ca13ba9`** — the directory naming a new segment is fsynced — New segment never directory-fsynced → `durableTip` (the overlay-checkpoint clamp) over-promises by one segment  
      _storage · activation: default; crash_
- [x] **S-IMM-ENOSPC** — Med-High— `C` — **FIXED `8fa4914f3`** — a failed append's partial record is truncated; the tail heals only once the open is accepted — Failed append leaves an untruncated partial record; scan heals in place before continuity checks → unopenable store  
      _storage · activation: default; disk full_
- [x] **C-KESOC** — **FIXED `a62769160`, merged `cf205b766` (green 9,448 on `798fb72d8`)** — `PoolKeys.loadForForging` checks kes vkey == op-cert hot key and the cold signature; a bad pool is disabled loudly. 54/54 local key sets accepted (independent OpenSSL check agrees). DEPLOY: check darwin-2 keys before rollout. (was: Med-High — `C` — `PoolKeys.loadFrom` never checks `kes.skey` ↔ op-cert hot key nor the op-cert cold signature → silent 100 % orphans  )
      _node-app · activation: default producer_

## Medium — from the review's prioritized register (21)

- [x] **K-FPARAM** — **FIXED `c3818e9ce`, merged `cf205b766`** — one genesis `PraosParams` feeds validators, schedule and forge; wiring asserts validator-f == forge-f. Also fixed a live split: the forge used `fromDouble(0.05)` ≠ exactly 1/20. (was: Medium — `C` — f = 1/20 hardcoded on the multi-peer validator; forge reads genesis  )
      _node-app · activation: latent (all nets 0.05)_
- [x] **K-ETASWALLOW** — **FIXED `a6c2921fc`, merged `cf205b766`** — fold failures are counted holes; η for later epochs is vetoed until a refold heals; count-and-veto chosen over rethrow (a rethrow would wedge the all-or-nothing sink). (was: Medium — `C` — From-genesis η engine swallows a fold failure; block stays adopted, VRF contribution lost  )
      _node-app · activation: magic-164 producer_
- [x] **F-SINKROLL** — Medium— `C` — **FIXED `2e51e33fb`** — fanOutContained runs every child then rethrows the first fault with the rest suppressed; the coordinator still sees the failure and still rolls the chain store back — `CompositeBlockSink.rollbackTo/begin/endReorgBatch` fan out with no containment (unlike `applyBlock`)  
      _consensus · activation: structural_
- [x] **N-BFPRE** — Medium— `C` — **FIXED `2efc59eda`** — range preflight from headers and an index probe, never from bodies — BlockFetch preflight reads up to 4096 bodies / 8 MiB then answers `MsgNoBlocks`  
      _network-protocols · activation: inbound N2N_
- [x] **N-ACCLOG** — Medium — `C` — **FIXED `0c7d4140c`** — One unthrottled WARNING per refused connection, pre-handshake (disk-full precedent)  
      _network-protocols · activation: inbound_
- [x] **D-IDXRANGE** — Medium— `C` — **FIXED `2e21cc019`** — invalid_transactions range-checked against the body count; bean keeps its wider Word32 read and adds only the range check. Also corrected a wrong comment claiming refusing 65536 was stricter than the node (upstream reads Word16 and fails on it outright) — `invalid_transactions` indices never range-checked; out-of-range = every tx valid  
      _ledger-conway · activation: W35 / segwit follow_
- [x] **D-REFTYPE** — **FIXED `2bcdbe1f4`, merged `940977d77`** — `readSmallTag` with per-site bounds grounded in upstream (script_ref type, era Word8, Byron tag, cost-model language, pparam keys, snapshot tags, DRep key); in-range values unchanged. (was: Medium — `C` — `script_ref` type and block/header era discriminants still `(int) readUInt()` (L-W35 class, every block)  )
      _ledger-conway / network-protocols · activation: every block_
- [x] **D-TXOUT** — Medium— `C` — **FIXED `75688e411`** — required keys 0/1 and unknown-key reject, per Babbage TxOut.hs; [coin,{}] still decodes as ada (the #156-class shape) — Babbage TxOut decoded as an open map; no required keys; unknown keys skipped  
      _ledger-conway · activation: mempool / forge / EB_
- [x] **L-KEYREG1ST** — Medium— `C` — **FIXED `1e867405f`** — tool refuses (exit 3) a rotation pair unless --pubkey names the key; runbook updated `6e5bb3924` — Registration tool registers the FIRST envelope; runbook orders `[previous, current]`  
      _node-app · activation: operator_
- [x] **L-ENVREGEX** — Medium— `C` — **FIXED `c7c24dbd5`** — envelopes parsed as JSON; a malformed member now fails the load, which the runbook had claimed all along — A malformed envelope is silently skipped by the regex loader; the documented all-must-load contract is false  
      _node-app · activation: operator_
- [x] **L-EBMEM** — Medium— `C` — **FIXED `133469240`** — relay EB store bounded by bytes, not only count — `LeiosRelayStore` retention is count-only (8192 × up to 1 MB)  
      _network-protocols · activation: magic-164 relay_
- [x] **S-EBTX-GROW** — **FIXED `695d30cd2`, merged `611d49ba2` (green 9,616)** — certified EBs are marked during folding; a 5-min collector drops unmarked EBs below min(settled tip, UTxO fold point) under every retention (upstream w38 vol/imm split). Disarmed after restart until the from-genesis replay completes; snapshot-started Leios nodes keep everything. Disk saving on darwin-2 unmeasured — watch `🧹 eb-txs: collected`. (was: Medium — `C` — `eb-txs` sidecar unbounded under the default archival retention; its doc says otherwise  )
      _node-app / storage · activation: default Leios node_
- [x] **S-LSM-COMPACT-HEAP** — Medium— `C` — **FIXED `3047fa6e9`** — compaction streams its already-sorted merge instead of buffering every index record — Compaction materialises every index record on heap on the fold thread although the input is sorted  
      _storage · activation: from-genesis; latent cliff_
- [x] **S-LSM-TRUNCATE** — Medium— `C` — **FIXED `b72bad8e7`** — a failed run delete during truncate can no longer wedge every later flush — `truncate()` rewinds `nextRunSeq` before deleting; an IO error wedges every later flush  
      _storage · activation: reset path_
- [x] **S-IMM-FSYNCERR** — Medium— `P` — **FIXED `a66f425f9`** — a failed segment fsync is fatal for durability — Failed segment fsync retried then believed; `durableTip` advances over dropped pages  
      _storage · activation: fsync error_
- [x] **C-KESGEN** — **FIXED `c3818e9ce`, merged `cf205b766`** — `PraosParams` reads slotsPerKESPeriod/maxKESEvolutions from genesis, fails closed. (was: Medium — `C` — `slotsPerKESPeriod`/`maxKESEvolutions` compiled (129 600 / 62); devnet genesis says 60  )
      _node-app · activation: non-public nets_
- [x] **L-GOVPRUNE** — Medium— `C` — **FIXED `bb2c5c346`** — GovState prunes per upstream proposalsApplyEnactment, rollback-safe. Before this an enacted TreasuryWithdrawals could be ratified AGAIN at every boundary — Live `GovState` never drops enacted/expired proposals; post-snapshot proposals never expire  
      _ledger-conway / node-app · activation: default snapshot boot_
- [x] **L-PLEDGE** — Medium— `C` — **FIXED `481e04329`** — and the review points at the wrong file: there is NO comparison in StakeDelegationCerts, only the decode. The signed comparison is Rewards.poolPotExact:197, plus a SECOND unnamed one in optimalRewardExact. The decode was deliberately NOT range-checked: coin is a CDDL uint and upstream decodes Word64→Integer, so a check there would false-reject a canonical block — Pledge decoded unranged, compared signed → `2^64−1` pledge paid full rewards  
      _ledger-conway · activation: default_
- [x] **P-CASECONST** — Medium — `P` → **CONFIRMED** — **FIXED `c73ba65be`** (upstream installs `unavailableCaserBuiltin` below `vanRossemPV` for V1/V2/V3 alike, so the gate keys on the semantics variant: available iff D or E; default stays E so the corpus's 26 `term/constant-case` cases are untouched; plutus-uplc 1533/0, ConformanceTest 999/0 unchanged) — `case` on a builtin constant gated by UPLC version only, no PV/variant gate  
      _plutus-uplc · activation: V3 PV9–10_
- [x] **P-LISTMEM** — Medium — `P` → **NOT A BUG, no change** (`ExMemoryUsage.hs` @ `252301c`: `instance ExMemoryUsage [a]` — no element constraint — walks the spine in batches of 100 and flattens to `length xs`; `ListCostedByLength` does not exist at this pin; `instance ExMemoryUsage (Vector a) = Vector.length`. bean's `elems.size()` is already correct and the proposed `listToArray` override would have been a consensus divergence. Guarded by `Regression_p_listmem_list_measure_is_length_not_sum`, which uses multi-word elements — the corpus's two `listToArray` cases use nine 1-word ints, where sum and length coincide.) — List size measure is element count, not sum (`listToArray`)  
      _plutus-uplc · activation: V3 PV11_
- [x] **O-PEERS** — Medium— `C` — **FIXED `3d114357a`** — /peers loopback-only by default, 403 off-box; opt in with --peers-expose (a CLI flag, so the -D ratchet is untouched) — `/peers` inherits `--metrics-bind`; an off-box metrics deployment silently exposes producer topology, unauthenticated  
      _node-app · activation: off-box metrics_

## Low-Medium / Low — from the review's prioritized register (24)

- [x] **K-GOVGUARD** — Low-Med— `C` — **FIXED `58376b6b7`** — LedgerStateTracker's DEF-3 guard mirrored verbatim (`slot == current && !point.equals(current)` throws). The three G1 re-delivery tolerance cases passed before AND after, which is the point — `GovernanceTracker` idempotency guard is slot-only  
      _consensus · activation: same-slot fork_
- [x] **K-COMPOSITE3** — Low-Med— `C` — **FIXED `b8d862489`** — the 3-arg applyBlock and applyCertifiedBlock now share applyAtomically, inheriting the A1/STATE-01 reverse rewind verbatim — `CompositeBlockSink` does not override 3-arg `applyBlock` / `applyCertifiedBlock` (decorator contract)  
      _consensus · activation: latent_
- [x] **K-OBSOLETE** — **FIXED `63c0c7c36`, merged `611d49ba2` (green 9,616)** — supported max = `Era.highestForgeableProtocolMajor()` (12); accept-side ObsoleteNode halt on the ENACTED major, as upstream `envelopeCheck`. Residual: from-genesis nodes (magic-164) serve no enacted pparams, so no accept-side halt there. (was: Low-Med — `C` — `MAX_SUPPORTED_PROTOCOL_MAJOR = 11` while forging 12; no accept-side ObsoleteNode halt  )
      _node-app · activation: —_
- [x] **F-SNAPWARN** — **FIXED (banner) `3f93e12ed`, merged `611d49ba2` (green 9,616)** — posture banner `snapshot :` row + `⚠ SNAPSHOT` line on an unverified public snapshot. Boot policy unchanged (WARN_ONLY for public followers, STRICT opt-in); flip once `make snapshot` always persists the Mithril manifest. (was: Low-Med — `C` — Non-producer public followers boot `WARN_ONLY` snapshot verification; no banner row  )
      _node-app · activation: default follower_
- [x] **F-TARGETSIZE** — Low— `C` — **FIXED `d789f10d2`** — --target path now derives the live maxBlockBodySize — `--target` path passes `maxBlockBodySize = 0` (check disabled)  
      _node-app · activation: `--target`_
- [x] **F-DEFERRED** — Low— `C` — **FIXED `67e46007c`** — derivable from a live Posture instead of a hand list, so armed rules drop out on their own — `DeferredRules.CURRENT` stale in both directions  
      _node-app · activation: —_
- [x] **F-TICK** — **CONFIRMED + FIXED `e24646224`, merged `611d49ba2` (green 9,616)** — worse than reported: peer `flush()` also contends. One tick spends at most one fetch budget; fast refusals still fall through. (was: Low — `P` — Same-tick candidate fall-through multiplies the 4 s fetch budget under `selectionMonitor`  )
      _node-app · activation: many stalled peers_
- [x] **N-PXSPOOF** — Low-Med— `C` — **FIXED `aa59d13ab`** — a PROXY header is believed only from a trusted forwarder — PROXY header parsed on every inbound socket when `--expect-proxy-header` is on; label spoofable  
      _network-protocols · activation: default off_
- [x] **D-ENV** — **FIXED `4fdbed7b1`, merged `940977d77`** — `StandaloneTxEnvelope`/`UtxoBlockDiff` read `is_valid` by token (`peekTokenType` as upstream). `ConwayTx` half kept rejecting by owner decision → D-ENV-CONWAYTX. (was: Low-Med — `C` — Indefinite-length tx envelope mis-read two ways (`ConwayTx` rejects; `StandaloneTxEnvelope` reads `is_valid=true`)  )
      _ledger-conway / consensus · activation: tx wire_
- [x] **D-BODYREQ** — Low-Med— `C` — **FIXED `0e1375c24`** — required body keys 0/1/2 in every era, fee dropped for Dijkstra SSubTx; owner-approved repair of 82 fixtures via 66 shared-builder sites, adding exactly the values the old decoder defaulted so every body decodes to the same tx — `transaction_body` has no required-key check (0/1/2)  
      _ledger-conway · activation: mempool / EB_
- [x] **M-PACKQ** — Low-Med— `P` — **FIXED `4cc6efd94` — MEASURED, finding CONFIRMED not retracted.** JMH harness (default-off) at deployed maxBlockBodySize: allocation per pack went 4.35 GB → 76.7 MB at 10k mempool depth and 22.0 GB → 105.0 MB at 50k. The 250-candidate control row is unchanged (60 B of 44 MB), proving the removed work was exactly the non-fitting re-encodes. Residual 44 MB at a full block is the per-accepted-tx re-encode doubled by BlockBody's defensive clone — structural, not depth-dependent, left alone — `BlockPacker` re-encodes the whole body per candidate, no early exit (instrument first)  
      _consensus · activation: deep mempool_
- [x] **M-BATCH2** — **FIXED `78452c0db`, merged `611d49ba2` (green 9,616)** — batch catch null-poisons the spent union, advances `pendingMaxSlot`, clears `pendingTip` (second gap: a lone undecodable block skipped the prune). (was: Low — `C` — Undecodable block inside a batch does not `null`-poison the spent union  )
      _node-app · activation: R1 armed_
- [x] **M-HASTX** — Low-Med— `C` — **FIXED `0473880de`** — lock-free key-set mirror; deliberately not copied in refreshForgeSnapshot, where a Set.copyOf would reintroduce the O(mempool) copy PERF-10 removed — `hasTx` takes the mempool monitor per announced txid (the convoy `sizeLockFree` removed)  
      _ledger-conway · activation: inbound peers_
- [x] **S-LSM-RUNCRC** — Low-Med— `C` — **FIXED `045494c30`** — run index and manifest are checksummed — LSM run files and MANIFEST carry no checksum (acknowledged in-code)  
      _storage · activation: media fault_
- [x] **S-UTXO-STAGE** — Low-Med— `C` — **FIXED `c68693249`** — fold first, then drain volatilePoints/recordFoldedUndo, the order MultiForkUtxoSink.persistUpTo already used. Red exposed that a single transient flush failure PERMANENTLY disabled durable settling — Overlay bookkeeping mutated before the failure-capable flush  
      _consensus · activation: flush error_
- [x] **S-IMM-FORCEORDER** — Low— `C` — **FIXED `088d428c6`** — older dirty segments forced before the new record — Forced append fsyncs the new segment before the older dirty one  
      _storage · activation: latent_
- [x] **C-BATCHACC** — **FIXED — batch verifier REMOVED (owner decision).** `8c8b0460c` libsodium re-check (merged `5934f7102`), then `8af5c6291` removed Dalek batch, Rust crate and callers; every witness via per-signature libsodium (~26% faster than batch+re-check). `Regression_batchacc_dalek_accept_rechecked` rejects the identity/identity/0 witness and accepts every real fixture witness. (was: **CONFIRMED — Dalek batch accepts a witness libsodium rejects** (identity key, R=identity, S=0); docs corrected `432b92710`. Owner: re-check every batch accept with libsodium — in progress on `fix/batch-recheck`. (was: Low — `C` — Dalek batch accept not re-checked against libsodium (replay-only today)  ))
      _node-app · activation: replay_
- [x] **L-PARTIAL** — **ESTABLISHED but unreachable; defensive reorder `de1bb7475`, merged `611d49ba2` (green 9,616)** — handle + both overlays computed then assigned together. Residual: reward-account overlay still updated inside `validate()` (also unobservable). (was: Low — `P` — Gate B cert/gov overlays advance before `state.apply`  )
      _node-app · activation: apply throw_
- [x] **L-DISJ** — **FIXED (PV gate) `202d3161b`, merged `611d49ba2` (green 9,616)** — only spending∩reference, only PV9–10, as upstream `disjointRefInputs`. Family stays DEFAULT-OFF: still stricter than upstream on V3 no-datum spends (CIP-69) and duplicate redeemer pointers (upstream collapses) — filed L-DISJ-ENABLE. (was: Low-Med — `C` — `ScriptPurposePlan` disjointness has no PV gate; whole family (incl. `MissingRequiredDatums`) default-off  )
      _ledger-conway · activation: armed only_
- [x] **P-ARRLENIENT** — Low-Med — `C` — **FIXED `17642aba7`** (upstream's denotations unlift a `Vector` and `structuralUnliftingError` anything else; no bean path ever produces a list here — `listToArray`, the parser and the flat decoder all build a `ProtoArray`; plutus-uplc 1538/0, ConformanceTest 999/0 unchanged) — `indexArray`/`lengthOfArray` accept a `list`  
      _plutus-uplc · activation: V3 PV11_
- [x] **P-VALUEAVAIL** — Low — `P` → **NOT A BUG, no change** (`Common/Versions.hs` @ `252301c` `batch6 = [ExpModInteger, DropList, LengthOfArray, ListToArray, IndexArray, Bls12_381_G1_multiScalarMul, Bls12_381_G2_multiScalarMul, InsertCoin, LookupCoin, UnionValue, ValueContains, ValueData, UnValueData, ScaleValue]` — all seven CIP-153 `Value` builtins ARE in batch6, and they have to be for upstream's own `testPermittedBuiltins` count of 101 at V3/PV11 to hold. Already pinned by `BuiltinAvailabilityTest` (`BATCH6 = range(87, 100)`).) — CIP-153 `Value` builtins listed as available at PV11  
      _plutus-uplc · activation: V3 PV11_
- [x] **R-REUSE3X** — **FIXED `6901c728b`, merged `611d49ba2` (green 9,616)** — `reuseReduced` dedups per CertRB like `record()`. (was: Low-Med — `C` — New reuse counters over-count 3× (three sinks share one record, no dedup)  )
      _node-app · activation: diagnostics_
- [x] **R-GATEBSLOT** — **CONFIRMED CORRECT from source** (`bc34aeabb` comment, merged `611d49ba2` (green 9,616)): ouroboros-consensus `leios-prototype` `b56977baa` checks EB txs only in the announcing producer's mempool at the announce slot; certification applies with `ValidateNone`. Not observed on-network (needs a producer LeiosDb capture). (was: Low-Med — `P` — Gate B validity-interval slot (announce vs certify) reasoned, not observed  )
      _node-app · activation: enforce flip_
- [x] **O-GAUGE** — Low— `C` — **FIXED `2fc996857`** — Mempool.Served publishes bytes atomically; the gauge touches no element — Mempool gauge walks the whole mempool per scrape  
      _node-app · activation: scrape_

---

## Carried from the 09-18 register — OPEN, and absent from the 09-23 checklist

These are the ten the 09-23 checklist would have you skip entirely.

- [x] **L-A1** — **FIXED `22ca13fcf`** — the gate reconstructs the ledger at the exact common ancestor (new AnchoredBranchLedger, extracted from SinglePeerValidationWindow); anything not retained at that point stays STATE_UNAVAILABLE so ENFORCE would refuse it. Default stays MONITOR. (was: High — OPEN; re-ranked — the blocker is wiring, not machinery (F-P2MULTI note))
- [x] **L-SDH** — **FIXED `ebb801fb7` + `a52b9532a`, merged `798fb72d8`** — script_data_hash computed per upstream; equals the declared hash on 3,450/3,450 real txs (mainnet/preprod/preview, PV8–11, V1/V2/V3). Mempool enforces; block path COUNTS only (`-Dcardano.bean.scriptIntegrity.blockEnforce=true` to reject) pending a follow soak. (was: High — OPEN (`ConwayTx.java:457` still `skipValue`))
- [x] **L-A3** — **FIXED `10ba0ed24`** — the self-adopt checks the forged block is still on the selected chain, then applies and drains, all under the one adoption lock a reorg must also take. Race tests are deterministic (LockSupport.getBlocker, no sleeps). (was: High — OPEN (`ProducerWiring.java:384-390` unchanged))
- [x] **L-SNAP** — **PARTIALLY REAL — FIXED `a9eed2151`.** Verified against cardano-ledger and a real 3.2M-entry preview Mithril snapshot: the decoder failed open on MALFORMED bytes (short key zero-padded, over-long VarLen wrapping, asset count 2^31 going negative) but no real snapshot reaches those paths, so the bootstrap UTxO was never corrupted. The review's proposed fix (share LedgerSnapshotCodec's TxIn decoder) was WRONG — that decoder fails the real snapshot at output 0. Follow-ups (34-byte keys, LedgerSnapshotReader) owner-approved and in progress. (was: High — OPEN (not re-derived this pass))
- [x] **N-W3** — **FIXED `51e4736cd` + `7ac424ef5` (+ fixture `43a0ff1d0`, owner-approved), merged `08b8de836`** — the CIP LeiosFetch block collect is bounded and an unrequested block is rejected. (was: High — OPEN)
- [x] **S-FLUSH** — **FIXED `f81efaf57` + `5f27f53d4` + `c4545fee9`** (incl. the restoreSettled twin) — a failed commit publishes nothing; a memtable Present at or below the flushed frontier is tombstoned. Also closed two wedges the review did not name: nextRunSeq advancing after the AFTER_RUN_WRITE fault point, and a torn MANIFEST.tmp blocking every later manifest write. (was: High — OPEN; new twin at `SnapshotUtxoLsm.restoreSettled:782-788`)
- [x] **P-PEEL** — **FIXED `9224ba349` + `87872d79f`, merged `798fb72d8`** — one definite byte-string wrapper as the pinned deserializer; V3 rejects trailing bytes. Owner decision: also refuse raw-flat scripts (fixture repair approved) — in progress on `fix/script-integrity-strict`. (was: High — OPEN)
- [x] **A-ERA** — **FIXED `ecca411e8`, merged `08b9a6205`** — `LedgerAccountingProvider.eraForProtocol` maps 9–11 to Conway and refuses 12+ (was `default -> CONWAY`, so a Dijkstra block folded with Conway rules); `HeaderFacts.Era` now derives from the canonical registry; `Regression_a_era_single_era_identity` guards drift and shows 8 real blocks dispatch unchanged. Owner decision: `codecsImplemented` stays false, doc-only (nothing reads it). Deferred, filed as A-ERA-FORGE: `ForgeLoop:1117`/`ProducerWiring:830` forge Conway for an unknown major when `servedPParams` is unset; `NodeFollower:1659`, `N2cWiring:106`, `FullNodeMain:5502` default the tip era to Conway. (was: High — OPEN; era discriminants also narrowed off the wire (D-REFTYPE)
- [x] **L-CKPT** — **FIXED `d015c8fc5`** — checkpoint carries rewardFeeSnapshot; also fixed LedgerAccountingProvider overwriting the frozen value with the live fee pot on every rollback. FORMAT_VERSION 7→8, v2–v7 still load. (was: High — OPEN (`rewardFeeSnapshot`); S-4 `byte[]`/`ArrayList` half FIXED, `HashMap` pre-size half OPEN (Low — behind the container SHA-256))
- [x] **L-TERM** — **FIXED `4f0e94a0d`** — validCommitteeTerm enforced at RATIFY, inclusive, max term read from the pparams as they evolve within the boundary; unreadable ⇒ refuse (conservative). Owner-approved fixture value (committeeMaxTermLength 0→100) in LedgerAccountingGovernanceStateTest. (was: Med-High — OPEN)

### Medium, OPEN, unchanged (one grouped row in the review)

- [x] **L-A4r** — **FIXED (partial) `a4d6472e2`, merged `096922295`** — candidate forks armed with their epoch's pparams AND enacted major. Residual (filed L-A4r-AHEAD): a candidate past the live tip's epoch still gets the latest known major. (was: Medium)
- [x] **L-TRACK** — **FIXED `eb719283b`, merged `096922295`** — a novel earlier-slot block inside the k-deep undo journal now throws (like `SnapshotUtxoLsm`) instead of silently dropping from σ; below the window the old skip stays. LIVENESS NOTE: a caller feeding a fork without `rollbackTo` now wedges loudly; soak before deploy. (was: Medium)
- [x] **N-SDU** — **FIXED `c593472d8`, merged `611d49ba2` (green 9,616)** — one interruptible 30 s deadline over header remainder + payload (ouroboros-network value), watchdog closes the bearer; no deadline on the first header byte. 270–430 ns/SDU measured. (was: Medium)
- [x] **P-FLAT** — **FIXED `d9dc3ba3e`, merged `798fb72d8`** — filler grammar, UTF-8 strictness, PV11 bounds. The sharpened 4096-bit RSA claim was REFUTED (cap is 4,102 bits). Owner decision: enforce missing-filler and lift the integer cap to match upstream — in progress on `fix/script-integrity-strict`. (was: Medium — sharpened: a 4096-bit RSA modulus zigzags to 4097 bits and is false-rejected by `MAX_NATURAL_BITS`)
- [x] **P-EQ** — **FIXED `7095fbade` + `be1ba2b41`, merged `798fb72d8`** — measured first: 834.7 ms/816.6 ms quadratic → 0.29 ms/1.16 ms linear; old code kept as the test oracle. ConformanceTest 999/0 before and after. (was: Medium)
- [x] **M-GOD2** — **FIXED `6a2aaa6fc`, merged `46be8fff9` (green 9,705)** — Plutus CEK runs outside the mempool lock (two-pass admit, verdict reused only if recorded inputs/pparams unchanged). Measured: 4-thread flood prune wait p50 720–1144 ms → 0.05–0.14 ms. Residual filed M-GOD2-RESIDUE. (was: Medium)
- [x] **M-EBTTL** — **REFUTED** — the certifying RB is the one directly after the announcing RB and bean's certifying RB never announces; no chain can contain an expired-reservation tx twice. Doc naming residual filed as LEIOS-CERTDEADLINE-DOC. (was: Medium)
- [x] **N-HS** — **FIXED `64bf911d4`, merged `611d49ba2` (green 9,616)** — N2C version query answered with `MsgQueryReply` and no session; producer relay dial declares duplex. (was: Medium)
- [x] **S-PRUNE** — **FIXED `6fad2473e`, merged `611d49ba2` (green 9,616)** — a pruned segment's file is always deleted (a stuck read keeps its handle), no reopen of pruned segments, dir fsync, failed deletes retried before anything younger is deleted. (was: Medium)
- [x] **L-NET** — **FIXED `307e7e456`, merged `46be8fff9` (green 9,705)** (owner: enforce at call sites) — ForgeRetention uses the mempool's network id and checks packed outputs' address shape before signing; `LedgerDryRun` has no production caller. Pointer strictness filed as L-NET-POINTER. (was: Medium)
- [x] **L-GOV2** — **FIXED `d5870e3e7`, merged `d8ce43bcf` (green 9,535)** — votes attach only to actions proposed in the parent state or the same batch (upstream `Gov.hs:569-613`). Also fixed a NEW false-reject: a tx proposing and voting on its own action was rejected with `GovActionsDoNotExist` under `requireGovState()`. (was: Medium — the missing-action half)
- [x] **ARCH-GOD** — **FIXED (phase 1) — 7 pure-move commits, merged `6079a1369` (green 9,799 on `6d3e4c529`)**: FullNodeMain 7,357 → 3,590 lines (LeiosBootWiring, PeerDiscoveryWiring, BootServices, SnapshotBoot, GovernanceBoot, MultiPeerFollowBoot, MempoolBoot); no behaviour or test change. Owner-approved phase 2 (split `run()`, rewrite the six source-text tests, re-seed baseline, retire dead `CompositeSettled`) in progress on `fix/arch-run-split`. (was: Medium — `FullNodeMain` is 6440 lines)
- [x] **ARCH-DUAL** — **ASSESSED — nothing consolidated**: no parallel pair is provably equivalent (single- vs multi-peer follow is T13.4, demo vs CIP Leios are different protocols, the two CBOR profiles are deliberate, follow vs mempool phase-2 defaults differ on purpose). The dead `CompositeSettled` engine is being retired (owner-approved). (was: Medium)

### Low, OPEN, unchanged

- [x] **C-SCRATCH** — **FIXED `7b867eb0a`, merged `8dd619f87`** — growable Blake2b/Ed25519 scratch buffers get their own `Arena.ofAuto()`, so superseded buffers are released. (was: Low)
- [x] **N-KA** — **FIXED `2e65e152a`, merged `611d49ba2` (green 9,616)** — exact-length, 16-bit cookie, full-tag compare as `codecKeepAlive`. (was: Low)
- [x] **N-PS** — **FIXED `f6e0fcdb3` + owner-approved test inversion `c0015f4e3`, merged `2724461ef` (green 9,631)** — oversize reply = `PeerSharingProtocolViolation`, connection closed (incl. the capture transport link). Also fixed: PeerSharing tag / amount narrowing (`3a015e6e5`, 2^63 amount read negative) and N2C version keys (`0c3ef947c`, unknown keys skipped as Haskell). (was: **Memory claim REFUTED (5,760-byte cap = Haskell MTU).** Real divergence: oversize reply truncated instead of `PeerSharingProtocolViolation`. Owner: match upstream (test inversion approved) — in progress on `fix/network-legacy-2`, with N2C version-key and PeerSharing tag narrowing. (was: Low))


---

## Filed since the review

- [x] **ROOT-CAUSED + FIXED `6a8fb4912`, merged `8dd619f87`**: production bug — stall sleep truncated sub-ms remainders to 0 and conceded early (1,999.4 ms); now rounds up; deterministic fake-clock regression; bound not loosened — **T-STALLFLAKE — a stall that should last 2 000 ms has twice measured 1 999 ms.**
      `Regression_closure_stall_before_conceding_body_only` asserts `elapsedMillis >= 2_000` after
      `setClosureStallMillis(2_000)` (`:195-207`) and has failed twice on 2026-09-25 with "was
      1999ms", passing on rerun. **Do not "fix" this by loosening the bound** — the arithmetic says
      it is not test jitter. The test takes `start = System.nanoTime()` BEFORE the call and
      truncates `(now - start) / 1e6`; production takes its own `start` INSIDE the call, after a log
      line, and loops `while (System.nanoTime() < deadline)` (`EbFoldingBlockSink:916-920`), which
      exits only at or after `start + stallMillis`. So the test's elapsed time should always be at
      least production's, and a 1 999 ms reading means **production ended the stall early**, by some
      path other than that deadline. Leading suspect, unverified: the shared composite stall budget
      both fold sinks draw on (see `Regression_closure_stall_unbudgeted_composite_budget`), which
      could cut a stall short if part of the budget was already spent. Establish the path, then
      decide whether production or the test is wrong. Tiny in effect (≤ 1 ms), but it is a real
      timing contract on the fold path, and a flaky test there trains people to ignore it.

- [x] **K-ENACTSEED — ROOT CAUSE of the σ drift that blocks L-VOTEID. High. FIXED 2026-09-25,**
      **branch `fix/k-enactseed`; see the closing note at the end of this entry.**
      *Measured, not inferred; RCA 2026-09-24 against kleioscan `musashi` vs bean's own
      `committee seats:` log lines, epochs 25-69, bundle `22ca59b37`.*

      **bean never returns the deposits of ENACTED governance actions on a from-genesis producer.**
      The only path that installs an enacted-ids source is `FullNodeMain.buildRatifyMonitor`, and
      the whole block is guarded by `if (govSeed != null && …)` (`:3156-3159`), including
      `:3258 lst.setEnactedIdsForEpoch(rm::enactedIdsForEpoch)`. But `govSeed` is
      `snapshotStateBytes != null && snapshotQueryState != null ? decodeGovernanceSeed(…) : null`
      (`:4398-4402`), so from genesis it is **always null**. `LedgerStateTracker:111` keeps its
      default `enactedIdsForEpoch = e -> List.of()` and hands that empty set to `tickEpoch` /
      `returnEnactedProposalDeposits` at every boundary (`:838`, `:841`).

      On magic-164 that is two enacted actions (ParameterChange e2, HardForkInitiation e4) ×
      100 000 ADA = **200 000 000 000 lovelace** never returned to IOG1's owner credential.
      Confirmed live: the explorer shows that credential `rewards = 200000000000`; `bean-wallet` on
      the running node shows **0.000000 ADA**.

      Two consequences, and the second is the σ drift:
      1. IOG1 is mis-weighted by −0.42 %.
      2. bean's TOTAL active stake is ~0.055 % low, and through the apparent-performance
         denominator that under-pays **every** pool's reward by the same fraction every epoch —
         the accumulating drift. Proven rather than argued: each pool's per-epoch reward error
         equals `T_bean(e−1)/T_net(e−1) − 1` to ±0.0005 % across 44 epochs. For unsaturated pools
         `optimal ∝ σ` and `apparent ∝ 1/σ_a`, so the pool's own stake cancels and the pot scales
         by the total-stake ratio.

      **Why it was never caught**: the σ-8 fix `e5b119feb` IS in the deployed bundle, but its
      regression (`Regression_sigma8_enacted_gov_deposit_returns_to_sigma`) feeds ids to
      `LedgerState` directly and never exercises the boot wiring. Log evidence across 4.0M lines /
      two boots: zero `RATIFY-monitor`, zero `recurring-RATIFY … armed`, zero
      `governance enactment armed` — while `govActionLifetime=120 seeded … (proposal-deposit
      tracking armed from genesis)` IS present, so the actions sit tracked, awaiting bean's
      *expiry* return at e122/e124 rather than their *enactment* return.

      **Also a doc bug**: `LedgerStateTracker:109-110` says the source is wired "ONLY when the
      soak-verified recurring enact is enabled (`-Dcardano.bean.ratify.enact`)", and `:818` says
      something different again. Both misstate the real condition, which is "iff a snapshot
      governance seed exists".

      **Acceptance test for whoever fixes it** (the RCA could not add a red test: `LedgerStateTracker`
      is `final` and `buildRatifyMonitor` is `private`, so a red test needs visibility changes
      coupled to the fixer's design): boot the from-genesis wiring
      (`buildGovernance(snapshotStateBytes=null, …)` → `buildRatifyMonitor`) over a tracker whose
      `LedgerState` tracks a 1e11 proposal, fold the CC/DRep votes, cross the enactment boundary,
      assert `rewardBalanceOf(returnCredential) == 1e11` and that `[🔬 RATIFY-monitor]` is logged.
      Model on `Regression_w36_tracker_enacted_ids_pre_tick`.

      **Operational**: even after a fix, darwin-2's retained state keeps the −200B until bean's own
      expiry pass returns the two deposits at e122/e124. The ~−2B accumulated in the big pools'
      reward accounts never self-corrects. A from-genesis re-sync is the only way to match `nesPd`
      exactly before then.

      **Unclosed residual**: an IOG1-specific extra ≈ −0.0013 %/epoch (~0.5 ADA) beyond the
      `T_bean/T_net` prediction; the pledge term predicts the opposite sign. Not order-relevant.
      Cause unknown.

      **CLOSED 2026-09-25 — and the RCA under-scoped it.** The enacted-ids wiring was the *last*
      missing piece, not the only one. Three of `RatifyMonitor`'s nine inputs had no from-genesis
      source at all, so splitting the guard alone would have armed a monitor that could never
      ratify anything:

      1. **pparams.** `snapshotQueryState` is null from genesis, so there was no pparams array to
         run RATIFY against. Now built from `conway-genesis.json` + the shelley-genesis protocol
         version through `Enact.applyParameterChange`/`applyHardFork` over
         `ConwayProtocolParams.pparams()` — every slot RATIFY reads (12, 22-29) comes from genesis,
         the rest is the baseline this boot already serves for `GetCurrentPParams`. The monitor
         threads its own candidate forward each boundary, monitor-locally: nothing
         consensus-visible reads it (no BlockValidator, no served state, relaxed mempool).
      2. **Committee membership + quorum.** From `conway-genesis.json`'s `committee` block.
         `ConwayGenesisCommittee` in `node.replay` already parsed this and is QUARANTINED off the
         production path, so it was not reused — `node.genesis.ConwayGenesis` is a new parser
         beside `ShelleyGenesis`/`DijkstraGenesis`, and parses thresholds EXACTLY (`0.51 → 51/100`)
         rather than the quarantined class's `×1e6` approximation.
      3. **Committee HOT keys.** Nothing on the live path decoded `auth_committee_hot` (14) or
         `resign_committee_cold` (15) — only the snapshot's `VState` carried them. A committee vote
         is cast under the hot credential, so without this every genesis member was permanently
         "no hot credential", the committee could never accept, and no committee-gated action
         (both of magic-164's) could ratify. Now folded by `GovernanceTracker` with the same
         per-touch undo delta as its other state.

      **One input still has no from-genesis source: DRep expiry.** The seed reports every DRep as
      NOT expired — exact for the first `dRepActivity` epochs of a fresh network, conservative
      afterwards (a stale DRep stays in the tally's denominator as a No, which makes an action
      harder to ratify, never easier). Under-ratifying costs a late deposit return; over-ratifying
      would credit stake the network never credited. Tracking `drepExpiry` live is the follow-up,
      and it is the same shape as **L-REFUND-DREPSEED** below.

      **Fail-closed when the seed is incomplete.** A `conway-genesis.json` without both voting
      threshold groups arms no monitor and logs why. Ratifying against a DEFAULT threshold would
      enact a set the network did not, and an enacted deposit is stake.

      **Operational, unchanged and now the blocker**: darwin-2 must have `conway-genesis.json`
      beside its shelley genesis, and the fix only applies from the boundary it is deployed for —
      the retained state keeps the −200B until bean's own expiry pass at e122/e124, and the ~−2B
      already accrued in pool reward accounts never self-corrects. A from-genesis re-sync is still
      the only way to match `nesPd` exactly before then.

      **Evidence**: red proven twice (with the snapshot-only seed condition: monitor null; with the
      snapshot-only `setEnactedIdsForEpoch`: `expected: <100000000000> but was: <0>` — the measured
      symptom exactly). Green: ledger-conway 1650/0/0, consensus 678/0/0, node-app 2728/0/0.

- [x] **L-REFUND-DREPSEED** — **FIXED `21105a36c`, merged `65802ae84` (green on `8dd619f87` after load-flake rerun)** — bigger than filed: NO DRep deposit was kept across blocks. New `LedgerState.drepDeposits` (certs 16/17, reorg undo, snapshot seed from DRepState[2]), wired to validator + mempool; checkpoint **v9** (22nd field; written only when non-empty, v2–v8 still load). Also `e4e046972`: L-ENACT2 retry on `RatifyMonitor`, and BEAN-AR2-26 mempool protocol major seeded (magic-164 mempool now PV12). (was: a snapshot boot seeds stake deposits but NOT DRep deposits, so every)
      pre-snapshot DRep falls back to the parameter bound instead of the exact recorded-deposit
      equality. The data is there and deliberately skipped: `SnapshotGovStateLoader:235-243` decodes
      `DRepState = [drepExpiry, drepAnchor, drepDeposit, drepDelegs]` and then
      `r.skipValue(); // drepAnchor, drepDeposit, drepDelegs`. Nothing seeds
      `CertState.drepDeposits`. Safe — the fallback exists precisely for this — but not exact, and
      it is the same one-line-downstream shape as the stake-deposit gap L-REFUND just closed.
      Post-snapshot DRep registrations fold correctly.

- [x] **L-CERTSELFVERIFY** — **FIXED (doc) `fdd71e15a`, merged `5060348cc`** — code is right (self-verify deliberately removed in `221f5019a`); javadoc corrected. (was: the javadoc of `LeiosVoteTally.certificate()` (`:539-543`) states "**Then)
      verify.** Assembling and re-verifying costs one pairing and is the only check that … Both
      conditions are load-bearing" — and the method does **not** do it. It assembles the bitfield and
      aggregate and returns at `:591`; the only `verify` in the file is the static one at `:601`,
      which `certificate()` never calls. So the file documents a safety check that does not exist.
      Found while investigating L-VOTEID; the review does not mention it.
      **Open question before implementing**: bean would self-verify under its OWN committee, which
      under σ-drift is the drifted one, so a legitimately recovered certificate that is valid
      network-side might fail a local check. Whether this catches the L-VOTEID forgery *without*
      costing legitimate drift recovery depends on which committee the check runs against — that
      has to be settled first, not assumed.

- [ ] **L-VOTEID-SIGMA** — the durable fix for L-VOTEID may be upstream of `LeiosVoteTally`.
      `beanCommitteeOrderMatchesNetworkGivenExactStakes` shows bean's committee code is correct GIVEN
      exact stakes; the drift is a σ-snapshot discrepancy (9 of 42 seats on the live magic-164
      fixture). Make σ exact and failing closed costs nothing, which dissolves the trade below
      instead of deciding it.

- [x] **L-CERTFOLLOW** — **FIXED (observe-only) — merged `5060348cc`**; the finding's premise (follower cannot derive the committee) was wrong: every node has the ledger tracker. (was: High — a pure follower cannot derive the Leios committee, so L-CERT's common)
      case is MONITOR/body-only rather than verified. `CommitteeState` is entangled with the
      producer's state machine. Does not affect darwin-2, which produces.
- [x] **RUL-81** — **FIXED `2a93c0a55`, merged `47d428c9e` (green 9,374)** — cap = governed `maxRefScriptSizePerTx` (Dijkstra pparam index 32), summed over parent + sub-txs; Conway keeps 204,800. Limit: raise binds only if bean holds a Dijkstra-length pparam array on magic-164 (unverified); pparams 34/36/37 still defaults. (was: Dijkstra's `batchNonDistinctRefScriptsSize` against governance-updatable pparam 35,)
      batch-scoped. Conway's hardcoded 204 800 is correct there only while bean treats pparams 34-37
      as defaults.
- [x] **S-FLUSH twin** — **VERIFIED FIXED** by `c4545fee9` + `5f27f53d4`: `restoreSettled` calls `overlay.delete` (tombstone); `Regression_s_flush_restore_settled_does_not_uncover_a_flushed_create` passes. No code needed. (was: `SnapshotUtxoLsm.restoreSettled:782-788`, reported alongside S-FLUSH.)

- [x] **RUL-03-ISVALID** — found by the L-FEE-DJ agent 2026-09-25. **FIXED `615745f22` + `3a3d16ca8`, merged `d6d8cf4b0` (green 9,448 on `798fb72d8`).** The block path applied the ref-script cap, the certificate-deposit check and the pool-retirement-epoch check to `is_valid=false` txs; upstream runs them only under `Phase2Valid` (Conway `Rules/Ledger.hs:376-381`, Dijkstra `:418-423`). A canonical block with such a tx would have been falsely rejected (#156 class). `3a3d16ca8` reverses BEAN-AR-20260818-04 / L-PRET's claim that these apply to invalid txs.
- [x] **ISVALID-GAPS** — **IMPLEMENTED `de8106618` `101b75928` `311a11300` `c14bef731`, merged `46be8fff9` (green 9,705)** — treasury value, withdrawals-delegated (PV10–11), invalid-branch conservation + UTXOW, BBODY ref-script cap; all COUNT-AND-LOG on the block path (no real-data evidence yet), rules 1–2 enforced in the mempool. Enforcement flips tracked as ISVALID-ENFORCE. (was: bean checks LESS than upstream (not over-strict): `validateTreasuryValue` and `validateWithdrawalsDelegated` are unimplemented; on the invalid branch bean skips value conservation and checks collateral key witnesses only (upstream runs both before the split); block-level `maxRefScriptSizePerBlock` (`Conway/Rules/Bbody.hs`) is unimplemented and must count INVALID txs too.)
- [x] **A-ERA-FORGE** — **FIXED `70d4d7194`, merged `611d49ba2` (green 9,616)** — ForgeLoop refuses a major with no known era (`ERA_NOT_FORGEABLE`) on every forge path; majors 9–12 byte-identical. Tip-era Conway defaults kept with justification (tag-only). Owner: also refuse pre-Conway majors 0–8 — in progress on `fix/forge-preconway`. (was: `ForgeLoop:1117` / `ProducerWiring:830` forge a Conway block for an unknown protocol major when `servedPParams` is unset; `NodeFollower:1659`, `N2cWiring:106`, `FullNodeMain:5502` default the tip era to Conway. Needs a new forge outcome reason.)
- [x] **KGP-RESIDUE** — **FIXED `fbdb2b958`, merged `611d49ba2` (green 9,616)** — multi-peer journal = k (magic-164: 2160→108; deeper rollback re-intersects, no ban), snapshot reward f from genesis (refuses non-1/n), turbo residue ⌈4k/f⌉, ForgeServeMain reads its genesis with no fallback. Residual: from-genesis reward path `slotCoeffInverse()` truncates a non-1/n f (inert on all genesis files). (was: hardcoded consensus constants left by C-KESGEN/K-FPARAM: `PeerHeaderValidator.forSnapshot` history depth 2160; snapshot reward `SLOT_COEFF_INVERSE = 20`; `ForgeServeMain` 129600/62 (takes no genesis); turbo residue boot 80·k window.)
- [ ] **D-ENV-CONWAYTX** — `ConwayTx.decodeTransaction` rejects an indefinite-length tx envelope that upstream (`peekTokenType`) accepts. ~~Owner decision 2026-09-26: keep rejecting~~ **Owner decision 2026-10-01: match upstream.** Security review (ENV-SECURITY, base `5bb444f83`): accepting is safe ONLY when done whole — one upstream-grammar envelope reader (`is_valid` by token, definite-size check, break position, typed aux, no trailing bytes) shared by `ConwayTx`, `DijkstraTx`, `StandaloneTxEnvelope` and `txIdOf` in lockstep, era rules, and canonical re-encode at admission (EB closure bytes kept verbatim). Found exploitable TODAY: **V8** `ConwayTx` is count-blind (definite headers `85`/`82` accepted, pre-existing); **V12** on Leios the reject itself splits EB folds (Gate B/UTxO/σ refuse, governance folds). **Owner 2026-10-01 approved the 3 pinned-test edits** (`StrictTxArityCheckTest.rejectsAnIndefiniteEnvelope`; `TxEnvelopeArityAgreementTest` indefinite-rejection and positive arity-5 pin). Implementation: WS71 (`fix/d-env-match-upstream`).
- [ ] **L-SDH-BLOCKENFORCE** — L-SDH counts block-path script-integrity mismatches but does not reject; flip `-Dcardano.bean.scriptIntegrity.blockEnforce` default after a follow soak shows 0 divergences. **Owner decision 2026-10-01: enforce by default** (WS65, after the WS64 wedge forensics land; the property stays a kill-switch).
- [x] **POP-KEYREG-GEN** — **FIXED `9291b6dd3`, merged `c1e5b22ba` (green 9,535)** — `LeiosKeyRegistrationMain` takes the generation from `--prototype` or `dijkstra-genesis.json` and refuses an unknown/corrupt/contradicting genesis; no-Leios-context behaviour unchanged. Wallet PoP code is in another repo. (was: `LeiosKeyRegistrationMain` defaults to W35 → `SIGNING_SUITE` unless a flag is passed; the deployed network is W36+ (`POP_SUITE`). In progress on `fix/keyreg-generation` (conditional refusal on a Leios network). The wallet's PoP code lives outside this repo.)

- [~] **L-DISJ-ENABLE — PREREQUISITES DONE (WS28): CIP-69 and last-wins redeemers were already correct (`28e2b28ea`, `f34eebc7a`; ex-units lock `beb2e5ed2`); count-mode replay with the family ENABLED: preview 5,668 txs and preprod 94,040 txs judged, 0 divergences. Flipping the default is an owner decision.** **Owner decision 2026-10-01: enable by default, ENFORCED at mempool admission and forge, COUNT-ONLY on the block path (WS65, after WS64).** Was: before enabling the `ScriptPurposePlan` family by default: allow PlutusV3 spends without a datum (CIP-69; upstream flags only `lang < PlutusV3`), collapse duplicate redeemer pointers as upstream `Map.fromList` instead of rejecting, then replay real blocks.

- [x] **P-PEEL raw-flat** — owner decision: refuse unwrapped scripts. **FIXED `af0a795d2` + approved fixture repairs `ab892512e`, `c1a3b833f`, merged `45202d803` (green 9,617)**; ConformanceTest 999/0.
- [x] **P-FLAT filler + integer cap** — owner decision: match upstream. **FIXED `ae72736b3` (+ approved repair `950dac4e7`, inverted test `adcbef79c`), merged `c033e6932`** — filler enforced; no integer width cap (upstream has none), O(n) literal decode bounded by script size.
- [x] **A-ERA-FORGE pre-Conway** — owner decision: refuse majors 0–8. **FIXED `c19561aa6` (+ approved `Regression_75` move `da55ed9f3`), merged `d96b9547e`**; majors 9–12 byte-identical.
- [x] **L-A4r-AHEAD** — **Later boundaries FIXED (grok WS26) `6f04e6555`, merged `51a0680e4` (merge suite 9,900/0)**: a candidate in E+1 judged while the tip is in E uses the pparams/major the frozen pulser decided (upstream `nextEpochPParams` after `solidifyNextEpochPParams`); a missing freeze is STATE_UNAVAILABLE, never the latest known params. Earlier: **FIXED for the snapshot boundary `a4bb84e68`, merged `6f22018c2` (green 9,810)** — the snapshot's `futurePParams` (upstream's own answer) scheduled for `bootstrapEpoch+1` so candidate forks crossing it get the network's params/major. Later boundaries BLOCKED on an upstream-shaped pulser freeze (see RATIFY-EARLY). (was: a candidate fork block in an epoch the live tip has not entered still gets the latest known major/pparams; closing it needs RATIFY computed one epoch ahead.)
- [x] **L-NET-POINTER** — **FIXED `ba3fc5a8d` + real-data vectors `cc1172b83`, merged `329ada692` (green 9,787)** — era-exact address decoding keyed on the enacted major (trailing bytes <PV7 ok; 32/16/16 pointers from PV9; header bits). Admission/forge/Dijkstra enforce; block path COUNT-AND-LOG (`cardano.bean.outputAddress.blockEnforce`). Mainnet UTxO: 2 of 10 pointer addresses are over-wide Mary-era outputs; 2.57M real outputs agree old/new. (was: pointer addresses (types 4/5) accept `length >= 32`; upstream decodes 32/16/16-bit pointers from PV9 and refuses trailing bytes from PV7. Needs the enacted major on every output-creating path.)
- [x] **N-HS-RESIDUE** — **FIXED `ae3a1ae41`, merged `329ada692` (green 9,787)** — recognised versions must be strictly ascending (ouroboros-network `decodeVersions`); only the chosen version's data decoded, `HandshakeDecodeError` on malformed. Old strict path removal (owner-approved) in progress. Residual filed HS-MAGIC-FALLBACK. (was: handshake: bean accepts out-of-order/repeated recognised versions (Haskell `decodeVersions` fails them); bean rejects the whole proposal on malformed data for a known version (Haskell decodes only the chosen version, replies `HandshakeDecodeError`).)
- [ ] **ISVALID-ENFORCE** — the four ISVALID-GAPS rules count-and-log on the block path; flip each `-D…blockEnforce` (treasuryValue, wdrlDelegated, invalidTxRules, refScriptBlockCap) only after a follow soak / from-genesis replay shows 0 divergences. Rule-3 flip needs owner approval to fix `Regression_rul03_isvalid_certs_rules_gated`'s unbalanced fixture. **Owner decision 2026-10-01: flip all four** (the selection of invalidTxRules approves the `Regression_rul03` fixture fix, separate commit) — WS65, after WS64. Owner asked whether a wedge from one of these could be diagnosed post mortem: not before WS64. **WS64 wedge forensics fast-forwarded `d53b69eb2` (suite 10,186/0):** one structured `[rejection] cause=… block=… slot=… era=… switch=…` line per block-path rejection (`⛔ REJECT` on the follow path), the rejected block + a public-data state JSON saved under `<db-dir>/rejected-blocks/` (50 files / 256 MiB, oldest evicted), repeats of the same block rate-limited, `bean_block_rejections_total{rule}` on /metrics, runbook §10 in `leios-darwin2-operations.md`. Items 2–4 are wired on the single-peer `--target` path (where #156 happened); the multi-peer gate stays MONITOR and gets item 1 only. WS65 (the flips) started.
- [x] **FORGE-REFSCRIPT-BUDGET** — **FIXED `1e7da65b8`, merged `6a3eb1c01` (green 9,715)** — forge keeps the longest mempool-order prefix within the per-block ref-script cap (BBODY 1 MiB; Dijkstra governed pparam 34 now modelled). Follow-ups (Dijkstra block rule, EB cap) in progress on `fix/dijkstra-refscript-caps`. (was: the forge packs with no per-block reference-script budget (BBODY 1 MiB), so bean could forge a block stock nodes reject.)
- [x] **M-GOD2-RESIDUE** — **FIXED `3892afccd`, merged `6a3eb1c01` (green 9,715)** — full rebuild, `setFullValidation` and rollback re-admit use the two-pass off-lock evaluation; prune wait with 40 held Plutus txs 468→0.52 ms (rebuild), 385→0.05 ms (re-admit). Residual: the first `pruneConfirmed` after a pparam change still rebuilds under its own lock (atomicity decision, filed PRUNE-NESTED-REBUILD). (was: held Plutus txs are still evaluated under the mempool lock on the full rebuild after a pparam change and on rollback re-admit.)
- [x] **LEIOS-CERTDEADLINE-DOC** — **FIXED `7a43c392e`, merged `6a3eb1c01` (green 9,715)** — renamed to `reservationTtl`/`reservationExpirySlot`/`withinReservation`; deprecated aliases removal (owner-approved) in progress on `fix/approved-cleanups`. (was: `LeiosParams.certDeadlineSlot` treats `3·L_hdr+L_vote+L_diff` as an UPPER bound ("must land within"); upstream uses it only as a lower bound. Harmless today; rename/correct.)
- [x] **REPLAY-LIBSODIUM-REQUIRE** — **FIXED `0d4f26936`, merged `6a3eb1c01` (green 9,715)** — replay/sync mains require libsodium; `NativeCryptoEntryPointTest` guards every Ed25519-arming main. (was: `GenesisReplayMain`/`FromGenesisSyncMain`/`TurboChunkSyncMain` call `installLibsodiumEd25519()` (silent BouncyCastle fallback); consider `requireLibsodiumEd25519()`.)
- [x] **MERGED in observe-only form `5060348cc` (green 9,787): L-CERT + L-CERTFOLLOW + C1–C3 + R1–R3, two crypto reviews SATISFIED.** Every node verifies against the parent-epoch ledger committee (frozen keys, stamped expiry, E-1 size, epoch τ), counts verified/local-invalid/no-committee/malformed/error on the status line, and always folds. `cert.enforce` and `cert.structural.enforce` default off. Gate for enforcement: C4 (real magic-164 CertRB + ledger-state fixture, live verified-ratio soak) — **L-CERT — NOT MERGED (checklist error corrected).** `964a9fe52` + `ba51f1742` were never on the integration branch. Crypto review 2026-09-27: C1 producer hard-rejects network-valid CertRBs (current committee, hard-coded τ); C2 pool-params `leios_key` unstamped (no lag/expiry); C3 committee size read at the wrong time; followers at HEAD fold every certified closure (state-correct). Owner decision: OBSERVE-ONLY until proven — fix C1–C3, verify and count on every node, always fold; enforcement gated on C4 (real magic-164 CertRB + ledger-state fixture and a live verified-ratio soak). In progress on `fix/leios-certfollow` with L-CERTFOLLOW.

- [x] **PRUNE-NESTED-REBUILD** — **FIXED (owner-approved split), grok WS1, merged `d2f2da12a` (suite 9,827/0, merge tree == tested)** — rebuild off the monitor; forge withheld (empty snapshot + epoch check) until the last owed rebuild publishes; setProtocolParams rebuilds promptly; failed rebuild stays withheld, logs, retries. Read stall p50 860→0 ms (40 held); withhold window p50 ≤ ~1 s. Owner-approved retarget of the M-GOD2 residue test. (was: after a pparam change the first `pruneConfirmed` reaches the full rebuild via its nested `revalidate()` while holding the mempool lock; fixing means splitting removal from revalidation (atomicity change) — owner decision.)
- [~] **HS-MAGIC-FALLBACK** — **Owner 2026-10-01: scope to the relay. WS66, fast-forwarded `c2f5c28fd` (stack suite 10,151/0): `HandshakeServer.decide` falls back only on the relay's multi-network dispatch; every other N2N listener stops at the greatest common version, as upstream `acceptOrRefuse`.** Residual HS-MAGIC-N2C below. — upstream picks the highest common version and replies `Refused` on a magic mismatch; bean skips it and accepts a lower matching-magic version. Kept: the relay's multi-network dispatch depends on it.
- [ ] **HS-MAGIC-N2C** — found by WS66. `NodeToClientHandshake.respond` (`NodeToClientHandshake.java:135-161`) has the same lower-version magic fallback; N2C has no multi-network dispatch, so it must always be strict. Also: bean encodes every magic-mismatch refusal as `VersionMismatch` (code 0); upstream sends `Refused` (code 2), which the owner's 2026-10-01 decision names. Fix: WS70.
- [x] **VOTE-COMMITTEE-LIVE-KEYS** — STALE DUPLICATE of the closed entry below (`155f8057a`, C3 `770dcc510`), confirmed by WS61 against the upstream pin chain (w38a → node `8c44d145` → consensus `27fa649f` → ledger `d93c6546`). WS61 adds an end-to-end rotation pin (K1 in N and N+1, K2 from N+2, own vote checked against the cert committee), fast-forwarded `4a41f83bf` (stack suite 10,151/0). Kept: the frozen-key lookup's live fallback (snapshot boot before the first frozen boundary). (was: the producer's VOTE committee still keys seats from live registrations (only the cert committee got the C2 frozen-key fix); changing it changes which votes are accepted.)
- [ ] **L-CERT-C4** — before any cert enforcement: a real magic-164 CertRB + its ledger state asserting VALID, and a live soak of verified/(verified+local-invalid) on the new status line. Exact key expiry across restart would need a v10 checkpoint field. 2026-10-01: a real CertRB segment (`seg-00000022.dat`) was copied read-only from darwin-2 to the scratchpad; a fixture needs its ledger state, i.e. a full replay (2G immutable + 13G eb-txs) or a newer build on darwin-2. darwin-2 leios still runs bundle `22ca59b37` (counters resolved=0 recovered=0 dropped-unrecoverable=0), so the live ratio needs a deploy (separate authority).

- [x] **DIJKSTRA-REFSCRIPT-CAPS** — **FIXED `0d69836c0` + `0548dfbc8`, merged `6d3e4c529` (green 9,799)**: count-only block rule judges Dijkstra RBs against governed pparam 34 (top-level txs only, as upstream BBODY); forge applies the EB ref-script cap (key 48) with upstream's partitionMempool policy; normal magic-164 forges pack identical sets.
- [x] **DIJKSTRA-PP31-FROMGENESIS** — **FIXED `de1e1aa55`, merged `5405fef07` (green 9,810 on `6f22018c2`)** — from-genesis mempool armed with the Dijkstra-genesis ref-script caps (keys 34/35) and `RefScriptCapSchedule` follows enacted changes via the RATIFY monitor sink. Proven on the live w35 genesis (no w38a fixture in repo); today's caps equal Conway's, so no behaviour change. (was: a from-genesis magic-164 node's pparams do not carry the governed per-block ref-script cap (index 31), so block rule and forge budget fall back to 1 MiB (= genesis today). A governance raise would cause under-packing and false logged divergences.)
- [x] **LOAD-FLAKES ar2_16 + RelayServerShedding** — **ROOT-CAUSED as test bugs with deterministic probes** (relay drops correctly; RST vs EOF under load; silent-peer reaper = the test's wait); owner-approved test fixes `b4b6de94a` + `8c8ad0508`.
- [x] **PROXY-HEADER-INTERRUPTIBLE** — **FIXED `49a5a35d6`, merged `5405fef07` (green 9,810 on `6f22018c2`)** — watchdog closes a stalled PROXY-header read at the budget (~0.3 s vs 10 s before), N-SDU pattern, loopback/forwarded topology tested. (was: the relay's PROXY-header step checks its budget only before each read; a stalled sender is cut by the per-read timeout (10 s), a dribbler by ≤ ~40 s. Bounded; could be made interruptible like the N-SDU watchdog.)

- [x] **RATIFY-EARLY — CONFIRMED and FIXED `5440f4be2`** (was: possible σ bug, UNVERIFIED — from a source read) — `RatifyMonitor.candidateForEpoch` and the one-shot `GovernanceEnactor.runEnactment` tally the LIVE `GovState` at the crossing into E+1, incl. votes/proposals added during E (`GovernanceEnactment.enactForEpoch` has no `proposedIn`/vote-epoch filter). Upstream freezes proposals+votes, distributions, committee, enact state and treasury in the pulser at the boundary INTO E (`setFreshDRepPulsingState`), so E's votes count only at E+2. If confirmed: early enactment and early deposit return ⇒ σ divergence. Also: the one-shot ignores the snapshot's `psProposals`. Verify vs source + the genesis-ratify oracle before any fix.
- [x] **VOTE-COMMITTEE-LIVE-KEYS fix awaiting review** — **MERGED `155f8057a` (green; plutus-uplc load timeout reran 1565/0)** — independent review (grok WS4) SATISFIED; C3-VOTE fixed by `770dcc510`+`3c83236e0` (owner-approved LGOVPARAM edit), merged `c1cbca13c` (suite 9,821/0, merge tree identical to the tested tip); corroborated independently by the WS8 review. (was: `2358209ff` on `fix/vote-committee-frozen-keys` (green 9,800) keys the VOTE committee from the frozen `set` snapshot like the cert committee. Needs independent review before merge (changes bean's signing key and incoming-vote keys during rotation windows). Open sub-question C3-VOTE: vote committee takes committee SIZE from epoch E, cert committee from E-1 — could bean assemble certs on a different seat layout than the network verifies, in the epoch after a size change?)

- [x] **R197-FLAKE** — `Regression_197` backlog-valve timeouts under load ROOT-CAUSED (grok WS2, deterministic probe): the valve is correct; the test's appender fsync'd 4,098 blocks (63 s) where the production settler forces once at close (2 s). Owner-approved one-line test fix `4a0fd5a34`, merged `04863b9b5` (9,817/0).
- [x] **RATIFY-EARLY — CONFIRMED (deterministic red); FIXED `5440f4be2`** (grok WS3, `fix/ratify-timing-g1`): one-shot adopts the snapshot's forced `DRComplete` RatifyState; RatifyMonitor freezes every pulser input at each boundary; owner-approved epoch-0 fix (empty pulser at Conway entry, upstream `Translation.hs:71-83`) moves `Regression_kenactseed` to epoch 2.
- [x] **REVIEW-2026-09-28 (fresh-context review of the campaign diff `5b69c9ba9..04863b9b5`, grok WS7/WS8/WS8b/WS9)** — **ALL FINDINGS FIXED (merge suite on `60e75c228`: 9,860/0)**: WS7 Highs (mempool/forge re-judge treasury & withdrawals-delegated; effective Dijkstra major) merged `94b3ba287`; unreg_drep clears delegators + checkpoint v10 (key stamps + DRep delegators, owner-approved) merged `3a1eb77b5`; WS9 findings merged `2bce5a98a`; WS8b collateral hold-back + η-veto precision merged `f978b94f9`; WS8 C3-VOTE merged `c1cbca13c`. Also: `Regression_183` settler race replaced by a deterministic storage test (owner-approved) `162508a95`; `removedDueToEnactment` deposits returned at the removal boundary `60e75c228`. (was: findings being fixed:)
  - WS7 High ×3 (fix `fix/ws7-highs`): mempool/forge don't re-judge treasury & withdrawals-delegated ⇒ self-forked invalid block; `unreg_drep` doesn't clear delegators; Dijkstra admission runs the Conway withdrawal rule (stored major 11). WS7 Medium: Leios key stamps not checkpointed (owner: v10).
  - **WS9 findings FIXED** (grok WS10, merged `2bce5a98a`, 9,834/0, merge tree == tested): D-ENV record size via one helper (standalone Dijkstra is_valid=false fails the entry, upstream Tx.hs:151-161; block format untouched; sink test: a bad entry is skipped by UTxO/σ/governance alike and follow is not wedged); N-SDU settled CAS; ingress-watch lock. Original: WS9 High: D-ENV regression — `[body,wits,null,null]` read valid, governance/σ/UTxO folds disagree; Medium: N-SDU watchdog `cancel(false)` race closes a healthy bearer; Low: `firstIngressOutside` Dekker window (fix `fix/ws9-findings`).
  - WS8b Medium ×2: forge hold-back ignores collateral; η veto over-vetoes after a post-freeze hole (fix `fix/ws8b-findings`).
  - WS8 High = C3-VOTE (already fixed).

- [x] **SYNTHETIC-SOAK harness** — grok WS6, merged `2952c287d` (branch suite 9,831/0; combined merge suite pending): `make monitored-soak` replays public Mithril chunks through the production `BlockValidator`, every `MonitoredRule` in count mode, plus a default-off count mode for the ScriptPurposePlan family; detail lists capped at 64. Preview e1432–1434 (6,702 blocks / 5,668 txs): L-SDH 0, OUTPUT_ADDRESS 0, REF_SCRIPT_BLOCK_CAP 0, WITHDRAWALS_DELEGATED 0/758; TREASURY_VALUE and INVALID_TX_RULES not exercised (no evidence either way).
- [x] **FEE-POT-UNDERCREDIT (σ, found by the soak)** — **FIXED (grok WS15) `a5e1ba293`, merged `824ace550` (suite 9,839/0; merge tree == tested; also covers the WS6 merge)** — live fee pot seeded from `utxosFees`, frozen `ssFee` unchanged (upstream Snap.hs:101, PulsingReward.hs:139/276, IncrementalStake.hs:126). Soak phase-1 4 → 0; balances equal Koios. (was: a snapshot boot seeds the LIVE fee pot with `ssFee` instead of `utxosFees`, so the first boundary wipes the fees accrued since the previous boundary (1,725 ADA on preview e1431) and that reward update under-credits every account — permanently for a snapshot-booted node (e.g. mainnet node-1). Reward calc itself is exact (= snapshot `nesRu`). Fix in progress (grok WS15): soak rerun → phase-1 divergences 4 → 0.)
- [x] **SNAPSHOT-DATAHASH32 (found by the soak)** — **FIXED (grok WS14) merged `787e7adfb` (merge suite on `60e75c228`: 9,860/0)** — DataHash32 = 4 little-endian Word64, big-endian concatenation; soak SCRIPT_PLAN 68 → 0. A swapped hash could fail a datum-reading V1/V2 script (phase-2 enforced) on a snapshot-booted node; `SnapshotGeneration` source kind bumped to `tables-v2` so a fixed build REBUILDS an affected store on boot (self-repairing, unlike the fee pot). (was: tag-3 compact TxOut datum hashes (MemPack `DataHash32`, 4 host-order Word64) decoded as raw bytes ⇒ wrong datum hash for those snapshot outputs; surfaced as 68 ScriptPurposePlan `MissingRequiredDatums`. Fix `67fe30be8` (grok WS14) awaiting impact analysis (phase-2 datum lookup, N2C, persisted UTxO on already-booted nodes).)
- [x] **SIGMA-ORACLE-SOAK** — grok WS18, merged `04ad57ca4`: `make sigma-oracle-soak` dumps bean's per-pool mark/set/go stake, totals, pots, reward update (dT/dR/dF) and proposal deposits at every boundary it crosses and diffs them with Koios. Preview e1431 snapshot → boundaries into 1432, 1433, 1434 (7,333 blocks, 6,262 txs): **EXACT equality, every field, every pool** (682 pools). Only three boundaries exist from the oldest snapshot Mithril still serves (preview 1433–1434, preprod 315–316). Not covered by this window: enacted-deposit returns (the soak does not wire `RatifyMonitor`).

- [ ] **DEPLOY GATE — snapshot-booted nodes on an unfixed build (FEE-POT-UNDERCREDIT).** **Tool (grok WS24, `c2792e458`): `scripts/deploy-gate-check.sh check --socket … --network … --stake-address … --tx-in …` compares a running node's reward balances and datum hashes with Koios over N2C, and prints AFFECTED / NOT AFFECTED per gate. It is read-only by construction; the harness modes live in `bench/DeployGateHarnessMain`. Proven on copies of the real preview store: the legacy store is AFFECTED on both gates, and a tables-v2 rebuild is NOT AFFECTED. Runbook: `lode/runbooks/leios-darwin2-operations.md` §9 (re-seed procedure, kill-switch).** Such a node carries permanently under-credited reward balances (≈4/5 of the pre-snapshot epoch fees never credited; σ low from the 2nd epoch after its first post-boot boundary). The #204 drain rule (`IncompleteWithdrawals`) is ENFORCED on the default single-peer follow path since `cd55b5e88` (2026-06-24): `NodeConfig.java:301` enforce default-on, not carved out in `BlockValidator.java:991-1008`. So the first full-reward withdrawal by an under-credited account is REJECTED ⇒ #156-class wedge. Not exposed: multi-peer follow (`MultiPeerBranchLedgerGate` default MONITOR), or `BEAN_ENFORCE_VALIDATION=0` / `--monitor`. Deploying the fix does NOT repair an existing store — re-seed from a fresh snapshot. Owner to check node-1 (booted from snapshot? kill-switch/posture?) and the preview/preprod producers. **node-1 checked read-only 2026-10-01 (owner-delegated): `BEAN_ENFORCE_VALIDATION=0` (follow is MONITOR only), so node-1 is NOT exposed.** The preview/preprod producers on darwin-2 are not checked yet.

- [ ] **DEPLOY GATE addendum — SNAPSHOT-DATAHASH32 second wedge path.** **Self-repair PROVEN (grok WS18b, merged `f673fcfa9`, merge suite 9,891/0):** on a copy of a real pre-fix preview store, the production boot path (`SnapshotUtxoStores.build` → `openOrBuild`) refuses to reuse a `tables` store as `tables-v2`, rebuilds it, and the swapped datum hash comes back correct. The soak's 68 SCRIPT_PLAN hits came from the soak harness reopening the raw store directly; it now uses the boot path. Residual: `ReplayBenchmarkMain` (bench only) still opens a raw store. On an unfixed snapshot-booted node, a datum-reading V1/V2 script spending a tag-3 (ada-only + datum-hash) snapshot output sees a byte-swapped datum hash / missing datum and fails phase-2 (enforced by default) ⇒ canonical block rejected. A fixed build rebuilds the store on boot (`tables-v2`), so deploying the fix repairs this one; the fee-pot under-credit still needs a re-seed.
- [x] **REMOVED-DUE-TO-ENACTMENT deposits (σ)** — grok WS17, merged `60e75c228`: returned at the removal boundary (upstream `allRemovedGovActions`), era-correct side of SNAP, not re-paid at expiry, unregistered return account → treasury.
- [x] **RATIFY-EARLY — FIXED and MERGED `5440f4be2` (suite 9,876/0; code tree == tested tip)** (grok WS3, 3 review rounds: crossing-block freeze, post-prune freeze, post-enactment pparams/committee/treasury/relation; branch suite 9,872/0).

- [x] **REVIEW-2026-09-28b (fresh-context review of `04863b9b5..60e75c228`, grok WS20/WS21)** — all five Highs and the Medium fixed and merged; the protocol-major addendum is filed separately below — all five Highs are the self-fork class (bean forges a block stock nodes reject), in code this campaign added:
  - WS20: held tx whose COLLATERAL was spent on chain is kept (adopt re-check + R1/R7 index use spend∪ref only); `isAccountRelevant` omits `current_treasury_value` so the R1 fast path skips the treasury re-check; `unreg_drep`'s withdrawal rejection lives in a side set v10 does not checkpoint (lost on resume). **FIXED (grok WS22) `5c2029b17`, merged `879cda2bb` (suite 9,888/0; merge tree == tested tip)** — collateral in the adopt re-check and R1/R7 index; `current_treasury_value` makes a tx account-relevant; full upstream DRep delegation semantics in `VoteDelegationState` (unreg clears `drepDelegs` at every PV, PV9 bootstrap re-delegation quirk, PV10 hard-fork `updateDRepDelegations`), so the negative answer is checkpointed state, not a side set. Owner-approved `VoteDelegationStateTest` replacement.
  - WS21: forge-withhold gate publishes new pparams/sources BEFORE arming the withhold; the producer's epoch recheck runs BEFORE the pack (a rebuild armed mid-pack is not caught); Medium: η veto uses the Conway 4k/f window for pre-Conway holes. **FIXED (grok WS23), merged `85a0615ea` (branch suite 9,896/0; code tree == tested tip; merge suite with WS26 on `51a0680e4` 9,900/0)** — was: arm-before-publish `2ae40d211` and post-pack recheck `3088ecb25` committed (Supervisor-reviewed); η per-era window with the owner-approved WS13 test edit in progress; addendum: `setProtocolMajor`/`setDijkstraTip` change the effective major without arming a rebuild, and the enact sink calls them AFTER `setProtocolParams`'s rebuild, so a 9→10 hard fork keeps a held set judged under the old major.

- [x] **REVIEW-2026-09-28c (fresh-context review of `60e75c228..f673fcfa9`, grok WS25) — ALL FIVE FIXED, fast-forwarded**: WS30 `1b4d42f49`..`a61d22704` (no false boundary on TRUST resume: refuse TRUST without a persisted pulser freeze, then a point-hash checkpoint SIDECAR restores it; Conway freeze stake refreshed after the deposit return; suite 9,915/0) and WS29 `0e3190995`..`eb1eb1d43` (DRep certificates folded in wire order; enacted major seeded from Shelley genesis on from-genesis and fed at every boundary; PV10 `updateDRepDelegations` migration; gov checkpoint format 2 carries `drepDelegs` + major, format 1 refused on TRUST; suite 9,925/0). The one-block-late migration residual is DORMANT: the first block of the first PV10 epoch carries no certificate on preview (743), preprod (181) and mainnet (537) (Koios, 2026-09-29). DEPLOY NOTE: the first restart after upgrading is one cold refold (no sidecar, gov format 1). Was:
  - High: from-genesis never sets the DRep-delegation major. `GovernanceTracker`/`LedgerState` default to 10, and `setProtocolMajor` has two callers, both snapshot-only. So the PV9 bootstrap re-delegation quirk (`Deleg.hs`, issue #4772) never applies, and the PV10 `updateDRepDelegations` migration (`HardFork.hs:75-105`, run from `Epoch.hs:367-374`) never runs. DRep stake and ratification diverge on a from-genesis preview/preprod replay. The recurring enact sink updates only the mempool major.
  - High: `VoteDelegationState.applyAll` applies a transaction's certificates grouped by type (DRep regs → unregs → stake deregs → vote delegations), not in wire order. Example: `vote_deleg S` then `unreg_cert S` leaves S delegated; upstream CERTS is a left fold. This affects the post-bootstrap path live nodes run.
  - High: after a TRUST resume (#157), the first replayed block is mid-epoch, and `RatifyMonitor.applyBlock` treats it as a boundary (`lastMonitoredEpoch = Long.MIN_VALUE`). It ratifies, prunes and freezes a mid-epoch gov state. The next real boundary then enacts and returns deposits one epoch early. Risk: the reward balance goes above the network's, and the #204 drain rule rejects a full withdrawal ⇒ wedge.
  - Medium: the Conway freeze reads DRep stake before enacted/`removedDueToEnactment` deposit credits (W36 has `refreshFreezeStake`; Conway does not).
  - Medium: PV9 `drepDelegs` multi-sets and the major are not in the gov checkpoint; rollback rebuilds the reverse sets from the account map.
  - Fixes: grok WS29 `fix/ws25-drep` (wire order, enacted major + migration, checkpoint), WS30 `fix/ws25-ratify` (resume freeze, Conway stake refresh).

- [x] **BLOCKER — CBOR-DEPTH — FIXED (grok WS31) `a67a26461` + `44068d01a` + `c934f0df0` (owner-approved `CborSkipTest` replacement), fast-forwarded to `c934f0df0` (suite 9,910/0, 0 cached)**: `skipValue`'s work stack is bounded by the reader's remaining input bytes (no fixed depth cap, as upstream); Plutus `Data` validation is heap-iterative at the maxTxSize bound; the real preprod block passes follow, boot replay, tx-submission and serve. Was: `CborReader.skipValue` refuses nesting deeper than 8,192 (`MAX_NESTING_DEPTH`, an old constant). Real preprod block `bac1660208e7a8f63f…` at slot 133,883,340 (tx `f90dce5765108da9…`) carries a native script nested 10,773 deep; the chain accepted it. Bean REJECTS it on the follow path (`NodeFollower.validateFetchedBlock:1529` → `BlockView.decode:212`), on boot replay (`ImmutableChunk.blocks:114`), and when serving. Upstream decoders have no depth cap; depth is bounded only by maxTxSize/maxBlockBodySize, so anyone can put such a tx on mainnet and wedge a bean node, whatever the enforcement posture (it is a decode failure). Fix: grok WS31 `fix/cbor-depth` — iterative skip, every recursive walk stack-safe at the size bound. Owner notified 2026-09-28. The darwin-2 preview/preprod producers are not running (only leios), so nothing is stuck today.
- [x] **V3-REWARD-PHASE2 — BLOCKER, FIXED (grok WS32) `455d88f46`, fast-forwarded (suite 9,904/0, 0 cached)**: bean's Plutus `serialiseData` encoded integers wider than Word64 as one definite bignum; upstream `PlutusCore.Data.encodeInteger` wraps the magnitude in `encodeBs` (64-byte indefinite chunks). Proven a real single-peer FOLLOW REJECT of preview slot 122,907,347 (not a harness artefact: the tables-v2 boot re-evaluation still failed 7/7); after the fix 7/7 valid and the preview soak window has 0 phase-2 divergences. Was: 7 real preview txs (slots 122,907,347–123,479,768) where bean says phase-2 INVALID ("Encountered error term", V3 REWARD purpose) but the chain says `is_valid=true`. Phase-2 is enforced on single-peer follow, so if production shares it this is BLOCKER class. First suspect: the soak ran on `817dbb46f`, before WS18b, and may have reopened a stale store. Grok WS32 `fix/v3-reward-phase2` is ruling that out, then diffing the V3 ScriptContext.
- [x] **DIJKSTRA-LIST-REDEEMERS — FIXED (WS28) `94df3bd46` + `245ba412a`, fast-forwarded to `1bf13da0e` (suite 9,952/0, 0 cached)**: the era decoders enforce the upstream redeemer-container rule — non-empty from PV9 (both forms), list form refused at PV12 — with no byte re-parse on the block path and no fail-open catch; owner-approved fixture re-encode (`9b950ea7e`) and guard repin (`1bf13da0e`). Was: upstream `Alonzo/TxWits.hs:552-583` (`a8202cd7f3`) refuses list-encoded redeemers from PV12 and requires non-empty redeemers from PV9; bean has no PV12 check, so the magic-164 mempool/forge can carry a tx stock nodes cannot decode. Grok WS28 addendum.
- [x] **WS23 addendum — protocol major is a parameter — FIXED for setter calls (WS23c `36724d532`, fast-forwarded; suite 9,940 with only the P-EQ flake, class rerun green). Residual WS43: the Dijkstra-tip SUPPLIER flips the major with no setter call; publish the judged-under major in the forge sources.** Was: `setProtocolMajor`/`setDijkstraTip` change `effectiveProtocolMajor()` without arming the forge withhold or a rebuild; the enact sink calls them after `setProtocolParams`'s rebuild, so a 9→10 hard fork keeps a held set judged under the old major. Grok WS23.

- [x] **SOAK-WDRL-MAINNET-500ADA — FIXED (grok WS34) `b6c94150b` + `a3451cb48` + `f45dfa41a`, fast-forwarded (suite 9,930/0 apart from the known relay mux flake; class rerun 4/0)**: snapshot boots never read `PState` fields 2 and 3. The mainnet e652 snapshot's `psRetiring` held pool `f340eef5…` → 653, so POOLREAP never refunded its 500 ADA (Koios: one `refund` reward). Now both seeds import `psRetiring`, `psFutureStakePoolParams` (7 pools on mainnet e652; activated inside POOLREAP after SNAP, as upstream Conway `Epoch.hs`/`PoolReap.hs`), and the per-pool `spsDeposit` used for the refund (to the treasury when the reward account is unregistered). Checkpoint writes v11/v12 only when those maps are non-empty. Was: slot 196,855,068, tx `b285b777…` withdraws exactly 500,000,000 lovelace (= mainnet poolDeposit) from a reward account bean holds at 0 ⇒ `IncompleteWithdrawals`, which is ENFORCED on single-peer follow (wedge) and is also a σ error. First suspect: a pool-retirement deposit refund (POOLREAP) missing, e.g. a retirement already scheduled in the snapshot. Grok WS34.
- [x] **SOAK-WDRL-PREPROD-UNDERCREDIT — ROOT CAUSE COLLATERAL-FEES (WS35), FIXED by WS44** — was: 16 withdrawals where bean's reward balance is 1–8,636 lovelace SHORT of what the chain withdrew; not proportional to balance ⇒ likely per-pool reward differences at the boundaries crossed. Same wedge/σ class. Grok WS35: σ oracle over the preprod window, first divergent field vs Koios.

- [x] **REVIEW-2026-09-29 (fresh-context review of `f673fcfa9..c2792e458`, Claude WS37/WS38) — FIXED and fast-forwarded: WS39 settled-tracker parity (`52b6f84f7`..`ae4297ad8`: DRep major seeded on the settled pair and on TRUST, RatifyDecisionLog replays every live RATIFY input into the settled checkpointer, migration rollback, never throws into the live fold), WS41 RATIFY liveness (`b980d669c` capture stored before the tally, `7889548f6` fork path gated on ratify.enact, `8b8a483ac` TRUST gate epoch check + volatile hand-off), WS42 from-genesis RATIFY + deploy-gate balance (`231f7ffa0`, `7cf31633f`), WS43 published forge major + Dijkstra-tip drift (`f613b60ab`); stack suite on `ae4297ad8` 9,977/0, 0 cached. WS40 pool re-registration staging `459d2085c` + owner-approved test edits `47f15254d` (suite 9,984/0): a re-registration goes to future params (newest wins), activates in POOLREAP (after SNAP on Conway, before on Dijkstra), cancels a pending retirement; VRF binding follows. Follow-ups WS47 (duplicate-VRF rule, GetPoolState future map).** Was: findings verified in source where noted:
  - WS37 H1 (regression from WS29, verified): the settled checkpointer's own σ/gov trackers are never seeded with the DRep-delegation major (default 9) ⇒ VERIFY divergence noise, wrong delegations after TRUST. WS38 H2 (older): those trackers have no RATIFY wiring ⇒ no enacted/removed deposit returns, no pruning ⇒ resumed σ short by deposits (drain-rule wedge), possible double ratification. Fix: WS39 (settled-tracker parity).
  - WS37 H2 (from WS34) + H3 (older): pool RE-registrations applied to the live map at once (upstream stages them in future params, activates in POOLREAP after SNAP in Conway); a snapshot-seeded pending entry overwrites a later chain re-registration ⇒ VRF-binding or reward/withdrawal wedges. Possibly the preprod shortfall (WS35 testing). Fix: WS40.
  - WS38 H1: one tally exception leaves no freeze and RATIFY enacts nothing forever (and forks crossing later boundaries become STATE_UNAVAILABLE ⇒ single-peer refuses). M1 (verified): the fork path uses the frozen pulser even with `ratify.enact` off, while the tip does not. L2: sidecar gate/install epoch mismatch; unsafe publication of `pulserSidecar`. Fix: WS41.
  - WS38 M2: production from-genesis boots build NO RatifyMonitor (null base point) ⇒ no deposit returns / L-GOVPARAM, and WS29's from-genesis migration never runs; L1: deploy-gate reward check compares a balance with one epoch's credit. Fix: WS42.
  - Low, deferred: WS37 L2 (PV9 delegator sets for unregistered DReps, from-genesis replay only). DEPLOY NOTES (WS37 L3): the first boot after upgrade is a full refold (gov format 1 / no sidecar ⇒ no TRUST); ledger checkpoint v12 cannot be read by an older binary, so a binary rollback also refolds.

- [x] **COLLATERAL-FEES — FIXED (WS44) `be2d878db`..`21ed40223`, fast-forwarded (suite 10,060/0)**: the UTxO sink computes each phase-2-invalid tx's collateral balance (upstream `collAdaBalance`) against the parent state and writes a DURABLE block-hash-keyed record (`db/<net>/collateral-fees`, fsync, torn-tail safe); σ accrues it instead of key 17 on every path (follow, boot replay serial/parallel, TRUST, multi-fork, deep re-anchor, settled checkpointer, from-genesis σ-only rebuild with a one-time scratch-UTxO backfill); a missing record quarantines σ (no leading), never guesses; EB is_valid=false entries skipped by σ as by the UTxO fold. Full preprod soak: phase1Divergences 16 → 0 over 163,838 txs; treasury/reserves/fees/proposal deposits = Koios entering 312–315. DEPLOY NOTE: nodes that folded such a tx on an older build keep short pots until σ is re-folded (a snapshot restart without TRUST, or the forced first-boot refold). Offline `MultiEraStakingReplay` still uses key 17 (no UTxO). Was: for a phase-2-invalid tx upstream adds `collAdaBalance` (resolved collateral inputs' coin minus the collateral return; cardano-ledger `a8202cd7f3` `Babbage/Collateral.hs:30-41`, `Babbage/Rules/Utxo.hs:491-494`) to `utxosFees`; bean's `LedgerState.accrueCollateralFees` adds `total_collateral` (key 17), 0 when absent. Preprod epochs 312/313 had 11/63 such txs: fee pot short 57,051,552 / 361,751,108 ⇒ every reward short (1–8,636 lovelace per account). A bench patch crediting the resolved collateral makes the full preprod soak exact (pots entering 312–315, 60/60 account credits, 0 of 16 divergences). OLD BUG: every deployed bean node that folded such a tx holds short rewards. Fix: WS44 (UTxO sink computes the balance, hands it to the σ tracker; settled replay via the decision log).
- [x] **PROPOSAL-DEPOSIT-TOTAL — NOT A NODE DEFECT (WS45, `f2664f9cf` + `3ccd0e6a7`, fast-forwarded, suite 10,026/0)**: the +2e9 were two children of an expired parent (`78a9aafe…#0`); upstream removes descendants with the expired action (`Proposals.hs:465-504`, `Epoch.hs:318-333`) and the node does too via `RatifyMonitor.removedDueToEnactmentForEpoch`, but the monitored soak never built a RATIFY monitor. The soak now composes the node's governance (`ReplayGovernance`) and matches Koios at all four boundaries. Deferred: descendants return late in the degraded modes that already warn (needs proposal lineage in the checkpoint). API `LedgerAccountingGovernanceState.enact` gap → WS50. Was: bean's gov proposal-deposit total entering preprod 313/314/315 is +2e9 over Koios. Not yet in the pots. RCA: WS45.
- [x] **TRUST-RESUME-GOV — FIXED (WS46) `ed07f7379` `012f0d30b` `d612b5607`, fast-forwarded (suite 9,992/0)**: a TRUST resume past the one-shot boundary keeps the checkpoint's major/reward params (the served pparams/validator/mempool still take E+1, which TRUST starts at E); pulser sidecar format 2 refuses pre-WS39 sidecars (one cold refold); committee hot keys persisted in the sidecar and required on TRUST. Follow-ups WS48: committee MEMBERSHIP on TRUST, and bean never prunes non-member hot keys at the boundary (live path, upstream `Epoch.hs`). Was: on TRUST the one-shot GovernanceEnactor re-fires at the first replayed block (can regress params); committee hot keys authorized after the snapshot are lost; pre-WS39 sidecars (major 9, no deposit returns) are not refused in-band. Fix: WS46.
- [x] **MONITOR-REWARD-HISTORY — FIXED (WS33) `7f0a52765`**: reward/cert-history pins pre-checked for staleness (journal retention) and counted stale, not divergent. Was: a backlogged async MONITOR job reads a reward history no longer retained and counts it as a genuine divergence (40% of judged at tip); MONITOR only logs, but `divergentBranches` is not trustworthy until fixed. Fix: WS33 follow-up.

- [x] **POOL-VRF-DUPLICATE + GETPOOLSTATE (WS40 out-of-scope) — FIXED (WS47) `03c408471` + `63d56f5de`, fast-forwarded**: upstream `VRFKeyHashAlreadyRegistered` (cardano-ledger `a8202cd7f3` `Shelley/Rules/Pool.hs:264-306`, from major 11) enforced at mempool admission and forge, count-and-log on the block path (`MonitoredRule.POOL_VRF_DUPLICATE`); N2C `GetPoolState` now serves the staged future params. Not done: the one-time pre-hard-fork legacy duplicate-VRF migration (no pre-crossing history to verify against).
- [x] **COMMITTEE-STATE (WS46 findings) — FIXED (WS48) `fc4b7584c` + `1901919e0`, fast-forwarded (suite 10,024/0)**: committee hot keys are pruned to the enacted committee at each boundary as upstream (`Conway/Rules/Epoch.hs:345-347,423-427`; Dijkstra `:185,205`), rollback-exact and replayed into the settled checkpointer; TRUST restores the enacted committee from the freeze (pulser sidecar format 3; formats 1–2 refused ⇒ one cold refold). Follow-ups WS49: TRUST with ratify.enact serves E+1 pparams until the next boundary; hot keys should be captured pre-block; replay-harness prune.

- [x] **WS49 — TRUST pparams + freeze timing (WS48 follow-ups) — FIXED `b2c230c18` `20e35ecfb` `543d3d1c4`, fast-forwarded (suite 10,030/0)**: with ratify.enact a TRUST resume serves the freeze's latest enacted pparams (not the one-shot's E+1); committee hot keys captured pre-block like the rest of the frozen gov (upstream pre-body snapshot); the from-genesis replay harness prunes hot keys.
- [x] **WS50 — governance cleanups — FIXED `b940fc826` + `1fd98213d` (rebased), fast-forwarded to `d7fee8133` (suite 10,034/0)**: `LedgerAccountingGovernanceState.enact` removes and refunds siblings/descendants in one step (`idsRemovedByEnactment`); `RealDbSoakRunner` trackers seeded with the DRep major.

- [x] **REVIEW-2026-09-29b (fresh-context review of `c2792e458..d7fee8133`, Claude WS51/WS52) — ALL FIXED, fast-forwarded to `f2b42759f` (stack suite 10,107/0)**: WS53 (duplicate VRF across the fold), WS54 (PV12 re-decode of held txs, noop-prune drift arm, tag-258 refused, Dijkstra RB witnesses at major 12 with owner-approved guard repin, atomic `setProtocolParamsAndMajor`), WS57 (sidecar restores the enacted relation, hot-key prune on skipped boundaries, exact slot+hash journal pin, per-block staleness recheck, gate counters on /metrics, sidecar format 4 refusing pre-WS44 checkpoints; the no-UTxO-pin fallback now WARNs — the stricter 'count unavailable' needs 9 characterization-fixture edits, deferred), WS56 (from-genesis RATIFY re-armed: the warm rebuild folds governance + σ + monitor together, proven byte-equal to the cold fold at 11 restart points; no durable RATIFY record — recomputed like upstream re-snapshots the pulser). WS56 DEPLOY NOTE (magic-164): the first boot replays RATIFY over the whole history, so σ gains the enacted/removed deposit returns (leadership and vote seats can shift towards the cold-fold values). Follow-up WS58: σ vs enacted treasury withdrawals / lifetime / reward params; monitor rollback across a boundary. Was: no stricter-than-network rule on the default follow/boot path:
  - WS51 H1 — FIXED (WS53) `bf9f7d3d8`: the duplicate-VRF check folds certificates in order within the tx and across the held set, exempting only the pool's ACTIVE vrf (a second re-registration to its own staged vrf collides, as upstream).
  - WS51 M1: list-form redeemers held across the PV12 transition survive (no re-decode; upstream re-translates, `Dijkstra/Translation.hs:53-67`); M2: `-Dcardano.bean.mempool.reval.noop` skips the major-drift check; M3: tag-258 redeemer lists accepted at PV 9–11 (upstream refuses any tag); L1: Dijkstra RB follow decodes witnesses at 9; L5: setProtocolParams/setProtocolMajor two-step window. Fix: WS54.
  - WS52 H1 (owner decision: revert now, fix properly): the from-genesis RATIFY monitor (WS42) runs on partial state after a WARM restart (σ-only replay, empty governance) ⇒ σ depends on restart history on magic-164. Reverted as `3ab399063` (suite 10,034/0, regression `Regression_ws52_no_genesis_ratify_monitor`); proper fix WS56 after WS44 (durable per-block record carries the RATIFY decisions; cold-vs-warm equality test).
  - WS52 L1: sidecar install does not restore the enacted relation; L2: async MONITOR evidence gaps (single staleness check, slot-based history clock vs reorgs, no-UTxO-pin fallback, counters only in logs). Fix: WS57. L3 (operational): the format-3 sidecar forces one refold on every TRUST node's first boot of this build — schedule away from node-1's elected slot.
  - Low, deferred: WS51 L2 (pre-PV11 duplicate VRFs uncounted ⇒ strict at admission only), L3 (misleading Dijkstra comments), L4 (σ DRep-major undo attribution, no effect on current networks).

- [x] **SIGMA-ENACTED-EFFECTS (WS56 gaps) — FIXED (WS58), fast-forwarded to `4d79e9af7` (suite 10,123/0)**: σ now applies an ENACTED TreasuryWithdrawals at the boundary (credit registered targets, debit the treasury; upstream `Conway/Rules/Epoch.hs` `applyEnactedWithdrawals`; the monitor no longer double-debits its next freeze) `16666b960` + owner-approved fixture correction `4d79e9af7`; σ follows an enacted `govActionLifetime` `c6ef73313`; a from-genesis σ stages enacted reward params `cc7b10814`; the RATIFY monitor rolls committee / parameter holder / relation back across a boundary exactly `3280c7423`. MAINNET EXPOSURE: 70 enacted treasury withdrawals since epoch 571 (804M ADA, last entering 650); a bean node that crossed those boundaries without re-seeding has a too-high treasury and short target balances (all targets later fully drained) — corrected by the first boot of the fixed build. Residuals: WS59 `f8803bf73` + `d2be4ad34` (suite 10,125/0; history squashed so the reverted attempt `e362db607` is not on integration; tree == tested `cfa4ffe98`) — governance's lifetime follows the monitor's enacted chain without ratify.enact, and with ratify.enact a rollback across a boundary re-delivers the pre-boundary pparams to served/validator/mempool. ~~STILL OPEN (Low): governance adopts an enacted lifetime one block late at the exact crossing block~~ **FIXED (WS68) `77d575d4d`** (stack suite 10,151/0): the monitor's pre-block capture adopts the enacted lifetime from `decidedPParamsForEpoch` (read-only, NO extra `candidateForEpoch` ask, so the first-ask freeze is untouched), staged for boundary undo / rollback / tally-throw.

- [x] **DEFLAKE + SINGLE-FLIGHT RACE (WS36, owner-approved de-flakes) — fast-forwarded to `e8d5e096f` (suite 10,126/0)**: product fix `5b323cb65` — `MultiPeerFollower.budgetedSessionFetch` released the single-flight slot in `whenComplete`, which could run after `get` returned, so the next sequential fetch was skipped (`CANNOT_FETCH`) until the ticker retried; now released synchronously on success (token compare-and-remove), timeout path unchanged. De-flaked without weakening assertions (each proven still red on its defect): P-EQ linearity by walk-node count `f6d1b9520`, catch-up ticker by idle-sleep count `29082b0d1`, relay unproxied peek window `bda28787f`, Mux bearer-close awaited `d59232b5f`, WS33 ENFORCE-before-adoption latch-based `e8d5e096f`.

## Not findings — tracked so they are not rediscovered

- [x] **P4 architectural debt — RESOLVED 2026-09-24: there are no 16 missing items.** The "18" is a
      miscount and a mislabel, and my earlier claim that 16 items were missing was wrong.
      Arithmetic: the review's own counts (`:31`) are Critical 2 · High 17 · Medium 37 (of which 16
      are graded Medium-High) · Low 24 = 80. The 09-23 matrix reads 2 / 17 / 16 / 21 / 18. Medium 37
      splits exactly into the matrix's 16 Med-High + 21 Medium, which leaves the matrix's
      "P4: Architectural Debt = 18" as the review's **Low tier of 24** — undercounted by six and
      relabelled as debt. The Low tier is not architectural debt: it holds real findings
      (F-TARGETSIZE, F-DEFERRED, F-TICK, M-BATCH2, C-BATCHACC, L-PARTIAL, P-VALUEAVAIL, O-GAUGE,
      S-IMM-FORCEORDER, and the rest). This file's "Low-Medium / Low" section contains exactly 24
      items — verified by count — so the whole tier is already tracked above and nothing is missing.
      The genuine architecture drift the review does record is **ARCH-GOD** (`FullNodeMain`, 6440
      lines) and **ARCH-DUAL**, both already listed under Medium. The matrix's 74 total is likewise
      the review's 80 with that same six-item undercount.
- [x] **RESOLVED 2026-09-25/26: L-SNAP fixed (`a9eed2151`) and followed up (34-byte keys, reader, verbatim datums; merged `b75ede16a`), proven end to end on a real 3.2M-output preview snapshot and cross-checked against Koios datum hashes.** — **L-SNAP is an unknown, not a sized item** — carried as High *and* listed among what the review
      explicitly did not verify this pass (`SnapshotLoader` MemPack not re-derived).

## Operational, not code

- [x] **ASYNC MONITOR LANDED (WS33, fast-forwarded to `7f0a52765`, suite 10,006/0): MONITOR judges after adoption on one bounded worker (budget k/4 of the NETWORK's k), against a pinned parent (UTxO + reward/cert history), a pin past the settled frontier / journal is counted stale and never judged; ENFORCE stays synchronous. Follow-at-tip: judged 148, stale 0 after dropping the over-conservative flush clause. MEASURED (grok WS27, 656 real preview blocks): the synchronous MONITOR gate delays adoption p50 64 ms / p99 6.3 s / max 9.6 s (overloaded host; blocks with redeemers p50 826 ms; phase-1 ≈ phase-2; OFF 0 ms). Owner decision 2026-09-29: ASYNC MONITOR (judge after adoption on a bounded worker; ENFORCE stays synchronous). Grok WS33 re-measured adoption p50 0.062 ms / p99 1.8 ms with the identical divergence set; a stale-pin guard is pending before it lands.** Was: BLOCKING BEFORE DEPLOY — measure the multi-peer gate's adoption-latency cost. F-P2MULTI
      (`1bbd5ea63`) made the `--peers` branch gate evaluate phase-2 script verdicts. The gate
      defaults to MONITOR, and only OFF skips evaluation, so **every multi-peer node — including the
      mainnet producer — now runs phase-2 on the follow thread before each adoption**, even though
      MONITOR never refuses. Nobody has measured it. Adoption latency drives forge freshness, and on
      mainnet the pool draws ~3 leader slots per epoch, so an orphan is the costliest failure it
      has. Time adoption with the gate in MONITOR on a soak node against the current bundle before
      deploying. If it is material, either make phase-2 evaluation under MONITOR opt-in or run the
      node with the gate OFF until the ENFORCE soak is planned. (Merged regardless: nothing is
      deployed from this branch, so the cost only exists once someone deploys it.)

- [~] **BLOCKING BEFORE ANY DEPLOY — node-1 must be given a mainnet genesis.** Owner 2026-10-01: "both". (1) nixops `476807c` (local, NOT pushed, NOT deployed) passes `--shelley-genesis ${./mainnet-shelley-genesis.json}` (blake2b-256 `1a3be38b…6d81` verified; the deployed build accepts the flag). (2) WS67 (ship `config/mainnet/shelley-genesis.json` as a built-in default) is REJECTED — **owner 2026-10-01: "All networks should use the relevant --shelley-genesis; we shouldn't hardcode any of those!"** Branch `fix/mainnet-genesis` is not merged; K-KPARAM's fail-closed test stays as is. **Same blocker on darwin-2:** bean-ops `ops/darwin-2/bean-node.sh` passes `--shelley-genesis` only for leios; preview and preprod launch without it, so the next bundle from this branch will refuse to boot them until bean-ops adds the flag and the genesis files are on the box. Owner decision
      2026-09-24 made k fail closed for **every** network: `SecurityParam.published()` returns empty
      for all magics and `resolve()` throws without a genesis. node-1 launches with
      `--network mainnet` and **no `--shelley-genesis`** (verified against its live
      `ExecStart` wrapper), and no mainnet genesis exists in the repo or on the host. The next
      bundle built from this branch will refuse to boot the live producer with *"no shelley genesis
      for network magic 764824073 … the node will not boot"*. Nothing is deployed yet — this is a
      local branch — but the nixops unit must pass `--shelley-genesis` first. Suggest shipping
      `config/mainnet/shelley-genesis.json` the way the repo already ships Preview's.

- [x] **FIXED `f189f178d` + `46baa3325`, merged `8dd619f87`**: gate skips dirs with their own `.git`; 3 undocumented config keys documented; `make policy-check` rc=0 in a nested worktree — **`make policy-check` fails `boundary-check` when any nested worktree exists.** The
      integration-wiring self-test walks `.worktrees/` and `.claude/worktrees/` and reports their
      projects as unwired ("Add them to INTEGRATION_PROJECTS"). Hit while the L-CERT and agent
      worktrees were present. The secret-scan gate this used to fail on is now fixed (`b7c74b2c6`)
      and 15 gates pass, so this is the next one down. Either exclude nested worktrees from the
      scan or prune worktrees before running it.

- [x] **FIXED `9a93513c8`, merged `8dd619f87`**: `SettledBlockFixtures` builds real-header synthetic chains that pass production content verification; K-KPARAM test moved onto the real boot path (`56f60576f`, owner-approved) — **S-IMM-CRC makes synthetic-block fixtures unusable through the production boot path.** Not a
      defect in either fix — the verifier correctly refuses bytes that do not hash to the identity
      they are indexed under — but any test that plants `new ChainDb.Block(...)` with a made-up hash
      and then reads it back through `FullNodeMain.openChainDb` will now get a `StorageException`.
      Caught when K-KPARAM's `aTwoHundredDeepRollbackIsRefusedOnMagic164` met the merged S-IMM-CRC.
      Worth a note wherever synthetic block fixtures are documented.

- [x] **Mithril verdict — CONFIRMED** (read-only node-1 check, 2026-10-01): "mithril: submitted single
      signature for MithrilStakeDistribution beacon epoch=658 (ACCEPTED)" at 2026-09-26T21:50:52Z. (was: a
      `submitted single signature` at/after 2026-09-26T21:44:51Z confirms the key-label fix; silence
      through 2026-10-01T21:44:51Z falsifies.)
- [ ] **Merge `fix/l-cert-verify-eb-certificates`** — 422 tests green, not fast-forwarded to master. On the integration line since `26635c238`; what remains is the owner's master fast-forward of the whole integration branch.
- [x] **Publication** — the integration history cannot be pushed: commit `39665d1d1` carries a PoolTool API key that cannot be rotated (the push-secret gate blocks it; never use `BEAN_ALLOW_SECRET_PUSH`). Owner 2026-10-01: fresh-root export, tag the old, replace origin/master. Done: tag `archive/master-pre-fresh-root-2026-10-01` → old origin/master `143c96175` (pushed); origin/master REPLACED by the signed fresh root `de303ff` (one commit, tree == tested `a261875c5`, push gate PASS, `--force-with-lease` on `143c96175`). Re-signed on owner instruction with committer `moritz.angermann@gmail.com` (author stays the zw3rk address), because GitHub's copy of key `6A303B6131E529AC` lacks the zw3rk identity: origin/master = `86ab4b4`, GitHub **Verified**. Push note: `~/.netrc` holds a GitHub token without `workflow` scope that git sends before any helper; push with the `gh` token instead. Later integration commits reach the public line by cherry-picking onto the fresh root (same tree at the base), never by pushing this history.

