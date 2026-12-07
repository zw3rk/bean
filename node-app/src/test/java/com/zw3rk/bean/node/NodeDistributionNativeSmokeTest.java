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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.sodium.SodiumVrf;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The distribution smoke must resolve every {@code crypto_vrf_ietfdraft03_*} symbol the node
 * binds: stock libsodium passes the Blake2b/generator checks but carries no VRF entry points, so
 * without this the smoke is green and the node crashes at the first VRF use.
 */
final class NodeDistributionNativeSmokeTest {

  private static byte[] seed() {
    byte[] digest =
        new com.zw3rk.bean.crypto.sodium.SodiumBlake2b()
            .hash("cardano-bean-node-distribution".getBytes(StandardCharsets.UTF_8), 256);
    assertEquals(SodiumVrf.SEED_SIZE, digest.length);
    return digest;
  }

  private static byte[] message() {
    return "cardano-bean-node-distribution".getBytes(StandardCharsets.UTF_8);
  }

  @Test
  void vrfSmokeRoundTripsA64ByteOutput() {
    byte[] output = NodeDistributionNativeSmokeMain.checkSodiumVrf(seed(), message());
    assertEquals(SodiumVrf.OUTPUT_SIZE, output.length);
    assertEquals(64, output.length);
  }

  @Test
  void vrfSmokeIsDeterministic() {
    assertArrayEquals(
        NodeDistributionNativeSmokeMain.checkSodiumVrf(seed(), message()),
        NodeDistributionNativeSmokeMain.checkSodiumVrf(seed(), message()),
        "the same seed and message must yield the same VRF output");
  }

  @Test
  void vrfSmokeBindsTheMessage() {
    byte[] output = NodeDistributionNativeSmokeMain.checkSodiumVrf(seed(), message());
    var keys = SodiumVrf.keypairFromSeed(seed());
    byte[] proof = SodiumVrf.prove(keys.secretKey(), message());
    Optional<byte[]> forged =
        SodiumVrf.verify(keys.verificationKey(), "cardano-bean-node-distributioN".getBytes(
            StandardCharsets.UTF_8), proof);
    assertTrue(forged.isEmpty(), "a proof over another message must not verify");
    assertEquals(64, output.length);
  }

  @Test
  void vrfSmokeRejectsABadSeedWidth() {
    assertThrows(
        IllegalStateException.class,
        () -> NodeDistributionNativeSmokeMain.checkSodiumVrf(new byte[16], message()));
  }
}
