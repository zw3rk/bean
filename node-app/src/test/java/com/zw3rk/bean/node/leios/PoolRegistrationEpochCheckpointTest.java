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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * L-CERTFOLLOW C2 stamps ({@link LedgerState#leiosKeyStampFor}) must survive a ledger checkpoint.
 * They are the {@code bksRegisteredIn} epochs expiry is judged from. A restore that drops them
 * answers "unknown", and {@link LeiosLedgerCertVerifier#frozenKeyLookup} treats unknown as not
 * expired — so a key that had already aged out is seated again.
 */
final class PoolRegistrationEpochCheckpointTest {

  private static final long COMMITTEE_EPOCH = 400L;
  private static final long MAX_KEY_AGE = 374L;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static String hex(byte[] b) {
    return HexFormat.of().formatHex(b);
  }

  private static LedgerPoint pt(long slot) {
    return new LedgerPoint(slot, filled(32, (int) slot));
  }

  private static StakeSnapshot bare() {
    return new StakeSnapshot(Map.of(), Map.of());
  }

  private static PoolParameters params() {
    return new PoolParameters(
        1_000_000L,
        340_000_000L,
        Ratio.of(1, 50),
        Credential.keyHash(filled(28, 0x05)),
        List.of(),
        List.of());
  }

  private static void register(LedgerState s, byte[] poolId) {
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(new PoolRegistration(poolId, filled(32, 0x09), params())),
            List.of()));
  }

  /** Epoch 400, one pool whose parameters took effect at epoch 1, key frozen into the set. */
  private static LedgerState expiredKeyAtEpoch400(byte[] poolId) {
    LedgerState s = new LedgerState();
    s.seedSnapshots(bare(), bare(), bare(), 1L);
    register(s, poolId);
    PoolParameters keyed = params().withLeiosKey(Optional.of(new byte[] {0x01}));
    StakeSnapshot set =
        new StakeSnapshot(Map.of(), Map.of(), Map.of(), Map.of(hex(poolId), keyed));
    s.seedSnapshots(bare(), set, bare(), COMMITTEE_EPOCH);
    return s;
  }

  private static LedgerState restore(LedgerState src) {
    LedgerState restored = new LedgerState();
    restored.restore(
        LedgerStateCheckpointCodec.decode(LedgerStateCheckpointCodec.encode(src.snapshot())));
    return restored;
  }

  private static int versionOf(byte[] cbor) {
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    r.readArrayHeader();
    r.readTextString();
    return Math.toIntExact(r.readUInt());
  }

  private static long arityOf(byte[] cbor) {
    return new CborReader(MemorySegment.ofArray(cbor)).readArrayHeader();
  }

  /**
   * (-) Checkpoint and restore at epoch 400. The key was stamped at epoch 1 and {@code maxKeyAge}
   * is 374, so the seat must be keyless. Before the stamps are persisted the restore answers
   * "unknown" and the key is seated again.
   */
  @Test
  void expiredKeyIsKeylessAfterCheckpointRestore() {
    byte[] poolId = filled(28, 0xAA);
    String poolHex = hex(poolId);
    LedgerState live = expiredKeyAtEpoch400(poolId);
    assertEquals(COMMITTEE_EPOCH, live.currentEpoch());
    assertEquals(Optional.of(1L), live.leiosKeyStampFor(poolHex, COMMITTEE_EPOCH));
    assertTrue(
        LeiosLedgerCertVerifier.frozenKeyLookup(live, COMMITTEE_EPOCH, MAX_KEY_AGE)
            .apply(poolHex)
            .orElseThrow()
            .rawLeiosKey()
            .isEmpty(),
        "precondition: in memory the epoch-1 key is already expired at epoch 400");

    LedgerState restored = restore(live);
    assertEquals(COMMITTEE_EPOCH, restored.currentEpoch());
    Optional<PoolParameters> seat =
        LeiosLedgerCertVerifier.frozenKeyLookup(restored, COMMITTEE_EPOCH, MAX_KEY_AGE)
            .apply(poolHex);
    assertTrue(seat.isPresent(), "the pool keeps its seat");
    assertTrue(
        seat.get().rawLeiosKey().isEmpty(),
        "after checkpoint and restore at epoch 400, a key stamped at epoch 1 with maxKeyAge 374"
            + " must leave the seat keyless, but the key is still seated");
  }

  /**
   * (+) A v10 checkpoint (stamps present) re-encodes byte-exactly, and a reorg after restore undoes
   * only the stamp the rolled-back block added.
   */
  @Test
  void v10CheckpointReencodesByteExactlyAndReorgRestoresStamps() {
    byte[] poolA = filled(28, 0x11);
    byte[] poolB = filled(28, 0xAA);
    LedgerState live = new LedgerState();
    live.seedSnapshots(bare(), bare(), bare(), 1L);
    register(live, poolA);
    register(live, poolB);
    live.seedSnapshots(bare(), bare(), bare(), 4L);
    register(live, poolA); // re-registration takes effect at epoch 5
    Credential drep = Credential.keyHash(filled(28, 0x42));
    Credential staker = Credential.keyHash(filled(28, 0x43));
    live.seedDRepDeposits(Map.of(drep, 2_000_000L));
    live.seedDRepDelegators(Map.of(drep, Set.of(staker)));

    byte[] first = LedgerStateCheckpointCodec.encode(live.snapshot());
    assertEquals(
        17,
        versionOf(first),
        "the staged re-registration of poolA and the DRep delegators (reverse memberships, so the"
            + " exact account pointers must travel, Audit Wave E1) force checkpoint v17");
    assertEquals(32L, arityOf(first), "v17 is the v16 record plus the stakeDRep pointer map");
    LedgerState restored = restore(live);
    assertArrayEquals(
        first,
        LedgerStateCheckpointCodec.encode(restored.snapshot()),
        "v10 re-encodes byte-exactly");
    assertEquals(Optional.of(1L), restored.leiosKeyStampFor(hex(poolA), 2L));
    assertEquals(Optional.of(5L), restored.leiosKeyStampFor(hex(poolA), 6L));
    assertEquals(Optional.of(1L), restored.leiosKeyStampFor(hex(poolB), 6L));
    assertEquals(2_000_000L, restored.drepDeposits().get(drep));
    assertEquals(Set.of(staker), restored.delegatorsOf(drep));
    assertFalse(
        restored.drepDelegationCleared(staker),
        "the cleared-set is not checkpointed; a restored delegator is not 'cleared'");

    restored.seedSnapshots(bare(), bare(), bare(), 9L);
    restored.enableJournal(8);
    restored.beginBlock(pt(50));
    register(restored, poolB); // re-registration takes effect at epoch 10
    restored.commitBlock();
    assertEquals(Optional.of(10L), restored.leiosKeyStampFor(hex(poolB), 11L));
    restored.rollbackTo(pt(0));
    assertEquals(
        Optional.of(1L),
        restored.leiosKeyStampFor(hex(poolB), 11L),
        "reorg undo restores the checkpointed stamp and drops the one from the rolled-back block");
    assertEquals(Optional.of(5L), restored.leiosKeyStampFor(hex(poolA), 6L));
  }

  /**
   * (+) A v9 stream (recorded DRep deposits, no stamp field) still loads. The stamps stay unknown,
   * which is the pre-bump answer.
   */
  @Test
  void v9StreamLoadsWithUnknownStamps() {
    Credential drep = Credential.keyHash(filled(28, 0x42));
    LedgerState live = new LedgerState();
    live.seedDRepDeposits(Map.of(drep, 2_000_000L));
    byte[] v9 = LedgerStateCheckpointCodec.encode(live.snapshot());
    assertEquals(9, versionOf(v9), "no stamps: the stream stays v9");
    assertEquals(22L, arityOf(v9));

    LedgerState restored = restore(live);
    assertEquals(2_000_000L, restored.drepDeposits().get(drep));
    assertEquals(
        Optional.empty(),
        restored.leiosKeyStampFor(hex(filled(28, 0xAA)), COMMITTEE_EPOCH),
        "a v9 checkpoint has no stamps; expiry must treat them as unknown");
    assertTrue(
        restored.delegatorsOf(drep).isEmpty(),
        "a v9 checkpoint carries no delegators");
    assertFalse(
        restored.drepDelegationCleared(drep),
        "a missing delegator set is unknown, not 'nobody delegates'");
    assertArrayEquals(v9, LedgerStateCheckpointCodec.encode(restored.snapshot()));
  }

  /** (+) The per-block undo journal still puts a registration stamp back after a reorg. */
  @Test
  void reorgUndoRestoresStamps() {
    byte[] poolId = filled(28, 0xAA);
    String poolHex = hex(poolId);
    LedgerState s = new LedgerState();
    s.seedSnapshots(bare(), bare(), bare(), 1L);
    s.enableJournal(8);

    s.beginBlock(pt(1));
    register(s, poolId);
    s.commitBlock();
    assertEquals(Optional.of(1L), s.leiosKeyStampFor(poolHex, 2L));

    s.seedSnapshots(bare(), bare(), bare(), 4L);
    s.beginBlock(pt(2));
    register(s, poolId);
    s.commitBlock();
    assertEquals(Optional.of(5L), s.leiosKeyStampFor(poolHex, 6L), "re-registration stamps epoch 5");

    s.rollbackTo(pt(1));
    assertEquals(Optional.of(1L), s.leiosKeyStampFor(poolHex, 6L), "the epoch-5 stamp is undone");
    assertEquals(Optional.of(1L), s.leiosKeyStampFor(poolHex, 2L), "the epoch-1 stamp remains");

    s.rollbackTo(pt(0));
    assertEquals(Optional.empty(), s.leiosKeyStampFor(poolHex, 6L), "the first registration is undone");
  }
}
