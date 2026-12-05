/*
 * Copyright 2026 zw3rk pte. ltd.
 * Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.zw3rk.bean.node;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointResume;
import com.zw3rk.bean.diagnostics.snapshot.SnapshotLedgerStateFactory;
import com.zw3rk.bean.diagnostics.snapshot.SnapshotUtxoStores;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryHandler;
import com.zw3rk.bean.node.bench.StageTimer;
import com.zw3rk.bean.node.localclient.LocalStateQueryDispatcher;
import com.zw3rk.bean.node.relay.ChainDbChainReader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * HC21 replay oracle (DESIGN §5.6-3): past-point LocalStateQuery answers on real chain data must
 * equal the answers the live state gave when it was at the point.
 *
 * <p>Boots the soak's production composition from a Mithril snapshot with the production {@link
 * MultiForkUtxoSink} as the UTxO sink, binds the past-point resolver exactly as the node does
 * ({@link PastPointWiring}), and replays the chunks after the snapshot. The sink settles to a
 * simulated immutable tip {@code k} blocks back (its own apply-path settle, plus an explicit {@code
 * persistUpTo} every 100 blocks as the node's periodic persist), so settled folds pass the held
 * points.
 *
 * <p>At sample points it acquires a session at the new tip and records the live answers there for
 * every served query family (with arguments the replay window touches: the stake credentials and
 * pools its certificates, withdrawals and delegations name, plus a spread of registered ones; the
 * outputs and addresses the sampled block creates), the ledger fingerprint (checkpoint bytes and
 * both stake maps) and the governance point state. Held sessions are re-asked at distances 1, 10,
 * 100 and k-1 blocks, every {@code --check} blocks and at the end; each answer must be byte-equal
 * (SHA-256) to the recorded one. An agreement is <em>discriminating</em> when the live answer at
 * the time of the check differs from the recorded one, i.e. the session had to answer at its point.
 *
 * <p>Spends: after each block, every held session is asked for the inputs that block spent; a
 * session whose point predates an input's creation must answer it absent, every other one must
 * answer the output as it was before the block. The sticky sessions (the first block, and the last
 * block before each epoch boundary, held to the end) also keep a sample of later spends and re-ask
 * them at every check, after settled folds have written those spends (the per-pin undo log, DESIGN
 * §7.1).
 *
 * <p>Diagnostic only; offline. {@code gradle :node-app:pastPointOracle -PoracleArgs="--snapshot
 * <dir> --chunks <dir> --network <net> --out <report.json> --work <dir> [--blocks N] [--sample 50]
 * [--check 200] [--ledger-every 1] [--max-held 12] [--whole-utxo true] [--by-address true]
 * [--heavy-every 10] [--ledger-at-d true]"}. {@code --heavy-every n}: the by-address scan on every
 * n-th sample (sticky sessions always); {@code --ledger-at-d false}: ledger fingerprints only at
 * the day mark and the end (a mainnet fingerprint costs about a minute).
 */
public final class PastPointOracleMain {

  private static final System.Logger LOG = System.getLogger(PastPointOracleMain.class.getName());
  private static final long MAX_LOVELACE = 45_000_000_000_000_000L;
  private static final int SPENT_PER_BLOCK = 24;
  private static final int STICKY_SPENT_CAP = 256;
  private static final int ARG_CREDENTIALS = 64;
  private static final int ARG_POOLS = 32;
  private static final int SPREAD = 16;
  private static final byte[] ERROR_PREFIX = "error: ".getBytes(StandardCharsets.US_ASCII);

  private PastPointOracleMain() {}

  /** Command-line options. */
  record Options(
      Path snapshot,
      Path chunks,
      String network,
      Path out,
      Path work,
      long blocks,
      int sample,
      int check,
      int ledgerEvery,
      int maxHeld,
      boolean wholeUtxo,
      boolean byAddress,
      int heavyEvery,
      boolean ledgerAtD) {
    static Options parse(String[] args) {
      Map<String, String> opt = new LinkedHashMap<>();
      for (int i = 0; i + 1 < args.length; i += 2) {
        opt.put(args[i], args[i + 1]);
      }
      return new Options(
          Path.of(require(opt, "--snapshot")),
          Path.of(require(opt, "--chunks")),
          opt.getOrDefault("--network", "preview"),
          Path.of(require(opt, "--out")),
          Path.of(require(opt, "--work")),
          Long.parseLong(opt.getOrDefault("--blocks", "6000")),
          Integer.parseInt(opt.getOrDefault("--sample", "50")),
          Integer.parseInt(opt.getOrDefault("--check", "200")),
          Integer.parseInt(opt.getOrDefault("--ledger-every", "1")),
          Integer.parseInt(opt.getOrDefault("--max-held", "12")),
          Boolean.parseBoolean(opt.getOrDefault("--whole-utxo", "true")),
          Boolean.parseBoolean(opt.getOrDefault("--by-address", "true")),
          Integer.parseInt(opt.getOrDefault("--heavy-every", "10")),
          Boolean.parseBoolean(opt.getOrDefault("--ledger-at-d", "true")));
    }

    private static String require(Map<String, String> opt, String key) {
      String v = opt.get(key);
      if (v == null) {
        throw new IllegalArgumentException("missing " + key);
      }
      return v;
    }
  }

  public static void main(String[] args) throws Exception {
    Options o = Options.parse(args);
    System.setProperty(LocalStateQueryDispatcher.PAST_POINTS_PROPERTY, "true");
    // The whole UTxO of a testnet exceeds the serving cap (heap/8, at most 256 MB); the oracle
    // compares it, so lift the cap unless the caller set one.
    if (System.getProperty("cardano.bean.n2c.maxWholeUtxoBytes") == null) {
      System.setProperty("cardano.bean.n2c.maxWholeUtxoBytes", "1600000000");
    }
    NativeCrypto.requireLibsodiumEd25519();
    NativeCrypto.installLibsodiumBlake2b();
    System.exit(new PastPointOracleMain.Run(o).run());
  }

