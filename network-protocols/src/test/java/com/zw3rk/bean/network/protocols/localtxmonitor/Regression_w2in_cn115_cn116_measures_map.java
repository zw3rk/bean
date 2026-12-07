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
package com.zw3rk.bean.network.protocols.localtxmonitor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.lang.foreign.MemorySegment;
import org.junit.jupiter.api.Test;

/**
 * CN115: ReplyGetMeasures decodes its map with the reference's definite-only {@code
 * CBOR.decodeMapLen}. CN116: the map is a {@code Map.fromList}, so a repeated key keeps the last
 * value.
 */
final class Regression_w2in_cn115_cn116_measures_map {

  private static LocalTxMonitorMessage decode(byte[] wire) {
    return LocalTxMonitor.decode(new CborReader(MemorySegment.ofArray(wire)));
  }

  private static CborWriter head() {
    return new CborWriter().writeArrayHeader(3).writeUInt(12).writeUInt(5);
  }

  @Test
  void indefiniteMeasuresMapIsRefused() {
    // CN115 (-)
    byte[] wire =
        head()
            .beginIndefiniteMap()
            .writeText("a")
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeUInt(2)
            .writeBreak()
            .toByteArray();
    assertThrows(ProtocolException.class, () -> decode(wire));
  }

  @Test
  void definiteMeasuresMapStillDecodes() {
    // CN115 (+)
    byte[] wire =
        head().writeMapHeader(1).writeText("a").writeArrayHeader(2).writeUInt(1).writeUInt(2)
            .toByteArray();
    var reply = (LocalTxMonitorMessage.ReplyGetMeasures) decode(wire);
    assertEquals(1, reply.measures().size());
    assertEquals(new LocalTxMonitorMessage.Measure("a", 1, 2), reply.measures().get(0));
  }

  @Test
  void duplicateKeyKeepsTheLastValue() {
    // CN116: {"a"=>[1,2], "a"=>[3,4]} is one last-wins entry, as Map.fromList.
    byte[] wire =
        head()
            .writeMapHeader(2)
            .writeText("a")
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeUInt(2)
            .writeText("a")
            .writeArrayHeader(2)
            .writeUInt(3)
            .writeUInt(4)
            .toByteArray();
    var reply = (LocalTxMonitorMessage.ReplyGetMeasures) decode(wire);
    assertEquals(1, reply.measures().size());
    assertEquals(new LocalTxMonitorMessage.Measure("a", 3, 4), reply.measures().get(0));
  }

  @Test
  void measuresMapAtTheCapDecodesAndBeyondItIsRefused() {
    // AD114 (+): exactly MAX_MEASURES entries decode; (-)/regression: one more is refused.
    for (int count : new int[] {LocalTxMonitor.MAX_MEASURES, LocalTxMonitor.MAX_MEASURES + 1}) {
      CborWriter w = head().writeMapHeader(count);
      for (int i = 0; i < count; i++) {
        w.writeText("m" + i).writeArrayHeader(2).writeUInt(1).writeUInt(2);
      }
      byte[] wire = w.toByteArray();
      if (count <= LocalTxMonitor.MAX_MEASURES) {
        assertEquals(count, ((LocalTxMonitorMessage.ReplyGetMeasures) decode(wire)).measures().size());
      } else {
        assertThrows(ProtocolException.class, () -> decode(wire));
      }
    }
  }
}
