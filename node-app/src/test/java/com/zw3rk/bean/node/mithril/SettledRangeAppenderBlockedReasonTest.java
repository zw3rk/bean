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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.mithril.SettledRangeAppender.SettledBlocks;
import com.zw3rk.bean.node.mithril.SettledRangeAppender.State;
import com.zw3rk.bean.storage.StorageException;
import java.io.IOException;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * S2e: the Mithril history backfill is the remedy for a block the decoder cannot read (an {@link
 * IllegalArgumentException}: a pre-Conway era). For a storage fault it would mislead the operator,
 * so the reason names a storage fault instead.
 */
final class SettledRangeAppenderBlockedReasonTest {

  private static String reasonFor(RuntimeException failure) throws IOException {
    SettledBlocks bad =
        new SettledBlocks() {
          public OptionalLong tipBlockNo() {
            return OptionalLong.of(100);
          }

          public Optional<BlockSource> block(long n) {
            throw failure;
          }
        };
    var result =
        new SettledRangeAppender(new SettledRangeAppenderTest.FakeStore(15), bad, 5, w -> {})
            .tick();
    assertTrue(result.state() == State.BLOCKED);
    return result.reason().orElseThrow();
  }

  @Test
  void aPreConwayBlockPointsAtTheHistoryBackfill() throws IOException {
    String reason = reasonFor(new IllegalArgumentException("era index 1"));

    assertTrue(reason.contains("Mithril history backfill"), reason);
    assertTrue(reason.contains("era index 1"), reason);
  }

  @Test
  void aStorageFaultNamesTheStoreNotTheBackfill() throws IOException {
    for (RuntimeException failure :
        new RuntimeException[] {
          new StorageException("content check failed"), new IllegalStateException("corrupt block")
        }) {
      String reason = reasonFor(failure);

      assertFalse(reason.contains("backfill"), reason);
      assertTrue(reason.contains("storage fault"), reason);
      assertTrue(reason.contains(failure.getMessage()), reason);
      assertTrue(reason.contains(failure.getClass().getSimpleName()), reason);
    }
  }
}
