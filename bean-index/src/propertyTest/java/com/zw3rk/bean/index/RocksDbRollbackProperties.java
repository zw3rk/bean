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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;

/**
 * The general drift guard for the RocksDB serving/export backend under live-follow rollback
 * (ADR-0039; rules 4/8). Random mint / multi-asset-mint / transfer / burn sequences are applied to
 * a {@link RocksDbIndex}, then the volatile tail is rolled back to a random earlier tip; every
 * maintained projection the CNT/DEX export reads must then equal a from-scratch {@link
 * InMemoryIndex} recompute over the surviving chain prefix — the independent reference
 * implementation.
 *
 * <p>{@code IndexProperties.rollbackToEarlierTipEqualsApplyingThePrefix} covers only the on-heap
 * {@code InMemoryIndex} and is holder-blind (match set + one asset's supply); this exercises the
 * RocksDB journal-undo against the recompute across the leaderboards ({@code MOST_HOLDERS} /{@code
 * TOP_SUPPLY} /{@code NEWEST}), per-asset supply / first-mint, and every secondary index ({@code
 * byAddress} /{@code byPolicy} /{@code byAsset} /{@code byCreatingTx} /{@code bySpendingTx} /{@code
 * txById}). Settled history is append-only and never reorgs, so the rollback stays on the volatile
 * window. Self-contained generators (the {@code propertyTest} source set cannot see the {@code
 * test} fixtures).
 */
class RocksDbRollbackProperties {

  private static final int N_ASSETS = 4;
  private static final int N_ADDR = 4;
  private static final int LB = 100; // > any generated distinct-asset count: no top-N truncation

  private static final AssetId[] ASSETS = new AssetId[N_ASSETS];

  static {
    for (int i = 0; i < N_ASSETS; i++) {
      ASSETS[i] = asset(0x40 + i, "AST" + i);
    }
  }

  /** One transaction plan: kind 0=mint, 1=multi-mint, 2=transfer, 3=burn. */
  record Op(int kind, int assetA, int assetB, int addr, int qty) {}

  record Scenario(List<List<Op>> blocks, int rollbackTo) {}

  @Property(tries = 40)
  void rocksDbProjectionsEqualInMemoryRecomputeAfterRollback(@ForAll("scenarios") Scenario s)
      throws IOException {
    List<IngestBlock> chain = materialize(s.blocks());
    int n = chain.size();
    int k = Math.min(s.rollbackTo(), n - 1);

    // Ground truth: a fresh InMemory fold over the SURVIVING prefix (blocks 0..k), plus a from-
    // scratch AssetMetadataProjection over the same prefix as the CIP-25 reference (independent of
    // RocksDB) - the ASSET_CIP25 CF must equal it after the random rollback (#96).
    InMemoryIndex oracle = new InMemoryIndex();
    AssetMetadataProjection cip25Oracle = new AssetMetadataProjection();
    for (int i = 0; i <= k; i++) {
      oracle.apply(chain.get(i));
      cip25Oracle.apply(chain.get(i));
    }

    Path dir = Files.createTempDirectory("bean-rocks-rollback-prop");
    try (RocksDbIndex rocks = RocksDbIndex.open(dir)) {
      for (IngestBlock block : chain) {
        rocks.apply(block);
        // Touch every ranking after each block so the leaderboard caches are BUILT mid-fold; the
        // next block's selective invalidation must then keep them correct. Without this the caches
        // are only built once at the end and the invalidation logic is never exercised (this is
        // what
        // surfaces stale-holderCount-after-spend drift on TOP_SUPPLY/NEWEST).
        for (AssetAnalytics.Ranking ranking : AssetAnalytics.Ranking.values()) {
          AssetAnalytics.leaderboard(rocks, ranking, LB);
        }
      }
      rocks.rollbackTo(point(k));
      assertEquivalent(oracle, rocks);
      assertCip25Equivalent(cip25Oracle, rocks);
    } finally {
      deleteRecursively(dir);
    }
  }

