# USAGE

Program invocations, flags and runtime paths that agents and operators need. Add a section per
program. This file starts with the Mithril signer; other programs are documented in their own
runbooks under `lode/runbooks/`.

## Mithril full signer (optional entities)

Full runbook: `lode/runbooks/mithril-full-signer.md`. Properties:
`lode/research/multi-network/system-properties.md`.

The signer starts with `--mithril-sign --mithril-aggregator <url> --mithril-party-id <id>
--pool-keys <dir>` (`NodeConfig.java`). The three optional entities are JVM system properties,
read once at start:

```
-Dcardano.bean.mithril.csd.mode=off|shadow|sign     # CardanoStakeDistribution, default off
-Dcardano.bean.mithril.ctx.mode=off|shadow|sign     # CardanoTransactions, default off
-Dcardano.bean.mithril.cdb.mode=off|shadow|sign     # CardanoDatabase, default off (off = legacy path)
-Dcardano.bean.mithril.msd.mode=sign|shadow         # MithrilStakeDistribution, default sign, never off
-Dcardano.bean.mithril.<csd|ctx|cdb>.reenable=true  # one boot: clear that entity's persisted disable
-Dcardano.bean.mithril.csd.guard-blocks=5           # CSD waits this many blocks past the epoch start
-Dcardano.bean.mithril.metrics.timers.enabled=true  # phase timers incl. BEACON_VISIBLE_TO_POST
```

Runtime paths under `<db>/mithril` (`<db>` is `--db-dir`): `ledger/entries.log`,
`policy/state.log`, `held/<Kind>.held`, `ctx-ranges.bin`, `ctx-ranges.ckpt`, `cdb-digests.bin`,
`cdb-digests.bin.crc`. A refused store disables only its entity; copy the two stores again from
the off-box backfill.

Off-box history backfill (never on a producer; about 56 GB download on mainnet):

```
nix develop -c gradle :node-app:installDist -PbeanCutSha=<40-hex commit>
java -Xmx6g -cp 'node-app/build/install/node-app/lib/*' \
  com.zw3rk.bean.node.mithril.history.MithrilHistoryBackfillMain \
  --network mainnet --from-chunk 0 --to-chunk <N> --work-dir <dir> \
  --digests-file <certified digests list JSON>      # or --digests-url <url>
  [--aggregator <url>]   # certifies the list; default: the network's public aggregator
  [--fetch-threads 8]    # default and fast path; 1 = one at a time, a BACKUP for diagnosis
  [--per-range-fsync]    # BACKUP for diagnosis: every 15-block range durable on its own (slow)
  [--fetch-retry-minutes 30]  # retry a network-class fetch failure up to n minutes (0 = off)
```

The tool fetches up to `--fetch-threads` archives ahead of the chunk it is processing and commits
the range store once per chunk. The fast path is the default for both tools (8 fetch threads, one commit per
chunk); the whole of mainnet took about 2 h 21 min with `-Xmx6g` (the live set reached 2.9 GB; `-Xmx3g` is too
low). Add `-Dcardano.bean.mithril.metrics.timers.enabled=true` for a
per-phase timer table at the end and a progress line (marginal chunks/s) every 60 s. Measured
numbers and the memory bound: `lode/runbooks/mithril-full-signer.md` section 3.

History decode scan (off-box; the deploy gate that replays stored history against the build's
decoders; keeps no block data; same trust and flags as the backfill, minus `--per-range-fsync`):

```
java -Xmx6g -XX:-OmitStackTraceInFastThrow --enable-native-access=ALL-UNNAMED \
  -Djava.io.tmpdir=<dir not cleaned> -cp 'node-app/build/install/node-app/lib/*' \
  com.zw3rk.bean.node.mithril.history.MithrilHistoryDecodeScanMain \
  --network mainnet --from-chunk <A> --to-chunk <B> --work-dir <dir> \
  --digests-url <certified digests list URL>        # or --digests-file <file>
  # exit 0 only with zero findings; 1 = findings (<dir>/scan-findings.tsv); 2 = trust/I/O failure
```

Output in `<dir>`: `scan-findings.tsv`, `scan-chunks.tsv`, `scan-summary.json`, `scan.cursor`;
run the same command again to resume. Run it with the same `-Dcardano.bean.strict-wire.enforce`
as the deployed producer (the startup line prints `strictWireEnforce=`). Keep
`-XX:-OmitStackTraceInFastThrow`: without it HotSpot drops the message and frame of a repeated
implicit exception. A finding line names the root cause (class, wrapper message and root message,
first bean frame). The scan runs the consensus header decoders (`HeaderFacts.decodeBlockArm`),
the fold's typed readers (`StakeDelegationCerts.fromTxBody`, `DelegationCerts.fromTxBody`) on
every valid decoded transaction, and the body-hash check, but NOT `HeaderValidator.verify` (VRF,
KES) and not the other fold readers: it is a decode gate, not a fold replay. Any unexpected
crash exits 2, never 1. Both history tools lock `<dir>/work.lock`: one process per directory.
Details: `lode/runbooks/mithril-full-signer.md` section 3.1.

From-genesis phase-2 replay, streaming (`GenesisReplayMain --mithril-stream`; for a host that cannot
hold the ImmutableDB; the mainnet one is ~214 GB). Chunks `0..N` come from the Mithril CDN; every
immutable file (`.chunk`, `.primary`, `.secondary`) is checked against the certified digest list as the
decode scan does, spooled into `--stream-work-dir`, handed to the replay in order, and deleted once
read. The replay gets the same bytes as from an ImmutableDB directory; its validation is unchanged.

```
nix develop -c gradle :node-app:genesisReplay -PgenesisHeap=10g -PgenesisArgs="\
  --mithril-stream --network mainnet --phase2 --byron-genesis <f> --shelley-genesis <f> \
  --alonzo-genesis <f> --conway-genesis <f> [--to-chunk N] [--chunks N] [--window 64] \
  [--fetch-threads 4] [--stream-work-dir <dir>] [--fetch-retry-minutes 30]"
```

`--to-chunk` defaults to the digest list's last chunk; `--chunks N` still caps the replay at chunks
`0..N-1`. Disk: up to `--window` chunks in `--stream-work-dir`, plus one unpacked archive per fetch
thread in `java.io.tmpdir` (set `-Djava.io.tmpdir` via `JAVA_TOOL_OPTIONS` if `/tmp` is small).
Size both for the largest chunk in the span, not the average: Byron chunks are a few MB, recent
mainnet chunks run to ~128 MiB unpacked, so `--window 64` over mainnet Conway means up to ~8 GB of
spool plus ~128 MiB per fetch thread in `java.io.tmpdir`; a 16 GB build host with a small disk should
lower `--window` (32 keeps the spool under ~4 GB) rather than point the work dir at a full disk. A
network failure is retried with a doubling backoff (5 s to 60 s) for `--fetch-retry-minutes`; a chunk
that fails verification ends the run (exit 2, `FAILED verification at chunk N`), never retried. The
run also ends with exit 2 (`FAILED fetch at chunk N`) when a fetch still fails after the retry window
(CDN outage, spool disk full) and when the stream cannot be opened (uncertified digest list, work
directory that is an ImmutableDB); exit 1 stays "the chain did not validate from genesis". Each fetch
thread holds about three copies of a chunk in heap while it verifies it, so `--fetch-threads`
defaults to 4 (raise it only after measuring peak heap on a Conway span). `--stream-work-dir` must be
an empty or spool-only directory: a directory holding `NNNNN.primary`/`.secondary` (an ImmutableDB)
is refused and nothing in it is deleted. The
digest list defaults to the network's public aggregator; `--digests-file`, `--digests-url`,
`--cdn-template`, `--aggregator` override as in the decode scan. Genesis files may be `.gz`.

