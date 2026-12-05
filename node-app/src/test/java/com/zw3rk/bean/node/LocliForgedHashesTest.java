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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import org.junit.jupiter.api.Test;

final class LocliForgedHashesTest {

  @Test
  void evictsOldestHashAndRetainsRecentHashesAcrossDuplicateNotes() {
    LocliForgedHashes.clearForTests();
    try {
      for (int i = 0; i < LocliForgedHashes.RETENTION_LIMIT; i++) {
        LocliForgedHashes.note(hash(i));
      }
      assertTrue(LocliForgedHashes.contains(hash(0)));
      LocliForgedHashes.note(hash(0));
      LocliForgedHashes.note(hash(LocliForgedHashes.RETENTION_LIMIT));
      assertFalse(LocliForgedHashes.contains(hash(0)));
      assertTrue(LocliForgedHashes.contains(hash(1)));
      assertTrue(LocliForgedHashes.contains(hash(LocliForgedHashes.RETENTION_LIMIT)));
    } finally {
      LocliForgedHashes.clearForTests();
    }
  }

  private static byte[] hash(int value) {
    return ByteBuffer.allocate(32).putInt(value).array();
  }
}
