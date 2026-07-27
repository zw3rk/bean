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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.Match.DatumRef;
import com.zw3rk.bean.index.Match.Spend;
import com.zw3rk.bean.kalxas.model.MultiAsset;
import org.junit.jupiter.api.Test;

/** Positive + negative coverage for {@link Match}, {@link DatumRef}, {@link Spend} (rules 4/8). */
final class MatchTest {

  private static Match unspentAdaOutput() {
    return Match.created(
        new OutputRef(Fixtures.txId(0x11), 0),
        2,
        Fixtures.baseAddress(0x01, 0x02),
        1_000_000L,
        MultiAsset.EMPTY,
        DatumRef.NONE,
        null,
        Fixtures.point(100, 0xAA));
  }

  // ---- Match -----------------------------------------------------------------------------------

  @Test
  void createdOutputIsUnspent() {
    Match m = unspentAdaOutput();
    assertTrue(m.isUnspent());
    assertTrue(m.spent().isEmpty());
    assertFalse(m.hasReferenceScript());
    assertEquals(DatumRef.NONE, m.datum());
    assertArrayEquals(Fixtures.baseAddress(0x01, 0x02), m.address());
  }

  @Test
  void withSpendCompletesLifecycle() {
    Match m = unspentAdaOutput();
    Spend spend = new Spend(Fixtures.point(200, 0xBB), Fixtures.txId(0x22), 1, null);
    Match spent = m.withSpend(spend);

    assertTrue(m.isUnspent(), "original is unchanged (immutability)");
    assertFalse(spent.isUnspent());
    assertEquals(spend, spent.spent().orElseThrow());
    assertEquals(m.ref(), spent.ref(), "identity preserved across spend");
  }

  @Test
  void doubleSpendRejected() {
    Match spent =
        unspentAdaOutput()
            .withSpend(new Spend(Fixtures.point(200, 0xBB), Fixtures.txId(0x22), 0, null));
    assertThrows(
        IllegalStateException.class,
        () -> spent.withSpend(new Spend(Fixtures.point(201, 0xCC), Fixtures.txId(0x33), 0, null)));
  }

  @Test
  void addressDefensivelyCopied() {
    byte[] addr = Fixtures.baseAddress(0x07, 0x08);
    Match m =
        Match.created(
            new OutputRef(Fixtures.txId(1), 0),
            0,
            addr,
            1L,
            MultiAsset.EMPTY,
            DatumRef.NONE,
            null,
            Fixtures.point(1, 1));
    addr[0] = 0x7F;
    assertEquals(0x00, m.address()[0], "input not aliased");
  }

  @Test
  void valueEquality() {
    assertEquals(unspentAdaOutput(), unspentAdaOutput());
    assertEquals(unspentAdaOutput().hashCode(), unspentAdaOutput().hashCode());
    Match withScript =
        Match.created(
            new OutputRef(Fixtures.txId(0x11), 0),
            2,
            Fixtures.baseAddress(0x01, 0x02),
            1_000_000L,
            MultiAsset.EMPTY,
            DatumRef.NONE,
            Fixtures.hash28(0x44),
            Fixtures.point(100, 0xAA));
    assertNotEquals(unspentAdaOutput(), withScript);
    assertTrue(withScript.hasReferenceScript());
  }

  @Test
  void rejectsBadFields() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            Match.created(
                new OutputRef(Fixtures.txId(1), 0),
                0,
                Fixtures.baseAddress(1, 2),
                -1L, // negative coin
                MultiAsset.EMPTY,
                DatumRef.NONE,
                null,
                Fixtures.point(1, 1)));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            Match.created(
                new OutputRef(Fixtures.txId(1), 0),
                0,
                Fixtures.baseAddress(1, 2),
                1L,
                MultiAsset.EMPTY,
                DatumRef.NONE,
                new byte[27], // wrong script-hash length
                Fixtures.point(1, 1)));
  }

  // ---- DatumRef --------------------------------------------------------------------------------

  @Test
  void datumRefKinds() {
    assertEquals(DatumRef.Kind.NONE, DatumRef.NONE.kind());
    assertNull(DatumRef.NONE.hash());
    assertFalse(DatumRef.NONE.hasHash());

    DatumRef byHash = DatumRef.ofHash(Fixtures.hash32(0x01));
    assertEquals(DatumRef.Kind.HASH, byHash.kind());
    assertArrayEquals(Fixtures.hash32(0x01), byHash.hash());
    assertFalse(byHash.hasInline());

    DatumRef inline = DatumRef.ofInline(Fixtures.hash32(0x02), new byte[] {(byte) 0xd8, 0x79});
    assertEquals(DatumRef.Kind.INLINE, inline.kind());
    assertTrue(inline.hasInline());
    assertArrayEquals(new byte[] {(byte) 0xd8, 0x79}, inline.inline());
    assertArrayEquals(Fixtures.hash32(0x02), inline.hash());

    assertEquals(DatumRef.ofHash(Fixtures.hash32(0x01)), byHash);
  }

  @Test
  void datumRefRejectsMalformed() {
    assertThrows(IllegalArgumentException.class, () -> DatumRef.ofHash(new byte[31]));
    assertThrows(NullPointerException.class, () -> DatumRef.ofInline(Fixtures.hash32(1), null));
    assertThrows(
        IllegalArgumentException.class,
        () -> new DatumRef(DatumRef.Kind.NONE, Fixtures.hash32(1), null));
  }

  // ---- Spend -----------------------------------------------------------------------------------

  @Test
  void spendCarriesRedeemerOptionally() {
    Spend noRedeemer = new Spend(Fixtures.point(5, 1), Fixtures.txId(2), 0, null);
    assertFalse(noRedeemer.hasRedeemer());
    assertNull(noRedeemer.redeemer());

    byte[] r = {0x00};
    Spend withRedeemer = new Spend(Fixtures.point(5, 1), Fixtures.txId(2), 0, r);
    r[0] = 0x7F;
    assertTrue(withRedeemer.hasRedeemer());
    assertArrayEquals(new byte[] {0x00}, withRedeemer.redeemer(), "redeemer copied in");
    assertEquals(noRedeemer, new Spend(Fixtures.point(5, 1), Fixtures.txId(2), 0, null));
  }

  @Test
  void spendRejectsBadFields() {
    assertThrows(
        IllegalArgumentException.class,
        () -> new Spend(Fixtures.point(1, 1), new byte[31], 0, null));
    assertThrows(
        IllegalArgumentException.class,
        () -> new Spend(Fixtures.point(1, 1), Fixtures.txId(1), -1, null));
  }
}
