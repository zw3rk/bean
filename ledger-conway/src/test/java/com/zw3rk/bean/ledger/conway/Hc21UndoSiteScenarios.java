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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * HC21: journaled scenarios for the undo sites no other journaled ledger-conway test verifies
 * inside a block frame: pointer stake (set, put, remove, consume), a recorded pool deposit, a
 * cancelled retirement, a cleared W42 voting-key stamp, a decentralisation update and a tabled
 * proposal's deposit. {@link Regression_hc21_every_undo_site_keeps_a_typed_prior} runs them under
 * the pin self-check; on their own they assert each pinned state against a fingerprint taken at
 * the point, including after rollbacks that orphan it.
 */
final class Hc21UndoSiteScenarios {

  private static final long COIN = 10_000_000L;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static LedgerPoint point(long slot) {
    return new LedgerPoint(slot, filled(32, (int) (slot & 0x7f)));
  }

  private static LedgerPoint fork(long slot) {
    return new LedgerPoint(slot, filled(32, 0x80 | (int) (slot & 0x7f)));
  }

  private static Credential key(int b) {
    return Credential.keyHash(filled(28, b));
  }

  private static void writeCred(CborWriter w, Credential c) {
    w.writeArrayHeader(2).writeUInt(c.isScript() ? 1 : 0).writeBytes(c.hash());
  }

  private static byte[] regCert(Credential c, long deposit) {
    CborWriter w = new CborWriter().writeArrayHeader(3).writeUInt(7);
    writeCred(w, c);
    return w.writeUInt(deposit).toByteArray();
  }

  private static byte[] unregCert(Credential c, long refund) {
    CborWriter w = new CborWriter().writeArrayHeader(3).writeUInt(8);
    writeCred(w, c);
    return w.writeUInt(refund).toByteArray();
  }

  private static byte[] delegCert(Credential c, byte[] poolId) {
    CborWriter w = new CborWriter().writeArrayHeader(3).writeUInt(2);
    writeCred(w, c);
    return w.writeBytes(poolId).toByteArray();
  }

  private static byte[] rewardAccount(int b) {
    byte[] a = new byte[29];
    a[0] = (byte) 0xE0;
    Arrays.fill(a, 1, 29, (byte) b);
    return a;
  }

  private static byte[] poolRegCert(byte[] poolId, byte[] vrf, long cost) {
    return new CborWriter()
        .writeArrayHeader(9)
        .writeUInt(3)
        .writeBytes(poolId)
        .writeBytes(vrf)
        .writeUInt(1_000L)
        .writeUInt(cost)
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeUInt(50)
        .writeBytes(rewardAccount(0x91))
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .toByteArray();
  }

