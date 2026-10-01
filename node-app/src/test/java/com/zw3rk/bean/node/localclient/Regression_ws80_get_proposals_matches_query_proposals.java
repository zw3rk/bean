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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.ChainReader.ServedHeader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * WS80 (owner decision 2026-10-01): {@code GetProposals} answers what a stock node's {@code
 * queryProposals} answers (cardano-ledger {@code a8202cd7f3} {@code
 * libs/cardano-ledger-api/src/Cardano/Ledger/Api/State/Query.hs:417-432}): the proposals the DRep
 * pulser holds — the proposals and votes at the boundary into the tip's epoch, after that
 * boundary's removals ({@code setFreshDRepPulsingState}, {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Governance.hs:487}, {@code :510}) — filtered to the
 * requested ids when the set is not empty.
 *
 * <p>Before WS80 bean ignored the ids and served the live proposals: the snapshot's (with the votes
 * at the snapshot point) plus every proposal a followed block tabled since, with live votes. On the
 * real mainnet epoch-652 snapshot all four proposals' pulser {@code GovActionState} differ from the
 * live ones ({@code logs/ws80-pulser-diff.log}).
 */
class Regression_ws80_get_proposals_matches_query_proposals {

  private static final HexFormat HEX = HexFormat.of();
  private static final long SNAPSHOT_EPOCH = 600;

  private static final byte[] TX_A = bytes32(0xa1);
  private static final byte[] TX_B = bytes32(0xb2);
  private static final byte[] TX_C = bytes32(0xc3);
  private static final byte[] TX_D = bytes32(0xd4);
  private static final GovActionId A = new GovActionId(TX_A, 0);
  private static final GovActionId B = new GovActionId(TX_B, 0);
  private static final GovActionId C = new GovActionId(TX_C, 0);
  private static final GovActionId D = new GovActionId(TX_D, 0);
  private static final byte[] DREP_X = bytes28(0x31);
  private static final byte[] DREP_Y = bytes28(0x32);

  private static byte[] bytes32(int b) {
    byte[] out = new byte[32];
    java.util.Arrays.fill(out, (byte) b);
    return out;
  }

  private static byte[] bytes28(int b) {
    byte[] out = new byte[28];
    java.util.Arrays.fill(out, (byte) b);
    return out;
  }

  /** An InfoAction proposal procedure, stock-encoded; {@code tag} varies the anchor hash. */
  private static String procedure(int tag) {
    return "841a000f4240581de1"
        + "11".repeat(28)
        + "8106"
        + "8268"
        + "68747470733a2f2f"
        + "5820"
        + String.format("%02x", tag).repeat(32);
  }

  /** A stock {@code GovActionState} with at most one DRep-key vote (Yes). */
  private static String gas(byte[] tx, String drepVoter, String procedure, int in, int expires) {
    String drepVotes = drepVoter == null ? "a0" : "a1" + "8200581c" + drepVoter + "01";
    return "87"
        + "825820"
        + HEX.formatHex(tx)
        + "00"
        + "a0"
        + drepVotes
        + "a0"
        + procedure
        + "19"
        + String.format("%04x", in)
        + "19"
        + String.format("%04x", expires);
  }

  private static ChainReader tipAt(long slot) {
    return new ChainReader() {
      @Override
      public Tip tip() {
        return new Tip(Point.at(slot, new byte[32]), 1);
      }

      @Override
      public Optional<Point> findIntersect(List<Point> points) {
        return Optional.empty();
      }

      @Override
      public Optional<ServedHeader> nextHeader(Point cursor) {
        return Optional.empty();
      }

      @Override
      public Optional<byte[]> block(Point point) {
        return Optional.empty();
      }
    };
  }

  private static Governance.ProposalProcedure info() {
    return new Governance.ProposalProcedure(
        1_000_000L, new byte[29], new Governance.GovAction.InfoAction());
  }

  private static Map<Governance.Voter, Governance.Vote> yesBy(byte[] drep) {
    return Map.of(new Governance.Voter(Governance.Role.DREP_KEY, drep), Governance.Vote.YES);
  }

  /** {@code Set GovActionId} query argument. */
  private static byte[] ids(GovActionId... ids) {
    StringBuilder b = new StringBuilder("d90102").append(String.format("%02x", 0x80 | ids.length));
    for (GovActionId id : ids) {
      b.append("825820").append(HEX.formatHex(id.txId())).append("00");
    }
    return HEX.parseHex(b.toString());
  }

  /** Tabled proposals in the given (insertion) order. */
  private static LinkedHashMap<GovActionId, Governance.ProposalProcedure> tabled(
      GovActionId... ids) {
    LinkedHashMap<GovActionId, Governance.ProposalProcedure> m = new LinkedHashMap<>();
    for (GovActionId id : ids) {
      m.put(id, info());
    }
    return m;
  }

