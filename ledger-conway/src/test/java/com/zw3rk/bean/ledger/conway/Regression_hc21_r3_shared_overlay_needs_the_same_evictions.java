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

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * HC21 review 3, R3-3: F6 shared one merged overlay between every pin at a base with no capture of
 * its own, but builds it from one pin's evicted layers. A rollback deeper than the journal (not
 * reachable under the k-bound on a node) rebases two pins held below the journal onto one base
 * while their evicted layers differ, so one of them read the other's state. A pin now shares only
 * while its evicted layers are the same frames'. The reviewer's {@code Hc21R3LedgerProbe} shape.
 */
final class Regression_hc21_r3_shared_overlay_needs_the_same_evictions {

  private static final int ACCOUNTS = 20;

  /** (−) Two pins held below a 4-frame journal, then a rollback deeper than the journal. */
  @Test
  void twoPinsRebasedOntoOneBaseWithDifferentEvictionsKeepTheirOwnStates() {
    LedgerState s = new LedgerState();
    s.enableJournal(4);
    List<Object> atTen = registerBlock(s, 10, 0);
    List<Object> atEleven = registerBlock(s, 11, 1);
    LedgerState.Pin ten = s.pinAt(point(10)).orElseThrow();
    LedgerState.Pin eleven = s.pinAt(point(11)).orElseThrow();
    for (int slot = 12; slot <= 20; slot++) {
      registerBlock(s, slot, slot);
    }
    assertEquals(atTen, fingerprint(s.viewOf(ten)), "before: ten");
    assertEquals(atEleven, fingerprint(s.viewOf(eleven)), "before: eleven");

    s.rollbackTo(point(5)); // deeper than the journal: both pins are rebased onto 5

    assertEquals(atTen, fingerprint(s.viewOf(ten)), "ten keeps its point");
    assertEquals(atEleven, fingerprint(s.viewOf(eleven)), "eleven keeps its point");
    assertEquals(atTen, fingerprint(s.viewOf(ten)), "and again, after eleven's view");
    s.releasePin(ten);
    s.releasePin(eleven);
  }

  /** (+) Pins at one point that saw the same evictions still share after the journal moved. */
  @Test
  void pinsWithTheSameEvictionsStillShare() {
    LedgerState s = new LedgerState();
    s.enableJournal(4);
    List<Object> atTen = registerBlock(s, 10, 0);
    LedgerState.Pin a = s.pinAt(point(10)).orElseThrow();
    LedgerState.Pin b = s.pinAt(point(10)).orElseThrow();
    for (int slot = 11; slot <= 20; slot++) {
      registerBlock(s, slot, slot);
    }
    assertEquals(atTen, fingerprint(s.viewOf(a)));
    long one = s.pinOverlayEntries();
    assertEquals(atTen, fingerprint(s.viewOf(b)));
    if (!LedgerState.pinSelfCheck) {
      assertEquals(one, s.pinOverlayEntries(), "one overlay for both, after six evictions");
    }
    s.releasePin(a);
    s.releasePin(b);
  }

  // ---- fixture ---------------------------------------------------------------------------------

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
