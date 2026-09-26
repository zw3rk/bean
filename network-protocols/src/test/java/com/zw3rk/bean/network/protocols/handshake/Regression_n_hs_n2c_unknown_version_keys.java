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
package com.zw3rk.bean.network.protocols.handshake;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.MemorySegment;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Follow-up to N-HS: {@link NodeToClientHandshake#decodeOffers} narrowed each version key with
 * {@code (int)} and cleared bit 15 without checking it, then decoded every entry's data. So an N2N
 * key 16 (bit 15 clear) and the key 2^32 + 0x8010 both read as NodeToClientV16, and one entry whose
 * data the node does not understand failed the whole proposal.
 *
 * <p>ouroboros-network's {@code decodeVersions} decodes each key and value as a {@code Term}, and
 * {@code nodeToClientVersionCodec} recognises a key only if it is an {@code Int} with bit 15 set
 * that names a known version. Any other key is skipped with its value undecoded.
 */
final class Regression_n_hs_n2c_unknown_version_keys {

  private static final long MAGIC = 42;

  private static CborWriter proposal(int entries) {
    return new CborWriter().writeArrayHeader(2).writeUInt(0).writeMapHeader(entries);
  }

  private static CborWriter data(CborWriter w, boolean query) {
    return w.writeArrayHeader(2).writeUInt(MAGIC).writeBool(query);
  }

  private static Map<Integer, NodeToClientHandshake.Offer> decode(CborWriter w) {
    return NodeToClientHandshake.decodeOffers(
        new CborReader(MemorySegment.ofArray(w.toByteArray())));
  }

  /** (−) Key 16 without bit 15 is an N2N version number, not NodeToClientV16. */
  @Test
  void aKeyWithoutTheN2cBitIsIgnored() {
    CborWriter w = proposal(1);
    data(w.writeUInt(16), false);
    assertEquals(Map.of(), decode(w));
  }

  /** (−) Key 2^32 + 0x8010 must not narrow to NodeToClientV16. */
  @Test
  void aKeyThatNarrowsToAKnownVersionIsIgnored() {
    CborWriter w = proposal(1);
    data(w.writeUInt((1L << 32) | 0x8010), false);
    assertEquals(Map.of(), decode(w));
  }

  /**
   * (−/+) An unknown version whose data is some other shape (here a bare magic, as pre-V15 data
   * is) is skipped without decoding it, and the known version beside it still decodes.
   */
  @Test
  void anUnknownVersionWithOtherDataIsSkippedAndTheKnownOneKept() {
    CborWriter w = proposal(3);
    w.writeUInt(0x8000 | 9).writeUInt(MAGIC); // an old N2C version: data is just the magic
    w.writeText("not-a-version").writeUInt(7); // not an Int at all
    data(w.writeUInt(0x8000 | 16), true);
    assertEquals(Map.of(16, new NodeToClientHandshake.Offer(MAGIC, true)), decode(w));
  }

  /** (+) An ordinary proposal decodes unchanged. */
  @Test
  void anOrdinaryProposalDecodes() {
    CborWriter w = proposal(2);
    data(w.writeUInt(0x8000 | 16), false);
    data(w.writeUInt(0x8000 | 23), false);
    assertEquals(
        Map.of(
            16, new NodeToClientHandshake.Offer(MAGIC, false),
            23, new NodeToClientHandshake.Offer(MAGIC, false)),
        decode(w));
  }
}
