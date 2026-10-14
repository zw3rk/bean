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
package com.zw3rk.bean.consensus.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepActivity;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * X18: a governance tracker armed for a fold from genesis starts the DRep expiries at the chain's
 * Conway translation, and folds the DRep rules there at protocol major 9.
 *
 * <p>Upstream builds the Conway {@code VState} from {@code def} at the translation (cardano-ledger
 * {@code a8202cd7f3} {@code Conway/Translation.hs:156-163}; the relays' {@code
 * cardano-ledger-conway-1.22.1.0} {@code :153-160}; {@code State/VState.hs:75-76} in both), counts
 * the entry boundary as a dormant epoch when no proposal is tabled ({@code Rules/Epoch.hs:201-205}
 * at {@code :345}; relays {@code :204-208} at {@code :348}), and in the bootstrap phase, major 9
 * ({@code Conway/Era.hs:257-258}; relays {@code :175-176}), sets a registered DRep's expiry to
 * {@code epoch + dRepActivity} without the counter ({@code Rules/GovCert.hs:278-292}; relays {@code
 * :281-295}). Here an epoch is 100 slots, {@code dRepActivity} is 20, and the tracker holds the
 * Shelley genesis major 6, as a fold from genesis of preview does. Each block's epoch tick counts a
 * dormant epoch, as the RATIFY monitor does at a boundary with no proposal.
 */
final class Regression_x18_tracker_starts_drep_activity_at_the_conway_translation {

  private static final long ACTIVITY = 20L;
  private static final byte[] D1 = fill(28, 0xD1);
  private static final byte[] D2 = fill(28, 0xD2);

  @Test
  void theFirstBlockPastEpochZeroIsTheTranslation() {
    AtomicInteger hook = new AtomicInteger();
    GovernanceTracker t = tracker(GovState.EMPTY);
    t.trackDRepActivityFromConwayTranslation(hook::incrementAndGet);

    fold(t, 205, registerTx(1, D1)); // epoch 2, the chain's first Conway block
    DRepActivity a = t.govState().drepActivity();
    assertTrue(a.tracked(), "tracked from the translation");
    assertEquals(1L, a.numDormantEpochs(), "the entry boundary is counted on the empty state");
    assertEquals(2 + ACTIVITY, expiry(a, D1), "reg_drep at major 9: no counter subtracted");
    assertEquals(1, hook.get(), "the translation hook ran once");

    fold(t, 305, registerTx(2, D2)); // epoch 3
    a = t.govState().drepActivity();
    assertEquals(2L, a.numDormantEpochs());
    assertEquals(3 + ACTIVITY, expiry(a, D2), "still major 9 after the translation");
    assertEquals(1, hook.get(), "only the first block is the translation");
  }

  @Test
  void aRollbackBelowTheTranslationUndoesItAndTheRefoldTranslatesAgain() {
    AtomicInteger hook = new AtomicInteger();
    GovernanceTracker t = tracker(GovState.EMPTY);
    t.trackDRepActivityFromConwayTranslation(hook::incrementAndGet);
    fold(t, 205, registerTx(1, D1));

    t.rollbackTo(point(150));
    assertFalse(t.govState().drepActivity().tracked(), "below the translation: untracked again");

    fold(t, 205, registerTx(1, D1));
    DRepActivity a = t.govState().drepActivity();
    assertTrue(a.tracked(), "the re-folded block is the translation again");
    assertEquals(1L, a.numDormantEpochs());
    assertEquals(2 + ACTIVITY, expiry(a, D1));
    assertEquals(2, hook.get());
  }

  /** The valid neighbour: a chain whose first block is in epoch 0 starts in Conway. */
  @Test
  void aChainWhoseFirstBlockIsInEpochZeroIsNotTranslated() {
    AtomicInteger hook = new AtomicInteger();
    GovernanceTracker t = tracker(GovState.EMPTY);
    t.trackDRepActivityFromConwayTranslation(hook::incrementAndGet);
    fold(t, 10, registerTx(1, D1));
    fold(t, 205, registerTx(2, D2));
    assertFalse(t.govState().drepActivity().tracked(), "no translation inside the chain");
    assertEquals(0, hook.get());
  }

