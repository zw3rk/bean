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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.node.mithril.ImmutableFileReconstructor.Trio;
import java.nio.ByteBuffer;
import java.nio.ReadOnlyBufferException;
import java.security.MessageDigest;
import org.junit.jupiter.api.Test;

/**
 * S8-R5-C2 — the {@code Trio} read-only helpers hash and measure in place: same digests the cloning
 * accessors produce, same lengths, content-equal read-only views — without copying the files. The
 * constructor and accessors keep their clones (trap #2 preserved).
 */
final class TrioReadOnlyHelpersTest {

  private static final byte[] CHUNK = {1, 2, 3};
  private static final byte[] PRIMARY = {4};
  private static final byte[] SECONDARY = {5, 6};

  private static byte[] sha256(byte[] data) throws Exception {
    return MessageDigest.getInstance("SHA-256").digest(data);
  }

  @Test
  void digestsAndLengthMatchTheCloningAccessors() throws Exception {
    Trio trio = new Trio(CHUNK.clone(), PRIMARY.clone(), SECONDARY.clone());
    assertArrayEquals(sha256(CHUNK), trio.sha256Chunk());
    assertArrayEquals(sha256(PRIMARY), trio.sha256Primary());
    assertArrayEquals(sha256(SECONDARY), trio.sha256Secondary());
    assertEquals((long) CHUNK.length + PRIMARY.length + SECONDARY.length, trio.totalLength());
  }

  @Test
  void readOnlyViewsAreContentEqualAndRejectWrites() {
    Trio trio = new Trio(CHUNK.clone(), PRIMARY.clone(), SECONDARY.clone());
    assertEquals(ByteBuffer.wrap(CHUNK), trio.chunkReadOnly());
    assertEquals(ByteBuffer.wrap(PRIMARY), trio.primaryReadOnly());
    assertEquals(ByteBuffer.wrap(SECONDARY), trio.secondaryReadOnly());
    assertThrows(
        ReadOnlyBufferException.class,
        () -> trio.chunkReadOnly().put((byte) 0),
        "the view must not alias a writable array");
  }

  @Test
  void constructorAndAccessorsStillClone() {
    byte[] chunk = CHUNK.clone();
    Trio trio = new Trio(chunk, PRIMARY.clone(), SECONDARY.clone());
    chunk[0] = 9;
    assertArrayEquals(CHUNK, trio.chunk(), "the constructor keeps its defensive copy");
  }
}
