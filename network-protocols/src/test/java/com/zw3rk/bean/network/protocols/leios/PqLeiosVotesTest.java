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
package com.zw3rk.bean.network.protocols.leios;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.pq.PqAlgId;
import com.zw3rk.bean.crypto.pq.PqConfig;
import com.zw3rk.bean.crypto.pq.PqSignatures;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * FN-DSA-512 Leios votes and vote-list certificates behind the PQ gate: shape checks
 * are context-free, verification is gated.
 */
final class PqLeiosVotesTest {

  private static byte[] seed32(byte fill) {
    byte[] seed = new byte[32];
    java.util.Arrays.fill(seed, fill);
    return seed;
  }

  private static PqConfig enabled() {
    return new PqConfig(true, seed32((byte) 9), PqAlgId.SUM6_KES_FN_DSA_512, false);
  }

  @Test
  void fnVoteVerifiesOverTheRbHash() {
    byte[] seed = seed32((byte) 0x21);
    byte[] pkObj = PqSignatures.publicKeyObject(PqAlgId.FN_DSA_512, seed);
    byte[] rbHash = seed32((byte) 0x22);
    byte[] sigObj = PqSignatures.signObject(PqAlgId.FN_DSA_512, seed, rbHash);
    assertTrue(PqLeiosVotes.verifyVote(pkObj, rbHash, sigObj, enabled()));
  }

  @Test
  void tamperedFnVoteFailsVerification() {
    byte[] seed = seed32((byte) 0x23);
    byte[] pkObj = PqSignatures.publicKeyObject(PqAlgId.FN_DSA_512, seed);
    byte[] rbHash = seed32((byte) 0x24);
    byte[] sigObj = PqSignatures.signObject(PqAlgId.FN_DSA_512, seed, rbHash);
    byte[] bad = sigObj.clone();
    bad[bad.length - 1] ^= 1;
    assertFalse(PqLeiosVotes.verifyVote(pkObj, rbHash, bad, enabled()));
    byte[] otherHash = seed32((byte) 0x25);
    assertFalse(PqLeiosVotes.verifyVote(pkObj, otherHash, sigObj, enabled()));
  }

  @Test
  void pqVoteIsNotEnabledWhilePqOff() {
    byte[] seed = seed32((byte) 0x26);
    byte[] pkObj = PqSignatures.publicKeyObject(PqAlgId.FN_DSA_512, seed);
    byte[] rbHash = seed32((byte) 0x27);
    byte[] sigObj = PqSignatures.signObject(PqAlgId.FN_DSA_512, seed, rbHash);
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> PqLeiosVotes.verifyVote(pkObj, rbHash, sigObj, PqConfig.disabled()));
    assertEquals(PqConfig.ERR_NOT_ENABLED.getMessage(), e.getMessage());
    assertThrows(
        IllegalArgumentException.class,
        () -> PqLeiosVotes.verifyVote(pkObj, rbHash, sigObj, null));
  }

  @Test
  void blsShapedVoteIsLegacyWhilePqOn() {
    byte[] blsSig = new byte[48];
    blsSig[0] = (byte) 0x80;
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                PqLeiosVotes.verifyVote(
                    seed32((byte) 0x28), seed32((byte) 0x29), blsSig, enabled()));
    assertEquals(PqConfig.ERR_LEGACY_REJECTED.getMessage(), e.getMessage());
  }

  @Test
  void nonFnSchemeVoteIsLegacyWhilePqOn() {
    byte[] seed = seed32((byte) 0x2a);
    byte[] pkObj = PqSignatures.publicKeyObject(PqAlgId.ML_DSA_44, seed);
    byte[] rbHash = seed32((byte) 0x2b);
    byte[] sigObj = PqSignatures.signObject(PqAlgId.ML_DSA_44, seed, rbHash);
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> PqLeiosVotes.verifyVote(pkObj, rbHash, sigObj, enabled()));
    assertEquals(PqConfig.ERR_LEGACY_REJECTED.getMessage(), e.getMessage());
  }

  @Test
  void signatureShapesAreContextFree() {
    assertDoesNotThrow(() -> PqLeiosVotes.validateSignatureShape("vote", new byte[48]));
    byte[] sigObj =
        PqSignatures.signObject(
            PqAlgId.FN_DSA_512, seed32((byte) 0x2c), seed32((byte) 0x2d));
    assertTrue(PqLeiosVotes.isPqVoteSignature(sigObj));
    assertDoesNotThrow(() -> PqLeiosVotes.validateSignatureShape("vote", sigObj));
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> PqLeiosVotes.validateSignatureShape("vote", new byte[47]));
    assertTrue(e.getMessage().contains("must be 48 bytes"), e.getMessage());
  }

  @Test
  void voteListCertificateRoundTripsThroughLeiosCertificate() {
    byte[] msg = seed32((byte) 0x2e);
    List<byte[]> sigs =
        List.of(
            PqSignatures.signObject(PqAlgId.FN_DSA_512, seed32((byte) 0x2f), msg),
            PqSignatures.signObject(PqAlgId.FN_DSA_512, seed32((byte) 0x30), msg));
    byte[] voteList = PqVoteListCert.encode(sigs);
    assertTrue(LeiosCertificate.isPqVoteListObject(voteList));

    LeiosCertificate cert =
        new LeiosCertificate(new byte[] {1, 2, 3, 4, 5, 6, 7, 8}, seed32((byte) 2), List.of(0, 1), List.of(), voteList);
    assertTrue(cert.isPqVoteList());
    LeiosCertificate decoded = LeiosCertificate.decode(cert.encode());
    assertArrayEquals(voteList, decoded.aggregatedVoteSig());
    assertEquals(List.of(0, 1), decoded.persistentVoters());

    List<byte[]> signerPks =
        List.of(
            PqSignatures.publicKeyObject(PqAlgId.FN_DSA_512, seed32((byte) 0x2f)),
            PqSignatures.publicKeyObject(PqAlgId.FN_DSA_512, seed32((byte) 0x30)));
    assertTrue(PqVoteListCert.verify(voteList, signerPks, msg, enabled()));
    assertFalse(PqVoteListCert.verify(voteList, signerPks, seed32((byte) 0x31), enabled()));
    assertThrows(
        IllegalArgumentException.class,
        () -> PqVoteListCert.verify(voteList, signerPks, msg, PqConfig.disabled()));
  }
}
