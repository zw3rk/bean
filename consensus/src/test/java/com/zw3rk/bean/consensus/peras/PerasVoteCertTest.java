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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * Wave P0 vote/certificate golden shapes, laid out field-by-field from upstream {@code
 * Peras/Vote/V1.hs} (5-element array, eligibility proof {@code [0]} / {@code [1, bstr48]}) and
 * {@code Peras/Cert/V1.hs} (4-element array; voters {@code [bitmap, [vrfSig48...]]} with the last
 * {@code len(vrfSigs)} set bits non-persistent). The expected hex is composed independently of the
 * encoders under test.
 */
final class PerasVoteCertTest {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] filled(int byteValue) {
    byte[] b = new byte[48];
    Arrays.fill(b, (byte) byteValue);
    return b;
  }

  private static byte[] hash32(int byteValue) {
    byte[] b = new byte[32];
    Arrays.fill(b, (byte) byteValue);
    return b;
  }

  // [7, [], 3, [0], bstr48(0xAA)] — Origin is [] (encodeMaybe), not null
  private static final String VOTE_ORIGIN_PERSISTENT_HEX =
      "8507800381005830" + "aa".repeat(48);
  // [9, [[100, bstr32(0xBB)]], 5, [1, bstr48(0xDD)], bstr48(0xCC)] — NotOrigin(point) = [[slot, hash]]
  private static final String VOTE_POINT_NONPERSISTENT_HEX =
      "8509818218645820"
          + "bb".repeat(32)
          + "0582015830"
          + "dd".repeat(48)
          + "5830"
          + "cc".repeat(48);
  // [7, [[100, bstr32(0xBB)]], [[5, bstr(0x25)], 0x9F bstr48(0xCC) bstr48(0xDD) 0xFF], bstr48(0xEE)]
  // nonPersistentSigs is an indefinite-length array (Cardano.Binary ToCBOR [a]).
  private static final String CERT_HEX =
      "8407818218645820"
          + "bb".repeat(32)
          + "82820541259f5830"
          + "cc".repeat(48)
          + "5830"
          + "dd".repeat(48)
          + "ff5830"
          + "ee".repeat(48);

  private static PerasVote voteOriginPersistent() {
    return new PerasVote(
        new PerasRoundNo(7),
        PerasBoostedBlock.origin(),
        3,
        PerasVoteEligibilityProof.persistent(),
        filled(0xAA));
  }

  private static PerasCert certFixture() {
    TreeMap<Integer, PerasVoteEligibilityProof> voters = new TreeMap<>();
    voters.put(0, PerasVoteEligibilityProof.persistent());
    voters.put(2, PerasVoteEligibilityProof.nonPersistent(filled(0xCC)));
    voters.put(5, PerasVoteEligibilityProof.nonPersistent(filled(0xDD)));
    return new PerasCert(
        new PerasRoundNo(7),
        PerasBoostedBlock.ofPoint(100, hash32(0xBB)),
        new PerasCertVoters(voters),
        filled(0xEE));
  }

  @Test
  void voteOriginPersistentMatchesUpstreamGoldenShape() {
    PerasVote vote = voteOriginPersistent();
    assertEquals(VOTE_ORIGIN_PERSISTENT_HEX, HEX.formatHex(vote.encode()));
    assertEquals(vote, PerasVote.decode(HEX.parseHex(VOTE_ORIGIN_PERSISTENT_HEX)));
  }

  @Test
  void votePointNonPersistentMatchesUpstreamGoldenShape() {
    PerasVote vote =
        new PerasVote(
            new PerasRoundNo(9),
            PerasBoostedBlock.ofPoint(100, hash32(0xBB)),
            5,
            PerasVoteEligibilityProof.nonPersistent(filled(0xDD)),
            filled(0xCC));
    assertEquals(VOTE_POINT_NONPERSISTENT_HEX, HEX.formatHex(vote.encode()));
    assertEquals(vote, PerasVote.decode(HEX.parseHex(VOTE_POINT_NONPERSISTENT_HEX)));
  }

  @Test
  void certMatchesUpstreamGoldenShapeAndLastSetBitsAreNonPersistent() {
    PerasCert cert = certFixture();
    assertEquals(CERT_HEX, HEX.formatHex(cert.encode()));
    PerasCert decoded = PerasCert.decode(HEX.parseHex(CERT_HEX));
    assertEquals(cert, decoded);
    // Seats 0 (persistent), 2 and 5 (non-persistent, sigs in ascending order) survive the
    // compact bitmap round-trip exactly.
    assertEquals(List.of(0, 2, 5), decoded.voters().seatIndices());
    assertTrue(decoded.voters().voters().get(0) instanceof PerasVoteEligibilityProof.Persistent);
    assertArrayEquals(
        filled(0xCC),
        ((PerasVoteEligibilityProof.NonPersistent) decoded.voters().voters().get(2)).vrfOutput());
    assertArrayEquals(
        filled(0xDD),
        ((PerasVoteEligibilityProof.NonPersistent) decoded.voters().voters().get(5)).vrfOutput());
    assertEquals(2, decoded.voters().nonPersistentSigs().size());
  }

  @Test
  void voteWithWrongArityIsRejected() {
    byte[] four =
        new CborWriter()
            .writeArrayHeader(4)
            .writeUInt(7)
            .writeArrayHeader(0)
            .writeUInt(3)
            .writeBytes(filled(0xAA))
            .toByteArray();
    assertThrows(RuntimeException.class, () -> PerasVote.decode(four));
    byte[] sixPrefix =
        new CborWriter()
            .writeArrayHeader(6)
            .writeUInt(7)
            .writeArrayHeader(0)
            .writeUInt(3)
            .writeArrayHeader(1)
            .writeUInt(0)
            .writeBytes(filled(0xAA))
            .writeUInt(0)
            .toByteArray();
    assertThrows(RuntimeException.class, () -> PerasVote.decode(sixPrefix));
  }

  @Test
  void voteWithWrongBlsLengthsIsRejected() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new PerasVote(
                new PerasRoundNo(7),
                PerasBoostedBlock.origin(),
                3,
                PerasVoteEligibilityProof.persistent(),
                new byte[47]));
    assertThrows(
        IllegalArgumentException.class, () -> PerasVoteEligibilityProof.nonPersistent(new byte[64]));
    // A 47-byte vote signature on the wire is refused at decode, not trimmed.
    byte[] shortSig =
        new CborWriter()
            .writeArrayHeader(5)
            .writeUInt(7)
            .writeArrayHeader(0)
            .writeUInt(3)
            .writeArrayHeader(1)
            .writeUInt(0)
            .writeBytes(new byte[47])
            .toByteArray();
    assertThrows(RuntimeException.class, () -> PerasVote.decode(shortSig));
  }

  @Test
  void voteWithBadEligibilityProofShapeAndOutOfRangeSeatIsRejected() {
    // [2, 0]: length 2 demands tag 1 — upstream refuses the pair.
    byte[] badProof =
        new CborWriter()
            .writeArrayHeader(5)
            .writeUInt(7)
            .writeArrayHeader(0)
            .writeUInt(3)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(filled(0xDD))
            .writeBytes(filled(0xAA))
            .toByteArray();
    assertThrows(RuntimeException.class, () -> PerasVote.decode(badProof));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new PerasVote(
                new PerasRoundNo(7),
                PerasBoostedBlock.origin(),
                65_536,
                PerasVoteEligibilityProof.persistent(),
                filled(0xAA)));
  }

  @Test
  void certWithMoreVrfSigsThanVotersIsRejected() {
    // Bitmap {1} (one voter) but two non-persistent sigs.
    byte[] tooMany = HEX.parseHex(CERT_HEX);
    // Rebuild by hand: [7, [], [[1, bstr(0x02)], 0x9F cc dd 0xFF], bstr48(ee)]
    byte[] rebuilt =
        new CborWriter()
            .writeArrayHeader(4)
            .writeUInt(7)
            .writeArrayHeader(0)
            .writeArrayHeader(2)
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeBytes(new byte[] {0x02})
            .beginIndefiniteArray()
            .writeBytes(filled(0xCC))
            .writeBytes(filled(0xDD))
            .writeBreak()
            .writeBytes(filled(0xEE))
            .toByteArray();
    assertThrows(RuntimeException.class, () -> PerasCert.decode(rebuilt));
    assertTrue(tooMany.length > 0);
  }

  @Test
  void certWithEmptyVotersBitmapOrWrongAggregateLengthIsRejected() {
    byte[] emptyBitmap =
        new CborWriter()
            .writeArrayHeader(4)
            .writeUInt(7)
            .writeArrayHeader(0)
            .writeArrayHeader(2)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(new byte[] {0})
            .beginIndefiniteArray()
            .writeBreak()
            .writeBytes(filled(0xEE))
            .toByteArray();
    assertThrows(RuntimeException.class, () -> PerasCert.decode(emptyBitmap));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new PerasCert(
                new PerasRoundNo(7),
                PerasBoostedBlock.origin(),
                certFixture().voters(),
                new byte[49]));
  }

  @Test
  void certVotersRefusePersistentAfterNonPersistent() {
    Map<Integer, PerasVoteEligibilityProof> voters = new TreeMap<>();
    voters.put(1, PerasVoteEligibilityProof.nonPersistent(filled(0xCC)));
    voters.put(3, PerasVoteEligibilityProof.persistent());
    assertThrows(IllegalArgumentException.class, () -> new PerasCertVoters(voters));
    assertThrows(IllegalArgumentException.class, () -> new PerasCertVoters(Map.of()));
  }

  @Test
  void dijkstraBlockDecodedPerasCertUnwrapsTheLedgerByteStringSlot() {
    PerasCert cert = certFixture();
    byte[] slotBytes = new CborWriter().writeBytes(cert.encode()).toByteArray();
    com.zw3rk.bean.consensus.leios.DijkstraBlock block =
        new com.zw3rk.bean.consensus.leios.DijkstraBlock(
            null, java.util.List.of(), java.util.Optional.empty(), java.util.Optional.of(slotBytes),
            true);
    assertEquals(cert, block.decodedPerasCert().orElseThrow());
    com.zw3rk.bean.consensus.leios.DijkstraBlock bare =
        new com.zw3rk.bean.consensus.leios.DijkstraBlock(
            null, java.util.List.of(), java.util.Optional.empty(), java.util.Optional.empty(), true);
    assertTrue(bare.decodedPerasCert().isEmpty());
    assertTrue(bare.carriesPerasCert() == false);
  }

  @Test
  void votersPreserveAscendingSeatOrder() {
    PerasCert decoded = PerasCert.decode(HEX.parseHex(CERT_HEX));
    assertEquals(
        List.of(0, 2, 5), List.copyOf(decoded.voters().voters().keySet()), "ascending seat order");
    assertTrue(
        decoded.voters().voters() instanceof java.util.NavigableMap,
        "voters() is order-preserving, not Map.copyOf");
  }

  @Test
  void certWithDefiniteLengthNonPersistentSigsIsRejected() {
    // FromCBOR [a] is decodeListLenIndef: a definite array here is refused even with a valid count.
    byte[] definite =
        new CborWriter()
            .writeArrayHeader(4)
            .writeUInt(7)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeUInt(100)
            .writeBytes(hash32(0xBB))
            .writeArrayHeader(2)
            .writeArrayHeader(2)
            .writeUInt(5)
            .writeBytes(new byte[] {0x25})
            .writeArrayHeader(2)
            .writeBytes(filled(0xCC))
            .writeBytes(filled(0xDD))
            .writeBytes(filled(0xEE))
            .toByteArray();
    assertThrows(RuntimeException.class, () -> PerasCert.decode(definite));
  }

  @Test
  void certWithOnlyPersistentVotersEncodesEmptyIndefiniteSigs() {
    // ToCBOR [a] for [] is 0x9F 0xFF.
    TreeMap<Integer, PerasVoteEligibilityProof> voters = new TreeMap<>();
    voters.put(0, PerasVoteEligibilityProof.persistent());
    voters.put(1, PerasVoteEligibilityProof.persistent());
    PerasCert cert =
        new PerasCert(
            new PerasRoundNo(7), PerasBoostedBlock.origin(), new PerasCertVoters(voters), filled(0xEE));
    String hex = HEX.formatHex(cert.encode());
    assertTrue(hex.contains("9fff"), "empty non-persistent sigs encode as 9f ff: " + hex);
    assertEquals(cert, PerasCert.decode(cert.encode()));
  }

  @Test
  void certWithOverPaddedBitmapMaxIxIsRejected() {
    // L-1: wire maxIx=65535 with 8192 bytes whose only set bit is seat 0. The highest voter
    // seat is 0, so maxIx sits above every set bit — non-canonical zero padding (8 KB bloat)
    // that upstream toCompactRepr never emits. Refused at decode.
    byte[] padded = new byte[8192];
    padded[0] = 0x01;
    byte[] rebuilt =
        new CborWriter()
            .writeArrayHeader(4)
            .writeUInt(7)
            .writeArrayHeader(0)
            .writeArrayHeader(2)
            .writeArrayHeader(2)
            .writeUInt(65535)
            .writeBytes(padded)
            .beginIndefiniteArray()
            .writeBreak()
            .writeBytes(filled(0xEE))
            .toByteArray();
    assertThrows(RuntimeException.class, () -> PerasCert.decode(rebuilt));
  }

  @Test
  void certWithTooFewVrfSigsShiftsThePersistentBoundary() {
    // L-1/L-3 wire shape: bitmap seats {3,4} but only ONE VRF sig on the wire. Decode assigns
    // the sig to the LAST seat (4) and treats seat 3 as persistent — the compact boundary
    // rule. (Too many sigs is refused in certWithMoreVrfSigsThanVotersIsRejected.)
    byte[] wire =
        new CborWriter()
            .writeArrayHeader(4)
            .writeUInt(7)
            .writeArrayHeader(0)
            .writeArrayHeader(2)
            .writeArrayHeader(2)
            .writeUInt(4)
            .writeBytes(new byte[] {0x18})
            .beginIndefiniteArray()
            .writeBytes(filled(0xCC))
            .writeBreak()
            .writeBytes(filled(0xEE))
            .toByteArray();
    PerasCert decoded = PerasCert.decode(wire);
    assertEquals(List.of(3, 4), decoded.voters().seatIndices());
    assertTrue(decoded.voters().voters().get(3).isPersistent());
    assertFalse(decoded.voters().voters().get(4).isPersistent());
  }

  @Test
  void trailingBytesAfterAnItemAreRejected() {
    byte[] vote = voteOriginPersistent().encode();
    byte[] padded = Arrays.copyOf(vote, vote.length + 1);
    assertThrows(RuntimeException.class, () -> PerasVote.decode(padded));
  }
}
