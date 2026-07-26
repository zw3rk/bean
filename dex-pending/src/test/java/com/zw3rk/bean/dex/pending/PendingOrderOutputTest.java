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
package com.zw3rk.bean.dex.pending;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.MultiAsset;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Immutability vectors for the owner-neutral pending-output boundary value. */
final class PendingOrderOutputTest {

  @Test
  void constructorAndAccessorsDefensivelyCopyArrays() {
    byte[] address = new byte[] {0x71, 0x01, 0x02};
    byte[] datum = new byte[] {(byte) 0xd8, 0x79, (byte) 0x80};
    PendingOrderOutput output =
        new PendingOrderOutput(address, MultiAsset.EMPTY, 42, Optional.of(datum));

    address[0] = 0;
    datum[0] = 0;
    assertArrayEquals(new byte[] {0x71, 0x01, 0x02}, output.address());
    assertArrayEquals(
        new byte[] {(byte) 0xd8, 0x79, (byte) 0x80}, output.inlineDatum().orElseThrow());

    output.address()[1] = 0;
    output.inlineDatum().orElseThrow()[1] = 0;
    assertArrayEquals(new byte[] {0x71, 0x01, 0x02}, output.address());
    assertArrayEquals(
        new byte[] {(byte) 0xd8, 0x79, (byte) 0x80}, output.inlineDatum().orElseThrow());
    assertEquals(42, output.coin());
  }

  @Test
  void normalizesAbsentDatumAndRejectsMissingRequiredFields() {
    PendingOrderOutput output =
        new PendingOrderOutput(new byte[] {0x71}, MultiAsset.EMPTY, 1, null);

    assertEquals(Optional.empty(), output.inlineDatum());
    assertThrows(
        NullPointerException.class,
        () -> new PendingOrderOutput(null, MultiAsset.EMPTY, 1, Optional.empty()));
    assertThrows(
        NullPointerException.class,
        () -> new PendingOrderOutput(new byte[] {0x71}, null, 1, Optional.empty()));
  }

  @Test
  void detectedOrderAlsoDefensivelyCopiesItsDatum() {
    byte[] datum = new byte[] {0x01, 0x02};
    PendingDexOrder order =
        new PendingDexOrder(Dex.MINSWAP_V1, "tx", 0, MultiAsset.EMPTY, 1, Optional.of(datum));

    datum[0] = 0;
    assertArrayEquals(new byte[] {0x01, 0x02}, order.datum().orElseThrow());
    order.datum().orElseThrow()[1] = 0;
    assertArrayEquals(new byte[] {0x01, 0x02}, order.datum().orElseThrow());
  }
}
