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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

import com.zw3rk.bean.network.protocols.era.Era;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * N2C37-1: {@code GetStakeDistribution} (tag 5) answers the <em>legacy</em> {@code PoolDistr} shape,
 * not the {@code GetStakeDistribution2} (tag 37) shape.
 *
 * <p>Grounding: fba3b0601 aliased tag 5 onto the tag-37 handler (the 3-field {@code
 * IndividualPoolStake} + trailing total), but cardano-cli 10.11.1.0 still rejects the reply with
 * {@code DeserialiseFailure 3 "expected map len or indef"}. A stock cardano-node 11.0.1 oracle
 * (devnet, {@code /tmp/ss-n2c.bin} vs the same cli) answers tag 5 with the consensus <em>copy</em>
 * {@code PoolDistr} codec — a bare map of pool-id to 2-field {@code [#6.30([num, den]), vrf32]},
 * no trailing total — because {@code GetStakeDistribution}'s result type is the copy ({@code
 * PoolDistr (ProtoCrypto proto)}, ouroboros-consensus {@code 0ce94ef21} {@code
 * Shelley/Ledger/Query.hs:164-165}), encoded by the copy's own {@code encodePoolDistr} ({@code
 * .../Types.hs:35-38}: {@code encodeMap} of {@code encodeIndividualPoolStake}, which writes only
 * the ratio and the VRF key). {@code GetStakeDistribution2}'s result type is the ledger {@code
 * SL.PoolDistr} ({@code :366-367}) with the 2-list + total codec. Same query number family,
 * different result types, different bytes — the alias was wrong.
 *
 * <p>The {@link #STOCK_MAP} golden is the stock node's verbatim inner result map (259 bytes:
 * {@code a3} + three 86-byte entries, keys in unsigned-lexicographic order, shared denominator
 * 3561603666173 = the devnet circulation, every fraction already reduced).
 */
final class Regression_n2c37_1_tag5_legacy_pool_distr_shape {

  private static byte[] hex(String s) {
    s = s.replace(" ", "");
    byte[] out = new byte[s.length() / 2];
    for (int i = 0; i < out.length; i++) {
      out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
    }
    return out;
  }

  private static final long CIRCULATION = 3561603666173L;

  private static final byte[] POOL1 =
      hex("03dbbc5d63d2bf29e14811e07eac6af4c29a2f6e773e047d7062ffda");
  private static final byte[] VRF1 =
      hex("7513fc1d06429183d97c09c928d02d0c0cea4067b8753ce52c9531473e8e3260");
  private static final byte[] POOL2 =
      hex("6232355b13d2d5d6e18950578fc42896caab2ddbc10abcb2937cd267");
  private static final byte[] VRF2 =
      hex("283fa86c2e714521b167f2d2fc3afa0c426962460af94ac4f76f57094c9fa233");
  private static final byte[] POOL3 =
      hex("c7271c452dd1d283c30dd07364fadf4cf3aee4a4b6dbf87750a5c968");
  private static final byte[] VRF3 =
      hex("e83d975dd9be44a8402a2321f333821901fbead6f95c86d7477648f1402dc335");

  /** The stock cardano-node 11.0.1 tag-5 inner result map, verbatim (259 bytes). */
  private static final byte[] STOCK_MAP =
      hex(
          "a3 581c 03dbbc5d63d2bf29e14811e07eac6af4c29a2f6e773e047d7062ffda"
              + " 82d81e821b000000031aba85561b0000033d401f10fd"
              + " 58207513fc1d06429183d97c09c928d02d0c0cea4067b8753ce52c9531473e8e3260"
              + " 581c 6232355b13d2d5d6e18950578fc42896caab2ddbc10abcb2937cd267"
              + " 82d81e821b00000022c1a7babe1b0000033d401f10fd"
              + " 5820283fa86c2e714521b167f2d2fc3afa0c426962460af94ac4f76f57094c9fa233"
              + " 581c c7271c452dd1d283c30dd07364fadf4cf3aee4a4b6dbf87750a5c968"
              + " 82d81e821b00000022dd3117a61b0000033d401f10fd"
              + " 5820e83d975dd9be44a8402a2321f333821901fbead6f95c86d7477648f1402dc335");

  private static StakingQueryCodec.IndividualPoolStake row(byte[] id, long stake, byte[] vrf) {
    return new StakingQueryCodec.IndividualPoolStake(id, stake, vrf, Optional.empty());
  }

  @Test
  void legacyEncoderMatchesStockGolden() {
    // Rows fed shuffled: the encoder sorts keys unsigned-lexicographically like Map's Ord.
    List<StakingQueryCodec.IndividualPoolStake> rows =
        List.of(row(POOL3, 149739870118L, VRF3), row(POOL1, 13333333334L, VRF1), row(POOL2,
            149277883070L, VRF2));
    assertArrayEquals(
        STOCK_MAP,
        StakingQueryCodec.encodeLegacyPoolDistr(rows, CIRCULATION),
        "legacy tag-5 map must be byte-identical to the stock node oracle");
  }

  @Test
  void legacyEncoderEmptyIsBareMap() {
    assertArrayEquals(
        hex("a0"),
        StakingQueryCodec.encodeLegacyPoolDistr(List.of(), CIRCULATION),
        "empty legacy PoolDistr is the bare empty map (no trailing total)");
  }

  @Test
  void legacyEncoderZeroStakeIsZeroPercentOne() {
    assertArrayEquals(
        hex("a1 581c 03dbbc5d63d2bf29e14811e07eac6af4c29a2f6e773e047d7062ffda"
            + " 82d81e820001"
            + " 58207513fc1d06429183d97c09c928d02d0c0cea4067b8753ce52c9531473e8e3260"),
        StakingQueryCodec.encodeLegacyPoolDistr(List.of(row(POOL1, 0L, VRF1)), CIRCULATION),
        "0 active stake normalises to 0 % 1 (the Haskell Rational normal form)");
  }

  private static LocalStateQueryDispatcher dispatcher(NodeQueryState state) {
    return new LocalStateQueryDispatcher(2L, state, () -> Era.CONWAY, null, null, null, null, null);
  }

  @Test
  void tag5EmptyIsLegacyBareMap() {
    assertArrayEquals(
        hex("81 a0"),
        dispatcher(NodeQueryState.GENESIS).answer(hex("82 00 82 00 82 06 81 05")),
        "tag 5 with no distribution answers [1, {}] (legacy bare-map form)");
  }

  @Test
  void tag5PopulatedIsLegacyShape() {
    NodeQueryState stub =
        new NodeQueryState() {
          @Override
          public byte[] stakeDistributionLegacyCbor() {
            return STOCK_MAP;
          }
        };
    byte[] expected = new byte[STOCK_MAP.length + 1];
    expected[0] = (byte) 0x81;
    System.arraycopy(STOCK_MAP, 0, expected, 1, STOCK_MAP.length);
    assertArrayEquals(
        expected,
        dispatcher(stub).answer(hex("82 00 82 00 82 06 81 05")),
        "tag 5 serves the legacy map under the success envelope");
  }

  @Test
  void tag37KeepsNewForm() {
    assertArrayEquals(
        hex("81 82 a0 01"),
        dispatcher(NodeQueryState.GENESIS).answer(hex("82 00 82 00 82 06 81 18 25")),
        "tag 37 still answers the ledger 2-list form with the NonZero-1 total");
  }
}
