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
import com.zw3rk.bean.node.replay.GenesisFoldSeed;
import com.zw3rk.bean.node.replay.MultiEraReplay;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.HexFormat;

/**
 * Drive the {@link TurboChunkSync} — the turbo bulk-chunk path that bypasses the ChainSync header
 * limit (M8-net #29). Pulls immutable chunk files in parallel from a local dir or an HTTP mirror,
 * checks each against the Mithril-certified digest list, seeds the Byron genesis UTxO, and
 * validates + stores them with the sharded fold and the parallel per-signature libsodium witness
 * check.
 *
 * <p><b>Not the peer turbo.</b> This is the <em>chunk-bulk</em> path and REQUIRES a source
 * (`--dir`/`--mirror`). The <em>peer-CDN</em> turbo — parallel N2N BlockFetch over peers, needing
 * no mirror — is {@link FromGenesisSyncMain}. See {@code
 * lode/research/genesis-sync/sync-and-fold-paths.md}.
 *
 * <pre>
 *   --dir &lt;immutable&gt;     local cardano-node ImmutableDB chunk dir (a mirror on disk), OR
 *   --mirror &lt;baseUrl&gt;   HTTP chunk mirror (&lt;baseUrl&gt;/NNNNN.chunk) [+ --chunks &lt;n&gt;,
 *                            default: every certified chunk]
 *   --network &lt;net&gt;      mainnet|preprod|preview (default mainnet): whose certified list the
 *                            chunks are checked against
 *   --digests-file &lt;f&gt;   the network's digest list, read from a file (it is certified all the same)
 *   --digests-url &lt;url&gt;  fetch the digest list from this URL (default: the network's aggregator)
 *   --aggregator &lt;url&gt;   the aggregator that certifies the list (default: the network's public one)
 *   --byron-genesis &lt;json&gt;  the network's Byron genesis: its balances start the fold
 *   --shelley-genesis &lt;json&gt;  the network's Shelley genesis: its initialFunds start the fold
 *                            of a chain that does not start in Byron
 *   --db &lt;file&gt;          the ImmutableDb to build (resumable via --from-chunk)
 *   --fold-checkpoint &lt;file&gt;  where the fold's UTxO is kept across runs (default: &lt;db&gt;.fold)
 *   --from-chunk &lt;i&gt;     resume: start at chunk i (default 0)  ·  --fetch &lt;n&gt; parallel fetchers (1..64)
 *   --max-buffer-mb &lt;n&gt;  bytes the chunks in flight may hold (default 512, at most 4096). A
 *                            --mirror fetch reserves 256 MiB (the largest body accepted) until its
 *                            body is known, so a mirror run fetches about n/256 chunks at once:
 *                            raise n (and --fetch) for speed; held bytes stay within n plus the
 *                            next chunk to apply
 *   --genesis-hash &lt;hex&gt;  the network's Byron genesis hash (ByronGenesisHash of the node config)
 * </pre>
 *
 * <p><b>Authority: the Mithril-certified digest list (C7, owner ruling 2026-10-14).</b> Before the
 * store is opened and before any chunk is read, the network's digest list is certified against a
 * CardanoDatabase certificate that verifies to the bundled Mithril genesis key ({@link
 * CertifiedChunkDigests}). Every chunk is then checked against it before its blocks reach the store
 * ({@link CertifiedChunkSource}); a chunk that does not match stops the run, naming the chunk and
 * both digests. The fold's rules stay on as a second check. The run ends at the certified tip: the
 * newest chunks the list does not cover are left to the node's own follow. A network with no
 * Mithril aggregator (magic 164, a devnet) is refused: nothing is imported there.
 *
 * <p><b>An empty {@code --db} takes only the chain's first block as its first block (P23).</b> A
 * later {@code --from-chunk}, or a source without chunk 0, is refused by {@link ChainStore} instead
 * of being numbered from 0. With {@code --genesis-hash} the boundary block that starts a Byron
 * chain must also name that hash; without it only the block's shape is checked.
 */
public final class TurboChunkSyncMain {

  private static final System.Logger LOG = System.getLogger(TurboChunkSyncMain.class.getName());

  /** The most parallel fetchers a run takes (Q28). */
  private static final int MAX_FETCH = 64;

  private TurboChunkSyncMain() {}

