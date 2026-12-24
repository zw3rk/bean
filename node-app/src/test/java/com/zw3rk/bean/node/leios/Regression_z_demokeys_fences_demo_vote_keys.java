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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Regression test for {@code Z-DEMOKEYS}: {@link LeiosVoteCaster#fromPoolId} and {@link
 * LeiosVoteVerifier#of} must refuse demo-vote key derivation when no Leios generation is armed
 * ({@code !LeiosPrototype.active().atLeast(W42)} — the fence cardano-node 12.0.0 keeps: PV12/
 * Dijkstra is released, but demo-key derivation is Leios-prototype machinery, gated by the armed
 * generation, not by the era) or when a non-28-byte {@code poolId} is given.
 */
final class Regression_z_demokeys_fences_demo_vote_keys {

  @AfterEach
  void disarm() {
    LeiosPrototype.resetForTesting();
  }

  private static byte[] validPoolId() {
    byte[] id = new byte[28];
    Arrays.fill(id, (byte) 0x11);
    return id;
  }

  @Test
  void refusesDemoKeyDerivationWhenLeiosPrototypeIsDisabled() {
    LeiosPrototype.resetForTesting(); // no generation armed: the fence is closed
    byte[] poolId = validPoolId();

    assertThrows(
        IllegalStateException.class,
        () -> LeiosVoteCaster.fromPoolId(poolId, 0),
        "fromPoolId must be refused when no Leios generation is armed");
    assertThrows(
        IllegalStateException.class,
        () -> LeiosVoteVerifier.of(List.of(poolId)),
        "LeiosVoteVerifier.of(nonEmpty) must be refused when no Leios generation is armed");

    // An empty verifier derives no keys and remains a safe no-op.
    assertTrue(LeiosVoteVerifier.of(List.of()).isEmpty());
  }

  @Test
  void refusesNon28BytePoolIdsAndNullInputs() {
    LeiosPrototype.arm(LeiosPrototype.W42);
    assertThrows(IllegalArgumentException.class, () -> LeiosVoteCaster.fromPoolId(null, 0));
    assertThrows(
        IllegalArgumentException.class,
        () -> LeiosVoteCaster.fromPoolId(new byte[] {1, 2, 3, 4}, 0));
    assertThrows(NullPointerException.class, () -> new LeiosVoteCaster(null, 0));
    assertThrows(NullPointerException.class, () -> LeiosVoteVerifier.of(null));
    assertThrows(
        IllegalArgumentException.class,
        () -> LeiosVoteVerifier.of(List.of(new byte[] {1, 2, 3, 4})));

    LeiosVoteCaster caster = LeiosVoteCaster.fromPoolId(validPoolId(), 3);
    assertEquals(3, caster.voterId());
  }

  @Test
  void refusesPublicNetworkMagicsAndAcceptsLeiosDemoMagic() {
    LeiosPrototype.arm(LeiosPrototype.W42);
    byte[] poolId = validPoolId();
    for (long publicMagic : new long[] {764824073L, 1L, 2L}) {
      assertTrue(LeiosVoteCaster.isPublicNetworkMagic(publicMagic));
      assertThrows(
          IllegalArgumentException.class,
          () -> LeiosVoteCaster.fromPoolId(poolId, 0, publicMagic),
          "public magic " + publicMagic + " must be refused by LeiosVoteCaster");
      assertThrows(
          IllegalArgumentException.class,
          () -> LeiosVoteVerifier.of(List.of(poolId), publicMagic),
          "public magic " + publicMagic + " must be refused by LeiosVoteVerifier");
    }

    assertEquals(5, LeiosVoteCaster.fromPoolId(poolId, 5, 164L).voterId());
    assertEquals(1, LeiosVoteVerifier.of(List.of(poolId), 164L).candidateCount());
  }
}