  /** An answer as recorded: its digest and size (answers can be hundreds of MB). */
  private record Answer(String digest, long bytes, boolean error) {}

  /** A query asked of a session: its family, the CBOR, and whether it is a heavy scan. */
  private record Query(String family, byte[] cbor, boolean heavy) {}

  /** A spend a sticky session must keep answering: the query and the output before the spend. */
  private record HeldSpend(Query query, Answer expected) {}

  /** Per-family counts and timings. */
  private static final class Family {
    long compared;
    long agreed;
    long discriminating;
    long errorAnswers;
    long pinnedNanos;
    long liveNanos;
    final Set<String> distinctExpected = new LinkedHashSet<>();
  }

  /** A held session and what it must keep answering. */
  private static final class Held {
    final long index;
    final LedgerPoint point;
    final boolean sticky;
    final LocalStateQueryHandler.Acquisition acquisition;
    final List<Query> queries = new ArrayList<>();
    final Map<String, Answer> expected = new LinkedHashMap<>();
    final List<HeldSpend> spends = new ArrayList<>();
    LedgerState.Pin ledgerPin;
    String ledgerFingerprint;
    String govFingerprint;

    Held(long index, LedgerPoint point, boolean sticky, LocalStateQueryHandler.Acquisition a) {
      this.index = index;
      this.point = point;
      this.sticky = sticky;
      this.acquisition = a;
    }
  }

  /** The arguments every sample's queries use (fixed for the run). */
  private record Args(List<Credential> credentials, List<byte[]> pools) {}

  /** One oracle run. */
  static final class Run {
    private final Options o;
    private final Map<String, Family> families = new TreeMap<>();
    private final List<String> disagreements = new ArrayList<>();
    private long ledgerCompared;
    private long ledgerDiscriminating;
    private long govCompared;
    private long settles;
    private long ledgerNanos;
    private long blocks;
    private boolean heavySample;
    private long liveFingerprintBlock = -1;
    private String liveFingerprint;

    private LocalStateQueryDispatcher live;
    private LedgerStateTracker ledger;
    private GovernanceTracker governance;
    private Args args;
    private byte[] emptyUtxoAnswer;

    Run(Options o) {
      this.o = o;
    }