The backfill refuses a digest list whose Merkle root is not the `cardano_database_merkle_root` of a
chain-verified CardanoDatabase certificate (use a fresh `--digests-url` list). Check the finished
stores against certified roots, read-only, with:

```
java -Xmx2g -cp 'node-app/build/install/node-app/lib/*' \
  com.zw3rk.bean.node.mithril.MithrilStoreVerifyMain \
  --network mainnet --dir <dir with ctx-ranges.bin(+.ckpt) and cdb-digests.bin(+.crc)> \
  [--aggregator <url>] [--ctx-certificate <hash>] [--cdb-certificate <hash>]
  # exit 0 only if both roots match; 1 = MISMATCH / NOT VERIFIED; 2 = usage
```

A CardanoTransactions store always needs `--ctx-certificate`: the aggregator lists only its 20
newest certificates (about 3 h on mainnet), and a store settles at most at the ImmutableDb tip, so
every listed certificate is above it. Use the `certificate_hash` of an older row from a saved
`GET <aggregator>/artifact/cardano-transactions` whose `block_number + 1 <= settledEnd`. See
`lode/runbooks/mithril-full-signer.md` section 5.

`--to-chunk` is inclusive and must reach `chunkNoOfSlot(db.firstSlot())` of the producer. Run the
same command again to resume. Output: `ctx-ranges.bin/.ckpt`, `cdb-digests.bin/.crc`,
`backfill.cursor` (do not copy the cursor to the producer).

Metrics on `/metrics` (`--metrics-bind <addr>` for an off-box scrape): `bean_mithril_shadow_total`,
`bean_mithril_responses_total`, `bean_mithril_entity_enabled`, `bean_mithril_timer_seconds`,
`bean_mithril_entity_events_total`.

## CBOR dataset conformance

Full description: `conformance/cbor-dataset/README.md`. Two targets; only the first uses the network.

```
make cbor-dataset-fetch   # fetch the pinned corpus (conformance/cbor-dataset/pin) into .cache/cbor-dataset, verified
make cbor-dataset-check   # run :ledger-conway:cborDatasetTest :ledger-dijkstra:cborDatasetTest; fails on any change to
                          # conformance/cbor-dataset/acknowledged/; reports in <module>/build/reports/cbor-dataset/<era>.json
```

`CBOR_DATASET_DIR` moves the cache; `-Dcbor.dataset.timeoutMillis=N` sets the per-sample bound
(default 20000); `make cbor-dataset-baseline` rewrites the acknowledged files (triage commits only).

## Node-diversity-conformance reports

Full description: `conformance/ndc/README.md`. Bean's four reports in the format of
pragma-org/node-diversity-conformance, written locally to `build/reports/ndc/`; nothing is published.

```
make ndc-fetch     # NETWORK, the only ndc-* target that is: every pin in conformance/ndc/pins.env into .cache/
make ndc-reports   # offline: cbor-decoding, uplc-conformance, ledger-rules reports, then schema validation
make ndc-turbo     # offline, opt-in, bounded by NDC_TURBO_TIMEOUT: the uplc-turbo measurements
make ndc-preview   # offline: a local site preview with bean included (NDC_PREVIEW_DIR)
```

Opt-in strict textual parse of the UPLC vectors (default unchanged, the canonicalising reading the
vendored `252301cb` corpus pins): `-Dndc.uplc.strictParse=true` makes `NdcUplcRunner` read programs and
goldens with `UplcParser.parse(text, PlutusRules.LEGACY_1_68)`, which refuses a non-canonical `value`
literal as plutus 1.68 does. The `ndcUplcReport` task forwards every `-Dndc.*`, so run Gradle directly
and point the report away from the default one (the `uplc.sh` driver does not pass it on):

```
gradle :plutus-uplc:ndcUplcReport -Dndc.uplc.strictParse=true -Dndc.reportDir=/tmp/ndc-strict
```

The report's `implementation.notes` then says the run was strict. Measured: 1,056 of 1,059 by default,
1,049 of 1,059 strict (the seven `builtin_constant_value_{duplicate_keys,empty_tokens,
max_key_length_1,max_key_length_2,unordered,zero_asset}` and `builtin_semantics_valuecontains_ccy_missing`
become parse errors; the three default failures are the same).

Order after a ledger-ratchet rewrite: write the baseline FIRST (`make ndc-ledger-baseline`), then run
the cbor, uplc and ledger reports. With `NDC_SKIP_GRADLE=1` (reports produced on a build host) the
drivers refuse a report older than any file under `conformance/ndc/`, and the ratchet
(`ledger-rules.ratchet.json`) is one of them, so a report written before the rewrite is "older than its
sources" and must be rerun.

## Catch-up parity gate

`make catch-up-parity` shows that the settled catch-up stage leaves the node in the state the
conventional catch-up leaves it in (plan `lode/plan/2026-10-07-fast-sync-node-default.md`, section 5
and review R4). It is offline: it opens no network connection and fetches nothing.

```
make catch-up-parity NETWORK=mainnet GENESIS=<mainnet-shelley-genesis.json> \
  SNAPSHOT=<dir>/ancillary CHUNKS=<dir>/immutable [WORK=<scratch>] [TAIL=1000] [ROLLBACK=1100] [LIMIT=0]
make catch-up-parity-variants ...   # body fault, KES fault, kill-and-resume (same variables)
make catch-up-parity-settled ...    # settled ledger checkpoint + pulser sidecar (TAIL deeper than k, checks off)
```

Each driver boots the production composition from the snapshot (settled bracket, ledger
checkpointer and pulser sidecar included) and feeds it the real blocks after the snapshot point:
the conventional driver through the follower's checks and the follow sink, the stage driver through
`SettledCatchUpStore` over the core sink up to the handoff block, then the stage's nonce checkpoint.
Both then apply the last `TAIL` blocks with the follow sink, and roll back `ROLLBACK` blocks
(deeper than `TAIL`, so into the stage's span) and re-apply them. Digests (chain, UTxO, stake and
governance, the header validator's Praos nonce tuple, settled ledger checkpoint, pulser sidecar)
are written to
`$WORK/conventional.digest` and `$WORK/stage.digest` and compared. The run times are in the
`time.*` lines of the digests. The whole live UTxO set is scanned once, at the end (minutes of CPU
on mainnet); `--no-utxo-scan` on the Gradle task skips it. The retired residue path is reachable
only as `--driver residue` and is expected to FAIL the comparison.

Only the stage writes a nonce checkpoint at the handoff block; a conventional node writes none. The
comparison fails unless the stage's writer reported success, the file is at the chain tip at H, and
the file's nonce tuple (epoch, eta, evolving, candidate, lab, last-epoch-block nonce, op-cert
counters) equals the tuple of the header validator that checked the headers, which the conventional
digest carries too. `--no-handoff` (the stage stops before the bad block in a fault variant) and
`--no-checks` waive that requirement.

