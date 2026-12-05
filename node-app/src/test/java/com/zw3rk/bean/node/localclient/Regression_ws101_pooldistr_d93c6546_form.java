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

import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * WS101 — {@code GetStakeDistribution2} (tag 37) {@code IndividualPoolStake} for a Dijkstra pool
 * with no registered BLS key must be the 4-field form with an empty trailing array ({@code 84 …
 * 80}), byte-exact to the pinned ledger — superseding WS101's own original 3-field oracle.
 *
 * <p>Primary source: cardano-ledger {@code a8202cd7f3} {@code libs/cardano-ledger-core/src/
 * Cardano/Ledger/State/PoolDistr.hs:89-96} (verified directly, {@code git show
 * a8202cd7f3:…/PoolDistr.hs} in {@code /Users/angerman/Projects/iohk/cardano-ledger}):
 *
 * <pre>
 *   -- BlsKey is only supported from version 12 (Dijkstra), so the record grows a
 *   -- fourth field exactly at the era boundary that introduces it.
 *   instance EncCBOR IndividualPoolStake where
 *     encCBOR (IndividualPoolStake stake stakeCoin vrf blsKey) =
 *       mconcat
 *         [ ifEncodingVersionAtLeast (natVersion @12) (encodeListLen 4) (encodeListLen 3)
 *         , encCBOR stake
 *         , encCBOR stakeCoin
 *         , encCBOR vrf
 *         , ifEncodingVersionAtLeast (natVersion @12) (encCBOR blsKey) mempty ]
 * </pre>
 *
 * The shape is version-gated, not presence-gated: at version ≥ 12 EVERY row is 4 fields, with
 * {@code SNothing} as {@code encodeListLen 0} ({@code 80}); {@code SJust x} appends {@code encCBOR
 * (SJust x)}, i.e. {@code StrictMaybe}'s own {@code EncCBOR} ({@code encodeStrictMaybe}, {@code
 * libs/cardano-ledger-binary/.../Encoder.hs:331-333}): {@code SJust x -> encodeListLen 1 <>
 * encCBOR x} — a 1-element array wrapping the raw key. What the Dijkstra client decodes ({@code
 * LC.fromEraCBOR @DijkstraEra}, decoder version 12) is this 4-field form; a 3-field row would
 * fail its decode.
 *
 * <p>History: WS101 asserted d93c6546's presence-only rule (keyless pools 3 fields at every
 * version — the consensus golden {@code Result_Dijkstra_StakeDistribution2}, generated against
 * that older ledger). The pinned {@code a8202cd7f3} ledger changed the gate, so the golden is
 * stale for Dijkstra and this test now pins the version-12 {@code 84 … 80} form instead.
 */
final class Regression_ws101_pooldistr_d93c6546_form {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] hex(String s) {
    return HEX.parseHex(s.replace(" ", ""));
  }

  /**
   * The exact pool id, VRF key hash and arithmetic from the real on-chain example in the consensus
   * golden {@code Result_Dijkstra_StakeDistribution2} at {@code 7db3f7c0} / {@code 27fa649f} (both
   * identical apart from the PoolDistr shape): one keyless pool, {@code activeStake == circulation
   * == 1} (so the ratio reduces to {@code 1/1}), {@code pdTotalActiveStake == 1}.
   */
  private static final byte[] GOLDEN_POOL_ID =
      hex("e0a714319812c3f773ba04ec5d6b3ffcd5aad85006805b047b082541");

  private static final byte[] GOLDEN_VRF =
      hex("c5e21ab1c9f6022d81c3b25e3436cb7f1df77f9652ae3e1310c28e621dd87b4c");

  /**
   * The {@code PoolDistr} CBOR for the golden pool (same pool id, VRF, and 1/1 arithmetic as the
   * consensus {@code Result_Dijkstra_StakeDistribution2} golden), re-encoded per the pinned
   * ledger's version-12 gate: {@code 82 a1 <poolid> 84 <ratio> <stakeCoin> <vrf> 80
   * <pdTotalActiveStake>}.
   */
  private static final String GOLDEN_POOLDISTR_HEX =
      "82"
          + "a1"
          + "581c"
          + "e0a714319812c3f773ba04ec5d6b3ffcd5aad85006805b047b082541"
          + "84"
          + "d81e820101" // #6.30([1,1])
          + "01" // individualTotalPoolStake = 1
          + "5820"
          + "c5e21ab1c9f6022d81c3b25e3436cb7f1df77f9652ae3e1310c28e621dd87b4c"
          + "80" // SNothing BLS key at version 12
          + "01"; // pdTotalActiveStake = 1

  @Test
  void dijkstraKeylessPoolIsFourFieldsWithEmptyBls() {
    var ips = new StakingQueryCodec.IndividualPoolStake(GOLDEN_POOL_ID, 1, GOLDEN_VRF);
    byte[] out = StakingQueryCodec.encodePoolDistr(List.of(ips), 1, true);
    assertArrayEquals(
        hex(GOLDEN_POOLDISTR_HEX),
        out,
        "a keyless Dijkstra pool must be the version-12 4-field form with SNothing as 80"
            + " (cardano-ledger a8202cd7f3 PoolDistr.hs:89-96), which is what the Dijkstra"
            + " client decodes");
  }
}
