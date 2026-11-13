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

import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.node.NativeCrypto;
import com.zw3rk.bean.node.mithril.CertifiedRoots;
import com.zw3rk.bean.node.mithril.ImmutableFileReconstructor;
import com.zw3rk.bean.node.mithril.history.BackfillTimers;
import com.zw3rk.bean.node.mithril.history.MithrilCdnClient;
import com.zw3rk.bean.node.mithril.history.MithrilHistoryBackfillMain;
import com.zw3rk.bean.node.mithril.history.StreamedChunkWindow;
import com.zw3rk.bean.node.replay.GenesisFoldSeed;
import com.zw3rk.bean.node.replay.MultiEraReplay;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Properties;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

/**
 * The turbo-sync end-to-end test ({@code make turbo-sync-e2e}).
 *
 * <p>Inputs: the first {@code --chunks} immutable chunks of a Mithril network (default preprod, 12
 * chunks), fetched from the Mithril CDN and checked against the certified digest list (the list is
 * certified against the aggregator's certificate chain and the bundled genesis key), kept in a
 * cache directory ({@code --cache}); a second run with the cache warm opens no connection when the
 * cache holds a certification stamp (see {@link #certify}).
 *
 * <p>Steps, each of which fails the run:
 *
 * <ol>
 *   <li>turbo: {@link TurboChunkSync} over the cached chunks into a fresh {@link ImmutableDb}
 *       (sharded validate + store), every chunk checked against the certified list; the run must
 *       complete with no chain-link or witness violation, store every block, and keep its live
 *       heap (post-GC pool usage) under {@code --max-live-mb};
 *   <li>reference: the conventional fold, one block at a time through {@link
 *       MultiEraReplay#applyBlock} over the same blocks, same genesis seed (no batching, no sharded
 *       store);
 *   <li>the turbo store's tip, block count, UTxO count, total coin and order-independent UTxO
 *       digest equal the reference's, and equal the pinned values in {@code --expected} (the chunks
 *       are immutable and certified, so the pinned values do not move; {@code --update-expected}
 *       rewrites the file).
 * </ol>
 */
public final class TurboSyncE2eMain {

  private TurboSyncE2eMain() {}

  /** The state compared: tip, counts, and an order-independent digest of the UTxO. */
  record Digest(
      long blocks,
      long tipSlot,
      long tipBlockNo,
      String tipHash,
      long utxoCount,
      long totalCoin,
      String utxoDigest) {

    Digest withSlot(long slot) {
      return new Digest(blocks, slot, tipBlockNo, tipHash, utxoCount, totalCoin, utxoDigest);
    }

    Properties toProperties(String network, long chunks) {
      Properties p = new Properties();
      p.setProperty("network", network);
      p.setProperty("chunks", Long.toString(chunks));
      p.setProperty("blocks", Long.toString(blocks));
      p.setProperty("tipSlot", Long.toString(tipSlot));
      p.setProperty("tipBlockNo", Long.toString(tipBlockNo));
      p.setProperty("tipHash", tipHash);
      p.setProperty("utxoCount", Long.toString(utxoCount));
      p.setProperty("totalCoin", Long.toString(totalCoin));
      p.setProperty("utxoDigest", utxoDigest);
      return p;
    }

    static Digest fromProperties(Properties p) {
      return new Digest(
          Long.parseLong(p.getProperty("blocks")),
          Long.parseLong(p.getProperty("tipSlot")),
          Long.parseLong(p.getProperty("tipBlockNo")),
          p.getProperty("tipHash"),
          Long.parseLong(p.getProperty("utxoCount")),
          Long.parseLong(p.getProperty("totalCoin")),
          p.getProperty("utxoDigest"));
    }
  }

