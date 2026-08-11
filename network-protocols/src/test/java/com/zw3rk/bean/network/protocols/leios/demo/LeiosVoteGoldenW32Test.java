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
package com.zw3rk.bean.network.protocols.leios.demo;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Pins bean's Leios vote wire to the <b>real upstream golden file</b> for {@code
 * prototype-2026w32}, not to a bean-authored fixture.
 *
 * <p>Source: {@code ouroboros-consensus@6dc84b8fe} (the {@code intersectmbo/leios-prototype} tip
 * that landed "Leios: Use BLS keys from command line (#2190)"), file {@code
 * ouroboros-consensus-cardano/golden/cardano/leios/LeiosVote} — 88 bytes, produced by {@code
 * encodeLeiosVote typicalVote} in {@code test/cardano-test/Test/Consensus/Cardano/Golden.hs:52-60}
 * where
 *
 * <pre>{@code
 * typicalVote = signLeiosVote (generateWith genLeiosSigningKey 42) (LeiosSeatId 1000) rbHash
 *   where rbHash = MkRbHash (BS.pack [0 .. 31])
 * }</pre>
 *
 * <h2>What this test settles</h2>
 *
 * w32 renamed {@code LeiosVoterId} to {@code LeiosSeatId} and swapped {@code encodeLeiosVoterId} /
 * {@code encodeSigDSIGN} for {@code CBOR.encodeWord16 voterId.leiosSeatIndex} / {@code
 * encodeFixedSized} ({@code LeiosDemoTypes.hs:717-736}). Read as a wire change that would look like
 * a breaking one. It is not: the deleted {@code encodeLeiosVoterId} was itself {@code encodeWord16
 * idx} (cardano-base@9522950, "Remove encoder/decoder for LeiosVoterId"), and {@code encodeSigDSIGN
 * = encodeFixedSized} is a deprecated alias of the same function (cardano-base@9c6078d9c, {@code
 * Cardano/Crypto/DSIGN/Class.hs:293-295}). The rename is a refactor; <b>the bytes are
 * unchanged</b>.
 *
 * <p>That claim is exactly what has to be pinned, because it is the reason bean's vote codec needs
 * no migration — and the kind of claim that silently rots. If upstream ever does move the seat
 * index off {@code word16} or the signature off a plain CBOR byte string, this test fails against
 * the new golden rather than bean discovering it as unverifiable votes on a live net.
 */
final class LeiosVoteGoldenW32Test {

  /**
   * Verbatim bytes of {@code ouroboros-consensus-cardano/golden/cardano/leios/LeiosVote} at {@code
   * 6dc84b8fe}. Decoded shape:
   *
   * <pre>
   * 83                     array(3)
   * 58 20 0001..1f          bytes(32)  announcing RB hash
   * 19 03e8                 unsigned(1000)  seat index, a CBOR word16
   * 58 30 88a1..7581        bytes(48)  compressed G1 signature
   * </pre>
   */
  private static final String GOLDEN_HEX =
      "835820000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"
          + "1903e8583088a1b508a4e8e7d96c912bf4a46b3fadf85dba52f12225826d4d9fe028e"
          + "407f91cc95f1eb37efe88de383211b4fc7581";

  private static final byte[] GOLDEN = HexFormat.of().parseHex(GOLDEN_HEX);

  /** {@code MkRbHash (BS.pack [0 .. 31])}. */
  private static byte[] goldenRbHash() {
    byte[] h = new byte[32];
    for (int i = 0; i < 32; i++) {
      h[i] = (byte) i;
    }
    return h;
  }

  private static byte[] goldenSignature() {
    // The trailing 48 bytes, after the 3-byte array+bytes prefix, 32 hash bytes, 3 seat bytes and
    // the 2-byte signature header.
    return java.util.Arrays.copyOfRange(GOLDEN, GOLDEN.length - 48, GOLDEN.length);
  }

  /** (+) bean DECODES the upstream golden vote to the values the golden was built from. */
  @Test
  void decodesTheUpstreamGoldenVote() {
    DemoLeiosNotify decoded = DemoLeiosNotify.decode(votesMessage(GOLDEN));
    List<DemoLeiosNotify.Vote> votes = ((DemoLeiosNotify.Votes) decoded).votes();
    assertEquals(1, votes.size());
    DemoLeiosNotify.Vote vote = votes.get(0);
    assertArrayEquals(goldenRbHash(), vote.rbHash(), "announcing RB hash");
    assertEquals(1000, vote.voterId(), "seat index (LeiosSeatId 1000)");
    assertArrayEquals(goldenSignature(), vote.signature(), "48-byte G1 signature");
  }

