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
package com.zw3rk.bean.consensus;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.network.protocols.era.Era;
import java.io.IOException;
import java.io.InputStream;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Decode a real Preview Alonzo block and verify its body hash (M8.3/M8.4). The strong grounding:
 * the recomputed {@code block_body_hash} must equal the value the block's own TPraos header commits
 * to — a self-validating consensus check on real data (decode + segwit hashing + header decode all
 * at once).
 */
final class SegwitBlockTest {

  private static byte[] alonzoBlock() throws IOException {
    try (InputStream in =
        SegwitBlockTest.class.getResourceAsStream("/block/preview-alonzo-block.cbor")) {
      if (in == null) {
        throw new IllegalStateException("fixture /block/preview-alonzo-block.cbor not found");
      }
      return in.readAllBytes();
    }
  }

  @Test
  void decodesAlonzoBlockStructure() throws IOException {
    SegwitBlock b = SegwitBlock.decode(alonzoBlock());
    assertEquals(5, b.blockArm(), "Alonzo is cardanoBlock arm 5");
    assertEquals(Optional.of(Era.ALONZO), b.era());
    assertEquals(4, b.segments().size(), "Alonzo segwit: tx_bodies, tx_wits, aux, invalid_txs");
  }

  @Test
  void recomputedBodyHashMatchesTheHeaderCommitment() throws IOException {
    SegwitBlock b = SegwitBlock.decode(alonzoBlock());
    TPraosHeader h = TPraosHeader.decode(b.header());
    // The keystone consensus check: the body the block carries hashes to what the header commits
    // to.
    assertArrayEquals(h.blockBodyHash(), b.computedBodyHash());
  }

  @Test
  void rejectsNonBlock() {
    assertThrows(IllegalArgumentException.class, () -> SegwitBlock.decode(new byte[] {0x01}));
  }
}
