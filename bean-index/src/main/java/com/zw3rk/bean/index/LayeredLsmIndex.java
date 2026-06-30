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
package com.zw3rk.bean.index;

import com.zw3rk.bean.index.QueryIndex.MintEvent;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.Credential;
import java.math.BigInteger;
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
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * A live index over a read-only LSM/off-heap base and an on-heap rollback-aware overlay.
 *
 * <p>The base contains a settled from-genesis generation. Live blocks are applied to the overlay.
 * Spends of outputs created in the base are tracked as rollback-aware tombstones and patched into
 * base query results.
 */
public final class LayeredLsmIndex implements LiveIndex, AutoCloseable {

  private static final HexFormat HEX = HexFormat.of();
  private static final Comparator<Match> MATCH_ORDER =
      Comparator.comparing(Match::createdAt).thenComparing(Match::ref);

  private final OffHeapIndex base;
  private final int maxRollbackDepth;
  private final IndexPoint baseTip;
  // volatile: clearOverlay() reassigns this under the write lock; readers see the swap safely.
  private volatile InMemoryIndex overlay;

  private final Map<OutputRef, Match.Spend> baseSpendTombstones = new HashMap<>();
  private final Map<String, LinkedHashSet<OutputRef>> tombstonesBySpendingTx = new HashMap<>();
  private final ArrayDeque<BlockTombstones> tombstoneLog = new ArrayDeque<>();

  // Concurrency gate (bean-index 100k-scaling step 1): readers share; the ingest writer and close()
  // are exclusive. Highest-risk backend for a missed read site — overlay/tombstoneLog are plain
  // collections, so a concurrent unguarded read would tear/CME.
  private final IndexLock indexLock = new IndexLock();

  @Override
  public <T> T read(java.util.function.Supplier<T> read) {
    return indexLock.read(read);
  }

  @Override
  public void write(Runnable mutate) {
    indexLock.write(mutate);
  }

  public LayeredLsmIndex(OffHeapIndex base) {
    this(base, InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH);
  }

  public LayeredLsmIndex(OffHeapIndex base, int maxRollbackDepth) {
    if (maxRollbackDepth < 1) {
      throw new IllegalArgumentException("maxRollbackDepth must be >= 1");
    }
    this.base = Objects.requireNonNull(base, "base");
    this.maxRollbackDepth = maxRollbackDepth;
    this.baseTip = base.tip().orElse(null);
    this.overlay = new InMemoryIndex(maxRollbackDepth);
  }

  @Override
  public void apply(IngestBlock block) {
    Objects.requireNonNull(block, "block");
    Optional<IndexPoint> currentTip = tip();
    if (currentTip.isPresent() && block.point().compareTo(currentTip.get()) <= 0) {
      throw new IllegalArgumentException(
          "non-monotonic apply: block " + block.point() + " is not after tip " + currentTip.get());
    }

    BlockTombstones undo = new BlockTombstones(block.point(), currentTip.orElse(null));
    collectBaseSpendTombstones(block, undo);
    overlay.apply(block);
    tombstoneLog.addLast(undo);
    while (tombstoneLog.size() > maxRollbackDepth) {
      tombstoneLog.removeFirst();
    }
  }

  @Override
  public void rollbackTo(IndexPoint target) {
    Objects.requireNonNull(target, "target");
    if (target.equals(baseTip)) {
      clearOverlay();
      return;
    }
    if (baseTip != null && target.compareTo(baseTip) < 0) {
      throw new IllegalArgumentException(
          "cannot roll back below LSM base tip " + baseTip + "; requested " + target);
    }
    if (!isRetainedOverlayTarget(target)) {
      throw new IllegalArgumentException(
          "cannot roll back to " + target + ": not in retained live overlay history");
    }
    overlay.rollbackTo(target);
    while (!tombstoneLog.isEmpty() && tombstoneLog.peekLast().point().compareTo(target) > 0) {
      undoTombstones(tombstoneLog.removeLast());
    }
  }

  @Override
  public void rollbackToOrigin() {
    if (baseTip != null) {
      throw new IllegalArgumentException(
          "cannot roll LSM backend to origin below base tip " + baseTip);
    }
    clearOverlay();
  }

