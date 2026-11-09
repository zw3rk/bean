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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/**
 * ZD133: the five {@code psStakePools} row decoders drained a row's trailing fields with a
 * definite-only loop. On an indefinite-length {@code StakePoolState} row ({@code len < 0}) the loop
 * did nothing, the reader stayed inside the row, and the caller's map walk read the next field as
 * the next pool id. Each decoder must leave the reader just past the row's break.
 */
final class Regression_zd133_indefinite_stake_pool_state_row {

  private static final long SENTINEL = 99;

  /** One StakePoolState (10 fields, no BLS key) followed by {@link #SENTINEL}. */
  private static byte[] rowThenSentinel(boolean indefinite) {
    CborWriter w = new CborWriter();
    if (indefinite) {
      w.writeEncoded(new byte[] {(byte) 0x9f});
    } else {
      w.writeArrayHeader(10);
    }
    w.writeBytes(filled(28, 0x01)); // 0 spsVrf
    w.writeUInt(1); // 1 pledge
    w.writeUInt(2); // 2 cost
    w.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(2); // 3 margin
    w.writeArrayHeader(2).writeUInt(0).writeBytes(filled(28, 0x02)); // 4 reward account
    w.writeTag(258).writeArrayHeader(0); // 5 owners
    w.writeArrayHeader(0); // 6 relays
    w.writeNull(); // 7 metadata: SNothing
    w.writeUInt(500_000_000L); // 8 deposit
    w.writeArrayHeader(0); // 9 future params
    if (indefinite) {
      w.writeEncoded(new byte[] {(byte) 0xff});
    }
    w.writeUInt(SENTINEL);
    return w.toByteArray();
  }

  private static void assertLeavesReaderPastTheRow(Consumer<CborReader> decoder) {
    for (boolean indefinite : new boolean[] {false, true}) {
      CborReader r = new CborReader(MemorySegment.ofArray(rowThenSentinel(indefinite)));
      decoder.accept(r);
      String shape = indefinite ? "indefinite" : "definite";
      assertEquals(SENTINEL, r.readUInt(), shape + " row: reader past it");
    }
  }

  @Test
  void stakePoolStateVrfConsumesTheWholeRow() {
    assertLeavesReaderPastTheRow(SnapshotLoader::stakePoolStateVrf);
  }

  @Test
  void stakePoolStateMetadataConsumesTheWholeRow() {
    assertLeavesReaderPastTheRow(SnapshotLoader::stakePoolStateMetadata);
  }

  @Test
  void stakePoolStateRelaysConsumesTheWholeRow() {
    assertLeavesReaderPastTheRow(SnapshotLoader::stakePoolStateRelays);
  }

  @Test
  void stakePoolStateRawWireConsumesTheWholeRow() {
    assertLeavesReaderPastTheRow(SnapshotLoader::stakePoolStateRawWire);
  }

  @Test
  void readStakePoolStateParamsConsumesTheWholeRow() {
    assertLeavesReaderPastTheRow(SnapshotLoader::readStakePoolStateParams);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
