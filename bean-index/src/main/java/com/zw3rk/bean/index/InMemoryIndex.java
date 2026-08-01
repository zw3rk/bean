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

import com.zw3rk.bean.index.QueryIndex.AccountUpdate;
import com.zw3rk.bean.index.QueryIndex.BlockProtoCount;
import com.zw3rk.bean.index.QueryIndex.MintEvent;
import com.zw3rk.bean.kalxas.adapter.LedgerAddressAdapter;
import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.kalxas.model.Credential;
import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

/**
 * The Tier-1 multi-key index, held in memory (ADR-0011). It folds decoded Conway blocks into the
 * shared core primitive — a set of {@link Match}es (outputs with create/spend lifecycle) keyed many
 * ways (output-ref, address, payment/stake credential, policy, asset) — plus the side tables a Kupo
 * surface needs (datum-by-hash, script-by-hash, metadata-by-slot, tx-by-id) and the running asset
 * supply. It is the reference implementation behind {@link OutputRef}/{@link Match}; the off-heap
 * mmap backing ({@code IndexSegment}, ADR-0011 Tier&nbsp;0) is a separate, behaviour-identical
 * store differential-tested against this one.
 *
 * <p><b>Rollback.</b> Every applied block records an inverse-op journal (bounded to {@code
 * maxRollbackDepth} ≈ k); {@link #rollbackTo} replays the inverses LIFO to undo a reorg precisely,
 * mirroring the node's {@code LedgerDb} undo logs / {@code ReorgCoordinator} discipline. A rollback
 * deeper than the retained window is impossible by Praos and is rejected.
 *
 * <p><b>Concurrency.</b> This holds mutable state, confined to a single ingest writer (CLAUDE.md
 * §functional-style: mutable state is permitted when confined and documented). Concurrent readers
 * must synchronise externally (the HTTP/gRPC surfaces serialise queries against ingest).
 */
public final class InMemoryIndex implements LiveIndex {

  /** The default rollback window: the Praos security parameter k. */
  public static final int DEFAULT_MAX_ROLLBACK_DEPTH = 2160;

  private static final HexFormat HEX = HexFormat.of();

  // --- the match set + its secondary indexes (mutable, single-writer) ---------------------------
  private final Map<OutputRef, Match> matches = new HashMap<>();
  private final Map<ByteKey, Object> byAddress = new HashMap<>();
  private final Map<Credential, Object> byPaymentCred = new HashMap<>();
  private final Map<Credential, Object> byStakeCred = new HashMap<>();
  private final Map<AssetId, Object> byAsset = new HashMap<>();
  private final Map<ByteKey, Object> byPolicy = new HashMap<>();
  private final Map<ByteKey, Object> byCreatingTx = new HashMap<>();
  private final Map<ByteKey, Object> bySpendingTx = new HashMap<>();

  // --- side tables ------------------------------------------------------------------------------
  private final Map<String, TxRecord> txById = new HashMap<>();
  private final Map<String, byte[]> datumByHash = new HashMap<>();
  private final Map<String, ScriptEntry> scriptByHash = new HashMap<>();
  private final Map<Long, List<MetadataEntry>> metadataBySlot = new HashMap<>();
  private final Map<AssetId, BigInteger> assetSupply = new HashMap<>();
  private final Map<AssetId, Long> assetFirstMint = new HashMap<>();
  private final Map<AssetId, List<MintEvent>> mintHistory =
      new HashMap<>(); // asset -> events, oldest first
  private final Map<Credential, List<AccountUpdate>> accountUpdates =
      new HashMap<>(); // stake -> updates
  private final java.util.TreeMap<Long, int[]> blockProto =
      new java.util.TreeMap<>(); // slot -> [maj,min]

  // --- rollback journal -------------------------------------------------------------------------
  private final Deque<BlockUndo> undoLog = new ArrayDeque<>();
  private final int maxRollbackDepth;
  private IndexPoint tip; // null == origin (no block applied)

