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

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import org.junit.jupiter.api.Test;

/** AD23: {@link ParamCbor#show} names a non-ratio tag and skips its payload. */
final class ParamCborTest {

  /** (-) {@code [tag(2, h'0102'), 1]} renders two elements, not three. */
  @Test
  void ad23ATaggedPayloadIsNotAPhantomSibling() {
    byte[] item =
        new CborWriter()
            .writeArrayHeader(2)
            .writeTag(2)
            .writeBytes(new byte[] {1, 2})
            .writeUInt(1)
            .toByteArray();
    assertEquals("[tag2,1]", ParamCbor.show(item));
  }

  /** (-) A tag-30 array of the wrong arity names the tag and skips its items. */
  @Test
  void ad23ATag30OfTheWrongArityIsSkippedWhole() {
    byte[] item =
        new CborWriter()
            .writeArrayHeader(2)
            .writeTag(30)
            .writeArrayHeader(3)
            .writeUInt(1)
            .writeUInt(2)
            .writeUInt(3)
            .writeUInt(9)
            .toByteArray();
    assertEquals("[tag30,9]", ParamCbor.show(item));
  }

  /** (+, regression) A rational and plain numbers render as before. */
  @Test
  void ad23RatiosAndNumbersAreUnchanged() {
    byte[] item =
        new CborWriter()
            .writeArrayHeader(2)
            .writeTag(30)
            .writeArrayHeader(2)
            .writeUInt(3)
            .writeUInt(10)
            .writeUInt(7)
            .toByteArray();
    assertEquals("[3/10,7]", ParamCbor.show(item));
  }
}
