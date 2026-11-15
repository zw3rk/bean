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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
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
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * ZD36: RATIFY cannot fail ({@code PredicateFailure (RATIFY era) = Void}, cardano-ledger {@code
 * a8202cd7f3}, {@code Conway/Rules/Ratify.hs:101}); the PParams it reads are a decoded value, so
 * their voting thresholds always read, and a ParameterChange that would write a malformed group
 * cannot exist (the PParamsUpdate decoder refuses it at body decode). Here the evolving parameters
 * are a positional array into which an enacted update writes raw item bytes. The parameters AFTER
 * the action are judged: an update that would leave unreadable thresholds is never ratified (it
 * stays tabled until it expires, as for {@code RatifyUnreadableParameterChangeTest}); unreadable
 * INCOMING parameters are corrupt state and the pass throws.
 */
final class Regression_zd36_unreadable_thresholds_do_not_wedge_ratify {

  private static final String MIN_POOL_COST_600 = "a110190258";
  private static final String MIN_POOL_COST_601 = "a110190259";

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

  private static GovAction change(GovActionId parent, String updateHex) {
    return new GovAction.ParameterChange(Optional.of(parent), hex(updateHex), Optional.empty());
  }

  private static Proposal supported(GovActionId gid, long expiresAfter, GovAction a) {
    Ratio nine = Ratio.of(9, 10);
    return new Proposal(gid, expiresAfter, a, nine, nine, nine);
  }

  private static Outcome ratify(
      List<Proposal> ordered, Function<byte[], DRepVotingThresholds> dvtOf) {
    GovRelation parent = GovRelation.ROOT.withEnacted(RatifyRules.Purpose.PPARAMS, id(0x09));
    return RatifyLoop.ratify(
        ordered,
        pparams(),
        parent,
        100,
        HEALTHY,
        dvtOf,
        x -> pvtHalf(),
        unusedPParams -> false,
        Long.MAX_VALUE);
  }

  /** The thresholds of any parameters whose minPoolCost (index 13) is 600 do not read. */
  private static final Function<byte[], DRepVotingThresholds> UNREADABLE_AT_600 =
      pp -> {
        if (uintAt(pp, 13) == 600) {
          throw new CborException("voting-threshold group is not an array");
        }
        return dvtHalf();
      };

  /**
   * (-) The first action would leave unreadable thresholds: it is never enacted (it stays tabled);
   * the later good action, chained on the enacted root, ratifies normally.
   */
  @Test
  void anActionThatWritesAnUnreadableThresholdGroupIsNeverEnacted() {
    Proposal bad = supported(id(0x01), 200, change(id(0x09), MIN_POOL_COST_600));
    Proposal good = supported(id(0x02), 200, change(id(0x09), MIN_POOL_COST_601));
    Outcome o = ratify(List.of(bad, good), UNREADABLE_AT_600);
    assertEquals(List.of(id(0x02)), o.enactedIds());
    assertTrue(o.expiredIds().isEmpty());
    assertEquals(601, uintAt(o.pparams(), 13));
  }

  /** (-) And the refused action expires like any action that is not ratified. */
  @Test
  void theRefusedActionStillExpires() {
    Proposal bad = supported(id(0x01), 99, change(id(0x09), MIN_POOL_COST_600));
    Outcome o = ratify(List.of(bad), UNREADABLE_AT_600);
    assertTrue(o.enactedIds().isEmpty());
    assertEquals(List.of(id(0x01)), o.expiredIds());
    assertEquals(13, uintAt(o.pparams(), 13));
  }

  /** (-) Corrupt incoming state is loud: the pass throws instead of tabling every action. */
  @Test
  void unreadableIncomingThresholdsFailLoudly() {
    Proposal p = supported(id(0x01), 200, change(id(0x09), MIN_POOL_COST_601));
    Function<byte[], DRepVotingThresholds> corrupt =
        pp -> {
          throw new CborException("voting-threshold group is not an array");
        };
    assertThrows(CborException.class, () -> ratify(List.of(p), corrupt));
  }

  /** (+) With readable thresholds both are enacted, as before. */
  @Test
  void readableThresholdsEnactBoth() {
    Proposal first = supported(id(0x01), 200, change(id(0x09), MIN_POOL_COST_600));
    Proposal second = supported(id(0x02), 200, change(id(0x01), MIN_POOL_COST_601));
    Outcome o = ratify(List.of(first, second), pp -> dvtHalf());
    assertEquals(List.of(id(0x01), id(0x02)), o.enactedIds());
    assertEquals(601, uintAt(o.pparams(), 13));
  }
}
