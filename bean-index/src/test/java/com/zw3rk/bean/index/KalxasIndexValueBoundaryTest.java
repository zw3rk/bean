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

import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.kalxas.model.MultiAsset;
import com.zw3rk.bean.ledger.conway.api.LedgerIndexingProjection;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Pins the owner-neutral ledger projection to Kalxas index-value boundary. */
final class KalxasIndexValueBoundaryTest {

  @Test
  void projectedOutputAndMintBecomeDefensiveKalxasValuesWithoutNarrowingQuantity() {
    byte[] policy = filled(28, 0x31);
    byte[] name = new byte[] {(byte) 0x80, 0x01, 0x02};
    BigInteger signedQuantity = BigInteger.ONE.shiftLeft(130).negate().add(BigInteger.valueOf(17));
    LedgerTransactionProjection.Asset projectedAsset =
        new LedgerTransactionProjection.Asset(policy, name, signedQuantity);
    LedgerTransactionProjection.Value projectedValue =
        new LedgerTransactionProjection.Value(1_500_000L, List.of(projectedAsset));
    LedgerIndexingProjection.Output projectedOutput =
        new LedgerIndexingProjection.Output(
            filled(29, 0x41), projectedValue, Optional.empty(), null, Optional.empty());

    IndexMutation.CreateOutput create =
        IndexMutation.createProjectedOutput(
            new OutputRef(filled(32, 0x51), 3),
            2,
            projectedOutput,
            Match.DatumRef.NONE,
            new IndexPoint(42, filled(32, 0x61)));
    IndexMutation.ApplyMint mint =
        IndexMutation.applyProjectedMint(projectedAsset, 42, filled(32, 0x71));

    AssetId expectedAsset = new AssetId(policy, name);
    assertEquals(new MultiAsset(Map.of(expectedAsset, signedQuantity)), create.match().assets());
    assertEquals(expectedAsset, mint.asset());
    assertEquals(signedQuantity, mint.quantity());

    policy[0] ^= (byte) 0xff;
    name[0] ^= (byte) 0xff;
    byte[] exposedPolicy = mint.asset().policyId();
    exposedPolicy[0] ^= (byte) 0xff;
    assertArrayEquals(filled(28, 0x31), mint.asset().policyId());
    assertArrayEquals(new byte[] {(byte) 0x80, 0x01, 0x02}, mint.asset().assetName());
  }

  @Test
  void kalxasAssetKeysAndMatchCborRetainTheExistingBytes() {
    byte[] policy = filled(28, 0x21);
    byte[] name = new byte[] {0x01, (byte) 0xfe};
    AssetId asset = new AssetId(policy, name);
    BigInteger quantity = BigInteger.ONE.shiftLeft(96).negate();
    Match match =
        Match.created(
            new OutputRef(filled(32, 0x11), 7),
            4,
            filled(29, 0x12),
            9_876_543L,
            new MultiAsset(Map.of(asset, quantity)),
            Match.DatumRef.NONE,
            null,
            new IndexPoint(123, filled(32, 0x13)));

    byte[] expectedKey = new byte[policy.length + name.length];
    System.arraycopy(policy, 0, expectedKey, 0, policy.length);
    System.arraycopy(name, 0, expectedKey, policy.length, name.length);

    assertArrayEquals(expectedKey, IndexCodecs.assetKey(asset));
    assertEquals(asset, IndexCodecs.assetIdFromKey(expectedKey));
    assertEquals(match, MatchCodec.decode(MatchCodec.encode(match)));
  }

  private static byte[] filled(int length, int value) {
    byte[] bytes = new byte[length];
    java.util.Arrays.fill(bytes, (byte) value);
    return bytes;
  }
}