  /**
   * The ASSET_CIP25 CF, after the random rollback, must equal a from-scratch {@link
   * AssetMetadataProjection} recompute over the surviving prefix for every asset - latest positive
   * mint survives undo, a rolled-back first-mint is gone, a burn never wrote (#96).
   */
  private static void assertCip25Equivalent(AssetMetadataProjection expected, RocksDbIndex actual) {
    for (AssetId asset : ASSETS) {
      Optional<AssetMetadataProjection.Cip25Record> exp = expected.cip25Record(asset);
      Optional<AssetMetadataProjection.Cip25Record> act = actual.cip25Record(asset);
      assertEquals(
          exp.isPresent(), act.isPresent(), "ASSET_CIP25 presence for " + hex(asset.policyId()));
      if (exp.isPresent()) {
        assertEquals(exp.get().metadata().name(), act.get().metadata().name(), "cip25 name");
        assertEquals(exp.get().metadata().image(), act.get().metadata().image(), "cip25 image");
        assertEquals(exp.get().slotNo(), act.get().slotNo(), "cip25 slot");
        assertEquals(exp.get().blockNo(), act.get().blockNo(), "cip25 block");
        assertArrayEquals(exp.get().txId(), act.get().txId(), "cip25 txId");
      }
    }
  }

  @Provide
  Arbitrary<Scenario> scenarios() {
    Arbitrary<Op> op =
        Combinators.combine(
                Arbitraries.integers().between(0, 3),
                Arbitraries.integers().between(0, N_ASSETS - 1),
                Arbitraries.integers().between(0, N_ASSETS - 1),
                Arbitraries.integers().between(0, N_ADDR - 1),
                Arbitraries.integers().between(1, 1000))
            .as(Op::new);
    Arbitrary<List<Op>> blockPlan = op.list().ofMinSize(0).ofMaxSize(3);
    Arbitrary<List<List<Op>>> blocks = blockPlan.list().ofMinSize(1).ofMaxSize(6);
    return blocks.flatMap(
        bs -> Arbitraries.integers().between(0, bs.size() - 1).map(k -> new Scenario(bs, k)));
  }

  // ---- deterministic materializer (tracks live UTxOs so spends reference real refs) ------------

  private record LiveUtxo(OutputRef ref, byte[] address, MultiAsset bundle) {}

  private List<IngestBlock> materialize(List<List<Op>> plan) {
    Deque<LiveUtxo> live = new ArrayDeque<>();
    int[] txCounter = {1};
    List<IngestBlock> out = new ArrayList<>();
    for (int i = 0; i < plan.size(); i++) {
      List<BlockTransaction> txs = new ArrayList<>();
      for (Op op : plan.get(i)) {
        materializeOp(op, live, txCounter, txs);
      }
      out.add(new IngestBlock(point(i), i + 1L, txs));
    }
    return out;
  }

  private void materializeOp(
      Op op, Deque<LiveUtxo> live, int[] txCounter, List<BlockTransaction> txs) {
    switch (op.kind()) {
      case 2 -> { // transfer: spend the oldest asset-bearing UTxO, re-home the bundle
        LiveUtxo victim = pollAssetUtxo(live);
        if (victim == null) {
          mint(op, live, txCounter, txs);
          return;
        }
        byte[] to = address((op.addr() + 1) % N_ADDR);
        byte[] txid = txId(txCounter[0]++);
        Transaction tx =
            transaction(
                txid,
                List.of(new Transaction.Input(victim.ref().txId(), victim.ref().index())),
                List.of(
                    new Transaction.Output(to, new Transaction.Value(1_000_000L, victim.bundle()))),
                MultiAsset.EMPTY);
        txs.add(btx(tx));
        live.addLast(new LiveUtxo(new OutputRef(txid, 0), to, victim.bundle()));
      }
      case 3 -> { // burn: spend the oldest asset-bearing UTxO, mint its negation, no output
        LiveUtxo victim = pollAssetUtxo(live);
        if (victim == null) {
          mint(op, live, txCounter, txs);
          return;
        }
        byte[] txid = txId(txCounter[0]++);
        Transaction tx =
            transaction(
                txid,
                List.of(new Transaction.Input(victim.ref().txId(), victim.ref().index())),
                List.of(),
                negate(victim.bundle()));
        txs.add(btx(tx));
      }
      case 1 -> { // multi-asset mint into one output
        byte[] addr = address(op.addr());
        AssetId a = ASSETS[op.assetA()];
        AssetId b = ASSETS[op.assetB()];
        Map<com.zw3rk.bean.ledger.conway.AssetId, BigInteger> bundle = new LinkedHashMap<>();
        bundle.merge(toLedger(a), BigInteger.valueOf(op.qty()), BigInteger::add);
        bundle.merge(toLedger(b), BigInteger.valueOf(op.qty() + 1L), BigInteger::add);
        MultiAsset multi = new MultiAsset(bundle);
        int n = txCounter[0]++;
        byte[] txid = txId(n);
        Transaction tx =
            transaction(
                txid,
                List.of(),
                List.of(new Transaction.Output(addr, new Transaction.Value(2_000_000L, multi))),
                multi);
        // CIP-25 aux for the distinct minted assets, name varying per tx so re-mints change the
        // latest-mint-wins snapshot (the CF-rollback drift class under test).
        txs.add(btx(tx, aux721(multi, n)));
        live.addLast(new LiveUtxo(new OutputRef(txid, 0), addr, multi));
      }
      default -> mint(op, live, txCounter, txs); // single-asset mint
    }
  }

