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
package com.zw3rk.bean.consensus.leios;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.crypto.sodium.Bls12381;
import java.io.IOException;
import java.io.InputStream;
import org.junit.jupiter.api.Test;

/**
 * The Leios testnet signs committee votes with <b>real BLS12-381</b> (min-sig: signatures in G1).
 * The golden fixture {@code vote-sig-bls-g1.bin} is a <b>real 48-byte vote signature</b> captured
 * from {@code leios-node.play.dev.cardano.org} (see {@code LeiosVoteIT}). This durable, offline
 * test proves bean's blst-backed {@link Bls12381#g1Uncompress} accepts it as a valid G1 point —
 * i.e. the testnet votes are genuine BLS signatures, not the 64-byte Ed25519/DSIGN an older source
 * snapshot suggested. (Full vote verification additionally needs the committee key registry, which
 * the mocked prototype does not expose.)
 */
final class LeiosVoteBlsTest {

  private static byte[] voteSig() throws IOException {
    try (InputStream in =
        LeiosVoteBlsTest.class.getResourceAsStream("/leios/vote-sig-bls-g1.bin")) {
      return in.readAllBytes();
    }
  }

  @Test
  void testnetVoteSigIsAValidBls12381G1Point() throws IOException {
    byte[] sig = voteSig();
    assertEquals(48, sig.length, "a BLS12-381 G1 compressed point (min-sig signature) is 48 bytes");
    // g1Uncompress does the on-curve + prime-order-subgroup check; it throws for a non-G1 point.
    assertDoesNotThrow(
        () -> Bls12381.g1Uncompress(sig), "real testnet vote sig is a valid G1 point");
  }

  @Test
  void corruptedVoteSigIsRejected() throws IOException {
    byte[] sig = voteSig();
    sig[10] ^= 0x01; // flip a bit — no longer a valid compressed G1 point
    assertThrows(RuntimeException.class, () -> Bls12381.g1Uncompress(sig));
  }
}
