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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.RatifyLoop.CommitteeStatus;
import com.zw3rk.bean.ledger.conway.RatifyLoop.Outcome;
import com.zw3rk.bean.ledger.conway.RatifyLoop.Proposal;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.RatifyThresholds.DRepVotingThresholds;
import com.zw3rk.bean.ledger.conway.RatifyThresholds.PoolVotingThresholds;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The epoch-boundary tally finishes whatever a tabled parameter change holds: one whose update
 * cannot be read as the map of a {@code PParamsUpdate} is not ratified, and the proposals around it
 * are judged as if it were any other action that is not ratified.
 *
 * <p>The Haskell rule, cardano-ledger {@code a8202cd7f3}: RATIFY cannot fail ({@code type
 * PredicateFailure (RATIFY era) = Void}, {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ratify.hs:101}). {@code ratifyTransition} walks
 * every action of the signal ({@code :333-360}): one that is not ratified is kept, and dropped once
 * {@code gasExpiresAfter < reCurrentEpoch} ({@code :353-359}). The thresholds of a parameter change
 * come from {@code modifiedPPGroups}, a total function of a decoded {@code PParamsUpdate era}
 * ({@code eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:174-182}; {@code
 * Conway/Governance/Internal.hs:311-327}, {@code :391-394}), and the update of a tabled action is
 * always such a value, because its decoder reads a map ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Core/PParams.hs:262-267}; {@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Coders.hs:552-553}). An update that
 * is not a map is therefore no action a stock node ratifies: here it stays tabled until it expires.
 *
 * <p>The same at {@code cardano-ledger-conway-1.22.1.0}: {@code Rules/Ratify.hs:101}, {@code
 * :333-360}; {@code Conway/PParams.hs:172-180}; {@code Governance/Internal.hs:319-335}, {@code
 * :399-402}; {@code Core/PParams.hs:245-251}; {@code Decoding/Coders.hs:552-553}. Hand-built.
 */
final class RatifyUnreadableParameterChangeTest {

  /** Items that are not a map, and a map whose key is not an unsigned integer. */
  private static final List<String> UNREADABLE =
      List.of("80", "82101903e8", "00", "40", "60", "d81ea0", "f6", "a1616100");

  private static byte[] hex(String s) {
    return HexFormat.of().parseHex(s);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static GovActionId id(int b) {
    return new GovActionId(filled(32, b), 0);
  }

  /** A 31-field Conway PParams positional array: idx i = uint i, except idx 12 = [10, 0]. */
  private static byte[] pparams() {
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

  private static long uintAt(byte[] arr, int index) {
    CborReader r = new CborReader(MemorySegment.ofArray(arr));
    r.readArrayHeader();
    for (int i = 0; i < index; i++) {
      r.skipValue();
    }
    return r.readUInt();
  }

  private static DRepVotingThresholds dvtHalf() {
    Ratio h = Ratio.of(1, 2);
    return new DRepVotingThresholds(h, h, h, h, h, h, h, h, h, h);
  }

  private static PoolVotingThresholds pvtHalf() {
    Ratio h = Ratio.of(1, 2);
    return new PoolVotingThresholds(h, h, h, h, h);
  }

  private static final CommitteeStatus HEALTHY = new CommitteeStatus(Ratio.of(1, 2), true, true);

  /** The pparams chain as the boundary finds it: the parameter change {@code id(0x09)} enacted. */
  private static final GovRelation AFTER_PARENT =
      GovRelation.ROOT.withEnacted(RatifyRules.Purpose.PPARAMS, id(0x09));

  /** A parameter change on the enacted parent whose update is the item {@code updateHex}. */
  private static GovAction changeOf(String updateHex) {
    return new GovAction.ParameterChange(Optional.of(id(0x09)), hex(updateHex), Optional.empty());
  }

  /** {@code {16: 600}}: minPoolCost, positional index 13. */
  private static final String MIN_POOL_COST_600 = "a110190258";

  /** A proposal every body supports (ratios 0.9). */
  private static Proposal supported(GovActionId gid, long expiresAfter, GovAction a) {
    Ratio nine = Ratio.of(9, 10);
    return new Proposal(gid, expiresAfter, a, nine, nine, nine);
  }

  private static Outcome ratify(List<Proposal> ordered) {
    return RatifyLoop.ratify(
        ordered,
        pparams(),
        AFTER_PARENT,
        100,
        HEALTHY,
        x -> dvtHalf(),
        x -> pvtHalf(),
        unusedPParams -> false,
        Long.MAX_VALUE);
  }

  /**
   * A supported parameter change on the enacted parent, its update unreadable, ahead of a readable
   * one: the tally finishes, the first is kept and the second is enacted.
   */
  @Test
  void anUnreadableUpdateIsNotRatifiedAndTheTallyFinishes() {
    for (String update : UNREADABLE) {
      Proposal unreadable = supported(id(0x01), 200, changeOf(update));
      Proposal readable = supported(id(0x02), 200, changeOf(MIN_POOL_COST_600));
      Outcome o = ratify(List.of(unreadable, readable));
      assertEquals(List.of(id(0x02)), o.enactedIds(), "update " + update + ": the readable one");
      assertTrue(o.expiredIds().isEmpty(), "update " + update + ": neither has expired");
      assertEquals(600, uintAt(o.pparams(), 13), "update " + update + ": enacted into pparams");
      assertEquals(Optional.of(id(0x02)), o.enacted().pparams(), "update " + update + ": chain");
    }
  }

  /** It expires like any other action that is not ratified, and is kept until then. */
  @Test
  void anUnreadableUpdateExpiresLikeAnyActionThatIsNotRatified() {
    for (String update : UNREADABLE) {
      Proposal expiring = supported(id(0x01), 99, changeOf(update));
      Proposal living = supported(id(0x02), 100, changeOf(update));
      Outcome o = ratify(List.of(expiring, living));
      assertTrue(o.enactedIds().isEmpty(), "update " + update + ": not enacted");
      assertEquals(List.of(id(0x01)), o.expiredIds(), "update " + update + ": 99 < 100 expires");
      assertEquals(13, uintAt(o.pparams(), 13), "update " + update + ": pparams unchanged");
      assertEquals(Optional.of(id(0x09)), o.enacted().pparams(), "update " + update + ": chain");
    }
  }

  /** The valid neighbours: a map of either length form is ratified and enacted as before. */
  @Test
  void aReadableUpdateIsRatifiedAsBefore() {
    for (String update : List.of(MIN_POOL_COST_600, "bf10190258ff")) {
      Outcome o = ratify(List.of(supported(id(0x01), 200, changeOf(update))));
      assertEquals(List.of(id(0x01)), o.enactedIds(), "update " + update);
      assertTrue(o.expiredIds().isEmpty(), "update " + update);
      assertEquals(600, uintAt(o.pparams(), 13), "update " + update);
      assertEquals(Optional.of(id(0x01)), o.enacted().pparams(), "update " + update);
    }
  }
}
