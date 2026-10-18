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
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * W42-DEV-5-R1 — a keyless Dijkstra {@code IndividualPoolStake} is the 9df9f98c form: 4 fields
 * ending in {@code 80} ({@code StrictMaybe} {@code SNothing} as an empty list). The d93c6546 pin
 * omitted that field ({@code 83}). The vendored golden's second example is this pool.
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

  @Test
  void dijkstraKeylessPoolIsByteExactToThe9df9f98cGolden() throws IOException {
    byte[] golden;
    try (InputStream in =
        Regression_ws101_pooldistr_d93c6546_form.class.getResourceAsStream(
            "/w42/9df9f98c-querySetSnapshotStakePoolDistr.cbor")) {
      assertNotNull(in, "vendored 9df9f98c golden");
      golden = in.readAllBytes();
    }
    byte[] example = Arrays.copyOfRange(golden, 4, 79);
    var ips = new StakingQueryCodec.IndividualPoolStake(GOLDEN_POOL_ID, 1, GOLDEN_VRF);
    byte[] out = StakingQueryCodec.encodePoolDistr(List.of(ips), 1, true);
    assertArrayEquals(example, out, "keyless Dijkstra pool is 4 fields ending in 80");
    assertArrayEquals(GOLDEN_POOL_ID, Arrays.copyOfRange(example, 4, 32));
    assertArrayEquals(GOLDEN_VRF, Arrays.copyOfRange(example, 41, 73));
  }
}
