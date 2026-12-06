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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.MemorySegment;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * AD81: update key 53 ({@code perasBootstrapRound}, W42+) is a {@code nullable(UINT)} on the wire
 * but a {@code StrictMaybe} ({@code [] / [x]}) in the served array; enacting must convert it.
 */
final class EnactPerasBootstrapRoundTest {

  private static final int SLOT = 50; // key 53 - 3

  @BeforeEach
  @AfterEach
  void clean() {
    LeiosPrototype.resetForTesting();
    Enact.resetSkipStateForTesting();
    Enact.resetFollowersForTesting();
  }

  private static byte[] served(byte[] slot) {
    CborWriter w = new CborWriter().writeArrayHeader(54);
    for (int i = 0; i < 54; i++) {
      if (i == SLOT) {
        w.writeEncoded(slot);
      } else {
        w.writeUInt(i);
      }
    }
    return w.toByteArray();
  }

  private static byte[] update(boolean isNull, long value) {
    CborWriter w = new CborWriter().writeMapHeader(1).writeUInt(53);
    if (isNull) {
      w.writeNull();
    } else {
      w.writeUInt(value);
    }
    return w.toByteArray();
  }

  private static byte[] slotOf(byte[] arr) {
    CborReader r = new CborReader(MemorySegment.ofArray(arr));
    r.readArrayHeader();
    for (int i = 0; i < SLOT; i++) {
      r.skipValue();
    }
    byte[] raw = r.readRawItem().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
    return raw;
  }

  /** (+) A uint update lands as the StrictMaybe {@code [x]} (AD81). */
  @Test
  void uintUpdateIsWrappedAsSJust() {
    LeiosPrototype.arm(LeiosPrototype.W42);
    byte[] out = Enact.applyParameterChange(served(new byte[] {(byte) 0x80}), update(false, 7));
    assertArrayEquals(new byte[] {(byte) 0x81, 0x07}, slotOf(out));
  }

  /** (-) A null update lands as {@code []}, not a bare null the strictMaybe reader cannot decode. */
  @Test
  void nullUpdateBecomesSNothing() {
    LeiosPrototype.arm(LeiosPrototype.W42);
    byte[] out = Enact.applyParameterChange(served(new byte[] {(byte) 0x81, 0x09}), update(true, 0));
    assertArrayEquals(new byte[] {(byte) 0x80}, slotOf(out));
  }

  /** (regression AD81) The result re-applies: the slot stays a one-element/empty array. */
  @Test
  void enactedSlotSurvivesASecondUpdate() {
    LeiosPrototype.arm(LeiosPrototype.W42);
    byte[] once = Enact.applyParameterChange(served(new byte[] {(byte) 0x80}), update(false, 300));
    byte[] twice = Enact.applyParameterChange(once, update(true, 0));
    assertArrayEquals(new byte[] {(byte) 0x81, 0x19, 0x01, 0x2c}, slotOf(once));
    assertArrayEquals(new byte[] {(byte) 0x80}, slotOf(twice));
  }
}