  /** The valid neighbour: a snapshot boot whose seed did not decode is not armed and stays so. */
  @Test
  void anUnarmedUntrackedTrackerStaysUntracked() {
    GovernanceTracker t = tracker(GovState.EMPTY);
    fold(t, 205, registerTx(1, D1));
    assertFalse(t.govState().drepActivity().tracked());
  }

  /** The valid neighbour: a tracked seed is kept, and its DRep rules fold at the enacted major. */
  @Test
  void aTrackedSeedIsLeftAlone() {
    AtomicInteger hook = new AtomicInteger();
    Credential seeded = Credential.keyHash(fill(28, 0xD0));
    GovernanceTracker t =
        tracker(GovState.EMPTY.withDRepActivity(DRepActivity.of(Map.of(seeded, 7L), 3L)));
    t.trackDRepActivityFromConwayTranslation(hook::incrementAndGet);
    fold(t, 205, registerTx(1, D1));
    DRepActivity a = t.govState().drepActivity();
    assertEquals(7L, a.expiryOf(seeded).orElseThrow(), "the seed's DRep is kept");
    assertEquals(4L, a.numDormantEpochs());
    assertEquals(2 + ACTIVITY - 4, expiry(a, D1), "major 6 is not the bootstrap phase");
    assertEquals(0, hook.get());
  }

  // ---- fixtures --------------------------------------------------------------------------------

  private static GovernanceTracker tracker(GovState seed) {
    GovernanceTracker t =
        new GovernanceTracker(seed, VoteDelegationState.EMPTY, slot -> slot / 100, () -> 6L);
    t.setDRepActivity(() -> ACTIVITY);
    t.seedProtocolMajor(6);
    return t;
  }

  /** One block at {@code slot} whose epoch tick counts a dormant epoch. */
  private static void fold(GovernanceTracker t, long slot, byte[]... txBodies) {
    t.foldAtTick(t::countDormantEpoch, () -> t.applyBlock(point(slot), conwayBlock(txBodies)));
  }

  private static long expiry(DRepActivity a, byte[] dRep) {
    return a.expiryOf(Credential.keyHash(dRep)).orElseThrow();
  }

  private static LedgerPoint point(long slot) {
    byte[] hash = new byte[32];
    hash[0] = (byte) slot;
    hash[1] = (byte) (slot >> 8);
    return new LedgerPoint(slot, hash);
  }

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** {@code { 0: [], 1: [], 2: fee, 4: [reg_drep] }}; the fee tells two bodies apart. */
  private static byte[] registerTx(long fee, byte[] drep) {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeArrayHeader(0)
            .writeUInt(1)
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(fee)
            .writeUInt(4)
            .writeArrayHeader(1);
    w.writeArrayHeader(4).writeUInt(16); // reg_drep_cert = (16, drep_credential, coin, anchor)
    w.writeArrayHeader(2).writeUInt(0).writeBytes(drep);
    return w.writeUInt(2_000_000L).writeNull().toByteArray();
  }

  /** A Conway block: {@code [7, [header, bodies, witness sets, auxiliary data, invalid]]}. */
  private static byte[] conwayBlock(byte[]... txBodies) {
    CborWriter b =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(header())
            .writeArrayHeader(txBodies.length);
    for (byte[] body : txBodies) {
      b.writeEncoded(body);
    }
    b.writeArrayHeader(txBodies.length);
    for (int i = 0; i < txBodies.length; i++) {
      b.writeMapHeader(0);
    }
    return b.writeMapHeader(0).writeArrayHeader(0).toByteArray();
  }

  private static byte[] header() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1)
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeArrayHeader(2)
        .writeBytes(new byte[64])
        .writeBytes(new byte[80])
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeArrayHeader(4)
        .writeBytes(new byte[32])
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(new byte[64])
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(new byte[448])
        .toByteArray();
  }
}
