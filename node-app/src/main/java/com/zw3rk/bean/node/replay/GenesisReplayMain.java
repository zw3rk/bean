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
package com.zw3rk.bean.node.replay;

import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.NativeCrypto;
import com.zw3rk.bean.node.genesis.ByronGenesis;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Drive the from-genesis validating replay ({@link MultiEraReplay}) over a local ImmutableDB
 * (genesis-sync goal #5) — the runnable tool behind {@code make genesis-replay}. Seeds the Byron
 * AVVM genesis UTxO, then replays chunks in chain order, validating vkey witnesses and ADA value
 * conservation while carrying the UTxO across the Byron→Shelley boundary and on through the segwit
 * eras, reporting progress, throughput, and any violation.
 *
 * <pre>
 *   --immutable &lt;dir&gt;        the ImmutableDB chunk directory (…/db/immutable)
 *   --byron-genesis &lt;file&gt;   byron-genesis.json (its avvmDistr/nonAvvmBalances seed the UTxO)
 *   --chunks &lt;N&gt;             stop after chunk N-1 (default: all chunks)
 *   --key-deposit &lt;n&gt;        protocol stake-key deposit (default 2_000_000, mainnet)
 *   --progress &lt;N&gt;           print a progress line every N chunks (default 100)
 * </pre>
 *
 * Exits non-zero if any dangling input, witness violation, or conservation violation is seen — so
 * it doubles as a from-genesis validation gate.
 */
public final class GenesisReplayMain {

  private GenesisReplayMain() {}

  public static void main(String[] args) throws Exception {
    Path immutable = null;
    Path byronGenesis = null;
    int maxChunks = Integer.MAX_VALUE;
    long keyDeposit = 2_000_000L;
    int progressEvery = 100;
    for (int i = 0; i < args.length; i++) {
      switch (args[i]) {
        case "--immutable" -> immutable = Path.of(args[++i]);
        case "--byron-genesis" -> byronGenesis = Path.of(args[++i]);
        case "--chunks" -> maxChunks = Integer.parseInt(args[++i]);
        case "--key-deposit" -> keyDeposit = Long.parseLong(args[++i]);
        case "--progress" -> progressEvery = Integer.parseInt(args[++i]);
        default -> throw new IllegalArgumentException("unknown argument: " + args[i]);
      }
    }
    if (immutable == null || byronGenesis == null) {
      System.err.println(
          "usage: GenesisReplayMain --immutable <dir> --byron-genesis <file>"
              + " [--chunks N] [--key-deposit n] [--progress N]");
      System.exit(2);
      return;
    }

    // Install the libsodium Ed25519 verifier: ~3.4x faster per verify than BouncyCastle (the
    // replay's
    // 76%-of-time hot path) AND matches cardano-node's cofactorless accept set (CRY-1). Best-effort
    // —
    // falls back to BouncyCastle (correct for honest mainnet) with a log if libsodium is
    // unavailable.
    NativeCrypto.installLibsodiumEd25519();
    NativeCrypto.installLibsodiumBlake2b(); // ~1.5x faster per-tx txid hashing, byte-identical

    ByronGenesis genesis =
        ByronGenesis.parse(Files.readString(byronGenesis, StandardCharsets.UTF_8));
    // Pre-size the UTxO map for the mainnet tip (~12M live entries) to avoid resizes during the
    // run.
    MultiEraReplay replay = new MultiEraReplay(keyDeposit, 16_000_000);
    // Replay validates SETTLED history (the ImmutableDB), which is torsion-free, so the cofactored
    // ed25519-dalek batch verify accepts exactly what the strict per-verify does — ~5× faster on
    // the
    // witness-heavy eras. Best-effort: keep the safe libsodium per-verify if the native lib is
    // absent. (A live node must NOT do this on its volatile window — see DalekBatchVerifier.)
    DalekBatchVerifier.create()
        .ifPresentOrElse(
            bv -> {
              replay.useBatchVerifier(bv);
              System.out.println("UTXOW witness: ed25519-dalek batch (settled-history replay)");
            },
            () ->
                System.out.println(
                    "UTXOW witness: per-verify (dalek batch lib unavailable; run"
                        + " make ed25519-batch-lib)"));
    int seeded = 0;
    for (GenesisUtxo.Entry e : GenesisUtxo.fromByronGenesis(genesis)) {
      replay.seedOutput(e.txId(), e.outputIndex(), e.lovelace());
      seeded++;
    }
    System.out.printf(
        "[genesis-replay] seeded %d genesis outputs (magic %d); replaying %s…%n",
        seeded,
        genesis.protocolMagic(),
        maxChunks == Integer.MAX_VALUE ? "all chunks" : maxChunks + " chunks");

    long start = System.nanoTime();
    String lastEra = "";
    int chunk = 0;
    // Prefetch the next chunk's bytes on a background thread while the current chunk is validated —
    // I/O is ~11% of the run on a fast disk, and the next read fully overlaps the ~1s/chunk apply.
    ExecutorService io =
        Executors.newSingleThreadExecutor(
            r -> {
              Thread t = new Thread(r, "chunk-prefetch");
              t.setDaemon(true);
              return t;
            });
    final Path dir = immutable;
    Future<byte[]> pending = io.submit(() -> readChunkOrNull(dir, 0));
    try {
      for (; chunk < maxChunks; chunk++) {
        byte[] bytes = pending.get();
        if (bytes == null) {
          break; // no more chunks
        }
        int nextChunk = chunk + 1;
        pending =
            nextChunk < maxChunks
                ? io.submit(() -> readChunkOrNull(dir, nextChunk))
                : CompletableFuture.completedFuture(null);
        // Apply the whole chunk in one batch so its witnesses verify in a single large parallel
        // pass (the throughput path — small per-block batches do not saturate the cores). Slice the
        // chunk into zero-copy block views (no per-block byte[] copy; lever #20) and hand them
        // straight to the fold, reusing the same slices we scan here for the era banner.
        MemorySegment seg = MemorySegment.ofArray(bytes);
        List<ImmutableChunk.BlockSlice> slices = ImmutableChunk.blockSlices(seg);
        for (ImmutableChunk.BlockSlice blk : slices) {
          // Byron is two block arms (0 EBB / 1 main); name both "Byron" so the era line prints
          // once.
          String era =
              blk.eraTag() < 2
                  ? "Byron"
                  : Era.forBlockArm(blk.eraTag())
                      .map(Era::displayName)
                      .orElse("arm " + blk.eraTag());
          if (!era.equals(lastEra)) {
            lastEra = era;
            System.out.printf("  → entering %s (chunk %d)%n", era, chunk);
          }
        }
        replay.applyChunkSlices(slices);
        if (progressEvery > 0 && chunk % progressEvery == 0 && chunk > 0) {
          printProgress(replay, chunk, start);
        }
      }
    } finally {
      io.shutdownNow();
    }

    double seconds = (System.nanoTime() - start) / 1e9;
    long totalTx = replay.byronTxApplied() + replay.txApplied();
    System.out.printf(
        "[genesis-replay] done: chunks=%d byronTx=%d segwitTx=%d conservationChecked=%d"
            + " liveUtxo=%d in %.1fs (%.0f tx/s)%n",
        chunk,
        replay.byronTxApplied(),
        replay.txApplied(),
        replay.conservationChecked(),
        replay.utxoSize(),
        seconds,
        totalTx / Math.max(seconds, 1e-9));
    long violations =
        replay.danglingInputs() + replay.witnessViolations() + replay.conservationViolations();
    System.out.printf(
        "[genesis-replay] violations: dangling=%d witness=%d conservation=%d%n",
        replay.danglingInputs(), replay.witnessViolations(), replay.conservationViolations());
    if (violations != 0) {
      System.err.println("[genesis-replay] FAILED — chain did not validate from genesis");
      System.exit(1);
    }
    System.out.println("[genesis-replay] OK — validated from genesis with no violations");
  }

  /**
   * Read chunk {@code c}'s bytes, or {@code null} if it does not exist (end of the ImmutableDB).
   */
  private static byte[] readChunkOrNull(Path dir, int c) throws IOException {
    Path p = dir.resolve(String.format("%05d.chunk", c));
    return Files.isRegularFile(p) ? Files.readAllBytes(p) : null;
  }

  private static void printProgress(MultiEraReplay replay, int chunk, long start) {
    double seconds = (System.nanoTime() - start) / 1e9;
    long totalTx = replay.byronTxApplied() + replay.txApplied();
    System.out.printf(
        "    chunk %d: byronTx=%d segwitTx=%d liveUtxo=%d (%.0f tx/s) viol(d=%d,w=%d,c=%d)%n",
        chunk,
        replay.byronTxApplied(),
        replay.txApplied(),
        replay.utxoSize(),
        totalTx / Math.max(seconds, 1e-9),
        replay.danglingInputs(),
        replay.witnessViolations(),
        replay.conservationViolations());
  }
}