  @Override
  public Optional<IndexPoint> tip() {
    Optional<IndexPoint> liveTip = overlay.tip();
    return liveTip.isPresent() ? liveTip : Optional.ofNullable(baseTip);
  }

  @Override
  public int matchCount() {
    return base.matchCount() + overlay.matchCount();
  }

  @Override
  public Optional<Match> getMatch(OutputRef ref) {
    Optional<Match> live = overlay.getMatch(ref);
    return live.isPresent() ? live : base.getMatch(ref).map(this::patchBaseSpend);
  }

  @Override
  public List<Match> matchesByAddress(byte[] address) {
    return merge(base.matchesByAddress(address), overlay.matchesByAddress(address));
  }

  @Override
  public List<Match> matchesByPaymentCredential(Credential cred) {
    return merge(base.matchesByPaymentCredential(cred), overlay.matchesByPaymentCredential(cred));
  }

  @Override
  public List<Match> matchesByStakeCredential(Credential cred) {
    return merge(base.matchesByStakeCredential(cred), overlay.matchesByStakeCredential(cred));
  }

  @Override
  public List<Match> matchesByAsset(AssetId asset) {
    return merge(base.matchesByAsset(asset), overlay.matchesByAsset(asset));
  }

  @Override
  public List<Match> matchesByPolicy(byte[] policyId) {
    return merge(base.matchesByPolicy(policyId), overlay.matchesByPolicy(policyId));
  }

  @Override
  public List<Match> createdBy(byte[] txId) {
    return merge(base.createdBy(txId), overlay.createdBy(txId));
  }

  @Override
  public List<Match> spentBy(byte[] txId) {
    List<Match> tombstoned =
        tombstonesBySpendingTx.getOrDefault(HEX.formatHex(txId), new LinkedHashSet<>()).stream()
            .map(base::getMatch)
            .flatMap(Optional::stream)
            .map(this::patchBaseSpend)
            .toList();
    return merge(merge(base.spentBy(txId), tombstoned), overlay.spentBy(txId));
  }

  @Override
  public Optional<byte[]> datum(byte[] hash) {
    Optional<byte[]> live = overlay.datum(hash);
    return live.isPresent() ? live : base.datum(hash);
  }

  @Override
  public Optional<ScriptEntry> script(byte[] hash) {
    Optional<ScriptEntry> live = overlay.script(hash);
    return live.isPresent() ? live : base.script(hash);
  }

  @Override
  public List<InMemoryIndex.MetadataEntry> metadata(long slot) {
    List<InMemoryIndex.MetadataEntry> out = new ArrayList<>();
    out.addAll(overlay.metadata(slot));
    out.addAll(base.metadata(slot));
    return List.copyOf(out);
  }

  @Override
  public void forEachMetadata(java.util.function.Consumer<InMemoryIndex.MetadataEntry> consumer) {
    base.forEachMetadata(consumer);
    overlay.forEachMetadata(consumer);
  }

  @Override
  public Optional<TxRecord> tx(byte[] txId) {
    Optional<TxRecord> live = overlay.tx(txId);
    return live.isPresent() ? live : base.tx(txId);
  }

  @Override
  public BigInteger assetSupply(AssetId asset) {
    return base.assetSupply(asset).add(overlay.assetSupply(asset));
  }

  @Override
  public OptionalLong assetFirstMintSlot(AssetId asset) {
    OptionalLong a = base.assetFirstMintSlot(asset);
    OptionalLong b = overlay.assetFirstMintSlot(asset);
    if (a.isEmpty()) {
      return b;
    }
    if (b.isEmpty()) {
      return a;
    }
    return OptionalLong.of(Math.min(a.getAsLong(), b.getAsLong()));
  }

  @Override
  public List<AssetId> mintedAssets() {
    LinkedHashSet<AssetId> out = new LinkedHashSet<>(base.mintedAssets());
    out.addAll(overlay.mintedAssets());
    return new ArrayList<>(out);
  }

  @Override
  public List<MintEvent> assetMintHistory(AssetId asset) {
    // Settled (base) events precede volatile (overlay) ones; sort by slot for a stable
    // oldest-first.
    List<MintEvent> events = new ArrayList<>(base.assetMintHistory(asset));
    events.addAll(overlay.assetMintHistory(asset));
    events.sort(Comparator.comparingLong(MintEvent::slot));
    return events;
  }