  // Concurrency gate (bean-index 100k-scaling step 1): readers share the read lock and run
  // concurrently; the single ingest writer and close() take the exclusive write lock. Replaces the
  // old global synchronized(index) monitor that serialised every read onto one core.
  private final IndexLock indexLock = new IndexLock();

  @Override
  public <T> T read(java.util.function.Supplier<T> read) {
    return indexLock.read(read);
  }

  @Override
  public void write(Runnable mutate) {
    indexLock.write(mutate);
  }

  public InMemoryIndex() {
    this(DEFAULT_MAX_ROLLBACK_DEPTH);
  }

  public InMemoryIndex(int maxRollbackDepth) {
    if (maxRollbackDepth < 1) {
      throw new IllegalArgumentException("maxRollbackDepth must be >= 1");
    }
    this.maxRollbackDepth = maxRollbackDepth;
  }

  // ================================ ingest ======================================================

  /**
   * Fold one block into the index (forward). Blocks must arrive in strictly increasing point order;
   * a rollback must go through {@link #rollbackTo}/{@link #rollbackToOrigin} first.
   */
  public void apply(IngestBlock block) {
    Objects.requireNonNull(block, "block");
    if (tip != null && block.point().compareTo(tip) <= 0) {
      throw new IllegalArgumentException(
          "non-monotonic apply: block " + block.point() + " is not after tip " + tip);
    }
    BlockUndo undo = new BlockUndo(tip);
    for (IndexMutation mutation : BlockProjector.project(block)) {
      applyMutation(undo, mutation);
    }
    undoLog.addLast(undo);
    while (undoLog.size() > maxRollbackDepth) {
      undoLog.removeFirst(); // settled beyond k — can never be rolled back
    }
    tip = block.point();
  }

  private void applyMutation(BlockUndo undo, IndexMutation mutation) {
    switch (mutation) {
      case IndexMutation.PutTx m -> putTx(undo, HEX.formatHex(m.txId()), m.record());
      case IndexMutation.PutMetadata m -> putMetadata(undo, m.slot(), m.entry());
      case IndexMutation.PutDatum m -> putDatum(undo, m.hash(), m.datum());
      case IndexMutation.PutScript m -> putScript(undo, m.hash(), m.entry());
      case IndexMutation.CreateOutput m -> createOutput(undo, m.match());
      case IndexMutation.SpendOutput m ->
          spendOutput(undo, m.ref(), m.point(), m.spendingTxId(), m.inputIndex(), m.redeemer());
      case IndexMutation.ApplyMint m ->
          applyMint(undo, m.asset(), m.quantity(), m.slot(), m.txId());
      case IndexMutation.PutAccountUpdate m ->
          applyAccountUpdate(
              undo, m.stake(), new AccountUpdate(m.type(), m.slot(), m.txId(), m.target()));
      case IndexMutation.PutBlockProtocol m ->
          applyBlockProtocol(undo, m.slot(), m.major(), m.minor());
    }
  }

  private void createOutput(BlockUndo undo, Match match) {
    OutputRef ref = match.ref();
    byte[] address = match.address();
    matches.put(ref, match);
    undo.add(() -> matches.remove(ref));

    addToIndex(undo, byCreatingTx, new ByteKey(ref.txId()), ref);
    addToIndex(undo, byAddress, new ByteKey(address), ref);
    Credential pay = LedgerAddressAdapter.paymentCredentialOf(address);
    if (pay != null) {
      addToIndex(undo, byPaymentCred, pay, ref);
    }
    Credential stake = LedgerAddressAdapter.stakeCredentialOf(address);
    if (stake != null) {
      addToIndex(undo, byStakeCred, stake, ref);
    }
    for (AssetId asset : match.assets().quantities().keySet()) {
      addToIndex(undo, byAsset, asset, ref);
      addToIndex(undo, byPolicy, new ByteKey(asset.policyId()), ref);
    }
  }

