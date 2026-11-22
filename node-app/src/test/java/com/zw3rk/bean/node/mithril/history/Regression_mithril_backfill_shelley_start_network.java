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
package com.zw3rk.bean.node.mithril.history;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/**
 * rel-mithril 2026-11-22: the history backfill could not run on preview. Preview has no Byron
 * blocks, so its first block's {@code prev_hash} is CBOR nil (the chain start; {@code
 * EraHeaderPoint} reads it as an empty array), while the backfill only accepted a 32-byte genesis
 * hash and stopped at once: "hash-chain break at chunk 0 block 0". {@code --genesis-hash origin}
 * now states the chain-start link explicitly (it is never a default: preprod and mainnet start with
 * a Byron boundary block that links to the Byron genesis hash).
 */
final class Regression_mithril_backfill_shelley_start_network {

  @Test
  void originMeansTheFirstBlockHasNoPredecessor() {
    assertArrayEquals(
        new byte[0], MithrilHistoryBackfillMain.expectedFirstPrevHash("preview", "origin"));
  }

  @Test
  void aHexHashIsStillTheByronGenesisLink() {
    byte[] h =
        MithrilHistoryBackfillMain.expectedFirstPrevHash(
            "preprod", "d4b8de7a11d929a323373cbab6c1a9bdc931beffff11db111cf9d57356ee1937");
    assertEquals(32, h.length);
  }

  @Test
  void previewStillNeedsAnExplicitValue() {
    assertThrows(
        IllegalArgumentException.class,
        () -> MithrilHistoryBackfillMain.expectedFirstPrevHash("preview", null));
  }
}