  @Override
  public List<QueryIndex.AccountUpdate> accountUpdates(Credential stake) {
    List<QueryIndex.AccountUpdate> events = new ArrayList<>(base.accountUpdates(stake));
    events.addAll(overlay.accountUpdates(stake));
    events.sort(Comparator.comparingLong(QueryIndex.AccountUpdate::slot));
    return events;
  }

  @Override
  public List<Match> outputsBySlotRange(long fromSlot, long toSlot, byte[] after, int limit) {
    // Merge the two composite-(slot, ref) sorted pages, dedup by the composite, take limit.
    List<Match> a = base.outputsBySlotRange(fromSlot, toSlot, after, limit);
    List<Match> b = overlay.outputsBySlotRange(fromSlot, toSlot, after, limit);
    List<Match> out = new ArrayList<>();
    int i = 0;
    int j = 0;
    byte[] last = null;
    while ((i < a.size() || j < b.size()) && out.size() < limit) {
      Match pick;
      if (i >= a.size()) {
        pick = b.get(j++);
      } else if (j >= b.size()) {
        pick = a.get(i++);
      } else {
        byte[] ka = IndexCodecs.slotRefKey(a.get(i).createdAt().slot(), a.get(i).ref());
        byte[] kb = IndexCodecs.slotRefKey(b.get(j).createdAt().slot(), b.get(j).ref());
        int c = Arrays.compareUnsigned(ka, kb);
        if (c < 0) {
          pick = a.get(i++);
        } else if (c > 0) {
          pick = b.get(j++);
        } else {
          pick = a.get(i++);
          j++; // same output in both layers
        }
      }
      byte[] key = IndexCodecs.slotRefKey(pick.createdAt().slot(), pick.ref());
      if (last == null || !Arrays.equals(last, key)) {
        out.add(pick);
        last = key;
      }
    }
    return out;
  }

  @Override
  public List<BlockProtoCount> blockProtocols(long fromSlot, long toSlot) {
    // Sum the per-(major, minor) counts from both layers.
    java.util.Map<Long, long[]> merged = new java.util.TreeMap<>();
    for (BlockProtoCount c : base.blockProtocols(fromSlot, toSlot)) {
      merged.computeIfAbsent(pack(c), k -> new long[1])[0] += c.count();
    }
    for (BlockProtoCount c : overlay.blockProtocols(fromSlot, toSlot)) {
      merged.computeIfAbsent(pack(c), k -> new long[1])[0] += c.count();
    }
    List<BlockProtoCount> out = new ArrayList<>();
    merged.forEach(
        (packed, cnt) ->
            out.add(new BlockProtoCount((int) (packed >> 32), (int) (long) packed, cnt[0])));
    return out;
  }

  private static long pack(BlockProtoCount c) {
    return (((long) c.major()) << 32) | (c.minor() & 0xffffffffL);
  }

  @Override
  public List<byte[]> pageDistinctAddresses(byte[] after, int limit) {
    return mergeDistinct(
        base.pageDistinctAddresses(after, limit),
        overlay.pageDistinctAddresses(after, limit),
        limit);
  }

  @Override
  public List<byte[]> pageDistinctStakeCredKeys(byte[] after, int limit) {
    return mergeDistinct(
        base.pageDistinctStakeCredKeys(after, limit),
        overlay.pageDistinctStakeCredKeys(after, limit),
        limit);
  }

  /** Merge two sorted-distinct key pages into one sorted-distinct page of at most {@code limit}. */
  private static List<byte[]> mergeDistinct(List<byte[]> a, List<byte[]> b, int limit) {
    List<byte[]> out = new ArrayList<>();
    int i = 0;
    int j = 0;
    while ((i < a.size() || j < b.size()) && out.size() < limit) {
      byte[] pick;
      if (i >= a.size()) {
        pick = b.get(j++);
      } else if (j >= b.size()) {
        pick = a.get(i++);
      } else {
        int c = Arrays.compareUnsigned(a.get(i), b.get(j));
        if (c < 0) {
          pick = a.get(i++);
        } else if (c > 0) {
          pick = b.get(j++);
        } else {
          pick = a.get(i++);
          j++; // same key in both layers — consume both
        }
      }
      if (out.isEmpty() || !Arrays.equals(out.get(out.size() - 1), pick)) {
        out.add(pick);
      }
    }
    return out;
  }

