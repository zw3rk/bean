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
package com.zw3rk.bean.network.protocols.leios.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * NET14-1: upstream {@code decodeLeiosEb} rejects {@code n < 1} — an EndorserBlock with zero
 * transaction references is not a valid block. The strict {@link EndorserBlock#decodeNonEmpty}
 * entry point rejects a 0-reference payload with {@link CborException} while accepting a
 * 1-reference payload. (The lenient {@link EndorserBlock#decode} stays as-is: {@code
 * LeiosCodecTest.emptyEndorserBlockRoundTrips} pins its encode∘decode round-trip, so the check
 * could not be made unconditional in {@code decode} without breaking that test.)
 */
final class Regression_net14_1_endorser_block_non_empty_refs {

  private static byte[] hash32(int seed) {
    byte[] h = new byte[32];
    Arrays.fill(h, (byte) seed);
    return h;
  }

  @Test
  void strictDecodeRejectsZeroReferences() {
    byte[] emptyPayload = new CborWriter().writeMapHeader(0).toByteArray();

    // (-) a 0-reference EB payload is rejected, via both overloads.
    CborException byBytes =
        assertThrows(CborException.class, () -> EndorserBlock.decodeNonEmpty(emptyPayload));
    assertTrue(byBytes.getMessage().contains("non-empty"), byBytes.getMessage());
    CborException byReader =
        assertThrows(
            CborException.class,
            () ->
                EndorserBlock.decodeNonEmpty(new CborReader(MemorySegment.ofArray(emptyPayload))));
    assertTrue(byReader.getMessage().contains("non-empty"), byReader.getMessage());
  }

  @Test
  void strictDecodeAcceptsOneReference() {
    byte[] oneRefPayload =
        new CborWriter().writeMapHeader(1).writeBytes(hash32(7)).writeUInt(42).toByteArray();

    // (+) a 1-reference EB payload decodes cleanly.
    EndorserBlock eb = EndorserBlock.decodeNonEmpty(oneRefPayload);
    assertEquals(1, eb.referenceCount());
    assertArrayEquals(hash32(7), eb.references().getFirst().txHash());
    assertEquals(42, eb.references().getFirst().txSize());

    // (+) the lenient decode keeps round-tripping a 0-reference EB (pinned by
    // LeiosCodecTest.emptyEndorserBlockRoundTrips); strictness lives in decodeNonEmpty only.
    EndorserBlock lenient = EndorserBlock.decode(new CborWriter().writeMapHeader(0).toByteArray());
    assertEquals(0, lenient.referenceCount());
  }
}
