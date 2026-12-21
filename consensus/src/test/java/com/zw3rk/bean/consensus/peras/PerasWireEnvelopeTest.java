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
package com.zw3rk.bean.consensus.peras;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.protocols.objectdiffusion.ObjectDiffusion;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * Golden wire vectors for the HardFork Combinator envelope (C-1): every PerasCert/PerasVote
 * object on N2N 16/17 is {@code [7, payload]} inside {@code MsgReplyObjects} (upstream {@code
 * OneEraPerasCert}/{@code OneEraPerasVote} via {@code encodeNS}/{@code decodeNS}), while ids
 * stay bare. Wrong era/arity and oversize single objects are refused pre-decode (M-7).
 */
final class PerasWireEnvelopeTest {

  private static PerasBoostedBlock boostedAt(long slot) {
    byte[] hash = new byte[32];
    Arrays.fill(hash, (byte) 0xBB);
    return PerasBoostedBlock.ofPoint(slot, hash);
  }

  private static PerasCert cert() {
    byte[] sig = new byte[48];
    Arrays.fill(sig, (byte) 0xA1);
    return new PerasCert(
        new PerasRoundNo(5),
        boostedAt(0),
        new PerasCertVoters(Map.of(0, PerasVoteEligibilityProof.persistent())),
        sig);
  }

  private static PerasVote vote() {
    byte[] sig = new byte[48];
    Arrays.fill(sig, (byte) 0xB2);
    return new PerasVote(
        new PerasRoundNo(5),
        boostedAt(0),
        3,
        PerasVoteEligibilityProof.persistent(),
        sig);
  }

  private static ObjectDiffusion<PerasRoundNo, PerasCert> decodeCerts(byte[] bytes) {
    return PerasCertDiffusion.codec().decode(new CborReader(MemorySegment.ofArray(bytes)));
  }

  private static ObjectDiffusion<PerasVoteId, PerasVote> decodeVotes(byte[] bytes) {
    return PerasVoteDiffusion.codec().decode(new CborReader(MemorySegment.ofArray(bytes)));
  }

  private static byte[] prefix(byte[] bytes, int n) {
    return Arrays.copyOf(bytes, n);
  }

  @Test
  void certObjectsCarryEra7EnvelopeGoldenBytes() {
    PerasCert cert = cert();
    byte[] encoded =
        PerasCertDiffusion.codec().encode(new ObjectDiffusion.ReplyObjects<>(List.of(cert)));
    // [4, *[[7, [5, boosted, voters, sig]]]] — 82 04 9F 82 07 84 ...
    assertArrayEquals(
        new byte[] {(byte) 0x82, 0x04, (byte) 0x9F, (byte) 0x82, 0x07, (byte) 0x84},
        prefix(encoded, 6));
    assertEquals(new ObjectDiffusion.ReplyObjects<>(List.of(cert)), decodeCerts(encoded));
  }

  @Test
  void voteObjectsCarryEra7EnvelopeGoldenBytes() {
    PerasVote vote = vote();
    byte[] encoded =
        PerasVoteDiffusion.codec().encode(new ObjectDiffusion.ReplyObjects<>(List.of(vote)));
    // [4, *[[7, [5, boosted, 3, proof, sig]]]] — 82 04 9F 82 07 85 ...
    assertArrayEquals(
        new byte[] {(byte) 0x82, 0x04, (byte) 0x9F, (byte) 0x82, 0x07, (byte) 0x85},
        prefix(encoded, 6));
    assertEquals(new ObjectDiffusion.ReplyObjects<>(List.of(vote)), decodeVotes(encoded));
  }

  @Test
  void idsStayBareWithoutEraTag() {
    byte[] roundIds =
        PerasCertDiffusion.codec()
            .encode(new ObjectDiffusion.ReplyObjectIds<>(List.of(new PerasRoundNo(5))));
    assertArrayEquals(
        new byte[] {(byte) 0x82, 0x02, (byte) 0x9F, 0x05, (byte) 0xFF}, roundIds);
    byte[] voteIds =
        PerasVoteDiffusion.codec()
            .encode(
                new ObjectDiffusion.ReplyObjectIds<>(
                    List.of(new PerasVoteId(new PerasRoundNo(5), 3))));
    assertArrayEquals(
        new byte[] {(byte) 0x82, 0x02, (byte) 0x9F, (byte) 0x82, 0x05, 0x03, (byte) 0xFF}, voteIds);
  }

  @Test
  void wrongEraIndexRejected() {
    byte[] encoded =
        PerasCertDiffusion.codec().encode(new ObjectDiffusion.ReplyObjects<>(List.of(cert())));
    encoded[4] = 0x06; // Conway instead of Dijkstra(7)
    CborException thrown = assertThrows(CborException.class, () -> decodeCerts(encoded));
    assertTrue(thrown.getMessage().contains("era"), thrown.getMessage());
  }

  @Test
  void bareObjectWithoutEnvelopeRejected() {
    // The pre-C-1 Bean format: [4, *[round, ...]] with no [7, ...] wrapper must not decode.
    byte[] bare = cert().encode();
    byte[] wrapped = new byte[3 + bare.length + 1];
    wrapped[0] = (byte) 0x82;
    wrapped[1] = 0x04;
    wrapped[2] = (byte) 0x9F;
    System.arraycopy(bare, 0, wrapped, 3, bare.length);
    wrapped[wrapped.length - 1] = (byte) 0xFF;
    assertThrows(CborException.class, () -> decodeCerts(wrapped));
  }

  @Test
  void oversizeSingleCertRejectedBeforeVotersDecode() {
    Map<Integer, PerasVoteEligibilityProof> voters = new TreeMap<>();
    byte[] vrf = new byte[48];
    Arrays.fill(vrf, (byte) 0x01);
    for (int seat = 0; seat < 500; seat++) {
      voters.put(seat, PerasVoteEligibilityProof.nonPersistent(vrf));
    }
    byte[] sig = new byte[48];
    PerasCert big =
        new PerasCert(
            new PerasRoundNo(5), boostedAt(0), new PerasCertVoters(voters), sig);
    byte[] encoded =
        PerasCertDiffusion.codec().encode(new ObjectDiffusion.ReplyObjects<>(List.of(big)));
    assertTrue(encoded.length > PerasCertDiffusion.SINGLE_OBJECT_CAP_BYTES, encoded.length + "");
    CborException thrown = assertThrows(CborException.class, () -> decodeCerts(encoded));
    assertTrue(thrown.getMessage().contains("single-object cap"), thrown.getMessage());
  }

  @Test
  void oversizeSingleVoteRejectedBeforeDecode() {
    // [4, *[[7, <2000-byte string>]]] — the raw slice exceeds the 1_000 B single-object cap.
    byte[] encoded = new byte[3 + 2 + 5 + 2000 + 1];
    encoded[0] = (byte) 0x82;
    encoded[1] = 0x04;
    encoded[2] = (byte) 0x9F;
    encoded[3] = (byte) 0x82;
    encoded[4] = 0x07;
    encoded[5] = 0x5A; // byte string, uint32 length
    encoded[6] = 0x00;
    encoded[7] = 0x00;
    encoded[8] = 0x07;
    encoded[9] = (byte) 0xD0; // 2000
    encoded[encoded.length - 1] = (byte) 0xFF;
    CborException thrown = assertThrows(CborException.class, () -> decodeVotes(encoded));
    assertTrue(thrown.getMessage().contains("single-object cap"), thrown.getMessage());
  }
}