  /** The parsed command line; {@code chunks} is -1 when {@code --chunks} was not given. */
  record Options(
      Path dir,
      String mirror,
      long chunks,
      int pad,
      long fromChunk,
      int fetch,
      long maxBufferMb,
      Path byronGenesis,
      Path shelleyGenesis,
      Path foldCheckpoint,
      byte[] genesisHash,
      Path db,
      String network,
      Path digestsFile,
      String digestsUrl,
      String aggregator) {

    static Options parse(String[] args) {
      Path dir = null;
      String mirror = null;
      long chunks = -1;
      int pad = 5;
      long fromChunk = 0;
      int fetch = 8;
      long maxBufferMb = TurboChunkSync.DEFAULT_MAX_BUFFERED_BYTES >> 20;
      Path byronGenesis = null;
      Path shelleyGenesis = null;
      Path foldCheckpoint = null;
      byte[] genesisHash = null;
      Path dbPath = Path.of("turbo.immutabledb");
      String network = "mainnet";
      Path digestsFile = null;
      String digestsUrl = null;
      String aggregator = null;
      for (int i = 0; i < args.length; i++) {
        switch (args[i]) {
          case "--dir" -> dir = Path.of(args[++i]);
          case "--mirror" -> mirror = args[++i];
          case "--chunks" -> chunks = Long.parseLong(args[++i]);
          case "--pad" -> pad = Integer.parseInt(args[++i]);
          case "--from-chunk" -> fromChunk = Long.parseLong(args[++i]);
          case "--fetch" -> fetch = Integer.parseInt(args[++i]);
          case "--max-buffer-mb" -> maxBufferMb = Long.parseLong(args[++i]);
          case "--byron-genesis" -> byronGenesis = Path.of(args[++i]);
          case "--shelley-genesis" -> shelleyGenesis = Path.of(args[++i]);
          case "--fold-checkpoint" -> foldCheckpoint = Path.of(args[++i]);
          case "--genesis-hash" -> genesisHash = HexFormat.of().parseHex(args[++i]);
          case "--db" -> dbPath = Path.of(args[++i]);
          case "--network" -> network = args[++i];
          case "--digests-file" -> digestsFile = Path.of(args[++i]);
          case "--digests-url" -> digestsUrl = args[++i];
          case "--aggregator" -> aggregator = args[++i];
          default -> throw new IllegalArgumentException("unknown argument: " + args[i]);
        }
      }
      if ((dir == null) == (mirror == null)) {
        throw new IllegalArgumentException("exactly one of --dir or --mirror is required");
      }
      // Q28: the fetchers hold chunks in memory; an unbounded count or budget is a heap bound the
      // mirror controls.
      if (fetch < 1 || fetch > MAX_FETCH) {
        throw new IllegalArgumentException("--fetch is 1.." + MAX_FETCH);
      }
      if (maxBufferMb < 1 || maxBufferMb > 4096) {
        throw new IllegalArgumentException("--max-buffer-mb is 1..4096");
      }
      if (genesisHash != null && genesisHash.length != 32) {
        throw new IllegalArgumentException("--genesis-hash is 32 bytes (64 hex characters)");
      }
      if (digestsFile != null && digestsUrl != null) {
        throw new IllegalArgumentException("at most one of --digests-file or --digests-url");
      }
      // C7: the certified list is the authority, and a network without an aggregator has none.
      CertifiedChunkDigests.requireMithrilNetwork(network);
      return new Options(
          dir,
          mirror,
          chunks,
          pad,
          fromChunk,
          fetch,
          maxBufferMb,
          byronGenesis,
          shelleyGenesis,
          foldCheckpoint != null
              ? foldCheckpoint
              : FromGenesisSyncMain.foldCheckpointBeside(dbPath),
          genesisHash,
          dbPath,
          network,
          digestsFile,
          digestsUrl,
          aggregator);
    }
  }

  /**
   * Q28: what admission assumes a chunk weighs before it is fetched. A local directory holds real
   * chunks. A mirror is untrusted and {@link HttpChunkSource} accepts a body up to 256 MiB (its
   * {@code MAX_CHUNK_BYTES}; keep the two equal), so each fetch reserves that much and the bytes
   * held never exceed {@code --max-buffer-mb} plus the next chunk to apply.
   */
  static long expectedChunkBytes(boolean mirror) {
    return mirror ? 256L << 20 : TurboChunkSync.DEFAULT_EXPECTED_CHUNK_BYTES;
  }

  /**
   * C7: the chunks the run reads — the directory or the mirror, each chunk checked against {@code
   * certified} before it is handed on, and ending at the certified tip. A mirror without {@code
   * --chunks} offers every certified chunk.
   */
  static CertifiedChunkSource openSource(Options o, CertifiedChunkDigests certified) {
    ChunkSource raw =
        o.dir() != null
            ? new DirChunkSource(o.dir())
            : new HttpChunkSource(
                o.mirror(), o.chunks() >= 0 ? o.chunks() : certified.chunkCount(), o.pad());
    return new CertifiedChunkSource(raw, certified);
  }

