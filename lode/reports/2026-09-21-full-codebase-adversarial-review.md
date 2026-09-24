# Full-codebase adversarial review — 2026-09-21

**HEAD:** `22ca59b378543ac6ab5ef783862d92f43c7a2015`  
**Branch:** `fix/leios-vote-seed-on-subscribe`  
**Predecessor:** `lode/reports/2026-09-18-full-codebase-adversarial-review.md` (HEAD `a0ac351aa`), 17 commits ago.  
**Method:** eleven independent read-only collector passes (Conway ledger; Dijkstra/era/CBOR; consensus; follow path; Leios; network/mux/diffusion; storage; Plutus; mempool; the 17 recent commits + observability; crypto), each with a narrow remit and a file:line evidence requirement — then a lead re-read of every finding graded High or above at the cited lines before it was accepted. Collector claims the lead could not reproduce at the source were dropped or downgraded to PLAUSIBLE with the unverified link named. Old reports were leads only; every status below is a current-source check.

This is a risk-led assessment of 804 main sources (~234 k lines) and 1 374 tests, not a line-by-line attestation. The production follow / validate / forge / Leios / storage paths were read in depth; the small modules (cbor, mux, crypto-ffi-sodium) were read through; large modules were inventoried and then read where the risk is.

**Severity:** **Critical** — a supported default configuration lets an adversary fork bean off the network, apply state the network never applied, or take its keys. **High** — bean admits/forges what the network rejects (self-orphan or split), silently diverges in derived state, or can be stalled/exhausted remotely on a live path. **Medium** — narrower integrity, resource or dual-path defect, or a High that needs a non-default flag / a rare fault. **Low** — bounded, latent, or diagnostic.

**Posture caveat.** As on 09-18: bean's honest self-report is that several gates default MONITOR / OFF. A rule that exists behind a default-off flag is a **default-admission** defect, not a closed one. This report also adds a second caveat the 09-18 report did not need: **several rules bean's own conformance catalogue grades CONSENSUS-CRITICAL are not in the code at all** (collateral witness need, refund bound, pool-retirement epoch bound, `maxRefScriptSizePerTx`, `auxiliary_data_hash` on the block path, segregated-body vector arity, `block_body_size` equality, VRF key binding). Those are not posture questions.

---

## Executive verdict

The six fixes landed since 09-18 are mostly real: `M-BATCH` and `L-VOTE` are closed cleanly; `L-GB`/`L-SLOT` are closed on the UTxO axis; `L-GOV` is closed for RBs and certified EBs; `L-RAT` closes the treasury bound. Two of them are incomplete in ways that matter (`L-FEE` is not applied on the era bean actually runs; the `L-RAT` retry cannot recover the case it was written for) and one introduced a new defect (`bb245a21f` prices ex-units before capping them on the block path).

The headline, however, is not the fixes. This pass went one layer below the 09-18 report — into header cryptography binding, the forge's dependency oracle, the Leios certificate, the CEK's error timing, and the mempool's trust in wire flags — and found **two Critical and seventeen High defects that were not in any prior register**, most of them CONFIRMED at the source and reachable at the shipped default:

- **K-VRFBIND (Critical).** bean never checks that a header's VRF key is the one the pool registered. Any registered pool — with the live `leadership.off` posture, anyone at all — can grind VRF keys, lead every slot, out-length the honest chain, and bean follows it while every stock node rejects it. This is `VRFKeyWrongVRFKey`, one of the three VRF clauses in Praos, and it is missing. An in-tree regression documents it as "characterisation, not a fix".
- **L-CERT (Critical, Leios).** bean folds a certified Endorser Block's transactions into live UTxO on the strength of one bool in the header. The certificate is never decoded; neither of the two verifiers in the tree has a production caller. A slot leader can make bean apply arbitrary EB transactions the network never applied.
- **M-ISVALID / M-FORGEDEP (High).** Any peer can hand bean an `is_valid=false` flag that bean forges verbatim into `invalid_transactions`; and every pre-pack forge filter (TTL, EB reservation) can orphan a dependent transaction. Both make bean forge blocks every stock node rejects, at zero cost to the attacker.
- **A family of "bean accepts what the network rejects" decoder gaps (D-BVEC, D-AUX, D-BSIZE, D-HDRARITY, L-REFUND, L-COLW, L-PRET, L-RSS, P-CTXERR, P-FORCE)** — each one lets a slot leader craft a block that bean adopts and the network refuses, or a transaction bean admits and forges that the network refuses.
- **Silent derived-state divergence (L-PPFREEZE, L-RWPP, L-RATFRZ, K-KPARAM).** Rewards computed from live instead of frozen pool parameters; ρ/τ/a₀/nOpt frozen at boot; RATIFY's electorate frozen at the snapshot; k hardcoded to 2160 on networks whose k is 108 or 432.
- **Remote exhaustion (N-SINK, L-VFLOOD, P-DATACOST).** ~119 MiB of never-drained mux buffers per inbound connection; O(committee) BLS pairings per junk vote × 65 536 per message; constant-cost Data builtins that do an unbudgeted O(bytes×depth) walk.

**Is it safe to run as a mainnet block producer?** Not against an adversary who is a registered stake pool or a connected peer. The network is not endangered by bean — bean's invalid blocks are simply orphaned — but the operator is: K-VRFBIND lets a low-stake pool hijack bean's view of the chain and make it forge on a fake fork, and M-ISVALID / M-FORGEDEP / L-REFUND / L-COLW let any peer make bean's leader slots produce rejected blocks. On magic-164 the Leios producer additionally has L-CERT, L-VOTEID and L-GOVPARAM. The engineering is deep and much of it is exact (the "checked and clean" lists below are long and specific), but the exposed surface today is a producer whose correctness against honest input is well evidenced and whose correctness against a hostile SPO or peer is not.

**Counts (work items, not CVSS):** Critical 2 · High 17 · Medium 37 (of which 16 are graded Medium-High) · Low 24 — 80 in all, plus architecture drift. Of the 27 known-open items from 09-18: 3 FIXED (L-W35, L-SLOT, L-GOV), 2 PARTIAL (N-TXS, L-GOV2), 22 OPEN.

---

## Coverage

| Domain | Collector | Lead re-read (High+ items) |
|---|---|---|
| Conway ledger: fee/witness/cert/gov/RATIFY/boundary | yes | L-REFUND, L-COLW, L-PRET, L-PPFREEZE, L-RATFRZ, L-RWPP, L-EXU, L-ENACT2, L-FEE-DJ |
| Dijkstra / era dispatch / CBOR leniency | yes | D-BVEC, D-AUX, D-BSIZE, D-POP; D-ENV anchor |
| Consensus: fork choice, nonce, header, forge, trackers | yes | K-VRFBIND, K-KPARAM, K-FPARAM, K-ETASWALLOW, K-GOVGUARD, K-COMPOSITE3, K-OBSOLETE |
| node-app follow / adopt / validate wiring, `-D` audit | yes | F-P2MULTI, F-SINKROLL, F-SNAPWARN |
| Leios: vote, cert, EB closure, committee, BLS keys | yes | L-CERT, L-VOTEID, L-VFLOOD, L-GOVPARAM, L-POPDST, L-BODY10S, L-KEYREG1ST, L-ENVREGEX, d2e08f133 |
| Network: mux, handshake, responders, PROXY, relay auth | yes | N-SINK, N-PROMO, N-BFPRE, N-ACCLOG, N-PXSPOOF |
| Storage: LSM, ImmutableDb, ChainDb, checkpoints, eb-txs | yes | S-IMM-CRC, S-EBTX-GROW, S-IMM-DIRSYNC, S-IMM-ENOSPC |
| Plutus: CEK, builtins, costing, Flat, ScriptContext | yes | P-CTXERR, P-FORCE, P-DATACOST |
| Mempool: admission, eviction, prune, forge packing | yes | M-ISVALID, M-FORGEDEP, M-BATCH2, M-HASTX |
| The 17 commits since 09-18 + observability | yes | all six named fixes independently; R-/O- items |
| Crypto: VRF/KES/BLS/Ed25519/FFM | yes | C-KESOC, C-KESGEN; verify-site table |

