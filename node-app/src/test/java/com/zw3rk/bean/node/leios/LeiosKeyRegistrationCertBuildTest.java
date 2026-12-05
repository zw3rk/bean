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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.LeiosKeyRegistrationCert;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * The operator-side half of building a tag-19 Leios voting-key registration: the certificate the
 * pool puts on chain, with its proof of possession <b>verified before it can be emitted</b>.
 *
 * <p>This is where the ledger/crypto split is enforced. {@code LeiosKeyRegistrationCert} (in {@code
 * ledger-conway}) can only check field sizes — it has no BLS library, by design. node-app has one,
 * so node-app is where "is this actually a proof of possession" is asked. Under cardano-ledger#6048
 * that question stopped being cosmetic: a proof that does not verify no longer produces a keyless
 * seat, it makes the whole registration transaction invalid.
 *
 * <p><b>Red observable:</b> dropping the {@code verifyPossessionProof} call from {@code
 * verifiedRegistrationCert} lets {@link #aWellSizedNonProofIsRefused} emit a certificate whose
 * transaction the ledger would reject.
 */
final class LeiosKeyRegistrationCertBuildTest {

  private static byte[] poolId(int b) {
    byte[] a = new byte[28];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static LeiosOperatorBlsKey operatorKey() {
    return new LeiosOperatorBlsKey(
        BlsVote.secretKeyFromIetfKeygen(
            "operator-key-seed-material-32b!!".getBytes(StandardCharsets.US_ASCII)));
  }

  /** (+) The certificate carries this key's own verification key and a proof that verifies. */
  @Test
  void theCertificateCarriesTheKeysOwnMaterial() {
    LeiosOperatorBlsKey key = operatorKey();
    LeiosKeyRegistrationCert cert = key.registrationCert(poolId(0xAA));

    assertArrayEquals(poolId(0xAA), cert.poolId());
    assertArrayEquals(key.verificationKey(), cert.blsPubKey());
    assertArrayEquals(key.possessionProof(), cert.blsPop());
    assertTrue(
        BlsVote.verifyPossessionProof(cert.blsPubKey(), cert.blsPop(), BlsVote.PopDst.SIGNING_SUITE),
        "the emitted proof must verify — the ledger checks exactly this");
    assertArrayEquals(poolId(0xAA), cert.requiredWitness(), "the pool cold key is the witness");
  }

  /**
   * (-) A well-sized value that is not a proof of possession is refused. {@code mu1} — the first
   * half of the CIP-0164 proof — is exactly 48 bytes: the right length, the wrong scheme, and the
   * one case a size check cannot catch.
   */
  @Test
  void aWellSizedNonProofIsRefused() {
    LeiosOperatorBlsKey key = operatorKey();
    byte[] vkey = key.verificationKey();
    byte[] mu1 = Arrays.copyOfRange(BlsVote.makeLeiosPop(key.secretKey(), vkey), 0, 48);
    assertEquals(48, mu1.length, "the right length");

    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> LeiosOperatorBlsKey.verifiedRegistrationCert(poolId(0xAA), vkey, mu1));
    assertTrue(e.getMessage().contains("does not verify"), e.getMessage());
  }

  /** (-) Another key's proof is refused too — the binding is to this key, not to any key. */
  @Test
  void aForeignProofIsRefused() {
    byte[] vkey = operatorKey().verificationKey();
    byte[] foreign = BlsVote.possessionProof(BigInteger.valueOf(0x5eed_4321L), BlsVote.PopDst.SIGNING_SUITE);
    assertThrows(
        IllegalArgumentException.class,
        () -> LeiosOperatorBlsKey.verifiedRegistrationCert(poolId(0xAA), vkey, foreign));
  }

  /**
   * (+) The proof is built under the active domain-separation tag. Today that is the pre-#695 one;
   * the certificate the respin needs is the same shape with the other tag, which is a configuration
   * change and not a code change.
   */
  @Test
  void theProofUsesTheActiveDomainSeparationTag() {
    LeiosOperatorBlsKey key = operatorKey();
    assertArrayEquals(
        BlsVote.possessionProof(key.secretKey(), BlsVote.PopDst.SIGNING_SUITE),
        key.registrationCert(poolId(0xAA)).blsPop());
  }
}
