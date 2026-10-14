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
 * seeds the Byron genesis UTxO, and validates + stores them with the sharded fold and the parallel
 * per-signature libsodium witness check.
 *
 * <p><b>Not the peer turbo.</b> This is the <em>chunk-bulk</em> path and REQUIRES a source
 * (`--dir`/`--mirror`). The <em>peer-CDN</em> turbo — parallel N2N BlockFetch over peers, needing
 * no mirror — is {@link FromGenesisSyncMain}. See {@code
 * lode/research/genesis-sync/sync-and-fold-paths.md}.
 *
 * <pre>
 *   --dir &lt;immutable&gt;     local cardano-node ImmutableDB chunk dir (a mirror on disk), OR
 *   --mirror &lt;baseUrl&gt;   HTTP chunk mirror (&lt;baseUrl&gt;/NNNNN.chunk) + --chunks &lt;n&gt;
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

  /**
   * Q28: what admission assumes a chunk weighs before it is fetched. A local directory holds real
   * chunks. A mirror is untrusted and {@link HttpChunkSource} accepts a body up to 256 MiB (its
   * {@code MAX_CHUNK_BYTES}; keep the two equal), so each fetch reserves that much and the bytes
   * held never exceed {@code --max-buffer-mb} plus the next chunk to apply.
   */
  static long expectedChunkBytes(boolean mirror) {
    return mirror ? 256L << 20 : TurboChunkSync.DEFAULT_EXPECTED_CHUNK_BYTES;
  }

  public static void main(String[] args) throws Exception {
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

    // The sharded fold verifies UTXOW witnesses: require cardano-node's accept set and fail
    // loudly, never fall back silently to BouncyCastle (CRY-1/POOLCRY-1), as FullNodeMain does.
    NativeCrypto.requireLibsodiumEd25519();
    NativeCrypto.installLibsodiumBlake2b();

    long start = System.nanoTime();
    try (ImmutableDb db = new ImmutableDb(dbPath)) {
      // C7: the genesis outputs the fold starts with, so the chunks' transactions resolve (the
      // store puts them when it takes the chain's first block), and the deposits its value rule
      // judges with.
      GenesisFoldSeed genesisSeed = GenesisFoldSeed.read(byronGenesis, shelleyGenesis);
      MultiEraReplay replay = genesisSeed.newFold(16_000_000);
      System.out.printf(
          "[turbo] value rule: %s (%s)%n",
          replay.deposits(),
          shelleyGenesis != null
              ? "from --shelley-genesis"
              : "mainnet's, no --shelley-genesis given");

      ChunkSource source =
          dir != null ? new DirChunkSource(dir) : new HttpChunkSource(mirror, chunks, pad);
      ChainStore store =
          new ChainStore(
              replay,
              db,
              ChainStore.MAINNET_BYRON_SLOTS_PER_EPOCH,
              genesisHash,
              genesisSeed,
              foldCheckpoint != null
                  ? foldCheckpoint
                  : FromGenesisSyncMain.foldCheckpointBeside(dbPath));
      System.out.printf(
          "[turbo] source=%s chunks=%d from=%d fetch=%d db=%s genesisHash=%s%n",
          dir != null ? dir : mirror,
          source.chunkCount(),
          fromChunk,
          fetch,
          dbPath,
          genesisHash != null ? HexFormat.of().formatHex(genesisHash) : "not configured");

      TurboChunkSync.Result r;
      try {
        r =
            new TurboChunkSync(
                    source, store, fetch, maxBufferMb << 20, expectedChunkBytes(mirror != null))
                .run(fromChunk);
      } finally {
        // C7: keep the fold for the next run (nothing is written when a batch was refused). A
        // checkpoint that cannot be written must not hide how the run ended: the next start
        // re-folds from the previous checkpoint, or from the genesis.
        try {
          store.checkpointFold();
        } catch (RuntimeException e) {
          LOG.log(System.Logger.Level.WARNING, "[turbo] the fold checkpoint was not written: " + e);
        }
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
      LOG.log(System.Logger.Level.INFO, "[turbo] OK");
    }
  }
}
