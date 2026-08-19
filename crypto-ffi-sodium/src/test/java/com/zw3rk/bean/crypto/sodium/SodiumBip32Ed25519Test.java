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
package com.zw3rk.bean.crypto.sodium;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Ed25519;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * The libsodium-backed BIP32-Ed25519 group ops. {@link SodiumBip32Ed25519#pointFromScalar} must
 * equal {@code A = [kL]·B} for a known cardano-addresses vector, and {@link
 * SodiumBip32Ed25519#signExtended} must produce a signature that verifies under that A (proving the
 * extended-key nonce/challenge construction matches standard Ed25519 verification).
 *
 * <p>Vector: cardano-addresses golden addr_xsk/addr_xvk at m/1852'/1815'/0'/0/0 for the "art forum
 * devote …" phrase (Apache-2.0) — see lode/research/crypto/bip32-ed25519-hd-derivation.md.
 */
final class SodiumBip32Ed25519Test {

  private static final HexFormat HEX = HexFormat.of();

  private static final byte[] KL =
      HEX.parseHex("48918f96db7ed99549d9380cccc755769792b02d6ddc17510774e5fe077bd95c");
  private static final byte[] KR =
      HEX.parseHex("60b5bdd4ba8f9bd0dbbfa03686e0a5876720392c17b905bcd150a359e6dc652c");
  private static final byte[] EXPECTED_PUBKEY =
      HEX.parseHex("489ef28ea97f719ee7768645fc74b811c271e5d7ef06c2310854db30158e945d");

  @Test
  void pointFromScalarMatchesTheGoldenPublicKey() {
    assertArrayEquals(EXPECTED_PUBKEY, SodiumBip32Ed25519.pointFromScalar(KL));
  }

  @Test
  void extendedSignatureVerifiesUnderTheDerivedPublicKey() {
    byte[] pub = SodiumBip32Ed25519.pointFromScalar(KL);
    byte[] msg = "extended ed25519 message".getBytes();
    byte[] sig = SodiumBip32Ed25519.signExtended(KL, KR, msg);
    assertTrue(Ed25519.verify(pub, msg, sig), "extended signature must verify under A = [kL]·B");
    // Deterministic (nonce is r = H(kR ‖ m)).
    assertArrayEquals(sig, SodiumBip32Ed25519.signExtended(KL, KR, msg));
    byte[] other = "different message".getBytes();
    assertFalse(Ed25519.verify(pub, other, sig), "signature must not verify a different message");
  }

  @Test
  void zeroizingSecretBuffersLeavesResultsAndCallerInputUntouched() {
    // LOWLVL-10 characterization, matching SodiumVrfTest's: pointFromScalar/signExtended now wipe
    // the native private scalar, the kL/nonce staging buffers and the signing nonce before the
    // confined arena frees them. Results must stay byte-identical, and — the assertion that can
    // actually go red — the caller's kL/kR arrays must come back untouched: the extended key is
    // long-lived and reused, so a wipe reaching into it would silently break every later signature.
    byte[] kl = KL.clone();
    byte[] kr = KR.clone();
    byte[] msg = "extended ed25519 message".getBytes();
    byte[] sig = SodiumBip32Ed25519.signExtended(kl, kr, msg);
    for (int i = 0; i < 64; i++) {
      assertArrayEquals(EXPECTED_PUBKEY, SodiumBip32Ed25519.pointFromScalar(kl), "pk at " + i);
      assertArrayEquals(sig, SodiumBip32Ed25519.signExtended(kl, kr, msg), "sig at " + i);
      assertArrayEquals(KL, kl, "caller kL must not be wiped, iteration " + i);
      assertArrayEquals(KR, kr, "caller kR must not be wiped, iteration " + i);
    }
    assertTrue(Ed25519.verify(EXPECTED_PUBKEY, msg, sig), "the signature still verifies");
  }

  @Test
  void emptyMessageIsSignable() {
    byte[] pub = SodiumBip32Ed25519.pointFromScalar(KL);
    byte[] sig = SodiumBip32Ed25519.signExtended(KL, KR, new byte[0]);
    assertTrue(Ed25519.verify(pub, new byte[0], sig));
  }

  @Test
  void rejectsMalformedScalarLengths() {
    assertThrows(
        IllegalArgumentException.class, () -> SodiumBip32Ed25519.pointFromScalar(new byte[31]));
    assertThrows(
        IllegalArgumentException.class,
        () -> SodiumBip32Ed25519.signExtended(new byte[31], KR, new byte[0]));
    assertThrows(
        IllegalArgumentException.class,
        () -> SodiumBip32Ed25519.signExtended(KL, new byte[33], new byte[0]));
  }
}
