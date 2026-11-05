# Tx-stream ingress: replayable load for the bean node

A replayable transaction-stream importer feeds a dump-CBOR tx stream into a running bean node
through its local socket, for deterministic load/ingress testing without a live tx-generator.

## Tool

`com.zw3rk.bean.node.bench.TxStreamImportMain` (package `load ingress`, new files only;
no existing source touched):

- `TxStreamFrames` — stream framing + era-wrap decision (unit-tested, network-free).
- `TxStreamImportMain` — parses the stream, wraps each bare item as a HardFork `GenTx`
  (`GenTx.wrapInCbor`, era `auto` / `conway` / `dijkstra`), and submits it over N2C
  `LocalTxSubmission` via `NodeToClientSession` — the same responder path `cardano-cli`
  submits through — into the shared `Mempool`.
- Propagation is automatic: the N2N `TxSubmission2` provider (`MempoolTxProvider`) announces
  every admitted mempool entry to peers, so replayed load diffuses like live client traffic.

Run it as a plain java process off the exported classpath (no new Gradle task was registered;
`build.gradle.kts` is untouched):

```bash
gradle :node-app:leiosClasspath   # once; writes node-app/build/leios-classpath.txt
java -cp "$(cat node-app/build/leios-classpath.txt)" --enable-native-access=ALL-UNNAMED \
  com.zw3rk.bean.node.bench.TxStreamImportMain \
  --socket /run/bean/node.socket --magic 764824073 --stream /tmp/txs.framed \
  --framing framed --era auto --rate 20
```

Exit status: `0` all accepted, `1` any rejected (per-tx era + hex reason kept for the first
10), `2` usage/I-O error. `--dry-run` parses and wraps without touching a socket.

## Stream format (spec; no workbench source exists in this repo)

Two framings, both implemented and unit-tested:

- `framed` (default): `u32be length || CBOR` per record. Appendable without parsing CBOR.
- `concat`: raw concatenated CBOR items, split with `CborReader.readRawItem`.

Each item is either an era-wrapped HardFork `GenTx` (`[eraIndex, tx]`, definite 2-array, passed
through untouched) or a bare standalone tx (Conway 4-element, Dijkstra 3-element — wrapped on
the way in). The server re-validates the era at admission (`GenTx.extractStandaloneTx` +
`DijkstraIntake` gate), so a mislabelled item fails closed as `MsgRejectTx`, never as a
mis-admission. Converting tx-generator output to either framing is a separate, unverified step.

## Mixed-cluster load plan

1. **Haskell-driven:** point the workbench tx-generator at the Haskell nodes. Bean receives the
   load over N2N `TxSubmission2` (`MempoolTxConsumer` ingest path). Bean is the device under
   test; Haskell nodes are the load source.
2. **Bean-driven:** point the tx-generator at bean's node socket directly (N2C). Bean is entry
   point and device under test; Haskell peers receive over N2N (`MempoolTxProvider` announce
   path). This exercises bean's admission + diffusion under load.
3. **Replayable:** capture either flow to a stream file and re-enter it with this importer at a
   paced `--rate` for deterministic before/after comparisons.

## Funding compat (`cardano-cli` vs Dijkstra)

Fund the stream's source wallets with `cardano-cli` pinned to the Conway era. `cardano-cli`
cannot touch a Dijkstra ledger: every query dies with `shelleyBasedEraConstraints: Dijkstra is
not yet supported`, and under `2>/dev/null` that failure is silent — it yields clean-looking
zero balances (runbook `leios-darwin2-operations.md` §1). Use `bean-wallet`
(`WalletCliMain`) for balance checks on Dijkstra networks, and only submit Dijkstra-shaped
transactions to a bean node running with the Dijkstra era enabled (`--leios`); otherwise
admission rejects them and the importer reports them per-tx.

## Verification status

- `LocliTraceEmitter` has landed: the Gradle block described here earlier is
  gone. `LocliTraceEmitterTest` is green under Gradle — 7 tests, 0 failures
  (`TEST-...LocliTraceEmitterTest.xml`, 2026-10-30), including
  `envelopeHasFiveKeysAndNoSev` and the byte-for-byte golden test; the
  node-side hookup `LocliTraceHookupTest` is likewise green (5 tests,
  0 failures).
- `TxStreamFramesTest`: 9 tests, 0 failures — RUN under Gradle
  (`:node-app:test --tests ...TxStreamFramesTest`, `BUILD SUCCESSFUL`,
  `TEST-...TxStreamFramesTest.xml`, 2026-10-30). The standalone-launcher
  caveat is retired.
- `TxStreamImportMain --dry-run` on a 2-record framed stream: RUN — printed
  `{"total":2,"preWrapped":1,...,"dryRun":true}`, exit 0.
- Live-generator run (steps 1–2 against a real cluster): NOT-RUN — no cluster in this session.
- Workbench tx-generator dump-format interop: UNVERIFIED ASSUMPTION — no workbench source in
  this repo; the importer defines its own two framings rather than claiming workbench parity.
