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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.LeiosKeyRegistrationRule;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.ValidationException;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * LF4, rc-2026w41 step 7b: the POOL proof-of-possession rule ({@code
 * BlsKeyInvalidProofOfPossession}, cardano-ledger {@code 505fa722}, {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Pool.hs:252-261}) with the real BLS
 * predicate, under the tag {@link LeiosPopDst} selects for {@link LeiosPrototype#W41}.
 *
 * <p>The key is the one upstream's {@code GoldenSpec} derives from 32 zero bytes ({@code
 * libs/cardano-ledger-binary/test/Test/Cardano/Ledger/Binary/GoldenSpec.hs:39-41}: {@code
 * genKeyDSIGN (mkSeedFromBytes (BS.replicate 32 0))}, then {@code createPossessionProofDSIGN sk}).
 * Its verification key is pinned against the bytes of {@code golden/LeiosSeatPV12.cbor} at {@code
 * 505fa722}, a second route that the key is that key. The proof is {@code blsCoreSign popDST
 * (rawEncodeFixedSized vk) sk} (cardano-base {@code c1e1ed8d}, {@code
 * cardano-crypto-class/src/Cardano/Crypto/DSIGN/BLS12381/Internal.hs:587-597}) with {@code popDST =
 * "BLS_POP_" <> curveSchemeName <> "_XMD:SHA-256_SSWU_RO_POP_"} ({@code :267-269}).
 */
final class Regression_lf4_w41_pool_pop_goldenspec_key {

  /**
   * The {@code seatVKey} of {@code golden/LeiosSeatPV12.cbor} at cardano-ledger {@code 505fa722}:
   * {@code deriveVerKeyDSIGN (genKeyDSIGN (mkSeedFromBytes (BS.replicate 32 0)))}.
   */
  private static final byte[] GOLDEN_VK =
      HexFormat.of()
          .parseHex(
              "af4c2167b8ac0c6f1857543df352634c835fabed918f075dcd94681d9967bbce70dffcc6662926f4"
                  + "e4df6610d898e7fa076f5a62c2f465fb45820bd129d28569d9b3be01069b8702a8f9fd293b5708"
                  + "31e7c68e1eba2caf11c63fd2b0edab0b7f");

  private static final byte[] POOL_ID = new byte[28];

  private static final LeiosKeyRegistrationRule.PossessionProofVerifier W41_VERIFIER =
      (vk, pop) ->
          BlsVote.verifyPossessionProof(vk, pop, LeiosPopDst.forPrototype(LeiosPrototype.W42));

  /** (+) The GoldenSpec key with its own w41 proof registers. */
  @Test
  void theGoldenSpecKeyWithItsProofRegisters() {
    BigInteger sk = BlsVote.secretKeyFromIetfKeygen(new byte[32]);
    assertArrayEquals(GOLDEN_VK, BlsVote.publicKey(sk), "the GoldenSpec key from 32 zero bytes");
    byte[] pop = BlsVote.possessionProof(sk, LeiosPopDst.forPrototype(LeiosPrototype.W42));

    assertDoesNotThrow(
        () ->
            LedgerValidator.requirePoolBlsKeyPossession(
                LeiosPrototype.W42, registration(), body(GOLDEN_VK, pop), W41_VERIFIER));
  }

  /** (−) The same key with a corrupted proof is refused. */
  @Test
  void aCorruptedProofIsRefused() {
    BigInteger sk = BlsVote.secretKeyFromIetfKeygen(new byte[32]);
    byte[] pop = BlsVote.possessionProof(sk, LeiosPopDst.forPrototype(LeiosPrototype.W42));
    // the proof of the SIGNING tag: a valid G1 point over the same key, under the wrong domain
    byte[] wrongTag = BlsVote.possessionProof(sk, BlsVote.PopDst.SIGNING_SUITE);
    // and one bit of the real proof flipped
    byte[] flipped = Arrays.copyOf(pop, pop.length);
    flipped[flipped.length - 1] ^= 0x01;

    for (byte[] corrupted : List.of(wrongTag, flipped)) {
      ValidationException refused =
          assertThrows(
              ValidationException.class,
              () ->
                  LedgerValidator.requirePoolBlsKeyPossession(
                      LeiosPrototype.W42,
                      registration(),
                      body(GOLDEN_VK, corrupted),
                      W41_VERIFIER));
      assertTrue(
          refused.getMessage().contains("BlsKeyInvalidProofOfPossession"), refused.getMessage());
    }
  }

  /**
   * (+) Before W41 the corrupted proof is not judged: the below-W42 POOL rule stores it unverified.
   */
  @Test
  void belowW42DoesNotJudgeTheProof() {
    byte[] garbage = new byte[48];
    assertDoesNotThrow(
        () ->
            LedgerValidator.requirePoolBlsKeyPossession(
                LeiosPrototype.NONE, registration(), body(GOLDEN_VK, garbage), W41_VERIFIER));
  }

  private static Transaction registration() {
    return new Transaction(
        new byte[32],
        List.of(),
        List.of(),
        0,
        0,
        0,
        new Certificates(
            0,
            0,
            true,
            0,
            0,
            List.of(
                new Cert.PoolRegister(
                    POOL_ID, new byte[32], null, 0, 0, 0.0, null, List.of(), List.of()))),
        Transaction.Collateral.NONE);
  }

  /** {@code {4: [pool_registration with bls_key = [vk, pop]]}}. */
  private static byte[] body(byte[] vk, byte[] pop) {
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xE1;
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(11)
        .writeUInt(3)
        .writeBytes(POOL_ID)
        .writeBytes(new byte[32])
        .writeArrayHeader(2)
        .writeBytes(vk)
        .writeBytes(pop)
        .writeUInt(0)
        .writeUInt(0)
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeUInt(1)
        .writeBytes(rewardAccount)
        .writeTag(258)
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeNull()
        .toByteArray();
  }
}
