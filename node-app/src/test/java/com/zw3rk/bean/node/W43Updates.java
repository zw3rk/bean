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

import com.zw3rk.bean.cbor.CborWriter;

/** Synthetic {@code protocol_param_update} maps for the W43 graduation steps. */
final class W43Updates {

  private W43Updates() {}

  /**
   * A {@code protocol_param_update} map from alternating keys and values; a value is a {@code Long}
   * or a {@code long[]} of two (an {@code ExUnits} record).
   */
  static byte[] update(Object... keyValue) {
    CborWriter w = new CborWriter().writeMapHeader(keyValue.length / 2);
    for (int i = 0; i < keyValue.length; i += 2) {
      w.writeUInt(((Number) keyValue[i]).longValue());
      if (keyValue[i + 1] instanceof long[] pair) {
        w.writeArrayHeader(2).writeUInt(pair[0]).writeUInt(pair[1]);
      } else {
        w.writeUInt(((Number) keyValue[i + 1]).longValue());
      }
    }
    return w.toByteArray();
  }
}
