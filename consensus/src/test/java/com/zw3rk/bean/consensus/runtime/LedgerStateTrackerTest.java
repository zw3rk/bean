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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Plan 1b ({@code lode/plan/block-producer-readiness.md}): the {@link LedgerStateTracker} folds
 * each valid transaction body's stake-side certificates into the live {@code LedgerState}.
 * Exercises the per-transaction fold ({@code applyTxBody}); the block decode + valid-only +
 * idempotency guards in {@code applyBlock} are thin wrappers over the already-tested {@code
 * BlockView}/{@code ConwayBlockBody} decoders (cf. {@code GovernanceTrackerTest}).
 */
final class LedgerStateTrackerTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** transaction_body { 0: inputs, 1: [], 2: 0, 4: certificates [ (2, [0, staker], poolId) ] }. */
  private static byte[] delegationBody(byte[] staker, byte[] poolId) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(0) // inputs
        .writeUInt(1) // outputs
        .writeArrayHeader(0)
        .writeUInt(2) // fee
        .writeUInt(0)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(3)
        .writeUInt(2) // stake_delegation
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(staker) // stake_credential = [0, key-hash]
        .writeBytes(poolId)
        .toByteArray();
  }

  /** A body with no certificates (just inputs). */
  private static byte[] plainBody() {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(0)
        .writeUInt(2)
        .writeUInt(0)
        .toByteArray();
  }

  /** A CIP-19 base address (testnet): header 0x00 ‖ 28 payment ‖ 28 stake. */
  private static byte[] baseAddress(int stakeByte) {
    byte[] a = new byte[57];
    Arrays.fill(a, 1, 29, (byte) 0x11);
    Arrays.fill(a, 29, 57, (byte) stakeByte);
    return a;
  }

  /** transaction_body { 0: inputs, 1: [ {0: addr, 1: coin} ], 2: fee } — one ada-only output. */
  private static byte[] bodyWithOutput(byte[] address, long coin) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(0) // inputs (empty)
        .writeUInt(1)
        .writeArrayHeader(1) // outputs
        .writeMapHeader(2) // post-alonzo output {0: addr, 1: value}
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .writeUInt(2)
        .writeUInt(170_000L) // fee
        .toByteArray();
  }

  /** A testnet stake-key reward account (CIP-19 type 14): 0xE0 ‖ 28 stake bytes. */
  private static byte[] rewardAccount(int stakeByte) {
    byte[] a = new byte[29];
    a[0] = (byte) 0xE0;
    Arrays.fill(a, 1, 29, (byte) stakeByte);
    return a;
  }

  /**
   * A LedgerState at epoch 0 tracking one proposal deposit returning to key(0x11), expiring far
   * out.
   */
  private static LedgerState withTrackedDeposit(Governance.GovActionId id, long deposit) {
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 0L); // currentEpoch 0
    // Register the return account (key 0x11): LED-6/B7 routes a deposit return for a DEREGISTERED
    // account to the treasury (cardano-ledger returnProposalDepositsUMap), so it must be a
    // registered staker for the return to credit its reward balance — the same registration B7
    // added
    // to the ledger-conway deposit-return tests (Regression_158, LedgerStateTest).
    ls.seedDelegations(
        new HashMap<>(Map.of(Credential.keyHash(filled(28, 0x11)), filled(28, 0x99))));
    // Tabled, expiring at epoch 50 — far past the boundary we cross, so the expiry return cannot
    // fire here; only the armed ENACT return can credit the deposit at this boundary.
    ls.seedProposalDeposits(
        Map.of(
            id,
            new Governance.ProposalProcedure(
                deposit, rewardAccount(0x11), new Governance.GovAction.InfoAction())),
        Map.of(id, 50L));
    return ls;
  }

  @Test
  void targetedValidationProjectionIncludesRequestedStakeMembership() {
    Credential registered = Credential.keyHash(filled(28, 0x5A));
    Credential unknown = Credential.keyHash(filled(28, 0x5B));
    LedgerState state = new LedgerState();
    state.seedDelegations(new HashMap<>(Map.of(registered, filled(28, 0x5C))));
    LedgerStateTracker tracker = new LedgerStateTracker(state, EpochSchedule.forNetwork("preview"));

    var projection =
        tracker.certStateForValidation(List.of(registered, unknown), List.of("deadbeef"));

    assertTrue(projection.isStakeRegistered(registered));
    assertFalse(projection.isStakeRegistered(unknown));
    assertFalse(projection.isPoolRegistered("deadbeef"));
  }

  @Test
  void foldsPoolDelegationFromTransactions() {
    LedgerStateTracker t = new LedgerStateTracker();
    byte[] staker = filled(28, 0xB1);
    byte[] poolId = filled(28, 0xAA);
    t.applyTxBody(delegationBody(staker, poolId));
    assertEquals(
        Optional.of(HexFormat.of().formatHex(poolId)),
        t.ledgerState().delegatedPool(Credential.keyHash(staker)));
  }

  /**
   * Build a Dijkstra (Leios) ranking block — HFC block arm 8 — wrapping the given raw tx bodies: a
   * 10-field Praos {@code header_body} (so {@code issuerPoolId} / {@code decodeDijkstra} parse it)
   * plus the four Conway body segments and two Leios {@code StrictMaybe} (null) cert segments.
   */
  private static byte[] dijkstraBlock(long slot, byte[] issuerVkey, byte[]... txBodies) {
    byte[] header =
        new CborWriter()
            .writeArrayHeader(2) // header = [header_body, body_signature]
            .writeArrayHeader(10) // header_body (10-field Praos layout, shared with Conway)
            .writeUInt(1) // 0 block_number
            .writeUInt(slot) // 1 slot
            .writeNull() // 2 prev_hash
            .writeBytes(issuerVkey) // 3 issuer_vkey (issuerPoolId = Blake2b224 of this)
            .writeBytes(filled(32, 0x22)) // 4 vrf_vkey
            .writeArrayHeader(2)
            .writeBytes(filled(64, 0x33)) // 5 vrf_cert = [output, proof]
            .writeBytes(filled(80, 0x44))
            .writeUInt(0) // 6 block_body_size
            .writeBytes(filled(32, 0x00)) // 7 block_body_hash
            .writeArrayHeader(4)
            .writeBytes(filled(32, 0x55))
            .writeUInt(0) // 8 operational_cert = [hot_vkey, counter, kes_period, sigma]
            .writeUInt(0)
            .writeBytes(filled(64, 0x66))
            .writeArrayHeader(2)
            .writeUInt(9)
            .writeUInt(0) // 9 protocol_version = [major, minor]
            .writeBytes(filled(448, 0x77)) // body_signature (kes_signature)
            .toByteArray();
    CborWriter txSeg = new CborWriter().writeArrayHeader(txBodies.length);
    for (byte[] b : txBodies) {
      txSeg.writeEncoded(b);
    }
    // transaction_witness_sets: one empty witness set per body (b == w, D-BVEC).
    CborWriter witSeg = new CborWriter().writeArrayHeader(txBodies.length);
    for (int i = 0; i < txBodies.length; i++) {
      witSeg.writeMapHeader(0);
    }
    byte[] emptyArray = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] emptyMap = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(8) // Dijkstra cardanoBlock union arm
        .writeArrayHeader(7) // header + six segregated-witness body segments
        .writeEncoded(header)
        .writeEncoded(txSeg.toByteArray()) // 0 transaction_bodies
        .writeEncoded(witSeg.toByteArray()) // 1 transaction_witness_sets
        .writeEncoded(emptyMap) // 2 auxiliary_data_set
        .writeEncoded(emptyArray) // 3 invalid_transactions
        .writeNull() // 4 leios_cert (StrictMaybe = null)
        .writeNull() // 5 peras_cert (StrictMaybe = null)
        .toByteArray();
  }

  @Test
  void foldsCertsFromDijkstraRankingBlock() {
    // REGRESSION: applyBlock gated on isConway() and silently SKIPPED every Dijkstra (arm-8) block,
    // so on a from-genesis Dijkstra net (magic-164) no followed pool-reg/delegation cert ever
    // folded — every pool read back registered=false / σ=0 and the node could never be VRF-elected.
    // applyBlock must fold Dijkstra ranking blocks (Conway + Dijkstra are both isParsed()).
    LedgerStateTracker t = new LedgerStateTracker();
    byte[] staker = filled(28, 0xB1);
    byte[] poolId = filled(28, 0xAA);
    byte[] block = dijkstraBlock(100L, filled(32, 0xC0), delegationBody(staker, poolId));
    t.applyBlock(new LedgerPoint(100L, filled(32, 0xD0)), block);
    assertEquals(
        Optional.of(HexFormat.of().formatHex(poolId)),
        t.ledgerState().delegatedPool(Credential.keyHash(staker)),
        "a Dijkstra block's delegation cert must fold into the live CertState, not be skipped");
  }

  /**
   * transaction_body { 0: inputs, 1: [], 2: 0, 4: certs [ (3, op, vrf, pledge, cost, margin,
   * reward, owners, []) ] }.
   */
  private static byte[] poolRegBody(byte[] poolId, byte[] vrf) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(0) // inputs
        .writeUInt(1) // outputs
        .writeArrayHeader(0)
        .writeUInt(2) // fee
        .writeUInt(0)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(10)
        .writeUInt(3) // pool_registration
        .writeBytes(poolId) // operator (pool key hash)
        .writeBytes(vrf) // vrf key hash
        .writeUInt(0) // pledge
        .writeUInt(170_000_000L) // cost
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeUInt(1) // margin = 0/1
        .writeBytes(filled(29, 0xE0)) // reward_account
        .writeArrayHeader(0) // pool_owners
        .writeArrayHeader(0) // relays
        .writeNull() // pool_metadata
        .toByteArray();
  }

  @Test
  void foldsPoolRegistrationFromDijkstraRankingBlock() {
    // +/- with foldsCertsFromDijkstraRankingBlock: that covered a DELEGATION cert (type 2); this
    // covers a POOL-REGISTRATION cert (type 3) in a Dijkstra (arm-8) block — the cert that makes a
    // pool VRF-electable. Both must fold for a from-genesis Dijkstra producer to register its pool.
    LedgerStateTracker t = new LedgerStateTracker();
    byte[] poolId = filled(28, 0xAA);
    byte[] vrf = filled(32, 0x01);
    byte[] block = dijkstraBlock(100L, filled(32, 0xC0), poolRegBody(poolId, vrf));
    t.applyBlock(new LedgerPoint(100L, filled(32, 0xD0)), block);
    assertTrue(
        t.isPoolRegistered(HexFormat.of().formatHex(poolId)),
        "a Dijkstra block's pool-registration cert must register the pool (VRF-electable)");
  }

  /**
   * Build a Dijkstra ranking block in the CIP-176 <b>non-segregated</b> form (task #184) — arm 8
   * with a SINGLE {@code block_body} element {@code [invalid_transactions/nil, [*transaction],
   * leios_certificate/nil, peras_certificate/nil]}, {@code transaction = [body, witness_set,
   * aux/nil]}. This is the shape the respun magic-164 net forges after the Conway→Dijkstra fork;
   * its {@code block_body_hash} is a flat hash (verified upstream in block-fetch), not the merkle
   * form.
   */
  private static byte[] dijkstraNonSegregatedBlock(
      long slot, byte[] issuerVkey, byte[]... txBodies) {
    byte[] header =
        new CborWriter()
            .writeArrayHeader(2) // header = [header_body, body_signature]
            .writeArrayHeader(
                10) // 10-field Praos header_body (issuerPoolId/decodeDijkstra parse it)
            .writeUInt(1) // 0 block_number
            .writeUInt(slot) // 1 slot
            .writeNull() // 2 prev_hash
            .writeBytes(issuerVkey) // 3 issuer_vkey
            .writeBytes(filled(32, 0x22)) // 4 vrf_vkey
            .writeArrayHeader(2)
            .writeBytes(filled(64, 0x33)) // 5 vrf_cert = [output, proof]
            .writeBytes(filled(80, 0x44))
            .writeUInt(0) // 6 block_body_size
            .writeBytes(filled(32, 0x00)) // 7 block_body_hash
            .writeArrayHeader(4)
            .writeBytes(filled(32, 0x55))
            .writeUInt(0) // 8 operational_cert = [hot_vkey, counter, kes_period, sigma]
            .writeUInt(0)
            .writeBytes(filled(64, 0x66))
            .writeArrayHeader(2)
            .writeUInt(9)
            .writeUInt(0) // 9 protocol_version = [major, minor]
            .writeBytes(filled(448, 0x77)) // body_signature (kes_signature)
            .toByteArray();
    CborWriter txs = new CborWriter().writeArrayHeader(txBodies.length);
    for (byte[] b : txBodies) {
      txs.writeArrayHeader(3).writeEncoded(b).writeMapHeader(0).writeNull(); // [body, {} wits, nil]
    }
    byte[] blockBody =
        new CborWriter()
            .writeArrayHeader(4)
            .writeNull() // invalid_transactions
            .writeEncoded(txs.toByteArray()) // transactions
            .writeNull() // leios_certificate
            .writeNull() // peras_certificate
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(8) // Dijkstra cardanoBlock union arm
        .writeArrayHeader(2) // header + the SINGLE non-segregated block_body element
        .writeEncoded(header)
        .writeEncoded(blockBody)
        .toByteArray();
  }

  @Test
  void foldsCertsFromNonSegregatedDijkstraBlock() {
    // Task #184 (LF-5 apply path): the respun magic-164 net's Dijkstra RBs use the CIP-176
    // NON-SEGREGATED body — a single block_body element. ConwayBlockBody.decode(bodySegments())
    // then
    // indexed segments.get(1) on the one-element body → ArrayIndexOutOfBoundsException, which the
    // rethrowing reorg sink turned back into a wedge at the fork boundary. The fold must route
    // through ConwayShapedBody (non-segregated aware) and still fold the certs.
    LedgerStateTracker t = new LedgerStateTracker();
    byte[] staker = filled(28, 0xB1);
    byte[] poolId = filled(28, 0xAA);
    byte[] block =
        dijkstraNonSegregatedBlock(100L, filled(32, 0xC0), delegationBody(staker, poolId));
    assertDoesNotThrow(() -> t.applyBlock(new LedgerPoint(100L, filled(32, 0xD0)), block));
    assertEquals(
        Optional.of(HexFormat.of().formatHex(poolId)),
        t.ledgerState().delegatedPool(Credential.keyHash(staker)),
        "a non-segregated Dijkstra block's delegation cert must fold, not AIOOBE");
  }

  @Test
  void emptyNonSegregatedDijkstraBlockAppliesWithoutThrow() {
    // The exact fork-boundary block 17247 shape: [8,[header,[nil,[],nil,nil]]] — zero transactions.
    // The pre-fix apply path indexed segments.get(1) on the one-element body and threw.
    LedgerStateTracker t = new LedgerStateTracker();
    byte[] block = dijkstraNonSegregatedBlock(345621L, filled(32, 0xC0));
    assertDoesNotThrow(() -> t.applyBlock(new LedgerPoint(345621L, filled(32, 0xE7)), block));
  }

  @Test
  void unregisteredPoolReadsFalse() {
    // Negative: a pool whose registration never folded is not registered (the BEAN1/magic-164
    // case).
    assertFalse(
        new LedgerStateTracker().isPoolRegistered(HexFormat.of().formatHex(filled(28, 0xAA))),
        "an unregistered pool reads registered=false");
  }

  @Test
  void fromGenesisDijkstraSigmaReflectsFoldedStakeAfterBoundary() {
    // GATE (#112): the from-genesis Dijkstra σ path end-to-end. A Dijkstra (arm-8) block's funding
    // output + delegation cert fold into the live state (the #110 fix), and the epoch-boundary
    // freeze publishes the pool's stake in poolDistributionForEpoch — the σ value leader election
    // and the header verifier consume. The delegation made in epoch 0 governs epoch 2 (the mark
    // frozen at the 0→1 boundary; the 2-epoch activation delay).
    byte[] poolId = filled(28, 0xAA);
    String poolHex = HexFormat.of().formatHex(poolId);
    byte[] cred = filled(28, 0x55); // the stake credential embedded in baseAddress(0x55)

    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 0L); // epoch 0
    ls.seedPoolVrfKeys(Map.of(poolHex, filled(32, 0x01))); // P has a VRF key ⇒ kept in σ
    LedgerStateTracker t = new LedgerStateTracker(ls, EpochSchedule.forNetwork("preview"));

    byte[] block =
        dijkstraBlock(
            100L,
            filled(32, 0xC0),
            bodyWithOutput(baseAddress(0x55), 100L), // fund cred C's base address with 100
            delegationBody(cred, poolId)); // delegate C → P
    t.applyBlock(new LedgerPoint(100L, filled(32, 0xD0)), block);
    t.advanceEpochTo(86_400L); // cross into epoch 1 (freezes the mark from epoch 0's final state)

    PoolDistribution pd = t.poolDistributionForEpoch(2L).orElseThrow(); // epoch 2 reads the mark
    long sigmaNumerator =
        pd.pools().stream()
            .filter(p -> HexFormat.of().formatHex(p.poolId()).equals(poolHex))
            .findFirst()
            .orElseThrow()
            .stakeNumerator();
    assertEquals(
        100L, sigmaNumerator, "Dijkstra-folded delegated UTxO stake appears in σ after the freeze");
  }

  @Test
  void tracksUtxoStakeFromOutputs() {
    LedgerStateTracker t = new LedgerStateTracker();
    t.applyTxBody(bodyWithOutput(baseAddress(0x55), 100L));
    assertEquals(100L, t.ledgerState().utxoStakeOf(Credential.keyHash(filled(28, 0x55))));
  }

  @Test
  void ignoresTransactionsWithoutCertificates() {
    LedgerStateTracker t = new LedgerStateTracker();
    t.applyTxBody(plainBody());
    assertEquals(0, t.ledgerState().delegationCount());
  }

  @Test
  void malformedBodyIsSkippedNotThrown() {
    // A body that is not a valid tx-body map must be skipped (never propagate out and stall the
    // follow loop), and must not accumulate anything.
    LedgerStateTracker t = new LedgerStateTracker();
    t.applyTxBody(new byte[] {0x01}); // a bare uint, not a map → fromTxBody throws → caught
    assertEquals(0, t.ledgerState().delegationCount());
  }

  @Test
  void poolDistributionEmptyWhenUnseeded() {
    assertTrue(new LedgerStateTracker().poolDistributionForEpoch(300L).isEmpty());
  }

  @Test
  void advancesEpochAtBoundaries() {
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 0L);
    LedgerStateTracker t = new LedgerStateTracker(ls, EpochSchedule.forNetwork("preview"));
    t.advanceEpochTo(2 * 86_400L); // preview: 86400-slot epochs from genesis → epoch 2
    assertEquals(2L, t.ledgerState().currentEpoch());
  }

  @Test
  void appliesRewardUpdateAtBoundaryWithRewardConstants() {
    // With the reward constants set, advanceEpochTo computes + applies the epoch reward update at
    // the boundary (the compute-then-tick path), not just a bare rotation.
    byte[] poolA = filled(28, 0xAA);
    String poolAHex = HexFormat.of().formatHex(poolA);
    Credential delegator = Credential.keyHash(filled(28, 0x11));
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    StakeSnapshot go =
        new StakeSnapshot(Map.of(delegator, 1_000_000_000_000L), Map.of(delegator, poolA));
    LedgerState ls = new LedgerState();
    ls.seedSnapshots(empty, empty, go, 0L);
    ls.seedPots(new Pots(0L, 10_000_000_000_000L, 1_000_000L));
    ls.seedRewardParams(
        new RewardParams(Ratio.of(3, 1000), Ratio.of(20, 100), Ratio.of(3, 10), 500));
    ls.seedPoolParams(
        Map.of(
            poolAHex,
            new PoolParameters(
                0L,
                340_000_000L,
                Ratio.of(0, 1),
                Credential.keyHash(filled(28, 0x99)),
                List.of())));
    ls.seedBlocksPrevEpoch(Map.of(poolAHex, 10L));

    LedgerStateTracker t =
        new LedgerStateTracker(
            ls, EpochSchedule.forNetwork("preview"), 20L, 86_400L, 45_000_000_000_000_000L);
    t.advanceEpochTo(86_400L); // cross into epoch 1

    assertEquals(1L, ls.currentEpoch());
    assertEquals(0L, ls.pots().orElseThrow().fees()); // fees consumed by the applied reward update
  }

  @Test
  void returnsEnactedGovDepositAtTheBoundaryWhenArmed() {
    // #31: with the gated enact source armed (FullNodeMain wires RatifyMonitor::enactedIdsForEpoch
    // only under -Dcardano.bean.ratify.enact), crossing an epoch boundary returns each enacted
    // action's deposit to its return account's reward balance — inside advanceEpochTo, after the
    // freeze, within the block frame (the enact counterpart of tickEpoch's expiry return).
    var id = new Governance.GovActionId(filled(32, 0x01), 0);
    long deposit = 100_000_000_000L;
    LedgerState ls = withTrackedDeposit(id, deposit);
    LedgerStateTracker t = new LedgerStateTracker(ls, EpochSchedule.forNetwork("preview"));
    t.setEnactedIdsForEpoch(epoch -> List.of(id)); // stand-in for RatifyMonitor::enactedIdsForEpoch

    t.advanceEpochTo(86_400L); // cross into epoch 1

    assertEquals(1L, ls.currentEpoch());
    assertEquals(
        deposit,
        ls.rewardBalanceOf(Credential.keyHash(filled(28, 0x11))),
        "the enacted action's deposit is returned to its return account at the boundary");
  }

  @Test
  void doesNotReturnEnactedDepositWhenSourceUnarmed() {
    // The shipped monitor-only default: no enacted-id source ⇒ advanceEpochTo returns nothing (the
    // deposit waits for its expiry boundary, epoch 50). Negative companion to the armed test — the
    // wiring must be inert unless the gated enact explicitly arms it.
    var id = new Governance.GovActionId(filled(32, 0x01), 0);
    LedgerState ls = withTrackedDeposit(id, 100_000_000_000L);
    LedgerStateTracker t = new LedgerStateTracker(ls, EpochSchedule.forNetwork("preview"));

    t.advanceEpochTo(86_400L); // cross into epoch 1 — no enact source armed

    assertEquals(
        0L,
        ls.rewardBalanceOf(Credential.keyHash(filled(28, 0x11))),
        "unarmed (monitor-only default): the deposit is NOT returned at this boundary");
  }

  @Test
  void doesNotTickBeforeSnapshotsSeeded() {
    // A schedule is present but the snapshots are unseeded (currentEpoch -1): advancing must be a
    // safe no-op, never throwing tickEpoch's "not seeded" error on the follow path.
    LedgerStateTracker t =
        new LedgerStateTracker(new LedgerState(), EpochSchedule.forNetwork("preview"));
    t.advanceEpochTo(5 * 86_400L);
    assertEquals(-1L, t.ledgerState().currentEpoch());
  }

  @Test
  void settledFrontierAdvancesToNextEpochOnceTheMarkIsStabilityWindowDeep() {
    // #149 data-flow frontier (pure). Preview epoch = 86400 slots ⇒ the 3k/f window = 25920.
    long epoch = 1337, first = 5_000_000L, len = 86_400L;
    // Unseeded ⇒ nothing settled (the consumer then skips leadership).
    assertEquals(Long.MIN_VALUE, LedgerStateTracker.settledEpoch(-1, first + 50_000, first, len));
    // No fold position / before the epoch start ⇒ only the always-deep `set` (== current).
    assertEquals(epoch, LedgerStateTracker.settledEpoch(epoch, first - 1, first, len));
    assertEquals(epoch, LedgerStateTracker.settledEpoch(epoch, first, first, len)); // depth 0
    // Just below the window ⇒ still `current` (the `mark` for current+1 is not yet immutable).
    assertEquals(epoch, LedgerStateTracker.settledEpoch(epoch, first + 25_919, first, len));
    // At/past the window ⇒ advance to current+1 (the `mark` is now beyond the rollback horizon).
    assertEquals(epoch + 1, LedgerStateTracker.settledEpoch(epoch, first + 25_920, first, len));
    // Deep into the epoch (the live tip) ⇒ current+1 ⇒ epoch-boundary headers ARE
    // leadership-checked.
    assertEquals(epoch + 1, LedgerStateTracker.settledEpoch(epoch, first + 86_399, first, len));
    // No epoch length ⇒ degrade to `current` (only the `set` is assertable).
    assertEquals(epoch, LedgerStateTracker.settledEpoch(epoch, first + 50_000, first, 0));
  }

  @org.junit.jupiter.api.Test
  void advanceEpochToRejectsAnImplausibleSlotGap() {
    // MEDIUM-07: a header with an astronomically large slot (e.g. 2^63) would make epochOf(slot)
    // enormous and spin the per-epoch tick loop ~2^63/epochLength times. The runaway backstop
    // rejects
    // it. A normal multi-epoch advance is unaffected (covered by the other advanceEpochTo tests).
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 0L); // epoch 0
    LedgerStateTracker t = new LedgerStateTracker(ls, EpochSchedule.forNetwork("preview"));
    assertThrows(IllegalStateException.class, () -> t.advanceEpochTo(Long.MAX_VALUE / 2));
    // A legitimate multi-epoch advance still works.
    assertDoesNotThrow(() -> t.advanceEpochTo(2 * 86_400L));
    assertEquals(2L, t.ledgerState().currentEpoch());
  }

  /**
   * K-KPARAM / WS33 stale-pin review (reward/cert-history class): {@link
   * LedgerStateTracker#historyPinStale} is the clock {@code BlockValidator} wires next to the UTxO
   * pin's, so the MONITOR gate can skip a reward/cert lookup the bounded undo journal has evicted
   * instead of letting it throw and be mis-reported as a divergence. Drives {@link LedgerState}'s
   * journal directly (not {@link LedgerStateTracker#applyBlock}), so {@code currentPoint} stays
   * null throughout and this exercises the journal-delegation path, not the "still the live tip"
   * fast path {@link LedgerStateTracker#lookupAt} also has.
   */
  @org.junit.jupiter.api.Test
  void historyPinStaleFollowsTheJournalOnceThePointIsNoLongerCurrent() {
    LedgerState ls = new LedgerState();
    // The (LedgerState, EpochSchedule) constructor below arms the journal itself, at mainnet's k
    // (DEFAULT_UNDO_DEPTH_K) — enough that this test's two blocks would never evict either one. Use
    // the full constructor with undoDepthK=1 so the k=1 eviction below is reachable, instead of
    // calling ls.enableJournal(1) first and having the tracker constructor overwrite it.
    LedgerStateTracker t =
        new LedgerStateTracker(ls, EpochSchedule.forNetwork("preview"), 0, 0, 0, 1);
    ls.beginBlock(new LedgerPoint(100L, filled(32, 100)));
    ls.commitBlock();

    java.util.function.BooleanSupplier staleAt100 =
        t.historyPinStale(new LedgerPoint(100L, filled(32, 100)));
    assertFalse(staleAt100.getAsBoolean(), "100 is still the only (and newest) retained frame");

    ls.beginBlock(new LedgerPoint(200L, filled(32, 200)));
    ls.commitBlock();
    assertFalse(staleAt100.getAsBoolean(), "100 is the inclusive k=1 reconstruction floor");

    ls.beginBlock(new LedgerPoint(300L, filled(32, 300)));
    ls.commitBlock();
    assertTrue(staleAt100.getAsBoolean(), "100 is now below the k=1 reconstruction floor");

    assertFalse(
        t.historyPinStale(null).getAsBoolean(), "no point pinned at all ⇒ never reported stale");
  }

  /**
   * CON39-1: the {@code historyPinStale} supplier evaluates under the tracker's monitor, so its
   * journal walks cannot race a follower-thread {@code rollbackTo} mutating {@code
   * LedgerState.history} mid-iteration ({@code ConcurrentModificationException} / torn deque
   * reads). Each round races one full-journal walk (a never-matching hash forces the O(k) walk to
   * run to the end) against one through-the-monitor rollback; any overlap without the fix throws,
   * while with the fix the two simply serialize.
   */
  @Test
  void historyPinStaleRacesRollbackWithoutThrowing() throws Exception {
    LedgerState ls = new LedgerState();
    LedgerStateTracker t =
        new LedgerStateTracker(ls, EpochSchedule.forNetwork("preview"), 0, 0, 0, 20_000);
    long base = 1_000_000L;
    int frames = 15_000;
    long slot = base;
    for (int i = 0; i < frames; i++, slot++) {
      ls.beginBlock(new LedgerPoint(slot, filled(32, i & 0xFF)));
      ls.commitBlock();
    }
    // A slot the journal always retains (the oldest frame is never popped here) with a hash no
    // frame carries, so every evaluation walks the whole journal.
    java.util.function.BooleanSupplier stale =
        t.historyPinStale(new LedgerPoint(base, filled(32, 0x77)));
    java.util.concurrent.ExecutorService exec =
        java.util.concurrent.Executors.newFixedThreadPool(2);
    try {
      for (int round = 0; round < 10; round++) {
        LedgerPoint target =
            new LedgerPoint(base + frames - 1_000L * (round + 1), filled(32, 0x78));
        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.Future<Boolean> walk =
            exec.submit(
                () -> {
                  latch.await();
                  return stale.getAsBoolean();
                });
        java.util.concurrent.Future<?> mut =
            exec.submit(
                () -> {
                  latch.await();
                  t.rollbackTo(target);
                  return null;
                });
        latch.countDown();
        join(walk);
        join(mut);
      }
    } finally {
      exec.shutdownNow();
    }
  }

  /** Join a raced future, surfacing the worker's failure instead of its wrapper. */
  private static <T> T join(java.util.concurrent.Future<T> future) {
    try {
      return future.get(30, java.util.concurrent.TimeUnit.SECONDS);
    } catch (java.util.concurrent.ExecutionException e) {
      throw new AssertionError("concurrent evaluation threw", e.getCause());
    } catch (InterruptedException | java.util.concurrent.TimeoutException e) {
      throw new RuntimeException(e);
    }
  }
}
