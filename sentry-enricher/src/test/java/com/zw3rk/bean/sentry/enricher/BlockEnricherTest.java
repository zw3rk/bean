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
package com.zw3rk.bean.sentry.enricher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Optional;
import org.junit.jupiter.api.Test;

final class BlockEnricherTest {

  private static byte[] fixture() {
    try (var in =
        BlockEnricherTest.class.getResourceAsStream("/block/preview-conway-block-txs.cbor")) {
      return in.readAllBytes();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @Test
  void extractsTxIdsFromARealConwayBlock() {
    Optional<BlockContents> result = BlockEnricher.enrich("aa".repeat(32), fixture());
    assertTrue(result.isPresent(), "a real Conway block decodes");
    BlockContents contents = result.get();

    assertEquals("aa".repeat(32), contents.blockCborSha256());
    assertEquals(64, contents.blockHash().length(), "block hash is a 32-byte hex");
    assertTrue(contents.txCount() > 0, "the -txs fixture contains transactions");
    assertEquals(contents.txCount(), contents.txIds().size());
    for (String txId : contents.txIds()) {
      assertEquals(64, txId.length(), "each tx id is a 32-byte hex: " + txId);
      assertTrue(txId.matches("[0-9a-f]{64}"));
    }
    // The JSON line carries the tx-ids array.
    assertTrue(contents.toJson().contains("\"tx_count\":" + contents.txCount()));
  }

  @Test
  void garbageBlockYieldsEmptyNotThrown() {
    assertFalse(BlockEnricher.enrich("00".repeat(32), new byte[] {0x00, 0x01, 0x02}).isPresent());
  }
}