Data: a Mithril ancillary extract (`ledger/<slot>/{state,tables}`) and the immutable chunks that
follow its slot, for example `bean-agent-work/grok/data/mw2/mainnet-e658-i9223` (epoch 658 into 659).

## Sync timers

`-Dcardano.bean.sync.timers=true` (default off; only the value `true` arms it) makes the node log
where the apply side of a sync spends its time: the boot replay of the local chain and the fold of
each block through the composed core sink, on the replay and on the follow (plan
`lode/plan/2026-10-07-fast-sync-node-default.md`, workstream W0). One `[sync-timers]` line per
1,000 applied blocks and one `replay total` line at the end of the boot replay:

```
[sync-timers] replay total blocks 1..10845 slot 199367999 in 687.0 s (15.8 blocks/s), per block wall ms/cpu ms/alloc KB:
  read=0.253/0.138/114.4 decode=0.643/0.988/514.5 apply=62.454/33.908/8444.9 utxo=0.268/0.111/92.9
  governance=54.770/30.014/6243.4 gov.undo=0.021/0.009/0.2 gov.gov-state=0.009/0.003/0.0
  gov.vote-delegation=53.454/29.311/5663.3 gov.rest=1.286/0.691/579.8 gov-enact=0.006/0.003/0.0
  pv-enact=0.154/0.081/95.5 sigma=5.197/2.636/1055.7 mempool=2.026/1.024/957.3 ratify=0.010/0.005/0.0
  apply.other=0.023/0.033/0.1 off.checkpoint-utxo=0.028 off.checkpoint-ledger=54.414 gc-pause=2.709 load=17.3
```

(one line in the log; wrapped here). How to read it:

- Every number is a marginal rate: the difference of two samples divided by the blocks between
  them. A phase prints wall milliseconds, CPU milliseconds of its thread and kilobytes allocated,
  per block. On a loaded host compare the allocated kilobytes: wall and CPU time vary by a factor of
  two between identical runs, the bytes do not.
- `read + decode + apply` is the whole replay loop. `read` is what the replay thread spent outside
  decode and apply. `decode` runs on the decode pool: its wall time is what the replay thread
  waited, its CPU and bytes are summed over the workers.
- The names after `apply` are its parts, the sinks in fan-out order; `apply.other` is the rest
  (the fan-out and the settled bracket). `governance` splits into the undo capture, `gov.gov-state`
  (`GovState.applyAll`), `gov.vote-delegation` (`VoteDelegationState.applyAll`) and `gov.rest`
  (block and certificate decode, the epoch tick, the commit).
- `off.checkpoint-utxo` and `off.checkpoint-ledger` are the two writes of the 60 s checkpoint loop,
  which runs beside the apply thread: wall milliseconds per block applied in the same interval. A
  call is counted when it returns, so a long one shows in the interval in which it ended.
- `gc-pause` is collector pause time of the JVM per block; `load` is the 1-minute load average.
- `x/-/-` means the thread could not report CPU time and allocation (a virtual thread).

The catch-up path has its own phases, on the same line (per block, same three numbers; they appear when
the path ran in the interval):

- Multi-peer follow: `follow.header-intake` (the ChainSync header decode), `follow.header-check` (the
  fragment extend: the peer validator's VRF, KES, opcert and nonce fold), `follow.body-fetch` (the
  BlockFetch of the run, wall time of the fetch task), `follow.body-check` (the fetched-block check:
  body hash, size, strict wire), `follow.gate` (the ledger gate: the synchronous judge, or under
  `monitor` the capture of the parent state; the monitor's own work runs on its worker and is not
  here), `follow.reorg` (the coordinator: store and fold of the chunk) and `follow.store` (the part of
  `follow.reorg` that is not `apply`: the ChainDb add and the switch).
- Settled catch-up stage: `stage.fetch-wait` (what the store thread waited between two batches for
  the fetch engine), `stage.decode` (light header read, typed header decode, chain-link check),
  `stage.body-check`, `stage.header-check`, `stage.confirm` (the majority confirmation of the batch
  boundary), `stage.judge` (the synchronous ledger judge), `stage.store-fold`, `stage.store` (the
  part of it that is not `apply`) and `stage.handoff` (the nonce checkpoint, once per run, so a small
  number per block).
- The fold of a block is `apply` in both. A phase that covers a batch (`follow.body-fetch`,
  `follow.gate`, `follow.reorg`, `stage.confirm`, `stage.judge`, `stage.fetch-wait`) is divided by the
  blocks of the batch, so it is still a per-block rate. A line is printed from inside the fold of its
  last block, so the store of that one block lands in the next interval; over 1,000 blocks that is
  noise.
- The parity drivers (`catchUpParity`) print `settled-span <driver> total` and `tail <driver> total`
  lines with these phases when the flag is set. The harness has no network: there is no
  `follow.body-fetch`, and `follow.header-intake` is the decode alone.

The example is the cold-boot replay of 10,845 mainnet blocks by the build before the
vote-delegation state was held in persistent maps: `gov.vote-delegation` was 84 % of the loop.
Unset, nothing is installed and no clock is read. The timers change no state.

## Leios prototype flag and mempool capacity (FullNodeMain)

`--leios` (or `BEAN_LEIOS=1`; default off) turns on the Dijkstra era and the Leios prototype
together. It is bean's form of the stock node's `ExperimentalHardForksEnabled`. One boot line says
which: `🌿 Leios prototype: ON (--leios) …` or `🌿 Leios prototype: off …`.

- Without it, a switch that only acts with the prototype on stops the boot and names itself and the
  flag: `--leios-wire cip|demo`, `--leios-produce` / `BEAN_LEIOS_PRODUCE`, `--leios-header-mode` /
  `BEAN_LEIOS_HEADER_MODE`, `--leios-header-v2` / `BEAN_LEIOS_HEADER_V2`,
  `--leios-min-offer-lead`, `--protocol-major` 12 or above, and `-Dcardano.bean.leios.prototype`, `.eb.enforce`, `.cert.enforce`,
  `.cert.structural.enforce`, `.vote.validate`. `--leios-wire none` and a Conway `--protocol-major`
  stay accepted.
- Without it the Leios wire is `none`: no `eb-txs` store under the database directory, no
  endorser-block sinks around the folds, no Leios mini-protocols. With it the wire defaults to
  `cip`, as before.
- With it, a public network magic (mainnet 764824073, PreProd 1, Preview 2) stops the boot.
  `BEAN_ALLOW_PUBLIC_NETWORK_LEIOS=1` overrides that for a deliberate dev/test run only.