  private void mint(Op op, Deque<LiveUtxo> live, int[] txCounter, List<BlockTransaction> txs) {
    byte[] addr = address(op.addr());
    MultiAsset multi = oneAsset(ASSETS[op.assetA()], op.qty());
    int n = txCounter[0]++;
    byte[] txid = txId(n);
    Transaction tx =
        transaction(
            txid,
            List.of(),
            List.of(new Transaction.Output(addr, new Transaction.Value(2_000_000L, multi))),
            multi);
    txs.add(btx(tx, aux721(multi, n)));
    live.addLast(new LiveUtxo(new OutputRef(txid, 0), addr, multi));
  }

  private static LiveUtxo pollAssetUtxo(Deque<LiveUtxo> live) {
    for (var it = live.iterator(); it.hasNext(); ) {
      LiveUtxo u = it.next();
      if (!u.bundle().quantities().isEmpty()) {
        it.remove();
        return u;
      }
    }
    return null;
  }

  private static MultiAsset negate(MultiAsset bundle) {
    Map<com.zw3rk.bean.ledger.conway.AssetId, BigInteger> m = new LinkedHashMap<>();
    bundle.quantities().forEach((asset, qty) -> m.put(asset, qty.negate()));
    return new MultiAsset(m);
  }

  // ---- equivalence over the full projection surface --------------------------------------------

  private static void assertEquivalent(InMemoryIndex expected, QueryIndex actual) {
    assertEquals(expected.tip(), actual.tip(), "tip");
    assertEquals(expected.matchCount(), actual.matchCount(), "matchCount");
    assertEquals(set(expected.allMatches()), set(actual.allMatches()), "matches + spentAt");
    assertEquals(set(expected.mintedAssets()), set(actual.mintedAssets()), "mintedAssets");

    for (AssetAnalytics.Ranking ranking : AssetAnalytics.Ranking.values()) {
      assertEquals(
          AssetAnalytics.leaderboard(expected, ranking, LB),
          AssetAnalytics.leaderboard(actual, ranking, LB),
          "leaderboard " + ranking);
    }

    for (AssetId asset : expected.mintedAssets()) {
      assertEquals(expected.assetSupply(asset), actual.assetSupply(asset), "ASSET_SUPPLY");
      assertEquals(
          expected.assetFirstMintSlot(asset), actual.assetFirstMintSlot(asset), "ASSET_FIRST_MINT");
      assertEquals(
          set(expected.matchesByAsset(asset)), set(actual.matchesByAsset(asset)), "byAsset");
      assertEquals(
          set(expected.matchesByPolicy(asset.policyId())),
          set(actual.matchesByPolicy(asset.policyId())),
          "byPolicy");
    }

    Map<String, byte[]> addresses = new LinkedHashMap<>();
    Map<String, byte[]> txids = new LinkedHashMap<>();
    for (Match match : expected.allMatches()) {
      addresses.put(hex(match.address()), match.address());
      txids.put(hex(match.ref().txId()), match.ref().txId());
      match.spent().ifPresent(s -> txids.put(hex(s.spendingTxId()), s.spendingTxId()));
      assertEquals(expected.getMatch(match.ref()), actual.getMatch(match.ref()), "getMatch");
    }
    for (byte[] address : addresses.values()) {
      assertEquals(
          set(expected.matchesByAddress(address)),
          set(actual.matchesByAddress(address)),
          "byAddress");
    }
    for (byte[] txId : txids.values()) {
      assertEquals(set(expected.createdBy(txId)), set(actual.createdBy(txId)), "byCreatingTx");
      assertEquals(set(expected.spentBy(txId)), set(actual.spentBy(txId)), "bySpendingTx");
      assertEquals(expected.tx(txId), actual.tx(txId), "txById");
    }
  }