  /** The line a run prints when it left chunks past the certified tip to the node's follow. */
  static String certifiedTipLine(CertifiedChunkSource source) {
    return String.format(
        "[turbo] stopped at the certified tip: chunk %d is the newest chunk the Mithril-certified"
            + " list covers, the source holds %d. The node's own follow takes the rest (it syncs"
            + " from its peers and judges every block with the ledger rules).",
        source.chunkCount() - 1, source.sourceChunkCount());
  }

  public static void main(String[] args) throws Exception {
    Options o = Options.parse(args);

    // The sharded fold verifies UTXOW witnesses: require cardano-node's accept set and fail
    // loudly, never fall back silently to BouncyCastle (CRY-1/POOLCRY-1), as FullNodeMain does.
    NativeCrypto.requireLibsodiumEd25519();
    NativeCrypto.installLibsodiumBlake2b();

    // C7: certify the digest list before the store is opened and before any chunk is read. A list
    // that does not certify throws here, and nothing was fetched or written.
    CertifiedChunkDigests certified =
        CertifiedChunkDigests.load(o.network(), o.digestsFile(), o.digestsUrl(), o.aggregator());
    System.out.printf(
        "[turbo] %s: the certified list covers chunks 0..%d; each chunk is checked against it%n",
        o.network(), certified.chunkCount() - 1);

    long start = System.nanoTime();
    try (ImmutableDb db = new ImmutableDb(o.db())) {
      // C7: the genesis outputs the fold starts with, so the chunks' transactions resolve (the
      // store puts them when it takes the chain's first block), and the deposits its value rule
      // judges with.
      GenesisFoldSeed genesisSeed = GenesisFoldSeed.read(o.byronGenesis(), o.shelleyGenesis());
      MultiEraReplay replay = genesisSeed.newFold(16_000_000);
      ValidationTimers validationTimers = ValidationTimers.fromSystemProperty();
      replay.setValidationTimers(validationTimers);
      System.out.printf(
          "[turbo] value rule: %s (%s)%n",
          replay.deposits(),
          o.shelleyGenesis() != null
              ? "from --shelley-genesis"
              : "mainnet's, no --shelley-genesis given");

      CertifiedChunkSource source = openSource(o, certified);
      ChainStore store =
          new ChainStore(
              replay,
              db,
              ChainStore.MAINNET_BYRON_SLOTS_PER_EPOCH,
              o.genesisHash(),
              genesisSeed,
              o.foldCheckpoint());
      store.setValidationTimers(validationTimers);
      System.out.printf(
          "[turbo] source=%s chunks=%d from=%d fetch=%d db=%s genesisHash=%s%n",
          o.dir() != null ? o.dir() : o.mirror(),
          source.chunkCount(),
          o.fromChunk(),
          o.fetch(),
          o.db(),
          o.genesisHash() != null ? HexFormat.of().formatHex(o.genesisHash()) : "not configured");

      TurboChunkSync.Result r;
      try {
        r =
            new TurboChunkSync(
                    source,
                    store,
                    o.fetch(),
                    o.maxBufferMb() << 20,
                    expectedChunkBytes(o.mirror() != null))
                .run(o.fromChunk());
      } finally {
        // C7: keep the fold for the next run (nothing is written when a batch was refused). A
        // checkpoint that cannot be written must not hide how the run ended: the next start
        // re-folds from the previous checkpoint, or from the genesis.
        try {
          store.checkpointFold();
        } catch (RuntimeException e) {
          LOG.log(System.Logger.Level.WARNING, "[turbo] the fold checkpoint was not written: " + e);
        }
        String timers = source.timerLine();
        if (!timers.isEmpty()) {
          System.out.println("[turbo] " + timers);
        }
        validationTimers.finish("turbo");
      }
      double secs = (System.nanoTime() - start) / 1e9;
      System.out.printf(
          "[turbo] done: chunks=%d stored=%d in %.1fs (%.0f blk/s) chainLinkViol=%d"
              + " witnessViol=%d%n",
          r.chunksApplied(),
          r.blocksStored(),
          secs,
          r.blocksStored() / Math.max(secs, 1e-9),
          r.chainLinkViolations(),
          r.witnessViolations());
      if (r.chainLinkViolations() != 0 || r.witnessViolations() != 0) {
        LOG.log(System.Logger.Level.WARNING, "[turbo] FAILED — validation violations");
        System.exit(1);
      }
      if (source.stopsAtCertifiedTip()) {
        System.out.println(certifiedTipLine(source));
      }
      LOG.log(System.Logger.Level.INFO, "[turbo] OK");
    }
  }
}
