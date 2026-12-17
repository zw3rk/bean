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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.pq.PqAlgId;
import com.zw3rk.bean.crypto.pq.PqConfig;
import com.zw3rk.bean.crypto.pq.PqSignatures;
import com.zw3rk.bean.network.protocols.leios.LeiosCertificate;
import com.zw3rk.bean.network.protocols.leios.PqVoteListCert;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Leios vote-list certificate verification behind the PQ gate: FN-DSA-512 signatures
 * in signer order over {@code electionId ‖ ebHash}, with the classical
 * distinctness/membership/quorum checks unchanged.
 */
final class PqEbCertVerifierTest {

  private static final byte[] ELECTION_ID = new byte[8];
  private static final byte[] EB_HASH = new byte[32];

  static {
    ELECTION_ID[0] = 1;
    EB_HASH[0] = 2;
  }

  private static byte[] seed32(byte fill) {
    byte[] seed = new byte[32];
    java.util.Arrays.fill(seed, fill);
    return seed;
  }

  private static PqConfig enabled() {
    return new PqConfig(true, seed32((byte) 9), PqAlgId.SUM6_KES_FN_DSA_512, false);
  }

  private static byte[] signedMessage() {
    byte[] msg = new byte[ELECTION_ID.length + EB_HASH.length];
    System.arraycopy(ELECTION_ID, 0, msg, 0, ELECTION_ID.length);
    System.arraycopy(EB_HASH, 0, msg, ELECTION_ID.length, EB_HASH.length);
    return msg;
  }

  private record Bundle(
      LeiosCommittee committee, List<byte[]> fnPks, List<byte[]> seeds) {}

  private static Bundle bundle() {
    LeiosCommittee committee =
        LeiosCommittee.ofSeats(
            List.of(
                new LeiosCommittee.Member(seed32((byte) 0x11), 100, 0),
                new LeiosCommittee.Member(seed32((byte) 0x12), 100, 1),
                new LeiosCommittee.Member(seed32((byte) 0x13), 100, 2)),
            300,
            300);
    List<byte[]> seeds =
        List.of(seed32((byte) 0x21), seed32((byte) 0x22), seed32((byte) 0x23));
    List<byte[]> pks =
        seeds.stream().map(s -> PqSignatures.publicKeyObject(PqAlgId.FN_DSA_512, s)).toList();
    return new Bundle(committee, pks, seeds);
  }

  private static LeiosCertificate cert(List<Integer> signers, List<byte[]> sigs) {
    return new LeiosCertificate(
        ELECTION_ID, EB_HASH, signers, List.of(), PqVoteListCert.encode(sigs));
  }

  private static byte[] fnSign(byte[] seed, byte[] msg) {
    return PqSignatures.signObject(PqAlgId.FN_DSA_512, seed, msg);
  }

  @Test
  void quorumVoteListVerifies() {
    Bundle b = bundle();
    byte[] msg = signedMessage();
    LeiosCertificate cert =
        cert(
            List.of(0, 1, 2),
            List.of(
                fnSign(b.seeds().get(0), msg),
                fnSign(b.seeds().get(1), msg),
                fnSign(b.seeds().get(2), msg)));
    EbCertVerifier.Result r =
        EbCertVerifier.verifyPqVoteList(b.committee(), b.fnPks(), cert, ELECTION_ID, EB_HASH, 3, 4, enabled());
    assertTrue(r.valid(), r.reason());
  }

  @Test
  void belowQuorumFails() {
    Bundle b = bundle();
    byte[] msg = signedMessage();
    LeiosCertificate cert = cert(List.of(0), List.of(fnSign(b.seeds().get(0), msg)));
    EbCertVerifier.Result r =
        EbCertVerifier.verifyPqVoteList(b.committee(), b.fnPks(), cert, ELECTION_ID, EB_HASH, 3, 4, enabled());
    assertFalse(r.valid());
    assertTrue(r.reason().contains("below quorum"), r.reason());
  }

  @Test
  void duplicateSignerFails() {
    Bundle b = bundle();
    byte[] msg = signedMessage();
    LeiosCertificate cert =
        cert(
            List.of(0, 0, 1),
            List.of(
                fnSign(b.seeds().get(0), msg),
                fnSign(b.seeds().get(0), msg),
                fnSign(b.seeds().get(1), msg)));
    EbCertVerifier.Result r =
        EbCertVerifier.verifyPqVoteList(b.committee(), b.fnPks(), cert, ELECTION_ID, EB_HASH, 3, 4, enabled());
    assertFalse(r.valid());
    assertTrue(r.reason().contains("duplicate"), r.reason());
  }

  @Test
  void wrongSignerSignatureFails() {
    Bundle b = bundle();
    byte[] msg = signedMessage();
    // Seat 1's signature listed for seat 0.
    LeiosCertificate cert =
        cert(List.of(0, 1), List.of(fnSign(b.seeds().get(1), msg), fnSign(b.seeds().get(1), msg)));
    EbCertVerifier.Result r =
        EbCertVerifier.verifyPqVoteList(b.committee(), b.fnPks(), cert, ELECTION_ID, EB_HASH, 3, 4, enabled());
    assertFalse(r.valid());
  }

  @Test
  void voteListIsNotEnabledWhilePqOff() {
    Bundle b = bundle();
    byte[] msg = signedMessage();
    LeiosCertificate cert =
        cert(List.of(0, 1), List.of(fnSign(b.seeds().get(0), msg), fnSign(b.seeds().get(1), msg)));
    EbCertVerifier.Result r =
        EbCertVerifier.verifyPqVoteList(
            b.committee(), b.fnPks(), cert, ELECTION_ID, EB_HASH, 3, 4, PqConfig.disabled());
    assertFalse(r.valid());
    assertTrue(r.reason().contains("not enabled"), r.reason());
  }

  @Test
  void blsAggregateIsLegacyWhilePqOn() {
    Bundle b = bundle();
    byte[] blsSized = new byte[48];
    blsSized[0] = (byte) 0x80;
    LeiosCertificate cert =
        new LeiosCertificate(ELECTION_ID, EB_HASH, List.of(0, 1), List.of(), blsSized);
    EbCertVerifier.Result r =
        EbCertVerifier.verifyPqVoteList(b.committee(), b.fnPks(), cert, ELECTION_ID, EB_HASH, 3, 4, enabled());
    assertFalse(r.valid());
    assertTrue(r.reason().contains("classical cryptography is rejected"), r.reason());
  }

  @Test
  void electionMismatchFails() {
    Bundle b = bundle();
    byte[] msg = signedMessage();
    LeiosCertificate cert =
        cert(List.of(0, 1), List.of(fnSign(b.seeds().get(0), msg), fnSign(b.seeds().get(1), msg)));
    EbCertVerifier.Result r =
        EbCertVerifier.verifyPqVoteList(
            b.committee(), b.fnPks(), cert, new byte[8], EB_HASH, 3, 4, enabled());
    assertFalse(r.valid());
    assertTrue(r.reason().contains("election_id"), r.reason());
  }
}