**Not done, explicitly:** no tests were executed (`make policy-check` is RED for the known stale gitleaks entry and was not re-run; the full suite was not run); no live-network soak; the out-of-repo authenticated relay listener (N-PROMO's relay half); cardano-ledger / plutus sources were not available in this tree, so every "upstream does X" statement rests on the reviewers' knowledge of the reference and is marked PLAUSIBLE where that is the load-bearing link (D-HDRARITY, P-CASECONST, P-LISTMEM, P-VALUEAVAIL); `SnapshotLoader` MemPack (L-SNAP) not re-derived; `HardForkApplyTxErrCodec` encode side; `OutboundN2nCaptureTransport`; `PeerSelectionRuntime` scheduling; the N2C `GetUTxOWhole` result bound; `LedgerSnapshot`/`CertState` codec round-trip under malformed CBOR; whether a tag-1/8 deregistration drops a DRep vote delegation on the production fold; follow-side BBODY `maxBlockExUnits`.

---
## Prioritized finding register

Ordered by real-world risk to the running producer. **Status:** C = CONFIRMED at the source by the lead; C/P = confirmed mechanism, one link PLAUSIBLE (named in the finding); P = PLAUSIBLE. **New** = not in any prior register.

| ID | Sev | St | Problem | Module | Activation |
|---|---|---|---|---|---|
| **K-VRFBIND** | Critical | C | Header VRF key never bound to the pool's registered `vrfKeyHash` (`VRFKeyWrongVRFKey` absent) → grindable leadership, bean follows a chain the network rejects | consensus / node-app | default, every network, both topologies |
| **L-CERT** | Critical (Leios) | C | Certified EB folded on header field 10 alone; no inbound Leios certificate ever decoded or verified | node-app/leios | default, magic-164 |
| **M-ISVALID** | High | C | Peer-controlled wire `is_valid` stored and forged verbatim into `invalid_transactions` | ledger-conway / consensus | default, any peer |
| **M-FORGEDEP** | High | C | Forge dependency oracle receives the *filtered* snapshot; a child of a TTL- or EB-reserved parent is packed → `BadInputsUTxO` | node-app / ledger-conway | default (TTL); Leios producer (EB) |
| **K-KPARAM** | High | C | k compiled to 2160; magic-164 k = 108, Preview 432 → 20× / 5× over-deep rollback, no deep-fork ban | consensus / node-app | default, non-mainnet |
| **F-P2MULTI** | High | C | Phase-2 never evaluated on `--peers`; banner prints `phase-2 : follow enforce (halts)`; caveat vanishes when the ledger gate is armed | node-app | default `--peers` |
| **L-REFUND** | High | C | Cross-tx `unreg_cert` refund credited unbounded to value conservation → arbitrary mint in bean's view | ledger-conway | default |
| **L-COLW** | High | C | Collateral inputs contribute no vkey-witness need unless the *Byron* bootstrap gate is on | ledger-conway | default |
| **L-PPFREEZE** | High | C | Rewards computed from *live* pool params, not the frozen `go` snapshot's | ledger-conway | default; every pool re-registration |
| **P-CTXERR** | High | C | V1 ScriptContext translation fabricates (inline datum / ref script / ref input / Byron output) where the reference fails the tx | ledger-conway | default; V1, Byron any version |
| **P-FORCE** | High | C | Builtin over-force / under-apply errors deferred to saturation or halt; a discarded mis-forced builtin succeeds | plutus-uplc | default, all versions |
| **P-DATACOST** | High | C | Constant-cost Data builtins do an unbudgeted O(bytes×depth) re-decoding walk | plutus-uplc | default; mempool + follow |
| **D-BVEC** | High | C | Segregated body vectors not length-checked; short witness vector padded with an empty set | ledger-conway | default follow |
| **D-AUX** | High | C | `auxiliary_data_hash` and metadatum bounds enforced only in the mempool, never on the block path | ledger-conway | default follow / Gate B |
| **N-SINK** | High | C | ~119 MiB never-drained mux reassembly per inbound connection; per-IP cap waived for the loopback forward | network-mux / network-protocols | inbound public N2N |
| **N-PROMO** | High | C/P | Producer sends `MsgInit` on protocol 4 before the relay can promote its allowlist — the recorded mux-4 kill | node-diffusion | relay backhaul |
| **L-VOTEID** | High | C | `voter_id` unauthenticated; recovery scan accepts a re-stamped vote → invalid cert or suppressed own certification | consensus/leios | magic-164, any peer |
| **L-VFLOOD** | High | C | O(committee) BLS pairings per junk vote; 65 536 per message; on the drain thread under the RB monitor | consensus / network-protocols | magic-164, any peer |
| **L-GOVPARAM** | High | C | Leios params (committee size, τ, EB limits) read once from the genesis file; enacted changes ignored | node-app | magic-164 |
| L-EXU | Med-High | C | **New in bb245a21f:** block path prices ex-units before capping → `ArithmeticException` escapes (single-peer wedge) or negative minFee | ledger-conway | default; SPO block |
| L-FEE-DJ | Med-High | C | L-FEE not applied on the Dijkstra path (Gate B): 2-arg `requireFeeAndSize` prices no script term | ledger-dijkstra | magic-164 |
| L-ENACT2 | Med-High | C | L-RAT retry no-ops after a partial fan-out; validator/mempool stay on stale pparams, boundary marked done | node-app | default, snapshot boot |
| L-PRET | Med-High | C | Pool-retirement epoch bound never validated; `ProtocolParams` has no `eMax` | ledger-conway | default |
| L-RWPP | Med-High | C | ρ/τ/a₀/nOpt frozen at boot; no enact sink refreshes them | ledger-conway / node-app | default; latent until enacted |
| L-RATFRZ | Med-High | C | Live RATIFY tallies a live DRep distribution against a snapshot-frozen electorate; unknown DRep = expired; feeds deposit return → σ | ledger-conway / node-app | default, snapshot boot |
| L-RSS | Med-High | C | `maxRefScriptSizePerTx` (204 800) not enforced anywhere | ledger-conway | default |
| D-BSIZE | Med-High | C | Declared `block_body_size` never compared with the actual body (`WrongBlockBodySizeBBODY` absent) | network-protocols | default follow |
| D-HDRARITY | Med-High | C/P | Live header decoder discards every array arity; bean's own `PraosHeader` rejects the same bytes | network-protocols / consensus | default follow |
| D-POP | Med-High | C | Tag-19 PoP verified only in Gate B; mempool and block apply store the key unverified; javadocs claim otherwise | ledger-conway / node-app | magic-164 |
| L-POPDST | Med-High | C | Gate B PoP rule resolves the DST from a property defaulting to `SIGNING_SUITE`; W36 committee uses `POP_SUITE` | crypto / node-app | magic-164 unless `-D…pop.dst=pop` |
| L-BODY10S | Med-High | C | Standing notify thread still blocks 10 s on `fetchBlockOrNull` (N-TXS not closed) | network-protocols | magic-164 |
| S-IMM-CRC | Med-High | C | ImmutableDb has no content integrity; the index hash is never checked against the bytes; restart replay trusts it | storage | default; media fault |
| S-IMM-DIRSYNC | Med-High | C/P | New segment never directory-fsynced → `durableTip` (the overlay-checkpoint clamp) over-promises by one segment | storage | default; crash |
| S-IMM-ENOSPC | Med-High | C | Failed append leaves an untruncated partial record; scan heals in place before continuity checks → unopenable store | storage | default; disk full |
| C-KESOC | Med-High | C | `PoolKeys.loadFrom` never checks `kes.skey` ↔ op-cert hot key nor the op-cert cold signature → silent 100 % orphans | node-app | default producer |
| K-FPARAM | Medium | C | f = 1/20 hardcoded on the multi-peer validator; forge reads genesis | node-app | latent (all nets 0.05) |
| K-ETASWALLOW | Medium | C | From-genesis η engine swallows a fold failure; block stays adopted, VRF contribution lost | node-app | magic-164 producer |
| F-SINKROLL | Medium | C | `CompositeBlockSink.rollbackTo/begin/endReorgBatch` fan out with no containment (unlike `applyBlock`) | consensus | structural |
| N-BFPRE | Medium | C | BlockFetch preflight reads up to 4096 bodies / 8 MiB then answers `MsgNoBlocks` | network-protocols | inbound N2N |
| N-ACCLOG | Medium | C | One unthrottled WARNING per refused connection, pre-handshake (disk-full precedent) | network-protocols | inbound |
| D-IDXRANGE | Medium | C | `invalid_transactions` indices never range-checked; out-of-range = every tx valid | ledger-conway | W35 / segwit follow |
| D-REFTYPE | Medium | C | `script_ref` type and block/header era discriminants still `(int) readUInt()` (L-W35 class, every block) | ledger-conway / network-protocols | every block |
| D-TXOUT | Medium | C | Babbage TxOut decoded as an open map; no required keys; unknown keys skipped | ledger-conway | mempool / forge / EB |
| L-KEYREG1ST | Medium | C | Registration tool registers the FIRST envelope; runbook orders `[previous, current]` | node-app | operator |
| L-ENVREGEX | Medium | C | A malformed envelope is silently skipped by the regex loader; the documented all-must-load contract is false | node-app | operator |
| L-EBMEM | Medium | C | `LeiosRelayStore` retention is count-only (8192 × up to 1 MB) | network-protocols | magic-164 relay |
| S-EBTX-GROW | Medium | C | `eb-txs` sidecar unbounded under the default archival retention; its doc says otherwise | node-app / storage | default Leios node |
| S-LSM-COMPACT-HEAP | Medium | C | Compaction materialises every index record on heap on the fold thread although the input is sorted | storage | from-genesis; latent cliff |
| S-LSM-TRUNCATE | Medium | C | `truncate()` rewinds `nextRunSeq` before deleting; an IO error wedges every later flush | storage | reset path |
| S-IMM-FSYNCERR | Medium | P | Failed segment fsync retried then believed; `durableTip` advances over dropped pages | storage | fsync error |
| C-KESGEN | Medium | C | `slotsPerKESPeriod`/`maxKESEvolutions` compiled (129 600 / 62); devnet genesis says 60 | node-app | non-public nets |
| L-GOVPRUNE | Medium | C | Live `GovState` never drops enacted/expired proposals; post-snapshot proposals never expire | ledger-conway / node-app | default snapshot boot |
| L-PLEDGE | Medium | C | Pledge decoded unranged, compared signed → `2^64−1` pledge paid full rewards | ledger-conway | default |
| P-CASECONST | Medium | P | `case` on a builtin constant gated by UPLC version only, no PV/variant gate | plutus-uplc | V3 PV9–10 |
| P-LISTMEM | Medium | P | List size measure is element count, not sum (`listToArray`) | plutus-uplc | V3 PV11 |
| O-PEERS | Medium | C | `/peers` inherits `--metrics-bind`; an off-box metrics deployment silently exposes producer topology, unauthenticated | node-app | off-box metrics |
| K-GOVGUARD | Low-Med | C | `GovernanceTracker` idempotency guard is slot-only | consensus | same-slot fork |
| K-COMPOSITE3 | Low-Med | C | `CompositeBlockSink` does not override 3-arg `applyBlock` / `applyCertifiedBlock` (decorator contract) | consensus | latent |
| K-OBSOLETE | Low-Med | C | `MAX_SUPPORTED_PROTOCOL_MAJOR = 11` while forging 12; no accept-side ObsoleteNode halt | node-app | — |
| F-SNAPWARN | Low-Med | C | Non-producer public followers boot `WARN_ONLY` snapshot verification; no banner row | node-app | default follower |
| F-TARGETSIZE | Low | C | `--target` path passes `maxBlockBodySize = 0` (check disabled) | node-app | `--target` |
| F-DEFERRED | Low | C | `DeferredRules.CURRENT` stale in both directions | node-app | — |
| F-TICK | Low | P | Same-tick candidate fall-through multiplies the 4 s fetch budget under `selectionMonitor` | node-app | many stalled peers |
| N-PXSPOOF | Low-Med | C | PROXY header parsed on every inbound socket when `--expect-proxy-header` is on; label spoofable | network-protocols | default off |
| D-ENV | Low-Med | C | Indefinite-length tx envelope mis-read two ways (`ConwayTx` rejects; `StandaloneTxEnvelope` reads `is_valid=true`) | ledger-conway / consensus | tx wire |
| D-BODYREQ | Low-Med | C | `transaction_body` has no required-key check (0/1/2) | ledger-conway | mempool / EB |
| M-PACKQ | Low-Med | P | `BlockPacker` re-encodes the whole body per candidate, no early exit (instrument first) | consensus | deep mempool |
| M-BATCH2 | Low | C | Undecodable block inside a batch does not `null`-poison the spent union | node-app | R1 armed |
| M-HASTX | Low-Med | C | `hasTx` takes the mempool monitor per announced txid (the convoy `sizeLockFree` removed) | ledger-conway | inbound peers |
| S-LSM-RUNCRC | Low-Med | C | LSM run files and MANIFEST carry no checksum (acknowledged in-code) | storage | media fault |
| S-UTXO-STAGE | Low-Med | C | Overlay bookkeeping mutated before the failure-capable flush | consensus | flush error |
| S-IMM-FORCEORDER | Low | C | Forced append fsyncs the new segment before the older dirty one | storage | latent |
| C-BATCHACC | Low | C | Dalek batch accept not re-checked against libsodium (replay-only today) | node-app | replay |
| L-PARTIAL | Low | P | Gate B cert/gov overlays advance before `state.apply` | node-app | apply throw |
| L-DISJ | Low-Med | C | `ScriptPurposePlan` disjointness has no PV gate; whole family (incl. `MissingRequiredDatums`) default-off | ledger-conway | armed only |
| P-ARRLENIENT | Low-Med | C | `indexArray`/`lengthOfArray` accept a `list` | plutus-uplc | V3 PV11 |
| P-VALUEAVAIL | Low | P | CIP-153 `Value` builtins listed as available at PV11 | plutus-uplc | V3 PV11 |
| R-REUSE3X | Low-Med | C | New reuse counters over-count 3× (three sinks share one record, no dedup) | node-app | diagnostics |
| R-GATEBSLOT | Low-Med | P | Gate B validity-interval slot (announce vs certify) reasoned, not observed | node-app | enforce flip |
| O-GAUGE | Low | C | Mempool gauge walks the whole mempool per scrape | node-app | scrape |

---
## Findings

Each finding is **CONFIRMED** (the lead read the cited lines; the mechanism is certain) or **PLAUSIBLE** (consistent with the code; the unverified link is named). Line numbers are at HEAD `22ca59b37`. Paths are relative to the repository root.

### K-VRFBIND — Critical — Header VRF key is never bound to the pool's registered VRF key hash

**Status:** CONFIRMED (lead + two independent collectors). Known in-tree as a *characterisation only*: `node-app/src/test/java/com/zw3rk/bean/node/regression/Regression_202_peer_header_vrf_key_binding_gap.java:63-73` — "recorded here as the behaviour that exists today … not a fix". Not in the 09-18 register.

**Files.** `consensus/src/main/java/com/zw3rk/bean/consensus/HeaderValidator.java:109-116` (widest `verify` — no registered-key parameter), `:166-169` (`Vrf.verify(d.vrfVkey(), …)` — the key the *header* carries); `node-app/src/main/java/com/zw3rk/bean/node/PeerHeaderValidator.java:414-433` and `HeaderMonitor.java:589-600` (the `PoolStake` record is found; only `stakeNumerator/Denominator` are read); `ledger-conway/…/PoolDistribution.java:47,64` (`vrfKeyHash` carried, never consumed on a header path); `LedgerState.java:1323` (`poolVrfKeyHash` — sole caller is the LSQ codec `LedgerStakeQueries.java:124`).

**Mechanism.** Praos header validation has three VRF clauses: `VRFKeyUnknown`, **`VRFKeyWrongVRFKey`** (`hashVerKeyVRF headerVrfKey == individualPoolStakeVrf`) and `VRFLeaderValueTooBig`. bean implements only the third. Steps 1–4 of `verify` are op-cert cold signature, KES window + signature, VRF proof valid *under the header's own key* and matching the carried output, and the σ threshold. Nothing ties `d.vrfVkey()` to the registration.

**Concrete failure.** A registered pool (any σ > 0; its operator holds the cold key so the op-cert chain passes) grinds VRF keypairs offline. Each fresh keypair yields a fresh uniform `leaderValue = bytesToNatural(Blake2b256("L"‖out))`, so ~`1/(σ·f)` keygen+prove attempts (µs each) win **any** slot. It forges at every slot, out-lengths the honest chain, and bean adopts it under `ChainOrder` (longest wins). Every stock node rejects each block with `VRFKeyWrongVRFKey`. bean is forked off; as a producer it builds on the attacker's chain and orphans itself. With the documented live posture `-Dcardano.bean.peer.leadership.off=true` (`PeerHeaderValidator.java:118-124`) step 4 is skipped as well, so **no stake at all is required** — self-generated cold/KES/VRF keys pass steps 1–3.

**Reachability.** Default configuration; both follow topologies; every network. No flag closes it.

**Fix direction.** Add `byte[] registeredVrfKeyHash` to the `HeaderCrypto` seam and `HeaderValidator.verify`; reject unless `Blake2b.hash256(d.vrfVkey())` equals it; thread `stake.vrfKeyHash()` from `PeerHeaderValidator:414-429` and `HeaderMonitor:589-601`. Apply whenever a distribution entry exists — the binding is σ-independent and does not touch the #149/#156 leadership carve-out, so it can ship ahead of the leadership flip. Reject an issuer absent from an in-force settled distribution (`VRFKeyUnknown`) instead of assigning σ = 0. The data exists: `LedgerState.registeredPools` (`:1432`) and `PoolStake.vrfKeyHash` are populated from the snapshot and every pool-registration certificate.

**Tests.** − header whose `vrf_vkey` hashes to something other than the issuer's registered hash, proof valid under that key → REJECT (today: accept). + same header with the registered key → accept. − issuer absent from an in-force settled distribution → REJECT. Promote `Regression_202_…` from characterisation to enforcement.

---

### L-CERT — Critical (Leios deployment) — A certified EB is folded on the header bit alone; no inbound Leios certificate is ever verified

**Status:** CONFIRMED.

**Files.** `node-app/src/main/java/com/zw3rk/bean/node/EbFoldingBlockSink.java:595` (`if (facts != null && facts.certified())`), `:1253-1254` (`new LeiosHeaderFacts(announced, header.leiosCertified(), …)` — the **bool at header field 10**), `:712` (`delegate.applyCertifiedBlock(point, rawBlock, toApply)`). Verifiers with **no production caller**: `consensus/…/leios/LeiosVoteTally.java:601 verify(…)` (only `LeiosLiveProduceIT`), `consensus/…/leios/EbCertVerifier.java:98`. `grep -rn "EbCertVerifier\.\|LeiosVoteTally\.verify(\|\.leiosCert()"` over every `src/main` → nothing. The only production reader of the `leios_cert` body segment is a log line (`LeiosFollowMain.java:328`).

**Mechanism.** The certificate is the one consensus rule Leios adds to a ranking block: an RB may apply an EB's transactions iff it carries a certificate over ≥ τ of the committee's stake. bean reads the KES-signed header flag and applies the closure; the segment is never decoded, the aggregate never checked, the bitfield never compared to the committee, τ never computed. On W36 the committee keys are the registered, PoP-verified `leios_key`s (`LeiosProducerService.java:961, 1476-1477`), so the certificate *is* a real security boundary on the deployed network — this is not the W35 derived-key demo.

**Concrete failure.** Any slot leader (~110 registered magic-164 pools) forges a Dijkstra RB with `leios_certified = true` and a `nil` or garbage `leios_cert`. bean resolves the announcing parent, obtains the closure, runs Gate B (MONITOR) and `applyCertifiedBlock`s N transactions into live UTxO/σ/governance. Every stock node rejects the RB. bean's UTxO diverges permanently; every later forge is orphaned; σ-derived leadership is wrong. Symmetrically bean can never *reject* an RB whose certificate is bad.

**Reachability.** Default on any Leios network; live on magic-164. `leios.eb.enforce` gates Gate B's phase-1 verdict, not certificate presence or validity.

**Fix direction.** For every `leiosCertified()` header decode `DijkstraBlock.leiosCert()` and run `LeiosVoteTally.verify(committee, committeeKeys, announcingRbHash, cert, tauNum, tauDen)` (CIP path: `EbCertVerifier.verify`) against the announcing RB's epoch committee **before** `applyCertifiedBlock`; fail loud like a bad KES/VRF header. Reject flag-without-segment and segment-without-flag.

**Tests.** − flag set, `nil` cert → refused. − valid bitfield, aggregate over the wrong RB hash → refused. − quorum one seat short → refused. + real magic-164 certified RB (SettledSegmentReplay corpus) → folds.

---

### M-ISVALID — High — Any peer controls the `is_valid` flag bean forges into `invalid_transactions`

**Status:** CONFIRMED — **FIXED** (`f91ecfea0`; regression `Regression_m_isvalid_*` in ledger-conway
and consensus). Both halves of the normalisation left the `scriptPlanEnforce` gate, `add(Tx)` gained
the same refusal, and `Mempool.Tx.toRawTx()` now yields no forge input for a transaction that is not
locally established valid. `BlockForge`/`ForgeLoop` were left as written: they are encoders with no
phase-2 seam, and the Dijkstra w35/w36 bodies round-trip a deliberately invalid transaction through
them, so the "only from a local verdict" guarantee belongs at the mempool→forge boundary instead.
One existing test, `ScriptValidityTagTest.standaloneFalseIsRejectedOnlyWhenOwnerGateIsEnabled`,
asserts the pre-fix acceptance and now fails; it was left unedited for the owner.

**Files.** `ledger-conway/…/ConwayTx.java:89-95` (4-element envelope: `valid = r.readBool()` from the wire); `Mempool.java:1091` (`scriptPlanEnforce = ScriptPurposePlan.enforcementConfigured()` → `Boolean.getBoolean` → **default false**, `ScriptPurposePlan.java:100-102`); `Mempool.java:1802-1813` (the **only** normalisation, `withDerivedValidity(true)`, sits inside `if (scriptPlanEnforce)`; it is that method's single caller); `Mempool.java:297-301` (`toRawTx` passes the stored `valid`); `consensus/…/BlockForge.java:97-98,110-112` and `ForgeLoop.java:1189-1191` (write `invalid_transactions` from `tx.valid()`). `evaluatePhase2` (`Mempool.java:4218-4262`) checks `r.valid()` and never compares it with `tx.valid()`.

**Mechanism.** Upstream's mempool runs UTXOS with the submitted `IsValid` and rejects a mismatch (`ValidationTagMismatch`) at admission. bean stores the peer's flag, never re-derives it, and the forge writes it into the body. A script-free tx with `is_valid=false` skips phase-2 entirely and is admitted with `valid=false`; a Plutus tx whose scripts pass but declares `false` is admitted with `false`. The byte is outside the body, so txid and advertised size are unchanged and `TxSubmission2Server.verifyReturnedTx` (`:733-740`) passes.

**Concrete failure.** A peer submits its own funded, script-free tx with the top-level bool `0xf4`. bean admits, re-diffuses the original bytes, packs it; at bean's next leader slot the body lists that index in `invalid_transactions`. Every stock node recomputes the tag, finds the tx valid, and rejects the block. bean self-orphans; the attacker pays nothing (the block is rejected, so no fee is ever charged). The attacker can also re-stamp a copy of someone else's honest, not-yet-held tx. On a Dijkstra tip the 3-element reshape (`Mempool.java:1825`) drops the flag from the *stored* form but the `Tx.valid` field survives into `ForgeLoop:1189`, so the magic-164 producer is exposed too.

**Reachability.** Default; any peer reaching `MempoolTxConsumer` (dialled relays, inbound TxSubmission2, N2C).

**Fix direction.** Move `withDerivedValidity(true)` out of the `scriptPlanEnforce` gate and reject a standalone submission declaring `is_valid=false` unconditionally (the comment at `Mempool.java:1810-1811` already states the invariant). Independently, `BlockForge`/`ForgeLoop` should only ever write an `invalid_transactions` entry from a *local* phase-2 verdict.

**Tests.** − script-free tx, wire `false` → admit rejects (today admitted and forged as invalid). − Plutus tx, scripts pass, wire `false` → reject. + same tx with `true` → admit; forged body has empty `invalid_transactions`.

---

### M-FORGEDEP — High — Every pre-pack forge filter can orphan a dependent transaction

**Status:** CONFIRMED.

**Files.** `ledger-conway/…/ForgeRetention.java:90-95` (`mempoolIds` built from the **`heldSnapshot` parameter**), `:124-138` (a packed tx is dropped only if an input's producer is in `mempoolIds` and not in `keptIds`; any other input is assumed on chain); `node-app/…/ProducerWiring.java:587-592` (EB-reservation filter), `:598-614` (poison bench), `:619` (`retainValidAtForgeSlot`), `:625` (`packForForgeRechecked(forgeSnapshot, …)`), `:412-415` (`retainForgeable(snapshot, packed.selected(), …)` — `snapshot` is the already-filtered list).

**Mechanism.** The rule is "an input naming a *held* id must be produced by a *kept* tx; anything else resolves on chain because admission established it" — but admission established it against the overlay *including* mempool-created outputs. Once a parent is filtered out before packing it is no longer "held", so its child is reclassified as chain-resolvable and kept. Nothing downstream re-resolves inputs (`requireParentStateRules` runs conservation/governance only; `ForgeLoop` performs no pre-sign ledger validation). The mempool's own cascade (`revalidateIncremental`) is correct but runs on adoption events only — the window the three filters exist to cover.

**Concrete failures.** (1) **TTL.** Held P (`invalid_hereafter = T`) and C spending P. No block adopted in `[T, S]` (the "quiet window" `retainValidAtForgeSlot`'s javadoc names). P filtered; C packed; the body spends an output that exists nowhere → `BadInputsUTxO`. (2) **EB reservation (magic-164).** The EB packs a prefix and reserves P; C is not reserved. At the next RB tick `reservedTx` removes P; C is packed into the RB while P exists only in an uncertified EB. The same truncation feeds `ebOverflowShare(forgeSnapshot, …)` (`:632`), so a dropped parent's child also rides into bean's announced EB. Chained transactions are the normal output of the wallet floods this producer runs.

**Reachability.** Default (1); Leios producer (2); poison bench opt-in.

**Fix direction.** Pass the **unfiltered** `heldSnapshot` as `retainForgeable`'s first argument (it is used only to classify "produced inside the mempool"); keep the filtered list as the packer's candidates.

**Tests.** − parent `invalid_hereafter = S`, child unbounded, forge at S → neither packed. − parent EB-reserved, child not → RB carries neither. + neither filtered → both, child after parent.

---

### K-KPARAM — High — The security parameter k is a compile-time 2160 on every network

**Status:** CONFIRMED.

**Files.** `consensus/…/ConsensusConstants.java:32` (`SECURITY_PARAM_K = 2160`); `node-app/…/FullNodeMain.java:169` (aliased), `:5038` (`ChainDb` built with it), `:5585` (`MultiPeerConfig.securityParamK`). Genesis `securityParam` **is** read for other purposes (`:2782, :2792, :3733, :5348, :5429`), never for k. `node-app/src/test/resources/genesis/leios-164-shelley-genesis.json:81` → `108`; `config/preview/shelley-genesis.json:63` → `432`.

**Mechanism.** `ChainDb.rollbackDepthExceedsK` (`storage/…/ChainDb.java:1121-1126`) is the only structural enforcement of the common-prefix bound; `MultiPeerFollower.securityParamK` decides BAN vs re-anchor on a deep fork; the undo-log depth and fragment window derive from the same constant.

**Concrete failure.** On magic-164 bean accepts and re-folds a reorg **20× deeper** than the protocol permits, does not ban a peer offering a 500-deep fork, and treats ~2000 blocks every stock node holds immutable as volatile. Preview: 5×. Mainnet/preprod coincide at 2160, which is why it never surfaced.

**Fix direction.** Read `shelleyGenesis.securityParam()` at boot and thread it into `openChainDb`, `MultiPeerConfig`, the tracker undo depth and the fragment window; fail closed on a non-mainnet magic with no genesis.

---

### F-P2MULTI — High — Phase-2 is never evaluated on the `--peers` follow path, and the banner says it enforces

**Status:** CONFIRMED.

**Files.** `node-app/…/BlockValidator.java:642-643` (`check` is the sole caller of `phase2Divergences`); callers of `check`: `NodeFollower.java:1379`, `SinglePeerValidationWindow.java:172` — both single-peer. `MultiPeerBranchLedgerGate.java:275` → `branchDivergencesFromLiveTip` → `branchDivergences` (`:434-447`) → `divergencesOver` — **phase-1 only**. `EnforcementPosture.java:217-221, 253` prints `phase-2 : follow enforce (halts)` from `phase2Enforce` (default on, `NodeConfig.java:293`) regardless of topology; the L-A1 caveat from `8b6d27ed2` is guarded by `if (multiPeer && enforce && !ledgerGateEnforcing)` (`:269`).

**Mechanism.** On `--peers` a followed block whose script bean would judge invalid is never recomputed. An operator who reads the new banner and arms `-Dcardano.bean.multipeer.ledgerGate=enforce` makes `ledgerGateEnforcing` true and **deletes the only line** saying the phase-2 row is single-peer-only; the banner then claims phase-1, phase-2 and ledger-gate enforce with no caveat while phase-2 is evaluated on no block.

**Reachability.** Default; every `--peers` deployment.

**Fix direction.** Evaluate `phase2Divergences` per branch block inside `MultiPeerBranchLedgerGate.validate`, or print `phase-2 : follow NOT EVALUATED (multi-peer)` and emit the caveat whenever `multiPeer && !(gate covers phase-1 AND phase-2)`.

**Re-rank note for L-A1.** `SinglePeerValidationWindow.prepare` (`:99-205`) already performs the exact-ancestor reconstruction that `MultiPeerBranchLedgerGate.java:250-256` says is "not reconstructible here" (`handleAt(anchor)`, `certStateAt`, `govStateAt`, per-epoch params) and is fail-closed with no mode flag. The deprecated `--target` path therefore has *stronger* ledger admission than production `--peers`. L-A1's blocker is wiring (the shared `HeaderMonitor` is not fed under `--peers`, `FullNodeMain.java:2065-2068`), not missing machinery.

---

### L-REFUND — High — A cross-transaction `unreg_cert` refund is unbounded and balances value conservation

**Status:** CONFIRMED.

**Files.** `ledger-conway/…/LedgerValidator.java:2078-2083` (the refund equality fires only when `registeredInTx.remove(u.stake())` — the same tx registered the credential); `Cert.UnRegDRep` (`:2114-2116`) has the same shape; `:2183` (`consumed = u64(tx.withdrawals()).add(u64(certs.explicitRefunds()))` — the declared refund credited verbatim); `ConwayTx.java:826-833` (`explicitRefunds` accumulates tags 8 and 17). `grep stakeDeposit LedgerValidator.java` → pparam reads only; the recorded deposit is never consulted.

**Mechanism.** Upstream's `checkInvalidRefund` compares the declared refund against the recorded deposit unconditionally (`RefundIncorrectDELEG`). bean checks only the same-tx case.

**Concrete failure.** Register a stake key (2 ADA). One block later: one 2 ADA input, `(8, cred, 1_000_000_000_000_000)`, one ~1e15 output, signed with the attacker's own key. bean: `consumed = 2e6 + 1e15`, `produced = fee + output` → balances → **admitted**, diffused, packed, forged; every stock node rejects the block, and bean's local UTxO now holds 1e15 lovelace that does not exist.

**Reachability.** Default; mempool (`:1687-1688`) and block apply (`:679`).

**Fix direction.** The full cross-tx rule needs the deposit projection (correctly deferred at `:2032-2041`); a *bound* does not: `refund <= keyDeposit` (tag 8) / `<= drepDeposit` (tag 17) cannot false-reject a chain-valid tx and removes the mint.

---

### L-COLW — High — Collateral inputs contribute no required vkey witness unless the Byron bootstrap gate is on

**Status:** CONFIRMED.

**Files.** `ledger-conway/…/WitnessValidator.java:132-133` (`neededKeyInputs = bootstrapWitnessEnforce ? bootstrapSpendableInputs(tx) : spentInputs`), `:283-288` (`bootstrapSpendableInputs` = `inputs ∪ collateral`, javadoc'd as Babbage `spendableInputsTxBodyF`); `bootstrapWitnessEnforce` needs `--enforce-validation` **and** `-Dcardano.bean.bootstrap-witness.enforce=true` (`EnforcementPosture.java:96`), default false. bean's own catalogue grades this CONSENSUS-CRITICAL (`conformance/catalogue/06-utxo-witness-rules.md:1241-1257`, UTX-32).

**Mechanism.** `getShelleyWitsVKeyNeeded` folds over `inputs ∪ collateralInputs`. bean computes the right set and wires it only under the Byron gate. Related: `requireInputs` scans `readInputs()` = `inputs ∪ referenceInputs`, and `requireCollateralRules` is gated on `!redeemers.isEmpty()` (`LedgerValidator.java:709`), so a **no-redeemer** tx naming a non-existent collateral input also escapes `BadInputsUTxO`, which upstream runs over all inputs unconditionally.

**Concrete failure.** A Plutus tx names victim V's vkey-locked UTxO as collateral with no signature from V. Upstream: `MissingVKeyWitnessesUTXOW`. bean: admitted, diffused, packed → self-orphan; on the `is_valid=false` branch bean seizes V's collateral.

**Fix direction.** Always use `inputs ∪ collateral` for the vkey-need set and the missing-input scan; keep `bootstrapWitnessEnforce` for the Byron-specific arm only.

---

### L-PPFREEZE — High — Rewards are computed from live pool parameters, not the frozen `go` snapshot's

**Status:** CONFIRMED.

**Files.** `ledger-conway/…/LedgerState.java:2038-2040` (`RewardsCalculator.compute(snapshots.go(), poolParams, …)` — the live map); `:612` (`poolParams.put(hex, params)` on every followed (re-)registration); `:124-127` (the sibling field's javadoc asserts `poolParams` "holds the … *frozen* go-snapshot reward-state parameters the reward calculation must use" — the code does not); `StakeSnapshot.java:42-43` (freezes `stake`, `delegations`, `poolVrfs` — **no params**).

**Mechanism.** Upstream destructures `SnapShot stake delegs poolParams = ssStakeGo ss`. bean pays against parameters that may have changed in the last two epochs.

**Concrete failure.** Pool P re-registers in epoch E with a new `rewardAccount` (or margin/cost/pledge/owners). At the boundary into E+1 bean evaluates the pledge gate, the leader/member split and the credit with the **new** params against the **old** stake snapshot; upstream uses the params frozen two boundaries earlier. The leader reward lands on the wrong credential. Reward balances are the non-UTxO half of frozen stake, so the error enters the next mark → σ → leadership disagreement both ways. WP12 fixed the pool-*set* half (`poolVrfs`); the params half was not. `LedgerStateCrossCheckIT` runs off a bootstrap seed before any re-registration is folded, so its 3879/3879 byte-exact result does not cover this.

**Reachability.** Default, live follow, triggered by routine pool parameter updates (dozens per epoch on mainnet).

**Fix direction.** Add `poolParams` to `StakeSnapshot` in the same shape as `poolVrfs`; pass `snapshots.go().poolParams()`; correct the javadoc.

---

### P-CTXERR — High — The V1 ScriptContext translation never fails; it fabricates

**Status:** CONFIRMED.

**Files.** `ledger-conway/…/ScriptContextBuilder.java:1144-1147` (`maybeDatumHashV1` → `nothing()` for an inline datum), `:1085-1090` (an unresolved input becomes a zero-address / zero-value `TxOut`), `:1091-1092, 1176-1178` (a Byron/unknown payment credential becomes `Credential.keyHash(new byte[28])`); `txInfoV1` (`:777-789`) never consults `referenceInputs()`; V1 outputs never consult `referenceScriptHash()`.

**Mechanism.** The reference's V1 `TxInfo` construction is `Either ContextError TxInfo`. Babbage added `InlineDatumsNotSupported`, `ReferenceScriptsNotSupported`, `ReferenceInputsNotSupported`, `ByronTxOutInContext`; `transTxOutAddr` returns `Nothing` for `AddrBootstrap` at **every** version. A `Left` becomes `CollectErrors [BadTranslation …]` — a UTXOS **transaction rejection**, not `is_valid=false`. bean builds a well-formed context and evaluates.

**Concrete failure.** Spend a PlutusV1 script UTxO in a tx that also carries one output with an inline datum (or a reference script / reference input; or, at any version, an output to a Byron address). Every stock mempool refuses the tx and any block containing it is invalid; bean's script sees `Nothing`, likely returns valid, and bean **forges it into a block the network rejects**. The `e == null` branch is worse in kind: on an incomplete UTxO map bean evaluates a real script against a fabricated input and returns a verdict instead of failing loudly.

**Fix direction.** Give the translation a `ContextError` failure channel and fail closed in all four cases, version-gated as Babbage does; never fabricate a credential or a `TxOut`.

---

### P-FORCE — High — Builtin force/apply arity errors are deferred, so a discarded mis-forced builtin succeeds

**Status:** CONFIRMED (bean); the reference's immediate-error semantics (`BuiltinTermArgumentExpectedMachineError` at the force, `UnexpectedBuiltinTermArgumentMachineError` at the apply) are certain from `Cek/Internal.hs`.

**Files.** `plutus-uplc/…/CekMachine.java:457-462` (force on `BuiltinApp` just increments `f`), `:594-597` (apply just collects the argument), `:339-345` (the only unconditional arity check runs at **halt**, on the top-level result).

**Concrete failure.** `[ (lam x (con integer 1)) (force (builtin addInteger)) ]` — reference: machine error, script fails; bean: `f=1`, the value is bound to unused `x`, result `1`, **script succeeds**. `[ (lam x (con unit ())) [(builtin mkCons) (con integer 1)] ]` — reference: `mkCons` expects a force first → error; bean: a partial `BuiltinApp` is returned and discarded, **succeeds**. A result mismatch, not a budget mismatch: bean computes `is_valid=true` where the node computes `false`. Forging → rejected block; following a block whose flag is `false` → bean's monitor disagrees, and under `phase2Enforce` on the single-peer path bean refuses a canonical block. Remotely triggerable by anyone who can post a ~20-byte script. No test pins it (`grep BuiltinTermArgumentExpected` over `plutus-uplc/src/test` → none).

**Fix direction.** In `handleReturn`'s `Force` case error unless `f < requiredForceCount(b) && args.isEmpty()`; in `applyFunToArg`'s `BuiltinApp` case error unless `f == requiredForceCount(b)` before collecting.

---

### P-DATACOST — High (liveness) — Constant-cost `Data` builtins pay an unbudgeted O(bytes × depth) tree walk

**Status:** CONFIRMED.

**Files.** `plutus-uplc/…/BuiltinCostModel.java:119-123` (`argSizes` computes `ExMemory.memUsage` for **every** argument unconditionally); `ExMemory.java:109` (`DataValue → dataSize(cbor)`), `:189-221` (re-decodes at every node); `BuiltinCbor.decodeCborArrayElements` materialises each child via `Arrays.copyOfRange` and `skipCborValue`s its whole subtree.

**Mechanism.** The reference's `memoryUsage` is a lazy `CostRose`; `ModelOneArgumentConstantCost c` never forces it, so a constant-cost builtin does zero size work. `unConstrData`, `unMapData`, `unListData`, `unIData`, `unBData`, `mkPairData`, `iData`, `bData`, `mapData`, `listData`, `constrData` are all `constant_cost` in both dimensions (`builtinCostModelE.json`).

**Concrete failure.** A redeemer carries a ~2 KB `Data` nested ~300 deep; a loop calls `unConstrData` on it. Each call is charged 24 588 cpu / 32 mem; mainnet `maxTxExUnits` admits ~4×10⁵ calls; each performs an O(bytes × depth) ≈ 6×10⁵-byte re-decode with allocation. One budget-legal transaction costs bean minutes-to-hours of CPU on every node that validates it — mempool and follow — with no on-chain trace. Every real V3 validator's `unConstrData` on the ScriptContext pays the same tax in normal operation.

**Fix direction.** Compute `sizes[i]` only for indices the selected `CostingFun` reads (or short-circuit when both dimensions are `constant_cost`); cache the structural measure on `Const.DataValue`. Distinct from P-EQ (charge vs work in `equalsData`).

---

### D-BVEC — High — Segregated Conway body: none of the three cross-segment invariants run by default

**Status:** CONFIRMED.

**Files.** `ledger-conway/…/ConwayBlockBody.java:283-299` — `bodies` and `witnessBytes` decoded independently; no size equality; a short witness vector is **padded** with `EMPTY_WITNESS_SET_BYTES` (`:293`), a long one truncated; `auxByIndex.get(i)` / `invalid.contains(i)` asked only for `i < bodies.size()`. The correct check exists — `StrictBlockVectorCheck` — behind `cardano.bean.strict-wire.enforce` (`StrictWireValidation.java:43, 65-68`, default off); the one-arg `ConwayShapedBody.of(view)` hardwires `false` (`consensus/…/ConwayShapedBody.java:49-54`) and is what every sink fold calls.

**Concrete failure.** A slot leader forges a block with 1 body and 3 witness sets (or 3 bodies and 1 witness set); `block_body_hash` matches because he chose the segments. cardano-node fails the block at deserialization; bean adopts. In the `bodies > witnesses` direction the padded transaction reaches the fold with an *empty* witness set.

**Reachability.** Block follow, Conway segregated bodies (mainnet/preprod/preview shape); requires a slot leader.

**Fix direction.** Make the three invariants unconditional in `ConwayBlockBody.decode`; no valid block can violate them, so this is not a posture question.

---

### D-AUX — High — The `auxiliary_data_hash` binding exists only in the mempool

**Status:** CONFIRMED.

**Files.** `ConwayTx.java:127` (`auxDataHash`) and `:185` (`requireValidMetadata`) have exactly two production callers, `Mempool.java:4353-4360`; `grep` over `LedgerValidator`, `BlockValidator`, `DijkstraLedgerValidator` → none. `ConwayBlockBody.BlockTransaction` carries `auxBytes` (`:61`) and nothing on the block path consumes it. Not on `DeferredRules.CURRENT`.

**Mechanism.** UTXOW's `MissingTxBodyMetadataHash` / `ConflictingMetadataHash` / `MissingTxMetadata` and the Conway `transaction_metadatum .size (0..64)` rule are not enforced on any block path nor in Gate B.

**Concrete failure.** A block whose tx declares `auxiliary_data_hash = H` while carrying data hashing to `H'`: cardano-node rejects the block; bean applies it and follows a chain the network abandons. Distinct from **L-SDH** (body key 11).

**Fix direction.** Call `checkAuxiliaryDataHash` + `requireValidMetadata` from `LedgerValidator.applyBlockTransaction` and `DijkstraLedgerValidator.validate`.

---

### N-SINK — High — ~119 MiB of never-drained mux reassembly per inbound N2N connection

**Status:** CONFIRMED.

**Files.** `network-mux/…/Mux.java:75` (`N2N_PROTOCOLS = {0,2,3,4,8,10,16,17,18,19}`), `:459-467` (allowlist), `:472-478` (per-SDU cap), `:482-490` (`channelFor(protocolId, !responder)` — a channel keyed on the **peer's** M-bit, created on demand, `:416-420`); `MuxChannel.java:71-81` (`ingressCapFor`: `default → MAX_MESSAGE_BYTES` = 16 MiB for 16–19), `:691-701` (`append` throws only when the *next* SDU would cross the cap); `network-protocols/…/relay/RelayServer.java:892-895` (inbound `Mux` built with `N2N_PROTOCOLS`), `:913-1086` (eight `responderChannel(…)` sites, **zero** `mux.channel(…)`), `:1219-1220` (per-IP cap waived for loopback and `--inbound-forwarded`).

**Mechanism.** Caps are per channel; there is no aggregate per bearer/peer/process. (1) An SDU sent with M=1 lands in an *initiator*-direction channel no thread on an inbound bearer reads. (2) Protocols 16 (`LEIOS_ANNOUNCE`) and 17 (`LEIOS_BLOCK_NOTIFY`) are admitted inbound but have **no responder anywhere on the inbound path** (only outbound clients: `NodeFollower.java:484`, `LeiosFollow.java:74,85`). Never-drained capacity per connection ≈ 64 MiB (16/17 both directions) + ≈55 MiB (the M=1 side of the other ids) ≈ **119 MiB**, parked one byte below each cap and held with a KeepAlive inside the 300 s steady-state read timeout.

**Concrete attack.** Handshake, fill the ten sinks, idle: ~119 MB upload, zero CPU. `MAX_CONNECTIONS_PER_IP = 32` ⇒ 3.8 GB from one IP; in the documented production topology every inbound peer arrives as `127.0.0.1` through the reverse-SSH forward, the per-IP cap is waived, and one source is bounded only by `maxConnections` (256) ⇒ **~30 GB**. The memory governor (`shedExcess`) is reachable only through `InboundN2nListener`, which nothing in node-app/node-diffusion uses.

**Fix direction.** Derive the inbound allowlist from the responders actually started; refuse an SDU whose M-bit names a direction this bearer does not serve; add a per-bearer aggregate undecoded-bytes budget in `Mux.ingressLoop`. Sub-point: `MuxChannel.frameStack` (`:511`) grows to 512 KiB and is never shrunk (`resetFrame` `:525-531`).

---

### N-PROMO — High — The producer starts mini-protocol 4 before the relay can promote its allowlist

**Status:** CONFIRMED (producer half) / PLAUSIBLE (relay half — the authenticated relay listener is out-of-repo; `allowedProtocols(…)`/`challengeAndVerify(…)` have no `src/main` caller here). This is the mechanism behind the recorded live failure "vote egress dies on `SDU for mini-protocol 4 not valid on this bearer`".

**Files.** `node-diffusion/…/RelayUpstreamClient.java:277-283` (`RelayAuth.respond(…)` then **immediately** `N2nDuplex.start(mux, served, transactions)`); `TxSubmission2Client.java:156` (first act: `MsgInit` on 4); `Mux.java:145-149` (contract: pre-auth minimal set, promote "only after RelayAuth succeeds"), `:465-467` (non-allowlisted id is a **fatal** framing violation); `RelayAuth.java:286-290` (`respond` writes and returns; the protocol has no acknowledgement).

**Mechanism.** The relay's single ingress loop reads the auth-response SDU, hands it off, and reads the **next** SDU while the verifying thread is still in `cert.verify` + `Ed25519.verify` and has not yet called `allowedProtocols(PROTOCOLS)`. That SDU is `MsgInit` on 4 → the whole bearer is torn down, taking ChainSync, BlockFetch, block push and the Leios vote carriage with it. When both SDUs share a TCP segment the race is not close.

**Fix direction.** Admit the full upstream set from the start and gate the *responders* on auth; or add an explicit relay→producer auth-OK message that `RelayUpstreamClient` waits for.

---

### L-VOTEID — High — `voter_id` is unauthenticated; a re-stamped vote makes bean emit an invalid certificate or suppresses its own

**Status:** CONFIRMED.

**Files.** `consensus/…/leios/LeiosVoteTally.java:165-171` (signed preimage is `0x5820‖rbHash` **only**), `:283-301` (`resolveSignerSeat`: fast path, then a linear scan; a signature verifying under seat `p` is accepted for claimed seat `j` when `withinDriftTolerance(stake[j], stake[p])` — 1 %, `:304`), `:239-246` (`countedSigners.add(signerSeat)`; `signatures.put(voterId, …)` — the **claimed** seat becomes the bit), `:550-554` (`certificate()` removes only `ownSeat`), `:585` (bitfield from `bits.keySet()`).

**Mechanism.** The recovery scan tolerates bean's own σ-drift seat permutation. It also accepts a hostile re-stamp: any peer that sees P's vote `[rb, p, σ]` re-emits `[rb, j, σ]` for a free seat `j` of near-equal stake (the runbook: "a dense cluster at exactly 1,000,000"). bean records bit `j` with P's signature and marks P counted; P's genuine vote at `p` is then dropped as a duplicate. The aggregate holds σ under key `p` while the bitfield names `j` → every verifier's pairing fails. Cheaper variant: pick `j` **outside** 1 % → `RESOLVE_UNRECOVERABLE` → `certificate()` drops bean's own bit and usually declines — **one crafted packet per RB silently suppresses bean's certification**.

**Concrete failure.** bean assembles a "quorum", embeds it via `certifyFor`, forges the CertRB, and every honest node rejects it (the block-98458 class the `:524` comment documents).

**Fix direction.** Fail closed on any `signerSeat != voterId` (drop the vote, not only bean's own bit) or drop every recovered bit from the bitfield. Long term the seat index belongs in the signed preimage.

---

### L-VFLOOD — High — One junk vote costs O(committee) BLS pairings; 65 536 fit in one message

**Status:** CONFIRMED.

**Files.** `LeiosVoteTally.java:215-216` (dedup covers *accepted* votes only), `:288-289` (per rejected vote: full committee scan, each iteration a `verifyDemoVote` = hash-to-G1 + two Miller loops + final exponentiation); `network-protocols/…/leios/LeiosResourceLimits.java:49` (`MAX_VOTES_PER_MESSAGE = 65_536`; javadoc "re-pin against the real committee bound" — never done); `LeiosEbFollower.java:1450-1453` (whole batch to `onDemoVotes` on the standing drain thread); `LeiosProducerService.java:1178` (`RbContext.offer` is `synchronized` on the monitor bean's own cast needs); `LeiosVoteDedupGate.java:56, 90` (default `DISABLED`; key includes the signature, so random signatures are always "new").

**Concrete attack.** One `MsgLeiosVotes` of 65 536 votes with a live RB hash and random signatures: ~110 pairings each ⇒ ~7 M pairings (hours) on the thread that delivers every later vote and offer, holding the RB-context monitor. Vote window ≈ 4 s.

**Fix direction.** Bound recovery scans per RB / per peer; record rejected `(voterId, sigHash)`; cap the per-peer batch far below 65 536.

---

### L-GOVPARAM — High — Governed Leios parameters are read once from the genesis *file*, never from enacted parameters

**Status:** CONFIRMED.

**Files.** `FullNodeMain.java:6012-6027` (`resolveLeiosParams` → `dijkstraGenesis.get().leiosParams(…)` or `devnetLeiosParams()`); `LeiosParams` is constructed only at `:6027` and `:6037` (plus a test-shaped constant `LeiosProducerService.java:1464`); no pparams-driven path; `LeiosSeatCommittee.java:293` (`selectTopByCount(distribution, params.committeeSize())`); `FullNodeMain.java:219` (`leiosMempoolBytes`). Runbook §3: governed since w36.

**Concrete failure.** A `ParameterChange` enacting a new `leiosCommitteeSize` shifts every seat index on every other node; bean keeps the genesis value → its votes name the wrong seat (unverifiable), every inbound vote falls into the O(N) recovery scan (L-VFLOOD), `certificate()` declines. A τ change makes bean certify at the wrong threshold. No error; the symptom is `votes cast=N, certs=0`. This also falsifies the premise of `dd4ea74a0` and the runbook's "the budget follows it automatically": `maxBytes` is fixed at `Mempool` construction and the parameter is read once at boot.

**Fix direction.** Re-derive `LeiosParams` from enacted protocol parameters at each epoch boundary alongside `refreshCommittee`; log when the genesis file disagrees with the enacted set.

---
### L-EXU — Medium-High — Introduced by `bb245a21f`: the block path prices ex-units before capping them

**Status:** CONFIRMED.

**Files.** `LedgerValidator.java:667` (`requireMinFee(tx, size, blockTx.witnessSet())`) runs before `:680` (`requireExUnits`); `ProtocolParams.java:397-410` (`txScriptFee` → `Ratio.ceilingToLong()`); `Ratio.java:164-166` (`longValueExact()` throws `ArithmeticException`); `ConwayTx.java:1707-1715` (per-redeemer ex-units up to `2^63−1`, deduped by `(tag,index)`); `BlockValidator.java:524-526` (catches only `ValidationException`); `NodeFollower.java:1379` (no catch); `MultiPeerBranchLedgerGate.java:276-279` (catches `RuntimeException` → INVALID verdict, which MONITOR still adopts).

**Mechanism.** 18 distinct redeemers each declaring `mem = 2^63−1` at mainnet `priceMem = 577/10000` sum to 9 579 394 197 477 370 154 > `Long.MAX_VALUE` → `ArithmeticException`, not `ValidationException`. Tuned slightly lower, `txScriptFee` lands just under `Long.MAX_VALUE` and the four-term `long` sum in `minFee` wraps **negative**, so `tx.fee() < minFee` is false — masked one rule later by `requireExUnits` (`Math.addExact` → `ValidationException`). The mempool is safe purely by ordering (`Mempool.java:4337` before `:4393`).

**Concrete failure.** Single-peer (`--target`): the exception escapes `divergencesInAccountsPass` (skipping `endBlock()`), `check`, and `adoptDecodedBlock`; the block is never persisted and re-throws on every re-fetch — a permanent wedge even in monitor posture. Multi-peer: an INVALID verdict, adopted under default MONITOR like any invalid block (L-A1). Requires a block from an SPO.

**Fix direction.** Run `requireExUnits` before `requireMinFee` on the block path (as the mempool does) and make `txScriptFee` saturate or throw `ValidationException`; use `Math.addExact` for the four-term sum.

---

### L-FEE-DJ — Medium-High — The L-FEE fix is not applied on the Dijkstra path, which is the era the live producer runs

**Status:** CONFIRMED.

**Files.** `ledger-dijkstra/…/DijkstraLedgerValidator.java:502` and `:823` — both `requireFeeAndSize(conway, canonicalStandaloneSize(decoded))`, the **two-argument** overload, which `LedgerValidator.java:1085-1087` routes to `requireMinFee(tx, size, null)` → `txscriptfee = 0`. Its own javadoc (`:1091-1095`) says the three-arg form "is the overload an admission path must use". The typed witness set is in hand (`decoded.witnessSet()` at `:1461`; `parentWits` at `:824`). Sole production constructor: `LedgerHandleTxApplier.java:222` (Gate B via `LeiosEbValidatingGate`).

**Impact.** Gate B prices scripts at zero: bean folds and votes for a closure carrying an underpriced script tx that the network rejects. The producer's own mempool is unaffected — on a Dijkstra tip admission still runs the Conway validator with the three-arg call (`Mempool.java:1825`, `:4393`).

**Fix direction.** Pass the witness set at both sites; consider deleting the two-arg form. Also absent on this path: `requireExUnits` runs only via `requireTransactionCaps` at the top level (`:1194-1198`) — verify that matches `SubUtxo.hs`.

---

### L-ENACT2 — Medium-High — The L-RAT retry no-ops after a partial fan-out

**Status:** CONFIRMED mechanism; the trigger (a throw inside `refreshProtocolParams` / `setProtocolParams` / `protocolParamsFromArray`) is PLAUSIBLE.

**Files.** `node-app/…/GovernanceEnactor.java:237` (`before = currentPParams.get()`), `:241-242` (`if (!Arrays.equals(outcome.pparams(), before)) enact.accept(…)`), `:199-228` (retry / `enacted = true`); `FullNodeMain.java:4453-4463` (fan-out: `snapshotQueryState.enact(pp)` **first**, then `protocolParamsFromArray(pp)`, `blockValidator.refreshProtocolParams`, `mempool.setProtocolParams`); `currentPParams` is `snapshotQueryState::protocolParametersCbor` — the field `enact()` writes.

**Mechanism.** If the second or third consumer throws, the served blob is already updated. The retry recomputes `before` from that blob; the pparam apply is absolute (`fields.set(idx, value)`), so `outcome.pparams()` equals `before`, the consumer is never re-invoked, `govRelation` is never advanced, and `enacted = true`. The node then serves one pparam set over N2C while validating blocks and admitting transactions under another — the split the fan-out exists to prevent — and reports success. `Regression_lrat_enactor_retries_a_failed_boundary` uses an all-or-nothing fake consumer and cannot see it.

**Fix direction.** Stage validator + mempool, commit the served blob last; or latch `outcome` and retry the *apply*.

---

### L-PRET — Medium-High — Pool-retirement epoch bound is never validated

**Status:** CONFIRMED.

**Files.** `LedgerState.java:425-426` (`scheduleRetirement(poolId, p.epoch())` — no check); `ProtocolParams.java:43-63` carries no `eMax` (`grep eMax|poolRetireMaxEpoch|RetirementWrongEpoch` over `LedgerValidator`/`ProtocolParams`/`LedgerState` → nothing); `StakePoolRetirementWrongEpoch` appears only in error *decoders*.

**Mechanism.** POOL requires `cepoch < e && e <= cepoch + eMax`. bean admits `(4, poolId, 0)` from any pool cold key; the next boundary's `reapRetiredPools` (`e <= newEpoch`) removes the pool and clears every delegation to it. The network rejected the tx, so on chain the pool stays → bean's `nesPd` / σ denominator diverge two epochs later; on the mempool side bean forges a rejected block.

**Fix direction.** Add `eMax` (Conway pparam key 8) and enforce the two-sided bound in both rule sequences; needs no account population.

---

### L-RWPP — Medium-High — ρ / τ / a₀ / nOpt are never refreshed by an enacted `ParameterChange`

**Status:** CONFIRMED; latent until such a change is enacted (mainnet has not changed them under governance; preview/preprod exercise parameter changes).

**Files.** `LedgerState.java:1577` (`seedRewardParams` — every production caller is boot-time: `GenesisStakingReplay.java:608`, `GenesisStakeDistribution.java:149`, `LedgerAccountingSnapshotSeed.java:76`, `LedgerAccountingGenesisSeed.java:315`, `SnapshotLedgerStateFactory.java:221`); the only runtime mutator is `setDecentralisation` (`:1598-1603`); both enact sinks (`FullNodeMain.java:3186-3194`, `:4453-4463`) refresh N2C pparams, validator and mempool and never touch `rewardParams`; `ProtocolParams` has no ρ/τ/a₀/nOpt fields.

**Impact.** From the next boundary `RewardsCalculator.compute` keeps boot-time constants (`Rewards.incentives(…, rp.rho(), …)`, `Rewards.treasuryTax(rp.tau(), …)`); every pot delta and per-credential reward diverges from `nesRu`, cumulatively and silently → σ drift.

**Fix direction.** `rewardParamsFromArray` beside `protocolParamsFromArray` (slots already mapped in `Enact.java:275,335`), called from both sinks, journaled like `setDecentralisation`.

---

### L-RATFRZ — Medium-High — Live RATIFY tallies a live DRep distribution against a snapshot-frozen electorate

**Status:** CONFIRMED.

**Files.** `SnapshotGovStateLoader.java:406-407` (`dRepExpired = cred -> ratifyEpoch > dRepExpiry.getOrDefault(cred, Long.MIN_VALUE)` — an unknown DRep is **expired**), `:416-432` (committee membership, terms, hot-key authorizations and `elected` from the frozen seed); `RatifyMonitor.candidateForEpoch` builds the **distribution** live; `FullNodeMain.java:3247` (`lst.setEnactedIdsForEpoch(rm::enactedIdsForEpoch)` — unconditional); `LedgerStateTracker.java:816-822` feeds that set into `returnEnactedProposalDeposits`, which credits real reward balances.

**Mechanism.** A DRep registered after the snapshot is dropped from numerator and denominator (`VoteTally.dRepAcceptedRatio`) while its stake is in the live distribution; post-snapshot `authCommitteeHot`/`resignCommitteeCold`/`UpdateCommittee` never reach the committee denominator. The dropped set grows with snapshot age. `-Dcardano.bean.ratify.enact` gates only the pparam application, not the deposit return → a skewed ratio changes the enacted set → when deposits land → σ.

**Fix direction.** Track DRep expiry and committee state live in `GovernanceTracker`; interim: unknown ⇒ *not* expired, and gate `setEnactedIdsForEpoch` behind the same soak flag as the pparam flip.

---

### L-RSS — Medium-High — `maxRefScriptSizePerTx` (204 800) is not enforced

**Status:** CONFIRMED. `grep -rn "204800\|204_800"` over every `src/main` → nothing; `RefScriptsSizeTooBig` exists only in the N2C error codecs; `totalReferenceScriptsSize` feeds only the tier fee. bean's catalogue grades it CONSENSUS-CRITICAL (`conformance/catalogue/19-rule-boundaries.md:139-150`, RUL-03). A tx referencing > 200 KiB of reference scripts is rejected by the network and admitted, diffused and packed by bean.

---

### D-BSIZE — Medium-High — Declared `block_body_size` is never compared with the actual body

**Status:** CONFIRMED. `network-protocols/…/blockfetch/FetchedBlockVerifier.java:79` (declared vs `maxBlockBodySize`), `:174` (declared vs the *other* declared); `grep WrongBlockBodySize` → none. A leader declaring `block_body_size = 1` with a large body passes the ceiling and the hash check; bean applies; cardano-node raises `WrongBlockBodySizeBBODY`. The AR4-02 receive-side ceiling is bypassable by under-declaring. **Fix:** compare against the summed segment length in `verifyBodyHash`; apply the ceiling to the actual length.

---

### D-HDRARITY — Medium-High — The live header decoder discards every array arity

**Status:** CONFIRMED (bean) / PLAUSIBLE (upstream's exact-arity `HeaderBody` decoder — not shown in this tree; bean's own offline `PraosHeader.java:106-134` asserts arity 10/12 and refuses anything else, so two decoders in one repo disagree). `BlockHeader.java:276-296` and `HeaderValidator.java:289-312` discard five `readArrayHeader()` results each; only the hot-KES-key length is checked. A leader appends an 11th field inside the KES-signed region; KES/VRF/ocert pass; bean reads ten fields positionally and adopts. **Fix:** `readArrayHeaderExact`, or route the live path through `PraosHeader`.

---

### D-POP — Medium-High — The tag-19 possession proof is verified only in Gate B

**Status:** CONFIRMED. `LedgerHandleTxApplier.java:229-231` wires the verifier on the only `DijkstraLedgerValidator` and its comment claims this "covers both mempool admission and block apply" — false: the mempool runs `LedgerValidator` (`Mempool.java:600, 1240`) and the follow runs `BlockValidator`. `CertState.java:187` ignores tag 19; `LedgerState.java:432-433` stores the key with no PoP check while its javadoc (`:636-637`) asserts the rule is enforced; `ConwayTx.java:975-979` already records the mempool over-acceptance. Upstream #6048 makes `StakePoolNotRegisteredOnKeyPOOL` / `BlsKeyPossessionProofInvalidPOOL` transaction failures. Downstream the seat degrades to keyless (`LeiosSeatCommittee.java:353-358`) so the divergence never surfaces. **Fix:** a shared validator seam; correct both javadocs. See also L-POPDST.

---

### L-POPDST — Medium-High — Two resolutions of the PoP domain tag; the Gate B rule uses the wrong one by default

**Status:** CONFIRMED (mechanism); whether the live node process sets `-Dcardano.bean.leios.pop.dst` could not be determined from this tree (the runbook shows it only for the registration tool). `crypto/…/BlsVote.java:537` (`ACTIVE_POP_DST = resolvePopDst(System.getProperty(…))`), `:549` (`null → SIGNING_SUITE`), `:596-598` (two-arg `verifyPossessionProof` → `ACTIVE_POP_DST`); `LeiosPopDst.java:70-73` (`W36 → POP_SUITE`); `LedgerHandleTxApplier.java:231` binds the **two-arg** overload; `LeiosSeatCommittee.java:338` uses the generation-aware resolution. A valid W36 tag-19 cert in a certified EB → Gate B `BlsKeyPossessionProofInvalidPOOL`; under MONITOR a **false** divergence corrupts the soak evidence the ENFORCE flip is gated on; under ENFORCE a false PARK. Fires exactly when operators rotate keys (the w38 feature). Secondary: `LeiosKeyRegistrationMain.java:120,129` prints `activePopDst()` while the proof above it used `LeiosOperatorBlsKey.popDst()`. **Fix:** delete `ACTIVE_POP_DST`; route every caller through `LeiosPopDst.forPrototype(LeiosPrototype.active())`.

---

### L-BODY10S — Medium-High — The standing notify thread still blocks 10 s on `fetchBlockOrNull` (N-TXS not closed)

**Status:** CONFIRMED. `LeiosEbFollower.java:1379` (`fetchBlockOrNull(fetch, txOffer.point(), replyTimeoutNanos)` in the `BlockTxsOffer` branch, **before** the newly budgeted `pullClosure`), `:650` (wired with `TARGETED_REPLY_TIMEOUT_NANOS`), `:1116` (10 s); `edd538e36` capped only `pullClosure` (`:1415-1422`, 1.5 s) and names this residual in its message. A peer offering a point and never answering `MsgLeiosBlockRequest` stalls every `Votes` item behind it — including a reconnecting subscriber's seeded batch from `d2e08f133` — for 10 s per offer against a ~4 s window. **Fix:** the same total budget on the body fetch, or hand it to the throwaway ladder as the bare `BlockOffer` already does.

---

### S-IMM-CRC — Medium-High — The settled block store has no content integrity; the stored hash is never checked

**Status:** CONFIRMED (fault model: media decay / torn write, not attacker-triggered). `storage/…/Segment.java:36-37` (framing: length prefixes, no CRC), `:581-591` (`read` returns raw bytes); `ImmutableDb.java:525-526` (pairs them with the *index's* stored hash, unverified); `node-app/…/SettledSinkReplay.java:152` (restart fold uses the stored hash as identity). A flipped byte in a `TxOut` that still decodes as CBOR enters the live UTxO on restart replay, is flushed into a run, served over N2C and spent by the producer. Every sibling store verifies content (snapshot base SHA-256 on every open; volatile-fragment sidecar SHA-256 + per-block validator; `EbTxStore` CRC-32; checkpoint SHA-256), and the reference ImmutableDB carries per-block CRCs. **Fix:** verify `blake2b-256(header) == e.hash()` and the header's `body_hash` in `ImmutableDb.read` (or at least in `scanStrict`/`scanComplete`).

---

### S-IMM-DIRSYNC — Medium-High — A new segment file is never directory-fsynced, so `durableTip` over-promises

**Status:** CONFIRMED (absent call) / PLAUSIBLE (the loss step). `ImmutableDb.java:253-255` (rollover: `openSegment(id+1)` + `scan()`, no `forceDirectory`); `forceDirectory` appears only for the index-sidecar rename (`:1107`); every sibling store fsyncs the directory after create/unlink (`UtxoRun.java:328,528,557`, `LsmUtxoStore.java:921,973,1027`, `VolatileFragmentStore.java:156`, `EbTxStore.java:438`). `tipSlot()` reads `durableTip` (`:373-376`), the clamp for the UTxO-overlay checkpoint (`FullNodeMain.java:2721`, shutdown `:1052-1053`, Option C #131). A crash after `sync()` returns but before the new file's directory entry is durable loses up to one segment (512 MiB); reopen succeeds with a silently regressed tip; the overlay checkpoint sits above it → `REALIGN_TO_TIP`, pointer-only, no value undo (`SnapshotUtxoLsm.realignTo:818-838`). **Fix:** `forceDirectory(dir)` after creating the segment, before its first record.

---

### S-IMM-ENOSPC — Medium-High — A failed append leaves an untruncated partial record; the heal runs before the caller validates

**Status:** CONFIRMED. `Segment.java:517-554` (`append`: the `catch (IOException)` at `:551-553` rethrows with no `truncate(appendOffset)`); `:496-498` (`scan` truncates + `force(true)` in place before `ImmutableDb.openAndScanSegments:666-712` runs identity and continuity checks). ENOSPC mid-body (the darwin-2 case, 2026-09-13): the file is longer than `appendOffset`; a later shorter record leaves a suffix of the failed body past it; on reopen the lenient tail scan can emit that garbage as a record whenever its length fields fit, then `:685-691` `discontinuous immutable block numbers` → **store unopenable** — and the scan has already irreversibly shortened the segment. **Fix:** truncate + force in the append catch; hoist the heal past the caller's acceptance.

---

### C-KESOC — Medium-High — `PoolKeys.loadFrom` never checks the KES signing key matches the op-cert's hot key, nor that the op-cert verifies

**Status:** CONFIRMED. `node-app/…/forge/PoolKeys.java:79-105` cross-checks only the optional public `vrf.vkey`/`cold.vkey`; `Sum6Kes.verificationKey(…)` has **zero** production callers; `OperationalCert.verify` (`crypto/…/OperationalCert.java:67-69`) is called only from `HeaderValidator:129`. `ForgeLoop.java:1292` signs with `kesKey` while the header carries `opcert.hotKesVKey()`. An operator who regenerates `kes.skey` and keeps a stale `opcert.cert` (or the reverse) boots clean, "forge armed", wins slots, and every block is rejected network-wide as `InvalidKesSignatureOCERT` with no local signal — the shape of the recorded "stale opcerts → 0 forges" incident. **Fix:** two checks at `:104`, fail-loud like `vrf.vkey`.

---
### Medium findings (grouped by module)

**Consensus / follow path**

- **K-FPARAM — Medium — CONFIRMED (latent).** `FullNodeMain.java:5266` hardcodes `activeSlotCoeff = HeaderMonitor.MAINNET_ACTIVE_SLOT_COEFF` (1/20) for the multi-peer validator, while the forge and schedule read genesis (`ProducerWiring.java:1789`, `FullNodeMain.java:3723-3726`); `HeaderMonitor.randomnessStabilisationWindow` bakes `80·k` (`:234-236`). Two `f` values in one process. Inert on every current net (all 0.05); on `devnet/data/shelley-genesis.json` (f = 0.1) half of legitimate headers fail the leader threshold under ENFORCE and the nonce freezes at the wrong slot. **Fix:** read `f` from genesis on the follow path; assert validator-f == forge-f at wiring.
- **K-ETASWALLOW — Medium — CONFIRMED.** `FromGenesisEpochNonce.java:215-223` catches `RuntimeException` → WARNING; the block stays adopted (UTxO, σ), its VRF output is missing from η forever; `:195-199` skips an unparsed era silently. This is the producer's η source on magic-164 (`FullNodeMain.java:2243`, sibling in `CompositeBlockSink`, `:1968`), so a swallow bypasses the composite's all-or-nothing rollback. The comment itself records a prior episode of ~9 % unfolded blocks. **Fix:** rethrow, or count the hole and veto forging until `refoldFromStore()` heals it.
- **F-SINKROLL — Medium — CONFIRMED (structural).** `CompositeBlockSink.java:99-115`: `rollbackTo`, `beginReorgBatch`, `endReorgBatch` fan out with no containment, unlike `applyBlock`/`applyDecoded` (`:45-92`, reverse rewind + `addSuppressed`). `ReorgCoordinator`'s apply-failure path calls `sink.rollbackTo(backPoint)` **before** `rollChainBackOrFail`, so a throw from sink *i* skips *i+1…n* and leaves ChainDb on the new branch with trailing sinks on the old — the #35 σ-drift shape the surrounding comments defend against. No production sink throws from `rollbackTo` today; an mmap/IO `UncheckedIOException` or a future sink re-arms it. **Fix:** the same try/`addSuppressed`/continue discipline.

**Network**

- **N-BFPRE — Medium — CONFIRMED.** `BlockFetchServer.java:210-234` walks up to 4096 `nextHeader` + `peekBlock` calls (or 8 MiB of bodies) before deciding, then answers `MsgNoBlocks` on `CapExceeded`; `peekBlock` has no production override so `ChainReader.java:60` falls back to `block(point)` — a full body read. ~70 bytes of `MsgRequestRange` per ~8 000 store lookups, unauthenticated, unthrottled. **Fix:** decide the count cap from headers alone; make `peekBlock` an index probe.
- **N-ACCLOG — Medium — CONFIRMED.** `RelayServer.java:700-728`: one WARNING per refused connection (cap and per-IP), pre-handshake, no dedup or rate limit. Hold 32 connections, then hammer `connect`: ~5 k/s × ~80 B ≈ 34 GB/day of log. Project memory records the darwin-2 disk-full outage and a >5 GB node log. **Fix:** per-source counter logged on an interval, as `quietTermination` already does.

**Decoders (the L-W35 class, second half)**

- **D-IDXRANGE — Medium — CONFIRMED.** `ConwayBlockBody.java:456` (`valid = !invalid.contains((long) i)`) and `ConwayTx.java:1425-1431` never range-check `invalid_transactions`; the javadoc at `:486-488` names the missing `inRange` check. `{7}` on a 3-tx body: cardano-node fails the block; bean applies all three as valid, spending inputs where the network took collateral. `readWord32` maps `0xFFFF_FFFF` to −1 and silently drops the flag. **Fix:** `requireInRange(index, 0, bodies.size())` in both.
- **D-REFTYPE — Medium — CONFIRMED.** `ConwayOutputCodec.java:211` (`int type = (int) sr.readUInt()`), `:215` (`tagged[0] = (byte) type`), `:102` (same in `referenceScriptSize`); `BlockView.java:196` and `BlockHeader.java:172` (`int era = (int) r.readUInt()`); `EraHeaderPoint.java:118,123`; `CostModels.java:86,90` (cost-model language key); `UpdateProposals.java:305`; `ScriptDataBuilder.java:345`; snapshot-input sites in `LedgerSnapshot.java:166-235` (one narrows a **length**), `CertState.java:403,417`, `SnapshotGovStateLoader.java:216`. `type = 0x1_0000_0000` narrows to **0** → a full `NativeScriptWitness` that `ScriptPurposePlan.java:281-289` registers as an *active* reference provider; `0x1_0000_0006` dispatches as Conway. Every block. `ef54ebd75` says "roughly forty more sites"; these are the ones on the every-block path. **Fix:** `readSmallTag`/`readWord32`/`readUInt16Exact` as the three fixed files got.
- **D-TXOUT — Medium — CONFIRMED.** `ConwayOutputCodec.java:252-274`: Babbage TxOut decoded as an open map — `default -> r.skipValue()`, address defaults to `new byte[0]`, value to `ada(0)`; `decodeValue` (`:308`) does not check arity 2. The pinned CDDL (`ledger-dijkstra/src/test/resources/golden/dijkstra.cddl:212-217`) has keys 0/1 mandatory and the map closed; bean's own `StrictTxOutWireCheck.java:51-57` encodes exactly that and is owner-gated off. `{0: addr, 1: 2000000, 9: h'00'}` → bean admits and can forge a body the network cannot deserialize; the missing-address half is only partly caught by `requireOutputAddresses` (L-NET). **Fix:** required 0/1, unknown-key reject in the production decoder.

**Leios operations**

- **L-KEYREG1ST — Medium — CONFIRMED (introduced by `d479294ce` + `22ca59b37`).** `LeiosOperatorBlsKey.java:242-245` (`loadFromPoolDir` → `all.get(0)`), `LeiosKeyRegistrationMain.java:100,114` (registers that key), runbook `lode/runbooks/leios-darwin2-operations.md:230-231` (rotation pair documented **previous first**). Following the runbook and then running the tool registers the *superseded* key; a pool cert is a full replacement, so the pool is rolled back to an expiring key and goes mute — the failure the pair exists to prevent. Pinned by `LeiosOperatorBlsKeyRotationPairTest.java:149-156` ("the registration tool is unchanged"). **Fix:** the tool uses `loadAllFromPoolDir`, refuses (or requires `--pubkey`) when > 1, prints every key.
- **L-ENVREGEX — Medium — CONFIRMED.** `LeiosOperatorBlsKey.java:112` (`"cborHex"\s*:\s*"([0-9a-fA-F]+)"`), `:315-321` (`while (m.find())`): an envelope whose value has one non-hex character, is empty, or whose key is misspelled produces **no match and is skipped**. The javadoc (`:302-305`), the commit message and the runbook all claim "one malformed member fails the load". The pinning test uses valid hex and exercises only the length check. **Fix:** parse JSON, or require hex-match count == `"cborHex"` occurrence count.
- **L-EBMEM — Medium — CONFIRMED.** `LeiosRelayStore.java:88-89, 101, 195-202`: retention by **count** only (`MAX_RETAINED_EBS = 8192`); each point holds an EB plus its closure (up to 1 MB on magic-164, 12 MB on devnet params). Worst case ~8 GB of heap driven by upstream offers. The producer-side map has both bounds (`LeiosProducerService.java:370, 390`). **Fix:** the same byte budget.

**Storage**

- **S-EBTX-GROW — Medium — CONFIRMED.** `HistoryRetention.java:115-120` returns `null` (no pruner) when `policy.archival()`; `NodeConfig.java:382` `historyRetention = null` ⇒ archival by default; `EbTxStore.pruneBelow` is called only from that pruner (`:130-132`). The wiring's own javadoc (`:103-107`) states the consequence; `EbTxStore`'s class doc (`:89-95`) asserts bounded growth unconditionally. `eb-txs.dat` and its in-memory index grow one entry per EB for the life of a default Leios node; boot re-scans the whole file. Also: `decode()` (`:554-559`) re-reads counts without `scan`'s bounds; `close()` sets no flag so `put`'s heal can reopen after shutdown. **Fix:** a bounded EB window independent of `--history-retention`, or correct the doc and log once.
- **S-LSM-COMPACT-HEAP — Medium — CONFIRMED.** `LsmUtxoStore.java:704-709` compacts with the unsorted `UtxoRun.build`, which buffers every index record (`:271-293`, ~100 B each) although `mergeIterator` (`:736-802`) already emits sorted, deduplicated keys and `buildSorted` (`:341-347`) streams. `compactOnce` runs synchronously on the fold path under the store monitor (`SnapshotUtxoLsm.java:645, 909, 938, 989`). A from-genesis node (magic-164; mainnet-from-genesis) has no snapshot base, so one bottom-level compaction materialises ~N × 100 B — > 1 GB at mainnet scale — a deterministic OOM cliff that repeats on retry. **Fix:** a count-tolerant `buildSorted` (placeholder count, patch header after drain).
- **S-LSM-TRUNCATE — Medium — CONFIRMED.** `LsmUtxoStore.java:685-696`: `runs.set(List.of()); nextRunSeq = 0; persistManifest()` **then** `deleteRunFiles(…)`, which can throw (`deleteIfExists`, `forceDirectory` → `CorruptStoreException`). An IO error there leaves `run-00000000.*` on disk with `nextRunSeq == 0`; every later flush hits `refusing to replace existing run files` (`UtxoRun.java:268-270`) — the overlay is wedged until restart. The failure escapes `reset()` (`SnapshotUtxoLsm.java:1135-1139`) before `head`/`volatilePoints`/`undoLog` are reset. **Fix:** delete (or rename out of the namespace) before committing the empty manifest; never rewind `nextRunSeq`; reset in-memory state in a `finally`.
- **S-IMM-FSYNCERR — Medium — PLAUSIBLE (code confirmed; OS half not exercised).** `Segment.java:557-571` leaves `dirty = true` on a failed `force`; `ChainDb.java:949-956` retries silently. Since Linux 4.13 an fsync error is reported once and the dirty pages dropped; the retry succeeds on discarded data, `dirty` clears, and `ImmutableDb.sync():279` publishes `durableTip = tip` for blocks not on disk — the same `durableTip` the overlay checkpoint is clamped to. **Fix:** treat a segment fsync failure as fatal for durability.

**Ledger**

- **C-KESGEN — Medium — CONFIRMED.** `HeaderMonitor.java:212-215` (`SLOTS_PER_KES_PERIOD = 129_600`, `MAX_KES_EVOLUTIONS = 62`) used on validate (`FullNodeMain.java:4747-4748`, `:5460-5461`) and forge (`ProducerWiring.java:2034-2035`; `ForgeServeMain.java:148`), while `ShelleyGenesis.java:106` parses both. Both in-tree devnet genesis files say `maxKESEvolutions: 60`; bean forges at relative periods 60–61 (~3 days of blocks) every other node rejects as `KESAfterEndOCERT`, and accepts them from others. Public nets coincide (129600/62). **Fix:** thread `g.slotsPerKesPeriod()` / `g.maxKesEvolutions()`; keep the constants as the no-genesis fallback; log the resolved pair.
- **L-GOVPRUNE — Medium — CONFIRMED.** `GovState.removeProposals` has exactly one main caller (`LedgerAccountingGovernanceState.java:398`) on a path node-app never enters; `RatifyMonitor.applyBlock:245-267` removes nothing; `SnapshotGovStateLoader.java:434-436` gives any post-snapshot proposal expiry `ratifyEpoch + 1_000_000`. The tabled set never shrinks; `expiredIds` is permanently empty on the live path; non-chaining actions stay eligible forever; N2C `GetProposals` serves actions the network removed epochs ago.
- **L-PLEDGE — Medium — CONFIRMED.** `StakeDelegationCerts.java:530` `long pledge = r.readUInt()` (unranged) vs `Rewards.java:197` `if (pledge > ownerStake)` (signed). A wire-legal `pledge = 2^64−1` is paid full rewards by bean and `mempty` by upstream.

**Plutus (PLAUSIBLE pair — needs the reference at the pin)**

- **P-CASECONST — Medium — PLAUSIBLE.** `CekMachine.java:502-532, 821-842`: `case` on a builtin constant is enabled by UPLC ≥ 1.1.0 alone (`UplcFlatDecoder.java:199-209`; `PlcVersionAvailability:124` grants V3 1.1.0 at PV9), with no PV/variant gate — unlike the two other van-Rossem-era switches bean does carry. If upstream gates `caseBuiltin` at van Rossem, `(case (con integer 3) …)` at PV9/10 is a machine error upstream and returns a branch in bean. **Verify** `Cek/Internal.hs` `FrameCases`/`VCon` at `252301c`; key on `CostModelTemplate` if gated, else document.
- **P-LISTMEM — Medium — PLAUSIBLE.** `ExMemory.java:113` measures a list as `elems.size()`; upstream's `ExMemoryUsage [a]` sums element usages (`ListCostedByLength` exists precisely because the default is not the length). Observable only through `listToArray` (V3, PV11, `linear_in_x`): 5 elements × 10 words → upstream 50, bean 5 → under-charge → wrong `is_valid`. **Fix:** per-builtin size override for `listToArray`.

**Observability**

- **O-PEERS — Medium — CONFIRMED (introduced by `c434cc588`).** `MetricsServer.java:169` registers `/peers` on the same `HttpServer` as `/metrics` (`:130-134`, `--metrics-bind`), with no independent bind, no auth, and the off-box warning naming only `/metrics` (`FullNodeMain.java:990-999`). The design doc committed one commit earlier (`lode/plan/remote-node-observability.md:646-648`) says `/peers` "gets the stricter bind … must not be given a weaker one". An operator who already set `--metrics-bind <vSwitch addr>` (as the 2026-08-17 catalogue instructs `bean-pool.nix` to do) now publishes every peer id, connection age, per-peer RTT and candidate tip of a block producer with no config change — the topology disclosure the doc names as enabling targeted eclipse. **Fix:** `--peers-bind`/`--peers-enable` defaulting loopback+off, or refuse `/peers` when `exposedOffBox()`.

### Low findings (grouped)

- **K-GOVGUARD — Low-Med — C.** `GovernanceTracker.java:286-288` slot-only guard; `LedgerStateTracker.java:348-354` throws on same-slot-different-hash. Contained today by the σ tracker's throw + composite rollback. Mirror it.
- **K-COMPOSITE3 — Low-Med — C (latent).** `CompositeBlockSink` overrides the 2-arg `applyBlock`, `applyDecoded`, `rollbackTo`, batch and cursor methods but not `applyBlock(point, raw, List)` nor `applyCertifiedBlock` (`BlockSink.java:41, 67` defaults route to the 2-arg) — the exact decorator hazard `BlockSink.java:60-63` warns about. `AdoptionSinkCoordinator.java:57` and `LeiosAnnouncementBlockSink.java:69` forward the 3-arg. All production call sites use the 2-arg today and EB closures resolve below the composite.
- **K-OBSOLETE — Low-Med — C.** `HeaderMonitor.java:223` `MAX_SUPPORTED_PROTOCOL_MAJOR = 11` while bean forges 12 on magic-24/164; `HeaderValidator.readHeaderFields` skips field 9; no accept-side ObsoleteNode halt on `enacted > supported` (the forge side does refuse, `ProducerWiring.java:1546-1560`).
- **F-SNAPWARN — Low-Med — C.** `NodeBootstrap.java:92-94, 112`: non-producers on a public magic get `WARN_ONLY` (`MithrilSnapshotVerification.java:113-125`: a missing manifest is a log line and a trusted load); `pinnedSnapshotNetwork` is `null` when the pinned-roots property is off. No banner row names the resolved policy. The live producer is `STRICT`.
- **F-TARGETSIZE — Low — C.** `NodeFollower.java:1571-1578` calls the 3-arg `FetchedBlockVerifier.verify` (`maxBlockBodySize = 0` ⇒ disabled); multi-peer passes the live value (`MultiPeerFollower.java:5318-5323`).
- **F-DEFERRED — Low — C.** `DeferredRules.java:40-73` (printed at `FullNodeMain.java:4011`) still lists gov vote semantics and pool-registration conservation as deferred although `FullNodeMain.java:1524-1525, 4810-4817` now require them, and omits the genuinely half-closed rules (`validCommitteeTerm`, L-SDH's twin D-AUX, D-BVEC, D-BSIZE). Make it derivable or test-pinned.
- **F-TICK — Low — P.** `MultiPeerFollower.java:4554, 4700-4706, 421, 5245`: same-tick fall-through can hold `selectionMonitor` for N × 4 s; only the ticker thread contends.
- **N-PXSPOOF — Low-Med — C (default off).** `RelayServer.java:867-877`: with `--expect-proxy-header`, PROXY is parsed on *every* inbound socket, so a direct peer can forge its label; the label keys `ConsumerRegistry` (`putIfAbsent`/`remove` → collision evicts a legitimate peer's entry) and telemetry attribution. The per-IP eclipse cap is correctly keyed on the socket address (`:832-836`) — that is what keeps this Low. The parser itself (`ProxyProtocolHeader`) is well-defended and pre-dates `c434cc588`; its doc at `:100-102` about the per-IP waiver is stale. **Fix:** accept PROXY only from a trusted-forwarder CIDR.
- **D-ENV — Low-Med — C (bean) / P (upstream accepts the indefinite form, as bean's own `ConwayCbor.readCredential:151-154` assumes).** `ConwayTx.java:89-95`: an indefinite-length envelope (`readArrayHeader() == −1`) never reads `is_valid` and then fails on the bool → tx rejected; `StandaloneTxEnvelope.java:84-87` returns `n < 4 || …` → **`true`** for `9F body wits F4 aux FF` — a phase-2-invalid tx reported valid. Make both handle `n < 0` the same way.
- **D-BODYREQ — Low-Med — C.** `ConwayTx.decodeBody0:399-402` has no required-key check; `fee[0] = {0}` default (`:361`); same for `DijkstraTx.decodeBody:339-420`. A body with keys 0 and 2 but **no key 1** decodes as output-less and passes conservation as `consumed == fee` where upstream fails the decode.
- **M-PACKQ — Low-Med — P (structure C; cost unmeasured — instrument first, per the house rule).** `BlockPacker.java:102-127, 133-135, 144-152`: re-encodes the whole body (`BlockForge.body(txs).size()`) and decodes a witness set per candidate with no early exit once full; run twice by `packForForgeRechecked`. O(N × maxBlockBodySize) per tick at N in the tens of thousands.
- **M-BATCH2 — Low (Medium if R1 armed) — C.** `MempoolPruneBlockSink.java:351-356`: the undecodable-block catch inside a batch does not set `pendingSpentInputs = null`, so the chunk's union is advertised complete — the discipline `281477e7d` installed at the flush is missing at the accumulation site.
- **M-HASTX — Low-Med — C.** `Mempool.java:2648` `synchronized hasTx`, called per announced txid from `TxSubmission2Server.java:622-632` — the same convoy D2/PERF-11 removed from `size()` (`sizeLockFree`, `:4110`). Publish a lock-free id set beside `cachedSnapshot`.
- **S-LSM-RUNCRC — Low-Med — C (acknowledged in-code, `UtxoRun.java:705-706`).** Run files and `MANIFEST` (`Manifest.java:101-122` uses `writeAtomicRaw`, not the CRC32C `writeAtomic`) carry no checksum; the only guard is the ascending-order scan, disableable by `-Dcardano.bean.utxorun.skipSortCheck`. The immutable snapshot base *is* SHA-256-verified on every open.
- **S-UTXO-STAGE — Low-Med — C.** `SnapshotUtxoLsm.java:637-642, 981-986`: `volatilePoints` drained and pre-images moved into `undoLog` **before** `head.foldThrough` (which can throw on a flush failure the checkpoint loop swallows); phantom undo entries evict real ones. `MultiForkUtxoSink.persistUpTo` (`:351-354`) already does it in the right order.
- **S-IMM-FORCEORDER — Low (latent) — C.** `ImmutableDb.java:253-268`: a forced append fsyncs the *new* segment (`:257`) before the loop forces older dirty ones (`:262`); the comment shows the case was seen and the barrier ordered wrong. Unreachable today (`ChainDb` appends with `fsync=false`).
- **C-BATCHACC — Low — C.** `DalekBatchVerifier.java:114-128`: the cofactored batch accept is not re-checked against libsodium; sound only because the input is settled history, and nothing makes that mechanical. Replay-only today.
- **L-PARTIAL — Low — P.** `LedgerHandleTxApplier.java:279-289`: cert/gov overlays are assigned before `state.apply(diff, slot)`; a throw from `apply` reproduces the shape `30399b0f1` fixed. Compute the handle first.
- **L-DISJ — Low-Med — C (armed only).** `ScriptPurposePlan.requireDisjointInputs` (`:242-259`) rejects `spend ∩ collateral` / `ref ∩ collateral` (not upstream rules) with no PV gate although UTX-22/RUL-38 say the check is off at PV11; the whole family — including the only `MissingRequiredDatums` and duplicate-redeemer-pointer checks in the tree — is behind default-off `-Dcardano.bean.script-plan.enforce`.
- **P-ARRLENIENT — Low-Med — C.** `Builtins.java:954-958`: `indexArray`/`lengthOfArray` accept a `ProtoList`; upstream fails unlifting. V3 PV11.
- **P-VALUEAVAIL — Low — P.** `builtin-availability/builtins-introduced-in.txt` lists the seven CIP-153 `Value` builtins (tags 94–100) at PV11 under `# batch6`; upstream's `batch6` is `[ExpModInteger, DropList, LengthOfArray, ListToArray, IndexArray, G1/G2 multiScalarMul]`. Re-derive from `Versions.hs` at the pin.
- **R-REUSE3X — Low-Med — C (introduced by `20ec2c330` + `7f26c82f2`).** `EbFoldingBlockSink.java:655` `reuseReduced(…)` has no per-RB dedup while `record()` does; three sinks share one `LeiosClosureDivergence` (`FullNodeMain.java:1859, 1878, 1908`), each with its own reuse set → 3× over-count on the status line built to replace grepping 448 MB of log.
- **R-GATEBSLOT — Low-Med — P.** `91ade5874` runs `requireValidityInterval` at the EB's **announce** slot (`LedgerHandleTxApplier.java:251`); the commit says the choice is "reasoned rather than observed". If the network judges at the certifying RB's slot, closures expiring in the announce→certify gap become false Gate B refusals — inflating divergence counts today, false PARKs under `leios.eb.enforce`. Run the `SettledSegmentReplay` check the commit names before either enforce flag.
- **O-GAUGE — Low — C.** `MetricsServer.java:64-72` walks `servedView().transactions()` per scrape (O(mempool); safe, frozen prefix). Publish a running total.
- **Doc: `dd4ea74a0`.** Runbook §3 "the budget follows it automatically" is false (boot-time only; see L-GOVPARAM). The `devnetLeiosParams()` arm (S_EB-tx = 12 MB) now yields 24 180 000 B > the pin — a silent change on the demo wire.

---
## Architecture (intended vs actual)

### What holds (do not re-litigate)

ADR-0008/0009 module direction is CI-enforced; `N2nDuplex`, `VolatileFragment`, the three-owner publication cut, `WitnessValidator`, `ProducerWiring`, `MultiPeerBranchLedgerGate`, `FailOpenDecision` are real seams. `CompositeBlockSink.applyBlock`/`applyDecoded` are genuinely atomic. The chain-selection order matches `comparePraos` clause for clause. The leadership math, nonce transition, op-cert counter rule, KES evolution/zeroization, body-hash and chaining checks, VRF preimages/tags and every FFM downcall bound were read and found exact. No hand-rolled cryptographic primitive exists (blst / libsodium / BouncyCastle only). The `ProxyProtocolHeader` parser is the best-defended untrusted-input reader in the network layer.

### Where the docs and the code now disagree

| Claim (where) | Code |
|---|---|
| `EnforcementPosture`: `phase-2 : follow enforce (halts)` on `--peers` | phase-2 is not evaluated on `--peers` (F-P2MULTI); the caveat line vanishes when the ledger gate is armed |
| `MultiPeerBranchLedgerGate.java:250-256`: ancestor state "not reconstructible here" | `SinglePeerValidationWindow.prepare` reconstructs it, fail-closed (L-A1 re-rank) |
| `LedgerHandleTxApplier.java:229-231`: PoP verifier "covers both mempool admission and block apply" | only Gate B (D-POP) |
| `LedgerState.java:636-637`: tag-19 rules "enforced before a transaction is applied" | the key is stored unverified (D-POP) |
| `LedgerState.java:124-127`: `poolParams` holds the *frozen* go-snapshot params | overwritten on every re-registration; rewards use the live map (L-PPFREEZE) |
| `LeiosOperatorBlsKey.java:302-305`, runbook §3, `d479294ce`: "one malformed member fails the load" | the regex skips it (L-ENVREGEX) |
| Runbook §3: Leios params "governed … the budget follows it automatically" | read once from the genesis file (L-GOVPARAM) |
| `EbTxStore.java:89-95`: bounded by the retention horizon | no pruner under the default archival policy (S-EBTX-GROW) |
| `lode/plan/remote-node-observability.md:646-648`: `/peers` gets the stricter bind | inherits `--metrics-bind`, no separate control (O-PEERS) |
| `ProxyProtocolHeader.java:100-102`: per-IP cap waived on an `expectProxyHeader` listener | waived on `forwardedInbound || loopback`, a different flag |
| `DeferredRules.CURRENT` ("verified against the code, 2026-06") | lists rules now enforced; omits D-AUX, D-BVEC, D-BSIZE, L-COLW, L-REFUND, L-PRET, L-RSS, `validCommitteeTerm` |
| `Regression_202_…` : VRF key binding "recorded … so the gap is visible" | visible, unfixed, unranked (K-VRFBIND) |
| `conformance/catalogue/06-utxo-witness-rules.md` UTX-32 (collateral needs vkey witnesses) — CONFIRMED | wired only under the Byron gate (L-COLW) |
| `conformance/catalogue/19-rule-boundaries.md` RUL-03 (`maxRefScriptSizePerTx`) — CONSENSUS-CRITICAL | not implemented (L-RSS) |
| ADR-0012 `EraCodec`; `Era.DIJKSTRA.codecsImplemented=false`; `eraForProtocol` default Conway | unchanged since 09-18 (A-ERA) |
| ADR-0015 status Proposed; `LedgerValidator` ≪ 1000 | 2420 lines |

### Dual paths (ARCH-DUAL, updated)

Unchanged: single- vs multi-peer follow; demo vs CIP Leios; two CBOR profiles; two rollback UTxO engines (plus a third: `CompositeSettled` is production-dead and `SnapshotUtxoLsm.SnapshotSettled` re-implements it). **Resolved:** the governance fold is now one path (`7f26c82f2`); Gate B decide/apply share `applyLevels` (`91ade5874`). **New:** two PoP-DST resolutions (L-POPDST); two `f` values (K-FPARAM); two k values (`ConsensusConstants` vs genesis, K-KPARAM); two header decoders that disagree on arity (D-HDRARITY); two vote-key schemes (W35 derived vs W36 registered) both still in main.

### Compile-time constants that should be genesis-driven

`SECURITY_PARAM_K = 2160` (K-KPARAM), `MAINNET_ACTIVE_SLOT_COEFF = 1/20` on the follow path (K-FPARAM), `SLOTS_PER_KES_PERIOD = 129_600` / `MAX_KES_EVOLUTIONS = 62` (C-KESGEN), `MAX_SUPPORTED_PROTOCOL_MAJOR = 11` (K-OBSOLETE), `LeiosParams` from the genesis *file* rather than enacted pparams (L-GOVPARAM), `maxRefScriptSizePerTx` absent (L-RSS), `eMax` absent from `ProtocolParams` (L-PRET), ρ/τ/a₀/nOpt absent from `ProtocolParams` (L-RWPP). Every one is exact on mainnet and wrong somewhere bean actually runs.

### `-D` audit (node-app main, 73 keys + 4 cross-module)

Every `Mode.parse` on the follow path falls back to the **weaker** mode on an unrecognised value (`multipeer.ledgerGate` → MONITOR, `leios.vote.validate` → MONITOR, `forge.partitionVeto` → OFF); only `peer.leadership` falls back to ENFORCE. The `mempool.bytes/txcount/maxAgeSlots` overrides fail loud on a bad value — the right pattern, applied to the least safety-relevant keys. Not on the banner: `snapshot-roots.enforce` (F-SNAPWARN), `peer.leadership.off`, `leios.eb.enforce`, `leios.vote.validate`, `ratify.enact`, `leios.pop.dst` (L-POPDST), `script-plan.enforce`'s coupling to `is_valid` normalisation (M-ISVALID), `bootstrap-witness.enforce`'s coupling to collateral witnesses (L-COLW).

---

## What changed since 2026-09-18

### The six named fixes

| Fix | Commit | Verdict | Evidence |
|---|---|---|---|
| **L-FEE** | `bb245a21f` | **PARTIAL — correct arithmetic, incomplete coverage, one new defect** | Ceiling-of-one-sum is exact (`Ratio.ceiling` bumps only on a positive remainder; the 10/10 discriminator is pinned); `BigInteger` totExUnits over all redeemers; wired on `applyBlockTransaction:667` and `Mempool:4393`; `BlockTransaction.size()` is the 3-element form. **Not** wired on the Dijkstra path (L-FEE-DJ: `DijkstraLedgerValidator:502,:823` use the 2-arg overload — the era the live producer runs). **Introduced** L-EXU (block path prices before capping; `ceilingToLong` throws `ArithmeticException`, not `ValidationException`). |
| **L-RAT** | `44c0826c7` | **PARTIAL — treasury bound correct and complete; retry defeated; timing skew** | All **four** production `Inputs` builders pass a real pot (the commit names three; `GenesisStakingReplay.java:446-456` is the fourth); the 6-arg overload is gone; `UNBOUNDED_TREASURY` has zero main callers; late binding fails closed to 0. No double-apply on retry (`applyParameterChange` is absolute; `applyEnactedTreasuryWithdrawals`'s only caller is off the node path). **But** the retry cannot recover a partial fan-out (L-ENACT2) — the case its message describes. **Timing:** sink order is utxo → governance → **govEnactor** → pvEnactor → **ledgerState** → mempool-prune → **ratifyMonitor** (`NodeBootstrap.composeFollowSink:216-252`), so `GovernanceEnactor` bounds against **pre-boundary** pots (stale-low → false-stall, the opposite sign to the bug closed); `RatifyMonitor.applyBlock` reads post-tick pots (correct); but `enactedIdsForEpoch` is also called from inside the tracker pre-tick under W36 (`LedgerStateTracker.java:817`), so the deposit-return set and the monitor's own candidate for one boundary use two different treasuries. `RatifyLoop.java:145` still hardcodes `Long.MAX_VALUE` in a public 8-arg `ratify` (test-only). Test changes are constructor-arg only. |
| **L-GB** | `30399b0f1` (+ `91ade5874`) | **FIXED** (UTxO axis) with two residuals | `LedgerHandleTxApplier:266` → `UtxoBlockDiff.ofValidLevels(conwayLevels(decoded))` → the live fold's `applyLevels`; overlays now advance after `conwayLevels`. Residuals: overlays still advance before `state.apply` (L-PARTIAL); the `RewardAccountView.Overlay` is folded *inside* `validate()` (`:883`), before the `conwayLevels` refusal, so the "no partial overlay" contract is still false for that third overlay. L-SLOT is closed (`validate(decoded, slot)`, three `requireValidityInterval` sites); the slot *choice* is unverified (R-GATEBSLOT). |
| **M-BATCH** | `281477e7d` | **CORRECT + COMPLETE** | `MempoolPruneBlockSink:508-509` copies the union before the reset and preserves `null`; ordering audit (per-block clock advance, readiness withdrawal, rollback clearing, no-block early return) is clean. The same discipline is missing at the accumulation site's exception path (M-BATCH2, Low). |
| **Leios mempool from pparams** | `dd4ea74a0` | **CORRECT arithmetic, WRONG premise** | `Math.max(24_090_112, 2·(S_RB+S_EB-tx))`, overflow absorbed by the floor. The pin binds today (2 180 224 < pin) and `maxBytes` is fixed at construction, so a governance raise is not followed until restart; more importantly the parameter itself is read from the genesis **file**, never from enacted pparams (L-GOVPARAM). The test drives only the helper, not `assembleMempool`. |
| **BLS rotation pair** | `d479294ce` | **PARTIAL** | Array load, all-loaded-into-credentials, and seat-matched key selection (`LeiosProducerService:1580-1598`, loud on no match) are correct; secrets are `BigInteger`, never logged, not zeroized. Left `loadFromPoolDir` = first key and its one production caller is the **registration tool** (L-KEYREG1ST); the "all must load" contract is not what the regex does (L-ENVREGEX); and the Gate B PoP rule under W36 resolves the wrong DST by default (L-POPDST) — the rule that fires exactly when others rotate. |

### The other eleven commits

| Commit | Verdict |
|---|---|
| `d2e08f133` vote seed | **CORRECT + COMPLETE — L-VOTE CLOSED.** `publishOwnVotes` → `publishVotes` holds `votePublication` across `append` + `recentVotes`; `notificationSource` takes seed and `logTail` under the same monitor (`LeiosRelayStore:180-193, 451-474, 722-748`); `votePublication` is a leaf, so the 09-18 lock-order concern is not reintroduced. |
| `edd538e36` standing txs pull | **INCOMPLETE — N-TXS PARTIAL.** `pullClosure` bounded to 1.5 s; the preceding `fetchBlockOrNull` in the same branch still waits 10 s (L-BODY10S). |
| `7f26c82f2` gov fold Dijkstra/EB | **CORRECT + COMPLETE — L-GOV FIXED.** `isParsed()` + `ConwayShapedBody.of`; EB governance via a third `EbFoldingBlockSink`; RB + EB in one checkpoint so rollback parity holds; no double fold. Residual: slot-only guard (K-GOVGUARD). Side effect: 3× reuse counters (R-REUSE3X). |
| `8b6d27ed2` posture banner | **INCOMPLETE.** Abort-under-enforce, `ledger :` row and install report are correct and use the same validator object. The phase-2 row still lies on `--peers` and the caveat disappears when the gate is armed (F-P2MULTI). |
| `ef54ebd75` wire indices | **INCOMPLETE (self-declared).** Three files fixed correctly (`readUInt32Exact` for `invalid_transactions`); the every-block `script_ref` type and era discriminants remain (D-REFTYPE); the range half of the same javadoc remains (D-IDXRANGE). |
| `91ade5874` Gate B decide==apply | **CORRECT**; see L-GB row. |
| `20ec2c330` closure refusal reason | **CORRECT** threading; introduced R-REUSE3X. |
| `c434cc588` gauges / `/peers` / PROXY labels | **INTRODUCED O-PEERS.** Server binds loopback by default; no auth; handlers read frozen published state; render throws are contained. PROXY parsing pre-dates the commit. |
| `bd1fa5efc` KeepAlive RTT / registry | **CORRECT** (minor: `RttTracker.forget` has no caller, so the outbound reading map is append-only; `muxPeerLabels()` is test-only API). |
| `423eb33a8` observability plan | **CORRECT**; states the `/peers` posture the next commit did not implement. |
| `22ca59b37` runbook | **DOC DEFECT**: documents the rotation pair previous-first, which L-KEYREG1ST turns into a trap. No secrets committed. |

No existing test assertion was weakened by any of the 17 commits (three files changed: additive golden string, type adaptation, new constructor argument).

---

## Status of previously reported defects

| Id (09-18) | Then | Now |
|---|---|---|
| L-VOTE | High | **FIXED** (`d2e08f133`) |
| L-GOV | High | **FIXED** (`7f26c82f2`); residual K-GOVGUARD |
| L-A1 | High | **OPEN**; re-ranked — the blocker is wiring, not machinery (F-P2MULTI note) |
| L-FEE | High | **PARTIAL** (L-FEE-DJ, L-EXU) |
| L-SDH | High | **OPEN** (`ConwayTx.java:457` still `skipValue`) |
| L-RAT | High | **PARTIAL** (L-ENACT2; timing) |
| L-A3 | High | **OPEN** (`ProducerWiring.java:384-390` unchanged) |
| L-SNAP | High | **OPEN** (not re-derived this pass) |
| L-GB | High | **FIXED** (UTxO axis); residuals L-PARTIAL, reward overlay |
| L-W35 | High | **FIXED** (`ef54ebd75`); range half → D-IDXRANGE |
| L-SLOT | High | **FIXED** (`91ade5874`); slot choice → R-GATEBSLOT |
| N-W3 | High | **OPEN** |
| S-FLUSH | High | **OPEN**; new twin at `SnapshotUtxoLsm.restoreSettled:782-788` |
| P-PEEL | High | **OPEN** |
| A-ERA | High | **OPEN**; era discriminants also narrowed off the wire (D-REFTYPE) |
| L-CKPT | High | **OPEN** (`rewardFeeSnapshot`); S-4 `byte[]`/`ArrayList` half FIXED, `HashMap` pre-size half OPEN (Low — behind the container SHA-256) |
| N-TXS | High | **PARTIAL** (L-BODY10S) |
| M-BATCH | High-if-armed | **FIXED** (`281477e7d`); M-BATCH2 residual |
| L-TERM | Med-High | **OPEN** |
| L-A4r, L-TRACK, N-SDU, P-FLAT, P-EQ, M-GOD2, M-EBTTL, N-HS, S-PRUNE, L-NET, L-GOV2 (missing-action half), ARCH-GOD (`FullNodeMain` 6440), ARCH-DUAL | Medium | **OPEN**, unchanged. P-FLAT sharpened: a 4096-bit RSA-modulus literal zigzags to 4097 bits and is false-rejected by `MAX_NATURAL_BITS`. |
| C-SCRATCH, N-KA, N-PS | Low | **OPEN**, unchanged |

Of the 27 known-open work items: 3 FIXED (L-W35, L-SLOT, L-GOV), 2 PARTIAL (N-TXS, L-GOV2), 22 OPEN; of the six named fixes: 2 CORRECT + COMPLETE (M-BATCH, L-VOTE via d2e08f133), 1 FIXED with residuals (L-GB), 3 PARTIAL (L-FEE, L-RAT, rotation pair), 1 premise-wrong (Leios mempool sizing).

---

## Explicit non-issues (checked and rejected)

- **Fail-open #77** still does not adopt (`MultiPeerFollower.java:4325-4335` → `return false`); quorum clamped ≥ 2.
- **CANNOT_FETCH cannot re-anchor onto a hostile branch**: `REJECTED_TOO_DEEP` → `TrustedPeerReanchorPolicy.onDeepFork`; untrusted ⇒ ban; the M-1(b/c) held guard is intact.
- **The ledger gate runs before publication** (`ChainDbReorgExecutor.java:592-616`).
- **`ChainOrder`** matches `comparePraos`; **leadership math, nonce transition, `lastFoldedSlot` guards, op-cert `m ≤ n ≤ m+1`, body-hash/chaining, k-bound mechanics** are exact (the k *value* is K-KPARAM).
- **W36 partial withdrawals (`a0ac351aa`) and Dijkstra boundary order (`c0feed10c`)** introduce no Conway-side regression (all sites gate `== W36`; W35 is the default on every arming path).
- **BLS subgroup checks** are present wherever an attacker supplies a point; **PoP is verified at seat construction**; **VRF draft-03** is pinned and matches the wire; **Ed25519 accept set** is libsodium's, fail-fast.
- **Quorum arithmetic** is exact `BigInteger` cross-multiplication; distinct-signer-before-weight holds in both certifiers; a pool cannot be counted twice via two seats.
- **TxSubmission2 bounds** (window 10, superset reject, forward-only binding, exact size, 1 MiB pre-decode cap) are correct; the mux **per-SDU** and **per-channel** caps are correct — the gap is the aggregate (N-SINK).
- **Manifest hardening, `UtxoRun`/`RawUtxoStore` bounds, snapshot-base SHA-256, volatile-fragment sidecar, `ChainDb` volatile/immutable boundary, Option-C `durableTip` clamp, resume earlier-of rule, checkpoint container** are sound.
- **Mempool conflicting inputs, chained spends, eviction cascades, incremental revalidation, rollback overlay rebuild** are correct; bean has **no fee-based eviction** (behavioural divergence from cardano-node, which hard-rejects; not a bug).
- **`serialiseData` canonicalisation, ScriptContext V1/V2/V3 field order and ordering rules, cost-model parameter order/count, `SatInt` saturation, budget abort at `>`** — all exact.
- **`SchnorrBip340`** is protocol logic over BC arithmetic (no BC BIP-340 API exists); walked against all eight verify steps; covered by the official vectors. Not hand-rolled crypto in the sense of the house rule, but the one place a future erratum bites silently.
- **Demo-wire (W35) votes key from the public pool id** — upstream's own prototype hack; the live W36 path uses registered keys, so it is not a bean defect, but the W35 code should not be mistaken for a security boundary.
- **The pre-existing `policy-check` RED** (stale gitleaks allow-list line for `NodeConfigTest.java`) is known and not re-reported.

---

## Remediation order (fix-priority, not effort; tests first, on the production seam)

**T0 — this week, seven tests that fail on this HEAD.** (1) header with an unregistered VRF key → REJECT (K-VRFBIND); (2) RB with `leios_certified=true` and `nil` cert → not folded (L-CERT); (3) script-free tx with wire `is_valid=false` → admit rejects (M-ISVALID); (4) TTL-filtered parent, unfiltered child → neither packed (M-FORGEDEP); (5) `unreg_cert` refund `keyDeposit+1` on a credential registered in an earlier block → reject (L-REFUND); (6) unsigned collateral input → `MissingVKeyWitnesses` (L-COLW); (7) 1 body / 3 witness sets → block refused (D-BVEC).

**T1 — consensus binding.** K-VRFBIND (also `VRFKeyUnknown`), K-KPARAM (genesis k), K-FPARAM, C-KESGEN, K-OBSOLETE, C-KESOC — one "genesis-driven constants" change.

**T2 — Leios certificate and votes (magic-164).** L-CERT, L-VOTEID (fail closed on `signerSeat != voterId`), L-VFLOOD (bounded recovery, rejected-vote dedup, per-peer batch cap), L-GOVPARAM (enacted params), L-POPDST (one DST source), L-BODY10S, D-POP, L-FEE-DJ, L-KEYREG1ST + L-ENVREGEX + runbook order.

**T3 — forge correctness.** M-ISVALID (normalise unconditionally), M-FORGEDEP (unfiltered oracle), L-EXU (cap before price), P-CTXERR (fail-closed translation), P-FORCE (frame-time arity), L-PRET (`eMax`), L-RSS, L-PLEDGE.

**T4 — block-path rules the mempool already has.** D-AUX, D-BVEC (unconditional), D-BSIZE, D-HDRARITY, D-IDXRANGE, D-REFTYPE (the every-block sites), D-TXOUT/D-BODYREQ (required keys), L-COLW (decouple from the Byron gate), L-SDH (still open).

**T5 — derived state.** L-PPFREEZE (freeze `poolParams` in `StakeSnapshot`), L-RWPP (`rewardParamsFromArray`), L-RATFRZ (live DRep/committee; unknown ⇒ not expired), L-ENACT2 (all-or-nothing consumer), L-RAT timing, L-GOVPRUNE, K-ETASWALLOW, K-GOVGUARD, F-SINKROLL.

**T6 — network bounds.** N-SINK (allowlist from responders; M-bit direction check; per-bearer aggregate), N-PROMO (gate responders, not framing — coordinate with the relay artifact), N-BFPRE, N-ACCLOG, P-DATACOST (lazy sizes), M-HASTX, N-W3/N-SDU (still open).

**T7 — storage durability.** S-IMM-CRC, S-IMM-DIRSYNC, S-IMM-ENOSPC, S-LSM-TRUNCATE, S-LSM-COMPACT-HEAP, S-IMM-FSYNCERR, S-EBTX-GROW, S-FLUSH/S-PRUNE (still open).

**T8 — honest banners.** F-P2MULTI (phase-2 row and caveat), F-SNAPWARN (snapshot policy row), F-DEFERRED (derivable `DeferredRules`), O-PEERS (separate bind), the `-D` weaker-on-unknown parse habit, and every javadoc in the "docs disagree" table above.

**T9 — soak-then-flip** only after T1–T5: `multipeer.ledgerGate` → ENFORCE under `--enforce-validation`; `leios.eb.enforce` after R-GATEBSLOT is settled empirically; leadership OFF → MONITOR → ENFORCE only once K-VRFBIND is closed (enforcing σ without the key binding buys nothing).

---

## Artifacts

- This report: `lode/reports/2026-09-21-full-codebase-adversarial-review.md`
- Predecessor: `lode/reports/2026-09-18-full-codebase-adversarial-review.md`
- Lead scratch (transient): `/private/tmp/claude-501/-Users-angerman-Projects-iohk-cardano-bean/5a269f82-f076-47d7-b2e0-64e2ec9c5f3e/scratchpad/`

No product code, test, or configuration was edited. Every line number was printed from the working tree at `22ca59b37`.
