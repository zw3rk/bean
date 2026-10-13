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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.PreConwayUpdateState.BoundaryResult;
import com.zw3rk.bean.ledger.conway.UpdateProposals.ParamsUpdate;
import com.zw3rk.bean.ledger.conway.UpdateProposals.Update;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Increment T5.4-C: the pre-Conway PPUP/UPEC genesis-quorum tally and epoch-routing state ({@link
 * PreConwayUpdateState}). Every vector is hand-computed and synthetic — no network, no oracle — so
 * the winner, the routing window, and the {@code 2·stabilityWindow} cutoff are all known by
 * construction (survey §5.4). Proposals are minimal {@code protocol_param_update} maps ({@code {0:
 * minFeeA}}) whose distinct byte identities drive the byte-exact quorum grouping ({@code
 * Upec.hs:118-147 votedValue}).
 */
final class PreConwayUpdateStateTest {

  private static final HexFormat HEX = HexFormat.of();

  // A modest test network: k=10, f=1/2 ⇒ stabilityWindow = ceiling(3·10 / (1/2)) = 60, so the
  // tail-window cutoff is 2·60 = 120 slots before the next epoch's first slot.
  private static final long K = 10;
  private static final Ratio F = Ratio.of(1, 2);
  private static final long STABILITY_WINDOW = 60;

  // The network of these tests: genesis keys gk(0) to gk(4), whose delegates sign every update
  // folded below (PreConwayStateFixture). The tests here are about routing and the tally.
  private static PreConwayUpdateState state(long quorum) {
    return PreConwayStateFixture.initial(K, F, quorum, gk(0), gk(1), gk(2), gk(3), gk(4));
  }

  /** Folds {@code update} as the update of a transaction the genesis delegates signed. */
  private static PreConwayUpdateState collect(
      PreConwayUpdateState s, Update update, long slot, long epoch, long firstSlotNextEpoch) {
    return PreConwayStateFixture.collect(s, update, slot, epoch, firstSlotNextEpoch);
  }

  /** A 28-byte genesis-key hash (hex) that is distinct per index — the proposals-map key. */
  private static String gk(int i) {
    byte[] h = new byte[28];
    Arrays.fill(h, (byte) i);
    return HEX.formatHex(h);
  }

  /**
   * A minimal {@code protocol_param_update = { 0: minFeeA }} decoded to its byte-exact identity.
   */
  private static ParamsUpdate ppu(long minFeeA) {
    byte[] raw = new CborWriter().writeMapHeader(1).writeUInt(0).writeUInt(minFeeA).toByteArray();
    return UpdateProposals.decodeParamsUpdate(raw);
  }

  /** An {@code update} carrying one genesis key's proposal at a target epoch. */
  private static Update update(int genesisKey, ParamsUpdate proposal, long targetEpoch) {
    return new Update(Map.of(gk(genesisKey), proposal), targetEpoch);
  }

  // A comfortably-early slot: current-epoch window (slot < tooLate), current epoch 0, next epoch
  // starts at 1000 so tooLate = 1000 - 120 = 880.
  private static final long CURRENT_EPOCH = 0;
  private static final long FIRST_SLOT_NEXT_EPOCH = 1000;
  private static final long EARLY_SLOT = 100;
  private static final long TOO_LATE = 880; // 1000 - 2*60

  private static PreConwayUpdateState collectEarly(
      PreConwayUpdateState s, int genesisKey, long fee) {
    return collect(
        s,
        update(genesisKey, ppu(fee), CURRENT_EPOCH),
        EARLY_SLOT,
        CURRENT_EPOCH,
        FIRST_SLOT_NEXT_EPOCH);
  }

  // ---- stability window (ceiling, not floor) -------------------------------------------------

