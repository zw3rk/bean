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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.PParamGroups;
import com.zw3rk.bean.ledger.conway.PParamGroups.DRepGroup;
import java.lang.foreign.MemorySegment;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * PLT5-1: the W42 protocol-parameter keys {@code 49..56} (Dijkstra Peras and reference-input-cost
 * parameters, {@code maxKey = 56} once {@link LeiosPrototype#W42} is armed) were missing from
 * {@link PParamGroups#modifiedGroups} and {@link Enact#arrayIndexForUpdateKey}.
 *
 * <p>Upstream {@code cardano-ledger-505fa722} ({@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:229-299,1008-1121}) classifies keys
 * {@code 49..54} as {@code (NetworkGroup, SecurityGroup)} and keys {@code 55..56} as {@code
 * (EconomicGroup, SecurityGroup)}, mapping all eight to 54-element-array indices {@code 46..53}
 * ({@code updateKey - 3}).
 *
 * <p>(-) A {@code ParameterChange} touching only keys {@code 49..56} computed an empty {@code
 * modifiedGroups} set (SPO {@code SECURITY} threshold classification in {@code Ratify} collapsed),
 * and an enacted one failed to update indices {@code 46..53} of the 54-element {@code PParams}
 * array. (+) With no generation armed (or {@code NONE} armed), keys {@code 49..56} stay unmapped,
 * so {@code DijkstraLeiosPParamKeysTest} and {@code EnactTest} keep passing.
 */
final class Regression_plt5_1_w42_pparam_keys_49_to_56 {

  @BeforeEach
  @AfterEach
  void disarm() {
    LeiosPrototype.resetForTesting();
  }

  /** A {@code protocol_param_update} map with the given keys (values are arbitrary uints). */
  private static byte[] ppu(int... keys) {
    CborWriter w = new CborWriter().writeMapHeader(keys.length);
    for (int k : keys) {
      w.writeUInt(k).writeUInt(1);
    }
    return w.toByteArray();
  }

  /** A 54-element served pparams array holding {@code uint i} at index {@code i}. */
  private static byte[] w42LengthPParams() {
    CborWriter w = new CborWriter().writeArrayHeader(54);
    for (int i = 0; i < 54; i++) {
      w.writeUInt(i);
    }
    return w.toByteArray();
  }

  private static long arrayItem(byte[] array, int index) {
    CborReader r = new CborReader(MemorySegment.ofArray(array));
    long n = r.readArrayHeader();
    assertEquals(54, n);
    for (int i = 0; i < index; i++) {
      r.skipValue();
    }
    return r.readUInt();
  }

  // ---- (-) adversarial: armed W42 must map keys 49..56 ------------------------------------------

  /** (-) Under W42 every key {@code 49..56} maps to {@code updateKey - 3} (indices 46..53). */
  @Test
  void w42MapsKeys49To56ToArrayIndices46To53() {
    LeiosPrototype.arm(LeiosPrototype.W42);
    for (int key = 49; key <= 56; key++) {
      assertEquals(key - 3, Enact.arrayIndexForUpdateKey(key), "array index of key " + key);
    }
  }

  /** (-) Under W42 keys {@code 49..54} are NetworkGroup + SecurityGroup (an SPO vote is needed). */
  @Test
  void w42ClassifiesKeys49To54AsNetworkAndSecurity() {
    LeiosPrototype.arm(LeiosPrototype.W42);
    for (int key = 49; key <= 54; key++) {
      PParamGroups.Modified m = PParamGroups.modifiedGroups(ppu(key));
      assertEquals(Set.of(DRepGroup.NETWORK), m.dRepGroups(), "DRep group of key " + key);
      assertTrue(m.touchesSecurity(), "key " + key + " must require an SPO vote");
    }
  }

  /** (-) Under W42 keys {@code 55..56} are EconomicGroup + SecurityGroup. */
  @Test
  void w42ClassifiesKeys55To56AsEconomicAndSecurity() {
    LeiosPrototype.arm(LeiosPrototype.W42);
    for (int key = 55; key <= 56; key++) {
      PParamGroups.Modified m = PParamGroups.modifiedGroups(ppu(key));
      assertEquals(Set.of(DRepGroup.ECONOMIC), m.dRepGroups(), "DRep group of key " + key);
      assertTrue(m.touchesSecurity(), "key " + key + " must require an SPO vote");
    }
  }

  /** (-) Under W42 enacting key 49 lands at index 46 of a 54-element served array. */
  @Test
  void w42EnactsKey49OntoIndex46OfA54ElementArray() {
    LeiosPrototype.arm(LeiosPrototype.W42);
    byte[] update = new CborWriter().writeMapHeader(1).writeUInt(49).writeUInt(777).toByteArray();
    byte[] enacted = Enact.applyParameterChange(w42LengthPParams(), update);
    assertEquals(777, arrayItem(enacted, 46), "key 49 must land at array index 46");
    assertEquals(0, arrayItem(enacted, 0), "every other entry is untouched");
    assertEquals(53, arrayItem(enacted, 53), "every other entry is untouched");
  }

  // ---- (+) controls: NONE / W36 behaviour is unchanged ------------------------------------------

  /** (+) Disarmed, keys {@code 49..56} still contribute no group and map to no index. */
  @Test
  void disarmedKeepsKeys49To56Unmapped() {
    for (int key = 49; key <= 56; key++) {
      PParamGroups.Modified m = PParamGroups.modifiedGroups(ppu(key));
      assertTrue(m.dRepGroups().isEmpty(), "DRep groups of key " + key);
      assertFalse(m.touchesSecurity(), "key " + key);
      assertEquals(-1, Enact.arrayIndexForUpdateKey(key), "array index of key " + key);
    }
  }

  /** (+) With NONE armed keys {@code 49..56} stay unmapped too. */
  @Test
  void noneKeepsKeys49To56Unmapped() {
    LeiosPrototype.arm(LeiosPrototype.NONE);
    for (int key = 49; key <= 56; key++) {
      PParamGroups.Modified m = PParamGroups.modifiedGroups(ppu(key));
      assertTrue(m.dRepGroups().isEmpty(), "DRep groups of key " + key);
      assertFalse(m.touchesSecurity(), "key " + key);
      assertEquals(-1, Enact.arrayIndexForUpdateKey(key), "array index of key " + key);
    }
  }

  /** (+) Disarmed, a key past the window is still a malformed proposal — the guard was gated. */
  @Test
  void disarmedEnactStillRejectsKey49AsMalformed() {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i < 31; i++) {
      w.writeUInt(i);
    }
    byte[] pparams = w.toByteArray();
    byte[] update = new CborWriter().writeMapHeader(1).writeUInt(49).writeUInt(1).toByteArray();
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class, () -> Enact.applyParameterChange(pparams, update));
    assertTrue(e.getMessage().contains("49"), e.getMessage());
  }
}