  public static void main(String[] args) throws Exception {
    String network = "preprod";
    long chunks = 12;
    Path cache = Path.of("build/e2e-cache/turbo-sync");
    Path work = null;
    Path byron = Path.of("config/e2e/preprod/preprod-byron-genesis.json");
    Path shelley = Path.of("config/e2e/preprod/preprod-shelley-genesis.json");
    Path expected = Path.of("config/e2e/turbo-sync-preprod.expected");
    boolean update = false;
    long maxLiveMb = 1500;
    int fetch = 4;
    for (int i = 0; i < args.length; i++) {
      switch (args[i]) {
        case "--network" -> network = args[++i];
        case "--chunks" -> chunks = Long.parseLong(args[++i]);
        case "--cache" -> cache = Path.of(args[++i]);
        case "--work" -> work = Path.of(args[++i]);
        case "--byron-genesis" -> byron = Path.of(args[++i]);
        case "--shelley-genesis" -> shelley = Path.of(args[++i]);
        case "--expected" -> expected = Path.of(args[++i]);
        case "--update-expected" -> update = true;
        case "--max-live-mb" -> maxLiveMb = Long.parseLong(args[++i]);
        case "--fetch" -> fetch = Integer.parseInt(args[++i]);
        default -> throw new IllegalArgumentException("unknown argument: " + args[i]);
      }
    }
    CertifiedChunkDigests.requireMithrilNetwork(network);
    NativeCrypto.requireLibsodiumEd25519();
    NativeCrypto.installLibsodiumBlake2b();

    Path netCache = cache.resolve(network);
    Files.createDirectories(netCache);
    Path chunkDir = netCache.resolve("immutable");
    Files.createDirectories(chunkDir);
    Path runDir = work != null ? work : Files.createTempDirectory("turbo-sync-e2e");
    deleteRecursively(runDir.resolve("turbo.immutabledb"));
    Files.createDirectories(runDir);

    // 1. Inputs: the certified digest list and the first N chunks.
    long t0 = System.nanoTime();
    CertifiedChunkDigests certified = certify(network, netCache);
    if (certified.chunkCount() < chunks) {
      throw new IllegalStateException(
          "the certified list covers " + certified.chunkCount() + " chunks, " + chunks + " wanted");
    }
    int downloaded = ensureChunks(network, chunkDir, certified, chunks);
    System.out.printf(
        "[e2e] inputs: %d chunks in %s (%d downloaded now, %.1fs)%n",
        chunks, chunkDir, downloaded, (System.nanoTime() - t0) / 1e9);

    // 2. Turbo over exactly the first N chunks.
    GenesisFoldSeed seed = GenesisFoldSeed.read(byron, shelley);
    ChunkSource limited = new LimitedSource(new DirChunkSource(chunkDir), chunks);
    CertifiedChunkSource source = new CertifiedChunkSource(limited, certified);
    LiveHeapSampler sampler = LiveHeapSampler.start();
    long t1 = System.nanoTime();
    Digest turbo;
    TurboChunkSync.Result r;
    try (ImmutableDb db = new ImmutableDb(runDir.resolve("turbo.immutabledb"))) {
      MultiEraReplay replay = seed.newFold(1_000_000);
      ChainStore store =
          new ChainStore(replay, db, ChainStore.MAINNET_BYRON_SLOTS_PER_EPOCH, null, seed, null);
      r =
          new TurboChunkSync(
                  source,
                  store,
                  fetch,
                  TurboChunkSync.DEFAULT_MAX_BUFFERED_BYTES,
                  TurboChunkSync.DEFAULT_EXPECTED_CHUNK_BYTES)
              .run(0);
      var tip = db.tip().orElseThrow(() -> new IllegalStateException("turbo stored no block"));
      turbo = digestOf(replay, db.size(), tip.slotNo(), tip.blockNo(), tip.hash());
    }
    long liveMb = sampler.stop() >> 20;
    System.out.printf(
        "[e2e] turbo: chunks=%d stored=%d chainLinkViol=%d witnessViol=%d in %.1fs, live heap"
            + " peak %d MB (bound %d MB)%n",
        r.chunksApplied(),
        r.blocksStored(),
        r.chainLinkViolations(),
        r.witnessViolations(),
        (System.nanoTime() - t1) / 1e9,
        liveMb,
        maxLiveMb);
    check(r.chunksApplied() == chunks, "turbo applied " + r.chunksApplied() + " of " + chunks);
    check(r.chainLinkViolations() == 0, "chain-link violations: " + r.chainLinkViolations());
    check(r.witnessViolations() == 0, "witness violations: " + r.witnessViolations());
    check(r.blocksStored() == turbo.blocks(), "stored count differs from the store's size");
    check(
        liveMb <= maxLiveMb, "live heap " + liveMb + " MB exceeds the bound " + maxLiveMb + " MB");

    // 3. The conventional reference: block by block, no batching.
    long t2 = System.nanoTime();
    Digest reference = referenceFold(chunkDir, chunks, seed);
    System.out.printf(
        "[e2e] reference fold: %d blocks in %.1fs%n",
        reference.blocks(), (System.nanoTime() - t2) / 1e9);
    System.out.println("[e2e] turbo     = " + turbo);
    System.out.println("[e2e] reference = " + reference);
    check(turbo.withSlot(-1).equals(reference), "turbo state differs from the conventional fold");

    // 4. The pinned expectation.
    if (update) {
      Files.createDirectories(expected.toAbsolutePath().getParent());
      var out = new java.io.StringWriter();
      Properties p = turbo.toProperties(network, chunks);
      new TreeMap<>(p).forEach((k, v) -> out.write(k + "=" + v + "\n"));
      Files.writeString(
          expected,
          "# turbo-sync-e2e pinned expectation: chunks 0..N-1 of the Mithril-certified "
              + network
              + " chain.\n# Immutable and certified, so these do not move. Rewrite with"
              + " --update-expected.\n"
              + out);
      System.out.println("[e2e] wrote " + expected);
    } else {
      Properties p = new Properties();
      try (var in = Files.newBufferedReader(expected)) {
        p.load(in);
      }
      check(
          p.getProperty("chunks").equals(Long.toString(chunks))
              && p.getProperty("network").equals(network),
          "the pinned expectation is for network "
              + p.getProperty("network")
              + " chunks "
              + p.getProperty("chunks"));
      Digest pinned = Digest.fromProperties(p);
      System.out.println("[e2e] pinned    = " + pinned);
      check(turbo.equals(pinned), "turbo state differs from the pinned expectation " + expected);
    }
    System.out.printf("[e2e] PASS (%.1fs total)%n", (System.nanoTime() - t0) / 1e9);
  }