- The protocol-major ceiling is 11 without the flag and 12 with it, for following and forging: a
  chain that enacts 12 on a node without `--leios` stops the follow with `OBSOLETE NODE`
  (`ObsoleteNode` under enforce), and a forge at 12 is refused (`ERA_NOT_FORGEABLE`). The release
  that carries a real Dijkstra hard fork must default the flag on or retire it.
- The Leios testnet (magic 164) launchers must pass `--leios`.

Mempool capacity, in bytes:

- `--mempool-capacity-bytes <N>` sets it exactly (N ≥ 1). `-Dcardano.bean.mempool.bytes=<N>` is the
  older form and still works; given together, the two must agree. Unlike the stock node's
  `MempoolCapacityBytesOverride`, bean does not round the value up to whole blocks.
- Default without `--leios`: the stock node's, `2 × (maxBlockBodySize − 1024)` from the ledger's
  protocol parameters at boot (the snapshot's, else the shelley genesis's). With `maxBlockBodySize =
  90 112` (mainnet, PreProd, Preview) that is 178 176 bytes. bean fixes it at boot, so a governance
  change of `maxBlockBodySize` takes effect at the next restart; the stock node follows it live.
- Default with `--leios` on a Leios wire: the Leios sizing, `max(24 090 112, 2 × (S_RB + S_EB-tx))`.
- The boot logs the value in force and where it came from (`🌿 mempool capacity …`).

Endorser-block offers on an rc-2026w41 LeiosNotify link (`--leios-wire demo`):

- `-Dcardano.bean.leios.prototype=w42` (also `2026w42` or `rc-2026w42`) asserts that
  `dijkstra-genesis.json` is the 24-key W42 document. `w43`, `2026w43` and `rc-2026w43` are aliases
  for the same assertion: rc-2026w43 is byte- and rule-identical to the W42 line, so there is no
  separate W43 generation. `w43` against a genesis of any other shape refuses boot, like a
  contradicting `w42`; an unknown name still throws. `w36`, `2026w36` and `prototype-2026w36`
  assert the 16-key W36 document. The property does not select a generation: unset, the key count
  decides, and a value that contradicts the file refuses boot. `w35` and `w41` are not generations
  of this build. `-Dcardano.bean.leios.w42.allowIncomplete` is ignored. W42 arms from a 24-key
  genesis without it.
- `--leios-min-offer-lead <slots>` (N ≥ 0; default 3600, the stock node's) is the stock node's
  `LeiosMinOfferLead`. On `--leios-wire demo` bean offers an endorser block to an rc-2026w42 peer
  only while the block's slot is at least this many slots above its own immutable tip. Set the
  network's value: a network whose immutable tip trails the chain by fewer slots than the lead
  never offers anything (the rc-2026w42 proto-devnet uses 30). It is a node setting, not a protocol
  parameter. The 2026-10-18 Musashi nix config does not set `LeiosMinOfferLead`, so a boot that
  does not pass this flag uses 3600.
- On such a link bean also announces an endorser block (its announcing header) before it offers it,
  offers each part at most once, and states the size of the reference list. A peer that offers
  without announcing, offers twice, offers below bean's immutable tip, or claims a size of 0 or
  above 600 000 bytes ends that Leios mini-protocol.
- The 16-key W36 wire ignores the setting. A 24-key boot prints `🌿 leios wire: W42 pop_dst=POP_SUITE
  (rc-2026w42 line (w42, w43) · …)`.

### Vote window, governed EB limits and closure latency (rc-2026w43)

- **Vote window.** Bean casts and judges votes inside upstream's fixed window: it opens at
  `announce + 3 s` and its deadline is `announce + 3 s + 4 s` (3 and 4 slots on the 1 s Leios
  slot; `LeiosVoting.hs` `lHdrWait`/`lVoteWindow`, which ignore the governed keys 40 and 41).
  The deadline slot is inside bean's window; announce+8 is TooLate. On the live parameters
  (key 40 = 1000 ms, key 41 = 4000 ms) the governed and the fixed window are the same. When they
  differ (a governed change of key 40 or 41, for example graduation step F6/F7), bean logs one
  WARNING per epoch and sets the gauge `bean_leios_vote_window_param_differs` to 1 (counter
  `bean_leios_vote_window_param_differs_epochs_total`). It still votes by the fixed window.
- **Key 45 above 600,000 B.** An enacted `maxEndorserBlockReferencesSize` above the wire ceiling
  (graduation steps F4/F5) does not stop the node, unlike the stock node. The EB limits (keys 45
  and 46) stay at the last valid values from that epoch on, the other keys follow, and bean logs an
  ERROR once per epoch (`REJECTED ENACTMENT entering epoch N`) naming the key, the value and the
  ceiling. `bean_leios_param_rejected_enactment_in_force` (gauge) and
  `bean_leios_param_rejected_enactments_total` (counter) say so, and
  `bean_param_schedule_authoritative{schedule="leios"}` is 0 while it holds. It is not a RATIFY
  candidate failure. The same holds on the boot replay, at a live boundary, after a rollback and on
  a TRUST resume. A later enactment at or under the ceiling restores normal following. B1 keeps the
  network's raw value, so `bean_genesis_params_disagreements_total{consumer="leios"}` counts the
  difference; that is intended. The error and `..._rejected_enactments_total` count an update that
  sets key 45 above the ceiling, not a later update that leaves it alone (the gauge stays 1). A
  snapshot or TRUST base above the ceiling takes its last valid limits from the enacted history up
  to its epoch (the sidecar) or from a previous array under the ceiling; with neither the boot is
  refused. The header check (`LeiosEbTooBig`) reads the enacted key 45, as upstream does; a header
  above the kept limit but within the enacted value is accepted and counted in
  `bean_leios_header_over_kept_limit_total` (bean cannot fetch that EB over the wire).
- **Open-EB decline (default off).** `-Dcardano.bean.leios.forge.declinePlainRb=true` makes the
  producer skip a leader slot when the parent RB announced an EB, bean holds its closure, and no
  certificate is ready. Off (the default), bean forges the plain RB, as upstream does
  (`decideLeiosCertify` in `NodeKernel/Forge.hs`). The setting is logged once at boot. A ready
  certificate is embedded in both settings. With the decline on, the live producer skipped 74 of 127
  leader slots on 2026-10-27 05:00-12:55Z and 163 of 174 from 12:55Z under a tx flood (darwin-2
  `led-slot-outcomes-leios.csv`, reason `forge_veto`), so keep it off to forge most leader slots.
- **Closure latency (default off).** `-Dcardano.bean.leios.closureLatency=true` exports histograms
  per voted EB: `bean_leios_closure_complete_millis` (announcement seen to closure held),
  `bean_leios_closure_validation_micros` (the vote-time closure check),
  `bean_leios_vote_deadline_margin_slots` (cast to deadline slot) and
  `bean_leios_closure_txs` / `bean_leios_closure_bytes`. Off, nothing is recorded or registered.

## Pre-built forge body (`-Dcardano.bean.forge.prebuildMs`)

The block body (RB transactions and the EB overflow split) is packed ahead of a known leader slot,
not at its boundary. Under a full 10,000-tx mempool the slot-time pack was p50 243 ms of a ~250 ms
forge (darwin-2 `forge-stage-detail-leios.csv`, 2026-10-28), which pushed our block past the next
slot's leader.

- `-Dcardano.bean.forge.prebuildMs=N` (default 400; `0` turns it off and the forge is as before).
  When the precomputed schedule says the next slot is led, the producer loop starts the same body
  computation on a `forge-prebuild` thread N ms before the boundary, for that slot (validity
  intervals, the epoch-boundary empty body and the EB reference-script cap are judged at it). The
  boundary wake never waits for it.
- At the slot the body is reused only if the slot, the tip hash, the mempool's reconciled point and
  re-index generation, the forge view/sources generation, the ledger/RATIFY epochs, the protocol
  rules and packing limits, the certificate-segment budget, the EB reference-script cap and the EB
  reservation view and the poison bench's generation (any verdict that struck or cleared a
  transaction) are all unchanged. Otherwise (and while a pre-build is still running) the body
  is built fresh. The entry is single-use, so a TIP_MOVED re-forge never reuses the body the first
  attempt took; it can hit only a pre-build that finished afterwards, keyed by the new tip. A
  certifying RB carries no transactions and does not consult it. Transactions admitted after the
  pre-build wait for the next block.
