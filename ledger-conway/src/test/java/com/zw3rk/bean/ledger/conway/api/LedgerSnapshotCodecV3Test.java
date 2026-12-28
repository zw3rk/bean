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
package com.zw3rk.bean.ledger.conway.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/** Snapshot encoding v3 through the strict {@code LedgerSnapshotCodec} header decoder. */
final class LedgerSnapshotCodecV3Test {

  private static final long TIP_SLOT = 131_742_700L;

  private static byte[] filled(int value, int length) {
    byte[] bytes = new byte[length];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }

  private static byte[] state(long version, boolean bareShelley, long payloadArity) {
    byte[] pparams =
        new CborWriter().writeArrayHeader(2).writeUInt(44).writeUInt(155_381).toByteArray();
    CborWriter ledger = new CborWriter();
    ledger.writeArrayHeader(1).writeArrayHeader(2).writeArrayHeader(3);
    ledger.writeUInt(0).writeUInt(0).writeUInt(0);
    if (!bareShelley) {
      ledger.writeArrayHeader(2).writeUInt(2).writeArrayHeader(2).writeUInt(0);
    } else {
      ledger.writeArrayHeader(3).writeUInt(0); // bare shelley=[tip, NES, transition]
    }
    if (bareShelley) {
      ledger.writeArrayHeader(5).writeUInt(TIP_SLOT); // v3 NES[0] = slot
    } else {
      ledger.writeArrayHeader(4);
    }
    ledger
        .writeUInt(0)
        .writeUInt(0)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeArrayHeader(4)
        .writeMapHeader(0)
        .writeUInt(0)
        .writeUInt(0)
        .writeArrayHeader(4)
        .writeUInt(0)
        .writeUInt(0)
        .writeUInt(0)
        .writeEncoded(pparams);
    if (bareShelley) {
      ledger.writeArrayHeader(0);
    }
    CborWriter tip =
        new CborWriter()
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeUInt(6)
            .writeArrayHeader(3)
            .writeUInt(131_742_700L)
            .writeBytes(filled(0xAB, 32))
            .writeUInt(5_002_408L);
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(version).writeArrayHeader(payloadArity);
    w.writeEncoded(ledger.toByteArray());
    w.writeArrayHeader(1).writeEncoded(tip.toByteArray());
    if (payloadArity == 3) {
      w.writeUInt(0);
    }
    return w.toByteArray();
  }

  private static void assertHeader(byte[] state) {
    LedgerSnapshotReader.Header header = LedgerSnapshotCodec.decodeHeader(state);
    LedgerSnapshotReader.At at = assertInstanceOf(LedgerSnapshotReader.At.class, header.frontier());
    assertEquals(131_742_700L, at.slot());
    assertEquals(5_002_408L, at.blockNo());
    assertArrayEquals(filled(0xAB, 32), at.hash());
    byte[] expectedPparams =
        new CborWriter().writeArrayHeader(2).writeUInt(44).writeUInt(155_381).toByteArray();
    assertArrayEquals(expectedPparams, header.rawProtocolParametersCbor());
  }

  @Test
  void v3BareShelleyHeaderDecodes() {
    assertHeader(state(3, true, 3));
    assertHeader(state(3, true, 2));
  }

  @Test
  void v1AndV2WrappedShelleyHeaderStillDecode() {
    assertHeader(state(1, false, 2));
    assertHeader(state(2, false, 2));
  }
}
