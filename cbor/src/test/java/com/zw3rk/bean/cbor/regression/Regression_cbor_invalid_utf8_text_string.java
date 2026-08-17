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
package com.zw3rk.bean.cbor.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.StrictCborReader;
import java.lang.foreign.MemorySegment;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * Regression (audit item A-HIGH-02): a CBOR text string carrying invalid UTF-8 must <b>fail the
 * decode</b>, not be repaired into U+FFFD replacement characters.
 *
 * <p>{@code readTextString} used {@code new String(bytes, UTF_8)}, whose documented behaviour is to
 * substitute U+FFFD for every malformed or unmappable byte sequence. Cardano's wire decoder
 * (Haskell {@code cborg}, whose {@code decodeString} yields a {@code Text}) instead fails the whole
 * decode on invalid UTF-8. That divergence is an accept-what-the-network-rejects gap on the
 * consensus path: every text field of a Conway transaction — tx-metadata text, pool relay DNS
 * names, the pool metadata URL, a governance anchor URL — decoded to a repaired string, so bean
 * would admit into its mempool, and as a block producer forge, a transaction cardano-node rejects
 * outright.
 *
 * <p>Substitution also corrupts the length checks taken on the decoded string, because U+FFFD is 3
 * UTF-8 bytes: a metadata text just under Cardano's 64-byte limit whose last byte is malformed
 * inflates past it, and an over-limit one can shrink under it. So the repaired string is not merely
 * a cosmetic difference — it changes verdicts in both directions.
 *
 * <p>These vectors are the standard UTF-8 ill-formedness classes (truncated sequence, stray
 * continuation byte, overlong encoding, surrogate code point, out-of-range lead byte), plus the
 * positive cases that must keep decoding: ASCII, 2-/3-/4-byte characters, and the empty string.
 */
final class Regression_cbor_invalid_utf8_text_string {

  private static CborReader reader(String hex) {
    return new CborReader(MemorySegment.ofArray(HexFormat.of().parseHex(hex)));
  }

  /** Assert that {@code hex} — a whole CBOR text-string item — is rejected as invalid UTF-8. */
  private static void assertRejected(String hex, String why) {
    CborException thrown =
        assertThrows(CborException.class, () -> reader(hex).readTextString(), why);
    assertTrue(
        thrown.getMessage().contains("invalid UTF-8"),
        "expected an invalid-UTF-8 rejection, got: " + thrown.getMessage());
  }

  // ── negative: ill-formed UTF-8 must be rejected ───────────────────────────

  @Test
  void rejectsABareLeadByteWithNoContinuation() {
    // 61 C3 — a 1-byte text string holding 0xC3, the lead byte of a 2-byte sequence, alone.
    assertRejected("61c3", "a lone 0xC3 lead byte is not valid UTF-8");
  }

  @Test
  void rejectsATruncatedThreeByteSequence() {
    // 62 E2 82 — the first two bytes of U+20AC (E2 82 AC); the third is missing.
    assertRejected("62e282", "a truncated 3-byte sequence is not valid UTF-8");
  }

  @Test
  void rejectsAStrayContinuationByte() {
    // 61 80 — a continuation byte with no lead byte.
    assertRejected("6180", "a stray continuation byte is not valid UTF-8");
  }

  @Test
  void rejectsAnOverlongTwoByteEncoding() {
    // 62 C0 AF — the overlong 2-byte encoding of '/' (U+002F). Accepting overlong forms is the
    // classic security hole: two distinct byte strings would decode to the same string, so a
    // filter applied to the decoded text can be bypassed.
    assertRejected("62c0af", "an overlong 2-byte encoding is not valid UTF-8");
  }

  @Test
  void rejectsAnOverlongThreeByteNulEncoding() {
    // 63 E0 80 80 — the overlong 3-byte encoding of U+0000.
    assertRejected("63e08080", "an overlong 3-byte encoding is not valid UTF-8");
  }

  @Test
  void rejectsALoneSurrogate() {
    // 63 ED A0 80 — the CESU-8/WTF-8 encoding of the lone high surrogate U+D800. Surrogate code
    // points have no UTF-8 encoding; cborg's Text cannot hold one either.
    assertRejected("63eda080", "a lone surrogate has no valid UTF-8 encoding");
  }