- Off for the epoch-boundary and unknown-epoch empty bodies (their counters and warnings stay at the
  slot). With `-Dcardano.bean.forge.poisonBench=true` the pre-build still runs: benched
  transactions are excluded as of the target slot, and a verdict that lands before the slot is a
  `miss(bench)`.
- Boot line: once per producer start, one INFO line states which forge fast paths are active,
  computed from the same predicates the wiring uses:
  `⚒️  forge fast paths: prebuild=on(400ms, schedule=yes) pendingWait=on(400ms) poisonBench=on phaseTimers=on spinToBoundary=on(25ms)`.
  A path that is off prints `off(<reason>)`: `prebuild=off(prebuildMs=0)` or `off(no mempool)` (`on(400ms, schedule=none)` means the
  trigger has no leadership schedule and will never start a pre-build),
  `pendingWait=off(waitForPendingMs=0)`, `poisonBench=off(monitor only)` or `off(no bench)`;
  `phaseTimers` and `spinToBoundary` print `off`. Read it after every restart: a missing fast
  path is the first suspect for a slow forge.
- The live profile is checked in as `node-app/src/test/resources/producer-profiles/darwin2-leios.properties`
  (a complete mirror of the `-Dcardano.bean.*` flags of bean-ops `ops/darwin-2/leios-supervisor.sh`;
  update both together). The deploy procedure runs
  `make producer-profile-check SUPERVISOR=<path to the leios-supervisor.sh being deployed>`, which
  fails on any missing, extra or different key (paths, peer and seat lists need only be present).
  `ProducerProfileContractTest` applies it and fails if any fast path is not active under it.
- The `forge tick` line gains ` prebuilt=hit` or ` prebuilt=miss(<reason>)` (absent when off), and
  `forge-stage-detail-<net>.csv` gains a column `prebuilt` (`hit`, `miss(<reason>)`, `off`), followed
  by `append_backlog_ms,append_monitor_ms,append_locked_ms,append_commit_ms,append_gc_ms` (the split of
  `append_ms`: backlog valve, wait for the ChainDb monitor, locked append, EB commit, JVM GC time).
  Reasons: `none`, `inflight`, `slot`, `tip`, `reconciled`, `mempool`, `view-epoch`, `sources`,
  `epoch`, `rules`, `limits`, `cert-bytes`, `eb-cap`, `reservation`, `bench`.
- Metrics: `bean_forge_prebuild_hits_total` and `bean_forge_prebuild_misses_total{reason}`. On a hit
  `body_build_ms` should be near 0. An old CSV keeps its old header; start a new file after the
  upgrade.

### Forge benchmark and live SLO check

- `make forge-bench` runs the budgeted forge-body benchmark (`ForgeBodyBench`, the `forgeBench`
  Gradle task, bounded by `FORGE_BENCH_TIMEOUT`, default 1800 s). It builds a 10,000-tx mempool
  (1 in 10 chained, 50 with a reference script, the rest plain) over a real `LsmUtxoStore`, drives
  `ProducerWiring.productionForgeBody` with `ForgePhaseTimers` on, and times (i) a fresh body
  (pre-build off) and (ii) the slot path of a pre-build hit. The report (p50/p90/max per scenario
  and the median phase split) goes to `build/forge-bench/report.txt`. The run FAILS on a
  work-bound violation, a missing walk counter, or a pre-build that is not a hit (see below). The
  millisecond budget is ADVISORY by default (host noise: this machine ranged 40-100 ms fresh p50
  across runs): the report prints `ms budget: over (advisory)` and the run still passes;
  `BEAN_FORGE_BENCH_STRICT_MS=1` makes it fail. A scenario is over budget when its
  p50 exceeds 1.5 x the baseline (`node-app/src/test/resources/forge-bench-baseline.properties`,
  never tighter than baseline + 2 ms) or its absolute cap (fresh 150 ms, hit 50 ms; also advisory). Environment
  overrides: `BEAN_FORGE_BENCH_FACTOR`, `_SLACK_MS`, `_FRESH_CAP_MS`, `_HIT_CAP_MS`, `_N`, `_WARMUP`,
  `_TXS`, `_STRICT_MS`, `_BASELINE` (another properties file). `BEAN_FORGE_BENCH_UPDATE_BASELINE=1 make
  forge-bench` records this host's keys in the baseline (see below). It
  is excluded from `test`/`check`. The test UTxO holds ~10k entries, so lookups are
  cheaper than the live LSM (~7 us each); treat the bench as a regression gate, not a prediction.
- Hard signal and coarse backstop. The bench also asserts deterministic work counts from the
  `forge-phases` counters on every measured fresh build: RB-walk `rbLookups` <= txs + reference
  inputs (10,050 for the default fixture) and EB-walk `ebLookups` <= the chained txs (1,000). These
  do not depend on the host or the UTxO store, so a repeated resolve (the sizeOf+add double walk)
  fails them even though the test UTxO is too small for it to move the milliseconds. The ms budget
  is the coarse backstop only. The work bounds are also checked in baseline-update mode.
