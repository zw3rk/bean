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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.bench.ParityBlocks;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The two tampering helpers of the parity harness' fault variants: a changed body keeps the header
 * (the body hash it commits to no longer matches), a bad KES signature changes the header (and so
 * its hash) and keeps the body. Both leave well formed CBOR, so the follower's own checks, not the
 * decoder, are what must refuse them.
 */
final class Regression_fs_w3_parity_fault_injection {

  private static List<byte[]> chain() {
    return ParityFixtures.chain(4, Set.of());
  }

  @Test
  void aChangedBodyKeepsTheHeaderAndStaysDecodable() {
    byte[] block = chain().get(1); // carries a spend, so it has a 32-byte string in its body
    byte[] bad = ParityBlocks.tamperBody(block);
    assertNotNull(bad);
    assertFalse(Arrays.equals(block, bad));
    BlockView before = BlockView.decode(block);
    BlockView after = BlockView.decode(bad);
    assertArrayEquals(before.headerCbor(), after.headerCbor(), "the header is untouched");
    assertArrayEquals(before.headerHash(), after.headerHash());
    assertFalse(
        Arrays.equals(before.bodySegments().get(0), after.bodySegments().get(0)),
        "the body segment changed");
  }

  @Test
  void aBadKesSignatureChangesTheHeaderHashAndKeepsTheBody() {
    byte[] block = chain().get(1);
    byte[] bad = ParityBlocks.tamperKesSignature(block);
    assertNotNull(bad);
    BlockView before = BlockView.decode(block);
    BlockView after = BlockView.decode(bad);
    assertFalse(Arrays.equals(before.headerHash(), after.headerHash()));
    assertEquals(before.bodySegments().size(), after.bodySegments().size());
    for (int i = 0; i < before.bodySegments().size(); i++) {
      assertArrayEquals(before.bodySegments().get(i), after.bodySegments().get(i));
    }
  }

  @Test
  void anEmptyBlockCannotCarryABodyFault() {
    byte[] empty = ParityFixtures.chain(4, Set.of(1, 2, 3)).get(2);
    assertNull(
        ParityBlocks.tamperBody(empty), "no body bytes to change: the run picks a later block");
    assertTrue(ParityBlocks.tamperKesSignature(empty) != null, "a header can always be changed");
  }
}