  private void spendOutput(
      BlockUndo undo,
      OutputRef ref,
      IndexPoint point,
      byte[] spendingTxId,
      int inputIndex,
      byte[] redeemer) {
    Match existing = matches.get(ref);
    if (existing == null || !existing.isUnspent()) {
      // Spends an output created before our origin (backfill start), or already spent — nothing to
      // mark.
      return;
    }
    Match spent = existing.withSpend(new Match.Spend(point, spendingTxId, inputIndex, redeemer));
    // Reuse the CANONICAL (create-time) OutputRef everywhere (#124): {@code ref} here is a fresh
    // OutputRef built from the spending input, content-equal to the one the matches map +
    // byCreatingTx
    // already hold. Storing {@code existing.ref()} instead lets {@code ref} stay transient (GC'd) —
    // ~16M duplicate OutputRefs (~0.5 GB) on a from-genesis fold otherwise.
    OutputRef canonical = existing.ref();
    matches.put(canonical, spent);
    undo.add(() -> matches.put(canonical, existing));
    addToIndex(undo, bySpendingTx, new ByteKey(spendingTxId), canonical);
  }

  private void applyMint(BlockUndo undo, AssetId asset, BigInteger qty, long slot, byte[] txId) {
    BigInteger before = assetSupply.getOrDefault(asset, BigInteger.ZERO);
    assetSupply.put(asset, before.add(qty));
    boolean firstMintSet = qty.signum() > 0 && !assetFirstMint.containsKey(asset);
    if (firstMintSet) {
      assetFirstMint.put(asset, slot);
    }
    // Append the per-event mint history (Koios asset_history); undo pops the last appended event.
    List<MintEvent> events = mintHistory.computeIfAbsent(asset, a -> new ArrayList<>());
    events.add(new MintEvent(slot, txId, qty));
    undo.add(
        () -> {
          assetSupply.put(asset, before);
          if (before.signum() == 0) {
            assetSupply.remove(asset);
          }
          if (firstMintSet) {
            assetFirstMint.remove(asset);
          }
          List<MintEvent> evs = mintHistory.get(asset);
          if (evs != null && !evs.isEmpty()) {
            evs.remove(evs.size() - 1);
            if (evs.isEmpty()) {
              mintHistory.remove(asset);
            }
          }
        });
  }

  // --- mutation primitives with inverse journalling ---------------------------------------------

  private void putTx(BlockUndo undo, String txIdHex, TxRecord rec) {
    TxRecord prev = txById.put(txIdHex, rec);
    undo.add(() -> restore(txById, txIdHex, prev));
  }

  private void putDatum(BlockUndo undo, byte[] hash, byte[] datum) {
    String key = HEX.formatHex(hash);
    if (!datumByHash.containsKey(key)) {
      datumByHash.put(key, datum.clone());
      undo.add(() -> datumByHash.remove(key));
    }
  }

  private void putScript(BlockUndo undo, byte[] hash, ScriptEntry entry) {
    String key = HEX.formatHex(hash);
    if (!scriptByHash.containsKey(key)) {
      scriptByHash.put(key, entry);
      undo.add(() -> scriptByHash.remove(key));
    }
  }

  private void putMetadata(BlockUndo undo, long slot, MetadataEntry entry) {
    metadataBySlot.computeIfAbsent(slot, s -> new ArrayList<>()).add(entry);
    undo.add(
        () -> {
          List<MetadataEntry> list = metadataBySlot.get(slot);
          if (list != null) {
            list.remove(entry);
            if (list.isEmpty()) {
              metadataBySlot.remove(slot);
            }
          }
        });
  }

  // The secondary indexes store a COMPACT value per key — null, a single OutputRef, a small
  // OutputRef[], or (only past ARRAY_TO_SET_THRESHOLD refs) a HashSet (ADR-0021 #122). The RCA
  // found
  // per-key HashSets the dominant heap consumer (~163 B of overhead before contents, ×30M keys,
  // many
  // of them singletons — one UTxO per unique NFT asset), so the common 1-ref key costs a single ref
  // (8 B). But growing an array by one per add is O(n), so O(n²) over a from-genesis fold for a
  // HIGH-fan-out key (a popular address / large policy with millions of refs) — that regressed into
  // an OOM. So such keys promote to a HashSet (O(1) amortized add), keeping the array form only
  // where
  // it is cheap and a clear memory win.
  private static final int ARRAY_TO_SET_THRESHOLD = 32;

