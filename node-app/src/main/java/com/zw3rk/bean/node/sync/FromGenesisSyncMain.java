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
package com.zw3rk.bean.node.sync;

import com.zw3rk.bean.node.NativeCrypto;
import com.zw3rk.bean.node.mithril.ImmutableChunkInfo;
import com.zw3rk.bean.node.mithril.history.GenesisAnchors;
import com.zw3rk.bean.node.n2n.PeerDiscovery;
import com.zw3rk.bean.node.n2n.PeerEndpoint;
import com.zw3rk.bean.node.replay.GenesisFoldSeed;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.Pruner;
import com.zw3rk.bean.storage.RetentionPolicy;
import com.zw3rk.bean.storage.SealPolicy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * Drive {@link FromGenesisSync} — the from-genesis N2N sync (M8-net). Builds a validated {@link
 * ImmutableDb} from peers, chunk by chunk, each chunk checked against the Mithril-certified digest
 * list before it is stored.
 *
 * <pre>
 *   --host &lt;h&gt; --port &lt;p&gt; --magic &lt;m&gt;   peer + network (default mainnet backbone)
 *   --db &lt;file&gt;                        the ImmutableDb to build (resumable)
 *   --max &lt;n&gt;                          stop after n blocks (default: all, to the peer's tip)
 *   --window &lt;w&gt;                       ChainSync pipeline / BlockFetch range size (default 1000)
 *   --byron-slots-per-epoch &lt;n&gt;        default 21600 (mainnet/Preprod)
 *   --genesis-hash &lt;hex&gt;               the network's Byron genesis hash (ByronGenesisHash of
 *                                      the node config); mainnet's is the default on mainnet
 *   --byron-genesis &lt;json&gt;             the network's Byron genesis file: its balances are the
 *                                      first outputs of the fold
 *   --shelley-genesis &lt;json&gt;           the network's Shelley genesis file: its initialFunds
 *                                      are outputs when the chain does not start in Byron
 *   --fold-checkpoint &lt;file&gt;           where the fold's UTxO is kept across runs (default:
 *                                      &lt;db&gt;.fold beside the store)
 *   --expected-utxo &lt;n&gt;                sizing hint of the fold's off-heap UTxO table (default
 *                                      16000000, 1.6 GB up front; the table grows when needed)
 *   --digests-file &lt;f&gt;                 the network's digest list, read from a file (it is
 *                                      certified all the same)
 *   --digests-url &lt;url&gt;                fetch the digest list from this URL (default: the
 *                                      network's aggregator)
 *   --aggregator &lt;url&gt;                 the aggregator that certifies the list (default: the
 *                                      network's public one)
 * </pre>
 *
 * <p><b>Authority: the Mithril-certified digest list (C7, owner ruling 2026-10-14).</b> Before the
 * store is opened and before any peer is contacted, the network's digest list is certified against
 * a CardanoDatabase certificate that verifies to the bundled Mithril genesis key ({@link
 * CertifiedChunkDigests}). The fetched blocks are then held per immutable chunk; the chunk's files
 * are rebuilt from them and must equal the certified ones before its blocks are stored ({@link
 * CertifiedChunkStore}); a mismatch stops the run. The fold's rules stay on as a second check. The
 * run ends at the certified tip: the node's own follow takes the rest. A network with no Mithril
 * aggregator (magic 164, a devnet) is refused before anything is opened: nothing is imported there.
 *
 * <p><b>An empty {@code --db} takes only the chain's first block as its first block (P23), and a
 * Byron chain start must name the configured genesis hash (X9).</b> See {@link #byronGenesisHash}.
 */
public final class FromGenesisSyncMain {

  private static final System.Logger LOG = System.getLogger(FromGenesisSyncMain.class.getName());

  private FromGenesisSyncMain() {}

  /**
   * The parsed command line. {@code historyRetention} and {@code immutableChunk} are {@code null}
   * when not given (archival store, byte-budget segments).
   */
  record Options(
      String peers,
      long magic,
      long byronSlotsPerEpoch,
      long max,
      int unit,
      int fetchConns,
      int discover,
      Path db,
      String historyRetention,
      String immutableChunk,
      byte[] genesisHash,
      Path byronGenesis,
      Path shelleyGenesis,
      Path foldCheckpoint,
      int expectedUtxo,
      Path digestsFile,
      String digestsUrl,
      String aggregator) {

    static Options parse(String[] args) {
      String peersArg =
          "backbone.cardano.iog.io:3001,backbone.mainnet.cardanofoundation.org:3001,"
              + "backbone.mainnet.emurgornd.com:3001";
      long magic = MAINNET_MAGIC;
      long byronSlotsPerEpoch = 21600;
      long max = Long.MAX_VALUE;
      int unit = 1000; // BlockFetch range per unit (built from ChainSync pipeline rounds)
      int fetchConns = 4; // parallel BlockFetch connections
      int discover = 0; // if >0, PeerShare this many relays per seed before syncing (fan-out)
      Path dbPath = Path.of("from-genesis.immutabledb");
      // ADR-0020: bound the on-disk store as we catch up. --history-retention <spec> GCs settled
      // segments older than the window (null ⇒ archival, the full history). --immutable-chunk
      // sets the segment size (null ⇒ 512MB byte budget; the store spans eras with different
      // epoch lengths so we do not epoch-align by default).
      String historyRetention = null;
      String immutableChunk = null;
      byte[] genesisHash = null;
      Path byronGenesis = null;
      Path shelleyGenesis = null;
      Path foldCheckpoint = null;
      int expectedUtxo = 16_000_000; // mainnet's live UTxO is about 11 million outputs
      Path digestsFile = null;
      String digestsUrl = null;
      String aggregator = null;
      for (int i = 0; i < args.length; i++) {
        switch (args[i]) {
          case "--peers" -> peersArg = args[++i]; // comma-separated host:port[,host:port...]
          case "--magic" -> magic = Long.parseLong(args[++i]);
          case "--db" -> dbPath = Path.of(args[++i]);
          case "--max" -> max = Long.parseLong(args[++i]);
          case "--unit" -> unit = Integer.parseInt(args[++i]);
          case "--fetch-conns" -> fetchConns = Integer.parseInt(args[++i]);
          case "--discover" -> discover = Integer.parseInt(args[++i]);
          case "--byron-slots-per-epoch" -> byronSlotsPerEpoch = Long.parseLong(args[++i]);
          case "--history-retention" -> historyRetention = args[++i];
          case "--immutable-chunk" -> immutableChunk = args[++i];
          case "--genesis-hash" -> genesisHash = HexFormat.of().parseHex(args[++i]);
          case "--byron-genesis" -> byronGenesis = Path.of(args[++i]);
          case "--shelley-genesis" -> shelleyGenesis = Path.of(args[++i]);
          case "--fold-checkpoint" -> foldCheckpoint = Path.of(args[++i]);
          case "--expected-utxo" -> expectedUtxo = Integer.parseInt(args[++i]);
          case "--digests-file" -> digestsFile = Path.of(args[++i]);
          case "--digests-url" -> digestsUrl = args[++i];
          case "--aggregator" -> aggregator = args[++i];
          default -> throw new IllegalArgumentException("unknown argument: " + args[i]);
        }
      }
      // ZD101: a non-positive unit spins the header stage forever and non-positive fetch
      // connections leave the store stage waiting for blocks nobody fetches. Refuse up front.
      if (unit <= 0) {
        throw new IllegalArgumentException("--unit must be positive, got " + unit);
      }
      if (fetchConns <= 0) {
        throw new IllegalArgumentException("--fetch-conns must be positive, got " + fetchConns);
      }
      if (genesisHash != null && genesisHash.length != 32) {
        throw new IllegalArgumentException("--genesis-hash is 32 bytes (64 hex characters)");
      }
      if (digestsFile != null && digestsUrl != null) {
        throw new IllegalArgumentException("at most one of --digests-file or --digests-url");
      }
      // C7: the certified list is the authority, and a network without an aggregator has none.
      if (CertifiedChunkDigests.mithrilNetwork(magic).isEmpty()) {
        throw new IllegalArgumentException(
            CertifiedChunkDigests.noAggregator("network magic " + magic));
      }
      return new Options(
          peersArg,
          magic,
          byronSlotsPerEpoch,
          max,
          unit,
          fetchConns,
          discover,
          dbPath,
          historyRetention,
          immutableChunk,
          genesisHash,
          byronGenesis,
          shelleyGenesis,
          foldCheckpoint != null ? foldCheckpoint : foldCheckpointBeside(dbPath),
          expectedUtxo,
          digestsFile,
          digestsUrl,
          aggregator);
    }
  }

  private static final long MAINNET_MAGIC = 764824073L;

  /**
   * ZD213: parse the comma-separated {@code --peers} list with the codebase's own {@code
   * host:port} parser (bracketed IPv6 literals included). Blank entries (a trailing comma) are
   * skipped; an entry that does not parse is refused by name rather than crashing with an index or
   * number-format exception.
   */
  static List<FromGenesisSync.Peer> parsePeerList(String peersArg) {
    List<FromGenesisSync.Peer> peers = new ArrayList<>();
    for (String raw : peersArg.split(",")) {
      String entry = raw.trim();
      if (entry.isEmpty()) {
        continue;
      }
      List<FromGenesisSync.Peer> one = SettledCatchUpBoot.parsePeers(List.of(entry));
      if (one.isEmpty()) {
        throw new IllegalArgumentException("--peers: not a host:port entry: " + entry);
      }
      peers.addAll(one);
    }
    if (peers.isEmpty()) {
      throw new IllegalArgumentException("--peers names no peer");
    }
    return peers;
  }

  /** The default fold checkpoint of a store: the file {@code <db>.fold} beside it. */
  static Path foldCheckpointBeside(Path db) {
    return db.resolveSibling(db.getFileName() + ".fold");
  }

  /**
   * X9: the Byron genesis hash the store checks a Byron chain start against: {@code --genesis-hash}
   * when given, else mainnet's pinned hash on mainnet ({@link GenesisAnchors#MAINNET_HEX}), else
   * {@code null}. It is the operator's configuration ({@code ByronGenesisHash} of the node
   * configuration), never a value read from a served block: cardano-ledger starts the Byron
   * validation state at {@code Left (configGenesisHash config)} (a8202cd7f3 {@code
   * eras/byron/ledger/impl/src/Cardano/Chain/Block/Validation.hs:189}) and refuses another one with
   * {@code ChainValidationGenesisHashMismatch} ({@code :277-287}).
   *
   * <p>{@code null} leaves the chain start checked by shape only (the boundary block of epoch 0).
   * That is still the case for a network other than mainnet without {@code --genesis-hash}: no
   * other hash is pinned in the tree, and a network without a Byron prefix has none to check.
   */
  static byte[] byronGenesisHash(Options o) {
    if (o.genesisHash() != null) {
      return o.genesisHash();
    }
    return o.magic() == MAINNET_MAGIC ? HexFormat.of().parseHex(GenesisAnchors.MAINNET_HEX) : null;
  }

  /**
   * The validating store this tool builds {@code db} through. Its fold starts from the genesis
   * outputs of {@code --byron-genesis} and {@code --shelley-genesis} ({@link GenesisFoldSeed}).
   */
  static ChainStore openStore(Options o, ImmutableDb db) {
    GenesisFoldSeed genesis = GenesisFoldSeed.read(o.byronGenesis(), o.shelleyGenesis());
    return new ChainStore(
        genesis.newFold(o.expectedUtxo()),
        db,
        o.byronSlotsPerEpoch(),
        byronGenesisHash(o),
        genesis,
        o.foldCheckpoint());
  }

  /**
   * C7: the Mithril network of {@code o}'s magic, whose certified list the chunks are checked
   * against ({@link Options#parse} refuses a magic that has none).
   */
  static String mithrilNetwork(Options o) {
    return CertifiedChunkDigests.mithrilNetwork(o.magic())
        .orElseThrow(
            () ->
                new IllegalArgumentException(
                    CertifiedChunkDigests.noAggregator("network magic " + o.magic())));
  }

  /**
   * C7: the store the tool fills — {@link #openStore}'s validating store behind the per-chunk check
   * against {@code certified} ({@link CertifiedChunkStore}).
   */
  static CertifiedChunkStore openCertifiedStore(
      Options o, ImmutableDb db, CertifiedChunkDigests certified) {
    return new CertifiedChunkStore(
        openStore(o, db), db, certified, ImmutableChunkInfo.forNetwork(mithrilNetwork(o)));
  }

  /** How the import ended, for the operator: at the certified tip, or with blocks not stored. */
  static String endLine(CertifiedChunkStore store) {
    if (store.certifiedTipReached()) {
      return "[from-genesis] stopped at the certified tip: chunk "
          + store.lastCertifiedChunk()
          + " is the newest chunk the Mithril-certified list covers and it is stored. The node's"
          + " own follow takes the rest (it syncs from its peers and judges every block with the"
          + " ledger rules).";
    }
    if (store.heldBlocks() > 0) {
      return "[from-genesis] "
          + store.heldBlocks()
          + " fetched block(s) of chunk "
          + store.heldChunk()
          + " are not stored: the run ended before that chunk was complete, so it could not be"
          + " checked. The next run fetches them again.";
    }
    return "[from-genesis] every fetched chunk was checked and stored";
  }

  public static void main(String[] args) throws Exception {
    Options o = Options.parse(args);
    long magic = o.magic();
    String network = mithrilNetwork(o);

    // Segwit witness verify must use cardano-node's accept set: fail loudly, never fall back
    // silently to BouncyCastle (CRY-1/POOLCRY-1), as FullNodeMain does. Armed before the digest
    // list is certified, so the certificate chain's Ed25519 check runs on the same backend.
    NativeCrypto.requireLibsodiumEd25519();
    NativeCrypto.installLibsodiumBlake2b();

    // C7: certify the digest list before the store is opened and before any peer is contacted. A
    // list that does not certify throws here, and nothing was fetched or written.
    CertifiedChunkDigests certified =
        CertifiedChunkDigests.load(network, o.digestsFile(), o.digestsUrl(), o.aggregator());
    System.out.printf(
        "[from-genesis] %s: the certified list covers chunks 0..%d; each chunk is checked against"
            + " it before it is stored%n",
        network, certified.chunkCount() - 1);

    long byronSlotsPerEpoch = o.byronSlotsPerEpoch();
    long max = o.max();
    int unit = o.unit();
    int fetchConns = o.fetchConns();
    int discover = o.discover();
    Path dbPath = o.db();
    String historyRetention = o.historyRetention();
    String immutableChunk = o.immutableChunk();
    SealPolicy sealPolicy =
        immutableChunk == null
            ? new SealPolicy(
                SealPolicy.DEFAULT_BYTE_BUDGET, 0, 0) // byte-only (epoch length varies)
            : SealPolicy.parse(immutableChunk, byronSlotsPerEpoch);
    // Retention resolves epochs/time via the network's Shelley-era epoch length + 1 s slots (recent
    // history is Shelley-onward; the Byron tail is far below any sane horizon).
    long retentionEpochLen = (magic == MAINNET_MAGIC || magic == 1L) ? 432_000L : 86_400L;
    RetentionPolicy retention =
        historyRetention == null
            ? RetentionPolicy.none()
            : RetentionPolicy.parse(
                historyRetention, retentionEpochLen, java.time.Duration.ofSeconds(1));
    List<FromGenesisSync.Peer> peers = parsePeerList(o.peers());
    if (discover > 0) {
      // Grow the peer pool to ~`discover` relays via transitive PeerSharing BFS (the fan-out
      // source).
      List<FromGenesisSync.Peer> pool =
          PeerDiscovery.discoverTransitive(
                  peers.stream().map(p -> new PeerEndpoint(p.host(), p.port())).toList(),
                  magic,
                  30,
                  discover,
                  5_000)
              .stream()
              .map(p -> new FromGenesisSync.Peer(p.host(), p.port()))
              .toList();
      System.out.printf(
          "[from-genesis] discovered %d peers via transitive PeerSharing (from %d seeds)%n",
          pool.size(), peers.size());
      peers = pool;
    }

    byte[] genesisHash = byronGenesisHash(o);
    System.out.printf(
        "[from-genesis] peers=%s magic=%d unit=%d fetchConns=%d db=%s max=%s genesisHash=%s%n",
        peers,
        magic,
        unit,
        fetchConns,
        dbPath,
        max == Long.MAX_VALUE ? "all" : max,
        genesisHash != null
            ? HexFormat.of().formatHex(genesisHash)
            : "not configured (a Byron chain start is checked by shape only)");
    long start = System.nanoTime();
    try (ImmutableDb db = new ImmutableDb(dbPath, sealPolicy)) {
      CertifiedChunkStore certifiedStore = openCertifiedStore(o, db, certified);
      ChainStore store = certifiedStore.chainStore();
      System.out.printf(
          "[from-genesis] value rule: %s (%s)%n",
          store.replay().deposits(),
          o.shelleyGenesis() != null
              ? "from --shelley-genesis"
              : "mainnet's, no --shelley-genesis given");
      // Prune behind the frontier as we catch up (ADR-0020): a background thread GCs settled
      // segments older than the retention window so a from-genesis sync to the tip stays in
      // near-constant disk. The tip (active segment) is never pruned. Archival ⇒ no pruner.
      //
      // C7: the blocks stored after the newest fold checkpoint are what a restart re-folds, so
      // the pruner stops at the checkpoint's slot; until a checkpoint exists it prunes nothing.
      java.util.concurrent.atomic.AtomicBoolean pruning =
          new java.util.concurrent.atomic.AtomicBoolean(true);
      Thread prunerThread = null;
      if (!retention.archival()) {
        prunerThread =
            new Pruner(
                    retention,
                    () -> db.tip().map(ImmutableDb.StoredBlock::slotNo).orElse(0L),
                    horizon -> db.pruneBelow(Math.min(horizon, store.foldCheckpointSlot())),
                    java.time.Duration.ofSeconds(30))
                .start(pruning::get);
        System.out.printf(
            "[from-genesis] history retention: ~%d slots — pruning settled segments behind the"
                + " frontier%n",
            retention.windowSlots().getAsLong());
      }
      FromGenesisSync sync =
          new FromGenesisSync(peers, magic, byronSlotsPerEpoch, certifiedStore, unit, fetchConns);
      try {
        sync.run(max);
      } catch (RuntimeException e) {
        // C7: reaching the certified tip ends the import; every other failure is one.
        if (!certifiedStore.certifiedTipReached()) {
          throw e;
        }
      } finally {
        // Stop the pruner before the db closes, on every path (success or throw).
        if (prunerThread != null) {
          pruning.set(false);
          prunerThread.interrupt();
          prunerThread.join();
        }
        // C7: keep the fold for the next run (nothing is written when a batch was refused). A
        // checkpoint that cannot be written must not hide how the run ended: the next start
        // re-folds from the previous checkpoint, or from the genesis.
        try {
          store.checkpointFold();
        } catch (RuntimeException e) {
          LOG.log(
              System.Logger.Level.WARNING,
              "[from-genesis] the fold checkpoint was not written: " + e);
        }
        String timers = certifiedStore.timerLine();
        if (!timers.isEmpty()) {
          System.out.println("[from-genesis] " + timers);
        }
      }
      double secs = (System.nanoTime() - start) / 1e9;
      System.out.printf(
          "[from-genesis] done: stored=%d in %.1fs (%.0f blk/s) chunks=%d chainLinkViol=%d"
              + " witnessViol=%d storeTip=%d%n",
          certifiedStore.storedBlocks(),
          secs,
          certifiedStore.storedBlocks() / Math.max(secs, 1e-9),
          certifiedStore.chunksStored(),
          certifiedStore.chainLinkViolations(),
          certifiedStore.witnessViolations(),
          db.size());
      System.out.println(endLine(certifiedStore));
      if (certifiedStore.chainLinkViolations() != 0 || certifiedStore.witnessViolations() != 0) {
        LOG.log(System.Logger.Level.WARNING, "[from-genesis] FAILED — validation violations");
        System.exit(1);
      }
      LOG.log(System.Logger.Level.INFO, "[from-genesis] OK");
    }
  }
}
