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
package com.zw3rk.bean.ledger.conway.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.management.ThreadMXBean;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.MemorySegment;
import java.lang.management.ManagementFactory;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * ZD136: the accounting checkpoint codecs sized the decoded map from the declared wire count, and
 * the checkpoint checksum does not authenticate, so a re-checksummed checkpoint declaring 10^9
 * entries forced a multi-GiB table at the first {@code put}. The table is now sized from at most a
 * bounded prefix of the count and grows on demand.
 */
final class Regression_zd136_checkpoint_presize_is_clamped {

  private static final long MAX_ALLOCATION = 64L << 20;

  private static CborReader reader(byte[] bytes) {
    return new CborReader(MemorySegment.ofArray(bytes));
  }

  /** Bytes the current thread allocates while running {@code body}. */
  private static long allocatedBy(Runnable body) {
    ThreadMXBean mx = (ThreadMXBean) ManagementFactory.getThreadMXBean();
    long before = mx.getThreadAllocatedBytes(Thread.currentThread().threadId());
    try {
      body.run();
    } catch (RuntimeException expected) {
      // the body is truncated; only the allocation matters
    }
    return mx.getThreadAllocatedBytes(Thread.currentThread().threadId()) - before;
  }

  @Test
  void aHugeDeclaredCountDoesNotSizeTheTable() {
    // map(10^9) with ONE valid entry, then nothing: the first put is where the table was sized.
    byte[] truncated =
        new CborWriter().writeMapHeader(1_000_000_000L).writeText("a").writeUInt(1).toByteArray();
    long allocated =
        allocatedBy(
            () ->
                LedgerAccountingProviderCheckpointCodec.readStringLongMap(
                    reader(truncated), "m"));
    assertTrue(
        allocated < MAX_ALLOCATION,
        "a 10^9 declared count must not pre-size the table, allocated " + allocated);
  }

  @Test
  void anOrdinaryMapStillDecodes() {
    byte[] bytes =
        new CborWriter()
            .writeMapHeader(2)
            .writeText("a")
            .writeUInt(1)
            .writeText("b")
            .writeUInt(2)
            .toByteArray();
    Map<String, Long> map =
        LedgerAccountingProviderCheckpointCodec.readStringLongMap(reader(bytes), "m");
    assertEquals(Map.of("a", 1L, "b", 2L), map);
  }

  @Test
  void aTruncatedBodyStillFailsLoudly() {
    byte[] truncated =
        new CborWriter().writeMapHeader(1_000_000_000L).writeText("a").writeUInt(1).toByteArray();
    assertThrows(
        RuntimeException.class,
        () -> LedgerAccountingProviderCheckpointCodec.readStringLongMap(reader(truncated), "m"));
  }
}