    int run() throws Exception {
      Path ledgerDir = ledgerDir(o.snapshot());
      byte[] stateBytes = Files.readAllBytes(ledgerDir.resolve("state"));
      LedgerPoint base = SnapshotLoader.loadChainPoint(stateBytes);
      EpochSchedule epochs = EpochSchedule.forNetwork(o.network());
      NetworkTarget target = NetworkTarget.resolve(o.network());
      int networkId = target.magic() == 764824073L ? 1 : 0;
      int k = target.magic() == 2L ? 432 : 2160; // preview 432, preprod and mainnet 2160
      ProtocolParams pparams = SnapshotLoader.loadProtocolParams(stateBytes);
      List<Path> chunkFiles = chunkFiles(o.chunks());
      Map<String, Object> report = new LinkedHashMap<>();
      report.put("network", o.network());
      report.put("k", k);
      report.put("base", base.toString());
      report.put("options", o.toString());
      report.put(
          "jvm", System.getProperty("java.vm.name") + " " + System.getProperty("java.version"));
      Files.createDirectories(o.work());
      Path overlay = Files.createTempDirectory(o.work(), "overlay-");
      Path chainTmp = Files.createTempDirectory(o.work(), "chain-");
      Touched touched = prescan(chunkFiles, base, o.blocks());
      SnapshotUtxoStores.Stores stores =
          SnapshotUtxoStores.build(
              overlay,
              o.work().resolve("utxo"),
              ledgerDir.resolve("tables"),
              networkId,
              null,
              base,
              base,
              new SnapshotUtxoStores.RawBaseFactory() {
                @Override
                public RawUtxoStore fromTables(Path tablesFile, int id, Path dir)
                    throws IOException {
                  return com.zw3rk.bean.node.localclient.RawUtxoBootstrap.fromTables(
                      tablesFile, id, dir);
                }

                @Override
                public RawUtxoStore fromGenesis(Path g, Path dir) {
                  throw new UnsupportedOperationException("tables-backed");
                }
              });
      try (ChainDb chainDb = new ChainDb(new ImmutableDb(chainTmp.resolve("immutable")), 2160)) {
        // The chain store holds the snapshot's own block, as on a node booted from the snapshot:
        // the live tip before the first replayed block is the base, not Origin.
        boolean baseSeeded =
            seedBaseBlock(chainDb, List.of(o.snapshot().resolve("immutable"), o.chunks()), base);
        report.put("baseBlockSeeded", baseSeeded ? "real block" : "no");
        LiveUtxo utxo = stores.snapshotUtxo();
        SnapshotUtxoLsm lsm = (SnapshotUtxoLsm) utxo;
        // The simulated immutable tip k blocks back: the sink's own apply path settles to it, as
        // on the node (FoldSinkStage passes the chain store's immutable tip).
        AtomicLong immutableTip = new AtomicLong(Long.MIN_VALUE);
        MultiForkUtxoSink multiFork =
            new MultiForkUtxoSink(
                new com.zw3rk.bean.storage.MultiForkUtxo(lsm.settledBacking(), "main"),
                "main",
                lsm,
                lsm.currentPoint() != null ? lsm.currentPoint() : base,
                immutableTip::get);
        ledger =
            SnapshotLedgerStateFactory.build(
                stateBytes,
                utxo,
                o.network(),
                true,
                Optional.<SnapshotLedgerStateFactory.GenesisBootstrap>empty(),
                Optional.<LedgerCheckpointResume.Validated>empty(),
                20L,
                MAX_LOVELACE,
                2160);
        ledger
            .ledgerState()
            .seedPendingTreasuryDonation(SnapshotGovStateLoader.loadUtxosDonation(stateBytes));
        com.zw3rk.bean.storage.CollateralFeeStore fees =
            com.zw3rk.bean.storage.CollateralFeeStore.inMemory();
        BlockValidator validator = new BlockValidator(utxo.liveView(), pparams, networkId, false);
        validator.setSlotTime(SlotTime.forNetwork(o.network()));
        validator.setEpochOfSlot(epochs::epochOf);
        validator.setTreasury(ledger::treasuryInEpoch);
        validator.setRewardAccounts(ledger);
        validator.setValidationCertStateSource(ledger::certStateForValidation);
        validator.setPoolVrfKeyHashSource(ledger::poolVrfKeyHashOwner);
        validator.setTickedLedger(ledger);
        ReplayGovernance.Wiring governed =
            ReplayGovernance.snapshotBoot(
                stateBytes, utxo, multiFork, chainDb, o.network(), base, ledger, fees, validator);
        governance = governed.governance();
        validator.setCommitteeSource(governed.committeeSource());
        validator.setGovStateSource(governance::govState);
        var served = governed.served();
        GovernanceBoot.bindLiveLedgerIntoQueries(
            served, null, ledger, governance, networkId, stateBytes, MAX_LOVELACE, null);
        java.util.function.Supplier<Era> era =
            () ->
                chainDb.tip().flatMap(b -> BlockHeader.decode(b.header()).era()).orElse(Era.CONWAY);
        live = new LocalStateQueryDispatcher(target.magic(), served, era);
        LocalStateQueryDispatcher pinned =
            new LocalStateQueryDispatcher(target.magic(), served, era);
        PastPointWiring.bind(
            pinned,
            served,
            new ChainDbChainReader(chainDb),
            ledger,
            governance,
            multiFork,
            chainDb,
            null,
            k,
            null);
        args = arguments(touched, ledger);
        report.put("argCredentials", args.credentials().size());
        report.put("argCredentialsTouched", Math.min(touched.credentials.size(), ARG_CREDENTIALS));
        report.put("argPools", args.pools().size());
        report.put("argPoolsTouched", Math.min(touched.pools.size(), ARG_POOLS));

        ArrayDeque<Held> rotating = new ArrayDeque<>();
        List<Held> sticky = new ArrayList<>();
        List<LedgerPoint> points = new ArrayList<>();
        List<Transaction.Input> lastProduced = List.of();
        List<byte[]> lastAddresses = List.of();
        Map<String, Long> createdAt = new HashMap<>(); // txIn -> block index of its creation
        long sampleNo = 0;
        boolean started = false;
        // The anchor: the snapshot's own state, recorded before the first block and acquired as
        // SpecificPoint(base) after it (the journal's anchor, the oldest acquirable point).
        Recorded atBase = null;
        long prevEpoch = epochs.epochOf(base.slot());
        List<Long> boundaries = new ArrayList<>();
        long t0 = System.nanoTime();
        outer:
        for (Path chunk : chunkFiles) {
          for (ImmutableChunk.Block block : ImmutableChunk.blocks(Files.readAllBytes(chunk))) {
            BlockView view = BlockView.decode(block.raw());
            if (!view.isConway()) {
              continue;
            }
            if (!started) {
              if (!Arrays.equals(view.header().prevHash(), base.hash())) {
                continue;
              }
              started = true;
              if (!baseSeeded) {
                // The base block is not on disk (it ends the chunk before the replay's first):
                // store a stand-in with the base's exact point and block number (the first
                // block's parent), carrying the first block's header only for its era.
                baseSeeded = seedStandInBase(chainDb, view, base);
                report.put(
                    "baseBlockSeeded",
                    baseSeeded ? "stand-in (exact point and block number)" : "no");
              }
              atBase = baseSeeded ? record(era.get(), List.of(), List.of(), true, true) : null;
            }
            long slot = view.header().slot();
            long epoch = epochs.epochOf(slot);
            boolean boundary = epoch != prevEpoch;
            prevEpoch = epoch;
            if (boundary && blocks > 0) {
              // The last block before the boundary: held to the end, across the boundary's
              // reward, snapshot, pparams and governance changes and the settles past it.
              boundaries.add(blocks + 1);
              Held h =
                  sample(
                      pinned,
                      blocks,
                      points.get(points.size() - 1),
                      true,
                      era.get(),
                      lastProduced,
                      lastAddresses,
                      true);
              sticky.add(h);
            }
            byte[] hash = view.headerHash();
            ConwayBlockBody body = ConwayBlockBody.decode(view.bodySegments());
            List<Transaction> txs = new ArrayList<>();
            for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
              if (bt.decoded() && bt.valid()) {
                txs.add(bt.tx());
              }
            }
            // The inputs this block spends, and their live answers before it: afterwards every
            // held session must still answer them as at its point.
            List<Transaction.Input> spent = new ArrayList<>();
            for (Transaction tx : txs) {
              for (Transaction.Input in : tx.inputs()) {
                if (spent.size() < SPENT_PER_BLOCK) {
                  spent.add(in);
                }
              }
            }
            int eraIndex = eraIndex(era.get());
            List<Query> spentQueries = new ArrayList<>();
            List<Answer> before = new ArrayList<>();
            List<Long> created = new ArrayList<>();
            if (!rotating.isEmpty() || !sticky.isEmpty()) {
              for (Transaction.Input in : spent) {
                Query q =
                    new Query("GetUTxOByTxIn(spent)", utxoQuery(eraIndex, List.of(in)), false);
                spentQueries.add(q);
                before.add(answerOf(answerSafely(live, q.cbor())));
                created.add(createdAt.get(key(in)));
              }
            }
            validator.judgeBlockBodySize(view, new Point(slot, hash));
            // The chain store keeps ChainSync's ns8 form ([telescope index, #6.24(header)]), as
            // the node stores it, so the era of a stored header decodes as on the node.
            int telescope = Era.forBlockArm(view.eraIndex()).map(Era::telescopeIndex).orElse(6);
            byte[] ns8 =
                new CborWriter()
                    .writeArrayHeader(2)
                    .writeUInt(telescope)
                    .writeCborInCbor(view.headerCbor())
                    .toByteArray();
            LedgerPoint p = new LedgerPoint(slot, hash);
            points.add(p);
            if (points.size() > k + 1) {
              immutableTip.set(points.get(points.size() - 1 - k).slot());
            }
            NodeFollower.adoptDecodedBlock(
                chainDb,
                governed.sink(),
                null,
                validator,
                ns8,
                new NodeFollower.DecodedBlock(view, body),
                StageTimer.NOOP);
            blocks++;
            if (blocks == 1 && atBase != null) {
              sticky.add(acquire(pinned, 0, base, true, atBase));
            }
            Answer absent = answerOf(emptyUtxo(eraIndex));
            for (int i = 0; i < spentQueries.size(); i++) {
              Query q = spentQueries.get(i);
              Answer liveNow = answerOf(answerSafely(live, q.cbor()));
              for (Held h : all(rotating, sticky)) {
                Answer expected =
                    created.get(i) != null && created.get(i) > h.index ? absent : before.get(i);
                ask(h, q, expected, liveNow);
                if (h.sticky && h.spends.size() < STICKY_SPENT_CAP && !expected.equals(absent)) {
                  h.spends.add(new HeldSpend(q, expected));
                }
              }
            }
            List<Transaction.Input> produced = new ArrayList<>();
            List<byte[]> addresses = new ArrayList<>();
            Set<String> seenAddresses = new LinkedHashSet<>();
            for (Transaction tx : txs) {
              for (int ix = 0; ix < tx.outputs().size(); ix++) {
                Transaction.Input in = new Transaction.Input(tx.txId(), ix);
                createdAt.put(key(in), blocks);
                if (produced.size() < 16) {
                  produced.add(in);
                }
                byte[] addr = tx.outputs().get(ix).address();
                if (addresses.size() < 4 && seenAddresses.add(HexFormat.of().formatHex(addr))) {
                  addresses.add(addr);
                }
              }
            }
            lastProduced = produced;
            lastAddresses = addresses;
            if (blocks % 100 == 0 && immutableTip.get() != Long.MIN_VALUE) {
              multiFork.persistUpTo(immutableTip.get()); // the node's periodic persist
              settles++;
            }
            if (boundary) {
              LOG.log(
                  System.Logger.Level.INFO,
                  "oracle epoch boundary " + epoch + " at block " + blocks);
            }
            if (blocks == 1 || blocks % o.sample() == 0 || boundary) {
              sampleNo++;
              boolean withLedger =
                  blocks == 1 || boundary || (sampleNo % Math.max(1, o.ledgerEvery()) == 0);
              boolean stick = blocks == 1;
              heavySample = sampleNo % Math.max(1, o.heavyEvery()) == 0;
              Held h = sample(pinned, blocks, p, withLedger, era.get(), produced, addresses, stick);
              if (stick) {
                sticky.add(h);
              } else {
                rotating.addLast(h);
                while (rotating.size() > o.maxHeld()) {
                  release(rotating.removeFirst());
                }
              }
            }
            for (Held h : all(rotating, sticky)) {
              long d = blocks - h.index;
              if (d == 1 || d == 10 || d == 100 || d == k - 1) {
                check(h, o.ledgerAtD(), true, "d=" + d);
              }
            }
            if (blocks % o.check() == 0) {
              for (Held h : all(rotating, sticky)) {
                check(h, false, false, "periodic");
              }
              progress(report, slot);
            }
            if (blocks == 4320) {
              Held day = sticky.get(0);
              check(day, true, true, "day");
              report.put("pinHeld4320Blocks", pinCost(multiFork, day));
            }
            if (blocks >= o.blocks()) {
              break outer;
            }
          }
        }
        for (Held h : all(rotating, sticky)) {
          check(h, true, true, "final");
        }
        if (!sticky.isEmpty()) {
          report.put("pinHeldToEnd", pinCost(multiFork, sticky.get(0)));
          report.put("pinHeldToEndBlocks", blocks - sticky.get(0).index);
        }
        report.put("boundariesAtBlock", boundaries);
        report.put("blocks", blocks);
        report.put("wallSeconds", (System.nanoTime() - t0) / 1e9);
        fill(report);
        Files.writeString(o.out(), com.zw3rk.bean.node.bench.Json.write(report) + "\n");
        LOG.log(
            System.Logger.Level.INFO,
            "wrote " + o.out() + ": " + disagreements.size() + " disagreements");
        for (Held h : all(rotating, sticky)) {
          release(h);
        }
        long compared = families.values().stream().mapToLong(f -> f.compared).sum();
        return disagreements.isEmpty() && compared > 0 ? 0 : 1;
      } finally {
        stores.close();
      }
    }