- Baselines are per host: `fresh.p50.ms.<host>` / `hit.p50.ms.<host>` (short hostname, override
  `BEAN_FORGE_BENCH_HOST`); a host without its own keys falls back to the default
  `fresh.p50.ms`/`hit.p50.ms` (the committing machine's) and the report says so. On another host
  class run `BEAN_FORGE_BENCH_UPDATE_BASELINE=1 BEAN_FORGE_BENCH_BASELINE=$HOME/forge-bench.properties
  make forge-bench`, then keep using that `BEAN_FORGE_BENCH_BASELINE` file; only commit the
  resource file from the reference host.
- `make forge-slo CSV=forge-stage-detail-<net>.csv [LOG=node.log] [SINCE=<ISO time>]` checks a live
  window: slot-to-sent p90 <= 150 ms (the log's `wake + work` total per block when `LOG` is given,
  else the sum of the CSV stage columns), pre-build miss rate <= 20% (rows with `prebuilt` not
  `off`), no `append_monitor_ms` > 100, no `prebuilt=off`. Exit 0 pass, 1 SLO violated (wins over missing data), 2 nothing could be judged.
  Thresholds: pass flags through `FORGE_SLO_FLAGS='--p90-max 200 --miss-rate-max 0.3 --p50-max 80
  --monitor-max 2 --no-expect-prebuild'`; see `python3 scripts/forge-slo.py --help`. Older CSVs
  with fewer columns are accepted (the affected check prints `n/a`). Tests: `make forge-slo-test`.
  Run it before and after a deploy against the producer's `forge-stage-detail-<net>.csv` with
  `SINCE` set to the restart time.

## Wait for a known pending block (`-Dcardano.bean.forge.waitForPendingMs`)

With the body pre-built, our block leaves about 10 ms after the slot starts, while other pools'
blocks reach our tip about 1 s after theirs. A block of slot S-1 is often known (a validated
candidate) but not yet adopted when our slot S starts. A sibling published then is a VRF race we
lose half the time.

- `-Dcardano.bean.forge.waitForPendingMs=N` (default 400; `0` turns it off). At a slot a local pool
  leads, if the best validated candidate chain is strictly higher than the ChainDb tip and its tip
  slot is before the led slot, the forge waits (on the ChainDb tip-change signal, no polling) until
  the tip reaches that height. The wait is bounded by N ms and by the time left in the slot minus
  150 ms for one build. It then forges on whatever the tip is: the new tip if the block arrived,
  otherwise the current one. The pre-built body is keyed by tip, so a moved tip builds fresh.
- On, the legacy gate no longer skips a leader slot because a validated peer chain is higher
  (`TIP_TOO_STALE`, "provably behind the network by height"): it waits, then forges. Off, that skip
  is as before. The caught-up gate, the equal-height VRF fork gate (`ON_WORSE_FORK`) and the
  private-fork guard are unchanged.
- Log: `slot S: waiting up to N ms for pending block B (tip T)`, then `pending block B adopted
  after N ms` or `pending block B timed out after N ms, forging on tip T`.
- Metrics: `bean_forge_pending_wait_total{outcome=adopted|timeout|none}` (none = a led slot with
  nothing pending) and `bean_forge_pending_wait_ms_total`.

## Forge phase timers (`-Dcardano.bean.forge.phaseTimers=true`)

Default-off measure-first instrumentation of the forge body build and the EB reservation. Off, no
clock or GC counter is read. On, each body build logs one line through the async forge telemetry
sink and each EB reservation logs one line through its own daemon sink (both also run for a
pre-build, which carries the pre-built slot):

- `forge-phases slot=S snapshot reservedFilter poisonFilter validAtSlot descendants forgeState
  rejudge refScriptBudget packPre pack retainForgeable repack packTail ebShare ebRefScriptCap gc
  total` (ms; `descendants` sums every withholding pass; governance withholding runs inside
  `retainForgeable`; `rejudge` is 0.0 unless the epoch re-judge ran; `repack` is 0.0 unless the
  re-check dropped something).
- `forge-eb-phases slot=S ebPrep lockWait releaseExpired ebLoop ebStandalone ebClosure ebRefHash
  ebForge ebCopyId ebReserve ebDemoBlock ebHash ebAnnouncedSize ebTail gc total`. `lockWait` is the
  time to enter the notifier monitor; `ebLoop` is the candidate loop (reservation `contains`,
  descendant and ex-unit checks); `ebStandalone`, `ebClosure` and `ebRefHash` sum the second loop;
  `ebForge` is `EbForge.forge` (prefix, announce encode and hash). `gc` is the JVM
  collection time that elapsed during the run.

Fields partition the run (each is the time since the previous mark); `total` also counts the
untimed remainder.

## From-genesis mempool parameters (network by default)

On a from-genesis boot of a chain born in the Dijkstra era (the boot that builds B1 below), the
mempool runs on the network's protocol parameters: the 54 parameters the four genesis files give,
with every enacted `ParameterChange` folded in per entering epoch (B1's enacted view: every enacted
key, as the ledger holds them). The forge packs its body against the same set (maxBlockBodySize),
but see the ranking-block execution budget below. An enactment reaches the mempool while the first
block of its epoch is folded (upstream's mempool ticks its tip to the successor slot, so it sees the
new epoch at the same tip) and rebuilds the held set: a held tx the new values make invalid is
dropped. A boundary that changes no mempool parameter does not touch the mempool.

- Log: `🌿 PPARAMS-SOURCE from-genesis mempool: source=network (...) epoch=<e> hash=<blake2b-256 of
  the enacted parameter array> rebuild held=<n>-><m> took=<ms> ms; minFee ... maxTxExUnits ...
  coinsPerUTxOByte ...` at boot (epoch 0, before the re-fold), and again at each change (the
  re-fold replays the historical ones). The rebuild runs on the fold thread under the RATIFY
  monitor's lock; a leader slot during it forges an empty body.
- The window before the first block of an enacting epoch: from the epoch's wall-clock start until
  its first block is folded the mempool still judges under the previous epoch's values (as upstream:
  its tip is still in the old epoch). A tx valid only under the new values is refused there and is
  admitted when resubmitted after the first block; one the new values make invalid is dropped by the
  rebuild at the first block; bean's own forge in the window signs an empty body (ledger behind the
  forge epoch).
- A parameter set that does not decode is logged at ERROR (`❌ PPARAMS-SOURCE ... do not decode`) and
  the mempool keeps the previous set; a change the mempool cannot take (not under full validation)
  is logged and retried at the next boundary.
- Metrics: `bean_fromgenesis_pparams_changes_total`, `bean_fromgenesis_pparams_epoch`,
  `bean_fromgenesis_pparams_decode_failures_total` (must be 0),
  `bean_fromgenesis_pparams_not_applied_total`, `bean_fromgenesis_pparams_last_rebuild_nanos`,
  `bean_fromgenesis_pparams_rebuild_nanos_total`.