  private static <T> Set<T> set(List<T> list) {
    return new HashSet<>(list);
  }

  // ---- self-contained builders -----------------------------------------------------------------

  private static Transaction transaction(
      byte[] txId,
      List<Transaction.Input> inputs,
      List<Transaction.Output> outputs,
      MultiAsset mint) {
    return new Transaction(
        txId,
        inputs,
        outputs,
        0L,
        0L,
        0L,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        mint);
  }

  private static BlockTransaction btx(Transaction tx) {
    return new BlockTransaction(tx, tx.txId(), new WitnessSet(List.of()), new byte[0], null, true);
  }

  private static BlockTransaction btx(Transaction tx, byte[] aux) {
    return new BlockTransaction(tx, tx.txId(), new WitnessSet(List.of()), new byte[0], aux, true);
  }

  /**
   * A #6.259 auxiliary blob carrying a CIP-25 (label 721) v2 map for each positively-minted asset
   * in {@code bundle}, with {@code name = "m" + n} (varying per tx). Every ASSET has a distinct
   * policy, so one policy-map per asset is unambiguous.
   */
  private static byte[] aux721(MultiAsset bundle, int n) {
    List<Map.Entry<com.zw3rk.bean.ledger.conway.AssetId, BigInteger>> minted =
        bundle.quantities().entrySet().stream().filter(e -> e.getValue().signum() > 0).toList();
    CborWriter w =
        new CborWriter()
            .writeTag(259)
            .writeMapHeader(1)
            .writeUInt(0) // key 0 => transaction metadata
            .writeMapHeader(1)
            .writeUInt(721) // CIP-25 label
            .writeMapHeader(minted.size());
    for (Map.Entry<com.zw3rk.bean.ledger.conway.AssetId, BigInteger> e : minted) {
      w.writeBytes(e.getKey().policyId())
          .writeMapHeader(1)
          .writeBytes(e.getKey().assetName())
          .writeMapHeader(1)
          .writeText("name")
          .writeText("m" + n);
    }
    return w.toByteArray();
  }

  private static AssetId asset(int policyFill, String name) {
    return new AssetId(fill(28, policyFill), name.getBytes(StandardCharsets.UTF_8));
  }

  private static MultiAsset oneAsset(AssetId id, long qty) {
    Map<com.zw3rk.bean.ledger.conway.AssetId, BigInteger> m = new LinkedHashMap<>();
    m.put(toLedger(id), BigInteger.valueOf(qty));
    return new MultiAsset(m);
  }

  private static com.zw3rk.bean.ledger.conway.AssetId toLedger(AssetId id) {
    return new com.zw3rk.bean.ledger.conway.AssetId(id.policyId(), id.assetName());
  }

  private static byte[] address(int idx) {
    byte[] a = new byte[57];
    a[0] = 0x00; // base address, testnet
    java.util.Arrays.fill(a, 1, 29, (byte) (0x10 + idx));
    java.util.Arrays.fill(a, 29, 57, (byte) (0x20 + idx));
    return a;
  }

  private static IndexPoint point(int i) {
    return new IndexPoint((i + 1) * 10L, seq(32, i + 1));
  }

  /** A 32-byte tx id encoding {@code n} in the leading bytes — globally unique across the chain. */
  private static byte[] txId(int n) {
    return seq(32, n);
  }

  private static byte[] seq(int len, int n) {
    byte[] b = new byte[len];
    b[0] = (byte) (n >>> 24);
    b[1] = (byte) (n >>> 16);
    b[2] = (byte) (n >>> 8);
    b[3] = (byte) n;
    return b;
  }

  private static byte[] fill(int len, int b) {
    byte[] out = new byte[len];
    java.util.Arrays.fill(out, (byte) b);
    return out;
  }

  private static String hex(byte[] bytes) {
    return java.util.HexFormat.of().formatHex(bytes);
  }

  private static void deleteRecursively(Path dir) throws IOException {
    if (!Files.exists(dir)) {
      return;
    }
    try (var paths = Files.walk(dir)) {
      for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
