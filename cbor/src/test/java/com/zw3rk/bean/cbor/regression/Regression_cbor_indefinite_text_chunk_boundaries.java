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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * Regression: an indefinite-length <b>text</b> string must be UTF-8-validated <em>per chunk</em>,
 * not on the concatenation, so a multi-byte character split across a chunk boundary is rejected.
 *
 * <p>bean used to concatenate the chunks and validate once. That accepted encodings the network
 * rejects. Cardano's only indefinite-text consumer is the transaction-metadata decoder, and it
 * decodes chunk by chunk — cardano-ledger 9edd1c664054803348e5f9edfa13529e4e844284, {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Metadata.hs}:
 *
 * <pre>
 *   decodeStringIndefLen acc = do
 *     stop &lt;- decodeBreakOr
 *     if stop then return $! T.concat (reverse acc)
 *             else do !str &lt;- decodeString
 *                     decodeStringIndefLen (str : acc)
 * </pre>
 *
 * <p>Each chunk goes through cborg's {@code decodeString}, i.e. {@code T.decodeUtf8'} on that chunk
 * alone, so a chunk that is not itself valid UTF-8 fails the whole decode. (cborg's {@code
 * tryConsumeString} accepts only the definite-length heads {@code 0x60}–{@code 0x7b}; {@code 0x7f}
 * is a {@code DecodeFailure}, which is why an indefinite text string reaches a ledger field only
 * through this metadata path.)
 *
 * <p>Direction matters, and this one points the safe way: the old behaviour was
 * <b>accept-invalid</b> — bean's mempool would admit, and a forge would pack, a transaction the
 * network rejects — not the reject-valid direction that wedged the follower in CBOR-5. Everything
 * whose chunks are individually well-formed still decodes, byte for byte, to the same string.
 */
final class Regression_cbor_indefinite_text_chunk_boundaries {

  private static CborReader reader(String hex) {
    return new CborReader(MemorySegment.ofArray(HexFormat.of().parseHex(hex)));
  }

  /**
   * U+20AC EURO SIGN is {@code e2 82 ac}. Split after the first byte: {@code 7F 61 e2 62 82ac FF} —
   * the concatenation is valid UTF-8, each chunk on its own is not.
   */
  private static final String EURO_SPLIT_AFTER_ONE_BYTE = "7f61e26282acff";

  /** The same character split after two bytes: {@code 7F 62 e282 61 ac FF}. */
  private static final String EURO_SPLIT_AFTER_TWO_BYTES = "7f62e28261acff";

  /** The same character whole, in a single chunk, with text either side. */
  private static final String EURO_WHOLE_IN_ONE_CHUNK = "7f6161 63e282ac 6162 ff".replace(" ", "");

  @Test
  void rejectsACharacterSplitAcrossChunks() {
    CborException split =
        assertThrows(
            CborException.class, () -> reader(EURO_SPLIT_AFTER_ONE_BYTE).readTextString());
    assertTrue(
        split.getMessage().contains("invalid UTF-8"),
        "the rejection must name the UTF-8 cause, got: " + split.getMessage());
    assertThrows(
        CborException.class, () -> reader(EURO_SPLIT_AFTER_TWO_BYTES).readTextString());
  }

  @Test
  void acceptsChunksThatAreEachWellFormed() {
    // "a" ‖ "€" ‖ "b" — three chunks, each valid UTF-8 on its own.
    assertEquals("a€b", reader(EURO_WHOLE_IN_ONE_CHUNK).readTextString());
    // The plain ASCII case from the CBOR-5 regression is unchanged.
    assertEquals("hi!", reader("7f6268696121ff").readTextString());
    // An empty indefinite text string, and an empty chunk, are still fine.
    assertEquals("", reader("7fff").readTextString());
    assertEquals("hi", reader("7f60626869 60 ff".replace(" ", "")).readTextString());
  }

  @Test
  void aChunkThatIsInvalidUtf8OnItsOwnAndInTheConcatenationIsStillRejected() {
    // 7F 61 FF-as-a-payload-byte … : chunk "ff" is not valid UTF-8 in any grouping.
    assertThrows(CborException.class, () -> reader("7f61ffff").readTextString());
  }

  @Test
  void indefiniteByteStringsStillConcatenateVerbatim() {
    // The tightening is text-only: bytes have no encoding to validate, and upstream's
    // decodeBytesIndefLen concatenates the same way. The same e2/82ac split, as a byte string.
    assertArrayEquals(
        new byte[] {(byte) 0xe2, (byte) 0x82, (byte) 0xac},
        reader("5f41e242 82ac ff".replace(" ", ""))
            .readByteString()
            .toArray(ValueLayout.JAVA_BYTE));
  }

  @Test
  void skipValueStillPassesOverASplitCharacterWithoutValidating() {
    // skipValue never materialises the text — a skipped item is one bean does not interpret — so it
    // must keep landing exactly after the string. 7F 61 e2 62 82ac FF then 01 as a sentinel.
    CborReader r = reader(EURO_SPLIT_AFTER_ONE_BYTE + "01");
    r.skipValue();
    assertEquals(1, r.readUInt(), "skipValue consumes exactly the indefinite text string, no more");
  }
}