  /** (+) bean ENCODES that vote back to the upstream golden bytes, byte for byte. */
  @Test
  void encodesToTheUpstreamGoldenBytes() {
    DemoLeiosNotify.Vote vote = new DemoLeiosNotify.Vote(goldenRbHash(), 1000, goldenSignature());
    assertArrayEquals(
        GOLDEN, vote.encode(), "encodeLeiosVote must be byte-identical to the golden");
  }

  /**
   * (+) The seat index really is a CBOR unsigned integer in the {@code word16} range, and the
   * signature really is a plain CBOR byte string of 48 bytes — the two fields w32 renamed. Pinning
   * the major types (not just the round trip) is what would catch a genuine encoding change that
   * happened to round-trip within bean.
   */
  @Test
  void seatIndexIsAWord16AndSignatureIsAPlainByteString() {
    assertEquals((byte) 0x83, GOLDEN[0], "array(3) envelope");
    assertEquals((byte) 0x58, GOLDEN[1], "RB hash is a CBOR byte string");
    assertEquals((byte) 0x20, GOLDEN[2], "RB hash is 32 bytes");
    // Offset 3 + 32 = 35 is the seat field. 0x19 is major type 0 (unsigned) with a 2-byte argument.
    assertEquals((byte) 0x19, GOLDEN[35], "seat index is an unsigned int with a word16 argument");
    assertEquals(1000, ((GOLDEN[36] & 0xFF) << 8) | (GOLDEN[37] & 0xFF), "seat index value");
    assertEquals((byte) 0x58, GOLDEN[38], "signature is a CBOR byte string");
    assertEquals((byte) 0x30, GOLDEN[39], "signature is 48 bytes (compressed G1)");
  }

  /**
   * (-) A vote at a different seat must NOT produce the golden bytes. Guards the direction the
   * positive tests cannot: that the seat index is actually read from the vote and written into the
   * wire, rather than being a constant or dropped and defaulted on decode.
   */
  @Test
  void aDifferentSeatDoesNotProduceTheGoldenBytes() {
    byte[] shifted = new DemoLeiosNotify.Vote(goldenRbHash(), 1001, goldenSignature()).encode();
    assertEquals(GOLDEN.length, shifted.length, "only the seat VALUE differs, not the length");
    assertFalse(
        java.util.Arrays.equals(GOLDEN, shifted), "seat 1001 must not encode as the golden seat");
    assertEquals(
        1001,
        ((DemoLeiosNotify.Votes) DemoLeiosNotify.decode(votesMessage(shifted)))
            .votes()
            .get(0)
            .voterId());
  }

  /**
   * (-) A vote whose signature bytes are tampered with must not decode equal to the golden vote.
   * The codec carries the signature verbatim; it must not normalise, truncate, or pad it.
   */
  @Test
  void aTamperedSignatureDoesNotDecodeAsTheGoldenVote() {
    byte[] sig = goldenSignature();
    sig[sig.length - 1] ^= 0x01;
    DemoLeiosNotify.Vote tampered = new DemoLeiosNotify.Vote(goldenRbHash(), 1000, sig);
    assertNotEquals(
        HexFormat.of().formatHex(GOLDEN),
        HexFormat.of().formatHex(tampered.encode()),
        "a flipped signature bit must change the wire bytes");
    DemoLeiosNotify.Vote roundTripped =
        ((DemoLeiosNotify.Votes) DemoLeiosNotify.decode(votesMessage(tampered.encode())))
            .votes()
            .get(0);
    assertArrayEquals(sig, roundTripped.signature(), "signature bytes travel verbatim");
  }

  /**
   * bean transports votes inside a {@code LeiosNotify} {@code Votes} message ({@code [4, [vote…]]})
   * rather than as a bare top-level vote, so wrap the single golden vote in that envelope to
   * exercise bean's real decoder over the real per-vote bytes.
   */
  private static byte[] votesMessage(byte[] singleVoteCbor) {
    byte[] prefix = {(byte) 0x82, 0x04, (byte) 0x81};
    byte[] out = new byte[prefix.length + singleVoteCbor.length];
    System.arraycopy(prefix, 0, out, 0, prefix.length);
    System.arraycopy(singleVoteCbor, 0, out, prefix.length, singleVoteCbor.length);
    return out;
  }
}
