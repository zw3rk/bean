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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.MemorySegment;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The skipped-update-key diagnostics ({@link Enact#skippedUpdateKeyCount}, {@link
 * Enact#skippedKeyMessage}) and the W42 update keys 49..56 on a short array.
 *
 * <p>Epoch 24 of the live magic-164 node applied ONE enacted update (keys 45, 46) in six passes
 * against a 31-entry array: 12 identical WARNING lines and a counter of 12 for two skipped keys,
 * and a message claiming bean's parameters differed from the network's although {@code
 * LeiosParamsSchedule} had followed the change. Distinct skips are now reported and counted once.
 */
final class EnactSkippedKeysTest {

  @BeforeEach
  @AfterEach
  void clean() {
    LeiosPrototype.resetForTesting();
    Enact.resetSkipStateForTesting();
    Enact.resetFollowersForTesting();
  }

  private static byte[] array(int entries) {
    CborWriter w = new CborWriter().writeArrayHeader(entries);
    for (int i = 0; i < entries; i++) {
      w.writeUInt(i);
    }
    return w.toByteArray();
  }

  private static byte[] update(long... keyValuePairs) {
    CborWriter w = new CborWriter().writeMapHeader(keyValuePairs.length / 2);
    for (int i = 0; i < keyValuePairs.length; i += 2) {
      w.writeUInt(keyValuePairs[i]).writeUInt(keyValuePairs[i + 1]);
    }
    return w.toByteArray();
  }

  private static long uintAt(byte[] arr, int index) {
    CborReader r = new CborReader(MemorySegment.ofArray(arr));
    r.readArrayHeader();
    for (int i = 0; i < index; i++) {
      r.skipValue();
    }
    return r.readUInt();
  }

  // ---- A1/A2: once per (key, update) ----

  /** (+) Six passes over the epoch-24 update count its two skipped keys twice, not twelve times. */
  @Test
  void theSameUpdateAppliedByManyPassesCountsOncePerKey() {
    byte[] base = array(31);
    byte[] u = update(45, 308000, 46, 2000000);
    for (int pass = 0; pass < 6; pass++) {
      assertArrayEquals(base, Enact.applyParameterChange(base, u));
    }
    assertEquals(2, Enact.skippedUpdateKeyCount());
  }

  /** (+) A later boundary's different update for the same key is a new skip. */
  @Test
  void aDifferentUpdateForTheSameKeyCountsAgain() {
    byte[] base = array(31);
    Enact.applyParameterChange(base, update(45, 308000));
    Enact.applyParameterChange(base, update(45, 400000));
    assertEquals(2, Enact.skippedUpdateKeyCount());
    Enact.applyParameterChange(base, update(45, 400000));
    assertEquals(2, Enact.skippedUpdateKeyCount(), "and that one is then remembered too");
  }

  /** (-) An in-range key counts nothing, however often it is applied. */
  @Test
  void anInRangeKeyCountsNothing() {
    byte[] base = array(31);
    for (int pass = 0; pass < 3; pass++) {
      Enact.applyParameterChange(base, update(0, 5, 33, 9));
    }
    assertEquals(0, Enact.skippedUpdateKeyCount());
  }

  /** (+) The HELP text no longer claims a network-wide failure to enact. */
  @Test
  void prometheusHelpDoesNotClaimNetworkWideNonEnactment() {
    String text = Enact.prometheus();
    assertTrue(text.contains("# TYPE bean_enact_skipped_update_keys_total counter\n"), text);
    assertFalse(text.contains("not enacted"), text);
    assertTrue(text.contains("not a count of parameters the node failed to follow"), text);
  }

  // ---- A1: the message ----

  /** (+) A registered follower is named, with the parameter, array length and old-value note. */
  @Test
  void aRegisteredFollowerIsNamedAndDivergenceIsNotClaimed() {
    Enact.registerFollower(45, "LeiosParamsSchedule");
    String m = Enact.skippedKeyMessage(45, 42, 31, 1);
    assertTrue(m.contains("key 45 (maxEndorserBlockReferencesSize)"), m);
    assertTrue(m.contains("array index 42"), m);
    assertTrue(m.contains("holds only 31 entries"), m);
    assertTrue(m.contains("this copy keeps its old value"), m);
    assertTrue(m.contains("LeiosParamsSchedule follows it"), m);
    assertFalse(m.contains("will differ from the network's"), m);
    assertFalse(m.contains("NOT enacted"), m);
  }

  /** (-) Nothing registered means the message says no component follows the key. */
  @Test
  void anUnregisteredKeyNamesNoFollower() {
    for (long key : new long[] {34, 38, 45}) {
      String m = Enact.skippedKeyMessage(key, (int) key - 3, 31, 1);
      assertTrue(m.contains("no component in this process follows it"), m);
      assertFalse(m.contains("Schedule"), m);
    }
    assertNull(Enact.updateKeyName(33));
  }

  /** (+) Registration is idempotent, per key, and several followers are all named. */
  @Test
  void registrationIsIdempotentPerKeyAndListsEveryFollower() {
    Enact.registerFollower(38, "B");
    Enact.registerFollower(38, "A");
    Enact.registerFollower(38, "A");
    assertEquals(java.util.List.of("A", "B"), java.util.List.copyOf(Enact.followersOf(38)));
    assertTrue(Enact.skippedKeyMessage(38, 35, 31, 1).contains("A, B follows it"));
    assertTrue(Enact.followersOf(39).isEmpty(), "other keys are unaffected");
  }

  /** (+) The sigma reader registers exactly the keys EnactedParamUpdate reads, 38 included. */
  @Test
  void sigmaRegistersTheKeysItReads() {
    EnactedParamUpdate.registerFollower("sigma");
    for (long key : new long[] {5, 6, 8, 9, 10, 11, 29, 38}) {
      assertTrue(Enact.skippedKeyMessage(key, 0, 1, 1).contains("sigma follows it"), "key " + key);
    }
    assertTrue(Enact.followersOf(34).isEmpty());
    assertTrue(Enact.followersOf(45).isEmpty());
  }

  // ---- A2: the dedupe window ----

  /** (+) Within the window one report; after it the same update is reported again. */
  @Test
  void theSameUpdateIsReportedAgainAfterTheWindow() {
    long[] now = {1_000L};
    Enact.setSkipClockForTesting(() -> now[0]);
    byte[] base = array(31);
    byte[] u = update(45, 308000);
    Enact.applyParameterChange(base, u);
    now[0] += 200_000_000L; // 200 ms: the next pass of the same boundary
    Enact.applyParameterChange(base, u);
    assertEquals(1, Enact.skippedUpdateKeyCount());
    now[0] += Enact.SKIP_WINDOW_NANOS; // a later boundary
    Enact.applyParameterChange(base, u);
    assertEquals(2, Enact.skippedUpdateKeyCount());
  }

  /** (-) Updates differing in one byte are distinct skips (the key is the bytes, not a hash). */
  @Test
  void updatesDifferingInOneByteAreDistinct() {
    byte[] base = array(31);
    Enact.applyParameterChange(base, update(45, 308000));
    Enact.applyParameterChange(base, update(45, 308001));
    assertEquals(2, Enact.skippedUpdateKeyCount());
  }

  // ---- D1: W42 keys 49..56 ----

  /** (+) Armed, key 49 lands at index 46 and key 56 at index 53 of a 54-entry array. */
  @Test
  void w42KeysLandAtKeyMinusThree() {
    LeiosPrototype.arm(LeiosPrototype.W42);
    byte[] out = Enact.applyParameterChange(array(54), update(49, 900, 56, 901));
    assertEquals(900, uintAt(out, 46));
    assertEquals(901, uintAt(out, 53));
    assertEquals(45, uintAt(out, 45), "neighbours are untouched");
    assertEquals(0, Enact.skippedUpdateKeyCount());
  }

  /** (+) Armed, keys 45 and 50 on a 31-entry array do not throw and are each skipped once. */
  @Test
  void w42KeysOnAShortArrayAreSkippedNotThrown() {
    LeiosPrototype.arm(LeiosPrototype.W42);
    byte[] base = array(31);
    byte[] u = update(45, 308000, 50, 7);
    for (int pass = 0; pass < 2; pass++) {
      assertArrayEquals(base, Enact.applyParameterChange(base, u));
    }
    assertEquals(2, Enact.skippedUpdateKeyCount());
    assertTrue(Enact.skippedKeyMessage(50, 47, 31, 2).contains("(perasHealingFactor)"));
  }

  /** (-) Not armed, key 49 is still a malformed update. */
  @Test
  void unarmedKey49StillThrows() {
    assertThrows(
        IllegalArgumentException.class,
        () -> Enact.applyParameterChange(array(54), update(49, 1)));
    LeiosPrototype.arm(LeiosPrototype.NONE);
    assertThrows(
        IllegalArgumentException.class,
        () -> Enact.applyParameterChange(array(54), update(49, 1)));
  }

  /** (-) Key 57 is outside every window, armed or not. */
  @Test
  void key57ThrowsArmedOrNot() {
    assertThrows(
        IllegalArgumentException.class,
        () -> Enact.applyParameterChange(array(54), update(57, 1)));
    LeiosPrototype.arm(LeiosPrototype.W42);
    assertThrows(
        IllegalArgumentException.class,
        () -> Enact.applyParameterChange(array(54), update(57, 1)));
  }

  /** (-) Armed, a key twice (here 50, past a short array) is still refused. */
  @Test
  void duplicateW42KeyStillThrows() {
    LeiosPrototype.arm(LeiosPrototype.W42);
    CborWriter w = new CborWriter().writeMapHeader(2);
    w.writeUInt(50).writeUInt(1).writeUInt(50).writeUInt(2);
    byte[] dup = w.toByteArray();
    assertThrows(
        IllegalArgumentException.class, () -> Enact.applyParameterChange(array(54), dup));
    assertThrows(
        IllegalArgumentException.class, () -> Enact.applyParameterChange(array(31), dup));
  }
}