  // ---------------------------------------------------------------- inputs

  /**
   * The certified digest list. Online: fetched from the aggregator and certified against its
   * certificate chain, then cached with a stamp (the list's SHA-256). Offline (the aggregator is
   * unreachable) a cached list is used only if its SHA-256 equals the stamp written when it was
   * certified; the chunks are checked against it either way.
   */
  static CertifiedChunkDigests certify(String network, Path netCache) throws Exception {
    Path json = netCache.resolve("digests.json");
    Path stamp = netCache.resolve("digests.certified.sha256");
    try {
      byte[] fresh =
          MithrilHistoryBackfillMain.fetchDigests(CertifiedChunkDigests.defaultDigestsUrl(network));
      CertifiedRoots roots = CertifiedRoots.forNetwork(network, null);
      CertifiedChunkDigests c =
          CertifiedChunkDigests.certify(
              fresh, MithrilHistoryBackfillMain.liveCertifier(roots, BackfillTimers.disabled()));
      Files.write(json, fresh);
      Files.writeString(stamp, sha256Hex(fresh) + "\n");
      System.out.println("[e2e] digest list certified online: " + c.chunkCount() + " chunks");
      return c;
    } catch (IOException e) {
      if (!Files.exists(json) || !Files.exists(stamp)) {
        throw e;
      }
      byte[] cached = Files.readAllBytes(json);
      if (!sha256Hex(cached).equals(Files.readString(stamp).trim())) {
        throw new IOException("cached digest list does not match its certification stamp", e);
      }
      System.out.println("[e2e] OFFLINE (" + e + "): using the digest list certified earlier");
      return CertifiedChunkDigests.certify(cached, bytes -> {});
    }
  }