  @Test
  void stabilityWindowIsCeilingNotFloor() {
    // Mainnet: k=2160, f=1/20 ⇒ 3·2160 / (1/20) = 6480·20 = 129600 (integral: floor == ceiling).
    assertEquals(129600, PreConwayUpdateState.computeStabilityWindow(2160, Ratio.of(1, 20)));
    // Non-integral: 3·1 / (2/7) = 21/2 = 10.5 ⇒ ceiling 11 (floor would give 10).
    assertEquals(11, PreConwayUpdateState.computeStabilityWindow(1, Ratio.of(2, 7)));
    // The test network value used throughout.
    assertEquals(STABILITY_WINDOW, PreConwayUpdateState.computeStabilityWindow(K, F));
  }

  // ---- quorum tally (votedValue) -------------------------------------------------------------

  @Test
  void exactlyQuorumIdenticalProposalsYieldsTheWinner() {
    ParamsUpdate winner = ppu(44);
    PreConwayUpdateState s = state(5);
    // Five distinct genesis keys each proposing the identical update.
    for (int i = 0; i < 5; i++) {
      s =
          collect(
              s,
              update(i, ppu(44), CURRENT_EPOCH),
              EARLY_SLOT,
              CURRENT_EPOCH,
              FIRST_SLOT_NEXT_EPOCH);
    }
    assertEquals(Optional.of(winner), s.tally());
  }

  @Test
  void quorumMinusOneIdenticalProposalsYieldsNothing() {
    PreConwayUpdateState s = state(5);
    for (int i = 0; i < 4; i++) {
      s = collectEarly(s, i, 44);
    }
    assertTrue(s.tally().isEmpty());
  }

  @Test
  void twoDistinctProposalsEachBelowQuorumYieldNothing() {
    // quorum 3: two keys vote A, two vote B ⇒ A=2, B=2, neither reaches 3.
    PreConwayUpdateState s = state(3);
    s = collectEarly(s, 0, 44);
    s = collectEarly(s, 1, 44);
    s = collectEarly(s, 2, 99);
    s = collectEarly(s, 3, 99);
    assertTrue(s.tally().isEmpty());
  }

  // ---- last-write-wins (union override right) ------------------------------------------------

  @Test
  void perGenesisKeyLastWriteWinsWithinAnEpoch() {
    PreConwayUpdateState s = state(3);
    // Three keys vote A ⇒ A reaches the quorum of 3.
    s = collectEarly(s, 0, 44);
    s = collectEarly(s, 1, 44);
    s = collectEarly(s, 2, 44);
    assertEquals(Optional.of(ppu(44)), s.tally());

    // Genesis key 0 re-votes B: its earlier A vote is overwritten (not added), so A drops to 2.
    s = collectEarly(s, 0, 99);
    assertEquals(ppu(99), s.proposals().get(gk(0)));
    assertEquals(3, s.proposals().size()); // still three genesis keys, not four
    assertTrue(s.tally().isEmpty()); // A=2, B=1 — nobody clears the quorum
  }

  // ---- tail-window routing + boundary promotion ----------------------------------------------

  @Test
  void tailWindowProposalRoutesToFutureAndAppliesOneBoundaryLater() {
    PreConwayUpdateState s = state(2);
    // Two identical proposals in the tail window (slot >= tooLate) targeting the NEXT epoch.
    Update a = update(0, ppu(77), CURRENT_EPOCH + 1);
    Update b = update(1, ppu(77), CURRENT_EPOCH + 1);
    s = collect(s, a, TOO_LATE, CURRENT_EPOCH, FIRST_SLOT_NEXT_EPOCH);
    s = collect(s, b, TOO_LATE + 5, CURRENT_EPOCH, FIRST_SLOT_NEXT_EPOCH);

    // They land in futureProposals, not the current set — so this epoch's tally is empty.
    assertTrue(s.proposals().isEmpty());
    assertEquals(2, s.futureProposals().size());
    assertTrue(s.tally().isEmpty());

    // First boundary: no current winner, but futures are promoted into proposals.
    BoundaryResult b1 = s.atEpochBoundary();
    assertTrue(b1.winner().isEmpty());
    assertEquals(2, b1.next().proposals().size());
    assertTrue(b1.next().futureProposals().isEmpty());

    // Now (one boundary later) the promoted proposals clear the quorum of 2.
    assertEquals(Optional.of(ppu(77)), b1.next().tally());
  }

