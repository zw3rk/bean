# USAGE

Program invocations, flags and runtime paths that agents and operators need. Add a section per
program. This file starts with the Mithril signer; other programs are documented in their own
runbooks under `lode/runbooks/`.

## Mithril full signer (optional entities)

Full runbook: `lode/runbooks/mithril-full-signer.md`. Properties:
`lode/research/multi-network/system-properties.md`.

The signer starts with `--mithril-sign --mithril-aggregator <url> --mithril-party-id <id>
--pool-keys <dir>` (`NodeConfig.java`), plus `--mithril-mode <sigma-only|full|additive>`
(default `full` on archival `[0, N]` nodes, `sigma-only` on snapshot-booted/pruned ones):

- `sigma-only`: `MithrilStakeDistribution` + `CardanoStakeDistribution` from live σ only.
- `full`: all four entity types, validated from genesis.
- `additive` (explicit opt-in for pruned nodes): `CardanoTransactions` and `CardanoDatabase`
  v2 chain off a certified Merkle frontier at the snapshot height instead of from-genesis history.
  Both entities fail closed when their frontier is missing (`CardanoTransactions` /
  `CardanoDatabase` report `UNAVAILABLE`); `sigma-only` entities keep signing.

The active mode and every entity's resolved posture are logged once at signer boot. An explicit
per-entity flag below still wins for that entity; the mode only sets the defaults. The three
optional entities are JVM system properties, read once at start:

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
`cdb-digests.bin.crc`, and — on an additive node with bootstrapped frontiers —
`ctx-frontier.bin`, `ctx-frontier.ckpt` (the `CardanoTransactions` frontier from certified
block-range roots at `B0`, instead of `ctx-ranges.*`) and `cdb-frontier.bin`, `cdb-frontier.ckpt`
(the `CardanoDatabase` v2 frontier: certified MMR peaks at chunk `K` plus one record per sealed
chunk `K+1 .. N`, instead of `cdb-digests.bin*`). A refused store disables only its entity;
copy the two stores again from the off-box backfill (or re-bootstrap the frontier from the
certified digest list at the base beacon and let the node re-append sealed chunks).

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
run the same command again to resume (a cursor from before the ZD203/ZD204 cursor checks is
refused, exit 2: use a fresh `--work-dir`). Run it with the same `-Dcardano.bean.strict-wire.enforce`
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
`0..N-1`. The Byron transaction rules (HC12: size, minimum fee, attributes, network magic) judge each
transaction under the parameters adopted at its block: the run follows the Byron update system
(proposals, votes, endorsements, the epoch-boundary adoption) from the Byron genesis's
`blockVersionData`, and the report line lists every adoption. The network-magic check uses the known network's
`RequiresNetworkMagic` (mainnet `RequiresNoMagic`, preprod/preview `RequiresMagic`; the from-genesis
and turbo sync tools use the same); `--requires-network-magic RequiresNoMagic|RequiresMagic`
overrides it, and for another network without it the check refuses only what both settings refuse. The run prints `byron rules (HC12): judged=… abstained=… refused=…`; a refusal
fails the run. Disk: up to `--window` chunks in `--stream-work-dir`, plus one unpacked archive per fetch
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
same command again to resume (a cursor from before the ZD203/ZD204 checks is refused, exit 2:
use a fresh `--work-dir`). Output: `ctx-ranges.bin/.ckpt`, `cdb-digests.bin/.crc`,
`backfill.cursor` (do not copy the cursor to the producer).

Additive frontier bootstrap, one-shot (off-box; seeds the `< 5 MB` state a pruned
`--mithril-mode additive` node signs `CardanoDatabase` v2 and `CardanoTransactions` off instead
of the 56 GB backfill above). Every seeded root is proven against the aggregator's
chain-verified certificate before anything is written; any mismatch, gap, or uncovered block
fails closed and writes nothing (exit 1; 2 = usage):

```
java -Xmx2g -cp 'node-app/build/install/node-app/lib/*' \
  com.zw3rk.bean.node.mithril.MithrilFrontierBootstrapMain \
  --network preprod --db-dir <node's mithril dir> \
  [--aggregator <url>] \
  [--cdb-certificate <hash> [--cdb-digests-file <f> | --cdb-digests-url <url>]] \
  [--ctx-certificate <hash> --ctx-store <dir with ctx-ranges.bin(+.ckpt)>]
  # at least one of --cdb-certificate / --ctx-certificate is required
```

`--cdb-certificate` needs the certified digest list at that certificate (default: the
aggregator's `/artifact/cardano-database/digests`): the list's MMR root must equal the
certificate's signed `cardano_database_merkle_root` at the list's last chunk, bound to the
certificate's beacon. `--ctx-certificate` needs a backfill-verified `ctx-ranges.bin` prefix
covering the certificate's signed block: the prefix's root at that block must equal the
certificate's signed `cardano_transactions_merkle_root`; the frontier starts at the prefix tip.
An existing frontier is never overwritten. The node opens the written files with
`MithrilEntityWiring` in `additive` mode (`CardanoDatabaseFrontier` / `CardanoTransactionsFrontier`).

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

## Fresh Mithril boot regression

`make mithril-boot-regression SNAPSHOT=<snapshots/preview/ledger/<slot>> GENESIS=<shelley-genesis.json>`
boots a node from a fresh snapshot with the relay flags (`--peers <bootstrap> --ledger-peers 20`)
against the live network and requires it to adopt blocks and log a `📶 sync:` line within 300 s of
wall-clock, with no hash-only-anchor refusal and no branch held by the ledger gate. It dials the
public network, so it is never part of `check`. Bounded by `MITHRIL_BOOT_TIMEOUT` (1800 s); the node
log is `build/mithril-boot-regression/node.log`. Run it inside `nix develop` so the libsodium path
is forwarded.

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
  `.cert.structural.enforce` (default ON under `--leios` since F5: upstream `blockMatchesHeader`;
  `=false` is the opt-out), `.vote.validate`. `--leios-wire none` and a Conway `--protocol-major`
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
- Default (w45a): upstream's dynamic sizing, recomputed live like the stock node's. Without
  `--leios`: `2 × (maxBlockBodySize − 1024)` from the ledger's protocol parameters (boot: the
  snapshot's, else the shelley genesis's; then every enacted parameter change). With `--leios` on a
  Leios wire: `2 × ((S_RB − 1024) + S_EB-tx)` from the governed Leios parameters, the EB part only
  while the keyed committee seats reach the quorum threshold; otherwise the Praos sizing
  (`Mempool/Capacity.hs:54-93`, `Shelley/Ledger/Mempool.hs:888-899, 1010-1012`). A producer
  re-evaluates at each committee refresh. Bytes only: the ex-units and ref-script dimensions are
  not mirrored. Held transactions above a lowered budget stay; new
  admissions are refused until the pool drains within it.
- Either explicit form is an override: the value is fixed, never recomputed, and the boot logs
  `mempool capacity OVERRIDE` / `byte budget OVERRIDE`. `mempool.txcount` and `mempool.ingest.cap`
  are independent explicit knobs and are unchanged.
- The boot logs the value in force and where it came from (`🌿 mempool capacity …`).

Endorser-block offers on an rc-2026w41 LeiosNotify link (`--leios-wire demo`):

- `-Dcardano.bean.leios.prototype=w42` (also `2026w42` or `rc-2026w42`) asserts that
  `dijkstra-genesis.json` is the 24-key W42 document. `w43`, `2026w43`, `rc-2026w43`, `w44`,
  `2026w44`, `rc-2026w44`, `w45`, `2026w45` and `rc-2026w45` are aliases for the same assertion:
  rc-2026w43 is byte- and rule-identical to the W42 line, and rc-2026w44 and rc-2026w45 change no
  genesis, wire or ledger rule (no respin), so there is no separate W43, W44 or W45 generation. What rc-2026w44 changed in behaviour, the
  governed vote window, bean follows from the protocol parameters (below), not from this name. `w43`,
  `w44` or `w45` against a genesis of any other shape refuses boot, like a contradicting `w42`; an
  unknown name still throws. `w36`, `2026w36` and `prototype-2026w36`
  assert the 16-key W36 document. The property does not select a generation: unset, the key count
  decides, and a value that contradicts the file refuses boot. `w35` and `w41` are not generations
  of this build. `-Dcardano.bean.leios.w42.allowIncomplete` is ignored. W42 arms from a 24-key
  genesis without it.
