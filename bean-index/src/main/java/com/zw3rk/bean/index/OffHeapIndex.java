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
import com.zw3rk.bean.storage.OffHeapHashMap;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * A <b>forward-only, off-heap</b> projection of the chain — the genesis-scale backing for the
 * {@code --from-genesis} fold (ADR-0006, the off-heap footprint goal; #115). It mirrors {@link
 * InMemoryIndex}'s projection exactly (a {@code MultiEraBlockDecoderTest}-style differential test
 * pins the equivalence) but holds every match + secondary index + side table in mutable
 * memory-mapped {@link OffHeapHashMap}s, so the Java heap does <b>not</b> grow with the chain: a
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
  private final OffHeapHashMap matches; // refKey -> MatchCodec(create-only match) — never rewritten
  private final OffHeapHashMap
      spentAt; // refKey -> MatchCodec.encodeSpend(spend) — the spend-side store (#130)
  private final OffHeapHashMap byAddress; // address -> refKey* (multimap)
  private final OffHeapHashMap byPaymentCred; // credKey -> refKey*
  private final OffHeapHashMap byStakeCred; // credKey -> refKey*
  private final OffHeapHashMap byAsset; // assetKey -> refKey*
  private final OffHeapHashMap byPolicy; // policy -> refKey*
  private final OffHeapHashMap byCreatingTx; // txId -> refKey*
  private final OffHeapHashMap bySpendingTx; // txId -> refKey*
  private final OffHeapHashMap txById; // txId -> TxRecord
  private final OffHeapHashMap datumByHash; // hash -> datum bytes
  private final OffHeapHashMap scriptByHash; // hash -> ScriptEntry
  private final OffHeapHashMap metadataBySlot; // slot -> MetadataEntry* (multimap)
  private final OffHeapHashMap assetSupply; // assetKey -> BigInteger
  private final OffHeapHashMap assetFirstMint; // assetKey -> slot (u64)
  private final List<OffHeapHashMap> all = new ArrayList<>();

  private IndexPoint tip; // null == origin

  /**
   * Create an off-heap index under {@code dir}, sized for roughly {@code expectedMatches} outputs.
   * The map files are sparse and the hash tables grow on demand (#145), so {@code expectedMatches}
   * is a sizing hint, not a hard cap — each map starts sized to its own cardinality and doubles if a
   * workload exceeds it.
   */
  public OffHeapIndex(Path dir, long expectedMatches) throws IOException {
    long m = Math.max(1024, expectedMatches);
    // Each map's HASH TABLE is sized to ITS OWN cardinality, not the global output count `m`. The
    // maps hold wildly different key counts — outputs (matches/spentAt) ≫ txs ≫ addresses ≫ payment
    // creds ≫ assets ≫ stake creds / policies ≫ scripts. Sizing every table for `m` bloated the
    // index
    // to ~140 GB of mostly-empty, scattered table pages (only ~20 GB was real data), and since the
    // tables are randomly probed, the from-genesis fold page-faulted on every insert (#145). The
    // divisors below are conservative cardinality ratios — chosen so load factors stay well under 1
    // even on mainnet's full history (under-sizing would overflow mid-fold, so headroom >
    // tightness).
    // Per-record .dat budgets are unchanged: sparse ceilings, only touched pages use disk. The
    // spend-side map (#130) keeps the create record immutable — a spend goes to {@code spentAt},
    // never rewriting matches.
    this.matches = open(dir, "matches", slots(m, 1), m * 512); // ~every output
    this.spentAt = open(dir, "spentAt", slots(m, 1), m * 160); // ~every output is eventually spent
    this.byAddress = open(dir, "byAddress", slots(m, 4), m * 256); // distinct addresses
    this.byPaymentCred = open(dir, "byPaymentCred", slots(m, 8), m * 256);
    this.byStakeCred = open(dir, "byStakeCred", slots(m, 16), m * 256);
    this.byAsset = open(dir, "byAsset", slots(m, 4), m * 256); // distinct native assets (NFT-heavy)
    this.byPolicy = open(dir, "byPolicy", slots(m, 16), m * 256);
    this.byCreatingTx = open(dir, "byCreatingTx", slots(m, 4), m * 256); // distinct txs
    this.bySpendingTx = open(dir, "bySpendingTx", slots(m, 4), m * 256);
    this.txById = open(dir, "txById", slots(m, 4), m * 128);
    this.datumByHash = open(dir, "datumByHash", slots(m, 8), m * 256);
    this.scriptByHash = open(dir, "scriptByHash", slots(m, 64), m * 256);
    this.metadataBySlot = open(dir, "metadataBySlot", slots(m, 8), m * 256);
    this.assetSupply = open(dir, "assetSupply", slots(m, 4), m * 48);
    this.assetFirstMint = open(dir, "assetFirstMint", slots(m, 4), m * 48);
  }

  /**
   * Per-map table capacity: a fraction of the global output estimate, floored so tests stay valid.
   */
  private static long slots(long m, long divisor) {
    return Math.max(1024, m / divisor);
  }

  private OffHeapHashMap open(Path dir, String name, long cap, long data) throws IOException {
    OffHeapHashMap map = OffHeapHashMap.create(dir.resolve(name), cap, data);
    all.add(map);
    return map;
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
    if (!matches.containsKey(rk)) {
      return; // spends an output created before our origin
    }
    // Record the spend in the spend-side store (#130) — the create record in {@code matches} is
    // left
    // untouched, so no dead create-only record accumulates. On a valid settled chain an output is
    // spent at most once, so this is a single append (never a replace).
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
    BigInteger before = assetSupply.get(key).map(BigInteger::new).orElse(BigInteger.ZERO);
    assetSupply.put(key, before.add(qty).toByteArray());
    if (qty.signum() > 0 && !assetFirstMint.containsKey(key)) {
      assetFirstMint.put(key, slotKey(slot));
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
    if (!datumByHash.containsKey(hash)) {
      datumByHash.put(hash, datum);
    }
  }

  private void putScript(byte[] hash, ScriptEntry entry) {
    if (!scriptByHash.containsKey(hash)) {
      scriptByHash.put(hash, encodeScript(entry));
    }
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

  /** Every match (a full scan over the matches map), for snapshots / oracle cross-checks. */
  public List<Match> allMatches() {
    List<Match> out = new ArrayList<>();
    matches.forEachLive((k, v) -> out.add(decodeMatch(k, v)));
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
        datumByHash.size(),
        scriptByHash.size(),
        metadataBySlot.size(),
        assetSupply.size());
  }

  private static IndexMemoryReport.Secondary offSecondary(String name, OffHeapHashMap m) {
    return new IndexMemoryReport.Secondary(name, m.size(), 0, m.bytesUsed());
  }

  @Override
  public void close() {
    for (OffHeapHashMap m : all) {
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
