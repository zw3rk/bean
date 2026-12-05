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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * HC21 F6 (HARDEN review 2026-11-21): every pin built a private merged copy of every prior above
 * its point ({@code Pin.combined}), so N clients acquiring the same point after a mainnet boundary
 * held N copies of the ~1.3 M boundary priors. The pins at one base with nothing captured of their
 * own (no orphaning rollback) read the same state, so they share one merged overlay; an orphaned
 * pin, whose view also needs its captured values, keeps its own. Counted by {@link
 * LedgerState#pinOverlayEntries} ({@code bean_lsq_ledger_pin_overlay_entries}).
 */
final class Regression_hc21_f6_pins_share_the_merged_overlay {

  private static final int ACCOUNTS = 200;

  /** (−) Three pins at one point read through one merged overlay, not three copies. */
  @Test
  void pinsAtOnePointShareOneMergedOverlay() {
    LedgerState s = journaled();
    List<Object> atTen = registerBlock(s, 10, 0);
    registerBlock(s, 11, 1);
    registerBlock(s, 12, 2);

    LedgerState.Pin first = s.pinAt(point(10)).orElseThrow();
    assertEquals(atTen, fingerprint(s.viewOf(first)));
    long one = s.pinOverlayEntries();
    countable(
        () ->
            assertTrue(
                one >= 2 * ACCOUNTS, "fixture: the overlay copies the two blocks' priors: " + one));

    List<LedgerState.Pin> more = new ArrayList<>();
    for (int i = 0; i < 2; i++) {
      LedgerState.Pin p = s.pinAt(point(10)).orElseThrow();
      assertEquals(atTen, fingerprint(s.viewOf(p)), "each view is the state at 10");
      more.add(p);
    }
    countable(
        () -> assertEquals(one, s.pinOverlayEntries(), "three pins at 10 hold one merged overlay"));

    registerBlock(s, 13, 3); // the shared overlay grows once for all of them
    assertEquals(atTen, fingerprint(s.viewOf(first)));
    long grown = s.pinOverlayEntries();
    for (LedgerState.Pin p : more) {
      assertEquals(atTen, fingerprint(s.viewOf(p)));
    }
    countable(() -> assertTrue(grown > one, "the new block's priors are merged under it"));
    countable(() -> assertEquals(grown, s.pinOverlayEntries(), "and still once"));

    s.releasePin(first);
    s.releasePin(more.get(0));
    assertEquals(atTen, fingerprint(s.viewOf(more.get(1))), "the last user still reads it");
    s.releasePin(more.get(1));
    countable(() -> assertEquals(0, s.pinOverlayEntries(), "released with its last user"));
  }

  /** (+) Pins at different points read different overlays; each point's view stays exact. */
  @Test
  void pinsAtDifferentPointsKeepTheirOwnOverlays() {
    LedgerState s = journaled();
    List<Object> atTen = registerBlock(s, 10, 0);
    List<Object> atEleven = registerBlock(s, 11, 1);
    registerBlock(s, 12, 2);

    LedgerState.Pin ten = s.pinAt(point(10)).orElseThrow();
    LedgerState.Pin eleven = s.pinAt(point(11)).orElseThrow();
    LedgerState.Pin tenAgain = s.pinAt(point(10)).orElseThrow();

    assertEquals(atTen, fingerprint(s.viewOf(ten)));
    assertEquals(atEleven, fingerprint(s.viewOf(eleven)));
    assertEquals(atTen, fingerprint(s.viewOf(tenAgain)));
    s.releasePin(ten);
    s.releasePin(eleven);
    s.releasePin(tenAgain);
    countable(() -> assertEquals(0, s.pinOverlayEntries()));
  }

  /**
   * (+) A rollback that orphans one pin's point gives that pin values of its own: it stops sharing,
   * and the pin left at the surviving point keeps reading its own state.
   */
  @Test
  void anOrphanedPinStopsSharingAndBothViewsStayExact() {
    LedgerState s = journaled();
    registerBlock(s, 10, 0);
    List<Object> atEleven = registerBlock(s, 11, 1);
    List<Object> atTwelve = registerBlock(s, 12, 2);

    LedgerState.Pin survivor = s.pinAt(point(11)).orElseThrow();
    LedgerState.Pin orphan = s.pinAt(point(12)).orElseThrow();
    LedgerState.Pin twin = s.pinAt(point(11)).orElseThrow();
    assertEquals(atEleven, fingerprint(s.viewOf(survivor)));
    assertEquals(atTwelve, fingerprint(s.viewOf(orphan)));
    assertEquals(atEleven, fingerprint(s.viewOf(twin)));

    s.rollbackTo(point(11)); // 12 is orphaned; its pin's base becomes 11, with values of its own
    registerBlock(s, 13, 7);

    assertEquals(atTwelve, fingerprint(s.viewOf(orphan)), "the orphaned pin keeps its point");
    assertEquals(atEleven, fingerprint(s.viewOf(survivor)), "the surviving pin keeps its point");
    assertEquals(atEleven, fingerprint(s.viewOf(twin)));
    s.releasePin(orphan);
    s.releasePin(survivor);
    s.releasePin(twin);
    countable(() -> assertEquals(0, s.pinOverlayEntries()));
  }

  // ---- fixture ---------------------------------------------------------------------------------

  /**
   * An assertion on {@link LedgerState#pinOverlayEntries}, which counts every pin of the state:
   * under the HC21 pin self-check ({@code Regression_hc21_every_undo_site_keeps_a_typed_prior}
   * reruns this class with it on) the check's own diagnostic pins are counted too, so only the
   * views are asserted there.
   */
  private static void countable(Runnable assertion) {
    if (!LedgerState.pinSelfCheck) {
      assertion.run();
    }
  }

  private static LedgerState journaled() {
    LedgerState s = new LedgerState();
    s.enableJournal(16);
    return s;
  }

  /** A block registering {@link #ACCOUNTS} fresh stake credentials (salt picks which ones). */
  private static List<Object> registerBlock(LedgerState s, long slot, int salt) {
    s.beginBlock(point(slot));
    byte[][] certs = new byte[ACCOUNTS][];
    for (int i = 0; i < ACCOUNTS; i++) {
      certs[i] = regCert(key(salt, i), 2_000_000L);
    }
    s.applyStakeCerts(certs(certs), slot, 0);
    s.commitBlock();
    return fingerprint(s);
  }

  private static List<Object> fingerprint(LedgerState s) {
    return List.of(
        java.util.HexFormat.of().formatHex(LedgerStateCheckpointCodec.encode(s.snapshot())),
        Map.copyOf(s.incrementalStakeByCredential()));
  }

  private static LedgerPoint point(long slot) {
    byte[] h = new byte[32];
    Arrays.fill(h, (byte) slot);
    return new LedgerPoint(slot, h);
  }

  private static Credential key(int salt, int i) {
    byte[] h = new byte[28];
    h[0] = (byte) salt;
    h[1] = (byte) (i >>> 8);
    h[2] = (byte) i;
    return Credential.keyHash(h);
  }

  private static byte[] regCert(Credential c, long deposit) {
    CborWriter w = new CborWriter().writeArrayHeader(3).writeUInt(7);
    w.writeArrayHeader(2).writeUInt(c.isScript() ? 1 : 0).writeBytes(c.hash());
    return w.writeUInt(deposit).toByteArray();
  }

  private static StakeDelegationCerts.TxStakeCerts certs(byte[]... certs) {
    CborWriter w = new CborWriter().writeMapHeader(1).writeUInt(4).writeArrayHeader(certs.length);
    for (byte[] c : certs) {
      w.writeEncoded(c);
    }
    return StakeDelegationCerts.fromTxBody(w.toByteArray());
  }
}
