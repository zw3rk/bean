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
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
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

  // Real Preview 131742700/tables entry 1 (273 bytes): tag 4, coin 1926570, rep = 1 policy
  // (7c83...382d) x 1 asset (header 0x12: "USDC", 4-byte qty 780469337), 196-byte inline datum.
  private static final String ENTRY1 =
      "041d704ab17afc9a19a4f06b6fe229f9501e727d3968bff03acb1a8f86acf501f5cb2a27017c833f1eb9b70c2e700d028e0ee28d421edad2af4222061be525382d01125904852e555344438144d8799fd8799f581c7c833f1eb9b70c2e700d028e0ee28d421edad2af4222061be525382d4455534443ffd8799f4040ffd8799f581c7c833f1eb9b70c2e700d028e0ee28d421edad2af4222061be525382d514144415f555344435f4944454e54495459ff1903e31b0011460f3a1407cd1b002386f26fc10000581cbfd59e8bb9d6448f58f46c34379ad913989ecfd6413d3da40d016d72d8799f581c473cae93b0651c74e06e5506cf55f1821514c6bbfc7e42556e2bae31ff1a2e8504591a002f131bff";

  private static LedgerSnapshotReader.Limits generous() {
    return new LedgerSnapshotReader.Limits(
        1 << 20, 1 << 20, 100, 1 << 16, 1 << 16, 100, 1 << 16, 1 << 16);
  }

  @Test
  void v3TablesEntryDecodesThroughTheStrictFacade() {
    byte[] memPack = HexFormat.of().parseHex(ENTRY1);
    LedgerSnapshotReader.Output output =
        LedgerSnapshotCodec.decodeOutput(memPack, 0, generous(), true);
    assertEquals(1_926_570, output.lovelace());
    assertArrayEquals(
        HexFormat.of().parseHex("704ab17afc9a19a4f06b6fe229f9501e727d3968bff03acb1a8f86acf5"),
        output.address());
    assertEquals(1, output.assets().size());
    LedgerSnapshotReader.Asset asset = output.assets().get(0);
    assertArrayEquals(
        HexFormat.of().parseHex("7c833f1eb9b70c2e700d028e0ee28d421edad2af4222061be525382d"),
        asset.policyId());
    assertArrayEquals("USDC".getBytes(StandardCharsets.US_ASCII), asset.assetName());
    assertEquals(BigInteger.valueOf(780_469_337), asset.quantity());
    LedgerSnapshotReader.InlineDatum datum =
        assertInstanceOf(LedgerSnapshotReader.InlineDatum.class, output.datum());
    assertEquals(196, datum.cbor().length);
    // The legacy flat-rep reading of the same bytes is refused, never silently misread.
    assertThrows(
        LedgerSnapshotCodec.DecodeException.class,
        () -> LedgerSnapshotCodec.decodeOutput(memPack, 0, generous(), false));
  }

  @Test
  void v1AndV2WrappedShelleyHeaderStillDecode() {
    assertHeader(state(1, false, 2));
    assertHeader(state(2, false, 2));
  }
}