  /** Download (and certify, chunk by chunk) the chunks missing from {@code dir}, 6 at a time. */
  static int ensureChunks(String network, Path dir, CertifiedChunkDigests certified, long n)
      throws Exception {
    var fetched = new java.util.concurrent.atomic.AtomicInteger();
    List<Long> missing = new ArrayList<>();
    for (long c = 0; c < n; c++) {
      Path file = dir.resolve(String.format("%05d.chunk", c));
      if (Files.exists(file)) {
        try {
          certified.requireChunk(c, Files.readAllBytes(file));
          continue;
        } catch (RuntimeException bad) {
          System.out.println("[e2e] cached chunk " + c + " is not the certified file: refetching");
          Files.delete(file);
        }
      }
      missing.add(c);
    }
    if (missing.isEmpty()) {
      return 0;
    }
    MithrilCdnClient cdn = new MithrilCdnClient(StreamedChunkWindow.defaultCdnTemplate(network));
    var pool = java.util.concurrent.Executors.newFixedThreadPool(6);
    try {
      List<java.util.concurrent.Future<?>> fs = new ArrayList<>();
      for (long c : missing) {
        fs.add(
            pool.submit(
                () -> {
                  ImmutableFileReconstructor.Trio trio = fetchWithRetry(cdn, c);
                  certified.requireChunk(c, trio.chunk());
                  Path file = dir.resolve(String.format("%05d.chunk", c));
                  Path part = dir.resolve(file.getFileName() + ".part");
                  Files.write(part, trio.chunk());
                  Files.move(part, file, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                  fetched.incrementAndGet();
                  return null;
                }));
      }
      for (var f : fs) {
        f.get();
      }
    } finally {
      pool.shutdownNow();
      cdn.close();
    }
    return fetched.get();
  }

  private static ImmutableFileReconstructor.Trio fetchWithRetry(MithrilCdnClient cdn, long c)
      throws Exception {
    IOException last = null;
    for (int attempt = 1; attempt <= 4; attempt++) {
      try {
        return cdn.fetch(c);
      } catch (IOException e) {
        last = e;
        Thread.sleep(2000L * attempt);
      }
    }
    throw last;
  }

  /** Only the first {@code limit} chunks of a directory. */
  private record LimitedSource(ChunkSource delegate, long limit) implements ChunkSource {
    @Override
    public long chunkCount() {
      return Math.min(limit, delegate.chunkCount());
    }

    @Override
    public byte[] fetchChunk(long index) {
      return delegate.fetchChunk(index);
    }
  }

  // ------------------------------------------------------------- reference

  /** The conventional fold: blocks one at a time, in chain order, no sharded store. */
  static Digest referenceFold(Path chunkDir, long chunks, GenesisFoldSeed seed) throws Exception {
    MultiEraReplay replay = seed.newFold(1_000_000);
    long blocks = 0;
    byte[] hash = null;
    boolean seeded = false;
    for (long c = 0; c < chunks; c++) {
      byte[] chunk = Files.readAllBytes(chunkDir.resolve(String.format("%05d.chunk", c)));
      for (ImmutableChunk.Block b : ImmutableChunk.blocks(chunk)) {
        byte[] raw = b.raw();
        if (!seeded) {
          // Byron-first networks (mainnet, preprod): the genesis outputs exist before block 0.
          seed.seedInto(replay, true);
          seeded = true;
        }
        replay.applyBlock(raw);
        blocks++;
        hash = ChainStore.headerHashOf(raw);
      }
    }
    // The slot is not independently known here (the block metadata decoder is the store's); the
    // tip hash, the block count (the chain's block number is count - 1) and the UTxO are.
    return digestOf(replay, blocks, -1, blocks - 1, hash);
  }

  static Digest digestOf(MultiEraReplay replay, long blocks, long slot, long blockNo, byte[] hash) {
    MessageDigest sha = sha256();
    BigInteger[] sum = {BigInteger.ZERO};
    long[] coin = {0};
    long[] count = {0};
    BigInteger mod = BigInteger.ONE.shiftLeft(256);
    replay.forEachUtxo(
        (txId, index, c) -> {
          sha.reset();
          sha.update(txId, 0, 32);
          sha.update(Long.toString(index).getBytes(StandardCharsets.US_ASCII));
          sha.update((byte) ':');
          sha.update(Long.toString(c).getBytes(StandardCharsets.US_ASCII));
          // Order-independent: shards and insertion order differ between the two folds.
          sum[0] = sum[0].add(new BigInteger(1, sha.digest())).mod(mod);
          coin[0] += c;
          count[0]++;
        });
    return new Digest(
        blocks,
        slot,
        blockNo,
        HexFormat.of().formatHex(hash),
        count[0],
        coin[0],
        String.format("%064x", sum[0]));
  }

  // --------------------------------------------------------------- helpers

  /** Samples the post-GC usage of the heap pools: an estimate of the live set, not garbage. */
  static final class LiveHeapSampler {
    private final AtomicLong peak = new AtomicLong();
    private volatile boolean run = true;
    private final Thread thread;

    private LiveHeapSampler() {
      thread =
          Thread.ofPlatform()
              .daemon()
              .name("live-heap-sampler")
              .unstarted(
                  () -> {
                    while (run) {
                      peak.accumulateAndGet(liveNow(), Math::max);
                      try {
                        Thread.sleep(100);
                      } catch (InterruptedException e) {
                        return;
                      }
                    }
                  });
    }

    static LiveHeapSampler start() {
      LiveHeapSampler s = new LiveHeapSampler();
      s.thread.start();
      return s;
    }

    private static long liveNow() {
      long sum = 0;
      for (MemoryPoolMXBean p : ManagementFactory.getMemoryPoolMXBeans()) {
        if (p.getType() == MemoryType.HEAP && p.getCollectionUsage() != null) {
          sum += p.getCollectionUsage().getUsed();
        }
      }
      return sum;
    }

    /** The peak live bytes seen. */
    long stop() {
      run = false;
      peak.accumulateAndGet(liveNow(), Math::max);
      return peak.get();
    }
  }

  private static void check(boolean ok, String message) {
    if (!ok) {
      System.err.println("[e2e] FAIL: " + message);
      System.exit(1);
    }
  }

  private static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static String sha256Hex(byte[] b) {
    return HexFormat.of().formatHex(sha256().digest(b));
  }

  private static void deleteRecursively(Path p) throws IOException {
    if (!Files.exists(p)) {
      return;
    }
    try (Stream<Path> s = Files.walk(p)) {
      List<Path> all = new ArrayList<>(s.sorted(Comparator.reverseOrder()).toList());
      for (Path q : all) {
        Files.delete(q);
      }
    }
  }
}