  private <K> void addToIndex(BlockUndo undo, Map<K, Object> index, K key, OutputRef ref) {
    index.put(key, refAdd(index.get(key), ref));
    // Undo by REMOVING the ref, not by restoring a captured reference: a promoted HashSet value is
    // mutated in place, so a restore-by-reference would not unwind the add.
    undo.add(() -> removeRef(index, key, ref));
  }

  /** Add {@code ref} to a compact secondary value (null | OutputRef | OutputRef[] | HashSet). */
  private static Object refAdd(Object cur, OutputRef ref) {
    if (cur == null) {
      return ref;
    }
    if (cur instanceof OutputRef r) {
      return r.equals(ref) ? cur : new OutputRef[] {r, ref};
    }
    if (cur instanceof OutputRef[] arr) {
      for (OutputRef r : arr) {
        if (r.equals(ref)) {
          return cur;
        }
      }
      if (arr.length >= ARRAY_TO_SET_THRESHOLD) {
        HashSet<OutputRef> set = new HashSet<>(arr.length * 2);
        Collections.addAll(set, arr);
        set.add(ref);
        return set;
      }
      OutputRef[] grown = Arrays.copyOf(arr, arr.length + 1);
      grown[arr.length] = ref;
      return grown;
    }
    @SuppressWarnings("unchecked")
    HashSet<OutputRef> set = (HashSet<OutputRef>) cur;
    set.add(ref); // mutated in place — see addToIndex's undo
    return set;
  }

  /** Remove {@code ref} from a compact secondary value, collapsing toward the smallest form. */
  private static Object refRemove(Object cur, OutputRef ref) {
    if (cur == null) {
      return null;
    }
    if (cur instanceof OutputRef r) {
      return r.equals(ref) ? null : cur;
    }
    if (cur instanceof OutputRef[] arr) {
      int idx = -1;
      for (int i = 0; i < arr.length; i++) {
        if (arr[i].equals(ref)) {
          idx = i;
          break;
        }
      }
      if (idx < 0) {
        return cur;
      }
      if (arr.length == 1) {
        return null;
      }
      if (arr.length == 2) {
        return arr[1 - idx];
      }
      OutputRef[] smaller = new OutputRef[arr.length - 1];
      System.arraycopy(arr, 0, smaller, 0, idx);
      System.arraycopy(arr, idx + 1, smaller, idx, arr.length - idx - 1);
      return smaller;
    }
    @SuppressWarnings("unchecked")
    HashSet<OutputRef> set = (HashSet<OutputRef>) cur;
    set.remove(ref);
    return set.isEmpty() ? null : set;
  }

  /** Remove {@code ref} from {@code key}'s value, dropping the key if it becomes empty. */
  private static <K> void removeRef(Map<K, Object> index, K key, OutputRef ref) {
    Object after = refRemove(index.get(key), ref);
    if (after == null) {
      index.remove(key);
    } else {
      index.put(key, after);
    }
  }

  /** Add {@code ref} to a compact secondary value without journalling (bulk snapshot reload). */
  private static <K> void addRef(Map<K, Object> index, K key, OutputRef ref) {
    index.put(key, refAdd(index.get(key), ref));
  }

  private static <K, V> void restore(Map<K, V> map, K key, V prev) {
    if (prev == null) {
      map.remove(key);
    } else {
      map.put(key, prev);
    }
  }

  // ================================ rollback ====================================================

  /**
   * Roll back so the tip becomes {@code target}, which must be a retained, previously-applied
   * point.
   */
  public void rollbackTo(IndexPoint target) {
    Objects.requireNonNull(target, "target");
    while (tip != null && tip.compareTo(target) > 0 && !undoLog.isEmpty()) {
      BlockUndo undo = undoLog.removeLast();
      undo.undoAll();
      tip = undo.previousTip();
    }
    if (!target.equals(tip)) {
      throw new IllegalArgumentException(
          "cannot roll back to " + target + ": not in retained history (tip now " + tip + ")");
    }
  }

