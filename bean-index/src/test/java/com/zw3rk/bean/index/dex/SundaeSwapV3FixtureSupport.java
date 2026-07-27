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
package com.zw3rk.bean.index.dex;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.InMemoryIndex.MetadataEntry;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.index.OutputRef;
import com.zw3rk.bean.index.QueryIndex;
import com.zw3rk.bean.index.ScriptEntry;
import com.zw3rk.bean.index.TxRecord;
import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.kalxas.model.MultiAsset;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Properties;

public final class SundaeSwapV3FixtureSupport {

  private static final HexFormat HEX = HexFormat.of();
  private static final byte[] POOL_ADDRESS = scriptAddress(SundaeSwapV3.POOL_POLICY, true);
  private static final byte[] ORDER_ADDRESS =
      scriptAddress(HEX.parseHex(SundaeSwapV3.ORDER_CRED_HEX), false);

  private SundaeSwapV3FixtureSupport() {}

  public static Case nightUsdm() {
    return load(
        "/dex/sundae-v3/pools/night-usdm-before-ecbc.properties",
        "/dex/sundae-v3/orders/swap-night-usdm-11cc.properties",
        "/dex/sundae-v3/scoops/night-usdm-ecbc.properties");
  }

  public static Case nightUsda() {
    return load(
        "/dex/sundae-v3/pools/night-usda-before-9ecf.properties",
        "/dex/sundae-v3/orders/swap-night-usda-d442.properties",
        "/dex/sundae-v3/scoops/night-usda-9ecf.properties");
  }

  public static Case adaRobertKennedy() {
    return load(
        "/dex/sundae-v3/pools/ada-robertkennedy-before-8b48.properties",
        "/dex/sundae-v3/orders/swap-robertkennedy-8eee.properties",
        "/dex/sundae-v3/scoops/ada-robertkennedy-8b48.properties");
  }

  public static List<Case> scoopCases() {
    return List.of(nightUsdm(), nightUsda(), adaRobertKennedy());
  }

  private static Case load(String poolResource, String orderResource, String scoopResource) {
    PoolFixture pool = loadPool(poolResource);
    OrderFixture order = loadOrder(orderResource);
    ScoopFixture scoop = loadScoop(scoopResource);
    Transaction tx = ConwayTx.decodeTransaction(scoop.txCbor()).body();
    IngestBlock block =
        new IngestBlock(
            new IndexPoint(scoop.slot(), HEX.parseHex(scoop.blockHash())),
            scoop.blockNo(),
            List.of(Fixtures.btx(tx)));
    QueryIndex index =
        new FixedQueryIndex(
            Map.of(pool.ref(), pool.match(), order.ref(), order.match()),
            Map.of(
                pool.datumHashHex(),
                pool.inlineDatum(),
                order.datumHashHex(),
                order.inlineDatum()));
    return new Case(pool, order, scoop, tx, block, index);
  }

  private static PoolFixture loadPool(String resource) {
    Properties p = loadProperties(resource);
    String txId = required(p, "tx_id");
    long outputIndex = longValue(p, "output_index");
    byte[] inlineDatum = hex(p, "inline_datum");
    Optional<AssetId> assetA = assetRef(p, "asset_a");
    Optional<AssetId> assetB = assetRef(p, "asset_b");
    Match match =
        Match.created(
            ref(txId, outputIndex),
            0,
            POOL_ADDRESS,
            longValue(p, "coin"),
            poolValue(p, assetA, assetB),
            Match.DatumRef.ofInline(Blake2b.hash256(inlineDatum), inlineDatum),
            null,
            new IndexPoint(longValue(p, "slot"), HEX.parseHex(required(p, "tx_id"))));
    return new PoolFixture(
        required(p, "pool_id"),
        ref(txId, outputIndex),
        required(p, "datum_hash"),
        inlineDatum,
        assetA,
        bigInt(p, "expected_reserve_a"),
        assetB,
        bigInt(p, "expected_reserve_b"),
        intValue(p, "bid_fee"),
        intValue(p, "ask_fee"),
        match);
  }

