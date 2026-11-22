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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * HC21 F8.4 (HARDEN review 2026-11-21): {@link LedgerState#rollbackTo} named the journal's anchor
 * after the rollback target whenever the history emptied. Undoing every frame leaves the state at
 * the oldest undone frame's parent; for a target below the old anchor (deeper than the journal,
 * which the k-bound keeps from happening) the anchor was labelled with a point the state is not at,
 * and a past-point acquire of that point would have served the wrong state. The anchor is now the
 * point the state is at.
 */
final class Regression_hc21_f8_rollback_below_the_anchor_keeps_its_label {

  /** (−) A rollback below the anchor undoes what it can and leaves the anchor's own label. */
  @Test
  void aRollbackBelowTheAnchorLeavesTheAnchorAtThePointTheStateIsAt() {
    LedgerState s = journaled();
    String atTen = fingerprint(s);
    block(s, 11, 1);
    block(s, 12, 2);

    s.rollbackTo(point(5));

    assertEquals(atTen, fingerprint(s), "every frame undone: the state is at 10");
    assertEquals(List.of(point(10)), s.retainedPoints(), "the anchor names the state's point");
    assertTrue(s.pinAt(point(5)).isEmpty(), "5 is not a point the state was ever at");
    LedgerState.Pin pin = s.pinAt(point(10)).orElseThrow();
    assertEquals(atTen, fingerprint(s.viewOf(pin)));
    s.releasePin(pin);
  }

  /** (+) A rollback onto the anchor, or onto a retained frame, keeps the journal as before. */
  @Test
  void aRollbackOntoTheAnchorOrAFrameIsUnchanged() {
    LedgerState s = journaled();
    block(s, 11, 1);
    String atEleven = fingerprint(s);
    block(s, 12, 2);

    s.rollbackTo(point(11));
    assertEquals(List.of(point(10), point(11)), s.retainedPoints());
    assertEquals(atEleven, fingerprint(s));

    s.rollbackTo(point(10));
    assertEquals(List.of(point(10)), s.retainedPoints());
  }

  // ---- fixture ---------------------------------------------------------------------------------

  private static LedgerState journaled() {
    LedgerState s = new LedgerState();
    s.enableJournal(16);
    s.seedJournalAnchor(point(10));
    return s;
  }

  private static void block(LedgerState s, long slot, int salt) {
    s.beginBlock(point(slot));
    byte[] h = new byte[28];
    h[0] = (byte) salt;
    CborWriter cert = new CborWriter().writeArrayHeader(3).writeUInt(7);
    cert.writeArrayHeader(2).writeUInt(0).writeBytes(h).writeUInt(2_000_000L);
    CborWriter body = new CborWriter().writeMapHeader(1).writeUInt(4).writeArrayHeader(1);
    body.writeEncoded(cert.toByteArray());
    s.applyStakeCerts(StakeDelegationCerts.fromTxBody(body.toByteArray()), slot, 0);
    s.commitBlock();
  }

  private static String fingerprint(LedgerState s) {
    return java.util.HexFormat.of().formatHex(LedgerStateCheckpointCodec.encode(s.snapshot()));
  }

  private static LedgerPoint point(long slot) {
    byte[] h = new byte[32];
    Arrays.fill(h, (byte) slot);
    return new LedgerPoint(slot, h);
  }
}