  @Test
  void rejectsAnOutOfRangeLeadByte() {
    // 61 FE — 0xFE never appears in well-formed UTF-8.
    assertRejected("61fe", "0xFE is not a valid UTF-8 byte");
  }

  @Test
  void rejectsAValidPrefixFollowedByInvalidBytes() {
    // 64 61 62 63 FF — "abc" then 0xFF. The valid prefix must not rescue the item; upstream fails
    // the whole decode, and a partial decode is exactly the U+FFFD repair we are removing.
    assertRejected("64616263ff", "a trailing invalid byte fails the whole item");
  }

  @Test
  void rejectsInvalidUtf8InAnIndefiniteLengthTextString() {
    // 7F 61 68 61 C3 FF — indefinite text: chunk "h", then a chunk holding a lone 0xC3.
    assertRejected("7f616861c3ff", "the indefinite path must validate too");
  }

  @Test
  void rejectsInvalidUtf8ThroughStrictCborReader() {
    // StrictCborReader delegates text reads to CborReader; the strict wrapper must not be a way
    // around the check.
    StrictCborReader r =
        new StrictCborReader(MemorySegment.ofArray(HexFormat.of().parseHex("61c3")));
    assertThrows(CborException.class, r::readTextString);
  }

  @Test
  void doesNotProduceReplacementCharacters() {
    // The precise defect: the old code returned "�" here instead of throwing. Pin that no
    // decode path can hand a caller a repaired string for these bytes.
    for (String hex : new String[] {"61c3", "62e282", "6180", "62c0af", "63eda080", "61fe"}) {
      String decoded;
      try {
        decoded = reader(hex).readTextString();
      } catch (CborException rejected) {
        continue; // the required outcome
      }
      assertFalse(
          decoded.indexOf('�') >= 0,
          "invalid UTF-8 " + hex + " was repaired to a U+FFFD-bearing string: " + decoded);
    }
  }

  // ── positive: well-formed text must still decode ──────────────────────────

  @Test
  void acceptsAscii() {
    // 64 49 45 54 46 — "IETF" (RFC 8949 Appendix A).
    assertEquals("IETF", reader("6449455446").readTextString());
  }

  @Test
  void acceptsTheEmptyTextString() {
    assertEquals("", reader("60").readTextString());
  }

  @Test
  void acceptsTwoByteCharacters() {
    // 62 C3 BC — "ü" (U+00FC). Same 0xC3 lead byte as the negative case, now with its continuation.
    assertEquals("ü", reader("62c3bc").readTextString());
  }

  @Test
  void acceptsThreeByteCharacters() {
    // 63 E2 82 AC — "€" (U+20AC); the completed form of the truncated negative case.
    assertEquals("€", reader("63e282ac").readTextString());
  }

  @Test
  void acceptsFourByteCharacters() {
    // 64 F0 9F 98 80 — U+1F600, a surrogate pair in Java's UTF-16 String.
    String decoded = reader("64f09f9880").readTextString();
    assertEquals(1, decoded.codePointCount(0, decoded.length()));
    assertEquals(0x1F600, decoded.codePointAt(0));
  }

  @Test
  void acceptsAWellFormedIndefiniteLengthTextString() {
    // 7F 62 68 69 61 21 FF — "hi" + "!" (the vector already pinned by
    // Regression_cbor_indefinite_length_strings; repeated here so the strict decode does not
    // regress it).
    assertEquals("hi!", reader("7f6268696121ff").readTextString());
  }

  @Test
  void acceptsAMultiByteCharacterInAnIndefiniteChunk() {
    // 7F 63 E2 82 AC 61 21 FF — a chunk holding the whole "€", then "!".
    assertEquals("€!", reader("7f63e282ac6121ff").readTextString());
  }

  @Test
  void aRejectedStringDoesNotPoisonTheNextRead() {
    // The strict CharsetDecoder is held per reader and reused across text reads, so a decoder left
    // mid-error by a rejected string must not corrupt the next one. Two text items back to back —
    // the invalid 61 C3, then "IETF". (The cursor advances past a definite-length string before its
    // bytes are decoded, so the second read starts in the right place.)
    CborReader r = reader("61c3" + "6449455446");
    assertThrows(CborException.class, r::readTextString);
    assertEquals(
        "IETF", r.readTextString(), "the reader's decoder must be reusable after a reject");
  }
}
