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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.index.OutputRef;
import com.zw3rk.bean.index.dex.SundaeSwapV3.PoolDecodeStatus;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** SundaeSwap V3 registration-gate audit over unspent pool-policy UTxOs. */
final class SundaeSwapV3PoolAuditTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final byte[] POOL_ID =
      HEX.parseHex("865c2402b4b4fa28357c91ce0bd0ef409b49cb7a312be852675cf2d5");
  private static final AssetId POOL_NFT =
      asset(SundaeSwapV3.POOL_POLICY, poolNftName(SundaeSwapV3.POOL_NFT_LABEL, POOL_ID));
  private static final AssetId CHAIRMAN_MEOW =
      asset("eda69ce0f80d0f2ff78892b07fe648ec5bf5375afc1ed545278cb150", "43686169726d616e4d656f77");
  private static final AssetId REFERENCE_TOKEN =
      asset(SundaeSwapV3.POOL_POLICY, poolNftName(HEX.parseHex("000643b0"), POOL_ID));

  @Test
  void countsUnspentPoolCandidatesByDecoderStatus() {
    Match decoded = poolMatch(0, datum(30, 30), scriptAddress(SundaeSwapV3.POOL_POLICY));
    Match asymmetric = poolMatch(1, datum(30, 31), scriptAddress(SundaeSwapV3.POOL_POLICY));
    Match missingDatum = poolMatch(2, null, scriptAddress(SundaeSwapV3.POOL_POLICY));
    Match wrongAddress =
        poolMatch(3, datum(30, 30), scriptAddress(mutated(SundaeSwapV3.POOL_POLICY)));
    Match nonPoolPolicyMatch = referenceTokenMatch(4);
    Match spentHistoricalPool =
        poolMatch(5, datum(30, 31), scriptAddress(SundaeSwapV3.POOL_POLICY))
            .withSpend(new Match.Spend(point(10), txId(99), 0, null));

    SundaeSwapV3PoolAudit.Summary summary =
        SundaeSwapV3PoolAudit.scan(
            List.of(
                decoded,
                asymmetric,
                missingDatum,
                wrongAddress,
                nonPoolPolicyMatch,
                spentHistoricalPool));

    assertEquals(6, summary.policyMatches());
    assertEquals(5, summary.unspentPolicyMatches(), "spent pool outputs are historical, not live");
    assertEquals(4, summary.poolCandidates(), "reference tokens are not pool candidates");
    assertEquals(1, summary.decoded());
    assertEquals(1, summary.asymmetricFees());
    assertEquals(1, summary.count(PoolDecodeStatus.DECODED));
    assertEquals(1, summary.count(PoolDecodeStatus.ASYMMETRIC_FEES));
    assertEquals(1, summary.count(PoolDecodeStatus.MISSING_INLINE_DATUM));
    assertEquals(1, summary.count(PoolDecodeStatus.WRONG_POOL_ADDRESS));
    assertEquals(0, summary.count(PoolDecodeStatus.NOT_POOL_CANDIDATE));
  }

  @Test
  void reportJsonIncludesStableGateCountsAndFailureAdvice() {
    SundaeSwapV3PoolAudit.Summary summary =
        SundaeSwapV3PoolAudit.scan(
            List.of(
                poolMatch(0, datum(30, 30), scriptAddress(SundaeSwapV3.POOL_POLICY)),
                poolMatch(1, datum(30, 31), scriptAddress(SundaeSwapV3.POOL_POLICY))));

    String json = summary.toJson();

    assertTrue(json.contains("\"dex\":\"SUNDAESWAP_V3\""));
    assertTrue(json.contains("\"pool_policy\":\"" + SundaeSwapV3.POOL_CRED_HEX + "\""));
    assertTrue(json.contains("\"pool_candidates\":2"));
    assertTrue(json.contains("\"decoded\":1"));
    assertTrue(json.contains("\"asymmetric_fees\":1"));
    assertTrue(json.contains("\"statuses\":{\"asymmetric_fees\":1,\"decoded\":1}"));
    assertTrue(SundaeSwapV3PoolAudit.failureAdvice(summary).orElseThrow().contains("asymmetric"));
  }

  @Test
  void symmetricOnlyDecoderBehaviorRemainsFailClosedForAsymmetricFees() {
    SundaeSwapV3 def = new SundaeSwapV3();

    assertTrue(
        def.decodePool(
                poolValue(),
                738_123_299L,
                datum(30, 31),
                scriptAddress(SundaeSwapV3.POOL_POLICY),
                1,
                1,
                "tx")
            .isEmpty());
    assertEquals(
        PoolDecodeStatus.ASYMMETRIC_FEES,
        def.diagnosePool(
                poolValue(), 738_123_299L, datum(30, 31), scriptAddress(SundaeSwapV3.POOL_POLICY))
            .status());
  }

  private static Match poolMatch(int n, byte[] datum, byte[] address) {
    Match.DatumRef datumRef =
        datum == null ? Match.DatumRef.NONE : Match.DatumRef.ofInline(new byte[32], datum);
    return Match.created(
        new OutputRef(txId(n), 0), 0, address, 738_123_299L, poolValue(), datumRef, null, point(n));
  }

  private static Match referenceTokenMatch(int n) {
    return Match.created(
        new OutputRef(txId(n), 0),
        0,
        scriptAddress(SundaeSwapV3.POOL_POLICY),
        2_000_000L,
        new MultiAsset(Map.of(REFERENCE_TOKEN, BigInteger.ONE)),
        Match.DatumRef.NONE,
        null,
        point(n));
  }

  private static MultiAsset poolValue() {
    return new MultiAsset(
        Map.of(POOL_NFT, BigInteger.ONE, CHAIRMAN_MEOW, BigInteger.valueOf(14_597_756L)));
  }

  private static byte[] datum(long bidFee, long askFee) {
    CborWriter w = new CborWriter();
    w.writeTag(121).writeArrayHeader(8).writeBytes(POOL_ID).writeArrayHeader(2);
    writeAsset(w, Optional.empty());
    writeAsset(w, Optional.of(CHAIRMAN_MEOW));
    w.writeUInt(1)
        .writeUInt(bidFee)
        .writeUInt(askFee)
        .writeUInt(0)
        .writeUInt(0)
        .writeUInt(177_896_000L);
    return w.toByteArray();
  }

  private static void writeAsset(CborWriter w, Optional<AssetId> asset) {
    w.writeArrayHeader(2);
    if (asset.isEmpty()) {
      w.writeBytes(new byte[0]).writeBytes(new byte[0]);
    } else {
      w.writeBytes(asset.get().policyId()).writeBytes(asset.get().assetName());
    }
  }

  private static AssetId asset(String policyHex, String nameHex) {
    return asset(HEX.parseHex(policyHex), HEX.parseHex(nameHex));
  }

  private static AssetId asset(byte[] policy, byte[] name) {
    return new AssetId(policy, name);
  }

  private static byte[] poolNftName(byte[] label, byte[] poolId) {
    byte[] out = Arrays.copyOf(label, label.length + poolId.length);
    System.arraycopy(poolId, 0, out, label.length, poolId.length);
    return out;
  }

  private static byte[] scriptAddress(byte[] paymentCredential) {
    byte[] address = new byte[57];
    address[0] = 0x31;
    System.arraycopy(paymentCredential, 0, address, 1, paymentCredential.length);
    Arrays.fill(address, 29, address.length, (byte) 0x07);
    return address;
  }

  private static byte[] mutated(byte[] bytes) {
    byte[] out = bytes.clone();
    out[0] ^= 1;
    return out;
  }

  private static IndexPoint point(int n) {
    byte[] hash = new byte[32];
    Arrays.fill(hash, (byte) n);
    return new IndexPoint(n, hash);
  }

  private static byte[] txId(int n) {
    byte[] tx = new byte[32];
    Arrays.fill(tx, (byte) n);
    return tx;
  }
}
