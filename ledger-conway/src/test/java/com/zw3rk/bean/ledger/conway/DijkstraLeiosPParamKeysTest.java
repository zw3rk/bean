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
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.PParamGroups.DRepGroup;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The protocol-parameter keys Dijkstra and Leios add — ref-script fee tiers (34–37), max pledge
 * leverage (38), min pool margin (39), and the nine Leios parameters (40–48, cardano-ledger <a
 * href="https://github.com/IntersectMBO/cardano-ledger/pull/6002">#6002</a>, MERGED).
 *
 * <p>bean's three parameter tables all stopped at 33, and each stopped in a different, wrong way:
 *
 * <ul>
 *   <li>{@code PParamGroups} <b>fails open</b> — an unlisted key contributes no group, so a
 *       proposal touching only Leios parameters computed a DRep threshold of {@code max ∅ = 0}
 *       (auto-accept) and told SPOs they had no vote. Upstream classifies all nine as NetworkGroup
 *       + SecurityGroup, i.e. an SPO vote is <em>required</em>. The wrong answer, on the parameters
 *       that govern the Leios round schedule.
 *   <li>{@code Enact} <b>fails closed</b> — an unmapped key is a malformed proposal and throws,
 *       which the enactor catches, warns about, and then permanently disarms that boundary. Every
 *       parameter enacted at that boundary is lost and bean serves stale parameters afterwards.
 *   <li>{@code ScriptDataBuilder} <b>throws</b> on any non-scalar it does not list, so a Plutus
 *       script inspecting such a proposal fails phase-2 — bean rejecting a transaction the network
 *       accepts.
 * </ul>
 *
 * <p>Groups are verified against the {@code DijkstraPParams} THKD annotations at cardano-ledger
 * merge commit {@code a8202cd7f36e}; CBOR types against the Dijkstra CDDL at {@code 9bac33a1}.
 *
 * <p><b>Red observable:</b> shrinking the {@code PParamGroups} tables back to 34 entries makes
 * every group assertion here report an empty group set; restoring {@code arrayIndexForUpdateKey}'s
 * upper bound to 33 makes the enact assertions throw.
 */
final class DijkstraLeiosPParamKeysTest {

  /** A {@code protocol_param_update} map with the given keys (values are arbitrary uints). */
  private static byte[] ppu(int... keys) {
    CborWriter w = new CborWriter().writeMapHeader(keys.length);
    for (int k : keys) {
      w.writeUInt(k).writeUInt(1);
    }
    return w.toByteArray();
  }

  // ---- groups ---------------------------------------------------------------------------------

  /**
   * (+) All nine Leios parameters are NetworkGroup + SecurityGroup. This is the one that decides
   * whether the network can change its own Leios schedule without the SPOs agreeing.
   */
  @Test
  void everyLeiosParameterIsNetworkAndSecurity() {
    for (int key = 40; key <= 48; key++) {
      PParamGroups.Modified m = PParamGroups.modifiedGroups(ppu(key));
      assertEquals(Set.of(DRepGroup.NETWORK), m.dRepGroups(), "DRep group of key " + key);
      assertTrue(m.touchesSecurity(), "key " + key + " must require an SPO vote");
    }
  }

  /** (+) The Dijkstra ref-script fee tiers (34–37) are NetworkGroup + SecurityGroup too. */
  @Test
  void theRefScriptFeeTiersAreNetworkAndSecurity() {
    for (int key = 34; key <= 37; key++) {
      PParamGroups.Modified m = PParamGroups.modifiedGroups(ppu(key));
      assertEquals(Set.of(DRepGroup.NETWORK), m.dRepGroups(), "DRep group of key " + key);
      assertTrue(m.touchesSecurity(), "key " + key);
    }
  }

  /** (+/-) 38 and 39 are the two Dijkstra keys that are NOT security-relevant. */
  @Test
  void maxPledgeLeverageIsTechnicalAndMinPoolMarginIsEconomicWithNoSpoVote() {
    PParamGroups.Modified leverage = PParamGroups.modifiedGroups(ppu(38));
    assertEquals(Set.of(DRepGroup.TECHNICAL), leverage.dRepGroups());
    assertFalse(leverage.touchesSecurity(), "max pledge leverage is 'NoStakePoolGroup");

    PParamGroups.Modified margin = PParamGroups.modifiedGroups(ppu(39));
    assertEquals(Set.of(DRepGroup.ECONOMIC), margin.dRepGroups());
    assertFalse(margin.touchesSecurity(), "min pool margin is 'NoStakePoolGroup");
  }

  /** (-) Key 49 does not exist in any era bean follows and must still contribute nothing. */
  @Test
  void anUnknownKeyStillContributesNoGroup() {
    PParamGroups.Modified m = PParamGroups.modifiedGroups(ppu(49));
    assertTrue(m.dRepGroups().isEmpty());
    assertFalse(m.touchesSecurity());
  }

  // ---- enactment ------------------------------------------------------------------------------

  /** (+) Every Dijkstra/Leios key maps to an array index instead of being "non-updatable". */
  @Test
  void everyDijkstraAndLeiosKeyMapsToAnArrayIndex() {
    for (int key = 34; key <= 48; key++) {
      assertEquals(key - 3, Enact.arrayIndexForUpdateKey(key), "array index of key " + key);
    }
  }

  /** (-) The window is exactly 0..48; 49 is still non-updatable, as are the 12–15 gap keys. */
  @Test
  void theUpdatableWindowStopsAt48() {
    assertEquals(-1, Enact.arrayIndexForUpdateKey(49));
    assertEquals(-1, Enact.arrayIndexForUpdateKey(12));
    assertEquals(-1, Enact.arrayIndexForUpdateKey(15));
    assertEquals(-1, Enact.arrayIndexForUpdateKey(-1));
  }

  /**
   * (+) Enacting a proposal that touches a Leios key no longer aborts the boundary. On a
   * Conway-length served array the value has nowhere to land and is skipped — the array comes back
   * unchanged — but crucially the enactment as a whole succeeds, so every other parameter in the
   * same proposal is applied.
   */
  @Test
  void enactingALeiosParameterChangeNoLongerAbortsTheBoundary() {
    byte[] pparams = conwayLengthPParams();
    byte[] update =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(3) // max tx size — a key bean does serve
            .writeUInt(99_999)
            .writeUInt(43) // leios committee size — the key that used to abort everything
            .writeUInt(500)
            .toByteArray();

    byte[] enacted =
        assertDoesNotThrow(() -> Enact.applyParameterChange(pparams, update), "must not throw");
    assertArrayEquals(
        expectedConwayLengthPParamsWithMaxTxSize(99_999),
        enacted,
        "the co-proposed Conway parameter is applied; the Leios one has no served slot yet");
  }

  /**
   * (-) A key past the window is still a malformed proposal — the guard was widened, not removed.
   */
  @Test
  void aKeyPastTheWindowIsStillMalformed() {
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                Enact.applyParameterChange(
                    conwayLengthPParams(),
                    new CborWriter().writeMapHeader(1).writeUInt(49).writeUInt(1).toByteArray()));
    assertTrue(e.getMessage().contains("49"), e.getMessage());
  }

  // ---- Plutus ChangedParameters ---------------------------------------------------------------

  /**
   * (+) τ (key 44) is a {@code unit_interval} and encodes as the ledger ratio form {@code List [I
   * num, I den]} — the same shape key 33 already produces. Before this it hit the scalar default
   * and threw.
   */
  @Test
  void theQuorumStakeThresholdEncodesAsARatio() {
    byte[] update =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(44)
            .writeTag(30)
            .writeArrayHeader(2)
            .writeUInt(3)
            .writeUInt(4)
            .toByteArray();
    assertArrayEquals(
        soleValueOf(ScriptDataBuilder.changedParameters(ratioUpdate(33, 3, 4))),
        soleValueOf(ScriptDataBuilder.changedParameters(update)),
        "key 44 must encode exactly like the other unit_interval parameters");
  }

  /** (+) Max endorser-block ex units (key 47) encodes as {@code List [I mem, I steps]}. */
  @Test
  void theEndorserBlockExUnitsEncodeAsAnExUnitsPair() {
    byte[] update =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(47)
            .writeArrayHeader(2)
            .writeUInt(14_000_000)
            .writeUInt(10_000_000_000L)
            .toByteArray();
    byte[] reference =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(20) // max tx ex_units — the arm already verified against the node oracle
            .writeArrayHeader(2)
            .writeUInt(14_000_000)
            .writeUInt(10_000_000_000L)
            .toByteArray();
    assertArrayEquals(
        soleValueOf(ScriptDataBuilder.changedParameters(reference)),
        soleValueOf(ScriptDataBuilder.changedParameters(update)),
        "key 47 must encode exactly like the other ex_units parameters");
  }

  /** (+) The Dijkstra intervals (37 positive_interval, 39 unit_interval) encode as ratios too. */
  @Test
  void theDijkstraIntervalsEncodeAsRatios() {
    for (int key : new int[] {37, 39}) {
      assertDoesNotThrow(
          () -> ScriptDataBuilder.changedParameters(ratioUpdate(key, 7, 8)), "key " + key);
    }
  }

  /** (+) The scalar Dijkstra/Leios keys still take the scalar default. */
  @Test
  void theScalarKeysStillTakeTheScalarDefault() {
    for (int key : new int[] {34, 35, 36, 40, 41, 42, 43, 45, 46, 48}) {
      assertDoesNotThrow(() -> ScriptDataBuilder.changedParameters(ppu(key)), "key " + key);
    }
  }

  /**
   * (-) {@code max_pledge_leverage} may be {@code nil}, and that half has no pinned Plutus form.
   * Refusing is deliberate: a guessed encoding would hand a guardrails script a quietly wrong
   * value. The interval half works.
   */
  @Test
  void aNilMaxPledgeLeverageIsRefusedRatherThanGuessed() {
    assertDoesNotThrow(() -> ScriptDataBuilder.changedParameters(ratioUpdate(38, 1, 2)));
    IllegalStateException e =
        assertThrows(
            IllegalStateException.class,
            () ->
                ScriptDataBuilder.changedParameters(
                    new CborWriter().writeMapHeader(1).writeUInt(38).writeNull().toByteArray()));
    assertTrue(e.getMessage().contains("max_pledge_leverage"), e.getMessage());
  }

  // ---- helpers --------------------------------------------------------------------------------

  private static byte[] ratioUpdate(int key, int num, int den) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(key)
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(num)
        .writeUInt(den)
        .toByteArray();
  }

  /** A 31-field Conway PParams positional array: idx i = uint i, except idx 12 = [10, 0]. */
  private static byte[] conwayLengthPParams() {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i < 31; i++) {
      if (i == 12) {
        w.writeArrayHeader(2).writeUInt(10).writeUInt(0);
      } else {
        w.writeUInt(i);
      }
    }
    return w.toByteArray();
  }

  private static byte[] expectedConwayLengthPParamsWithMaxTxSize(long maxTxSize) {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i < 31; i++) {
      if (i == 12) {
        w.writeArrayHeader(2).writeUInt(10).writeUInt(0);
      } else if (i == 3) {
        w.writeUInt(maxTxSize);
      } else {
        w.writeUInt(i);
      }
    }
    return w.toByteArray();
  }

  /**
   * The VALUE of the single entry in a one-parameter {@code ChangedParameters} map. Comparing
   * values rather than whole maps is what lets a new tag be checked against an already-verified one
   * carrying the same type: the tag itself differs (and even differs in CBOR width — 20 is one
   * byte, 47 is two), and the tag is not what is under test.
   */
  private static byte[] soleValueOf(byte[] changedParameters) {
    com.zw3rk.bean.cbor.CborReader r =
        new com.zw3rk.bean.cbor.CborReader(
            java.lang.foreign.MemorySegment.ofArray(changedParameters));
    assertEquals(1, r.readMapHeader(), "expected a one-parameter ChangedParameters map");
    r.readRawItem(); // the I tag
    return r.readRawItem().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
  }
}
