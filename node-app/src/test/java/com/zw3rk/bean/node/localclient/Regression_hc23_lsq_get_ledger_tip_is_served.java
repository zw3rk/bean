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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.era.Era;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * HC23 (the part served here): {@code GetLedgerTip} ({@code [0]}) is answered with the served
 * ledger's tip point.
 *
 * <p>Upstream ({@code ouroboros-consensus 0ce94ef21}): {@code (1, 0) -> GetLedgerTip} ({@code
 * Shelley/Ledger/Query.hs:943}), answered with the ledger state's tip and encoded as {@code
 * encodePoint} ({@code :1007}): {@code []} at origin, {@code [slot, hash]} otherwise. bean serves
 * one ledger, the one at the (acquired) chain tip, so it is that tip's point.
 */
final class Regression_hc23_lsq_get_ledger_tip_is_served {

  private static final byte[] GET_LEDGER_TIP =
      HexFormat.ofDelimiter(" ").parseHex("82 00 82 00 82 06 81 00");

  /** (−) A synced node answers its tip point in the current-era envelope. */
  @Test
  void minus_getLedgerTipAnswersTheTipPoint() {
    byte[] hash = new byte[32];
    Arrays.fill(hash, (byte) 0x5a);
    NodeQueryState synced =
        new NodeQueryState() {
          @Override
          public Optional<Tip> tip() {
            return Optional.of(new Tip(Point.at(1234, hash), 9));
          }
        };
    byte[] expected =
        new CborWriter()
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeUInt(1234)
            .writeBytes(hash)
            .toByteArray();
    assertArrayEquals(
        expected, new LocalStateQueryDispatcher(2, synced, () -> Era.CONWAY).answer(GET_LEDGER_TIP));
  }

  /** (+) At origin the point is the empty list. */
  @Test
  void plus_atOriginTheLedgerTipIsTheGenesisPoint() {
    assertArrayEquals(
        new byte[] {(byte) 0x81, (byte) 0x80},
        new LocalStateQueryDispatcher(2).answer(GET_LEDGER_TIP));
  }

  /** (−) The query takes no argument. */
  @Test
  void minus_getLedgerTipWithAnArgumentIsRejected() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new LocalStateQueryDispatcher(2)
                .answer(HexFormat.ofDelimiter(" ").parseHex("82 00 82 00 82 06 82 00 00")));
  }
}
