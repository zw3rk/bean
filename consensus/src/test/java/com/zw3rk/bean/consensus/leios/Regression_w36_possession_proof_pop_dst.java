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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.crypto.BlsVote.PopDst;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import java.math.BigInteger;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The proof-of-possession domain-separation tag is a generation fact with NO wire signal, and it
 * decides which committee seats carry a key.
 *
 * <p>Pre-#695 cardano-base created and verified proofs of possession under the <em>signing</em>
 * ciphersuite tag; {@code prototype-2026w36} ships the fix, so a PoP is created and verified under
 * the dedicated {@code BLS_POP_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_} — cardano-base {@code
 * fbfb3f05d8092492f000264edca2d7a1a105741a}, {@code
 * cardano-crypto-class/src/Cardano/Crypto/DSIGN/BLS12381/Internal.hs:255-259} ({@code popDST}) and
 * {@code :577-586} ({@code createPossessionProofDSIGN} / {@code verifyPossessionProofDSIGN} now
 * hash under it). The <em>signing</em> tag is byte-identical across the change ({@code
 * signatureDST}, {@code :247-251}), so vote and certificate signatures are unaffected — only PoPs
 * break, and they break in BOTH directions with no overlap window.
 *
 * <p>Get it wrong and there is no error anywhere: our registrations carry proofs the network
 * rejects, and every other pool's valid proof looks invalid to us, so bean drops every seat to
 * keyless and disagrees with the network about which seats can vote — i.e. about which certificates
 * are valid.
 */
final class Regression_w36_possession_proof_pop_dst {

  private static byte[] pid(int n) {
    return new byte[] {(byte) (n >>> 24), (byte) (n >>> 16), (byte) (n >>> 8), (byte) n};
  }

  private static BigInteger sk(int seed) {
    byte[] ikm = new byte[32];
    ikm[31] = (byte) seed;
    ikm[0] = (byte) (seed * 31 + 5);
    return BlsVote.secretKeyFromIetfKeygen(ikm);
  }

  /** A pool whose registered proof of possession was made under {@code dst}. */
  private static LeiosBlsStake registeredUnder(int id, PopDst dst) {
    BigInteger secret = sk(id);
    return new LeiosBlsStake(
        pid(id),
        1,
        1,
        2,
        BlsVote.publicKey(secret),
        BlsVote.possessionProof(secret, dst));
  }

  // ---- the tag each generation uses ---------------------------------------------------------

  @Test
  void theGenerationPicksTheTag() {
    assertSame(PopDst.SIGNING_SUITE, LeiosPopDst.forPrototype(LeiosPrototype.NONE, null));
    assertSame(PopDst.POP_SUITE, LeiosPopDst.forPrototype(LeiosPrototype.W36, null));
  }

  @Test
  void anExplicitOperatorOverrideOutranksTheGeneration() {
    assertSame(PopDst.POP_SUITE, LeiosPopDst.forPrototype(LeiosPrototype.NONE, "pop"));
    assertSame(PopDst.SIGNING_SUITE, LeiosPopDst.forPrototype(LeiosPrototype.W36, "sig"));
    assertSame(
        PopDst.POP_SUITE,
        LeiosPopDst.forPrototype(LeiosPrototype.W36, "  "),
        "a blank override is no override");
  }

  @Test
  void theTwoTagsAreTheIetfStrings() {
    assertEquals(
        "BLS_SIG_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_",
        new String(PopDst.SIGNING_SUITE.tag(), java.nio.charset.StandardCharsets.US_ASCII));
    assertEquals(
        "BLS_POP_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_",
        new String(PopDst.POP_SUITE.tag(), java.nio.charset.StandardCharsets.US_ASCII));
  }

  // ---- what the committee does with a proof from the other generation ------------------------

  @Test
  void w36KeysAPopSuiteProofAndRefusesASigningSuiteOne() {
    LeiosSeatCommittee committee =
        LeiosSeatCommittee.selectTopByCount(
            List.of(registeredUnder(1, PopDst.POP_SUITE), registeredUnder(2, PopDst.SIGNING_SUITE)),
            2);
    assertEquals(2, committee.size(), "a bad proof leaves the seat in place, it does not remove it");
    assertTrue(committee.seats().get(0).keyed(), "the w36 proof keys its seat");
    assertFalse(
        committee.seats().get(1).keyed(),
        "a pre-#695 proof is not a w36 proof — the seat is seated and permanently mute");
  }

  @Test
  void w35KeysASigningSuiteProofAndRefusesAPopSuiteOne() {
    LeiosSeatCommittee committee =
        LeiosSeatCommittee.select(
            List.of(registeredUnder(3, PopDst.SIGNING_SUITE), registeredUnder(4, PopDst.POP_SUITE)),
            1,
            1);
    assertEquals(2, committee.size());
    assertTrue(committee.seats().get(0).keyed(), "the deployed net's proof still keys its seat");
    assertFalse(committee.seats().get(1).keyed());
  }
}