  private static OrderFixture loadOrder(String resource) {
    Properties p = loadProperties(resource);
    String txId = required(p, "tx_id");
    long outputIndex = longValue(p, "output_index");
    byte[] inlineDatum = hex(p, "inline_datum");
    Match match =
        Match.created(
            ref(txId, outputIndex),
            0,
            ORDER_ADDRESS,
            longValue(p, "coin"),
            MultiAsset.EMPTY,
            Match.DatumRef.ofInline(Blake2b.hash256(inlineDatum), inlineDatum),
            null,
            new IndexPoint(0, HEX.parseHex(required(p, "tx_id"))));
    return new OrderFixture(
        required(p, "pool_id"),
        ref(txId, outputIndex),
        required(p, "datum_hash"),
        inlineDatum,
        assetRef(p, "offer"),
        bigInt(p, "offer_amount"),
        assetRef(p, "minimum_receive"),
        bigInt(p, "minimum_receive_amount"),
        match);
  }

  private static ScoopFixture loadScoop(String resource) {
    Properties p = loadProperties(resource);
    return new ScoopFixture(
        required(p, "tx_id"),
        required(p, "block_hash"),
        longValue(p, "slot"),
        longValue(p, "block_no"),
        bigInt(p, "expected_delta_a"),
        bigInt(p, "expected_delta_b"),
        hex(p, "tx_cbor"));
  }

  private static MultiAsset poolValue(
      Properties p, Optional<AssetId> assetA, Optional<AssetId> assetB) {
    Map<AssetId, BigInteger> quantities = new LinkedHashMap<>();
    quantities.put(new AssetId(SundaeSwapV3.POOL_POLICY, hex(p, "pool_nft_name")), BigInteger.ONE);
    assetA.ifPresent(asset -> quantities.put(asset, bigInt(p, "asset_a_quantity")));
    assetB.ifPresent(asset -> quantities.put(asset, bigInt(p, "asset_b_quantity")));
    return new MultiAsset(quantities);
  }

  private static Optional<AssetId> assetRef(Properties p, String prefix) {
    String policy = p.getProperty(prefix + "_policy", "").trim();
    String name = p.getProperty(prefix + "_name", "").trim();
    if (policy.isEmpty() && name.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(new AssetId(HEX.parseHex(policy), HEX.parseHex(name)));
  }

  private static OutputRef ref(String txId, long index) {
    return new OutputRef(HEX.parseHex(txId), index);
  }

  private static byte[] scriptAddress(byte[] paymentCredential, boolean base) {
    if (!base) {
      byte[] address = new byte[29];
      address[0] = 0x71;
      System.arraycopy(paymentCredential, 0, address, 1, paymentCredential.length);
      return address;
    }
    byte[] address = new byte[57];
    address[0] = 0x31;
    System.arraycopy(paymentCredential, 0, address, 1, paymentCredential.length);
    System.arraycopy(Fixtures.hash28(0x07), 0, address, 29, 28);
    return address;
  }

  private static Properties loadProperties(String resource) {
    Properties p = new Properties();
    try (InputStream in = SundaeSwapV3FixtureSupport.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("missing resource " + resource);
      }
      p.load(in);
    } catch (IOException e) {
      throw new IllegalStateException("failed to read " + resource, e);
    }
    return p;
  }

  private static byte[] hex(Properties p, String key) {
    return HEX.parseHex(required(p, key));
  }

  private static long longValue(Properties p, String key) {
    return Long.parseLong(required(p, key));
  }

  private static int intValue(Properties p, String key) {
    return Integer.parseInt(required(p, key));
  }

  private static BigInteger bigInt(Properties p, String key) {
    return new BigInteger(required(p, key));
  }

  private static String required(Properties p, String key) {
    String value = p.getProperty(key);
    if (value == null || value.isBlank()) {
      throw new IllegalStateException("missing " + key);
    }
    return value.trim();
  }