  /** Roll back every retained block, returning the index to the origin (empty). */
  public void rollbackToOrigin() {
    while (!undoLog.isEmpty()) {
      undoLog.removeLast().undoAll();
    }
    tip = null;
  }

  // ================================ queries =====================================================

  public Optional<IndexPoint> tip() {
    return Optional.ofNullable(tip);
  }

  /**
   * An isolated, point-in-time read view (ADR-0011 concurrency): a frozen copy of the match set +
   * secondary keys + tip + supply, taken atomically under the ingest monitor. Readers query the
   * returned index lock-free while ingest continues mutating this one — so query throughput is not
   * serialised against ingest. (The by-hash side tables — datum/script/metadata/tx — are not
   * copied; the view serves the match/address/asset/UTxO reads. For a full off-heap read view see
   * {@code SegmentMatchStore}.)
   */
  public InMemoryIndex snapshot() {
    // Build the frozen copy under the read lock so it is atomic w.r.t. the ingest writer (which now
    // holds the write lock, not this object's monitor). Many snapshots may proceed concurrently;
    // none overlaps an apply/rollback. (Was synchronized(this) when that WAS the writer's monitor.)
    return read(
        () -> {
          InMemoryIndex view = new InMemoryIndex(maxRollbackDepth);
          view.restore(allMatches(), tip, assetSupplies(), assetFirstMints());
          return view;
        });
  }

  public Optional<Match> getMatch(OutputRef ref) {
    return Optional.ofNullable(matches.get(ref));
  }

  public List<Match> matchesByAddress(byte[] address) {
    return resolve(byAddress.get(new ByteKey(address)));
  }

  public List<Match> matchesByPaymentCredential(Credential cred) {
    return resolve(byPaymentCred.get(cred));
  }

  public List<Match> matchesByStakeCredential(Credential cred) {
    return resolve(byStakeCred.get(cred));
  }

  public List<Match> matchesByAsset(AssetId asset) {
    return resolve(byAsset.get(asset));
  }

  public List<Match> matchesByPolicy(byte[] policyId) {
    return resolve(byPolicy.get(new ByteKey(policyId)));
  }

  /** Outputs created by transaction {@code txId} (its produced outputs). */
  public List<Match> createdBy(byte[] txId) {
    return resolve(byCreatingTx.get(new ByteKey(txId)));
  }

  /** Outputs consumed (spent) by transaction {@code txId} (the UTxOs it spent). */
  public List<Match> spentBy(byte[] txId) {
    return resolve(bySpendingTx.get(new ByteKey(txId)));
  }

  public Optional<byte[]> datum(byte[] hash) {
    byte[] d = datumByHash.get(HEX.formatHex(hash));
    return d == null ? Optional.empty() : Optional.of(d.clone());
  }

  public Optional<ScriptEntry> script(byte[] hash) {
    return Optional.ofNullable(scriptByHash.get(HEX.formatHex(hash)));
  }

  public List<MetadataEntry> metadata(long slot) {
    List<MetadataEntry> list = metadataBySlot.get(slot);
    return list == null ? List.of() : List.copyOf(list);
  }

  @Override
  public void forEachMetadata(java.util.function.Consumer<MetadataEntry> consumer) {
    metadataBySlot.values().forEach(list -> list.forEach(consumer));
  }

  public Optional<TxRecord> tx(byte[] txId) {
    return Optional.ofNullable(txById.get(HEX.formatHex(txId)));
  }

  public BigInteger assetSupply(AssetId asset) {
    return assetSupply.getOrDefault(asset, BigInteger.ZERO);
  }

  public OptionalLong assetFirstMintSlot(AssetId asset) {
    Long slot = assetFirstMint.get(asset);
    return slot == null ? OptionalLong.empty() : OptionalLong.of(slot);
  }

  @Override
  public List<MintEvent> assetMintHistory(AssetId asset) {
    List<MintEvent> events = mintHistory.get(asset);
    return events == null ? List.of() : List.copyOf(events);
  }