- `--leios-min-offer-lead <slots>` (N ≥ 0; default 3600, the stock node's) is the stock node's
  `LeiosMinOfferLead`. On `--leios-wire demo` bean offers an endorser block to an rc-2026w42 peer
  only while the block's slot is at least this many slots above its own immutable tip. Set the
  network's value: a network whose immutable tip trails the chain by fewer slots than the lead
  never offers anything (the rc-2026w42 proto-devnet uses 30). It is a node setting, not a protocol
  parameter. The published Musashi config sets `LeiosMinOfferLead` 1200 (ouroboros-leios
  `07e857b1` `testnet/config/config.json`); the 2026-10-18 nix config did not. A boot that does
  not pass this flag uses 3600, which a magic-164 immutable tip 2116 to 3345 slots behind never
  reaches. Pass `--leios-min-offer-lead 1200` there.
- On such a link bean also announces an endorser block (its announcing header) before it offers it,
  offers each part at most once, and states the size of the reference list. A peer that offers
  without announcing, offers twice, offers below bean's immutable tip, or claims a size of 0 or
  above 600 000 bytes ends that Leios mini-protocol.
- The 16-key W36 wire ignores the setting. A 24-key boot prints `🌿 leios wire: W42 pop_dst=POP_SUITE
  (rc-2026w42 line (w42, w43, w44, w45) · …)`.

### Vote window, governed EB limits and closure latency (rc-2026w44)

- **Vote window.** Bean casts by the window the protocol parameters set, as upstream does from
  rc-2026w44 (`LeiosVoteTiming` in `LeiosDemoTypes.hs`, `LeiosVoting.hs`). It opens `3 × key 40`
  (`leiosAnnouncementPeriodLength`) after the onset of the announcing slot and its deadline is
  `key 41` (`leiosVotePeriodLength`) later, both in milliseconds and compared as wall-clock
  instants. A vote at the deadline instant is in time; one millisecond later is TooLate. The keys
  are read from the tip's parameters when the EB's closure arrives (upstream reads
  `ChainDB.getCurrentLedger` on `AcquiredEbTxs`); before that, the announcing epoch's are used.
  - On the live parameters (key 40 = 1000 ms, key 41 = 4000 ms, 1 s slots) the window is
    `[onset + 3 s, onset + 7 s]`. It opens at `announce+3`, as before. The one change from the
    fixed rc-2026w43 window bean used until now is the end: that window accepted all of slot
    `announce+7` (up to onset + 8 s), and now a vote after onset + 7 s is TooLate, as upstream's.
  - A governed change moves it exactly: key 41 = 3800 ms (graduation F6) ends it at onset + 6.8 s,
    key 41 = 1100 ms (F7/F8) at onset + 4.1 s, and a raised key 40 opens it later.
  - Slot-granular consumers (the missed-window sweep, the vote ledger, the announcement-triggered
    acquisition, the E35 tracker, `bean_leios_vote_deadline_margin_slots`) use the last slot whose
    onset is not past the deadline, `announce + ⌊(3 × key40 + key41) / slot length⌋`
    (`announce+7` on the live parameters, `announce+6` at F6).
  - **Override (default off).** `-Dcardano.bean.leios.vote.opensMs=<ms>` pins the opening and
    `-Dcardano.bean.leios.vote.windowMs=<ms>` the length; an unset one stays governed. The opening
    can only be delayed: a value below `3 × key 40` is not used, because it would vote inside the
    equivocation wait, and bean logs one WARNING per epoch saying so. Each value must be a whole
    number of milliseconds in `[0, 4 294 967 295]` (the range of the governed `Milliseconds32` keys);
    anything else refuses boot with exit code 1, under `--leios` or `--leios-produce`, before
    anything is armed. The boot logs the setting (`🌿 [leios] vote window: governed …` or `… vote
    window OVERRIDE …`). While the pinned window differs from the governed one bean logs one
    WARNING per epoch and sets the gauge
    `bean_leios_vote_window_param_differs` to 1 (counter
    `bean_leios_vote_window_param_differs_epochs_total`). Without an override both stay 0. Until
    this release the gauge meant the opposite: the governed window differing from the fixed one.
  - The vote pulse still runs at most every 250 ms, aligned to slot boundaries, so a window that
    opens or closes inside a slot (a key 40 or 41 that is not a whole number of seconds) is judged
    up to 250 ms late at its opening.
- **Where each Leios parameter comes from** (audited against ouroboros-consensus `2416493b`,
  cardano-ledger `9df9f98c`, cardano-node `b004fe0c`). "Governed" means the enacted Dijkstra
  update key, per epoch (`LeiosParamsSchedule`: the dijkstra-genesis plus every enacted
  `ParameterChange` on keys 40-48).

  | Parameter | Upstream source | bean | Override |
  |---|---|---|---|
  | Vote window (keys 40, 41) | protocol parameter, tip ledger at closure acquisition | governed, ms instants, tip at acquisition (rc-2026w44; before: fixed 3 s + 4 s) | `-Dcardano.bean.leios.vote.opensMs` / `.windowMs` (off) |
  | Key 42, diffusion period | protocol parameter (certification gap only) | governed | none |
  | Certification gap | `⌈(3·k40 + k41 + k42) / slot length⌉` | same formula | none |
  | Key 43, committee size | protocol parameter, on the mark snapshot | governed (seated from epoch e−1's size) | none |
  | Key 44, quorum τ | protocol parameter, via the ledger view | governed, announcing RB's epoch | none |
  | Key 45, EB references size | protocol parameter; above 600 000 B the node stops | governed; above the ceiling the last valid value is kept (see below) | none |
  | Key 46, EB txs size | protocol parameter | governed | `-Dcardano.bean.forge.ebClosureBytesRange` / `ebMaxClosureBytes` (can only lower it) |
  | Key 47, EB execution units | protocol parameter | governed; a value ≤ 0 means no budget (upstream: zero capacity) | none |
  | Key 48, EB ref-script size | protocol parameter | governed | none |
  | `maxLeiosEbBytesSize` | constant 600 000 | same constant | none |
  | EB reference count | constant 17 142 | 17 142 on receive; the forge caps at 13 888 | `-Dcardano.bean.forge.ebMaxTxs`, `ebTxCountRange` |
  | `LeiosMinOfferLead` | node config, default 3600 | default 3600 | `--leios-min-offer-lead` |
  | Mempool capacity | `2 × (block + EB capacity)` from the current ledger | `2·((S_RB − 1024) + S_EB-tx)`, recomputed live (w45a), Praos sizing while no quorum is reachable | `--mempool-capacity-bytes` |
  | Voting-key max age | derived from the KES genesis constants | same derivation | none |

  The remaining differences (key 45 above the ceiling, the forge's reference cap, the mempool fixed
  at boot, key 47 ≤ 0) are known and deliberate or harmless on today's parameters.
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
  refused. A sidecar whose origin epoch is ahead of the snapshot base, or whose history folded
  from its origin does not reproduce the base's keys 45/46, aborts the boot with a message naming
  `ledger-checkpoint.params`; delete it and `ledger-checkpoint` and the node folds afresh. A pre-v2
  `ledger-checkpoint.params` (no origin) is refused once by the resume check: the node folds afresh
  and writes a v2 one; this is not a fault. The header check (`LeiosEbTooBig`) reads the enacted key 45, as upstream does; a header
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
- **LeiosNotify pipelining (default 64).** `-Dcardano.bean.leios.notifyPipelineDepth=<N>` sets how
  many `MsgLeiosNotificationRequestNext` each notify link keeps outstanding (default 64, at most
  100, upstream's `leiosNotifyPipelineDepth`; above 100 is clamped). An upstream producer drops a
  vote it pushes to a peer holding no outstanding request, so depth 1 loses most of each vote
  burst. `1`, `0` or `false` restores the pre-pipelining loop (one request per round trip). The
  boot logs the depth (`🌿 LeiosNotify pipelining: …`); above 1 a once-a-minute `notify-pipe` line
  reports each link.

### Closure-pull timers (`-Dcardano.bean.leios.closurePullTimers=true`, rc-2026w44)

rc-2026w44 (ouroboros-network `2f1c154f`) serves peers by egress tier, and a stranger connection
gets no credit for its first 887 s (`esStrangerLock`). These timers show which connection each
closure pull used and how old it was. Off (the default), nothing is recorded. The boot log prints
the setting (`🌿 closure pulls: cardano.bean.leios.closurePullTimers=...`).

One line per pull, for example:

```
⏱️ closure-pull path=RACE rung=0 src=host:3001:164 eb=0123456789ab slot=1581003 conn=FRESH age_ms=84 locked=yes setup_ms=84 ms=412 outcome=SERVED bytes=183422 txs=120 fallback=-
```

- `path`: `RACE`/`ROTATE` (ladder rungs), `HEDGE` (a source a racing rung added after
  `closure.hedgeMs` without a winner), `JOIN` (a closure offer that arrived mid-race and joined
  it), `DIRECTED` (the offer-directed dial), `OFFER` (the standing link's on-offer pull), `SWEEP`
  (the CertRB backstop). `rung` is `-` off the ladder. An `OFFER` pull that stopped because a
  hedged race got the closure first reports `outcome=RACE_ABANDONED`.
- `conn`: `FRESH` (dialled for this pull), `LINK` (a reused long-lived intake link), `STANDING`
  (the standing EB connection), `NONE` (no request went out, for example `CONNECT_FAILED`).
- `age_ms`: the connection's age at its first request. `locked=yes` means it is under 887,000 ms,
  inside upstream's stranger lock. `setup_ms` is the dial and handshake time (0 when reused).
- `ms`: the whole pull. `bytes`: LeiosFetch reply bytes. `txs`: bodies verified.
- `fallback`: `LINK` when a link pull fell short and the pull went on over a fresh dial (`conn`
  then names the fresh dial and `ms` covers both); `-` otherwise.

Every 5 minutes a `⏱️ closure-pull-summary` line gives, per `conn/locked|aged`, the count, held
count, p50/p90/max ms, bytes and outcomes, and the held pulls per path and rung. To aggregate a
bounded log tail offline:

```
tail -n 2000000 node.log | grep '⏱️ closure-pull ' | awk '{for(i=1;i<=NF;i++){split($i,kv,"=");f[kv[1]]=kv[2]} k=f["path"]"/"f["conn"]"/"f["locked"]"/"f["outcome"]; n[k]++; s[k]+=f["ms"]} END{for(k in n) printf "%s n=%d mean_ms=%.0f\n", k, n[k], s[k]/n[k]}' | sort
```

With fetch links armed, the summary ends with `fetch-links: n=<links> aged=<past 887 s>
pulls=<link pulls> held=<served> busy=<busy misses> owed-skips=<not lent: a reply still owed>
fallbacks=<link fell short, dialled fresh> unanswered=<reply timeouts> overdue=<owed past 120 s>
retired=<links retired>`.

### EB phase timers (`-Dcardano.bean.leios.ebPhaseTimers=true`)

Instrumentation only. Off (the default), no timer is installed: each hook is one volatile read
and the forge, LeiosNotify and LeiosFetch paths read no clock and allocate nothing extra. The boot
log prints the setting (`leios EB phases: cardano.bean.leios.ebPhaseTimers=...`). On, one line is
logged 60 s after bean publishes an EB it announced (serving goes on after the vote window); it
covers only EBs announced by this node and never logs per transaction:

```
⏱ eb-phases: eb=0123456789ab txs=3000 bytes=1500000 build=40ms store=12ms firstOffer=8ms serve{peers=4, reqs=9, txs=12000, p50=3ms, max=61ms, perTxUs=18, lookupUs=9000, encodeUs=120000, writeUs=88000} lastServed=412ms
```

- `build`: tx selection, EB body build and hash (a pre-built EB adds its ahead-of-slot time).
- `store`: producer-store publish plus demo-store mirror (the async eb-txs disk write is not in it).
- `firstOffer`: median over peers of announcement hand-off to the first `BlockOffer` or
  `BlockTxsOffer` written to that peer (0 when the offer went out first). `n/a` = not observed.
- `serve`: LeiosFetch `BlockTxsRequest` replies for this EB: peers served, requests, txs, the
  per-request (lookup + encode + write) p50 and max, `perTxUs` = all serve work per tx served, and
  the three stages summed in microseconds.
- `lastServed`: announcement hand-off to the last tx reply written, maximum over peers.

The same numbers are exported as `bean_leios_eb_phase_*` histograms on `/metrics`.

### Closure pulls over long-lived links (`-Dcardano.bean.leios.closure.reuseLinks`, default on)

With the offer intake on (`-Dcardano.bean.leios.offer.intake=true`), each intake connection to a
ring peer lends its LeiosFetch channel (mux 19) for closure pulls. A pull (directed, racing or
rotating rung) whose peer OFFERED the complete closure (`BlockTxsOffer`) runs on that connection
instead of a fresh dial. The intake connections live for hours, so they are past upstream's 887 s
stranger lock; a fresh dial never is. The boot log says which mode runs
(`🌿 closure pulls: cardano.bean.leios.closure.reuseLinks=...`).

- Only closure offerers: upstream ends the whole connection on a request for an EB or tx it does
  not hold (`ExnLeiosUnknownBlockRequested`/`ExnLeiosUnknownTxsRequested`), and a closure offer
  means it holds both. Blind and body-only pulls dial fresh as before.
- One pull at a time per link; a busy link is not waited for (fresh dial). The notify stream runs
  on its own mini-protocol and thread, so a pull does not hold it up.
- A link pull that does not complete the closure (unless another source already won) is followed at
  once by the fresh dial. Each link counts the requests whose reply it has not read (a reply
  timeout). Upstream's W42 `MsgLeiosBlockTxs` carries no request echo, so a link that owes a reply
  is not lent: each later borrow first reads off, without waiting, as many complete owed replies as
  have arrived, and lends the link only when none is owed. A link still owed after 120 s is logged
  overdue and keeps reading its replies off, so it is lent again once they arrive. Only a link whose
  count became unknown (an unexpected failure mid-pull) is retired: never lent again, its intake
  kept until it reconnects. A body that fails its check closes that intake connection (WS81), which
  redials.
- A lost race gives the source back to the racer at once (a later rung may dial it again, fresh
  while the link is still busy); the cancelled link pull reads its owed reply off itself.
- The pulling thread writes to the intake's socket, and on JDK 25 an interrupted virtual thread in
  a socket write closes it. So a link pull never starts on an interrupted thread, stops before every
  request once interrupted, and a lost race cancels it by flag, never by interrupt.
- The intake still handshakes `initiatorOnly=true`: such a link can reach the stranger tier with
  credit, not partner (partner needs a duplex connection that upstream holds hot for about 2 h).
- `-Dcardano.bean.leios.closure.reuseLinks=false` restores the old behaviour: no link is
  registered and every closure pull dials fresh.

### Leios fetch admission (BF-5, default on)

Every LeiosFetch request (EB body or closure batch) from every path — standing link, racing and
rotating rungs, long-lived links, the CertRB sweep, the closure prefetch — passes one node-wide
admission (`LeiosFetchAdmission`, one per relay store). The boot log prints it
(`🌿 fetch-admission: on=true maxCopies=2 hedgeMs=500 budget=16777216 ...`).

- **Copies.** At most `maxCopies` attempts hold one datum (an EB body, or an EB's closure) at once,
  across all peers. The first is admitted at once, so one offering peer sees no added latency.
- **Hedge gate.** A further copy is admitted only while every current copy has a request
  outstanding for at least `hedgeMillis` with no reply (the w50 upstream rule). A copy that ends
  (served, absent, failed, timed out) leaves at once and the next waiter goes.
- **Byte budget.** Each request reserves its reply bytes (a body: 660,000 B; a closure batch: its
  referenced tx bytes) and returns them on reply, timeout or failure. A request waits while the
  node-wide total would pass `maxOutstandingBytes`; one larger than the whole budget still goes when
  nothing else is outstanding.
- **Redundant replies.** A body the store already holds is never requested. A reply that arrives
  after another copy landed its datum is read (the channel stays in step) and dropped undecoded.
- A waiter stops when the datum lands, when its race is lost, or at its reply deadline. A refused
  attempt sends nothing and reports `ADMISSION_DEFERRED`; a link pull refused this way does not
  fall back to a fresh dial.
- Overrides: `-Dcardano.bean.leios.fetch.maxCopies=N` (default 2),
  `-Dcardano.bean.leios.fetch.hedgeMillis=MS` (default 500),
  `-Dcardano.bean.leios.fetch.maxOutstandingBytes=B` (default 16 MiB);
  `-Dcardano.bean.leios.fetch.admission=false` restores the pre-BF-5 behaviour exactly.
- Metrics: `bean_leios_fetch_{admitted,hedges,capped_multiplicity,capped_bytes,
  redundant_discarded,held_while_waiting,deferred}_total` and `bean_leios_fetch_outstanding_bytes`.

### Hedged closure pulls (`-Dcardano.bean.leios.closure.hedgeMs`, default 250)

A stalled closure request no longer holds its EB for the whole in-window reply bound. Measured
live, one 384-tx request took p50 63 ms but p99 1061 ms, and some sat the full 1500 ms bound. With
a racing in-window dialer (`closure.raceWidth` > 1):

- A racing rung without a winner adds ONE more source every `hedgeMs` (`path=HEDGE`): the next
  closure offerer it has not asked, including offers that arrived after the rung started. Under
  `closure.offerExclusive`, a known closure offer makes nobody else eligible; otherwise
  body offerers follow, then (unless `closure.offerOnly`) the blind ring. At most one hedge per ring
  source; the slow request keeps running and the first full closure wins.
- A closure offer for a point whose race is running joins it at once (`path=JOIN`) instead of a
  separate offer-directed dial.
- The standing link's on-offer pull (`path=OFFER`) that has not completed within `hedgeMs` starts
  the race beside it. The standing pull stops before its next request once the closure landed.
- Connections are chosen as before: a peer's intake link only when it offered the complete
  closure, a fresh dial for everyone else.
- A won hedge or join logs `🌿 closure hedge won ...` / `🌿 closure join won ...` with the counters
  (`closure-hedge: ms= hedges= won= joins= join-won= standing= standing-won=`).
- `-Dcardano.bean.leios.closure.hedgeMs=0` restores the old behaviour exactly.
- `-Dcardano.bean.leios.closure.inWindowReplyMs` (default 1500) is the per-reply bound of the
  in-window rungs, the offer-directed dial and the standing on-offer pull budget.

### EB sizing and adaptive endorsements (rc-2026w45)

The upstream controller (ouroboros-consensus `1f2984cc`, `LeiosAdaptiveEndorsements.hs`) scales
every EB capacity component this node forges under: `maxEndorserBlockTxsSize`, both
`maxEndorserBlockExUnits` budgets, `maxRefScriptSizePerEndorserBlock` and the references capacity
of `maxEndorserBlockReferencesSize`. It is an AIMD rule on missed quorums and replaces the w44
margin-share controller (bean's w44 port is gone; there is no version switch). Each sample is the
next block after an announcement, while caught up. The scale starts at 1. With `participation` the
weight of the voters, and `tau` the committee's quorum threshold:

- `reached` (`participation >= tau`): add `Increase` (0.02), capped at 1. This holds **even when the
  announcement was not certifiable**.
- else, if the announcement was certifiable (the next block came at least `minCertificationGap`
  slots later) and `participation < tau` (a miss): multiply by `Decrease` (0.8), floored at
  `MinScale` (0.1).
- otherwise the scale holds. Only a certifiable miss cuts. With no committee threshold nothing is
  reached or missed.

Validation, the mempool and voting keep the unscaled parameters.

- **The network decides whether it runs.** bean reads `LeiosAdaptiveEndorsements` from the node
  config (see "Which config" under tx-submission below: `--node-config`, else
  `-Dcardano.bean.nodeConfig=<file>`, else `config.json` beside the shelley genesis). An absent
  key, `null` or `Enabled: false` forges as before. Any other object turns the controller on.
  `Enabled` defaults to true, and `Decrease`, `Increase` and `MinScale` default to upstream's
  (0.8, 0.02, 0.1); a `null` field takes its default. The testnet config is `{Enabled: true}`.
  The w44 fields `GainP`, `Attack`, `Release` and `AliveWindow` are **ignored** (cardano-node w45
  ignores them too, and a malformed one no longer refuses boot); bean logs one WARNING when any is
  present. A malformed section still refuses boot: a non-object section, a non-boolean `Enabled`
  or a non-number `Decrease`, `Increase` or `MinScale`. A `config.json` that bean cannot parse at
  all, or a named node config that is not a readable file, reads as off with a WARNING
  (tx-submission then refuses boot on the same file).
- **Deviation: shadow until opt-in.** With the config on and no flag (or `ebAdaptive=auto`), bean
  runs the controller in SHADOW and logs a WARNING. It samples and logs, and never scales. bean
  hears votes from far fewer peers than a Haskell node, so a reached-but-uncertified announcement
  can read as a miss on its tally and make it cut more often and recover more slowly than a
  Haskell node. A valid certificate's signers reach tau by construction, so every certified
  announcement reads as reached. Count `missed_total`, `missed_yet_certified_total` and
  `reached_total` against the chain's certificate outcome before turning it on (count first,
  then flip).
- **Explicit flags win.** `-Dcardano.bean.forge.ebAdaptive=upstream` applies the controller
  whatever the config says. Explicit caps then still bind, and the smaller limit wins.
  `ebAdaptive=apply|shadow|off` keep the E35 modes. Without the flag, fixed caps keep the forge
  unchanged: `ebMaxTxs`, `ebMaxClosureBytes`, `ebClosureBytesRange` and `ebTxCountRange`. When the
  config turns the controller on and a flag overrides it, the controller runs in SHADOW.
- **Boot line.** `📐 eb-sizing: effective=<upstream|upstream+caps|fixed-caps|e35-apply|protocol>
  upstream=<apply|shadow|off> … — <why>`. It is a WARNING whenever the network config asks for the
  controller and bean does not apply it.
- **Once per forge.** The scale is read once per forge slot and kept for that slot, as upstream
  reads it once per forge. The pre-build, the forge and a re-forge of a slot therefore cut against
  the same capacity, and a sample that lands between the pre-build and the slot does not invalidate
  a pre-built EB. When the pre-build reads it first, the factor can be up to the pre-build lead
  older than a forge-time read.
- **Votes.** bean's participation for an RB is the union, per pool, of the votes bean accepted
  itself and the signers of any valid certificate for that RB seen on the chain. Both are lower
  bounds on what the network saw. Caught up means the tip is within `…upstream.caughtUpSlots`
  (default 1200) slots of the wall clock. The certificate in the block that triggers a sample is
  waited for up to `…upstream.certWaitMs` (default 1500 ms).
- **Instrumentation.** `-Dcardano.bean.forge.ebAdaptive.upstream.trace=true` logs one
  `📐 eb-upstream:` line per sample: participation (the union), own, cert, tau, reached, missed,
  certifiable, certified and scale. It also logs one `📐 eb-upstream forge:` line per body build
  while the scale is below 1. A summary line is always logged every 5 minutes. The
  `forge-eb-upstream` metrics section is always on:
  `bean_forge_eb_upstream_{scale,would_scale,participation}`,
  `bean_forge_eb_upstream_participation_{own,cert,union}`, the counters
  `bean_forge_eb_upstream_reached_total` (participation >= tau),
  `bean_forge_eb_upstream_missed_total` (participation < tau, certifiable or not),
  `bean_forge_eb_upstream_missed_certifiable_total` (the misses that cut the scale),
  `bean_forge_eb_upstream_missed_yet_certified_total` (misses on bean's tally for an RB a valid
  certificate was seen for: false misses), `bean_forge_eb_upstream_samples_total{certifiable}`,
  `bean_forge_eb_upstream_cert_waits_total` and
  `bean_forge_eb_upstream_cert_wait_timeouts_total`. The constants can be overridden with
  `-Dcardano.bean.forge.ebAdaptive.upstream.{decrease,increase,minScale}`; the w44 overrides
  `{gainP,attack,release,aliveWindow}` are ignored (one WARNING).

### No EB while the committee cannot reach a quorum (rc-2026w45)

- bean forges no EB, and announces nothing, in a slot whose epoch committee cannot reach a quorum:
  the committee seats that hold a `leios_key` (keyed seats) must together hold at least the quorum
  threshold τ of the total active stake. This is upstream's `leiosQuorumPossible`
  (ouroboros-consensus `1f2984cc`, `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/
  Shelley/Ledger/Mempool.hs:891-899`): `sum [seatWeight | keyed seat] >= ppLeiosQuorumStakeThreshold`.
  The comparison is exact and non-strict, so keyed seats at exactly τ still announce. A seat with no
  key (absent registration or failed proof of possession) counts for nothing. Upstream sets the EB
  capacity to zero then (`Mempool.hs:1010-1012`); the overflow stays in the mempool and the RB is
  forged plain.
- **Default ON**, as upstream. `-Dcardano.bean.leios.forge.ebRequiresReachableQuorum=false` is the
  explicit override: announce whenever there is overflow, as before w45. It matters on a fresh
  network or a respin whose pools have not yet registered BLS keys; on magic-164 today the quorum
  is reachable and nothing changes. The gate holds only on evidence: a committee that is not yet
  the slot epoch's, or a total active stake of 0, does not hold an EB back.
- **Observability.** One WARNING per epoch when the gate first holds an EB back (`no EB in epoch
  N: the keyed committee seats hold less than the quorum threshold …`). `/metrics`:
  `bean_leios_eb_held_no_quorum_total` (announcements held back since boot) and
  `bean_leios_eb_quorum_reachable` (1 or 0 at the last EB decision).
- The mempool follows the same gate (w45a): while the quorum is unreachable its default capacity
  drops the EB reservation (Praos sizing, `Mempool/Capacity.hs:79-81`); an explicit
  `--mempool-capacity-bytes` stays fixed.

### N2C LocalChainSync sends a CertRB with its EB's transactions (rc-2026w44)

- A local client following the node socket (LocalChainSync, every N2C version) gets each
  certifying RB with the certified EB's transactions in its body, as the stock node sends it
  (ouroboros-consensus `ef057f7b`). The body then holds both transactions and the certificate, so
  it no longer matches the header's `block_body_hash`. Other blocks are sent as stored.
- The transactions come from the `eb-txs` store, keyed by the parent's announcement. bean stores a
  block before its fold has fetched the closure, so a client at the tip may meet a CertRB early.
  The server then waits (the client just gets a later reply) until the fold has finished that
  block, at most `-Dcardano.bean.n2c.certRbClosureWaitMillis` (default 120000). Blocks the fold
  finished earlier are answered at once.
- If bean does not hold the transactions once the fold is done (a closure conceded body-only), the
  node ends that client's whole connection instead of sending the block without them. It counts
  this in `bean_n2c_certrb_without_eb_txs_total{reason}` (`no_announcement`, `undecodable`,
  `eb_txs_unavailable`, as upstream; bean only: `timed_out` when the fold did not finish the block
  within the wait, `interrupted` at shutdown, `left_chain` when the block kept leaving the chain) and
  logs one WARNING per block and reason per 10 minutes. The client reconnects and gets the same
  answer until the closure is held (the closure repair may fetch it).
- A CertRB that leaves the chain during the wait (for example the fold parked it) is not sent; the
  client gets the ordinary ChainSync answer from the chain as it now is. A client that disconnects
  during the wait ends it at once; nothing is counted.
- With the Dijkstra era on but no `eb-txs` store (`--leios-wire none`), bean holds no closure, so
  every CertRB ends the connection; the boot logs a WARNING saying so.
- `-Dcardano.bean.n2c.certRbTimers=true` (default off) exports `bean_n2c_certrb_serve_micros`,
  `bean_n2c_certrb_closure_lookup_micros` (wait plus store read) and `bean_n2c_certrb_served_bytes`.
- `-Dcardano.bean.n2c.inlineCertifiedEbTxs=false` restores the earlier behaviour: every block as
  stored, no disconnect.

## N2N egress scheduling (rc-2026w44)

bean serves its N2N peers the way a w44 cardano-node does (ouroboros-network `2f1c154f`
scheduled egress, cardano-node `b004fe0c`): one node-wide budget shared by every N2N connection,
dialled or accepted, with strict tiers `localRoot > partner > pool > stranger > rest`.

- **Budget.** `EgressBudgetMbps` from the network's published node config (see "Which config"
  under tx-submission below; usually the `config.json` beside `--shelley-genesis`). Without the
  key: 250 Mb/s, upstream's node default. A value `<= 0` turns scheduling off. A non-number value
  refuses boot. `-Dcardano.bean.egress.budgetMbps=<Mb/s>` overrides; `=off` (or `0`) is
  unscheduled egress, the behaviour before this change. With the override set the budget ignores
  the node config; with it off and the meter off, nothing is installed. The boot log names the effective setting:

  ```
  egress scheduling ON (budget 250.0 Mb/s from upstream default (.../config.json has no EgressBudgetMbps); localRootExpress=true; meter=off) [budget=250.0Mb/s capacity=262144B slice=15% floor=10% rotation=599s localRootExpress=true]; local roots [...]
  ```
- **Per bearer (HC59).** Within one connection the mini-protocols share the socket
  round-robin by default, as upstream's muxer (network-mux 0.11.0.0): each writer gets one SDU
  per turn, in arrival order. `-Dcardano.bean.mux.egress=priority` selects bean's older high/low
  gate instead (ChainSync/BlockFetch/KeepAlive ahead of tx-submission and Leios, which may then
  wait indefinitely). A value other than `round-robin`/`priority` refuses boot. The boot log's
  egress line ends with `per-bearer round-robin, -Dcardano.bean.mux.egress`.
- **Lanes.** What we serve (responder side) is ranked. Our own requests (initiator side, including
  the forged-block push) are written at once and charged to the budget afterwards. The tx bodies
  peers pull from us use a 15% slice. The handshake is never scheduled.
- **Tiers.** `localRoot`: the configured peers (see the meter section below). `partner`: a peer
  on a connection where our ChainSync client has run for 8100 s (upstream's tenure) and the peer's
  ChainSync client follows us too. `pool`: the peer's IP (port ignored) is a resolved relay of a
  big-ledger pool (top 90% of stake, re-read every 1871 s). `stranger`: anyone else, once its own
  credit bucket opens 887 s after the connection started. `rest`: no credit; served only from
  what the tiers above leave.
- **Credit.** Partner, pool and stranger standing need credit. It refills at 1.5 × the bytes the
  chain freshly announces (each adopted block and its announced EB, and each EB closure, within
  300 s of the slot's onset) and holds at most 3 × the most one announcement can carry (the RB
  body plus the EB and its closure at the governed maxima). Keep-alive and the Leios notifications
  are never charged; everything else served is. The notifications depend on the wire: on
  `--leios-wire demo` LeiosNotify is 18 (LeiosFetch 19 is charged); on `--leios-wire cip` they are
  16, 17 and 19 (the fetch, 18, is charged).
- **The floor.** 10% of the budget is shared fairly in bytes between partners, pools and
  strangers that have credit, so the strict order cannot starve them completely. Peers at rest get
  nothing from it.
- **Local-root express (bean only).** `-Dcardano.bean.egress.localRootExpress` (default `true`):
  what we serve to a local root does not wait for the budget, so our own blocks and EBs reach our
  relays and `--target` without delay. It still counts against the budget, and only while the
  budget is at most 4 bucket capacities (1 MiB, about 34 ms at 250 Mb/s) in debt. Past that a
  local root queues at the head of the cascade, as upstream, so a local root sending above the
  budget cannot hold everyone else back for long. `false` always queues local roots at the head.
- **Keep-alive bound (bean only).** A keep-alive reply that has waited 10 s goes out on credit.
  The peer allows 60 s for it (`KeepAlive/Codec.hs` `StServer = Just 60`; upstream's TODO #2505
  wants 10 s). Upstream lets a rest peer's keep-alive lapse under saturation; bean does not.
- Without the meter, the node still logs one `egress-budget` line a minute while scheduling is on:
  utilisation, per tier the bytes, floor bytes, grants, mean wait and queue, then express, direct
  and slice bytes. Every number covers the interval only.

### Egress meter (`-Dcardano.bean.egress.meter=true`)

Default off. Every N2N connection, dialled or accepted, reports its writes to one node-wide meter,
and the node logs one line every `-Dcardano.bean.egress.meterIntervalSeconds` (default 60):

```
egress interval=60s bytes=48211230 rate=6.43Mb/s util=2.6% localRoot={b=40112003 msg{n=812 gate=0.04ms budget=0.00ms over[1ms:12,10ms:0,100ms:0,1s:0,10s:0]} sdu{n=2210 gate=0.01ms budget=0.02ms over[...]}} unranked={b=8099227 ...} lanes={direct:310221,slice:2210443,scheduled:45690566} protocols={cs:..,bf:..,tx:..,ka:..,notify:..,fetch:..}
```

- Every number is for the interval only (the difference of two snapshots), never cumulative.
  Bytes include the 8-byte SDU header.
- `util` is the interval's bytes against the egress budget (see below), whether or not it is
  enforced, so a run without the scheduler shows what the budget would have to carry.
- Per tier: bytes, then for whole messages (`msg`, the mux's atomic consensus path) and single
  SDUs (`sdu`, its yielding path and every scheduled write) apart: how many were written, their
  mean queueing delay at the mux's own priority gate (`gate`) and at the node budget (`budget`),
  and how many waited longer than each bound. The two are not comparable: a message waits once for
  all its SDUs.
- Tiers are upstream's (`localRoot`, `partner`, `pool`, `stranger`, `rest`), as the schedule
  ranked the connection at its last grant. With scheduling off only the standing is known, so a
  connection is `localRoot`, `partner` or `unranked`.
- Lanes are upstream's: `direct` (our own requests, initiator side), `slice` (the tx bodies peers
  pull from us), `scheduled` (everything we serve, responder side).

Local roots are the configured peers: `--target`, `--peers`, `--relay`, `--relay-health` and
`-Dcardano.bean.leios.closure.peers`. A connection is a local root when its IP is one of theirs
(port ignored) or it was dialled by one of their names; names are resolved again every 1871 s.

## Tx-submission inbound logic (rc-2026w44, FullNodeMain)

rc-2026w44's published testnet config sets `TxSubmissionLogicVersion: TxSubmissionLogicV2`. bean
reads the same key and runs the matching inbound (bean pulling txs from peers):

- **Which config.** `--node-config <config.json>`, else `-Dcardano.bean.nodeConfig=<file>`, else
  the `config.json` beside `--shelley-genesis`, else none. The boot reads this file once
  (`node config: <file>` at INFO) and every node setting bean honours from it reads the same
  document: `TxSubmissionLogicVersion`, `TxSubmissionInitDelay`, `EgressBudgetMbps` and
  `LeiosAdaptiveEndorsements`. A named file that is not readable, or a file that is not a JSON
  object, refuses boot here.
- **Which version.** `--txsub-logic v1|v2` (or `TxSubmissionLogicV1|V2`), else
  `-Dcardano.bean.txsub.logic`, else the config's `TxSubmissionLogicVersion`, else
  `TxSubmissionLogicV1`, upstream's default when the key is absent (cardano-node `POM.hs:873`).
  An unknown value refuses boot. The boot line is
  `📨 tx-submission inbound logic: TxSubmissionLogicV2 (source: …) maxNumTxIdsToRequest=10 initDelay=60.0s (source: …)`.
- **V1** is bean's inbound as before w44 (10 txids per blocking request, serial or
  `-Dcardano.bean.txsub2.ingest.pipeline`).
- **V2** follows ouroboros-network `2f1c154f` `TxSubmission/Inbound/V2*`. Before its first
  request it waits `-Dcardano.bean.txsub.initDelay.seconds`, else the config's
  `TxSubmissionInitDelay`, else 60 s. It asks for 10 txids per request. A tx that
  several peers advertise is fetched from one, and from a second only after that peer's 250 ms lease
  (at most 2 at once). Local roots (`--peers`, `--target`, `--relay`), 20 salted-random peers and peers that
  deliver at least 1 novel accepted tx/s over 10 s are polled at once. Other peers wait 0.4–0.6 s
  between txid requests. A reply body for a txid not requested, a txid twice, more txids than
  requested, or a size more than 32 bytes off the advertised one ends that peer's tx-submission
  (`ProtocolErrorTxNotRequested`, `…TxIdsNotRequested`, `…TxSizeError`); block diffusion on the
  bearer is unaffected. A forensic capture consumer keeps V1. Body and txid requests are
  pipelined as upstream's (`V2.hs:89-131`): a txid is acknowledged once resolved, and a
  non-blocking request acknowledges a resolved prefix while bodies are in flight.
  `-Dcardano.bean.txsub2.ingest.pipeline=true` (the live producer's setting) also acknowledges a
  txid whose body request is already on the wire, so the acknowledging blocking request travels
  with the body request: one round trip per 10-txid batch of novel txs, as V1 pipelined, where
  upstream's rule costs two. The boot line shows `pipeline=`.
- **Advertised size.** Since w44 bean advertises the HardFork `GenTx` size (era arm included), byte
  for byte what cardano-node advertises. bean's V1 inbound accepts both that and the older size.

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
- Each pre-build attempt logs `⚒️  forge pre-build slot=S variant=plain|certifying lead=Lms
  cached in X ms` or `... cached nothing: <why> in X ms` (`no key`, `not eligible`, `moved while
  building (<reason above>)`, `superseded`, `the slot was taken first`, and for the certifying
  variant `closure not held or not decodable`), or `... not started: a build for slot S' is in
  flight`; the certifying variant also logs `skipped: the slot will not certify (<gate>)`. A
  `miss(none)` slot with no such line was never requested (no schedule entry, or the loop reached
  the pre-build with less than half the lead time left).
- Adaptive lead: each variant (plain, certifying) starts at its own lead `L`, the longer one
  first: `prebuildMs` until the measured builds need more, then the 75th percentile of the last 8
  builds + 20% + 50 ms (fewer than 4 builds keep `prebuildMs`; one slow build does not move it),
  at most `-Dcardano.bean.forge.prebuildMaxLeadMs` (default 1000) and never more than one slot
  less 250 ms. `-Dcardano.bean.forge.prebuildAdaptiveLead=false` keeps `L = prebuildMs`. A pass
  that reaches the slot with less than `prebuildMs / 2` left starts nothing, whatever `L` is.
- Certifying variant (`-Dcardano.bean.forge.prebuildCertifying`, default `true`; needs the
  pre-build and a Leios producer): when the tip's EB will likely be certified at the slot (the
  certify decision's gates, asked ahead: announcer, gap, same epoch, closure held, committee
  epoch, a ready certificate or a tally at quorum), one extra low-priority worker
  (`forge-prebuild-certifying`) decodes the closure and builds the certifying RB's EB in
  parallel with the plain pre-build. The slot's certify decision picks the variant; the other is
  dropped. Neither reserves a transaction (the EB is reserved at the slot), the variant is keyed
  like the plain one minus the RB body's limits and certificate budget, and the slot reuses the
  decoded closure only if the closure it holds is the same bytes. A hit tags the certifying tick
  line `prebuilt=hit mode=certify+eb`; a miss builds at the slot as before and tags it
  `prebuilt=miss(<reason>)` (`inflight`, `not-armed`, `parent`, `closure`, or a key reason).
  The variant is armed only for the tip it was asked about, and a build whose slot was taken
  meanwhile stops at its next checkpoint and publishes nothing. Metrics:
  `bean_forge_prebuild_certifying_hits_total` (the pre-built share was used) and
  `bean_forge_prebuild_certifying_misses_total{reason}`. The per-slot EB size/composition records
  the `eb-announced` line reads are written by the variant the slot uses, at the slot.
- A certifying RB builds its own EB (the held set rebased onto the certified closure) at slot
  time, before it signs, unless the certifying variant was pre-built.
  `-Dcardano.bean.forge.certifyingEbBudgetMs=<ms>` (default 400, `0` = off) bounds that build,
  counted from the slot start but leaving out the time the pending-block and mempool-reconcile
  gates waited in that slot (so the certify decision, the closure decode and a re-forge of the
  slot count; `reconcileWait` does not). It is checked at the build's phase boundaries (after the
  snapshot, the rebase, `forgeState`, `rulesForSlot`, the descendant withholding, the EB share,
  the EB reference-script walk and the EB cut); a check that finds it spent ends the build: the
  RB announces no EB and forges the certificate alone, logging `🏅 certify+announce: slot=S the
  EB build passed its N ms budget after <phase> ...`, and the summary line reads
  `candidates=budget-cut → no EB (budget cut)`. The candidates stay in the mempool. Not a hard
  deadline: the work can end one check segment past the budget (the longest is the EB
  reference-script walk), plus the unbudgeted EB reservation and forge, signing and append.
- Metrics: `bean_forge_prebuild_hits_total` and `bean_forge_prebuild_misses_total{reason}`. On a hit
  `body_build_ms` should be near 0. An old CSV keeps its old header; start a new file after the
  upgrade.

### Per-transaction forge facts (`-Dcardano.bean.forge.txFacts`)

- Default on. Each held transaction caches its parent-only reference-script size and its EB
  closure entry (keyed by wire generation); every body and EB build reuses them instead of
  re-deriving them. Forged bodies and EBs are byte-identical to the old path.
- `-Dcardano.bean.forge.txFacts=false` restores the old path exactly. Only `true` and `false`
  are read; any other value keeps the default and logs one WARNING. The boot line shows
  `txFacts=on(default)` (unset), `on(explicit)` (`=true`), `off(txFacts=false)`, or
  `off(no mempool)`. The default applies on every network (mainnet, preview, preprod, leios).
- Live A/B on magic-164 (2026-11-03/04, 12 h, 171 forges, 0 lost): certifying-path forge median
  305 → 199 ms, prebuild-miss forge 334 → 221 ms.

### Header protocol minor (`-Dcardano.bean.forge.protocolMinor`)

- Every forged header carries `protocol_version = [major, minor]`. The minor is a producer
  fingerprint and is not validated by other nodes. Default `67`.
- `-Dcardano.bean.forge.protocolMinor=<n>` sets it, for `n` in `0..2147483647`. A value that is
  not an integer in that range aborts startup with an `IllegalArgumentException` naming the
  property; it never falls back to `67`. The producer boot line prints the effective
  `protocol <major>.<minor>`.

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

## Forge gate verdicts

The producer runs a chain-level gate once per slot, BEFORE the leadership check, so its skip
lines fire on ordinary slots and are not missed leader slots. They read
`⚒️  forge gate: slot S: bean tip ... behind network ...` (behind the network),
`... is behind a validated peer chain ...` (tip too stale) and `... loses to candidate block ...`
(worse fork). Older builds logged these as `not leading slot S: ...`. Every evaluation is counted
on `/metrics` as `bean_forge_gate_verdicts_total{verdict}` (`pass`, `behind_network`,
`tip_too_stale`, `on_worse_fork`, `ahead_fork_veto`, `no_delivery_veto`, `protocol_too_old`,
`relay_health`, `header_diverged`).

## Ahead-fork forge veto (`--forge-veto-ahead-fork off|monitor|enforce`)

A per-slot forge-gate check (it runs before leadership; it is not a leadership verdict). It vetoes
forging while bean's tip is at or above every peer, bean has forged at least one block since the
last network-delivered block, and that delivery drought is implausible at the network's density
(f = 0.05 on the live nets). Since E53 (2026-11):

- bean's own forges are counted from the chain store's appends since the delivery stamp, so a
  network block read mid-adoption is never one of them;
- the bar depends on what the validated peer chains show. A competing chain (a peer tip off our
  chain with at least two blocks forged during the drought), or no peer tip above the last
  delivered height (a frozen follow, silent peers, none connected), keeps 7 expected network
  blocks (about 160 s with one own forge). Peers that hold our own blocks with no competing chain
  (the network simply had a long gap) need the blind tail of 12 (about 260 s). Our own relays
  (`--relay`, `--relay-health`, and the relays our pools registered in the ledger, matched by the
  `host:port` the follow uses) echo our chain and never count as holding our blocks, nor does a
  one-block sibling above the last delivered height. A single sibling
  at our height (the loser of a height race) is not a competing chain. The multi-peer PARTITION
  watch's forced reconnect and the `cardano.bean.forge.partitionVeto` anchor use the same bars;
  the anchor holds strong evidence until the next network delivery, so a reconnect that drops the
  peers' fragments cannot lift it.

Log line: `⚒️  forge-gate veto [ahead-fork-veto ENFORCE|MONITOR] slot N: bean tip block B is ahead
of every peer, no network block adopted for Ds while bean forged S (~E network blocks expected);
evidence: <a validated peer chain off ours advanced to block … | no peer tip above the last
delivered height … | peers hold our blocks, no competing chain: blind tail …>`.
The `[multipeer] PARTITION:` line carries the same `evidence:` field.

## No-delivery forge veto (`--forge-no-delivery-veto off|monitor|enforce`)

A per-slot forge-gate check (it runs before leadership; it is not a leadership verdict). It vetoes
forging once no network-delivered block has landed for `--forge-no-delivery-window-ms`
(`BEAN_FORGE_NO_DELIVERY_WINDOW_MS`, default 300000 — about 15 expected blocks at f=0.05, far past
any legitimate Poisson gap). Unlike the ahead-fork veto (which needs bean ahead of every peer) and
the partition veto (which needs a confirmed reconnect failure), this is a pure delivery-clock
bound: it also fires behind-or-level, where frozen peer views keep every evidence-gated veto
quiet. Default `off` (no behaviour change); `monitor` logs the would-suppress decision and forges
anyway (flip to `enforce` only after zero disagreements on real data); `enforce` skips the slot.
The clock is the delivery-anchored stamp (reset only on a genuine network delivery), never the
follow's rebased working stamp — fires and reconnects do not re-arm it. Liveness is presence +
recency (a peer connected NOW, or a tip observed within the window), never a sticky
ever-observed flag: a producer whose peers all disappear forges on (fail-open), it is never
vetoed forever. It never fires without a delivery baseline (cold boot, genesis, a
single-producer devnet), without a delivery stamp, or on a non-positive window — all fail open.
A dominant producer (95% stake, one small peer): the minority's gaps past the window are common
(P(gap > 300 s) ≈ 47% at f=0.05 for a 5% peer) and suppress its slots by design — size the window
to ~15 expected MINORITY blocks on such a net, or leave the gate OFF/MONITOR there.

Log line: `⛔ forge-gate veto [no-delivery-veto ENFORCE|MONITOR] slot N: no network-delivered
block for Ds (window Ws) — …`.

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

- `forge-phases slot=S snapshot reservedFilter rebase poisonFilter validAtSlot descendants
  forgeState rejudge refScriptBudget packPre pack retainForgeable repack packTail ebShare
  ebRefScriptCap gc total` (ms; `rebase` is the certifying RB's rebase onto the certified closure,
  or a speculative build's onto its pending parent, ~0 on a plain body; before it existed that time
  was charged to `poisonFilter`; `descendants` sums every withholding pass; governance withholding
  runs inside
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
- From-genesis block validation: beside the mempool the boot arms a phase-1 `BlockValidator`
  over the same live view. It is MONITOR by default (boot line `🌿 from-genesis block validator
  ARMED in MONITOR mode ...`; divergences are logged, `bean_block_rejections_total` does not
  move, adoption never blocks). `--enforce-from-genesis` arms ENFORCE instead (boot line `...
  ARMED in ENFORCE mode ...`): the first followed block bean's phase-1 rejects is refused, the
  `bean_block_rejections_total` counter increments, and the single-peer follow halts. For
  testing an invalid block (or a modified `minFeeA`) from genesis. The `--monitor` kill-switch
  still disarms it, and the enforcement-posture banner reports the wired mode (`phase-1: follow
  monitor` vs `enforce (halts)`).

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
  epoch=<e> origin=<local|relayed> real=ADMITTED g=pass b1=<reason>` (and `WOULD-ADMIT`; and
  `PROBE-DISAGREES rule=<r> ... real=ADMITTED g=<reason> b1=<reason>` for an admitted tx whose rule fails
  under both G and B1, a probe artefact), and one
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

## RATIFY-enact shadow (count, then flip)

`-Dcardano.bean.ratify.enact` is ON by default (C5-PP, 2026-11-14): on a snapshot boot (mainnet,
preview, preprod) the whole array the RATIFY monitor enacts at each boundary reaches the served
pparams (N2C `GetCurrentPParams`), the block validator and the multi-peer gate, the mempool and the
forge, and σ takes the reward parameters, as upstream's ledger state replaces `curPParams` at each
EPOCH. Before, the snapshot's parameters stayed for ever: preprod raised `maxTxExUnits.mem` to
17.5M at epoch 305, and a node booted from an earlier snapshot judged 17.4M-mem transactions the
network accepted as `ExUnitsTooBigUTxO`. `-Dcardano.bean.ratify.enact=false` is the escape hatch:
only the protocol major follows the monitor and the other parameters stay at the snapshot's. Under
it, and after any boundary the monitor could not tally, a divergence judged under parameters that
may not be the chain's is not a verdict: the gate holds the branch (unjudged) instead of refusing it,
and logs `PPARAMS-UNKNOWN from epoch <e>` once. The linear follow path holds such a block too
(`[rejection] cause=PARAMS_UNKNOWN ... HELD, not a verdict`; it is fetched again). The same mark is
set when a TRUST resume installs no pulser sidecar, when the monitor abandons delivering an
enactment, when a boot has a block validator but no RATIFY monitor, and when the monitor decides a
boundary that tables a parameter change or hard fork on inputs known to mislead it (a DRep tally
FALLBACK, an empty SPO stake distribution, a committee none of whose members has a hot key).

Marks survive a restart in `<db>/pparams-unknown.tsv`: a header `#db magic=<m> genesis=<hash>
anchor=<slot:hash|origin>` and one `<epoch>\t<reason>` line per mark. A file written for another db
(a re-bootstrap into the same directory, a copied db) is ignored and moved to
`pparams-unknown.tsv.stale`. A boot forgets the restored marks its own fold re-derives (after the
snapshot's epoch on a fresh fold, after the settled epoch on a TRUST replay, all from genesis), and
the fold sets again whatever is still unknown. In the running node a mark clears only on a rollback
below its epoch. `/metrics`: `bean_pparams_unknown_from_epoch` (-1 when known),
`bean_pparams_unknown_marks`, `bean_pparams_unknown_held_total`.

What an operator does about a held block: the hold means bean cannot tell whether the block is
valid. Deleting `pparams-unknown.tsv` does NOT adopt it: the same, possibly stale, parameters then
refuse it instead. To adopt anyway, relax the posture that holds it: `BEAN_ENFORCE_VALIDATION=0` or
`--monitor` (the linear follow path), `-Dcardano.bean.multipeer.ledgerGate=monitor` (the multi-peer
gate). The lasting fix is correct parameters: re-bootstrap from a snapshot newer than the epoch in
`bean_pparams_unknown_from_epoch`, into a fresh db directory. On a from-genesis
boot the first block of an epoch is judged under the network's parameters with that boundary's
decided updates, never under the RATIFY monitor's own array. The shadow below still records what the
flag applies and checks it against chain evidence.

At each boundary the shadow records the array the flag would apply (the array the monitor hands its
enact consumer), whether it decodes as the flag's sink decodes it, the positions whose value differs
from the served array (`flip_changes`: what the flip changes today; positions that differ only in
encoding, such as an indefinite against a definite cost-model list, are listed apart as
`encoding_only`), the enacted and expired ids, the enacted roots, the committee, the constitution's
guardrails and the treasury of the boundary's freeze. It then judges every adopted Conway block of
that epoch against that array. Nothing reads its result: the enactment is unchanged (major only
unless the flag is set).

- `-Dcardano.bean.ratify.shadow=false` switches it off (default on). Boot line:
  `RATIFY-ENACT-SHADOW armed: ratify.enact=<flag> served=n2c evidence=... csv=<path>`, or
  `RATIFY-ENACT-SHADOW not armed: <reason>`.
- `-Dcardano.bean.ratify.shadow.csv=<path>` sets the CSV path (default `<db>/ratify-enact-shadow.csv`).
- Chain evidence, per transaction of an adopted block (each block passed the network's own rules):
  - `cost_models` (exact, per language): the shadow's cost models reproduce a Plutus transaction's
    `script_data_hash` for some language set, which confirms those languages. `mismatch` counts only
    when the served cost models reproduce it and the shadow's do not; `unresolved` is neither
    reproducing it. A transaction without redeemers binds no cost model and is not counted.
  - `deposits` (exact, per parameter): Conway stake registrations, DRep registrations and proposals
    (valid transactions) declare exactly `keyDeposit`, `dRepDeposit` and `govActionDeposit`.
  - `bounds` (one-sided): fee at least `minFeeA * size + minFeeB` plus the execution-unit price; size,
    execution units and collateral inputs within their caps. A violation that the served array shares
    is counted as `control` (a probe artefact); without a served array a violation is `unresolved`.
    A too-loose shadow is not seen.
- Only `keyDeposit`, `costModels`, `govActionDeposit` and `dRepDeposit` can be confirmed in the node.
  Every other changed key, including the one-sided ones, is listed as `offline_only` and is
  confirmed only by the offline check.
- Log at each boundary: `RATIFY-ENACT-SHADOW boundary epoch=<e> slot=<s> pparams=<hash> pv=<m.n>
  enacted=<n> expired=<n> flip_changes=<keys|none> offline_only=<keys|none> encoding_only=<keys|none>
  treasury=<t> committee=<hash> constitution=<guardrails|none|unknown> decode=ok`.
- Log when an epoch closes (at the next boundary): `RATIFY-ENACT-SHADOW epoch=<e> verdict=<v>
  cost_models=<v>(match/mismatch/unresolved) deposits=<v>(agree/disagree)
  bounds=<v>(ok/violation/control/unresolved) decode=ok blocks=<n> txs=<n> undecoded_blocks=<n>
  dropped=<n> flip_changes=<keys> uncovered=<keys|none> pparams=<hash> clean_epochs=<n>`, WARNING with
  up to 5 `[ratify-enact-shadow]` examples when it disagrees. A boundary the monitor did not tally
  logs `RATIFY-ENACT-SHADOW epoch=<e> SKIPPED`.
- Epoch verdict: `disagree` if any component disagrees or the array does not decode; else
  `unresolved` if a cost model or a bound was unresolved, or a block of the epoch was dropped or
  undecodable; else `agree` when there is exact evidence (cost models or deposits) AND every changed
  key the node can confirm was confirmed in that epoch (each changed cost-model language by a
  reproduced Plutus hash using it, each changed deposit by a declaration; `uncovered` names the ones
  that were not); else `unobserved`.
- `clean_epochs` is strict: it counts consecutive `agree` epochs. Any other verdict, a skipped
  boundary or a gap in the epochs resets it to 0.
- Metrics (`bean_ratify_enact_shadow_`): `enabled`, `disabled`, `ratify_enact`, `boundaries_total`,
  `skipped_boundaries_total`, `rolled_back_epochs_total`, `decode_failures_total`,
  `epochs_total{verdict}`, `component_epochs_total{component,verdict}`,
  `evidence_total{check,result}`, `clean_epochs`, `last_disagree_epoch`, `last_closed_epoch`,
  `flip_changes_keys`, `flip_change_epochs_total`, `flip_offline_only_epochs_total`,
  `uncovered_epochs_total`, `encoding_only_epochs_total`, `blocks_judged_total`,
  `blocks_skipped_total{reason}`, `dropped_total`, `errors_total`, `queue_depth`, and the cost
  counters `tap_nanos_total` and `boundary_tap_nanos_total` (follow thread),
  `worker_block_nanos_total` and `worker_boundary_nanos_total` (worker). Counters are cumulative:
  read marginal rates between scrapes.
- The worker holds at most 256 blocks. A drop is charged to the epoch whose block was dropped (the
  count is read on the follow thread at each boundary) and leaves that epoch `unresolved`. A
  rollback inside an epoch keeps the evidence of the rolled-back blocks (each passed the rules of the
  node that made it); a rollback below the open epoch discards that epoch, and the re-crossing records
  it again.
- A diagnostic never takes the node down: any throwable in the shadow except a `VirtualMachineError`
  (out of memory, stack overflow, internal error) disables it, logs `RATIFY-ENACT-SHADOW disabled`
  at ERROR with the stack, and sets `disabled 1`. The node carries on; the shadow counts nothing more
  until a restart.
- CSV: one row per epoch (a re-closed epoch, after a rollback or a restart, replaces its row; a file
  with another header is moved to the first free `<name>.N`, never over an earlier backup) with the verdicts, the evidence counts, the hashes,
  `flip_changes`, `flip_changes_columns`, `flip_offline_only`, `flip_encoding_only`, `uncovered`,
  the enacted ids, the treasury, every parameter in its Koios `epoch_params` column (rationals as
  `n/d`, cost models as space-separated coefficients) and the full array as `pparams_cbor`.
- Offline check against Koios (run by an operator, never by the node):
  `make ratify-shadow-check CSV=<db>/ratify-enact-shadow.csv NET=<mainnet|preprod|preview>`
  (`FROM_EPOCH=<e>` skips earlier epochs; `KOIOS_DIR=<dir>` reads saved `epoch_params-<e>.json`, `totals-<e>.json` and `proposal_list.json`
  instead; tests: `make ratify-shadow-check-test`). Per epoch it prints `AGREE`, `DISAGREE` (a
  compared column or the enacted ids differ) or `UNCHECKED` (nothing differs, but a column the flip
  changes was not compared), with the differing columns and every parameter column Koios did not
  return as `unchecked=`. Cost models are matched by language key, never by dict order. Exit 0 all
  agree, 1 a disagreement, 3 an unchecked epoch. The treasury compare is a lead, not a verdict: the
  CSV's treasury is the boundary freeze's.
- Truth source per network. Mainnet, preview, preprod: no Haskell node is wired for an automatic
  comparison; the in-node chain evidence above plus the offline Koios check. magic-164 (Leios):
  Dijkstra blocks are not judged (`blocks_skipped_total{reason="not_conway"}`) and `cardano-cli`
  cannot query a Dijkstra ledger, so only the CSV is checked there; the flag does not apply to a
  from-genesis boot (no served state; boot line `served=none`).
- Cost, measured locally (laptop; `RatifyEnactShadowTest`, mainnet block 12760446, 29 txs, 11
  Plutus, 50 runs, both cost-model sides unresolved, so every language subset was tried): follow
  thread about 7 us per block (copy and enqueue), worker about 5.8 ms per block, about 0.7 ms per
  boundary. Not measured on a live node yet: read the cost counters from the first scrapes.
- **Flip criterion.** `clean_epochs >= 3` (strictly consecutive `agree` epochs); in those epochs
  `dropped_total`, `decode_failures_total`, `skipped_boundaries_total` and `disabled` unchanged and
  every `evidence_total{result=~"mismatch|disagree|violation"}` unchanged; and
  `make ratify-shadow-check` `AGREE` (exit 0) for the same epochs, which also covers every
  `offline_only` key. The flip itself is an owner decision.

## ChainSync per-state timeouts (ZD222, LIVE-FORGE)

Bean bounds the ChainSync waits of a peer it did not configure with upstream's per-state timeouts
(ouroboros-network `Protocol/ChainSync/Codec.hs:55-62`, pin `d6596cfb5`): `StCanAwait` and
`StIntersect` 10 s, `StMustReply` (the wait after the peer said `MsgAwaitReply`) a random 601..911 s,
drawn afresh for each wait. A peer that exceeds its bound loses the connection: it is closed, evicted
and redialed like any dropped peer. This reverses the earlier "unbounded post-AwaitReply wait"
(BEAN-AR-20260818-16; owner decision 2026-11-10). **It changes live peer eviction on the producers.**

- Configured peers (the `--peers` roots and the `--target` relay) keep the unbounded post-AwaitReply
  wait; so does the single-peer follow, which has only the configured peer.
- The hot-to-warm demotion drain of the multi-peer follow is bounded the same way for every peer.
- `-Dcardano.bean.chainsync.timeouts=off` turns all of it off (the kill switch).
- `-Dcardano.bean.chainsync.canAwaitMs` (default 10000), `-Dcardano.bean.chainsync.mustReplyMinMs`
  (601000) and `-Dcardano.bean.chainsync.mustReplyMaxMs` (911000) override the ranges.

## N2C queries before the ledger is bound (ZD82)

The N2C socket is served from stage 3 (so `query tip` works during a long boot), the ledger is bound in
stages 5 to 8. A query that needs the ledger (tags 10, 16, 17, 22, 28, 31, 37, 40, 41 and the
`GetCBOR`-wrapped pool-state and stake-snapshot queries) that arrives earlier is parked and answered
when the boot has bound it; the log says `N2C query parked until ledger-state`. Queries that need no
ledger answer at once. A parked query checks every second (`-Dcardano.bean.n2c.parkSliceMs`, default
1000) that its client connection is still open and gives up, freeing its connection slot, as soon as it
is closed. The mux closes a connection with no traffic in either direction after 300 s, so a parked query
that is not answered by then ends with the connection and the client must retry. A park never outlasts
`-Dcardano.bean.n2c.parkUntilLedgerMs` (default 1800000), after which the query gets the answer it got
before this change; in practice the 300 s idle close comes first.

**Empty pool-distribution answers while unbound.** `query leadership-schedule --current` reads the
set-snapshot pool distribution (N2C `GetPoolDistr2`, parked like the other ledger queries above
until the boot binds the ledger). When the ledger is bound but the stake snapshots are not seeded
yet — or the park times out first — there is no snapshot to serve, so the node answers the
well-formed empty distribution `82 a0 01` (`[{}, 1]`, the same empty form a stock node carries as
its genesis default) instead of closing the connection. `cardano-cli` then fails the leader check
with `LeaderErr StakePoolHasNoStake <poolid>`: on a booting bean node that means "ledger not
bound yet — retry when the node is synced", not "the pool has no stake".

**Supported `cardano-cli` versions.** The served PState/DState are the ledger-core 1.17 shapes
(`cardano-ledger` prototype `9df9f98`: flat params grow by the bare BLS item at index 2, state
rows carry the `[BlsKey, EpochNo]` pair). `cardano-cli` 10.11 and 10.15 decode the tag-8/tag-13
replies bean serves; 11.x cannot decode them (its N2C client no longer speaks the wire version
bean serves — it hangs at the handshake, so treat an 11.x hang as a version mismatch, not a
hung node).

## History retention (`--history-retention`, `--immutable-chunk`)

By default a node keeps the whole settled chain (archival). `--history-retention WINDOW` bounds the
block store: settled blocks older than the window are deleted, so the store stays near a constant
size on a long run (ADR-0020). The node, the follow-only `Main` and `fromGenesisSync` take both
flags.

```
cardano-bean --network preview --snapshot <dir>/ledger/<slot> --db-dir <db> ... \
  --history-retention 2d --immutable-chunk 6h
```

**Retention turns on TRUST ledger checkpoints.** A snapshot node can prune only when a restart
resumes at the settled ledger checkpoint instead of folding the ledger again from the Mithril
snapshot over the stored blocks. So any `--history-retention` other than `none` (`off`, `0`) sets
`-Dcardano.bean.ledger.checkpoint=true -Dcardano.bean.ledger.checkpoint.trust=true` at boot and logs
`📦 history retention: turning on TRUST ledger checkpoints …`. If the operator set either property,
the node keeps that setting and logs `📦 history retention: keeping the operator's ledger-checkpoint
settings …`; with TRUST off it keeps every block above the snapshot and logs `⚠ history retention:
every restart folds the ledger from the snapshot, …`. An archival node (no flag, the default) is
unchanged.

**When pruning starts.** The checkpoint a TRUST restart resumes from must carry the pulser sidecar,
which a node has once it has crossed an epoch boundary while running (preview: up to a day after a
fresh Mithril boot). Until then nothing above the snapshot is pruned.

**Clean stops.** The shutdown writes the η checkpoint, the UTxO overlay and the ledger checkpoint
at one settled block, so a SIGTERM restart resumes. A crash (SIGKILL, OOM) can leave them apart;
then see "A store that no longer reaches its fold point" below.

| Flag | Values | Default |
|---|---|---|
| `--history-retention` | `<n>slots`, `<n>h`, `<n>d`, `<n>mo` (30 days), `<n>epochs`; `none`, `off` or `0` | archival |
| `--immutable-chunk` | `<n>mb`, `<n>gb` (bytes); `<n>slots`, `<n>h`, `<n>d`, `<n>epochs` (span) | `512MB`, also broken at each epoch boundary |

- **What is kept.** The window counts back from the settled tip, the newest block that is `k`
  blocks deep, not from the network tip. The node always keeps the `k` volatile blocks above the
  settled tip (the rollback window). It never deletes at or above the point the next restart
  folds the ledger from (the snapshot, or the last settled ledger checkpoint with TRUST
  checkpoints), nor the settled nonce checkpoint that new peers' header validators start from. Hours, days and months are converted to slots with the
  network's slot length; epochs use the genesis epoch length.
- **Chunks.** The store is a directory of segment files (`<db>/immutable/seg-NNNNNNNN.dat`). The
  pruner deletes whole segments whose last block is below the horizon, so the kept span is the
  window plus up to one chunk. Smaller chunks prune in smaller steps. The chunk flag only sizes
  new segments; segments written before a change keep their size. On preview and preprod the
  default chunk is one epoch (the 512 MB budget is not reached), so a window of `1d` keeps one to
  two days there.
- **When.** The pruner runs at start and then every 5 minutes, also while the node catches up. It
  logs `📦 history retention: keep ~N slots; …` at start and `🧹 pruned N settled block(s) below
  slot S` for each deletion. A Leios node deletes the EB transaction sidecar on the same horizon.
- **Serving.** A pruned node is not archival. ChainSync answers `IntersectNotFound` for a point
  below its oldest kept block and for an origin-only request, BlockFetch answers `NoBlocks` for a
  range that starts there, and N2C clients see the same. Peers and clients whose points fall inside
  the kept span are served as before. A peer that starts from an older Mithril snapshot point needs
  another, archival, peer.
- **No snapshot, no pruning.** A node started without `--snapshot` replays its ledger from block 0
  at every boot, so it keeps the whole chain whatever the window. It logs
  `⚠ history retention: --history-retention has no effect on a node started without --snapshot`.
- **A store that no longer reaches its fold point.** If a restart cannot resume at a ledger
  checkpoint (TRUST off, or the checkpoint is refused) and the blocks above the snapshot were
  pruned, the boot stops with `the ledger folds from slot S at this boot, but the oldest retained
  block (slot T) does not extend the fold base …`. Move the `--db-dir` aside and boot from a fresh
  snapshot.
- **Changing the window.** A restart with a shorter window deletes the extra history at the first
  tick. A longer window does not bring deleted blocks back; the store refills as the chain grows.
- **Disk.** Only the block store is bounded. The UTxO base, the LSM overlay and the checkpoints under
  `--db-dir` scale with the ledger, not with history.

## Raw-base generations (`-Dcardano.bean.snapshot.generations.keep`)

Each rebuild of the raw UTxO base publishes a new `generations/<id>` directory (multi-GB `utxo.dat`).
After a successful open the node keeps the selected generation (`CURRENT`) and the previous one, and
deletes older ones, logging each deletion with its size. `-Dcardano.bean.snapshot.generations.keep=N`
sets how many stay, the selected one included (default 2); a value below 1 disables the deletion. The
selected generation is never deleted; the generations are a rebuildable cache of the source file.

## Checkpoint soak exit codes

The real-db checkpoint soak (`CheckpointDiagnostics.RealDbSoakStatus`, `legacyExitCode()`) reports:
0 CLEAN, 1 DIVERGED (a checkpoint or settled-writer mismatch), 2 SETUP_ERROR, and 3 INCONCLUSIVE: the
checkpoint arm is clean but the settled-writer arm could not compare (its scan budget was used up, or
it wrote no checkpoint). A script treats 3 as "rerun with a larger budget or a longer immutable range",
not as a pass.

## Tx diffusion failures (`bean_n2n_tx_diffuse_failures_total{cause}`)

A `RuntimeException` out of the tx provider ends the connection to that peer (upstream's rethrow
policy) and is counted per exception class in `bean_n2n_tx_diffuse_failures_total{cause}`; the first
failure per peer in each 60 s is logged at WARNING with its stack. A rate on this counter is a
provider bug, not peer churn. `bean_peer_thread_failures_total{thread="tx-diffuse"}` counts the same
events by thread role.

## KES wire-only count (`-Dcardano.bean.kesCanonicalOnly`)

`/metrics` carries `bean_consensus_kes_wire_only_total`: headers whose KES signature verified
over the non-canonical wire body only, not the canonical re-encoding upstream signs.
Such a header is refused, as a stock node refuses it. `-Dcardano.bean.kesCanonicalOnly=false` is
the escape hatch that accepts it again; any other value keeps the refusal.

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

## DebugEpochState on a producer (tag 8 default-refusal)

`GetCBOR(DebugEpochState)` (N2C tag 8, `cardano-cli query leadership-schedule --next`'s epoch
state) is refused on a node running with `--producer` unless `--allow-debug-epoch-state` is
also passed. The gather materialises O(accounts + stake snapshots) while holding the ledger
tracker lock, so serving it stalls block application for its whole duration — a mainnet
fire took ~2.2 s wall before a gate refused it, against an `-Xmx8g` heap holding ~5 GB of
ledger. The refusal is
fail-closed (the query fails with the flag named); a follower serves tag 8 unchanged.

Measure before opting in: boot the same snapshot as a follower (no `--producer`) and fire one
tag-8 query at its socket — the node log carries the heap high-water around the serve. Pass
`--allow-debug-epoch-state` only to take the stall deliberately (never on a block-producing
mainnet node).