  @Override
  public List<Match> allMatches() {
    return merge(base.allMatches(), overlay.allMatches());
  }

  @Override
  public void close() throws Exception {
    // Take the write lock so close cannot unmap the off-heap base while a read is in flight.
    indexLock.writeLock().lock();
    try {
      base.close();
    } finally {
      indexLock.writeLock().unlock();
    }
  }

  private void clearOverlay() {
    overlay = new InMemoryIndex(maxRollbackDepth);
    baseSpendTombstones.clear();
    tombstonesBySpendingTx.clear();
    tombstoneLog.clear();
  }

  private boolean isRetainedOverlayTarget(IndexPoint target) {
    if (overlay.tip().map(target::equals).orElse(false)) {
      return true;
    }
    for (BlockTombstones block : tombstoneLog) {
      if (target.equals(block.previousTip())) {
        return true;
      }
    }
    return false;
  }

  private void collectBaseSpendTombstones(IngestBlock block, BlockTombstones undo) {
    for (IndexMutation mutation : BlockProjector.project(block)) {
      if (mutation instanceof IndexMutation.SpendOutput spend) {
        addBaseSpendTombstone(
            undo,
            spend.ref(),
            spend.point(),
            spend.spendingTxId(),
            spend.inputIndex(),
            spend.redeemer());
      }
    }
  }

  private void addBaseSpendTombstone(
      BlockTombstones undo,
      OutputRef ref,
      IndexPoint point,
      byte[] spendingTxId,
      int inputIndex,
      byte[] redeemer) {
    if (overlay.getMatch(ref).isPresent() || baseSpendTombstones.containsKey(ref)) {
      return;
    }
    Optional<Match> baseMatch = base.getMatch(ref);
    if (baseMatch.isEmpty() || !baseMatch.get().isUnspent()) {
      return;
    }
    Match.Spend spend = new Match.Spend(point, spendingTxId, inputIndex, redeemer);
    baseSpendTombstones.put(ref, spend);
    tombstonesBySpendingTx
        .computeIfAbsent(HEX.formatHex(spendingTxId), k -> new LinkedHashSet<>())
        .add(ref);
    undo.entries().add(new TombstoneEntry(ref, spend));
  }

  private void undoTombstones(BlockTombstones block) {
    for (int i = block.entries().size() - 1; i >= 0; i--) {
      TombstoneEntry e = block.entries().get(i);
      baseSpendTombstones.remove(e.ref(), e.spend());
      String txKey = HEX.formatHex(e.spend().spendingTxId());
      LinkedHashSet<OutputRef> refs = tombstonesBySpendingTx.get(txKey);
      if (refs != null) {
        refs.remove(e.ref());
        if (refs.isEmpty()) {
          tombstonesBySpendingTx.remove(txKey);
        }
      }
    }
  }

  private Match patchBaseSpend(Match match) {
    Match.Spend spend = baseSpendTombstones.get(match.ref());
    return spend == null || !match.isUnspent() ? match : match.withSpend(spend);
  }

  private List<Match> merge(List<Match> baseMatches, List<Match> overlayMatches) {
    LinkedHashMap<OutputRef, Match> out = new LinkedHashMap<>();
    for (Match m : baseMatches) {
      out.put(m.ref(), patchBaseSpend(m));
    }
    for (Match m : overlayMatches) {
      out.put(m.ref(), m);
    }
    List<Match> sorted = new ArrayList<>(out.values());
    sorted.sort(MATCH_ORDER);
    return sorted;
  }

  private record BlockTombstones(
      IndexPoint point, IndexPoint previousTip, List<TombstoneEntry> entries) {
    BlockTombstones(IndexPoint point, IndexPoint previousTip) {
      this(point, previousTip, new ArrayList<>());
    }
  }

  private record TombstoneEntry(OutputRef ref, Match.Spend spend) {}
}
