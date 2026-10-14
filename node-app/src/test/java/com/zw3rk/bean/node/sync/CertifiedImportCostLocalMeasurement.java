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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.zw3rk.bean.node.mithril.ImmutableBlock;
import com.zw3rk.bean.node.mithril.ImmutableChunkInfo;
import com.zw3rk.bean.node.mithril.ImmutableFileReconstructor;
import com.zw3rk.bean.node.mithril.MithrilImmutableDigester;
import com.zw3rk.bean.node.mithril.history.GenesisAnchors;
import com.zw3rk.bean.node.replay.GenesisFoldSeed;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.lang.management.BufferPoolMXBean;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * C7, step 5 of the remediation (the owner's performance rule: instrument, then measure): what the
 * certified-chunk check costs on both import paths, with the check on and off, on a span of real
 * mainnet chunks from the genesis. A measurement, not a gate: it asserts only that both modes store
 * the same blocks. One mode per JVM, so the modes do not share a warm JIT or a heap.
 *
 * <p>Local only, opt-in, real data never committed: {@code
 * -Dcardano.bean.mithril.realdata.dir=<dir>} with {@code b162-span/} holding mainnet chunks {@code
 * 00000.. } contiguously (each {@code .chunk}/{@code .secondary}), the aggregator's digest list as
 * {@code digests.json} and {@code mainnet-byron-genesis.json}; and the environment variable {@code
 * BEAN_CERTIFY_MEASURE} set to one of:
 *
 * <ul>
 *   <li>{@code chunk-on} / {@code chunk-off}: the chunk tool's pipeline ({@link TurboChunkSync}, 8
 *       fetchers) over the directory, with or without {@link CertifiedChunkSource};
 *   <li>{@code peer-on} / {@code peer-off}: the peer tool's store path, fed the chunks cut as a
 *       cardano-node's BlockFetch server reads them and received as the tool stores them, in
 *       batches of 16,000 blocks (as {@link FromGenesisSync} drains its units), with or without
 *       {@link CertifiedChunkStore}; both modes store every chunk but the last;
 *   <li>{@code check}: the check alone on every chunk of {@code b162-real-chunks/} (one per era):
 *       decode, rebuild, SHA-256.
 * </ul>
 *
 * <p>The check's own phase timers are on in the {@code -on} modes. The list is used as the
 * aggregator served it; its certification (a one-time chain walk) is not part of what is measured.
 */
final class CertifiedImportCostLocalMeasurement {

  private static final String DIR =
      System.getProperty(
          Regression_c7_blockfetch_bytes_rebuild_the_certified_chunk_in_every_era.PROPERTY);
  private static final String MODE = System.getenv("BEAN_CERTIFY_MEASURE");
  private static final ImmutableChunkInfo MAINNET = ImmutableChunkInfo.forNetwork("mainnet");
  private static final int DRAIN_BLOCKS = 16_000;

