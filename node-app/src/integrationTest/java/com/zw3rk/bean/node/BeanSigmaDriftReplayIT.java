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

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.localclient.RawUtxoBootstrap;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * §35 σ-drift reproduction harness: seed a {@link LedgerStateTracker} from the epoch-1329 Preview
 * snapshot <em>byte-for-byte as {@code FullNodeMain} does</em>, then replay the real on-chain
 * blocks (read from the local cardano-node ImmutableDB chunks via {@link ImmutableChunk}) through
 * it — crossing the 1329→1330→1331→1332 boundaries (each a real {@code freezeLiveSnapshot} + reward
 * update) — and inspect bean's self-frozen pool distribution for epoch 1332.
 *
 * <p>Live evidence (the fresh certified epoch-1332 snapshot) shows the tracked pools
 * pool-a/b/c/d/j hold real delegated stake at epoch 1332. pool-b…pool-j were delegated
 * <em>after</em> epoch 1329 (the certified 1329 distribution lists only pool-a), so they enter bean
 * only via the replayed blocks. The bug: bean's self-frozen mark drops these followed pools, so by
 * epoch 1332 the producer leads ~0 slots. Reproduces that offline (RED before the fix), becomes the
 * regression once green.
 *
 * <p>Heavy + fixture-gated: needs the epoch-1329 snapshot (state+tables) and the local ImmutableDB
 * chunk directory spanning through epoch 1332. Skipped if absent. Point with {@code
 * -Dsigma.snapshot=…/ledger/<slot>} and {@code -Dsigma.immutable=…/db/immutable}, or place both
 * under the {@link SnapshotFixtures} root.
 */
final class BeanSigmaDriftReplayIT {

  private static final long TARGET_EPOCH = 1332;
  private static final long PREVIEW_MAGIC = 2;
  private static final int TESTNET = 0;
  private static final long PREVIEW_EPOCH_LENGTH = 86_400L;
  // Preview cardano-node ImmutableDB chunk ≈ epoch/20 slots (immutable file 26636 ≈ epoch 1332);
  // only used as a search seed — the start chunk is then pinned by first-block slot.
  private static final long APPROX_SLOTS_PER_CHUNK = 4_320L;

  // The ten pools this replay tracks, keyed by the first 6 bytes of their 28-byte pool id as they
  // appear in the epoch-1332 Preview fixture, mapped to a fixture label. The bytes are the only way
  // to find those pools in a real snapshot, so every assertion below would go vacuous without them;
  // the labels carry no identity. pool-b…pool-j have real certified stake at epoch 1332;
  // pool-e/pool-g legitimately σ=0 (no delegators).
  private static final Map<String, String> TRACKED =
      Map.ofEntries(
          Map.entry("49ce724ccef4", "pool-a"), Map.entry("83232a31a7f3", "pool-b"),
          Map.entry("f1944857489a", "pool-c"), Map.entry("e5344c3cc284", "pool-d"),
          Map.entry("98c8abb2d4bc", "pool-e"), Map.entry("d5854d7bc2e5", "pool-f"),
          Map.entry("25267055211d", "pool-g"), Map.entry("0505176ec91c", "pool-h"),
          Map.entry("e28eb38204b5", "pool-i"), Map.entry("63284bbf1e56", "pool-j"));

  private static final Path SNAPSHOT =
      Path.of(
          System.getProperty(
              "sigma.snapshot", SnapshotFixtures.path("preview/ledger/114911284")));
  private static final Path IMMUTABLE =
      Path.of(System.getProperty("sigma.immutable", SnapshotFixtures.path("preview/immutable")));

  private static String trackedLabel(byte[] poolId) {
    String hex = HexFormat.of().formatHex(poolId);
    for (Map.Entry<String, String> e : TRACKED.entrySet()) {
      if (hex.startsWith(e.getKey())) {
        return e.getValue();
      }
    }
    return null;
  }

  /** Sorted chunk numbers in the ImmutableDB directory. */
  private static long[] chunkNumbers() throws Exception {
    try (var s = Files.list(IMMUTABLE)) {
      return s.map(p -> p.getFileName().toString())
          .filter(n -> n.endsWith(".chunk"))
          .mapToLong(n -> Long.parseLong(n.substring(0, n.length() - ".chunk".length())))
          .sorted()
          .toArray();
    }
  }

