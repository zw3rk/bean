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
package com.zw3rk.bean.cbor;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.management.ManagementFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

final class CborChunkedAllocationRegressionTest {
  private static byte[] chunked(byte[] bytes) {
    byte[] encoded = new byte[2 * bytes.length + 2];
    encoded[0] = 0x5f;
    for (int i = 0; i < bytes.length; i++) {
      encoded[2 * i + 1] = 0x41;
      encoded[2 * i + 2] = bytes[i];
    }
    encoded[encoded.length - 1] = (byte) 0xff;
    return encoded;
  }

  private static byte[] payload() {
    byte[] bytes = new byte[16_384];
    for (int i = 0; i < bytes.length; i++) {
      bytes[i] = (byte) i;
    }
    return bytes;
  }

  @Test
  @Timeout(10)
  void decodes16384OneByteChunksExactly() {
    byte[] expected = payload();
    CborReader reader = new CborReader(MemorySegment.ofArray(chunked(expected)));
    assertArrayEquals(expected, reader.readByteString().toArray(ValueLayout.JAVA_BYTE));
    assertEquals(0, reader.remaining());
  }

  @Test
  void chunkAllocationStaysBelowQuadraticCopyVolume() {
    var bean = ManagementFactory.getThreadMXBean();
    assumeTrue(bean instanceof com.sun.management.ThreadMXBean);
    var allocation = (com.sun.management.ThreadMXBean) bean;
    assumeTrue(allocation.isThreadAllocatedMemorySupported());
    boolean enabled = allocation.isThreadAllocatedMemoryEnabled();
    if (!enabled) {
      allocation.setThreadAllocatedMemoryEnabled(true);
    }
    try {
      MemorySegment input = MemorySegment.ofArray(chunked(payload()));
      // Warm up class loading outside the measured interval; no wall-clock performance oracle.
      for (int i = 0; i < 4; i++) {
        new CborReader(input).readByteString();
      }
      long thread = Thread.currentThread().threadId();
      long before = allocation.getThreadAllocatedBytes(thread);
      MemorySegment decoded = new CborReader(input).readByteString();
      long allocated = allocation.getThreadAllocatedBytes(thread) - before;
      assertEquals(16_384, decoded.byteSize());
      // Includes per-chunk segment views. Exact-size growth copies over 128 MiB here.
      assertTrue(allocated < 8L * 1024 * 1024, "allocated bytes: " + allocated);
    } finally {
      if (!enabled) {
        allocation.setThreadAllocatedMemoryEnabled(false);
      }
    }
  }
}
