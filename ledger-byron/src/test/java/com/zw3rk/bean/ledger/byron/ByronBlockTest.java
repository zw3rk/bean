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
package com.zw3rk.bean.ledger.byron;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * Decode real preprod Byron blocks (genesis-sync M8.5): the genesis epoch-boundary block (EBB) and
 * the first main blocks. Grounds the header decode (EBB vs main, epoch/slot/issuer/prev-hash) and
 * the Byron block hash — {@code Blake2b256(CBOR [tag, header])} — by checking the <b>chain
 * links</b>: each block's {@code prevHash} equals the computed hash of its predecessor, across the
 * EBB→main boundary. Fixtures are the first five blocks of preprod chunk 0.
 */
final class ByronBlockTest {

  private static byte[] block(int i) throws IOException {
    try (InputStream in =
        ByronBlockTest.class.getResourceAsStream("/byron/preprod-byron-block-" + i + ".cbor")) {
      if (in == null) {
        throw new IllegalStateException("fixture not found: block " + i);
      }
      return in.readAllBytes();
    }
  }

  private static String hex(byte[] b) {
    return HexFormat.of().formatHex(b);
  }

  @Test
  void decodesTheGenesisEbb() throws IOException {
    ByronBlock ebb = ByronBlock.decode(block(0));
    assertTrue(ebb.ebb(), "block 0 is the epoch-boundary block");
    assertEquals(1, ebb.protocolMagic(), "preprod protocol magic");
    assertEquals(0, ebb.epoch(), "the genesis EBB is epoch 0");
    assertTrue(ebb.issuerPubkey().isEmpty(), "an EBB has no issuer");
    // Its prev-hash is the genesis-block hash; its own hash seeds the chain.
    assertEquals(
        "d4b8de7a11d929a323373cbab6c1a9bdc931beffff11db111cf9d57356ee1937",
        hex(ebb.prevHash()),
        "EBB prev = the Byron genesis hash");
    assertEquals(
        "9ad7ff320c9cf74e0f5ee78d22a85ce42bb0a487d0506bf60cfb5a91ea4497d2",
        hex(ebb.hash()),
        "EBB hash = Blake2b256(CBOR [0, header])");
  }

  @Test
  void decodesAMainBlockHeader() throws IOException {
    ByronBlock main = ByronBlock.decode(block(1));
    assertFalse(main.ebb(), "block 1 is a main block");
    assertEquals(1, main.protocolMagic());
    assertEquals(0, main.epoch());
    assertEquals(2, main.slotInEpoch(), "the first main block is at slot 2 of epoch 0");
    assertEquals(2, main.absoluteSlot(21_600), "epoch 0 → absolute slot == slot-in-epoch");
    assertTrue(main.issuerPubkey().isPresent(), "a main block names its issuer");
    assertEquals(64, main.issuerPubkey().get().length, "Byron issuer is a 64-byte extended pubkey");
  }

  @Test
  void chainLinksAcrossTheEbbToMainBoundary() throws IOException {
    ByronBlock prev = ByronBlock.decode(block(0));
    for (int i = 1; i <= 4; i++) {
      ByronBlock b = ByronBlock.decode(block(i));
      assertArrayEquals(
          prev.hash(),
          b.prevHash(),
          "block " + i + " prevHash must equal the computed hash of block " + (i - 1));
      prev = b;
    }
  }

  @Test
  void rejectsNonByronTag() {
    // A Shelley-based segwit block is [blockArm, [header, …]] with arm ≥ 2; only 0/1 are Byron.
    org.junit.jupiter.api.Assertions.assertThrows(
        IllegalArgumentException.class,
        () -> ByronBlock.decode(new byte[] {(byte) 0x82, 0x07, (byte) 0x80}),
        "tag 7 (Conway) is not a Byron block");
  }
}
