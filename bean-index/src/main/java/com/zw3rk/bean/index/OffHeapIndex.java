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

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.index.InMemoryIndex.MetadataEntry;
import com.zw3rk.bean.ledger.conway.Addresses;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.ScriptContextBuilder;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.storage.LsmSortedStore;
import com.zw3rk.bean.storage.MergePolicy;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.BinaryOperator;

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
    List<BlockTransaction> txs = block.transactions();
    for (int i = 0; i < txs.size(); i++) {
      ingestTx(txs.get(i), block.point(), block.blockNo(), i);
    }
    tip = block.point();
  }

  private void ingestTx(BlockTransaction btx, IndexPoint point, long blockNo, int blockIndex) {
    Transaction tx = btx.tx();
    byte[] txId = tx.txId();
    txById.put(txId, encodeTxRecord(new TxRecord(point, blockNo, blockIndex)));
    if (btx.auxBytes() != null) {
      metadataBySlot.add(
          slotKey(point.slot()), encodeMetadata(new MetadataEntry(hex(txId), btx.auxBytes())));
    }
    indexWitnessDatumsAndScripts(btx.witnessSet());

    if (btx.valid()) {
      List<Transaction.Input> inputs = ScriptContextBuilder.sortedInputs(tx.inputs());
      Map<Integer, byte[]> redeemers = spendRedeemers(btx.witnessSet(), inputs.size());
      for (int k = 0; k < inputs.size(); k++) {
        spendOutput(OutputRef.of(inputs.get(k)), point, txId, k, redeemers.get(k));
      }
      List<Transaction.Output> outputs = tx.outputs();
      for (int j = 0; j < outputs.size(); j++) {
        createOutput(new OutputRef(txId, j), blockIndex, outputs.get(j), point);
      }
      tx.mint().quantities().forEach((asset, qty) -> applyMint(asset, qty, point.slot()));
    } else {
      Transaction.Collateral coll = tx.collateral();
      List<Transaction.Input> cin = coll.inputs();
      for (int k = 0; k < cin.size(); k++) {
        spendOutput(OutputRef.of(cin.get(k)), point, txId, k, null);
      }
      if (coll.returnOutput() != null) {
        createOutput(
            new OutputRef(txId, tx.outputs().size()), blockIndex, coll.returnOutput(), point);
      }
    }
  }

  private void createOutput(
      OutputRef ref, int blockIndex, Transaction.Output out, IndexPoint point) {
    byte[] address = out.address();
    Transaction.Value value = out.value();
    Match.DatumRef datum = datumOf(out.datum());
    byte[] scriptHash = out.referenceScriptHash();
    if (out.referenceScript() != null) {
      WitnessSet.PlutusScript rs = out.referenceScript();
      putScript(rs.scriptHash(), new ScriptEntry(plutusLang(rs), rs.cbor()));
    }
    Match match =
        Match.created(
            ref, blockIndex, address, value.coin(), value.multiAsset(), datum, scriptHash, point);

    matches.put(refKey(ref), MatchCodec.encode(match));
    byte[] rk = refKey(ref);
    byCreatingTx.add(ref.txId(), rk);
    byAddress.add(address, rk);
    Credential pay = Addresses.paymentCredentialOf(address);
    if (pay != null) {
      byPaymentCred.add(credKey(pay), rk);
    }
    Credential stake = Addresses.stakeCredentialOf(address);
    if (stake != null) {
      byStakeCred.add(credKey(stake), rk);
    }
    for (AssetId asset : value.multiAsset().quantities().keySet()) {
      byAsset.add(assetKey(asset), rk);
      byPolicy.add(asset.policyId(), rk);
    }
  }

  private Match.DatumRef datumOf(Transaction.Output.OutputDatum od) {
    if (od == null) {
      return Match.DatumRef.NONE;
    }
    if (od.hash() != null) {
      return Match.DatumRef.ofHash(od.hash());
    }
    byte[] inline = od.inline();
    byte[] hash = Blake2b.hash256(inline);
    putDatum(hash, inline);
    return Match.DatumRef.ofInline(hash, inline);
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

  private static Map<Integer, byte[]> spendRedeemers(WitnessSet wits, int inputCount) {
    Map<Integer, byte[]> byInput = new HashMap<>();
    for (WitnessSet.Redeemer r : wits.redeemers()) {
      if (r.tag() == WitnessSet.Redeemer.Tag.SPEND
          && r.index() >= 0
          && r.index() < inputCount
          && r.datum() != null) {
        byInput.put(r.index(), r.datum());
      }
    }
    return byInput;
  }

  private void applyMint(AssetId asset, BigInteger qty, long slot) {
    byte[] key = assetKey(asset);
    assetSupply.merge(key, qty.toByteArray()); // SUM — folds in; no read-modify-write (ADR-0025)
    if (qty.signum() > 0) {
      assetFirstMint.merge(key, slotKey(slot)); // MIN — keeps the earliest mint slot
    }
  }

  private void indexWitnessDatumsAndScripts(WitnessSet wits) {
    for (byte[] datum : wits.plutusDatums()) {
      putDatum(Blake2b.hash256(datum), datum);
    }
    for (WitnessSet.PlutusScript s : wits.plutusV1Scripts()) {
      putScript(s.scriptHash(), new ScriptEntry(ScriptEntry.PLUTUS_V1, s.cbor()));
    }
    for (WitnessSet.PlutusScript s : wits.plutusV2Scripts()) {
      putScript(s.scriptHash(), new ScriptEntry(ScriptEntry.PLUTUS_V2, s.cbor()));
    }
    for (WitnessSet.PlutusScript s : wits.plutusV3Scripts()) {
      putScript(s.scriptHash(), new ScriptEntry(ScriptEntry.PLUTUS_V3, s.cbor()));
    }
    for (WitnessSet.NativeScriptWitness ns : wits.nativeScripts()) {
      byte[] raw = ns.rawScript();
      if (raw != null) {
        putScript(ns.scriptHash(), new ScriptEntry(ScriptEntry.NATIVE, raw));
      }
    }
  }

  private void putDatum(byte[] hash, byte[] datum) {
    // No containsKey guard: a repeated hash carries the same datum and KeepFirst dedups at
    // compaction, so this stays a write — no read-modify-write that would page-fault (ADR-0025).
    datumByHash.put(hash, datum);
  }

  private void putScript(byte[] hash, ScriptEntry entry) {
    scriptByHash.put(hash, encodeScript(entry));
  }

  private static String plutusLang(WitnessSet.PlutusScript s) {
    return switch (s.language()) {
      case V1 -> ScriptEntry.PLUTUS_V1;
      case V2 -> ScriptEntry.PLUTUS_V2;
      case V3 -> ScriptEntry.PLUTUS_V3;
    };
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

  public List<Match> matchesByStakeCredential(Credential cred) {
    return resolve(byStakeCred.getAll(credKey(cred)));
  }

  public List<Match> matchesByAsset(AssetId asset) {
    return resolve(byAsset.getAll(assetKey(asset)));
  }

  public List<Match> matchesByPolicy(byte[] policyId) {
    return resolve(byPolicy.getAll(policyId));
  }

  public List<Match> createdBy(byte[] txId) {
    return resolve(byCreatingTx.getAll(txId));
  }

  public List<Match> spentBy(byte[] txId) {
    return resolve(bySpendingTx.getAll(txId));
  }

  public Optional<byte[]> datum(byte[] hash) {
    return datumByHash.get(hash);
  }

  public Optional<ScriptEntry> script(byte[] hash) {
    return scriptByHash.get(hash).map(OffHeapIndex::decodeScript);
  }

  public List<MetadataEntry> metadata(long slot) {
    List<MetadataEntry> out = new ArrayList<>();
    for (byte[] e : metadataBySlot.getAll(slotKey(slot))) {
      out.add(decodeMetadata(e));
    }
    return out;
  }

  public Optional<TxRecord> tx(byte[] txId) {
    return txById.get(txId).map(OffHeapIndex::decodeTxRecord);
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

  /**
   * All assets ever minted — the distinct keys of the {@code assetSupply} store (the accumulator
   * may emit a key per run, so dedupe), each decoded back to its {@link AssetId}.
   */
  public List<AssetId> mintedAssets() {
    Set<AssetId> assets = new LinkedHashSet<>();
    assetSupply.forEach((k, v) -> assets.add(assetIdFromKey(k)));
    return new ArrayList<>(assets);
  }

  /** Every match (a full scan over the matches map), for snapshots / oracle cross-checks. */
  public List<Match> allMatches() {
    List<Match> out = new ArrayList<>();
    matches.forEach((k, v) -> out.add(decodeMatch(k, v)));
    return out;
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

  // ================================ key / value codecs ==========================================

  /** The 40-byte sorted key: 32-byte txId followed by the output index as big-endian u64. */
  private static byte[] refKey(OutputRef ref) {
    byte[] k = new byte[40];
    System.arraycopy(ref.txId(), 0, k, 0, 32);
    long ix = ref.index();
    for (int b = 0; b < 8; b++) {
      k[39 - b] = (byte) (ix >>> (8 * b));
    }
    return k;
  }

  private static byte[] credKey(Credential c) {
    byte[] h = c.hash();
    byte[] k = new byte[h.length + 1];
    k[0] = (byte) (c.isScript() ? 1 : 0);
    System.arraycopy(h, 0, k, 1, h.length);
    return k;
  }

  private static byte[] assetKey(AssetId a) {
    byte[] p = a.policyId();
    byte[] n = a.assetName();
    byte[] k = new byte[p.length + n.length];
    System.arraycopy(p, 0, k, 0, p.length);
    System.arraycopy(n, 0, k, p.length, n.length);
    return k;
  }

  /** Reverse of {@link #assetKey}: split at the fixed 28-byte (Blake2b-224) policy hash. */
  private static AssetId assetIdFromKey(byte[] k) {
    return new AssetId(Arrays.copyOfRange(k, 0, 28), Arrays.copyOfRange(k, 28, k.length));
  }

  private static byte[] slotKey(long slot) {
    return ByteBuffer.allocate(8).putLong(slot).array();
  }

  private static long readLong(byte[] b, int off) {
    return ByteBuffer.wrap(b, off, 8).getLong();
  }

  private static byte[] encodeTxRecord(TxRecord r) {
    byte[] hash = r.point().hash();
    return ByteBuffer.allocate(8 + 4 + hash.length + 8 + 4)
        .putLong(r.point().slot())
        .putInt(hash.length)
        .put(hash)
        .putLong(r.blockNo())
        .putInt(r.blockIndex())
        .array();
  }

  private static TxRecord decodeTxRecord(byte[] b) {
    ByteBuffer buf = ByteBuffer.wrap(b);
    long slot = buf.getLong();
    byte[] hash = new byte[buf.getInt()];
    buf.get(hash);
    long blockNo = buf.getLong();
    int blockIndex = buf.getInt();
    return new TxRecord(new IndexPoint(slot, hash), blockNo, blockIndex);
  }

  private static byte[] encodeScript(ScriptEntry e) {
    byte[] lang = e.language().getBytes(StandardCharsets.UTF_8);
    return ByteBuffer.allocate(4 + lang.length + 4 + e.bytes().length)
        .putInt(lang.length)
        .put(lang)
        .putInt(e.bytes().length)
        .put(e.bytes())
        .array();
  }

  private static ScriptEntry decodeScript(byte[] b) {
    ByteBuffer buf = ByteBuffer.wrap(b);
    byte[] lang = new byte[buf.getInt()];
    buf.get(lang);
    byte[] bytes = new byte[buf.getInt()];
    buf.get(bytes);
    return new ScriptEntry(new String(lang, StandardCharsets.UTF_8), bytes);
  }

  private static byte[] encodeMetadata(MetadataEntry e) {
    byte[] id = e.txId().getBytes(StandardCharsets.UTF_8);
    return ByteBuffer.allocate(4 + id.length + 4 + e.bytes().length)
        .putInt(id.length)
        .put(id)
        .putInt(e.bytes().length)
        .put(e.bytes())
        .array();
  }

  private static MetadataEntry decodeMetadata(byte[] b) {
    ByteBuffer buf = ByteBuffer.wrap(b);
    byte[] id = new byte[buf.getInt()];
    buf.get(id);
    byte[] bytes = new byte[buf.getInt()];
    buf.get(bytes);
    return new MetadataEntry(new String(id, StandardCharsets.UTF_8), bytes);
  }

  private static String hex(byte[] b) {
    return java.util.HexFormat.of().formatHex(b);
  }
}
