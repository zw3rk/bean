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
package com.zw3rk.bean.sentry.event;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Optional;
import org.junit.jupiter.api.Test;

final class BodyKeysTest {

  @Test
  void parsesStrictStoreKeysAndPublicSuffixes() {
    String id = "ab".repeat(32);

    BodyKeys.Key storeKey = BodyKeys.parseStoreKey("raw/preview/tx/" + id).orElseThrow();
    assertEquals("preview", storeKey.network());
    assertEquals("tx", storeKey.kind());
    assertEquals(id, storeKey.idHex());
    assertEquals("preview/tx/" + id, storeKey.publicSuffix());

    BodyKeys.Key publicSuffix = BodyKeys.parsePublicSuffix("preview/block/" + id).orElseThrow();
    assertEquals("raw/preview/block/" + id, publicSuffix.storeKey());
    assertEquals(Optional.of("preview/tx/" + id), BodyKeys.publicSuffixForStoreKey(storeKey.storeKey()));
  }

  @Test
  void rejectsMalformedStoreKeys() {
    for (String key :
        new String[] {
          "raw/preview/tx/abcd",
          "raw/preview/tx/" + "AB".repeat(32),
          "raw/preview/header/" + "ab".repeat(32),
          "raw/pre-view/tx/" + "ab".repeat(32),
          "preview/tx/" + "ab".repeat(32),
          "raw/preview/tx/" + "ab".repeat(32) + "/extra"
        }) {
      assertTrue(BodyKeys.parseStoreKey(key).isEmpty(), key);
      assertTrue(BodyKeys.publicSuffixForStoreKey(key).isEmpty(), key);
    }
  }
}