  private void applyAccountUpdate(BlockUndo undo, Credential stake, AccountUpdate update) {
    List<AccountUpdate> events = accountUpdates.computeIfAbsent(stake, s -> new ArrayList<>());
    events.add(update);
    undo.add(
        () -> {
          List<AccountUpdate> evs = accountUpdates.get(stake);
          if (evs != null && !evs.isEmpty()) {
            evs.remove(evs.size() - 1);
            if (evs.isEmpty()) {
              accountUpdates.remove(stake);
            }
          }
        });
  }

  @Override
  public List<AccountUpdate> accountUpdates(Credential stake) {
    List<AccountUpdate> events = accountUpdates.get(stake);
    return events == null ? List.of() : List.copyOf(events);
  }

  private void applyBlockProtocol(BlockUndo undo, long slot, int major, int minor) {
    int[] prev = blockProto.put(slot, new int[] {major, minor});
    undo.add(
        () -> {
          if (prev == null) {
            blockProto.remove(slot);
          } else {
            blockProto.put(slot, prev);
          }
        });
  }

  @Override
  public List<BlockProtoCount> blockProtocols(long fromSlot, long toSlot) {
    java.util.Map<Long, long[]> counts = new java.util.TreeMap<>();
    blockProto
        .subMap(fromSlot, toSlot)
        .values()
        .forEach(
            v ->
                counts
                    .computeIfAbsent(
                        (((long) v[0]) << 32) | (v[1] & 0xffffffffL), k -> new long[1])[0]++);
    List<BlockProtoCount> out = new ArrayList<>();
    counts.forEach(
        (packed, cnt) ->
            out.add(new BlockProtoCount((int) (packed >> 32), (int) (long) packed, cnt[0])));
    return out;
  }

  @Override
  public List<Match> outputsBySlotRange(long fromSlot, long toSlot, byte[] after, int limit) {
    // On-heap: filter the matches map by createdAt slot, sort by the (slot, ref) composite, page.
    return matches.values().stream()
        .filter(
            m -> {
              long s = m.createdAt().slot();
              return s >= fromSlot && s < toSlot;
            })
        .filter(
            m ->
                after == null
                    || Arrays.compareUnsigned(
                            IndexCodecs.slotRefKey(m.createdAt().slot(), m.ref()), after)
                        > 0)
        .sorted(
            Comparator.comparing(
                m -> IndexCodecs.slotRefKey(m.createdAt().slot(), m.ref()),
                Arrays::compareUnsigned))
        .limit(limit)
        .toList();
  }

  /** All assets ever minted/seen — the {@code assetSupply} registry keys (incremental, no scan). */
  public List<AssetId> mintedAssets() {
    return new ArrayList<>(assetSupply.keySet());
  }

  @Override
  public List<byte[]> pageDistinctAddresses(byte[] after, int limit) {
    return byAddress.keySet().stream()
        .map(ByteKey::bytes)
        .filter(k -> after == null || Arrays.compareUnsigned(k, after) > 0)
        .sorted(Arrays::compareUnsigned)
        .limit(limit)
        .map(byte[]::clone)
        .toList();
  }

  @Override
  public List<byte[]> pageDistinctStakeCredKeys(byte[] after, int limit) {
    return byStakeCred.keySet().stream()
        .map(IndexCodecs::credKey)
        .filter(k -> after == null || Arrays.compareUnsigned(k, after) > 0)
        .sorted(Arrays::compareUnsigned)
        .limit(limit)
        .toList();
  }

  /**
   * Every match (created output), spent or not — the backing set for the {@code /matches} surface.
   */
  public List<Match> allMatches() {
    List<Match> all = new ArrayList<>(matches.values());
    all.sort(MATCH_ORDER);
    return all;
  }

  public int matchCount() {
    return matches.size();
  }