  private static List<ImmutableChunk.Block> readChunk(long n) throws Exception {
    String name = String.format("%05d.chunk", n);
    return ImmutableChunk.blocks(Files.readAllBytes(IMMUTABLE.resolve(name)));
  }

  /** Slot of the first decodable block in chunk {@code n}, or {@code -1} if empty. */
  private static long firstSlot(long n) throws Exception {
    for (ImmutableChunk.Block b : readChunk(n)) {
      try {
        return BlockView.decode(b.raw()).header().slot();
      } catch (RuntimeException ignore) {
        // skip an undecodable leading item; try the next
      }
    }
    return -1;
  }

  @Test
  @Timeout(1800)
  void replayReproducesBeanSigmaDriftAtEpoch1332() throws Exception {
    Path stateFile = SNAPSHOT.resolve("state");
    Path tablesFile = SNAPSHOT.resolve("tables");
    Assumptions.assumeTrue(Files.isRegularFile(stateFile), "snapshot state absent: " + stateFile);
    Assumptions.assumeTrue(
        Files.isRegularFile(tablesFile), "snapshot tables absent: " + tablesFile);
    Assumptions.assumeTrue(Files.isDirectory(IMMUTABLE), "immutable db absent: " + IMMUTABLE);

    byte[] state = Files.readAllBytes(stateFile);
    LedgerPoint basePoint = SnapshotLoader.loadChainPoint(state);
    long snapSlot = basePoint.slot();
    long snapEpoch = SnapshotLoader.loadEpoch(state);
    System.out.printf(
        "[σ-drift] snapshot epoch=%d slot=%d → replaying to epoch %d%n",
        snapEpoch, snapSlot, TARGET_EPOCH);

    // Pin the start chunk: binary-search by first-block slot in a window around the seed guess, so
    // we never read the 14G of pre-snapshot chunks (and never touch pre-Conway low chunks).
    long[] chunks = chunkNumbers();
    Assumptions.assumeTrue(chunks.length > 0, "no .chunk files in " + IMMUTABLE);
    long guess = snapSlot / APPROX_SLOTS_PER_CHUNK;
    int lo = idx(chunks, guess - 60), hi = idx(chunks, guess + 60);
    int startIdx = lo;
    while (lo <= hi) {
      int mid = (lo + hi) >>> 1;
      long fs = firstSlot(chunks[mid]);
      if (fs >= 0 && fs <= snapSlot) {
        startIdx = mid;
        lo = mid + 1;
      } else {
        hi = mid - 1;
      }
    }
    startIdx = Math.max(0, startIdx - 1); // one extra chunk of margin before the snapshot point
    System.out.printf(
        "[σ-drift] start chunk %05d (firstSlot=%d) of %d chunks%n",
        chunks[startIdx], firstSlot(chunks[startIdx]), chunks.length);

    Path tmp = Files.createTempDirectory("sigma-drift");
    try (RawUtxoStore rawUtxo =
        RawUtxoBootstrap.fromTables(tablesFile, TESTNET, tmp.resolve("u"))) {
      LsmUtxoStore overlay =
          LsmUtxoStore.create(tmp.resolve("overlay-lsm"), BloomFilter.DEFAULT_BITS_PER_KEY);
      SnapshotUtxoLsm utxo =
          new SnapshotUtxoLsm(tablesFile, TESTNET, rawUtxo, overlay, basePoint, null);
      LedgerStateTracker tracker =
          FullNodeMain.buildLedgerStateTracker(
              state, utxo, "preview", PREVIEW_MAGIC, java.util.Optional.empty(), null);
      assertNotNull(tracker, "tracker must seed from the snapshot");

      // Seed-vs-follow: which tracked pools are in the snapshot's nesPd (so seedPoolVrf registers
      // their VRF key)? Those NOT here must be registered by a FOLLOWED pool-registration cert
      // during the replay. The live multi-peer drops pool-b…pool-j with registered=false despite
      // their delegations — so the question is whether their registration is seeded (then a seed
      // bug) or followed.
      java.util.Set<String> seededRegistered = new java.util.TreeSet<>();
      for (PoolDistribution.PoolStake p : SnapshotLoader.loadPoolDistr(state).pools()) {
        String lbl = trackedLabel(p.poolId());
        if (lbl != null) {
          seededRegistered.add(lbl);
        }
      }
      System.out.println(
          "[σ-drift] tracked pools registered in the SEED nesPd (seedPoolVrf): "
              + seededRegistered);
      // After ALL seed calls (seedPoolVrf + seedPoolParams + …): which tracked pools end up in
      // registeredPools? If pool-b…pool-j are absent here, their VRF key must come from a FOLLOWED
      // pool-registration cert during the replay (then the multi-peer follow is what drops it).
      java.util.Set<String> seedRegTracked = new java.util.TreeSet<>();
      for (String pid : tracker.ledgerState().registeredPoolIds()) {
        String lbl = trackedLabel(HexFormat.of().parseHex(pid));
        if (lbl != null) {
          seedRegTracked.add(lbl);
        }
      }
      System.out.println(
          "[σ-drift] tracked pools registered after ALL seed calls: " + seedRegTracked);
      // Decisive for the fix direction: are pool-b…pool-j in the snapshot's FULL registered-pool
      // set (psStakePools, the source of loadStakePoolParams) even though they are absent from
      // nesPd? If so, seeding VRF keys from psStakePools — not just nesPd — registers them
      // deterministically at bootstrap, independent of any followed re-registration the multi-peer
      // follow drops.
      java.util.Set<String> inPsStakePools = new java.util.TreeSet<>();
      for (String pid : SnapshotLoader.loadStakePoolParams(state).keySet()) {
        String lbl = trackedLabel(HexFormat.of().parseHex(pid));
        if (lbl != null) {
          inPsStakePools.add(lbl);
        }
      }
      System.out.println(
          "[σ-drift] tracked pools in psStakePools (full registered set): " + inPsStakePools);

      // σ-drift #35 regression: every pool registered in the snapshot (psStakePools) must have its
      // VRF key seeded into registeredPools at bootstrap — otherwise a zero-stake-at-snapshot pool
      // is dropped from the leader distribution the moment it gains delegated stake. Before the fix
      // only pool-a (the one in nesPd) was seeded; the FullNodeMain seedPoolVrfKeys(loadStakePool-
      // VrfKeys) call now seeds the full set.
      assertTrue(
          seedRegTracked.containsAll(inPsStakePools),
          "every registered pool's VRF key must be seeded (σ-drift #35): psStakePools="
              + inPsStakePools
              + " but only seeded="
              + seedRegTracked);

      // Fold forward, buffering each applied (point, raw) so we can replay a reorg across the
      // 1330→1331 boundary. Stop ~80 blocks past the boundary so the boundary is well within the
      // bounded undo journal (k=2160), i.e. a realistic ≤k reorg.
      long boundarySlot = (TARGET_EPOCH - 1) * PREVIEW_EPOCH_LENGTH; // 1331 start = 114998400
      java.util.List<LedgerPoint> pts = new java.util.ArrayList<>();
      java.util.List<byte[]> raws = new java.util.ArrayList<>();
      int crossIdx = -1;
      long applied = 0;
      boolean stop = false;
      for (int ci = startIdx; ci < chunks.length && !stop; ci++) {
        for (ImmutableChunk.Block raw : readChunk(chunks[ci])) {
          BlockView bv;
          try {
            bv = BlockView.decode(raw.raw());
          } catch (RuntimeException e) {
            continue;
          }
          if (!bv.isConway()) {
            continue;
          }
          long slot = bv.header().slot();
          if (slot <= snapSlot) {
            continue; // pre-snapshot block in the boundary chunk
          }
          if (slot / PREVIEW_EPOCH_LENGTH >= TARGET_EPOCH) {
            stop = true; // never fold epoch-1332 blocks; pd(1332) is the mark at epoch 1331
            break;
          }
          LedgerPoint point = new LedgerPoint(slot, bv.headerHash());
          tracker.applyBlock(point, raw.raw());
          pts.add(point);
          raws.add(raw.raw());
          applied++;
          if (crossIdx < 0 && slot >= boundarySlot) {
            crossIdx = pts.size() - 1; // first epoch-1331 block
          }
          if (crossIdx >= 0 && pts.size() - crossIdx >= 80) {
            stop = true; // stopped ~80 blocks into epoch 1331
            break;
          }
        }
      }
      long reached = tracker.ledgerState().currentEpoch();
      System.out.printf(
          "[σ-drift] replayed %d blocks; tracker at epoch %d (crossIdx=%d)%n",
          applied, reached, crossIdx);
      // pd(1332) is the mark once the tracker is at epoch 1331 (current+1 → mark, frozen at the
      // 1330→1331 boundary) — the identical second self-freeze the live node uses as its set at
      // epoch 1332. So reaching 1331 suffices; crossing into 1332 is not required (and the local
      // chunks end at that boundary anyway).
      Assumptions.assumeTrue(
          reached >= TARGET_EPOCH - 1, "chunks did not reach epoch " + (TARGET_EPOCH - 1));

      // (1) Forward fold across the boundary — the certified-correct baseline (proven elsewhere).
      Map<String, Long> forward = trackedStakes(tracker, "forward (no reorg)");
      for (String lbl : List.of("pool-b", "pool-c", "pool-d", "pool-j")) {
        assertTrue(
            forward.getOrDefault(lbl, 0L) > 0,
            lbl + " must be present in the forward self-freeze (baseline)");
      }
      Assumptions.assumeTrue(crossIdx >= 0, "did not cross into epoch " + (TARGET_EPOCH - 1));

      // (2) Reorg across the 1330→1331 boundary: roll back ~40 blocks BEFORE the boundary (still
      // epoch 1330, well within k), then re-apply the identical blocks. A precise rollback makes
      // this an identity — pd(1332) (the mark re-frozen at the re-crossed boundary) must be
      // byte-identical. If followed pools drop here, the σ-drift is in the reorg/rollback path.
      int anchor = Math.max(0, crossIdx - 40);
      System.out.printf(
          "[σ-drift] reorg: rollback to block %d (slot %d, epoch %d), re-apply %d blocks across the"
              + " boundary%n",
          anchor,
          pts.get(anchor).slot(),
          pts.get(anchor).slot() / PREVIEW_EPOCH_LENGTH,
          pts.size() - anchor - 1);
      tracker.rollbackTo(pts.get(anchor));
      for (int i = anchor + 1; i < pts.size(); i++) {
        tracker.applyBlock(pts.get(i), raws.get(i));
      }
      Map<String, Long> afterReorg = trackedStakes(tracker, "after reorg (rollback+re-apply)");

      // The reorg must be an identity for the leadership distribution.
      for (String lbl : List.of("pool-a", "pool-b", "pool-c", "pool-d", "pool-f", "pool-j")) {
        assertTrue(
            afterReorg.getOrDefault(lbl, 0L).equals(forward.getOrDefault(lbl, 0L)),
            lbl
                + " stake changed across a rollback+re-apply: forward="
                + forward.getOrDefault(lbl, 0L)
                + " afterReorg="
                + afterReorg.getOrDefault(lbl, 0L)
                + " (σ-drift #35 — imprecise reorg rollback)");
      }
    } finally {
      try (var paths = Files.walk(tmp)) {
        paths.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
      }
    }
  }