- Ranking-block execution budget (H1, count first, then flip): a from-genesis producer has no block
  validator, so a phase-2 verdict that differed from Haskell's would sign an invalid ranking block.
  Until that is counted, script-bearing txs stay OUT of its ranking blocks (execution budget 0; they
  go to the EB overflow, which the network's voters judge before certifying), while the mempool
  judges them under the network's parameters. `-Dcardano.bean.fromgenesis.rbPlutus=true` allows
  them (the network's maxBlockExUnits). Boot line (producer): `⚒️ from-genesis RB packing:
  script-bearing txs kept OUT of ranking blocks ...`.
- The phase-2 differential that gates that flip, on the B4 shadow: every script-bearing admission
  verdict (admitted, `phase-2 script validation failed`, `phase-2 evaluation error`) is compared with
  what the network then carries: a tx in an adopted ranking block (its `invalid_transactions` marks
  a script failure) or in a certified EB closure (valid: every W42 voter applies the closure with
  `applyTx ... Intervene`, scripts run, before it votes; ouroboros-consensus `2416493b`
  `LeiosVoting.hs` `validateEbClosure`). The network's producers and voters (Haskell) are the
  oracle. The bad case, bean admitting what the network refuses, mostly does NOT come back as a
  carried-invalid tx: a Dijkstra mempool tx cannot declare `is_valid = false` (cardano-ledger
  `9df9f98c` `decodeDijkstraTopTx`) and a Haskell mempool refuses a failing script, so the tx is
  simply never carried. That is `admitted_never_carried`: a script tx bean admitted that left its
  mempool (expiry, eviction, capacity, a double spend) with no adopted block carrying it. Leaving is
  provisional (a Haskell node that still holds the tx may carry it later, as a rollback drop showed):
  the txid is parked (`bean_phase2_differential_pending_departed` gauge, bounded at 16384, oldest
  finalised first, `_pending_capped_total`) and counted only when no adopted block carried it within
  `-Dcardano.bean.phase2.differential.neverCarriedHorizonSlots` slots (default 4200); carried inside
  the horizon it counts `agree` instead, each txid once. The first
  20 are logged (`[phase2-differential] ADMITTED_NEVER_CARRIED tx=...`) for triage. Metrics
  `bean_phase2_differential_total{outcome="agree|dangerous|safe_direction|admitted_never_carried"}`,
  `bean_phase2_differential_unseen_total`, `_recarried_total` (carried again after a rollback, not
  counted twice), `_book_evicted_total`, `bean_phase2_differential_judged_total{verdict}`; one
  `PHASE2-DIFFERENTIAL epoch=<e> ...` line per epoch. Fed by the multi-peer prune sink (with EB
  closures) and the single-peer follow (ranking blocks).
- Optional direct oracle, OFF by default: `-Dcardano.bean.phase2.oracle.socket=<unix socket>` with
  `-Dcardano.bean.phase2.oracle.magic=<magic>` submits every script-bearing tx the mempool judged to
  that Haskell node over LocalTxSubmission (a real submission: an accepted tx enters its mempool) and
  crosses its verdict with bean's: `bean_phase2_oracle_total{cross="agree_valid|agree_invalid|
  bean_admits_node_refuses|bean_refuses_node_admits|node_lacks_inputs"}`, `_dropped_total`, `_failures_total`,
  `_timeouts_total` (no reply within `-Dcardano.bean.phase2.oracle.timeoutMs`, default 10000; the
  connection is closed and reopened), `_connect_failures_total`, `_backoff_skipped_total` (1 s..60 s
  backoff after either; failure logs rate limited to one per 60 s); the
  first 20 disagreements are logged with the node's reason (hex CBOR; an already-held or spent-input
  tx is refused too, so triage the reason). `node_lacks_inputs` is a refusal that says only that the
  node lacks the tx's inputs (its parent was not carried there yet under congestion): the era-7
  reason is `AllInputsAreSpent` (`818207818103`), or a `BadInputsUTxO` whose other failures are all
  consequences of the missing input (value-not-conserved, insufficient collateral, incorrect total
  collateral, scripts-not-paid); anything else, or any decode doubt, stays a disagreement. Such a tx
  is re-submitted once after `-Dcardano.bean.phase2.oracle.retryDelayMs` (default 20 min, 0 = off;
  256 queued at most; `_retries_scheduled_total`, `_retries_dropped_total`,
  `_retries_still_lacking_total`) and the retry's verdict is counted as its own cross. The
  differential counts each txid `admitted_never_carried` at most once. For magic 164 the darwin-5 reference node is the
  candidate (reach its socket by an operator tunnel; nothing here wires a host).
- Flip criterion for `rbPlutus`: over at least 3 consecutive epoch boundaries, a large `agree` from
  network blocks and certified closures, `dangerous` = 0 and `safe_direction` = 0, AND
  `admitted_never_carried` near 0 with every sampled entry triaged to a non-script cause (and, when
  the oracle runs, `bean_admits_node_refuses` triaged to already-held / spent inputs only). Not
  `dangerous = 0` alone: that count cannot see the bad case. Then the owner flips. A ranking block
  bean forged itself is not evidence: keep the flag off while counting.
- `-Dcardano.bean.fromgenesis.pparams=genesis-scalars` is the explicit override back to the old
  frozen posture (the shelley-genesis scalars plus the reference-script caps). Then, and on any
  from-genesis boot whose network parameters cannot be built, the boot logs `⚠️ PPARAMS-SOURCE
  from-genesis mempool: source=genesis-scalars (frozen ...) because <reason>`.

## From-genesis parameter shadow (B1)

A from-genesis boot of a chain born in the Dijkstra era (shelley-genesis protocol major 12, a 24-key
`dijkstra-genesis.json`) builds the 54 initial parameters from `shelley-genesis.json`,
`alonzo-genesis.json`, `conway-genesis.json` and `dijkstra-genesis.json` (all beside the shelley
genesis; `alonzo-genesis.json` is read only for this) and compares them with what the mempool, the
RATIFY monitor, N2C, the Leios schedule and the reference-script cap schedule use. The shadow only
logs and counts; the mempool runs on the same state (section above), and is compared with its
enacted view.

- `-Dcardano.bean.genesisparams.shadow=false` switches it off (default on).
- It assumes every hard fork happens at epoch 0: bean does not read `Test*HardForkAtEpoch`. Any other
  chain logs `GENESIS-PARAMS not built: <reason>`.
- Log: `GENESIS-PARAMS: built=1 width=54 ... disagreements at genesis ratify=4+23absent mempool=0
  ...` at boot (`mempool=14` under the `genesis-scalars` override); `[genesis-params] DISAGREE consumer=<c> key=<k> (<name>) epoch=<e>: b1=<v>
  consumer=<v>` when a (consumer, key) first differs or its two values change (a repeat of the same two values is not logged again: during the boot re-fold it is folded into one
  `re-fold:` summary line per consumer and key when the re-fold ends; a difference that goes away is
  logged once as `now agrees`); `[genesis-params] key <k> (<name>) enacted
  entering epoch <e> but deferred` when an enacted change touches a key that stays at its genesis value
  (keys 0 to 33 and 36 to 39; followed: 34, 35, 40 to 48 and the protocol version).
- Metrics: `bean_genesis_params_built`, `bean_genesis_params_width`,
  `bean_genesis_params_compared{consumer}` (1 when that consumer was compared with B1, 0 when it was
  skipped for want of a source, for example no from-genesis mempool or no RATIFY seed; a skipped
  consumer has no `disagreeing_keys` sample and shows as `<consumer>=skipped(<reason>)` in the
  `GENESIS-PARAMS:` line, so it never reads as zero disagreements),
  `bean_genesis_params_disagreements_total{consumer}`, `bean_genesis_params_disagreeing_keys{consumer}`,
  `bean_genesis_params_stale_keys_total`, `bean_genesis_params_stale_keys`,
  `bean_genesis_params_fold_failed_total`, `bean_genesis_params_shadow_nanos_total`.

## Mempool parameter shadow (B4, count only)

The shadow counts what the from-genesis mempool ADMITS that it would reject if it ran on B1's
parameters. Since the mempool runs on B1 by default (OWNER 2026-11-02, section above) its
would-reject counts should stay 0; they measure something only under the `genesis-scalars`
override, where the mempool admits under the shelley-genesis scalars, which leave 14 parameters at 0
or empty (min-UTxO, prices, the reference-script fee, ExUnits caps, collateral, value size,
governance deposits, cost models). Admission does not change: the mempool offers each first-time
admission verdict to a bounded queue, and a daemon thread (`mempool-param-shadow`) judges it.
Nothing reads the result.

- `-Dcardano.bean.mempool.paramshadow=false` switches it off (default on). Boot line:
  `MEMPOOL-PARAM-SHADOW armed: view=enacted evaluator=probe queue=4096 sample=1 phase2=inclusion-differential
  origin-split=on`, or `MEMPOOL-PARAM-SHADOW not armed: <reason>` (switched off, a boot that did not
  arm the mempool from genesis, no B1).
- `-Dcardano.bean.mempool.paramshadow.sample=N` judges one tx in N (default 1). A sampled run cannot
  gate the flip.
- It is armed after the boot re-fold, so B1 already holds every update the chain enacted. It judges
  under B1's ENACTED parameters of the epoch of the slot the mempool judged at.
- Rules (metric label `rule`): `min_utxo`, `value_size`, `min_fee_script`, `min_fee_refscript`,
  `ex_units_tx`, `collateral_percent`, `collateral_inputs`, `script_integrity`,
  `gov_proposal_deposit`, `drep_deposit`, `deposit_conservation`; controls that must stay 0:
  `min_fee_size`, `max_tx_size`, `ref_script_cap`. Plutus phase 2 is NOT judged by these rules (B5; G and B1 are the same set now, so it would compare a verdict with itself): it is counted against the network instead (the phase-2 differential above). A tx the
  Dijkstra seam judges (hierarchy, guard, PlutusV4) or one refused before its reference scripts were measured, is skipped (`skipped{reason="unmeasured"}`). An admitted tx with a rule failing under both the mempool's parameters and B1 is a probe artefact (the probe has no cert state): `probe_disagrees_total{rule}`, not a would-reject.
- Log: the first 5 examples per rule and origin, `[mempool-param-shadow] WOULD-REJECT rule=<r> tx=<id>
  epoch=<e> origin=<local|relayed> real=ADMITTED g=pass b1=<reason>` (and `WOULD-ADMIT`), and one
  `MEMPOOL-PARAM-SHADOW epoch=<e> judged=... would_reject_txs=... dropped=... clean_epochs=...` line
  per epoch.
- Metrics (`bean_mempool_param_shadow_`): `enabled`, `judged_total{origin}`,
  `would_reject_total{rule,origin}`, `would_reject_txs_total{origin}`, `would_admit_total{rule,origin}`,
  `dropped_total`, `skipped_total{reason}`, `errors_total`, `enqueue_nanos_total` (admission thread),
  `eval_nanos_total` (worker), `queue_depth`, `clean_epochs`, `last_would_reject_epoch`,
  `view_differs_epochs_total`. Counters are cumulative: read marginal rates between scrapes. Read
  `origin="relayed"` first: a relayed tx already passed a stock node's mempool, so a would-reject there
  is a B1 error.
- Flip signal: `clean_epochs >= 3` with `sample=1`, `dropped_total` unchanged, every
  `would_reject_*` and `would_admit_*` at 0, and traffic in those epochs (`judged_total` rising).
- Cost, measured locally (laptop, load 12 to 30, so noisy; see
  `bean-agent-work/claude/leios-w42/B4-local-AB-2026-10-26.txt` and the design note): the admission thread
  spends about 0.2 us per tx in the shadow (admit itself about 145 us); the worker about 0.7 us (no-op)
  and 1.2 us (full rules) per tx. The default-on decision rests on that local A/B only.
- **Pending: the flood measurement.** The same A/B at the flood rate (~180 tx/s aggregate,
  `bean-wallet flood --roll-forward --chains 1`) on the Leios node has NOT been run. It needs a
  reload of darwin-2 with a bundle that contains this change, which the owner has deferred. Until it
  is run, the claim "does not slow admission at the flood rate" rests on the local numbers; read
  `bean_mempool_param_shadow_enqueue_nanos_total`, `..._dropped_total` and `..._queue_depth` from the
  first scrapes after that reload.
- Local A/B: `B4_BENCH=1 nix develop -c gradle :node-app:test --tests '*B4AdmissionBenchTest*'`
  (about 8 minutes, prints and writes the table to `B4_BENCH_OUT`); it self-skips without `B4_BENCH`.

## Snapshot trust: pinned Mithril roots (FullNodeMain `--snapshot`)

Every boot with `--snapshot <dir>/ledger/<slot>` verifies the Mithril files beside the snapshot before
it loads it: the ancillary manifest (`ancillary_manifest.json`, signed by `ancillary.vkey` or the file
`--mithril-ancillary-vkey` names) over `state` and `tables`, the certificate chain
(`certificate-chain.json`) back to its genesis certificate (`genesis.vkey`), the chain's beacon against
the manifest, and the digests (`cardano-database-digests.json`) against the signed Merkle root.

On mainnet, preprod and preview under the enforce posture (the default), both keys are pinned: they
must equal Bean's bundled keys (`node-app/src/main/resources/mithril/vkeys/<net>/`), and producers and
followers alike refuse a layout that lacks any of those files. The refusal names the missing files.
Followers there also refuse `--insecure-snapshot` unless `BEAN_ALLOW_INSECURE_PUBLIC_PRODUCER_SNAPSHOT=1`.
Fetch a complete layout with Bean's downloader, then boot with `--snapshot <dir>/ledger/<slot>`:

```
nix develop -c gradle :node-app:downloadSnapshot -PsnapshotArgs="--network <mainnet|preprod|preview> --db <dir>"
```

The posture banner's `snapshot :` row names the policy, whether the snapshot was verified, and whether
the roots were pinned.

**When Mithril changes its genesis or ancillary key**, every new snapshot is refused with `Mithril
genesis.vkey does not equal Bean's bundled <net> trust root` (or `ancillary.vkey`) until a Bean release
ships the new key. Until then, boot with the pin off:

- `-Dcardano.bean.snapshot-roots.enforce=false` is the kill-switch (any other value keeps the pin on).
  The chain and manifest are then checked against the `genesis.vkey` and `ancillary.vkey` in the
  snapshot directory, so put Mithril's new keys there yourself, from
  `mithril-infra/configuration/<release-mainnet|release-preprod|pre-release-preview>/` in the Mithril
  repository, checked against Mithril's announcement. The downloader writes Bean's bundled keys, and
  after an ancillary key change it stops at its own manifest check, after it has written every other
  file. With the pin off a public follower is WARN_ONLY again (a missing file is a log line); a
  producer stays STRICT. Remove the property once Bean ships the new key.
- `BEAN_ENFORCE_VALIDATION=0` (`--monitor`) also turns the pin off, but it turns off follow-path
  validation too; do not use it for this.
