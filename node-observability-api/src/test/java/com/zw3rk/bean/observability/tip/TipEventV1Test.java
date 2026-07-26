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
package com.zw3rk.bean.observability.tip;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

final class TipEventV1Test {

  @Test
  void schemaAndPayloadAreVersionedAndImmutable() {
    byte[] source = {1, 2, 3};
    TipEventV1 event = new TipEventV1(11, 22, source, 33);
    source[0] = 9;
    byte[] returned = event.hash();
    returned[1] = 9;

    assertEquals("cardano-bean.tip-event.v1", TipEventV1.SCHEMA);
    assertEquals(11, event.slot());
    assertEquals(22, event.blockNo());
    assertArrayEquals(new byte[] {1, 2, 3}, event.hash());
    assertEquals(33, event.adoptedAtMillis());
  }
}