  /**
   * A per-component memory breakdown (ADR-0021) — exact counts (matches, each secondary index's
   * distinct keys = number of {@code HashSet}s, total refs, the summed {@code txById} body bytes).
   * O(distinct keys + txs): a diagnostic, run on demand (e.g. behind {@code --mem-report}).
   */
  public IndexMemoryReport memoryReport() {
    List<IndexMemoryReport.Secondary> secs =
        List.of(
            secondary("byAddress", byAddress),
            secondary("byPaymentCred", byPaymentCred),
            secondary("byStakeCred", byStakeCred),
            secondary("byAsset", byAsset),
            secondary("byPolicy", byPolicy),
            secondary("byCreatingTx", byCreatingTx),
            secondary("bySpendingTx", bySpendingTx));
    long metadataEntries = 0;
    for (List<MetadataEntry> l : metadataBySlot.values()) {
      metadataEntries += l.size();
    }
    return new IndexMemoryReport(
        "on-heap",
        false,
        matches.size(),
        matches.size() * EST_PER_MATCH,
        secs,
        txById.size(),
        txById.size() * EST_PER_TX_FIXED, // #127: tx bodies no longer retained
        datumByHash.size(),
        scriptByHash.size(),
        metadataEntries,
        assetSupply.size());
  }

  // Per-entry byte estimates from the ADR-0021 histogram (on-heap; cross-check against jmap).
  private static final long EST_PER_MATCH = 280; // Match + OutputRef key + txId/addr/hash[] + node
  private static final long EST_PER_KEY =
      40; // compact: top-level HashMap$Node + one OutputRef slot
  private static final long EST_PER_REF =
      8; // an OutputRef slot in the small array (refs are shared)
  private static final long EST_PER_TX_FIXED = 200; // TxRecord + IndexPoint + hex key + node

  private static <K> IndexMemoryReport.Secondary secondary(String name, Map<K, Object> idx) {
    long refs = 0;
    for (Object v : idx.values()) {
      refs +=
          v instanceof OutputRef
              ? 1
              : v instanceof OutputRef[] arr ? arr.length : ((Set<?>) v).size();
    }
    return new IndexMemoryReport.Secondary(
        name, idx.size(), refs, idx.size() * EST_PER_KEY + refs * EST_PER_REF);
  }

  /** A copy of the running per-asset supply — for snapshotting (see {@code IndexSnapshot}). */
  public Map<AssetId, BigInteger> assetSupplies() {
    return new HashMap<>(assetSupply);
  }

  /** A copy of the per-asset first-mint slots — for snapshotting. */
  public Map<AssetId, Long> assetFirstMints() {
    return new HashMap<>(assetFirstMint);
  }

  /**
   * Reload a settled snapshot into this (assumed empty) index: insert each match, rebuild its
   * secondary keys, and restore the tip + asset supply/first-mint. No rollback journal is created —
   * the loaded prefix is treated as settled (like blocks beyond k), so a later {@link #apply}
   * appends a fresh undo log and rollback into the loaded prefix is (correctly) refused.
   */
  public void restore(
      Iterable<Match> snapshot,
      IndexPoint snapshotTip,
      Map<AssetId, BigInteger> supplies,
      Map<AssetId, Long> firstMints) {
    for (Match m : snapshot) {
      OutputRef ref = m.ref();
      byte[] address = m.address();
      matches.put(ref, m);
      addRef(byCreatingTx, new ByteKey(ref.txId()), ref);
      addRef(byAddress, new ByteKey(address), ref);
      Credential pay = LedgerAddressAdapter.paymentCredentialOf(address);
      if (pay != null) {
        addRef(byPaymentCred, pay, ref);
      }
      Credential stake = LedgerAddressAdapter.stakeCredentialOf(address);
      if (stake != null) {
        addRef(byStakeCred, stake, ref);
      }
      for (AssetId asset : m.assets().quantities().keySet()) {
        addRef(byAsset, asset, ref);
        addRef(byPolicy, new ByteKey(asset.policyId()), ref);
      }
      m.spent().ifPresent(s -> addRef(bySpendingTx, new ByteKey(s.spendingTxId()), ref));
    }
    assetSupply.putAll(supplies);
    assetFirstMint.putAll(firstMints);
    this.tip = snapshotTip;
  }