  /** The live state in epoch 600: A (X voted, after the boundary), B, and C tabled in 600. */
  private static final GovState LIVE_600 =
      GovState.restore(
          tabled(A, B, C),
          Map.of(A, yesBy(DREP_X)),
          Map.of(C, new GovState.ProposalMeta(600, 606, HEX.parseHex(procedure(0xcc)))));

  /**
   * The live state in epoch 601: B removed at the boundary, D tabled in 601, and DRep Y voted on C
   * in 601.
   */
  private static final GovState LIVE_601 =
      GovState.restore(
          tabled(A, C, D),
          Map.of(A, yesBy(DREP_X), C, yesBy(DREP_Y)),
          Map.of(
              C, new GovState.ProposalMeta(600, 606, HEX.parseHex(procedure(0xcc))),
              D, new GovState.ProposalMeta(601, 607, HEX.parseHex(procedure(0xdd)))));

  /**
   * The query state of a node booted from a snapshot in epoch 600: in the snapshot, A is tabled and
   * has DRep X's vote, cast after the boundary (so the pulser's A has no votes), and B is tabled
   * without votes.
   */
  private static SnapshotNodeQueryState snapshotNode(
      long tipSlot, GovState live, Optional<GovState> freeze601) {
    Map<GovActionId, byte[]> omap = new LinkedHashMap<>();
    omap.put(A, HEX.parseHex(gas(TX_A, HEX.formatHex(DREP_X), procedure(0xaa), 598, 604)));
    omap.put(B, HEX.parseHex(gas(TX_B, null, procedure(0xbb), 599, 605)));
    Map<GovActionId, byte[]> pulser = new LinkedHashMap<>();
    pulser.put(A, HEX.parseHex(gas(TX_A, null, procedure(0xaa), 598, 604)));
    pulser.put(B, HEX.parseHex(gas(TX_B, null, procedure(0xbb), 599, 605)));
    SnapshotNodeQueryState s = new SnapshotNodeQueryState(null, null, tipAt(tipSlot), true);
    s.bindProposals(omap, () -> live.tabledProposals().keySet(), () -> live);
    s.bindSnapshotPulser(SNAPSHOT_EPOCH, pulser);
    s.bindPulserProposals(
        epoch -> epoch == 601 ? freeze601 : Optional.empty(), slot -> slot / 1000);
    return s;
  }

  @Test
  void inTheSnapshotEpochTheSnapshotPulserIsServed() {
    SnapshotNodeQueryState s = snapshotNode(600_500, LIVE_600, Optional.empty());
    assertEquals(
        "82"
            + gas(TX_A, null, procedure(0xaa), 598, 604)
            + gas(TX_B, null, procedure(0xbb), 599, 605),
        HEX.formatHex(s.proposalsCbor(HEX.parseHex("d9010280"))),
        "the pulser's proposals and votes, not the live ones, and not C tabled this epoch");
  }

  @Test
  void theRequestedIdsFilterTheAnswer() {
    SnapshotNodeQueryState s = snapshotNode(600_500, LIVE_600, Optional.empty());
    assertEquals(
        "81" + gas(TX_B, null, procedure(0xbb), 599, 605), HEX.formatHex(s.proposalsCbor(ids(B))));
    assertEquals("80", HEX.formatHex(s.proposalsCbor(ids(C))), "C is not in the pulser");
  }

  /**
   * After the boundary into 601 the RATIFY monitor's freeze is served: its proposals in its order,
   * its votes (X's vote on A, cast in 600), and each proposal's procedure and epochs — from the
   * snapshot for A (a snapshot proposal has no meta) and from the meta for C. Not D (tabled in
   * 601), not DRep Y's vote on C (cast in 601), not B (removed at the boundary).
   */
  @Test
  void afterABoundaryTheMonitorsPulserFreezeIsServed() {
    GovState freeze =
        GovState.restore(
            tabled(A, C),
            Map.of(A, yesBy(DREP_X)),
            Map.of(C, new GovState.ProposalMeta(600, 606, HEX.parseHex(procedure(0xcc)))));
    SnapshotNodeQueryState s = snapshotNode(601_200, LIVE_601, Optional.of(freeze));
    assertEquals(
        "82"
            + gas(TX_A, HEX.formatHex(DREP_X), procedure(0xaa), 598, 604)
            + gas(TX_C, null, procedure(0xcc), 600, 606),
        HEX.formatHex(s.proposalsCbor(HEX.parseHex("d9010280"))));
    assertEquals(
        "81" + gas(TX_C, null, procedure(0xcc), 600, 606),
        HEX.formatHex(s.proposalsCbor(ids(C, D))));
  }
}
