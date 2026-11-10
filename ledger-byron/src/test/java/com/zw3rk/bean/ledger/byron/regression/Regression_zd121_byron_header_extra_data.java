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
package com.zw3rk.bean.ledger.byron.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.byron.ByronBlock;
import java.io.IOException;
import java.io.InputStream;
import org.junit.jupiter.api.Test;

/**
 * ZD121: {@code ByronBlock.decode} never read the header's fifth field and ignored bytes after it.
 * Upstream sizes the header at 5 ({@code enforceSize "Header" 5}) and reads the main header's
 * extraData as {@code BlockVersions}, {@code enforceSize "BlockVersions" 4} (cardano-ledger {@code
 * 9df9f98c}, {@code Byron/Chain/Block/Header.hs:362}, {@code :392-395}). DECODER change.
 */
final class Regression_zd121_byron_header_extra_data {

  private enum Extra {
    BLOCK_VERSIONS_4,
    EMPTY_MAP,
    THREE_ITEMS,
    FIVE_ITEMS
  }

  private static byte[] main(Extra extra) {
    CborWriter w = new CborWriter().writeArrayHeader(2).writeUInt(1).writeArrayHeader(3);
    w.writeArrayHeader(5);
    w.writeUInt(1);
    w.writeBytes(new byte[32]);
    w.writeBytes(new byte[32]); // bodyProof stub
    w.writeArrayHeader(4);
    w.writeArrayHeader(2).writeUInt(3).writeUInt(7);
    w.writeBytes(new byte[64]);
    w.writeArrayHeader(1).writeUInt(1);
    w.writeBytes(new byte[64]);
    switch (extra) {
      case BLOCK_VERSIONS_4 -> blockVersions(w, 4);
      case THREE_ITEMS -> blockVersions(w, 3);
      case FIVE_ITEMS -> blockVersions(w, 5);
      case EMPTY_MAP -> w.writeMapHeader(0);
    }
    w.writeArrayHeader(0).writeArrayHeader(0); // body, extra stand-ins
    return w.toByteArray();
  }

  private static void blockVersions(CborWriter w, int n) {
    w.writeArrayHeader(n);
    for (int i = 0; i < n; i++) {
      w.writeUInt(0);
    }
  }

  /** (+) A main header whose extraData is a 4-element BlockVersions decodes. */
  @Test
  void aFourElementExtraDataDecodes() {
    ByronBlock b = ByronBlock.decode(main(Extra.BLOCK_VERSIONS_4));
    assertEquals(3, b.epoch());
    assertEquals(7, b.slotInEpoch());
  }

  /** (-) A main header whose extraData is not a 4-element array is refused. */
  @Test
  void aMalformedExtraDataIsRefused() {
    for (Extra e : new Extra[] {Extra.EMPTY_MAP, Extra.THREE_ITEMS, Extra.FIVE_ITEMS}) {
      assertThrows(IllegalArgumentException.class, () -> ByronBlock.decode(main(e)), "" + e);
    }
  }

  /** (+) The real preprod Byron blocks (EBB and main) still decode. */
  @Test
  void realByronHeadersStillDecode() throws IOException {
    for (int i = 0; i < 5; i++) {
      try (InputStream in =
          Regression_zd121_byron_header_extra_data.class.getResourceAsStream(
              "/byron/preprod-byron-block-" + i + ".cbor")) {
        byte[] block = in.readAllBytes();
        assertEquals(32, ByronBlock.decode(block).hash().length, "block " + i);
      }
    }
  }
}
