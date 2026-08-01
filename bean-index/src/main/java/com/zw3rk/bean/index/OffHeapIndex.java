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

import static com.zw3rk.bean.index.IndexCodecs.assetIdFromKey;
import static com.zw3rk.bean.index.IndexCodecs.assetKey;
import static com.zw3rk.bean.index.IndexCodecs.credKey;
import static com.zw3rk.bean.index.IndexCodecs.decodeAccountUpdate;
import static com.zw3rk.bean.index.IndexCodecs.decodeMetadata;
import static com.zw3rk.bean.index.IndexCodecs.decodeMintEvent;
import static com.zw3rk.bean.index.IndexCodecs.encodeAccountUpdate;
import static com.zw3rk.bean.index.IndexCodecs.encodeMetadata;
import static com.zw3rk.bean.index.IndexCodecs.encodeMintEvent;
import static com.zw3rk.bean.index.IndexCodecs.encodeScript;
import static com.zw3rk.bean.index.IndexCodecs.encodeTxRecord;
import static com.zw3rk.bean.index.IndexCodecs.readLong;
import static com.zw3rk.bean.index.IndexCodecs.refKey;
import static com.zw3rk.bean.index.IndexCodecs.slotKey;

import com.zw3rk.bean.index.InMemoryIndex.MetadataEntry;
import com.zw3rk.bean.index.QueryIndex.AccountUpdate;
import com.zw3rk.bean.index.QueryIndex.BlockProtoCount;
import com.zw3rk.bean.index.QueryIndex.MintEvent;
import com.zw3rk.bean.index.storage.LsmSortedStore;
import com.zw3rk.bean.index.storage.MergePolicy;
import com.zw3rk.bean.index.storage.SortedRun;
import com.zw3rk.bean.kalxas.adapter.LedgerAddressAdapter;
import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.kalxas.model.Credential;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiConsumer;
import java.util.function.BinaryOperator;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * A <b>forward-only, off-heap</b> projection of the chain — the genesis-scale backing for the
 * {@code --from-genesis} fold (ADR-0006, the off-heap footprint goal; #115). It mirrors {@link
 * InMemoryIndex}'s projection exactly (a {@code MultiEraBlockDecoderTest}-style differential test
 * pins the equivalence) but holds every match + secondary index + side table in mutable
 * memory-mapped {@link LsmSortedStore}s, so the Java heap does <b>not</b> grow with the chain: a
 * whole-history fold of mainnet survives in bounded heap, the OS paging the (sparse) map files.
 *
 * <p>Scope: <b>forward apply only</b> — the from-genesis backfill folds settled blocks, which are
 * below the rollback horizon and never rolled back (the live tip keeps using {@link
 * InMemoryIndex}'s on-heap, rollback-aware overlay). So there is no undo journal here; a spend is
 * recorded in a separate {@code spentAt} map (keyed by the same output-ref) and merged on read, so
 * the create record in {@code matches} is <b>never rewritten</b> — no dead-space (ADR-0021 #130).
 * Spent outputs stay queryable with their {@code spent_at} (Kupo semantics).
 */
public final class OffHeapIndex implements QueryIndex, AutoCloseable {

  // The match set + its secondary indexes + side tables, each a mutable mmap'd map.
  private final LsmSortedStore matches; // refKey -> MatchCodec(create-only match) — never rewritten
  private final LsmSortedStore
      spentAt; // refKey -> MatchCodec.encodeSpend(spend) — the spend-side store (#130)
  private final LsmSortedStore byAddress; // address -> refKey* (multimap)
  private final LsmSortedStore byPaymentCred; // credKey -> refKey*
  private final LsmSortedStore byStakeCred; // credKey -> refKey*
  private final LsmSortedStore byAsset; // assetKey -> refKey*
  private final LsmSortedStore byPolicy; // policy -> refKey*
  private final LsmSortedStore byCreatingTx; // txId -> refKey*
  private final LsmSortedStore bySpendingTx; // txId -> refKey*
  private final LsmSortedStore txById; // txId -> TxRecord
  private final LsmSortedStore datumByHash; // hash -> datum bytes
  private final LsmSortedStore scriptByHash; // hash -> ScriptEntry
  private final LsmSortedStore metadataBySlot; // slot -> MetadataEntry* (multimap)
  private final LsmSortedStore assetSupply; // assetKey -> BigInteger
  private final LsmSortedStore assetFirstMint; // assetKey -> slot (u64)
  private final LsmSortedStore mintHistory; // assetKey -> MintEvent* (multimap, oldest first)
  private final LsmSortedStore accountUpdates; // credKey -> AccountUpdate* (multimap, oldest first)
  private final LsmSortedStore bySlot; // slotRefKey(slot, ref) -> (empty) — outputs ordered by slot
  private final LsmSortedStore
      blockProto; // slotKey(slot) -> protoValue(major, minor) — one per block

  private static final byte[] EMPTY = new byte[0];
  private final List<LsmSortedStore> all = new ArrayList<>();

  private IndexPoint tip; // null == origin

  // The LSM backing (ADR-0025): each map buffers writes in a memtable and flushes a SEQUENTIAL run
  // once it reaches this budget — so the from-genesis fold writes sequentially (no random faults ≫
  // RAM, no rehashes) and the runs live on the big HDD. 128 MB × 15 maps ≈ 2 GB of memtables.
  private static final long DEFAULT_FLUSH_BUDGET = 128L << 20;
  private static final int BLOOM_BITS = 10;

  // assetSupply accumulates a signed BigInteger total; assetFirstMint keeps the earliest slot. As
  // merge operators these let the fold WRITE-ONLY — the combine finishes at compaction / query
  // time,
  // so the one read-modify-write the hash index still had (assetSupply.get) is gone (ADR-0025).
  private static final BinaryOperator<byte[]> SUM_SUPPLY =
      (a, b) -> new BigInteger(a).add(new BigInteger(b)).toByteArray();
  private static final BinaryOperator<byte[]> MIN_SLOT =
      (a, b) -> readLong(a, 0) <= readLong(b, 0) ? a : b;

  private final Path dir;
  private final boolean reopen; // true: reopen a built index to serve (#157); false: fold fresh
  private final long flushBudget;
  private final int bloomBits;

  /** Create a fully self-sizing LSM-backed off-heap index under {@code dir} (ADR-0025). */
  public OffHeapIndex(Path dir) throws IOException {
    this(dir, false, DEFAULT_FLUSH_BUDGET, BLOOM_BITS);
  }

  /**
   * Legacy constructor. {@code expectedMatches} is no longer needed (the LSM self-sizes) and is
   * ignored. Prefer {@link #OffHeapIndex(Path)}.
   */
  public OffHeapIndex(Path dir, long expectedMatches) throws IOException {
    this(dir, false, DEFAULT_FLUSH_BUDGET, BLOOM_BITS);
  }

  /** LSM-backed index with an explicit per-map flush budget + bloom bits (tuning / tests). */
  public OffHeapIndex(Path dir, long flushBudgetBytes, int bloomBitsPerKey) throws IOException {
    this(dir, false, flushBudgetBytes, bloomBitsPerKey);
  }

  /**
   * Reopen an already-built index under {@code dir} for serving — no fold, no rebuild (#157). Each
   * map is reopened from its manifest (a single compacted run after the build) and the tip is
   * restored from the persisted {@code tip} file.
   */
  public static OffHeapIndex openExisting(Path dir) throws IOException {
    return new OffHeapIndex(dir, true, DEFAULT_FLUSH_BUDGET, BLOOM_BITS);
  }

  private OffHeapIndex(Path dir, boolean reopen, long flushBudgetBytes, int bloomBitsPerKey)
      throws IOException {
    this.dir = dir;
    this.reopen = reopen;
    this.flushBudget = flushBudgetBytes;
    this.bloomBits = bloomBitsPerKey;
    this.matches = open(dir, "matches", new MergePolicy.KeepFirst());
    this.spentAt = open(dir, "spentAt", new MergePolicy.KeepFirst());
    this.byAddress = open(dir, "byAddress", new MergePolicy.KeepAll());
    this.byPaymentCred = open(dir, "byPaymentCred", new MergePolicy.KeepAll());
    this.byStakeCred = open(dir, "byStakeCred", new MergePolicy.KeepAll());
    this.byAsset = open(dir, "byAsset", new MergePolicy.KeepAll());
    this.byPolicy = open(dir, "byPolicy", new MergePolicy.KeepAll());
    this.byCreatingTx = open(dir, "byCreatingTx", new MergePolicy.KeepAll());
    this.bySpendingTx = open(dir, "bySpendingTx", new MergePolicy.KeepAll());
    this.txById = open(dir, "txById", new MergePolicy.KeepFirst());
    this.datumByHash = open(dir, "datumByHash", new MergePolicy.KeepFirst());
    this.scriptByHash = open(dir, "scriptByHash", new MergePolicy.KeepFirst());
    this.metadataBySlot = open(dir, "metadataBySlot", new MergePolicy.KeepAll());
    this.assetSupply = open(dir, "assetSupply", new MergePolicy.Accumulate(SUM_SUPPLY));
    this.assetFirstMint = open(dir, "assetFirstMint", new MergePolicy.Accumulate(MIN_SLOT));
    this.mintHistory = open(dir, "mintHistory", new MergePolicy.KeepAll());
    this.accountUpdates = open(dir, "accountUpdates", new MergePolicy.KeepAll());
    this.bySlot = open(dir, "bySlot", new MergePolicy.KeepFirst());
    this.blockProto = open(dir, "blockProto", new MergePolicy.KeepFirst());
    if (reopen) {
      this.tip = readTip(dir); // restore the built height so queries don't report origin (#157)
    }
  }

  private LsmSortedStore open(Path dir, String name, MergePolicy policy) throws IOException {
    Path mdir = dir.resolve(name);
    LsmSortedStore map =
        reopen
            ? LsmSortedStore.open(mdir, name, policy, bloomBits)
            : LsmSortedStore.create(mdir, name, policy, flushBudget, bloomBits);
    all.add(map);
    return map;
  }

  /** Compact every map to a single run — call after the backfill for fast serving (ADR-0025). */
  public void compact() throws IOException {
    for (LsmSortedStore m : all) {
      m.compact();
    }
    persistTip(); // record the tip so the built index can be reopened for serving (#157)
  }

  // The tip (last folded point) is not in any map, so persist it for the reopen-to-serve path
  // (#157): compact() writes it after the fold; openExisting() restores it.
  private static final String TIP_FILE = "tip";

  private void persistTip() throws IOException {
    if (tip == null) {
      return;
    }
    byte[] hash = tip.hash();
    byte[] buf =
        ByteBuffer.allocate(8 + 4 + hash.length)
            .putLong(tip.slot())
            .putInt(hash.length)
            .put(hash)
            .array();
    Path tmp = dir.resolve(TIP_FILE + ".tmp");
    java.nio.file.Files.write(tmp, buf);
    java.nio.file.Files.move(
        tmp,
        dir.resolve(TIP_FILE),
        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
  }

  private static IndexPoint readTip(Path dir) throws IOException {
    Path f = dir.resolve(TIP_FILE);
    if (!java.nio.file.Files.exists(f)) {
      return null; // a never-folded (or pre-#157) index — tip stays origin
    }
    ByteBuffer buf = ByteBuffer.wrap(java.nio.file.Files.readAllBytes(f));
    long slot = buf.getLong();
    byte[] hash = new byte[buf.getInt()];
    buf.get(hash);
    return new IndexPoint(slot, hash);
  }

  // ================================ ingest ======================================================

  /** Fold one block forward (blocks must arrive in strictly increasing point order). */
  public void apply(IngestBlock block) {
    if (tip != null && block.point().compareTo(tip) <= 0) {
      throw new IllegalArgumentException(
          "non-monotonic apply: " + block.point() + " is not after tip " + tip);
    }
    for (IndexMutation mutation : BlockProjector.project(block)) {
      applyMutation(mutation);
    }
    tip = block.point();
  }

  private void applyMutation(IndexMutation mutation) {
    switch (mutation) {
      case IndexMutation.PutTx m -> txById.put(m.txId(), encodeTxRecord(m.record()));
      case IndexMutation.PutMetadata m ->
          metadataBySlot.add(slotKey(m.slot()), encodeMetadata(m.entry()));
      case IndexMutation.PutDatum m -> putDatum(m.hash(), m.datum());
      case IndexMutation.PutScript m -> putScript(m.hash(), m.entry());
      case IndexMutation.CreateOutput m -> createOutput(m.match());
      case IndexMutation.SpendOutput m ->
          spendOutput(m.ref(), m.point(), m.spendingTxId(), m.inputIndex(), m.redeemer());
      case IndexMutation.ApplyMint m -> applyMint(m.asset(), m.quantity(), m.slot(), m.txId());
      case IndexMutation.PutAccountUpdate m ->
          accountUpdates.add(
              credKey(m.stake()),
              encodeAccountUpdate(new AccountUpdate(m.type(), m.slot(), m.txId(), m.target())));
      case IndexMutation.PutBlockProtocol m ->
          blockProto.put(slotKey(m.slot()), IndexCodecs.protoValue(m.major(), m.minor()));
    }
  }

  private void createOutput(Match match) {
    OutputRef ref = match.ref();
    byte[] address = match.address();
    matches.put(refKey(ref), MatchCodec.encode(match));
    byte[] rk = refKey(ref);
    bySlot.put(IndexCodecs.slotRefKey(match.createdAt().slot(), ref), EMPTY);
    byCreatingTx.add(ref.txId(), rk);
    byAddress.add(address, rk);
    Credential pay = LedgerAddressAdapter.paymentCredentialOf(address);
    if (pay != null) {
      byPaymentCred.add(credKey(pay), rk);
    }
    Credential stake = LedgerAddressAdapter.stakeCredentialOf(address);
    if (stake != null) {
      byStakeCred.add(credKey(stake), rk);
    }
    for (AssetId asset : match.assets().quantities().keySet()) {
      byAsset.add(assetKey(asset), rk);
      byPolicy.add(asset.policyId(), rk);
    }
  }

  private void spendOutput(
      OutputRef ref, IndexPoint point, byte[] spendingTxId, int inputIndex, byte[] redeemer) {
    byte[] rk = refKey(ref);
    // No matches.containsKey guard (#154 RCA): on the LSM backing that guard binary-searches the
    // matches runs PER SPEND — random reads that saturate the HDD in the heavy eras (96.9% util,
    // 1639 random reads/s) and stall the fold. For a from-genesis fold every spent output was
    // created, so the guard was always true; dropping it keeps the fold WRITE-ONLY. An impossible
    // orphan (a spend with no create) stays invisible: every read resolves through matches.get,
    // which skips an absent create — spentAt/bySpendingTx are only ever reached via it.
    spentAt.put(
        rk, MatchCodec.encodeSpend(new Match.Spend(point, spendingTxId, inputIndex, redeemer)));
    bySpendingTx.add(spendingTxId, rk);
  }

  private void applyMint(AssetId asset, BigInteger qty, long slot, byte[] txId) {
    byte[] key = assetKey(asset);
    assetSupply.merge(key, qty.toByteArray()); // SUM — folds in; no read-modify-write (ADR-0025)
    if (qty.signum() > 0) {
      assetFirstMint.merge(key, slotKey(slot)); // MIN — keeps the earliest mint slot
    }
    // Append the per-event mint history (KeepAll multimap; settled-prefix append, no undo).
    mintHistory.add(key, encodeMintEvent(new QueryIndex.MintEvent(slot, txId, qty)));
  }

  private void putDatum(byte[] hash, byte[] datum) {
    // No containsKey guard: a repeated hash carries the same datum and KeepFirst dedups at
    // compaction, so this stays a write — no read-modify-write that would page-fault (ADR-0025).
    datumByHash.put(hash, datum);
  }

  private void putScript(byte[] hash, ScriptEntry entry) {
    scriptByHash.put(hash, encodeScript(entry));
  }

  // ================================ queries =====================================================

  public Optional<IndexPoint> tip() {
    return Optional.ofNullable(tip);
  }

  public Optional<Match> getMatch(OutputRef ref) {
    byte[] rk = refKey(ref);
    return matches.get(rk).map(b -> decodeMatch(rk, b));
  }

  /**
   * Reconstruct a full match: the create record from {@code matches} plus its spend from the
   * spend-side store {@code spentAt} (#130), if the output has been spent. Keeping the spend out of
   * the matches map is what lets the create record stay immutable (no dead-space).
   */
  private Match decodeMatch(byte[] refKey, byte[] createBytes) {
    Match m = MatchCodec.decode(createBytes);
    Optional<byte[]> spend = spentAt.get(refKey);
    return spend.isEmpty() ? m : m.withSpend(MatchCodec.decodeSpend(spend.get()));
  }

  public List<Match> matchesByAddress(byte[] address) {
    return resolve(byAddress.getAll(address));
  }

  public List<Match> matchesByPaymentCredential(Credential cred) {
    return resolve(byPaymentCred.getAll(credKey(cred)));
  }

  /** Stream payment-credential matches without materializing every referenced match on heap. */
  public void forEachMatchByPaymentCredential(Credential cred, Consumer<Match> consumer) {
    byPaymentCred.forEachValue(
        credKey(cred), rk -> matches.get(rk).ifPresent(b -> consumer.accept(decodeMatch(rk, b))));
  }

  public List<Match> matchesByStakeCredential(Credential cred) {
    return resolve(byStakeCred.getAll(credKey(cred)));
  }

  public List<Match> matchesByAsset(AssetId asset) {
    return resolve(byAsset.getAll(assetKey(asset)));
  }

  public List<Match> matchesByPolicy(byte[] policyId) {
    return resolve(byPolicy.getAll(policyId));
  }

  /** Stream policy matches without materializing every referenced match on heap. */
  public void forEachMatchByPolicy(byte[] policyId, Consumer<Match> consumer) {
    byPolicy.forEachValue(
        policyId, rk -> matches.get(rk).ifPresent(b -> consumer.accept(decodeMatch(rk, b))));
  }

  /** Stream asset matches whose encoded asset key starts with {@code assetKeyPrefix}. */
  public void forEachMatchByAssetPrefix(byte[] assetKeyPrefix, Consumer<Match> consumer) {
    Set<byte[]> refs = new TreeSet<>(Arrays::compareUnsigned);
    byAsset.forEachEntryWithKeyPrefix(assetKeyPrefix, (assetKey, rk) -> refs.add(rk.clone()));
    forEachMatchBySortedRefKeys(refs, consumer);
  }

  void forEachMatchByRefs(Set<OutputRef> refs, Consumer<Match> consumer) {
    if (refs.isEmpty()) {
      return;
    }
    Set<byte[]> refKeys = new TreeSet<>(Arrays::compareUnsigned);
    refs.forEach(ref -> refKeys.add(refKey(ref)));
    forEachMatchBySortedRefKeys(refKeys, consumer);
  }

  /**
   * The CIP-68 reference join, executed as a single sort-merge pass instead of a random point join
   * per user token. For each reference NFT (CIP-67 label 100) in {@code referenceAssets}, invoke
   * {@code firstQualifying} exactly once with the <b>first</b> {@link Match} — in ascending {@code
   * refKey} order — for which {@code qualifies} holds. That is byte-for-byte the Match {@link
   * #matchesByAsset}{@code (reference)} + {@code Cip68.resolveWithProvenance} would select, but
   * read monotonically rather than by ~N random point faults into the (hundreds-of-GB) LSM.
   *
   * <ul>
   *   <li><b>Level A</b> — one ascending-{@code assetKey} pass over the {@code byAsset} multimap
   *       (via {@link LsmSortedStore#forEachValue} in sorted reference-key order) gathers every
   *       {@code (referenceAsset → refKey)} holder — the whole holder set, historical and current,
   *       exactly as {@link #matchesByAsset} → {@code byAsset.getAll} yields. {@link
   *       LsmSortedStore#forEachValueBySortedKeys} is deliberately <em>not</em> used here: it
   *       returns only one value per key and would silently drop every reference NFT held by more
   *       than one UTxO (the adversarial two-holder case).
   *   <li><b>Level B</b> — one ordered pass over {@code matches ⋈ spentAt} ({@link
   *       #forEachMatchBySortedRefKeys}) yields fully-formed {@link Match}es (spend joined) in
   *       ascending {@code refKey} order, so the first that satisfies {@code qualifies} is the
   *       ascending-first winner {@code matchesByAsset} would return. This is where the random
   *       (hash-keyed) point reads become one monotonic sweep — the whole point of the transform.
   * </ul>
   *
   * <p>{@code qualifies} is supplied by the caller so this stays free of CIP-68 datum parsing (the
   * projection passes {@code m -> Cip68.resolvedFrom(m).isPresent()} — unspent + INLINE +
   * parseable, the identical accept test {@code resolveWithProvenance}'s loop applies). Heap use is
   * bounded by the reference set (a {@code refKey → references} map + the sorted {@code refKey}
   * set), not by the whole index.
   */
  void forEachCip68ReferenceMatch(
      List<AssetId> referenceAssets,
      Predicate<Match> qualifies,
      BiConsumer<AssetId, Match> firstQualifying) {
    if (referenceAssets.isEmpty()) {
      return;
    }
    // Sort the reference assets into index (assetKey) order so Level A sweeps byAsset forward-only.
    List<AssetId> sorted = new ArrayList<>(referenceAssets);
    sorted.sort(Comparator.comparing(IndexCodecs::assetKey, Arrays::compareUnsigned));

    // Level A: gather every (reference → refKey). A single output can (rarely) hold two distinct
    // label-100 NFTs, so one refKey may map to several references — keep them all to match the
    // point
    // path, which resolves each reference independently from that shared output's datum.
    Map<ByteArrayKey, List<AssetId>> referencesByRefKey = new HashMap<>();
    TreeSet<byte[]> sortedRefKeys = new TreeSet<>(Arrays::compareUnsigned);
    for (AssetId reference : sorted) {
      byAsset.forEachValue(
          assetKey(reference),
          rk -> {
            byte[] key = rk.clone();
            referencesByRefKey
                .computeIfAbsent(new ByteArrayKey(key), k -> new ArrayList<>(1))
                .add(reference);
            sortedRefKeys.add(key);
          });
    }

    // Level B: one ordered matches ⋈ spentAt pass; keep the first qualifying Match per reference.
    Set<AssetId> resolvedRefs = new HashSet<>();
    forEachMatchBySortedRefKeys(
        sortedRefKeys,
        match -> {
          List<AssetId> references = referencesByRefKey.get(new ByteArrayKey(refKey(match.ref())));
          if (references == null || !qualifies.test(match)) {
            return;
          }
          for (AssetId reference : references) {
            // Level B visits refKeys ascending, so the first qualifying Match per reference is the
            // same one matchesByAsset(reference) → Cip68's loop would pick (ascending-refKey
            // first).
            if (resolvedRefs.add(reference)) {
              firstQualifying.accept(reference, match);
            }
          }
        });
  }

  private void forEachMatchBySortedRefKeys(Iterable<byte[]> refKeys, Consumer<Match> consumer) {
    Map<ByteArrayKey, byte[]> spends = new HashMap<>();
    forEachEntryBySortedKeys(
        spentEntries(), refKeys, (rk, b) -> spends.put(new ByteArrayKey(rk), b));

    forEachEntryBySortedKeys(
        matchEntries(),
        refKeys,
        (rk, b) -> {
          ByteArrayKey ref = new ByteArrayKey(rk);
          Match match = MatchCodec.decode(b);
          byte[] spend = spends.get(ref);
          consumer.accept(spend == null ? match : match.withSpend(MatchCodec.decodeSpend(spend)));
        });
  }

  private static void forEachEntryBySortedKeys(
      Iterator<SortedRun.Entry> entries,
      Iterable<byte[]> sortedKeys,
      BiConsumer<byte[], byte[]> f) {
    Iterator<byte[]> keys = sortedKeys.iterator();
    if (!keys.hasNext()) {
      return;
    }
    byte[] target = keys.next();
    while (entries.hasNext()) {
      SortedRun.Entry entry = entries.next();
      byte[] entryKey = entry.key();
      while (target != null) {
        int cmp = Arrays.compareUnsigned(entryKey, target);
        if (cmp < 0) {
          break;
        }
        if (cmp == 0) {
          f.accept(entryKey, entry.value());
          target = keys.hasNext() ? keys.next() : null;
          break;
        }
        target = keys.hasNext() ? keys.next() : null;
      }
      if (target == null) {
        return;
      }
    }
  }

  public List<Match> createdBy(byte[] txId) {
    return resolve(byCreatingTx.getAll(txId));
  }

  public List<Match> spentBy(byte[] txId) {
    return resolve(bySpendingTx.getAll(txId));
  }

  /**
   * Stream outputs consumed by {@code txId} without materializing the secondary-key result list.
   */
  public void forEachSpentBy(byte[] txId, Consumer<Match> consumer) {
    bySpendingTx.forEachValue(
        txId, rk -> matches.get(rk).ifPresent(b -> consumer.accept(decodeMatch(rk, b))));
  }

  public Optional<byte[]> datum(byte[] hash) {
    return datumByHash.get(hash);
  }

  public Optional<ScriptEntry> script(byte[] hash) {
    return scriptByHash.get(hash).map(IndexCodecs::decodeScript);
  }

  public List<MetadataEntry> metadata(long slot) {
    List<MetadataEntry> out = new ArrayList<>();
    for (byte[] e : metadataBySlot.getAll(slotKey(slot))) {
      out.add(decodeMetadata(e));
    }
    return out;
  }

  @Override
  public void forEachMetadata(java.util.function.Consumer<MetadataEntry> consumer) {
    metadataBySlot.forEach((k, v) -> consumer.accept(decodeMetadata(v)));
  }

  public Optional<TxRecord> tx(byte[] txId) {
    return txById.get(txId).map(IndexCodecs::decodeTxRecord);
  }

  public BigInteger assetSupply(AssetId asset) {
    return assetSupply.get(assetKey(asset)).map(BigInteger::new).orElse(BigInteger.ZERO);
  }

  public int matchCount() {
    return (int) matches.size();
  }

  public OptionalLong assetFirstMintSlot(AssetId asset) {
    Optional<byte[]> v = assetFirstMint.get(assetKey(asset));
    return v.isEmpty() ? OptionalLong.empty() : OptionalLong.of(readLong(v.get(), 0));
  }

  @Override
  public List<MintEvent> assetMintHistory(AssetId asset) {
    List<MintEvent> events = new ArrayList<>();
    for (byte[] enc : mintHistory.getAll(assetKey(asset))) {
      events.add(decodeMintEvent(enc));
    }
    // KeepAll preserves append order within a run; sort by slot so merged runs read oldest-first.
    events.sort(Comparator.comparingLong(MintEvent::slot));
    return events;
  }

  @Override
  public List<AccountUpdate> accountUpdates(Credential stake) {
    List<AccountUpdate> events = new ArrayList<>();
    for (byte[] enc : accountUpdates.getAll(credKey(stake))) {
      events.add(decodeAccountUpdate(enc));
    }
    events.sort(Comparator.comparingLong(AccountUpdate::slot));
    return events;
  }

  @Override
  public List<Match> outputsBySlotRange(long fromSlot, long toSlot, byte[] after, int limit) {
    // bySlot entries() are globally sorted by (slot, ref); walk the range, resolve each ref.
    List<Match> out = new ArrayList<>();
    var it = bySlot.entries();
    while (it.hasNext() && out.size() < limit) {
      byte[] k = it.next().key();
      long slot = readLong(k, 0);
      if (slot < fromSlot) {
        continue;
      }
      if (slot >= toSlot) {
        break; // sorted: past the range
      }
      if (after != null && Arrays.compareUnsigned(k, after) <= 0) {
        continue;
      }
      getMatch(IndexCodecs.refFromSlotRefKey(k)).ifPresent(out::add);
    }
    return out;
  }

  @Override
  public List<BlockProtoCount> blockProtocols(long fromSlot, long toSlot) {
    java.util.Map<Long, long[]> counts = new java.util.TreeMap<>();
    var it = blockProto.entries();
    while (it.hasNext()) {
      var e = it.next();
      long slot = readLong(e.key(), 0);
      if (slot < fromSlot) {
        continue;
      }
      if (slot >= toSlot) {
        break; // sorted: past the range
      }
      int major = IndexCodecs.protoMajor(e.value());
      int minor = IndexCodecs.protoMinor(e.value());
      counts.computeIfAbsent((((long) major) << 32) | (minor & 0xffffffffL), k -> new long[1])[0]++;
    }
    List<BlockProtoCount> out = new ArrayList<>();
    counts.forEach(
        (packed, cnt) ->
            out.add(new BlockProtoCount((int) (packed >> 32), (int) (long) packed, cnt[0])));
    return out;
  }

  /**
   * All assets ever minted — the distinct keys of the {@code assetSupply} store (the accumulator
   * may emit a key per run, so dedupe), each decoded back to its {@link AssetId}.
   */
  public List<AssetId> mintedAssets() {
    Set<AssetId> assets = new LinkedHashSet<>();
    assetSupply.forEach((k, v) -> assets.add(assetIdFromKey(k)));
    return new ArrayList<>(assets);
  }

  /**
   * Assets with strictly-positive supply, in ascending asset-key order, from a <b>single</b>
   * policy-reduced {@code assetSupply} scan. This folds {@link #mintedAssets} and the per-asset
   * {@link #assetSupply} zero-supply filter into one pass, so a bulk export (e.g. {@code
   * CntAssetMetadataSnapshotProjection}) does not re-read the supply store ~10M times. The scan is
   * merged (one entry per asset with the full accumulated supply), so the set and order are
   * identical to {@code mintedAssets()} filtered by {@code assetSupply(asset) > 0}.
   */
  public List<AssetId> positiveSupplyAssets() {
    List<AssetId> out = new ArrayList<>();
    assetSupply.forEach(
        (k, v) -> {
          if (new BigInteger(v).signum() > 0) {
            out.add(assetIdFromKey(k));
          }
        });
    return out;
  }

  @Override
  public List<byte[]> pageDistinctAddresses(byte[] after, int limit) {
    return pageDistinctKeys(byAddress, after, limit);
  }

  @Override
  public List<byte[]> pageDistinctStakeCredKeys(byte[] after, int limit) {
    return pageDistinctKeys(byStakeCred, after, limit);
  }

  /**
   * One page of distinct keys of a multimap store, in sorted order, strictly &gt; {@code after}.
   * Streams {@link LsmSortedStore#entries()} (globally sorted) — heap-safe: only the page is held.
   * Paging restarts the scan from the store head and skips up to {@code after}, so later pages scan
   * more (fine for the low-traffic list routes); a range-start iterator would optimise it later.
   */
  private static List<byte[]> pageDistinctKeys(LsmSortedStore store, byte[] after, int limit) {
    List<byte[]> out = new ArrayList<>();
    byte[] prev = null;
    var it = store.entries();
    while (it.hasNext() && out.size() < limit) {
      byte[] k = it.next().key();
      if (prev != null && Arrays.equals(k, prev)) {
        continue; // dedupe the multimap's repeated key (one entry per value)
      }
      prev = k;
      if (after == null || Arrays.compareUnsigned(k, after) > 0) {
        out.add(k.clone());
      }
    }
    return out;
  }

  /** Every match (a full scan over the matches map), for snapshots / oracle cross-checks. */
  public List<Match> allMatches() {
    List<Match> out = new ArrayList<>();
    matches.forEach((k, v) -> out.add(decodeMatch(k, v)));
    return out;
  }

  Iterator<SortedRun.Entry> matchEntries() {
    return matches.entries();
  }

  Iterator<SortedRun.Entry> spentEntries() {
    return spentAt.entries();
  }

  void forEachAssetSupply(BiConsumer<byte[], byte[]> consumer) {
    assetSupply.forEach(consumer);
  }

  private List<Match> resolve(List<byte[]> refKeys) {
    List<Match> out = new ArrayList<>(refKeys.size());
    for (byte[] rk : refKeys) {
      matches.get(rk).ifPresent(b -> out.add(decodeMatch(rk, b)));
    }
    return out;
  }

  /**
   * A per-map memory breakdown (ADR-0021) with the <b>exact</b> off-heap (mmap) bytes used by each
   * map's data arena — so a from-genesis fold reports which structure dominates at full scale, and
   * the off-heap total is real (not the on-heap estimate {@link InMemoryIndex#memoryReport} gives).
   */
  public IndexMemoryReport memoryReport() {
    List<IndexMemoryReport.Secondary> secs =
        List.of(
            offSecondary("byAddress", byAddress),
            offSecondary("byPaymentCred", byPaymentCred),
            offSecondary("byStakeCred", byStakeCred),
            offSecondary("byAsset", byAsset),
            offSecondary("byPolicy", byPolicy),
            offSecondary("byCreatingTx", byCreatingTx),
            offSecondary("bySpendingTx", bySpendingTx));
    return new IndexMemoryReport(
        "off-heap",
        true,
        matches.size(),
        matches.bytesUsed() + spentAt.bytesUsed(), // create records + the spend-side store (#130)
        secs,
        txById.size(),
        txById.bytesUsed(),
        datumByHash.distinctKeyCount(), // a datum hash may recur across flushes ⇒ count distinct
        scriptByHash.distinctKeyCount(),
        metadataBySlot.distinctKeyCount(), // a multimap (slot → metadata*)
        assetSupply.distinctKeyCount()); // accumulator partials span runs ⇒ count distinct assets
  }

  private static IndexMemoryReport.Secondary offSecondary(String name, LsmSortedStore m) {
    // keys = distinct keys (a multimap key has many value records); refs = total value records.
    return new IndexMemoryReport.Secondary(name, m.distinctKeyCount(), m.size(), m.bytesUsed());
  }

  @Override
  public void close() {
    for (LsmSortedStore m : all) {
      m.close();
    }
  }

  private record ByteArrayKey(byte[] bytes) {
    @Override
    public boolean equals(Object other) {
      return other instanceof ByteArrayKey k && Arrays.equals(bytes, k.bytes);
    }

    @Override
    public int hashCode() {
      return Arrays.hashCode(bytes);
    }
  }

  // Key/value codecs live in IndexCodecs so every storage backend uses the same byte contract.
}