  /** Capture + dump the tracked pools' stake in the tracker's pd(TARGET_EPOCH). */
  private static Map<String, Long> trackedStakes(LedgerStateTracker tracker, String label) {
    Optional<PoolDistribution> pd = tracker.poolDistributionForEpoch(TARGET_EPOCH);
    assertTrue(
        pd.isPresent(),
        "epoch " + TARGET_EPOCH + " distribution must be derivable (" + label + ")");
    Map<String, Long> tracked = new java.util.TreeMap<>();
    for (PoolDistribution.PoolStake p : pd.get().pools()) {
      String lbl = trackedLabel(p.poolId());
      if (lbl != null) {
        tracked.put(lbl, p.totalStake());
      }
    }
    System.out.printf(
        "[σ-drift] %s: epoch %d pd has %d pools, totalActiveStake=%d%n",
        label, TARGET_EPOCH, pd.get().pools().size(), pd.get().totalActiveStake());
    for (String lbl :
        List.of("pool-a", "pool-b", "pool-c", "pool-d", "pool-e", "pool-f", "pool-j")) {
      System.out.printf("[σ-drift]   %-7s stake=%d%n", lbl, tracked.getOrDefault(lbl, 0L));
    }
    return tracked;
  }

  /** Index of the first chunk number >= {@code target} (clamped into range). */
  private static int idx(long[] chunks, long target) {
    int i = 0;
    while (i < chunks.length && chunks[i] < target) {
      i++;
    }
    return Math.min(Math.max(i, 0), chunks.length - 1);
  }
}