  @Test
  void measure(@TempDir Path dir) throws Exception {
    assumeTrue(DIR != null && !DIR.isBlank(), "opt-in: set the real-data directory");
    assumeTrue(MODE != null && !MODE.isBlank(), "opt-in: set BEAN_CERTIFY_MEASURE");
    if (MODE.equals("check")) {
      checkAlone(Path.of(DIR).resolve("b162-real-chunks"));
      return;
    }
    Path span = Path.of(DIR).resolve("b162-span");
    assumeTrue(Files.exists(span.resolve("00000.chunk")), "no span under " + span);
    int chunks = 0;
    while (Files.exists(span.resolve(MithrilImmutableDigester.fileName(chunks, "chunk")))) {
      chunks++;
    }
    CertifiedChunkDigests certified =
        CertifiedChunkDigests.certify(Files.readAllBytes(span.resolve("digests.json")), j -> {});
    try (ImmutableDb db = new ImmutableDb(dir.resolve("measure.db"))) {
      ChainStore store = store(span, db);
      String timers;
      long t0 = System.nanoTime();
      switch (MODE) {
        case "chunk-on", "chunk-off" -> {
          ChunkSource source = new DirChunkSource(onlyChunks(span, dir.resolve("chunks"), chunks));
          CertifiedChunkSource gate =
              MODE.equals("chunk-on") ? new CertifiedChunkSource(source, certified, true) : null;
          new TurboChunkSync(gate != null ? gate : source, store, 8).run(0);
          timers = gate != null ? gate.timerLine() : "";
        }
        case "peer-on", "peer-off" -> {
          CertifiedChunkStore gate =
              MODE.equals("peer-on")
                  ? new CertifiedChunkStore(store, db, certified, MAINNET, true)
                  : null;
          SyncStore target = gate != null ? gate : store;
          List<byte[]> batch = new ArrayList<>();
          for (int c = 0; c < chunks; c++) {
            List<byte[]> blocks = servedAndStored(span, c);
            // Both modes store chunks 0..n-2: the check holds the last chunk until the next
            // begins, so it is given the last chunk's first block and the other mode stops before.
            List<byte[]> feed =
                c < chunks - 1 ? blocks : gate != null ? blocks.subList(0, 1) : List.of();
            for (byte[] b : feed) {
              batch.add(b);
              if (batch.size() == DRAIN_BLOCKS) {
                target.applyAndStore(batch);
                batch = new ArrayList<>();
              }
            }
          }
          if (!batch.isEmpty()) {
            target.applyAndStore(batch);
          }
          timers = gate != null ? gate.timerLine() : "";
        }
        default -> throw new IllegalArgumentException("unknown BEAN_CERTIFY_MEASURE " + MODE);
      }
      long wall = System.nanoTime() - t0;
      long stored = db.size();
      System.gc();
      long heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
      long direct =
          ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class).stream()
              .filter(p -> p.getName().equals("direct"))
              .mapToLong(BufferPoolMXBean::getMemoryUsed)
              .sum();
      System.out.printf(
          "[measure] mode=%s chunks=%d stored=%d wall=%.1f ms rate=%.0f blocks/s heapAfterGc=%d"
              + " MiB direct=%d MiB %s%n",
          MODE,
          chunks,
          stored,
          wall / 1e6,
          stored / (wall / 1e9),
          heap >> 20,
          direct >> 20,
          timers);
      assertEquals(
          MODE.startsWith("chunk")
              ? expectedBlocks(span, chunks)
              : expectedBlocks(span, chunks - 1),
          stored);
    }
  }

  /** The check alone, per real chunk of each era: decode, rebuild, SHA-256 of the three files. */
  private static void checkAlone(Path real) throws IOException {
    CertifiedChunkDigests certified =
        CertifiedChunkDigests.certify(Files.readAllBytes(real.resolve("digests.json")), j -> {});
    MithrilImmutableDigester digester = new MithrilImmutableDigester(MAINNET);
    for (long c : new long[] {0, 1, 2, 209, 800, 1100, 2026, 3618, 9220}) {
      Path f = real.resolve(MithrilImmutableDigester.fileName(c, "chunk"));
      if (!Files.exists(f)) {
        continue;
      }
      List<byte[]> blocks = servedAndStored(real, c);
      long bytes = Files.size(f);
      long best = Long.MAX_VALUE;
      for (int round = 0; round < 5; round++) {
        long t0 = System.nanoTime();
        List<ImmutableBlock> ib = new ArrayList<>(blocks.size());
        for (byte[] b : blocks) {
          ib.add(CertifiedChunkStore.immutableBlock(b, MAINNET));
        }
        ImmutableFileReconstructor.Trio trio = digester.reconstructChunk(c, ib, true);
        certified.requireTrio(c, trio);
        best = Math.min(best, System.nanoTime() - t0);
      }
      System.out.printf(
          "[measure] check-alone chunk=%d blocks=%d bytes=%d best-of-5=%.1f ms (%.0f MB/s)%n",
          c, blocks.size(), bytes, best / 1e6, bytes / 1e6 / (best / 1e9));
    }
  }

  private static List<byte[]> servedAndStored(Path dir, long chunkNo) throws IOException {
    List<byte[]> out = new ArrayList<>();
    for (byte[] piece :
        Regression_c7_blockfetch_bytes_rebuild_the_certified_chunk_in_every_era.servedPieces(
            Files.readAllBytes(dir.resolve(MithrilImmutableDigester.fileName(chunkNo, "chunk"))),
            Files.readAllBytes(
                dir.resolve(MithrilImmutableDigester.fileName(chunkNo, "secondary"))))) {
      out.add(
          Regression_c7_blockfetch_bytes_rebuild_the_certified_chunk_in_every_era.asStored(piece));
    }
    return out;
  }

  private static long expectedBlocks(Path span, int chunks) {
    long n = 0;
    for (int c = 0; c < chunks; c++) {
      try {
        n +=
            Files.size(span.resolve(MithrilImmutableDigester.fileName(c, "secondary")))
                / ImmutableFileReconstructor.SECONDARY_ENTRY_SIZE;
      } catch (IOException e) {
        throw new java.io.UncheckedIOException(e);
      }
    }
    return n;
  }

  /** A directory holding only the span's {@code .chunk} files, as the chunk tool reads them. */
  private static Path onlyChunks(Path span, Path to, int chunks) throws IOException {
    Files.createDirectories(to);
    for (int c = 0; c < chunks; c++) {
      String name = MithrilImmutableDigester.fileName(c, "chunk");
      Files.createSymbolicLink(to.resolve(name), span.resolve(name).toRealPath());
    }
    return to;
  }

  /** The tools' store on mainnet: the genesis, the fold, the configured genesis hash. */
  private static ChainStore store(Path span, ImmutableDb db) {
    GenesisFoldSeed seed = GenesisFoldSeed.read(span.resolve("mainnet-byron-genesis.json"), null);
    return new ChainStore(
        seed.newFold(1 << 20),
        db,
        ChainStore.MAINNET_BYRON_SLOTS_PER_EPOCH,
        HexFormat.of().parseHex(GenesisAnchors.MAINNET_HEX),
        seed,
        null);
  }
}