    private void progress(Map<String, Object> report, long slot) throws IOException {
      long compared = families.values().stream().mapToLong(f -> f.compared).sum();
      LOG.log(
          System.Logger.Level.INFO,
          "oracle blocks "
              + blocks
              + " slot "
              + slot
              + " compared "
              + compared
              + " ledger "
              + ledgerCompared
              + " settles "
              + settles
              + " disagreed "
              + disagreements.size());
      Map<String, Object> partial = new LinkedHashMap<>(report);
      partial.put("partialAtBlock", blocks);
      fill(partial);
      Files.writeString(
          o.out().resolveSibling(o.out().getFileName() + ".partial"),
          com.zw3rk.bean.node.bench.Json.write(partial) + "\n");
    }

    private void fill(Map<String, Object> report) {
      Map<String, Object> fam = new LinkedHashMap<>();
      families.forEach(
          (name, f) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("compared", f.compared);
            m.put("agreed", f.agreed);
            m.put("disagreed", f.compared - f.agreed);
            m.put("discriminating", f.discriminating);
            m.put("errorAnswers", f.errorAnswers);
            m.put("distinctRecordedAnswers", f.distinctExpected.size());
            m.put("pinnedMsTotal", f.pinnedNanos / 1e6);
            m.put("liveMsTotal", f.liveNanos / 1e6);
            fam.put(name, m);
          });
      report.put("families", fam);
      report.put("ledgerFingerprintsCompared", ledgerCompared);
      report.put("ledgerFingerprintsDiscriminating", ledgerDiscriminating);
      report.put("ledgerFingerprintMsTotal", ledgerNanos / 1e6);
      report.put("governancePointStatesCompared", govCompared);
      report.put("settles", settles);
      report.put("disagreements", disagreements.size());
      report.put(
          "disagreementDetails", disagreements.subList(0, Math.min(50, disagreements.size())));
    }

    /** What the live state answers now, recorded for a session to be acquired at its point. */
    private record Recorded(
        List<Query> queries,
        Map<String, Answer> expected,
        String ledgerFingerprint,
        String govFingerprint) {}

    /** Record the live answers (the live state must be at the point the session will name). */
    private Recorded record(
        Era era,
        List<Transaction.Input> produced,
        List<byte[]> addresses,
        boolean withLedger,
        boolean whole) {
      boolean byAddress = whole || heavySample;
      List<Query> qs = queries(eraIndex(era), produced, addresses, whole, byAddress);
      Map<String, Answer> expected = new LinkedHashMap<>();
      for (Query q : qs) {
        expected.put(q.family(), answerOf(answerSafely(live, q.cbor())));
      }
      String fp = null;
      if (withLedger) {
        long t = System.nanoTime();
        synchronized (ledger) {
          fp = fingerprint(ledger.ledgerState());
        }
        ledgerNanos += System.nanoTime() - t;
      }
      String gov =
          govFingerprint(
              new GovernanceTracker.PointState(
                  governance.govState(), governance.delegationState()));
      return new Recorded(qs, expected, fp, gov);
    }

    /** Acquire a session at {@code p} and hold it with {@code r} as what it must answer. */
    private Held acquire(
        LocalStateQueryDispatcher pinned, long index, LedgerPoint p, boolean sticky, Recorded r) {
      int pinsBefore = ledger.pinCountLockFree();
      LocalStateQueryHandler.Acquisition a =
          pinned.acquireSession(
              new CborWriter()
                  .writeArrayHeader(2)
                  .writeUInt(p.slot())
                  .writeBytes(p.hash())
                  .toByteArray(),
              false);
      if (a.outcome() != LocalStateQueryHandler.AcquireOutcome.ACQUIRED) {
        throw new IllegalStateException("could not acquire " + p + ": " + a.outcome());
      }
      if (ledger.pinCountLockFree() <= pinsBefore) {
        // F4: a target the UTxO cannot pin is answered by the tip-only path, which holds no pin;
        // comparing it would compare the live state with itself.
        throw new IllegalStateException(
            "the acquire of " + p + " took the tip-only fallback, not a past-point session");
      }
      Held h = new Held(index, p, sticky, a);
      h.queries.addAll(r.queries());
      h.expected.putAll(r.expected());
      h.govFingerprint = r.govFingerprint();
      if (r.ledgerFingerprint() != null) {
        h.ledgerPin = ledger.pinAt(p).orElseThrow();
        h.ledgerFingerprint = r.ledgerFingerprint();
      }
      return h;
    }

    private Held sample(
        LocalStateQueryDispatcher pinned,
        long index,
        LedgerPoint p,
        boolean withLedger,
        Era era,
        List<Transaction.Input> produced,
        List<byte[]> addresses,
        boolean sticky) {
      return acquire(
          pinned, index, p, sticky, record(era, produced, addresses, withLedger, sticky));
    }

    private void check(Held h, boolean withLedger, boolean heavy, String when) {
      for (Query q : h.queries) {
        if (q.heavy() && !heavy) {
          continue;
        }
        ask(h, q, h.expected.get(q.family()), answerOf(answerSafely(live, q.cbor())));
      }
      for (HeldSpend s : h.spends) {
        ask(h, s.query(), s.expected(), answerOf(answerSafely(live, s.query().cbor())));
      }
      if (withLedger && h.ledgerPin != null) {
        long t = System.nanoTime();
        String now = ledger.readAt(h.ledgerPin, PastPointOracleMain::fingerprint);
        if (liveFingerprintBlock != blocks) {
          synchronized (ledger) {
            liveFingerprint = fingerprint(ledger.ledgerState());
          }
          liveFingerprintBlock = blocks;
        }
        String liveNow = liveFingerprint;
        ledgerNanos += System.nanoTime() - t;
        ledgerCompared++;
        if (!liveNow.equals(h.ledgerFingerprint)) {
          ledgerDiscriminating++;
        }
        if (!now.equals(h.ledgerFingerprint)) {
          disagreements.add(
              "ledger fingerprint at "
                  + h.point
                  + " (block "
                  + h.index
                  + ", "
                  + when
                  + ", block "
                  + blocks
                  + ")");
        }
      }
      Optional<GovernanceTracker.PointState> g = governance.pointState(h.point);
      if (g.isPresent()) {
        govCompared++;
        if (!govFingerprint(g.get()).equals(h.govFingerprint)) {
          disagreements.add(
              "governance point state at " + h.point + " (block " + h.index + ", " + when + ")");
        }
      }
    }

    private void ask(Held h, Query q, Answer expected, Answer liveNow) {
      Family f = families.computeIfAbsent(q.family(), x -> new Family());
      long t = System.nanoTime();
      Answer actual = answerOf(answerSafely(h.acquisition.session(), q.cbor()));
      f.pinnedNanos += System.nanoTime() - t;
      f.compared++;
      if (f.distinctExpected.size() < 10_000) {
        f.distinctExpected.add(expected.digest());
      }
      if (!liveNow.equals(expected)) {
        f.discriminating++;
      }
      if (expected.error()) {
        f.errorAnswers++; // an agreement on an error proves nothing: reported per family
      }
      if (actual.equals(expected)) {
        f.agreed++;
        return;
      }
      disagreements.add(
          q.family()
              + " at "
              + h.point
              + " (block "
              + h.index
              + ", asked at block "
              + blocks
              + "): expected "
              + expected
              + " got "
              + actual);
    }

    private Answer answerOf(byte[] answer) {
      boolean error =
          answer.length >= ERROR_PREFIX.length
              && Arrays.equals(
                  answer, 0, ERROR_PREFIX.length, ERROR_PREFIX, 0, ERROR_PREFIX.length);
      return new Answer(sha256(answer), answer.length, error);
    }

    private byte[] emptyUtxo(int eraIndex) {
      if (emptyUtxoAnswer == null) {
        // The live envelope of an absent input: an all-zero transaction id never exists.
        emptyUtxoAnswer =
            live.answer(utxoQuery(eraIndex, List.of(new Transaction.Input(new byte[32], 0))));
      }
      return emptyUtxoAnswer;
    }

    private List<Query> queries(
        int era,
        List<Transaction.Input> produced,
        List<byte[]> addresses,
        boolean whole,
        boolean byAddressToo) {
      List<Query> q = new ArrayList<>();
      q.add(new Query("GetSystemStart", top(1), false));
      q.add(new Query("GetChainBlockNo", top(2), false));
      q.add(new Query("GetChainPoint", top(3), false));
      q.add(new Query("GetInterpreter", hardFork(0), false));
      q.add(new Query("GetCurrentEra", hardFork(1), false));
      q.add(new Query("GetLedgerTip", blockQuery(era, conway(0, null)), false));
      q.add(new Query("GetEpochNo", blockQuery(era, conway(1, null)), false));
      q.add(new Query("GetCurrentPParams", blockQuery(era, conway(3, null)), false));
      q.add(new Query("GetGenesisConfig", blockQuery(era, conway(11, null)), false));
      q.add(new Query("GetStakePools", blockQuery(era, conway(16, null)), false));
      q.add(new Query("GetStakeDistribution2", blockQuery(era, conway(37, null)), false));
      byte[] creds = credentialSet(args.credentials());
      byte[] pools = poolSet(args.pools());
      q.add(
          new Query(
              "GetFilteredDelegationsAndRewardAccounts",
              blockQuery(era, conway(10, creds)),
              false));
      q.add(new Query("GetStakeDelegDeposits", blockQuery(era, conway(22, creds)), false));
      q.add(new Query("GetFilteredVoteDelegatees", blockQuery(era, conway(28, creds)), false));
      q.add(new Query("GetStakePoolParams", blockQuery(era, conway(17, pools)), false));
      q.add(new Query("GetProposals", blockQuery(era, conway(31, emptyArray())), false));
      byte[] justPools = new CborWriter().writeArrayHeader(1).writeEncoded(pools).toByteArray();
      q.add(new Query("GetPoolState", blockQuery(era, getCbor(19, justPools)), false));
      q.add(new Query("GetStakeSnapshots", blockQuery(era, getCbor(20, justPools)), false));
      q.add(new Query("DebugChainDepState", blockQuery(era, getCbor(13, null)), false));
      if (!produced.isEmpty()) {
        q.add(new Query("GetUTxOByTxIn", blockQuery(era, conway(15, txInSet(produced))), false));
      }
      if (o.byAddress() && byAddressToo && !addresses.isEmpty()) {
        CborWriter w = new CborWriter().writeArrayHeader(addresses.size());
        for (byte[] a : addresses) {
          w.writeBytes(a);
        }
        q.add(new Query("GetUTxOByAddress", blockQuery(era, conway(6, w.toByteArray())), true));
      }
      if (o.wholeUtxo() && whole) {
        q.add(new Query("GetUTxOWhole", blockQuery(era, conway(7, null)), true));
      }
      return q;
    }

    private Map<String, Object> pinCost(MultiForkUtxoSink utxo, Held day) {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("ledgerPinHeldEntries", day.ledgerPin == null ? -1 : day.ledgerPin.heldEntries());
      m.put("ledgerPins", ledger.ledgerState().pinCount());
      m.put("utxoPins", utxo.pinCount());
      m.put("utxoPinLogEntries", utxo.pinLogEntries());
      m.put("utxoPinLogBytes", utxo.pinLogBytes());
      System.gc();
      m.put(
          "heapUsedAfterGc",
          java.lang.management.ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed());
      return m;
    }

    private void release(Held h) {
      h.acquisition.release().run();
      if (h.ledgerPin != null) {
        ledger.releasePin(h.ledgerPin);
      }
    }
  }

  // ---- arguments ------------------------------------------------------------------------------

  /** The credentials and pools the replay window's transactions name, in first-seen order. */
  private static final class Touched {
    final Map<String, Credential> credentials = new LinkedHashMap<>();
    final Map<String, byte[]> pools = new LinkedHashMap<>();

    void credential(Credential c) {
      credentials.putIfAbsent((c.isScript() ? "s" : "k") + HexFormat.of().formatHex(c.hash()), c);
    }

    void pool(byte[] id) {
      pools.putIfAbsent(HexFormat.of().formatHex(id), id);
    }
  }

  /** Decode the replay window once and collect the credentials and pools it touches. */
  private static Touched prescan(List<Path> chunkFiles, LedgerPoint base, long maxBlocks)
      throws IOException {
    Touched t = new Touched();
    boolean started = false;
    long n = 0;
    for (Path chunk : chunkFiles) {
      for (ImmutableChunk.Block block : ImmutableChunk.blocks(Files.readAllBytes(chunk))) {
        BlockView view = BlockView.decode(block.raw());
        if (!view.isConway()) {
          continue;
        }
        if (!started) {
          if (!Arrays.equals(view.header().prevHash(), base.hash())) {
            continue;
          }
          started = true;
        }
        ConwayBlockBody body = ConwayBlockBody.decode(view.bodySegments());
        for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
          if (!bt.decoded() || !bt.valid()) {
            continue;
          }
          Transaction tx = bt.tx();
          for (Transaction.Withdrawal w : tx.withdrawalEntries()) {
            byte[] ra = w.rewardAccount();
            if (ra.length == 29) {
              t.credential(new Credential((ra[0] & 0x10) != 0, Arrays.copyOfRange(ra, 1, 29)));
            }
          }
          if (tx.certificates() != null) {
            for (Cert c : tx.certificates().certs()) {
              touch(t, c);
            }
          }
        }
        if (++n >= maxBlocks) {
          return t;
        }
      }
    }
    return t;
  }

  private static void touch(Touched t, Cert c) {
    switch (c) {
      case Cert.RegStaking r -> t.credential(r.stake());
      case Cert.UnRegStaking r -> t.credential(r.stake());
      case Cert.DelegStaking d -> {
        t.credential(d.stake());
        delegatee(t, d.delegatee());
      }
      case Cert.RegDeleg d -> {
        t.credential(d.stake());
        delegatee(t, d.delegatee());
      }
      case Cert.PoolRegister p -> t.pool(p.poolId());
      case Cert.PoolRetire p -> t.pool(p.poolId());
      default -> {}
    }
  }

  private static void delegatee(Touched t, Cert.Delegatee d) {
    switch (d) {
      case Cert.Delegatee.Stake s -> t.pool(s.poolId());
      case Cert.Delegatee.StakeVote s -> t.pool(s.poolId());
      default -> {}
    }
  }

  /** Touched credentials and pools (capped) plus an even spread of registered ones. */
  private static Args arguments(Touched t, LedgerStateTracker ledger) {
    Map<String, Credential> creds = new LinkedHashMap<>();
    t.credentials.entrySet().stream()
        .limit(ARG_CREDENTIALS)
        .forEach(e -> creds.put(e.getKey(), e.getValue()));
    Map<String, byte[]> pools = new LinkedHashMap<>();
    t.pools.entrySet().stream().limit(ARG_POOLS).forEach(e -> pools.put(e.getKey(), e.getValue()));
    List<Credential> registered;
    List<String> poolIds;
    synchronized (ledger) {
      registered = new ArrayList<>(ledger.ledgerState().registeredStakeCredentials());
      poolIds = new ArrayList<>(ledger.ledgerState().registeredPoolIds());
    }
    registered.sort(Credential.LEDGER_ORDER);
    poolIds.sort(Comparator.naturalOrder());
    for (int i = 0; i < SPREAD && !registered.isEmpty(); i++) {
      Credential c = registered.get((int) ((long) i * registered.size() / SPREAD));
      creds.putIfAbsent((c.isScript() ? "s" : "k") + HexFormat.of().formatHex(c.hash()), c);
    }
    for (int i = 0; i < SPREAD && !poolIds.isEmpty(); i++) {
      String id = poolIds.get((int) ((long) i * poolIds.size() / SPREAD));
      pools.putIfAbsent(id, HexFormat.of().parseHex(id));
    }
    List<Credential> sortedCreds = new ArrayList<>(creds.values());
    sortedCreds.sort(Credential.LEDGER_ORDER);
    List<byte[]> sortedPools = new ArrayList<>(new TreeMap<>(pools).values());
    return new Args(sortedCreds, sortedPools);
  }

  // ---- fingerprints ---------------------------------------------------------------------------

  /** The checkpoint bytes and both stake maps the checkpoint omits, as one digest. */
  static String fingerprint(LedgerState s) {
    MessageDigest d = digest();
    d.update(LedgerStateCheckpointCodec.encode(s.snapshot()));
    List<Map.Entry<Credential, Long>> byCredential =
        new ArrayList<>(s.incrementalStakeByCredential().entrySet());
    byCredential.sort(Map.Entry.comparingByKey(Credential.LEDGER_ORDER));
    for (Map.Entry<Credential, Long> e : byCredential) {
      d.update((byte) (e.getKey().isScript() ? 1 : 0));
      d.update(e.getKey().hash());
      d.update(Long.toString(e.getValue()).getBytes(StandardCharsets.US_ASCII));
      d.update((byte) ';');
    }
    TreeMap<String, Long> byPointer = new TreeMap<>();
    s.incrementalStakeByPointer().forEach((ptr, v) -> byPointer.put(String.valueOf(ptr), v));
    d.update(byPointer.toString().getBytes(StandardCharsets.UTF_8));
    return HexFormat.of().formatHex(d.digest());
  }

  private static String govFingerprint(GovernanceTracker.PointState g) {
    return sha256(GovStateCheckpointCodec.encode(g.govState(), g.delegationState()));
  }

  private static String sha256(byte[] bytes) {
    MessageDigest d = digest();
    return HexFormat.of().formatHex(d.digest(bytes));
  }

  private static MessageDigest digest() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /** A session's answer, or the failure's class and message as the answer (compared as bytes). */
  private static byte[] answerSafely(LocalStateQueryDispatcher live, byte[] q) {
    try {
      return live.answer(q);
    } catch (RuntimeException e) {
      return ("error: " + e.getClass().getName() + ": " + e.getMessage())
          .getBytes(StandardCharsets.UTF_8);
    }
  }

  /** As {@link #answerSafely(LocalStateQueryDispatcher, byte[])}, for a held session. */
  private static byte[] answerSafely(LocalStateQueryHandler session, byte[] q) {
    try {
      return session.answer(q);
    } catch (RuntimeException e) {
      return ("error: " + e.getClass().getName() + ": " + e.getMessage())
          .getBytes(StandardCharsets.UTF_8);
    }
  }

  // ---- query encoders -------------------------------------------------------------------------

  private static byte[] top(int tag) {
    return new CborWriter().writeArrayHeader(1).writeUInt(tag).toByteArray();
  }

  /** {@code [0, [2, [tag]]]}: a QueryHardFork query. */
  private static byte[] hardFork(int tag) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(2)
        .writeArrayHeader(1)
        .writeUInt(tag)
        .toByteArray();
  }

  /** {@code [tag]} or {@code [tag, arg]}: a Shelley-based era query. */
  private static byte[] conway(int tag, byte[] arg) {
    CborWriter w = new CborWriter().writeArrayHeader(arg == null ? 1 : 2).writeUInt(tag);
    if (arg != null) {
      w.writeEncoded(arg);
    }
    return w.toByteArray();
  }

  /** {@code [9, [tag]]} or {@code [9, [tag, arg]]}: a GetCBOR-wrapped era query. */
  private static byte[] getCbor(int tag, byte[] arg) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeEncoded(conway(tag, arg))
        .toByteArray();
  }

  /** {@code [0, [0, [era, inner]]]}: a BlockQuery, QueryIfCurrent, in {@code era}. */
  private static byte[] blockQuery(int era, byte[] inner) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(era)
        .writeEncoded(inner)
        .toByteArray();
  }

  private static byte[] utxoQuery(int era, List<Transaction.Input> ins) {
    return blockQuery(era, conway(15, txInSet(ins)));
  }

  private static byte[] txInSet(List<Transaction.Input> ins) {
    CborWriter w = new CborWriter().writeArrayHeader(ins.size());
    for (Transaction.Input in : ins) {
      w.writeArrayHeader(2).writeBytes(in.txId()).writeUInt(in.index());
    }
    return w.toByteArray();
  }

  private static byte[] credentialSet(List<Credential> creds) {
    CborWriter w = new CborWriter().writeTag(258).writeArrayHeader(creds.size());
    for (Credential c : creds) {
      w.writeArrayHeader(2).writeUInt(c.isScript() ? 1 : 0).writeBytes(c.hash());
    }
    return w.toByteArray();
  }

  private static byte[] poolSet(List<byte[]> pools) {
    CborWriter w = new CborWriter().writeTag(258).writeArrayHeader(pools.size());
    for (byte[] p : pools) {
      w.writeBytes(p);
    }
    return w.toByteArray();
  }

  private static byte[] emptyArray() {
    return new CborWriter().writeArrayHeader(0).toByteArray();
  }

  // ---- helpers --------------------------------------------------------------------------------

  /**
   * Store the snapshot's own block in the chain store, in the form {@link
   * NodeFollower#adoptDecodedBlock} stores a block: from the ancillary's {@code immutable/} chunk
   * or the replay chunks (which start at the chunk holding it). {@code false} when neither holds
   * it.
   */
  private static boolean seedBaseBlock(ChainDb chainDb, List<Path> dirs, LedgerPoint base)
      throws IOException {
    for (Path dir : dirs) {
      if (Files.isDirectory(dir) && seedBaseBlockFrom(chainDb, dir, base)) {
        return true;
      }
    }
    return false;
  }

  private static boolean seedBaseBlockFrom(ChainDb chainDb, Path dir, LedgerPoint base)
      throws IOException {
    for (Path chunk : chunkFiles(dir)) {
      for (ImmutableChunk.Block block : ImmutableChunk.blocks(Files.readAllBytes(chunk))) {
        BlockView view = BlockView.decode(block.raw());
        if (!Arrays.equals(view.headerHash(), base.hash())) {
          continue;
        }
        int telescope = Era.forBlockArm(view.eraIndex()).map(Era::telescopeIndex).orElse(6);
        byte[] ns8 =
            new CborWriter()
                .writeArrayHeader(2)
                .writeUInt(telescope)
                .writeCborInCbor(view.headerCbor())
                .toByteArray();
        BlockHeader h = view.header();
        chainDb.addBlock(
            new ChainDb.Block(
                h.blockNo(),
                h.slot(),
                view.headerHash(),
                h.prevHash(),
                ns8,
                BlockView.unwrapFetchedBlock(view.raw())));
        return chainDb.tip().map(t -> Arrays.equals(t.hash(), base.hash())).orElse(false);
      }
    }
    return false;
  }

  /** The stand-in base record: see the replay loop. */
  private static boolean seedStandInBase(ChainDb chainDb, BlockView first, LedgerPoint base) {
    BlockHeader h = first.header();
    if (!Arrays.equals(h.prevHash(), base.hash()) || h.blockNo() < 1) {
      return false;
    }
    chainDb.addBlock(
        new ChainDb.Block(
            h.blockNo() - 1, base.slot(), base.hash(), new byte[32], ns8(first), new byte[0]));
    return chainDb.tip().map(t -> Arrays.equals(t.hash(), base.hash())).orElse(false);
  }

  /** ChainSync's stored header form {@code [telescope index, #6.24(header)]}. */
  private static byte[] ns8(BlockView view) {
    int telescope = Era.forBlockArm(view.eraIndex()).map(Era::telescopeIndex).orElse(6);
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(telescope)
        .writeCborInCbor(view.headerCbor())
        .toByteArray();
  }

  private static List<Path> chunkFiles(Path chunks) throws IOException {
    try (var s = Files.list(chunks)) {
      return s.filter(p -> p.getFileName().toString().endsWith(".chunk"))
          .sorted(Comparator.comparing(p -> p.getFileName().toString()))
          .toList();
    }
  }

  /** The ledger directory (state + tables) of a snapshot or an ancillary extract. */
  private static Path ledgerDir(Path snapshot) throws IOException {
    if (Files.isRegularFile(snapshot.resolve("state"))) {
      return snapshot;
    }
    try (var children = Files.list(snapshot.resolve("ledger"))) {
      return children
          .filter(p -> Files.isRegularFile(p.resolve("state")))
          .findFirst()
          .orElseThrow(() -> new IllegalArgumentException("no ledger state under " + snapshot));
    }
  }

  private static List<Held> all(ArrayDeque<Held> rotating, List<Held> sticky) {
    List<Held> all = new ArrayList<>(rotating);
    all.addAll(sticky);
    return all;
  }

  private static String key(Transaction.Input in) {
    return HexFormat.of().formatHex(in.txId()) + "#" + in.index();
  }

  private static int eraIndex(Era era) {
    return era == Era.DIJKSTRA ? 7 : 6;
  }
}
