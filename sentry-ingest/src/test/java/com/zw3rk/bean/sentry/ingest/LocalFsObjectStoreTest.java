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
package com.zw3rk.bean.sentry.ingest;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.sentry.event.RawObject;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class LocalFsObjectStoreTest {

  private static byte[] b(int v, int n) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) v);
    return out;
  }

  @Test
  void storesByContentKeyAndDedups(@TempDir Path dir) throws IOException {
    LocalFsObjectStore store = new LocalFsObjectStore(dir);
    RawObject obj = new RawObject(RawObject.Kind.BLOCK, b(0xAB, 32), b(0xCD, 200));

    assertTrue(store.put(obj), "first put stores");
    Path file = dir.resolve(obj.key());
    assertTrue(Files.exists(file), "written at content key " + obj.key());
    assertArrayEquals(b(0xCD, 200), Files.readAllBytes(file));

    assertFalse(store.put(obj), "second put is a dedup no-op");
  }
}