  /**
   * Bootstrap from a <em>node ledger snapshot</em> ({@link
   * com.zw3rk.bean.index.SnapshotBootstrap}): the {@code matches} + {@code tip} via {@link
   * #restore} (which rebuilds every secondary key), <b>plus</b> the reference {@code scripts} and
   * inline {@code datums} the snapshot outputs carry — keyed by lowercase-hex hash — so {@code
   * /scripts/{hash}} and {@code /datums/{hash}} serve outputs created <em>before</em> the snapshot.
   * Asset supply / first-mint are not derivable from a UTxO-only snapshot (they need the full mint
   * history), so they start empty and accrue as live blocks arrive. Like {@link #restore}, no
   * rollback journal is created — the loaded prefix is settled (beyond {@code k}).
   */
  public void restoreFromSnapshot(
      Iterable<Match> matches,
      IndexPoint tip,
      Map<String, ScriptEntry> scripts,
      Map<String, byte[]> datums,
      Map<AssetId, BigInteger> supplies) {
    // `supplies` = each asset's total holdings across the snapshot UTxO. Every token on-chain lives
    // in some UTxO, so this sum equals Σmints − Σburns — i.e. the EXACT supply the live mint-fold
    // would compute (not a circulating-only approximation). Only the first-mint *slot* is
    // unknowable
    // from a UTxO snapshot, so assetFirstMint stays empty and fills in as live mints arrive.
    restore(matches, tip, supplies, Map.of());
    scriptByHash.putAll(scripts); // ScriptEntry already defensively copies its bytes
    datums.forEach((hash, cbor) -> datumByHash.put(hash, cbor.clone()));
  }

  /** Resolve a set of refs to their (sorted) matches; tolerates a null/absent set. */
  private List<Match> resolve(Object refs) {
    if (refs == null) {
      return List.of();
    }
    if (refs instanceof OutputRef ref) {
      Match m = matches.get(ref);
      return m == null ? List.of() : List.of(m);
    }
    List<Match> out;
    if (refs instanceof OutputRef[] arr) {
      out = new ArrayList<>(arr.length);
      for (OutputRef ref : arr) {
        Match m = matches.get(ref);
        if (m != null) {
          out.add(m);
        }
      }
    } else {
      @SuppressWarnings("unchecked")
      Set<OutputRef> set = (Set<OutputRef>) refs;
      out = new ArrayList<>(set.size());
      for (OutputRef ref : set) {
        Match m = matches.get(ref);
        if (m != null) {
          out.add(m);
        }
      }
    }
    out.sort(MATCH_ORDER);
    return out;
  }

  /** Deterministic order for query results: by creation point, then output ref. */
  private static final Comparator<Match> MATCH_ORDER =
      Comparator.comparing(Match::createdAt).thenComparing(Match::ref);

  /** A transaction's auxiliary-data (metadata) blob, tagged with the owning transaction id. */
  public record MetadataEntry(String txId, byte[] bytes) {
    public MetadataEntry {
      Objects.requireNonNull(txId, "txId");
      Objects.requireNonNull(bytes, "bytes");
      bytes = bytes.clone();
    }

    /** The raw auxiliary-data CBOR. <b>Returns a copy.</b> */
    @Override
    public byte[] bytes() {
      return bytes.clone();
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof MetadataEntry m
          && txId.equals(m.txId)
          && java.util.Arrays.equals(bytes, m.bytes);
    }

    @Override
    public int hashCode() {
      return 31 * txId.hashCode() + java.util.Arrays.hashCode(bytes);
    }
  }

  /** A block's inverse-op journal: the tip before it, and the undo actions to run LIFO. */
  private static final class BlockUndo {
    private final IndexPoint previousTip;
    private final Deque<Runnable> inverse = new ArrayDeque<>();

    BlockUndo(IndexPoint previousTip) {
      this.previousTip = previousTip;
    }

    void add(Runnable r) {
      inverse.push(r); // LIFO: most recent mutation undone first
    }

    void undoAll() {
      while (!inverse.isEmpty()) {
        inverse.pop().run();
      }
    }

    IndexPoint previousTip() {
      return previousTip;
    }
  }
}