  private static byte[] poolRetireCert(byte[] poolId, long epoch) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeUInt(4)
        .writeBytes(poolId)
        .writeUInt(epoch)
        .toByteArray();
  }

  private static StakeDelegationCerts.TxStakeCerts certs(byte[]... certs) {
    CborWriter w = new CborWriter().writeMapHeader(1).writeUInt(4).writeArrayHeader(certs.length);
    for (byte[] c : certs) {
      w.writeEncoded(c);
    }
    return StakeDelegationCerts.fromTxBody(w.toByteArray());
  }

  private static byte[] pointerAddress(int payByte, long slot, int txIx, int certIx) {
    byte[] a = new byte[1 + 28 + 3];
    a[0] = 0x40;
    Arrays.fill(a, 1, 29, (byte) payByte);
    a[29] = (byte) slot;
    a[30] = (byte) txIx;
    a[31] = (byte) certIx;
    return a;
  }

  /** The state's checkpoint bytes plus the stake maps the checkpoint leaves out. */
  private static List<Object> fingerprint(LedgerState s) {
    return List.of(
        java.util.HexFormat.of().formatHex(LedgerStateCheckpointCodec.encode(s.snapshot())),
        Map.copyOf(s.incrementalStakeByCredential()),
        Map.copyOf(s.incrementalStakeByPointer()));
  }

  /** Commit one journaled block at {@code at}; return the fingerprint of the state it left. */
  private static List<Object> block(LedgerState s, LedgerPoint at, Runnable body) {
    s.beginBlock(at);
    body.run();
    s.commitBlock();
    return fingerprint(s);
  }

  private static void assertPinned(LedgerState s, LedgerState.Pin pin, List<Object> expected) {
    assertEquals(expected, fingerprint(s.viewOf(pin)), "the view at " + pin.point());
  }

  @Test
  void pointerStakeIsPinnedAcrossProduceConsumeDeregisterAndOrphaningRollbacks() {
    Credential c = key(0x33);
    byte[] pool = filled(28, 0xCC);
    LedgerState s = new LedgerState();
    s.enableJournal(16);
    byte[] producer = filled(32, 0xA4);
    List<Object> afterRegistration =
        block(
            s,
            point(10),
            () -> {
              s.setPointerStakeActive(true);
              s.applyStakeCerts(
                  certs(
                      regCert(c, 500L),
                      delegCert(c, pool),
                      poolRegCert(pool, filled(32, 0xBA), 340L)),
                  10L,
                  0);
            });
    List<Object> afterProduce =
        block(
            s,
            point(11),
            () ->
                s.applyTransaction(
                    new Transaction(
                        producer,
                        List.of(),
                        List.of(
                            new Transaction.Output(
                                pointerAddress(0x24, 10L, 0, 0), Transaction.Value.ada(COIN))),
                        0L)));
    LedgerState.Pin atRegistration = s.pinAt(point(10)).orElseThrow();
    LedgerState.Pin atProduce = s.pinAt(point(11)).orElseThrow();
    List<Object> afterConsume =
        block(
            s,
            point(12),
            () ->
                s.applyTransaction(
                    new Transaction(
                        filled(32, 0xB4),
                        List.of(new Transaction.Input(producer, 0)),
                        List.of(),
                        0L)));
    LedgerState.Pin atConsume = s.pinAt(point(12)).orElseThrow();
    block(s, point(13), () -> s.applyStakeCerts(certs(unregCert(c, 500L)), 13L, 0));
    assertPinned(s, atRegistration, afterRegistration);
    assertPinned(s, atProduce, afterProduce);
    assertPinned(s, atConsume, afterConsume);
    // Orphan the consume and the deregistration, then fold a competing branch past their slots.
    s.rollbackTo(point(11));
    assertEquals(afterProduce, fingerprint(s), "the rollback restores the produce state");
    block(s, fork(12), () -> s.setPointerStakeActive(false));
    block(s, fork(13), () -> s.applyStakeCerts(certs(unregCert(c, 500L)), 13L, 0));
    assertPinned(s, atRegistration, afterRegistration);
    assertPinned(s, atProduce, afterProduce);
    assertPinned(s, atConsume, afterConsume);
    // Orphan again, deeper: the pins rebase onto the new fork point and still read their states.
    s.rollbackTo(point(10));
    block(s, fork(11), () -> s.setPointerStakeActive(false));
    assertPinned(s, atRegistration, afterRegistration);
    assertPinned(s, atProduce, afterProduce);
    assertPinned(s, atConsume, afterConsume);
    int held = s.pinCount(); // the pin self-check, when on, holds pins of its own
    s.releasePin(atRegistration);
    s.releasePin(atProduce);
    s.releasePin(atConsume);
    assertEquals(held - 3, s.pinCount());
  }

  @Test
  void aPinOutlivesTheJournalWindowItWasTakenIn() {
    LedgerState s = new LedgerState();
    s.enableJournal(4);
    List<Object> at50 = block(s, point(50), () -> s.recordBlock("aa"));
    LedgerState.Pin pin = s.pinAt(point(50)).orElseThrow();
    for (long slot = 51; slot < 70; slot++) {
      String pool = slot % 2 == 0 ? "aa" : "bb";
      block(s, point(slot), () -> s.recordBlock(pool));
    }
    assertTrue(s.pinAt(point(50)).isEmpty(), "point 50 left the journal");
    assertPinned(s, pin, at50);
    assertTrue(pin.heldEntries() > 0, "the pin keeps the evicted frames' priors");
    s.releasePin(pin);
  }

  @Test
  void aRecordedPoolDepositAndACancelledRetirementArePinned() {
    byte[] pool = filled(28, 0xD1);
    LedgerState s = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    s.seedSnapshots(empty, empty, empty, 5L);
    s.seedPoolDeposit(500_000_000L);
    s.enableJournal(16);
    List<Object> registered =
        block(
            s,
            point(20),
            () -> s.applyStakeCerts(certs(poolRegCert(pool, filled(32, 0x01), 340L))));
    List<Object> retiring =
        block(s, point(21), () -> s.applyStakeCerts(certs(poolRetireCert(pool, 9L))));
    LedgerState.Pin atRegistered = s.pinAt(point(20)).orElseThrow();
    LedgerState.Pin atRetiring = s.pinAt(point(21)).orElseThrow();
    block(s, point(22), () -> s.applyStakeCerts(certs(poolRegCert(pool, filled(32, 0x01), 400L))));
    assertTrue(s.snapshot().pendingRetirements().isEmpty(), "the re-registration cancelled it");
    assertPinned(s, atRegistered, registered);
    assertPinned(s, atRetiring, retiring);
  }

  @Test
  void aClearedW42VotingKeyStampIsPinned() {
    byte[] pool = filled(28, 0xC2);
    String poolHex = java.util.HexFormat.of().formatHex(pool);
    LedgerState s = new LedgerState();
    s.setLeiosPrototype(LeiosPrototype.W42);
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of(), Map.of(), Map.of());
    s.seedSnapshots(empty, empty, empty, 300L);
    s.enableJournal(16);
    PoolParameters withKey =
        new PoolParameters(1_000L, 340L, Ratio.of(1, 50), key(0x95), List.of())
            .withLeiosKey(Optional.of(PoolParameters.encodeLeiosKey(filled(96, 1), filled(48, 1))));
    block(s, point(30), () -> registerParams(s, pool, withKey));
    block(s, point(31), s::tickEpoch);
    List<Object> stamped = block(s, point(32), s::tickEpoch);
    assertTrue(s.w42BlsStamp(poolHex).isPresent(), "precondition: a live stamp");
    LedgerState.Pin atStamped = s.pinAt(point(32)).orElseThrow();
    block(s, point(33), () -> registerParams(s, pool, withKey.withLeiosKey(Optional.empty())));
    block(s, point(34), s::tickEpoch);
    assertTrue(s.w42BlsStamp(poolHex).isEmpty(), "the keyless re-registration cleared it");
    assertPinned(s, atStamped, stamped);
  }

  /**
   * The W51A reap record (#6379): a Dijkstra-rule tick that reaps a retiring pool records the
   * reaped set journaled, so the governance fold beside the tick can drop its stake-pool votes —
   * and a rollback across the boundary restores the prior (empty) set with the pool.
   */
  @Test
  void aReapedPoolIsRecordedForTheGovernanceFoldAndRestoredOnRollback() {
    byte[] pool = filled(28, 0xD5);
    String poolHex = java.util.HexFormat.of().formatHex(pool);
    LedgerState s = new LedgerState();
    s.setLeiosPrototype(LeiosPrototype.W42);
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    s.seedSnapshots(empty, empty, empty, 300L);
    s.enableJournal(16);
    block(s, point(40), () -> s.applyStakeCerts(certs(poolRegCert(pool, filled(32, 0x02), 340L))));
    List<Object> retiring =
        block(s, point(41), () -> s.applyStakeCerts(certs(poolRetireCert(pool, 301L))));
    LedgerState.Pin atRetiring = s.pinAt(point(41)).orElseThrow();
    block(s, point(42), s::tickEpoch); // 300 -> 301: POOLREAP reaps the pool
    assertEquals(java.util.Set.of(poolHex), s.lastReapedPoolIds(), "the reap is recorded");
    assertPinned(s, atRetiring, retiring);
    s.rollbackTo(point(41));
    assertEquals(
        java.util.Set.of(), s.lastReapedPoolIds(), "the undo record restores the prior set");
    assertTrue(s.isPoolRegistered(poolHex), "and the pool itself is back");
  }

  private static void registerParams(LedgerState s, byte[] pool, PoolParameters params) {
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(new PoolRegistration(pool, filled(32, 0x11), params)),
            List.of()));
  }

  @Test
  void aDecentralisationUpdateAndATabledProposalDepositArePinned() {
    LedgerState s = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    s.seedSnapshots(empty, empty, empty, 7L);
    s.seedRewardParams(new RewardParams(Ratio.of(3, 1000), Ratio.of(1, 5), Ratio.of(3, 10), 500));
    s.seedGovActionLifetime(6);
    s.enableJournal(16);
    List<Object> before = block(s, point(40), () -> s.recordBlock("aa"));
    LedgerState.Pin atBefore = s.pinAt(point(40)).orElseThrow();
    List<Object> decentralised = block(s, point(41), () -> s.setDecentralisation(Ratio.of(1, 2)));
    LedgerState.Pin atDecentralised = s.pinAt(point(41)).orElseThrow();
    block(
        s,
        point(42),
        () ->
            s.applyTransaction(
                new Transaction(
                    filled(32, 0x51),
                    List.of(),
                    List.of(),
                    0L,
                    0L,
                    0L,
                    Certificates.NONE,
                    Transaction.Collateral.NONE,
                    List.of(),
                    Transaction.ValidityInterval.ALWAYS,
                    MultiAsset.EMPTY,
                    List.of(),
                    -1,
                    0L,
                    List.of(),
                    List.of(),
                    List.of(),
                    true,
                    new Governance.TxGovernance(
                        List.of(
                            new Governance.ProposalProcedure(
                                100_000L,
                                rewardAccount(0x61),
                                new Governance.GovAction.InfoAction())),
                        Map.of()))));
    assertEquals(1, s.proposalDeposits().size(), "precondition: the deposit is tracked");
    assertPinned(s, atBefore, before);
    assertPinned(s, atDecentralised, decentralised);
  }

  /**
   * DEBUG-EPOCHSTATE gate 1: a deregistration drops the DRep's retained anchor, and rolling back
   * the deregistration restores it. Covers the removeDRepAnchor undo site.
   */
  @Test
  void aDeregistrationDropsTheRetainedAnchorAndItsRollbackRestoresIt() {
    Credential drep = key(0xD9);
    LedgerState s = new LedgerState();
    s.enableJournal(16);
    List<Object> afterReg =
        block(s, point(50), () -> s.applyStakeCerts(certs(regDRepCert(drep, 500_000_000L))));
    LedgerState.Pin atReg = s.pinAt(point(50)).orElseThrow();
    block(s, point(51), () -> s.applyStakeCerts(certs(unregDRepCert(drep, 500_000_000L))));
    assertTrue(
        !fingerprint(s).equals(afterReg),
        "the deregistration drops the deposit and the retained anchor");
    assertPinned(s, atReg, afterReg);
    s.rollbackTo(point(50));
    assertEquals(afterReg, fingerprint(s), "rolling back the deregistration restores the anchor");
    assertPinned(s, atReg, afterReg);
    s.releasePin(atReg);
  }

  /** {@code [16, [0, h], coin, [url, hash]]} — reg_drep_cert with an anchor. */
  private static byte[] regDRepCert(Credential drep, long deposit) {
    CborWriter w = new CborWriter().writeArrayHeader(4).writeUInt(16);
    writeCred(w, drep);
    w.writeUInt(deposit);
    w.writeArrayHeader(2).writeText("https://example.com").writeBytes(filled(32, 0xE1));
    return w.toByteArray();
  }

  /** {@code [17, [0, h], coin]} — unreg_drep_cert. */
  private static byte[] unregDRepCert(Credential drep, long refund) {
    CborWriter w = new CborWriter().writeArrayHeader(3).writeUInt(17);
    writeCred(w, drep);
    return w.writeUInt(refund).toByteArray();
  }
}
