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
package com.zw3rk.bean.index.http;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * {@link OgmiosBlock} renders a real Conway block's header into the Ogmios {@code Block<Praos>}
 * shape, validated against the vendored cardano.json schema (T1.10, #61).
 */
final class OgmiosBlockTest {

  private static byte[] previewConwayBlock() throws Exception {
    try (var in = OgmiosBlockTest.class.getResourceAsStream("/block/preview-conway-block.cbor")) {
      assertNotNull(in, "fixture present");
      return in.readAllBytes();
    }
  }

  @Test
  void rendersConwayBlockHeaderConformingToOgmiosBlock() throws Exception {
    String rendered = OgmiosBlock.render(previewConwayBlock());
    assertNotNull(rendered, "a Conway block renders");
    // The rendered header is a valid Ogmios Block (the oneOf admits Block<Praos>).
    OgmiosSchema.assertConformsType("Block", rendered);
    assertTrue(rendered.contains("\"era\":\"conway\""), rendered);
    assertTrue(rendered.contains("\"type\":\"praos\""), rendered);
  }

  @Test
  void nonConwayBytesRenderNull() {
    // A recognised-but-undecodable era arm (Dijkstra = 8) → null (caller falls back to cbor-only).
    assertNull(OgmiosBlock.render(new byte[] {(byte) 0x82, 0x08, (byte) 0x80}));
  }
}
