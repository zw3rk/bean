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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * DEBUG-EPOCHSTATE gate 10 (R1): {@link SnapshotGovStateLoader#decodePrevPParams} reads the
 * previous-epoch protocol parameters ({@code ConwayGovState} idx 4) as their verbatim array
 * bytes. Absent (short gov state), null, or unreadable-as-a-count (indefinite length) contributes
 * nothing — the caller then holds no previous parameters, never a guess.
 */
final class SnapshotGovStatePrevPParamsTest {

  private static final byte[] PREV =
      new CborWriter().writeArrayHeader(1).writeUInt(7).toByteArray();
  private static final byte[] CUR =
      new CborWriter().writeArrayHeader(1).writeUInt(9).toByteArray();

  /** A 7-field gov state with {@code prev} as field 4 (cur at field 3 is {@link #CUR}). */
  private static byte[] govState(byte[] prevField) {
    CborWriter w = new CborWriter().writeArrayHeader(7);
    w.writeArrayHeader(0); // proposals
    w.writeArrayHeader(0); // committee
    w.writeArrayHeader(0); // constitution
    w.writeEncoded(CUR); // curPParams
    return concat(w.toByteArray(), prevField);
  }

  private static byte[] concat(byte[] head, byte[] tail) {
    byte[] out = Arrays.copyOf(head, head.length + tail.length);
    System.arraycopy(tail, 0, out, head.length, tail.length);
    return out;
  }

  /**
   * (+) field 4 is captured verbatim. Passes before and after the R1 holder lands; pins the
   * decoder the holder seeds from.
   */
  @Test
  void fieldFourIsCapturedVerbatim() {
    Optional<byte[]> prev =
        SnapshotGovStateLoader.decodePrevPParams(govState(PREV));
    assertArrayEquals(PREV, prev.orElseThrow(), "verbatim field-4 bytes");
  }

  /**
   * (+) a 4-field gov state (no prevPParams field) contributes nothing. Passes before and after.
   */
  @Test
  void aShortGovStateContributesNothing() {
    CborWriter w = new CborWriter().writeArrayHeader(4);
    w.writeArrayHeader(0);
    w.writeArrayHeader(0);
    w.writeArrayHeader(0);
    w.writeEncoded(CUR);
    assertTrue(
        SnapshotGovStateLoader.decodePrevPParams(w.toByteArray()).isEmpty(),
        "no field 4: no previous parameters");
  }

  /**
   * (-) a null field 4 contributes nothing. Before the decoder exists this fails to compile;
   * after, it passes.
   */
  @Test
  void aNullFieldContributesNothing() {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(7);
    w.writeArrayHeader(0);
    w.writeArrayHeader(0);
    w.writeArrayHeader(0);
    w.writeEncoded(CUR);
    w.writeNull();
    assertTrue(
        SnapshotGovStateLoader.decodePrevPParams(w.toByteArray()).isEmpty(),
        "null field 4: no previous parameters");
  }
}