  @Test
  void boundaryTalliesCurrentThenPromotesFutureAndEmptiesFuture() {
    PreConwayUpdateState s = state(2);
    // Two identical current-epoch proposals (a winner) ...
    s = collectEarly(s, 0, 44);
    s = collectEarly(s, 1, 44);
    // ... plus one distinct future proposal in the tail window.
    s =
        collect(
            s,
            update(2, ppu(88), CURRENT_EPOCH + 1),
            TOO_LATE,
            CURRENT_EPOCH,
            FIRST_SLOT_NEXT_EPOCH);

    BoundaryResult r = s.atEpochBoundary();
    // The winner comes from the OLD current proposals, not the future one.
    assertEquals(Optional.of(ppu(44)), r.winner());
    // Promotion: the single future proposal becomes the sole current proposal; future is emptied.
    assertEquals(Map.of(gk(2), ppu(88)), r.next().proposals());
    assertTrue(r.next().futureProposals().isEmpty());
  }

  // ---- the 2·stabilityWindow cutoff (+/-) ----------------------------------------------------

  @Test
  void slotJustBeforeTooLateRoutesToCurrentEpoch() {
    PreConwayUpdateState s = state(1);
    // slot = tooLate - 1 is still early ⇒ current-epoch window, target must be the current epoch.
    PreConwayUpdateState after =
        collect(
            s,
            update(0, ppu(44), CURRENT_EPOCH),
            TOO_LATE - 1,
            CURRENT_EPOCH,
            FIRST_SLOT_NEXT_EPOCH);
    assertEquals(1, after.proposals().size());
    assertTrue(after.futureProposals().isEmpty());
    // With quorum 1 it applies this very boundary.
    assertEquals(Optional.of(ppu(44)), after.tally());
  }

  @Test
  void slotAtTooLateRoutesToNextEpoch() {
    PreConwayUpdateState s = state(1);
    // slot = tooLate is in the tail window ⇒ future set, target must be currentEpoch + 1.
    PreConwayUpdateState after =
        collect(
            s,
            update(0, ppu(44), CURRENT_EPOCH + 1),
            TOO_LATE,
            CURRENT_EPOCH,
            FIRST_SLOT_NEXT_EPOCH);
    assertTrue(after.proposals().isEmpty());
    assertEquals(1, after.futureProposals().size());
    assertTrue(after.tally().isEmpty()); // nothing in the current set to tally
  }

  @Test
  void wrongTargetEpochInCurrentWindowThrows() {
    PreConwayUpdateState s = state(1);
    // Early slot (current window) but the update targets the NEXT epoch ⇒ PPUpdateWrongEpoch.
    assertThrows(
        IllegalArgumentException.class,
        () ->
            collect(
                s,
                update(0, ppu(44), CURRENT_EPOCH + 1),
                EARLY_SLOT,
                CURRENT_EPOCH,
                FIRST_SLOT_NEXT_EPOCH));
  }

  @Test
  void wrongTargetEpochInTailWindowThrows() {
    PreConwayUpdateState s = state(1);
    // Tail-window slot but the update targets the CURRENT epoch ⇒ PPUpdateWrongEpoch.
    assertThrows(
        IllegalArgumentException.class,
        () ->
            collect(
                s,
                update(0, ppu(44), CURRENT_EPOCH),
                TOO_LATE,
                CURRENT_EPOCH,
                FIRST_SLOT_NEXT_EPOCH));
  }

  // ---- immutability / snapshot-friendliness (for T5.4-F journaling) --------------------------

  @Test
  void collectDoesNotMutateTheReceiver() {
    PreConwayUpdateState empty = state(3);
    PreConwayUpdateState after = collectEarly(empty, 0, 44);
    // The original snapshot is untouched — a journaling layer can roll back to it by reference.
    assertTrue(empty.proposals().isEmpty());
    assertFalse(after.proposals().isEmpty());
    assertEquals(state(3), empty); // still equal to a fresh initial state
  }
}
