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
import com.zw3rk.bean.node.genesis.ByronGenesis;
import com.zw3rk.bean.node.genesis.GenesisUtxo;
import com.zw3rk.bean.node.replay.DalekBatchVerifier;
import com.zw3rk.bean.node.replay.MultiEraReplay;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Drive the {@link TurboChunkSync} — the turbo bulk-chunk path that bypasses the ChainSync header
 * limit (M8-net #29). Pulls immutable chunk files in parallel from a local dir or an HTTP mirror,
 * seeds the Byron genesis UTxO, and validates + stores them with the sharded fold + ed25519-dalek
 * batch verify.
 *
 * <p><b>Not the peer turbo.</b> This is the <em>chunk-bulk</em> path and REQUIRES a source
 * (`--dir`/`--mirror`). The <em>peer-CDN</em> turbo — parallel N2N BlockFetch over peers, needing no
 * mirror — is {@link FromGenesisSyncMain}. See {@code lode/research/genesis-sync/sync-and-fold-paths.md}.
 *
 * <pre>
 *   --dir &lt;immutable&gt;     local cardano-node ImmutableDB chunk dir (a mirror on disk), OR
 *   --mirror &lt;baseUrl&gt;   HTTP chunk mirror (&lt;baseUrl&gt;/NNNNN.chunk) + --chunks &lt;n&gt;
 *   --byron-genesis &lt;json&gt;  seed the AVVM/bootstrap genesis UTxO (settled-history validation)
 *   --db &lt;file&gt;          the ImmutableDb to build (resumable via --from-chunk)
 *   --from-chunk &lt;i&gt;     resume: start at chunk i (default 0)  ·  --fetch &lt;n&gt; parallel fetchers
 * </pre>
 */
public final class TurboChunkSyncMain {

  private static final System.Logger LOG = System.getLogger(TurboChunkSyncMain.class.getName());

  private TurboChunkSyncMain() {}

  public static void main(String[] args) throws Exception {
    Path dir = null;
    String mirror = null;
    long chunks = -1;
    int pad = 5;
    long fromChunk = 0;
    int fetch = 8;
    Path byronGenesis = null;
    Path dbPath = Path.of("turbo.immutabledb");
    for (int i = 0; i < args.length; i++) {
      switch (args[i]) {
        case "--dir" -> dir = Path.of(args[++i]);
        case "--mirror" -> mirror = args[++i];
        case "--chunks" -> chunks = Long.parseLong(args[++i]);
        case "--pad" -> pad = Integer.parseInt(args[++i]);
        case "--from-chunk" -> fromChunk = Long.parseLong(args[++i]);
        case "--fetch" -> fetch = Integer.parseInt(args[++i]);
        case "--byron-genesis" -> byronGenesis = Path.of(args[++i]);
        case "--db" -> dbPath = Path.of(args[++i]);
        default -> throw new IllegalArgumentException("unknown argument: " + args[i]);
      }
    }
    if ((dir == null) == (mirror == null)) {
      throw new IllegalArgumentException("exactly one of --dir or --mirror is required");
    }

    NativeCrypto.installLibsodiumEd25519();
    NativeCrypto.installLibsodiumBlake2b();

    long start = System.nanoTime();
    try (ImmutableDb db = new ImmutableDb(dbPath)) {
      MultiEraReplay replay = new MultiEraReplay(2_000_000L, 16_000_000);
      DalekBatchVerifier.create()
          .ifPresentOrElse(
              bv -> {
                replay.useBatchVerifier(bv);
                LOG.log(
                    System.Logger.Level.INFO,
                    "[turbo] UTXOW witness: ed25519-dalek batch (settled-history)");
              },
              () ->
                  LOG.log(
                      System.Logger.Level.INFO,
                      "[turbo] UTXOW witness: per-verify (run make ed25519-batch-lib)"));

      // Seed the genesis UTxO so the chunks' transactions resolve (settled-history validation).
      if (byronGenesis != null && fromChunk == 0 && db.size() == 0) {
        ByronGenesis genesis =
            ByronGenesis.parse(Files.readString(byronGenesis, StandardCharsets.UTF_8));
        int seeded = 0;
        for (GenesisUtxo.Entry e : GenesisUtxo.fromByronGenesis(genesis)) {
          replay.seedOutput(e.txId(), e.outputIndex(), e.lovelace());
          seeded++;
        }
        System.out.printf(
            "[turbo] seeded %d genesis outputs (magic %d)%n", seeded, genesis.protocolMagic());
      }

      ChunkSource source =
          dir != null ? new DirChunkSource(dir) : new HttpChunkSource(mirror, chunks, pad);
      ChainStore store = new ChainStore(replay, db);
      System.out.printf(
          "[turbo] source=%s chunks=%d from=%d fetch=%d db=%s%n",
          dir != null ? dir : mirror, source.chunkCount(), fromChunk, fetch, dbPath);

      TurboChunkSync.Result r = new TurboChunkSync(source, store, fetch).run(fromChunk);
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