  public record Case(
      PoolFixture pool,
      OrderFixture order,
      ScoopFixture scoop,
      Transaction tx,
      IngestBlock block,
      QueryIndex index) {
    public QueryIndex hashOnlyDatumIndex() {
      return new FixedQueryIndex(
          Map.of(
              pool.ref(), hashOnly(pool.match(), pool.datumHashHex()),
              order.ref(), hashOnly(order.match(), order.datumHashHex())),
          Map.of(
              pool.datumHashHex(), pool.inlineDatum(), order.datumHashHex(), order.inlineDatum()));
    }
  }

  public record PoolFixture(
      String poolId,
      OutputRef ref,
      String datumHashHex,
      byte[] inlineDatum,
      Optional<AssetId> assetA,
      BigInteger expectedReserveA,
      Optional<AssetId> assetB,
      BigInteger expectedReserveB,
      int bidFee,
      int askFee,
      Match match) {}

  public record OrderFixture(
      String poolId,
      OutputRef ref,
      String datumHashHex,
      byte[] inlineDatum,
      Optional<AssetId> offerAsset,
      BigInteger offerAmount,
      Optional<AssetId> minimumReceiveAsset,
      BigInteger minimumReceiveAmount,
      Match match) {}

  public record ScoopFixture(
      String txId,
      String blockHash,
      long slot,
      long blockNo,
      BigInteger expectedDeltaA,
      BigInteger expectedDeltaB,
      byte[] txCbor) {}

  private record FixedQueryIndex(Map<OutputRef, Match> matches, Map<String, byte[]> datums)
      implements QueryIndex {
    @Override
    public Optional<IndexPoint> tip() {
      return Optional.empty();
    }

    @Override
    public int matchCount() {
      return matches.size();
    }

    @Override
    public Optional<Match> getMatch(OutputRef ref) {
      return Optional.ofNullable(matches.get(ref));
    }

    @Override
    public List<Match> matchesByAddress(byte[] address) {
      return List.of();
    }

    @Override
    public List<Match> matchesByPaymentCredential(Credential cred) {
      return List.of();
    }

    @Override
    public List<Match> matchesByStakeCredential(Credential cred) {
      return List.of();
    }

    @Override
    public List<Match> matchesByAsset(AssetId asset) {
      return List.of();
    }

    @Override
    public List<Match> matchesByPolicy(byte[] policyId) {
      return List.of();
    }

    @Override
    public List<Match> createdBy(byte[] txId) {
      return List.of();
    }

    @Override
    public List<Match> spentBy(byte[] txId) {
      return List.of();
    }

    @Override
    public Optional<byte[]> datum(byte[] hash) {
      return Optional.ofNullable(datums.get(HEX.formatHex(hash))).map(byte[]::clone);
    }

    @Override
    public Optional<ScriptEntry> script(byte[] hash) {
      return Optional.empty();
    }

    @Override
    public List<MetadataEntry> metadata(long slot) {
      return List.of();
    }

    @Override
    public Optional<TxRecord> tx(byte[] txId) {
      return Optional.empty();
    }

    @Override
    public BigInteger assetSupply(AssetId asset) {
      return BigInteger.ZERO;
    }

    @Override
    public OptionalLong assetFirstMintSlot(AssetId asset) {
      return OptionalLong.empty();
    }

    @Override
    public List<AssetId> mintedAssets() {
      return List.of();
    }

    @Override
    public List<Match> allMatches() {
      return List.copyOf(matches.values());
    }
  }

  private static Match hashOnly(Match match, String datumHashHex) {
    return new Match(
        match.ref(),
        match.transactionIndex(),
        match.address(),
        match.coin(),
        match.assets(),
        Match.DatumRef.ofHash(HEX.parseHex(datumHashHex)),
        match.scriptHash(),
        match.createdAt(),
        match.spentAt());
  }
}
