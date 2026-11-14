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
import com.zw3rk.bean.ledger.conway.Governance.ProtocolVersion;
import com.zw3rk.bean.ledger.conway.RatifyLoop.CommitteeStatus;
import com.zw3rk.bean.ledger.conway.RatifyLoop.Outcome;
import com.zw3rk.bean.ledger.conway.RatifyLoop.Proposal;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.RatifyThresholds.DRepVotingThresholds;
import com.zw3rk.bean.ledger.conway.RatifyThresholds.PoolVotingThresholds;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The epoch-boundary RATIFY fold (the capstone composing {@link RatifyRules}, {@link Ratify}, and
 * {@link Enact}) — modelled on upstream {@code ratifyTransition} (cardano-ledger {@code
 * Conway/Rules/Ratify.hs}): process proposals in order; enact one whose chain matches, that is not
 * blocked by a prior delaying action this epoch, and that all bodies accept; threading the evolving
 * pparams/thresholds; drop the non-enacted expired.
 */
final class RatifyLoopTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static GovActionId id(int b) {
    return new GovActionId(filled(32, b), 0);
  }

  /** A 31-field Conway PParams positional array: idx i = uint i, except idx 12 = [pvMajor, 0]. */
  private static byte[] pparams(int pvMajor) {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i < 31; i++) {
      if (i == 12) {
        w.writeArrayHeader(2).writeUInt(pvMajor).writeUInt(0);
      } else {
        w.writeUInt(i);
      }
    }
    return w.toByteArray();
  }

  private static byte[] ppuSetKey(int key, int value) {
    return new CborWriter().writeMapHeader(1).writeUInt(key).writeUInt(value).toByteArray();
  }

  private static long uintAt(byte[] arr, int index) {
    CborReader r = new CborReader(MemorySegment.ofArray(arr));
    r.readArrayHeader();
    for (int i = 0; i < index; i++) {
      r.skipValue();
    }
    return r.readUInt();
  }

  /** The protocol-version major at positional idx 12 ({@code [major, minor]}). */
  private static long protocolMajor(byte[] arr) {
    CborReader r = new CborReader(MemorySegment.ofArray(arr));
    r.readArrayHeader();
    for (int i = 0; i < 12; i++) {
      r.skipValue();
    }
    r.readArrayHeader(); // protocol_version = [major, minor]
    return r.readUInt();
  }

  // All thresholds 1/2 (a simple "ratio >= 0.5" gate).
  private static DRepVotingThresholds dvtHalf() {
    Ratio h = Ratio.of(1, 2);
    return new DRepVotingThresholds(h, h, h, h, h, h, h, h, h, h);
  }

  private static PoolVotingThresholds pvtHalf() {
    Ratio h = Ratio.of(1, 2);
    return new PoolVotingThresholds(h, h, h, h, h);
  }

  private static final CommitteeStatus HEALTHY = new CommitteeStatus(Ratio.of(1, 2), true, true);

  private static GovAction paramChange(int key, int value) {
    return new GovAction.ParameterChange(Optional.empty(), ppuSetKey(key, value), Optional.empty());
  }

  // A proposal that all bodies support (ratios 0.9) unless overridden.
  private static Proposal supported(GovActionId gid, long expiresAfter, GovAction a) {
    Ratio nine = Ratio.of(9, 10);
    return new Proposal(gid, expiresAfter, a, nine, nine, nine);
  }

  @Test
  void enactsAnAcceptedParameterChange() {
    // ParameterChange setting update key 16 (minPoolCost → array idx 13) to 600.
    Proposal p = supported(id(0x01), 200, paramChange(16, 600));
    Outcome o =
        RatifyLoop.ratify(
            List.of(p),
            pparams(10),
            GovRelation.ROOT,
            100,
            HEALTHY,
            x -> dvtHalf(),
            x -> pvtHalf(),
            unusedPParams -> false,
            Long.MAX_VALUE);
    assertEquals(List.of(id(0x01)), o.enactedIds());
    assertTrue(o.expiredIds().isEmpty());
    assertEquals(600, uintAt(o.pparams(), 13)); // enacted into the served pparams
  }

  @Test
  void delayingActionBlocksLaterEnactmentThisEpoch() {
    // A supported HardFork (delaying) precedes a supported ParameterChange: only the HF enacts.
    Proposal hf =
        supported(
            id(0x01),
            200,
            new GovAction.HardForkInitiation(Optional.empty(), new ProtocolVersion(11, 0)));
    Proposal pc = supported(id(0x02), 200, paramChange(16, 600));
    Outcome o =
        RatifyLoop.ratify(
            List.of(hf, pc),
            pparams(10),
            GovRelation.ROOT,
            100,
            HEALTHY,
            x -> dvtHalf(),
            x -> pvtHalf(),
            unusedPParams -> false,
            Long.MAX_VALUE);
    assertEquals(List.of(id(0x01)), o.enactedIds()); // only the hard fork
    assertEquals(11, protocolMajor(o.pparams())); // protocolVersion bumped at idx 12 (major)
    assertEquals(13, uintAt(o.pparams(), 13)); // the ParameterChange did NOT apply (key 16 idx 13)
    assertTrue(o.expiredIds().isEmpty()); // the blocked PC is kept (not expired), not dropped
  }

  @Test
  void nonAcceptedProposalIsExpiredOrKept() {
    // DRep ratio 0.1 < 0.5 → not accepted. One is past expiry (dropped), one is not (kept).
    Ratio low = Ratio.of(1, 10);
    Proposal expiring = new Proposal(id(0x01), 99, paramChange(16, 600), low, low, low);
    Proposal living = new Proposal(id(0x02), 150, paramChange(16, 600), low, low, low);
    Outcome o =
        RatifyLoop.ratify(
            List.of(expiring, living),
            pparams(10),
            GovRelation.ROOT,
            100,
            HEALTHY,
            x -> dvtHalf(),
            x -> pvtHalf(),
            unusedPParams -> false,
            Long.MAX_VALUE);
    assertTrue(o.enactedIds().isEmpty());
    assertEquals(List.of(id(0x01)), o.expiredIds()); // expiresAfter 99 < epoch 100 → expired
    // id(0x02) (expiresAfter 150) is neither enacted nor expired — it carries forward.
  }

  @Test
  void prevChainMismatchPreventsEnactment() {
    // A ParameterChange whose prev points at an id that is NOT the enacted pparams parent.
    GovAction pc =
        new GovAction.ParameterChange(Optional.of(id(0xEE)), ppuSetKey(16, 600), Optional.empty());
    Proposal p = supported(id(0x01), 200, pc);
    Outcome o =
        RatifyLoop.ratify(
            List.of(p),
            pparams(10),
            GovRelation.ROOT,
            100,
            HEALTHY,
            x -> dvtHalf(),
            x -> pvtHalf(),
            unusedPParams -> false,
            Long.MAX_VALUE);
    assertTrue(o.enactedIds().isEmpty()); // prev mismatch → not enacted
    assertEquals(13, uintAt(o.pparams(), 13)); // unchanged
  }

  @Test
  void enactedParameterChangeShiftsThresholdsForLaterProposals() {
    // Two ParameterChanges, each with DRep ratio 0.6. The first sets update key 0 (→ idx 0). The
    // injected dvtOf returns a 0.5 threshold normally, but a 0.7 threshold once idx 0 >= 500 — so
    // enacting the first (idx0=900) raises the bar and the second (ratio 0.6 < 0.7) is rejected.
    DRepVotingThresholds low = dvtHalf();
    Ratio sevenTenths = Ratio.of(7, 10);
    DRepVotingThresholds high =
        new DRepVotingThresholds(
            sevenTenths,
            sevenTenths,
            sevenTenths,
            sevenTenths,
            sevenTenths,
            sevenTenths,
            sevenTenths,
            sevenTenths,
            sevenTenths,
            sevenTenths);

    Ratio six = Ratio.of(6, 10);
    Proposal first = new Proposal(id(0x01), 200, paramChange(0, 900), six, six, six);
    Proposal second = new Proposal(id(0x02), 200, paramChange(16, 600), six, six, six);

    Outcome o =
        RatifyLoop.ratify(
            List.of(first, second),
            pparams(10),
            GovRelation.ROOT,
            100,
            HEALTHY,
            pp -> uintAt(pp, 0) >= 500 ? high : low, // threshold rises once the first enacts
            x -> pvtHalf(),
            unusedPParams -> false,
            Long.MAX_VALUE);

    assertEquals(List.of(id(0x01)), o.enactedIds()); // only the first; it raised the threshold
    assertEquals(900, uintAt(o.pparams(), 0));
    assertEquals(13, uintAt(o.pparams(), 13)); // the second (key 16) did not apply
  }
}
