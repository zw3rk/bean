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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.diagnostics.checkpoint.PulserFreezeSidecarStore;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.Role;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeMember;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.SpoStake;
import com.zw3rk.bean.ledger.conway.VoteTally.DefaultVote;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.network.protocols.Point;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The pulser sidecar is not the gov codec. Its header point must match the checkpoint. A matching
 * sidecar restores the freeze taken at the boundary into that epoch, so a mid-epoch resume does
 * not ratify votes cast during the epoch.
 */
final class Regression_ws30_pulser_sidecar {

  private static final EpochSchedule EPOCHS = new EpochSchedule(100, 0, 0, 100);
  private static final long E = 5;

  @Test
  void pointMismatchIsIgnoredAndAMatchDoesNotRatifyEpochVotes() throws Exception {
    Point inside = Point.at(EPOCHS.firstSlotOf(E) + 40, filled(32, 9));
    Point other = Point.at(inside.slotNo(), filled(32, 8));
    RatifyMonitor source = monitor(new ArrayList<>());
    source.seedEmptyEraEntryPulser(E, pparams(), GovRelation.ROOT);
    byte[] payload = source.exportPulserSidecar(inside).orElseThrow();

    Path dir = Files.createTempDirectory("ws30-pulser");
    try {
      PulserFreezeSidecarStore.write(dir, inside, payload);
      assertFalse(
          RatifyMonitor.checkpointCarriesPulserFreeze(dir, other),
          "a sidecar for a different point is not a freeze for this checkpoint");
      assertTrue(RatifyMonitor.checkpointCarriesPulserFreeze(dir, inside));

      List<GovActionId> pruned = new ArrayList<>();
      RatifyMonitor resumed = monitor(pruned);
      byte[] loaded = PulserFreezeSidecarStore.load(dir, inside).orElseThrow();
      assertTrue(resumed.installPulserSidecar(inside, loaded));
      resumed.captureGovernanceBeforeCrossingBlock(E);
      resumed.applyBlock(point(E, 40), new byte[0]);
      assertTrue(
          pruned.isEmpty(),
          "the restored freeze is the pre-epoch pulser; this epoch's votes are not pruned now");
      assertTrue(
          resumed.enactedIdsForEpoch(E + 1).isEmpty(),
          "the next boundary consumes the sidecar, not the live gov; enacted "
              + resumed.enactedIdsForEpoch(E + 1));
    } finally {
      try (var walk = Files.walk(dir)) {
        walk.sorted(Comparator.reverseOrder())
            .forEach(
                p -> {
                  try {
                    Files.deleteIfExists(p);
                  } catch (Exception ignored) {
                    // best-effort temp cleanup
                  }
                });
      }
    }
  }

  @Test
  void stakeCommitteeAndProposalsRoundTrip() {
    DRep drep = new DRep.Credentialed(key((byte) 3));
    Credential pool = key((byte) 4);
    Inputs inputs =
        new Inputs(
            new DRepStakeDistribution(Map.of(drep, 1_000_000L, new DRep.Abstain(), 5L)),
            cred -> false,
            List.of(new SpoStake(pool, 50L, DefaultVote.ABSTAIN)),
            50L,
            new CommitteeState(
                List.of(new CommitteeMember(Optional.of(key((byte) 2)), true)),
                Ratio.of(1, 2),
                true,
                true),
            id -> 9L,
            7L);
    byte[] raw =
        PulserFreezeSidecarCodec.encode(E, voted(), inputs, new byte[] {1, 2}, GovRelation.ROOT);
    PulserFreezeSidecarCodec.Decoded decoded = PulserFreezeSidecarCodec.decode(raw);
    assertEquals(E, decoded.epoch());
    assertEquals(1_000_000L, decoded.inputs().dRepDistribution().stakeOf(drep));
    assertEquals(5L, decoded.inputs().dRepDistribution().stakeOf(new DRep.Abstain()));
    assertEquals(50L, decoded.inputs().spoStakes().get(0).stake());
    assertEquals(DefaultVote.ABSTAIN, decoded.inputs().spoStakes().get(0).defaultVote());
    assertEquals(7L, decoded.inputs().treasury());
    assertTrue(decoded.inputs().committee().members().get(0).active());
    assertEquals(List.of(proposalId()), new ArrayList<>(decoded.gov().tabledProposals().keySet()));
    assertEquals(9L, decoded.inputs().expiresAfter().applyAsLong(proposalId()));
  }

  private static RatifyMonitor monitor(List<GovActionId> enacted) {
    return RatifyMonitor.pointAware(
        EPOCHS,
        1L,
        GovRelation.ROOT,
        () -> voted(),
        () ->
            VoteDelegationState.restore(
                Map.of(staker(), new DRep.Credentialed(drep())), Set.of(drep())),
        cred -> cred.equals(staker()) ? 100L : 0L,
        () -> Map.of(pool(), 100L),
        Regression_ws30_pulser_sidecar::pparams,
        epoch ->
            new Inputs(
                new DRepStakeDistribution(Map.of()),
                cred -> false,
                List.of(),
                0L,
                new CommitteeState(
                    List.of(new CommitteeMember(Optional.of(hot()), true)),
                    Ratio.of(1, 2),
                    true,
                    true),
                id -> 1_000_000L,
                GovernanceEnactment.UNBOUNDED_TREASURY),
        (epoch, pp) -> {},
        (point, outcome) -> enacted.addAll(outcome.enactedIds()));
  }

  private static GovState voted() {
    Map<Voter, Vote> votes = new LinkedHashMap<>();
    votes.put(new Voter(Role.CC_HOT_KEY, hot().hash()), Vote.YES);
    votes.put(new Voter(Role.DREP_KEY, drep().hash()), Vote.YES);
    votes.put(new Voter(Role.POOL_KEY, pool().hash()), Vote.YES);
    byte[] account = new byte[29];
    account[0] = (byte) 0xE1;
    GovAction action = new GovAction.TreasuryWithdrawals(List.of(account), 1L);
    return GovState.seeded(
        Map.of(proposalId(), new ProposalProcedure(0, new byte[0], action)),
        Map.of(proposalId(), votes));
  }

  private static GovActionId proposalId() {
    byte[] tx = new byte[32];
    tx[0] = 7;
    return new GovActionId(tx, 0);
  }

  private static LedgerPoint point(long epoch, int slotOffset) {
    byte[] hash = new byte[32];
    hash[0] = 2;
    hash[1] = (byte) slotOffset;
    return new LedgerPoint(
        EPOCHS.shelleyFirstSlot()
            + (epoch - EPOCHS.shelleyFirstEpoch()) * EPOCHS.shelleyEpochLength()
            + slotOffset,
        hash);
  }

  private static Credential hot() {
    return key((byte) 2);
  }

  private static Credential drep() {
    return key((byte) 3);
  }

  private static Credential pool() {
    return key((byte) 4);
  }

  private static Credential staker() {
    return key((byte) 5);
  }

  private static Credential key(byte b) {
    return Credential.keyHash(filled(28, b));
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] pparams() {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i < 31; i++) {
      if (i == 12) {
        w.writeArrayHeader(2).writeUInt(10).writeUInt(0);
      } else if (i == 22) {
        w.writeArrayHeader(5);
        for (int k = 0; k < 5; k++) {
          unit(w);
        }
      } else if (i == 23) {
        w.writeArrayHeader(10);
        for (int k = 0; k < 10; k++) {
          unit(w);
        }
      } else {
        w.writeUInt(0);
      }
    }
    return w.toByteArray();
  }

  private static void unit(CborWriter w) {
    w.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(2);
  }
}
