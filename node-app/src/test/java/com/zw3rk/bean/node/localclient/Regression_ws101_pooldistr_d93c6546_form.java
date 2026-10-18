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
 * with no registered BLS key must be the UNCONDITIONAL 3-field form, byte-exact to the deployed
 * ledger, not a 4-field form with a trailing empty array.
 *
 * <p>Primary source: cardano-ledger {@code d93c654699c8f10c883a625168f65dd387abc695 libs/
 * cardano-ledger-core/src/Cardano/Ledger/State/PoolDistr.hs:84-98} (verified directly, {@code git
 * show d93c6546:libs/cardano-ledger-core/src/Cardano/Ledger/State/PoolDistr.hs} in {@code
 * /Users/angerman/Projects/iohk/cardano-ledger}):
 *
 * <pre>
 *   -- BlsKey is only supported from version 12 (Dijkstra), but for backwards
 *   -- compatibility the fourth field is left optional.
 *   instance EncCBOR IndividualPoolStake where
 *     encCBOR (IndividualPoolStake stake stakeCoin vrf blsKey) =
 *       mconcat $
 *         [ encodeListLen $ case blsKey of
 *             SJust _ -> 4
 *             SNothing -> 3
 *         , encCBOR stake
 *         , encCBOR stakeCoin
 *         , encCBOR vrf
 *         ]
 *           &lt;&gt; [ encCBOR blsKey
 *              | SJust _ &lt;- [blsKey]
 *              ]
 * </pre>
 *
 * There is NO {@code ifEncodingVersionAtLeast}/era check at all — the shape depends only on the
 * Haskell value's own {@code blsKey} field. {@code SNothing} contributes no 4th item whatsoever
 * (not even an empty array); {@code SJust x} appends {@code encCBOR (SJust x)}, i.e. {@code
 * StrictMaybe}'s own {@code EncCBOR} ({@code encodeStrictMaybe}, confirmed at {@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Encoding/EncCBOR.hs:313-314} delegating to
 * {@code libs/cardano-ledger-binary/.../Encoder.hs:331-333}): {@code SJust x -> encodeListLen 1 <>
 * encCBOR x} — a 1-element array wrapping the raw key, unchanged from before WS101.
 *
 * <p>Independently confirmed against the consensus golden at the pin the Leios node actually runs,
 * {@code 7db3f7c02b291fc5434b56bc3ea0fbefc372ffab
 * ouroboros-consensus-cardano/golden/cardano/QueryVersion3/CardanoNodeToClientVersion19/
 * Result_Dijkstra_StakeDistribution2} (fetched read-only into {@code
 * $G/../ws99-upstream/ouroboros-consensus.git}, {@code d93c6546} unchanged on both sides of the
 * w38a→w39 bump — see {@code reports/WS100.md} P1): a keyless pool there is {@code 83 …} (3
 * elements). The SAME golden path at the earlier, now-stale, pin {@code
 * 27fa649ffedcb2a6427144692b00a84ccce68318} (regenerated before the ledger's {@code
 * cb39a293e3}/{@code ffd8e72184}/{@code 0e901a4d5a} PoolDistr change landed) is {@code 84 … 80 …} —
 * the WRONG form bean currently emits for {@code dijkstra=true} with no key.
 *
 * <p>Bean ({@code StakingQueryCodec.encodePoolDistr}, pre-WS101) wrote 4 fields with a trailing
 * {@code 0x80} (treating {@code SNothing} as {@code encodeStrictMaybe}'s empty-array form, i.e.
 * always emitting the 4th field once {@code dijkstra=true}) — matching the stale {@code 27fa649f}
 * golden, not the deployed {@code d93c6546} ledger that both w38a and w39 actually run.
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
   * The {@code PoolDistr} CBOR from the w39 golden file, verbatim, minus the golden-harness's own
   * outer {@code 81} ({@code [result]}) wrapper: {@code 82 a1 <poolid> 83 <ratio> <stakeCoin> <vrf>
   * <pdTotalActiveStake>}.
   */
  private static final String GOLDEN_POOLDISTR_HEX =
      "82"
          + "a1"
          + "581c"
          + "e0a714319812c3f773ba04ec5d6b3ffcd5aad85006805b047b082541"
          + "83"
          + "d81e820101" // #6.30([1,1])
          + "01" // individualTotalPoolStake = 1
          + "5820"
          + "c5e21ab1c9f6022d81c3b25e3436cb7f1df77f9652ae3e1310c28e621dd87b4c"
          + "01"; // pdTotalActiveStake = 1

  @Test
  void dijkstraKeylessPoolIsByteExactToTheD93c6546Golden() {
    var ips = new StakingQueryCodec.IndividualPoolStake(GOLDEN_POOL_ID, 1, GOLDEN_VRF);
    byte[] out = StakingQueryCodec.encodePoolDistr(List.of(ips), 1, true);
    assertArrayEquals(
        hex(GOLDEN_POOLDISTR_HEX),
        out,
        "a keyless Dijkstra pool must be the 3-field d93c6546 form (consensus golden"
            + " 7db3f7c0 Result_Dijkstra_StakeDistribution2), not a 4-field form with a"
            + " trailing 0x80 (the stale 27fa649f golden bean currently matches)");
  }
}
