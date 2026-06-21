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
package com.zw3rk.bean.index.anchor;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@link FsBlobStore}: writes a blob content-addressed under the root, and is idempotent. */
final class FsBlobStoreTest {

  @Test
  void storesContentAddressedAndIsIdempotent(@TempDir Path dir) throws Exception {
    FsBlobStore store = new FsBlobStore(dir);
    byte[] content = "pool metadata".getBytes(StandardCharsets.UTF_8);
    String key = "raw/preview/meta/abcd1234";

    store.put(key, content);
    Path written = dir.resolve(key);
    assertTrue(Files.exists(written), "blob written at the content-addressed key");
    assertArrayEquals(content, Files.readAllBytes(written));

    // Idempotent: re-storing the same key is a no-op (no exception, bytes unchanged).
    store.put(key, content);
    assertArrayEquals(content, Files.readAllBytes(written));
  }
}
