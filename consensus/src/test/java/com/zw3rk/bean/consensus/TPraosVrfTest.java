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
package com.zw3rk.bean.consensus;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import java.io.IOException;
import java.io.InputStream;
import java.util.HexFormat;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * From-genesis TPraos VRF verification (genesis-sync M8.2), grounded on the real Preview epoch-0
 * Alonzo chain. The chain's initial nonce η₀ is {@code Blake2b256(rawShelleyGenesisFileBytes)}; the
 * first epoch's blocks use it directly as the epoch nonce. Both the nonce-VRF and leader-VRF of the
 * real slot-0 and slot-20 Alonzo headers verify against it — proving bean reconstructs the genesis
 * randomness and validates historical TPraos leadership.
 */
final class TPraosVrfTest {

  /** The exact on-disk Preview shelley-genesis bytes — η₀'s preimage (formatting included). */
  private static byte[] shelleyGenesisBytes() throws IOException {
    try (InputStream in =
        TPraosVrfTest.class.getResourceAsStream("/genesis/preview-shelley-genesis.json")) {
      if (in == null) {
        throw new IllegalStateException("genesis fixture not found");
      }
      return in.readAllBytes();
    }
  }

  private static TPraosHeader header(String name) throws IOException {
    try (InputStream in = TPraosVrfTest.class.getResourceAsStream("/header/" + name)) {
      if (in == null) {
        throw new IllegalStateException("header fixture not found: " + name);
      }
      return TPraosHeader.decode(in.readAllBytes());
    }
  }

  @Test
  void initialNonceIsBlake2bOfTheRawShelleyGenesis() throws IOException {
    byte[] eta0 = TPraosVrf.initialNonce(shelleyGenesisBytes());
    assertEquals(32, eta0.length, "η₀ is a 32-byte Blake2b-256 hash");
    assertArrayEquals(Blake2b.hash256(shelleyGenesisBytes()), eta0);
    // Pinned: Preview's initial nonce (verified to make the epoch-0 VRFs check out).
    assertEquals(
        "363498d1024f84bb39d3fa9593ce391483cb40d479b87233f868d6e57c3a400d",
        HexFormat.of().formatHex(eta0),
        "Preview η₀ = Blake2b256(shelley-genesis.json)");
  }

  @Test
  void verifiesTheRealEpoch0AlonzoHeaderVrfsAgainstEta0() throws IOException {
    byte[] eta0 = TPraosVrf.initialNonce(shelleyGenesisBytes());

    // slot 0, blockNo 0 — the chain's first block; both VRFs verify against η₀.
    TPraosHeader genesis = header("preview-alonzo-header.cbor");
    assertEquals(0, genesis.slot());
    Optional<byte[]> leaderOut = TPraosVrf.verify(genesis, eta0);
    assertTrue(leaderOut.isPresent(), "nonce + leader VRF verify for the slot-0 Alonzo header");
    assertArrayEquals(
        genesis.leaderVrf().output(),
        leaderOut.get(),
        "verify returns the leader VRF output (drives the leadership threshold)");

    // slot 20, blockNo 1 — still epoch 0 (< 86400-slot epoch), so also uses η₀.
    TPraosHeader second = header("preview-alonzo-header-1.cbor");
    assertEquals(20, second.slot());
    assertTrue(
        TPraosVrf.verify(second, eta0).isPresent(), "epoch-0 slot-20 header also verifies vs η₀");
  }

  @Test
  void rejectsTheHeaderUnderAWrongEpochNonce() throws IOException {
    byte[] wrong = TPraosVrf.initialNonce(shelleyGenesisBytes());
    wrong[0] ^= 0x01; // perturb η₀ by one bit
    TPraosHeader genesis = header("preview-alonzo-header.cbor");
    assertFalse(
        TPraosVrf.verify(genesis, wrong).isPresent(),
        "a wrong epoch nonce yields a different seed → the VRF proof does not verify");
    assertFalse(
        TPraosVrf.verify(genesis, new byte[0]).isPresent(), "neutral nonce is also wrong here");
  }
}
