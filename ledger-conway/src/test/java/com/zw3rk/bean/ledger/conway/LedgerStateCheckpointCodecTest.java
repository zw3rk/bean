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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRetirement;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * W2a — round-trip tests for the {@link LedgerState} checkpoint serializer ({@link
 * LedgerState#snapshot()} / {@link LedgerState#restore} + {@link LedgerStateCheckpointCodec}). A
 * restart on a persistent index backend restores the ledger-accounting state from this checkpoint
 * instead of re-folding from genesis, so the CBOR round-trip must reproduce every
 * non-UTxO-derivable accounting field and be byte-identical.
 *
 * <p>The captured surface is the whole {@link LedgerState.Snapshot}: the σ query surfaces (frozen
 * mark/set/go σ, pots, reward balances, block counts, delegations, registered stake/pools), plus
 * the fields a v1 checkpoint silently omitted (the completeness bug this suite now guards) — the
 * per-credential deposits ({@code stakeDeposits}/{@code bootstrapStakeDeposits}), the current pool
 * params ({@code currentPoolParams}), the {@code poolDeposit} POOLREAP-refund amount, and the
 * gov-action-deposit return accumulator ({@code proposalDeposits} + {@code govActionLifetime}). The
 * key gap-closing test {@link #restoredStateTicksBoundaryRefundsIdenticallyToUncheckpointed} ticks
 * an epoch boundary <em>after</em> restore, so a dropped {@code poolDeposit} or {@code
 * proposalDeposits} surfaces as a σ / treasury divergence rather than staying invisible. Excluded
 * by design: the UTxO-derivable incremental stake and the best-effort non-reward {@code
 * poolRelays}.
 */
final class LedgerStateCheckpointCodecTest {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static String hex(byte[] b) {
    return HEX.formatHex(b);
  }

  private static Credential key(int b) {
    return Credential.keyHash(filled(28, b));
  }

  private static Credential script(int b) {
    return Credential.scriptHash(filled(28, b));
  }

  /**
   * A 29-byte CIP-19 reward account (type nibble 14 = key credential, network 0) wrapping {@code
   * keyCred}'s hash, so {@link Addresses#rewardAccountCredential} decodes it back to {@code
   * keyCred} — the shape a tabled proposal's return account carries.
   */
  private static byte[] rewardAccount(Credential keyCred) {
    byte[] acct = new byte[29];
    acct[0] = (byte) 0xE0; // reward account header: type 14 (key), network 0
    System.arraycopy(keyCred.hash(), 0, acct, 1, 28);
    return acct;
  }

  /** A non-trivial ledger-accounting state built purely via the {@code seedX} seam. */
  private static LedgerState buildRich() {
    Credential c1 = key(0x11);
    Credential c2 = script(0x22);
    Credential c3 = key(0x33);
    byte[] poolA = filled(28, 0xAA);
    byte[] poolB = filled(28, 0xBB);
    byte[] vrfA = filled(32, 0xA0);
    byte[] vrfB = filled(32, 0xB0);

    LedgerState s = new LedgerState();

    // mark/set/go with distinct per-epoch stake + delegations (the σ bulk).
    StakeSnapshot go =
        new StakeSnapshot(
            new HashMap<>(Map.of(c1, 100L, c2, 200L)), new HashMap<>(Map.of(c1, poolA, c2, poolB)));
    StakeSnapshot set =
        new StakeSnapshot(
            new HashMap<>(Map.of(c1, 150L, c2, 250L, c3, 50L)),
            new HashMap<>(Map.of(c1, poolA, c2, poolB, c3, poolA)));
    StakeSnapshot mark =
        new StakeSnapshot(new HashMap<>(Map.of(c1, 160L)), new HashMap<>(Map.of(c1, poolA)));
    s.seedSnapshots(mark, set, go, 42);

    // VRF keys of every registered pool (poolDistributionForEpoch filters by this map).
    s.seedPoolVrfKeys(new HashMap<>(Map.of(hex(poolA), vrfA, hex(poolB), vrfB)));

    // reward balances (the non-UTxO half of σ).
    s.seedRewards(new HashMap<>(Map.of(c1, 7L, c3, 9L)));

    // pots + reward params.
    s.seedPots(new Pots(1_000L, 45_000_000_000_000_000L, 5L));
    s.seedRewardParams(
        new RewardParams(Ratio.of(3, 1000), Ratio.of(1, 5), Ratio.of(3, 10), 500L, Ratio.of(1, 4)));

    // pool params (with relays + raw-wire, to exercise the whole PoolParameters shape).
    PoolParameters ppA =
        new PoolParameters(
                1_000L,
                340L,
                Ratio.of(1, 50),
                key(0x99),
                List.of(key(0x77), script(0x78)),
                List.of(new Relay.Host("a.example", 3001), new Relay.Srv("b.example")))
            .withRawWire(Optional.of(filled(4, 0x01)), Optional.of(filled(6, 0x02)));
    PoolParameters ppB =
        new PoolParameters(
            2_000L,
            340L,
            Ratio.of(2, 50),
            script(0x88),
            List.of(key(0x66)),
            List.of(new Relay.Address(filled(4, 0x7f), 3002)));
    s.seedPoolParams(new HashMap<>(Map.of(hex(poolA), ppA, hex(poolB), ppB)));

    // live delegations + registered stake set.
    s.seedDelegations(new HashMap<>(Map.of(c1, poolA, c2, poolB, c3, poolA)));

    // per-pool block counts, both this-epoch and prev-epoch.
    s.recordBlock(hex(poolA));
    s.recordBlock(hex(poolA));
    s.recordBlock(hex(poolB));
    s.seedBlocksPrevEpoch(new HashMap<>(Map.of(hex(poolA), 10L, hex(poolB), 5L)));

    // a pending pool retirement (populates pendingRetirements).
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(), List.of(), List.of(), List.of(), List.of(new PoolRetirement(poolA, 50L))));

    // --- v2 completeness fields (previously silently omitted) ---
    // poolDeposit (the POOLREAP refund amount) + govActionLifetime.
    s.seedPoolDeposit(500_000_000L);
    s.seedGovActionLifetime(6L);
    // current pool params — the GetStakePoolParams source, distinct from the frozen reward set.
    s.seedCurrentPoolParams(new HashMap<>(Map.of(hex(poolA), ppA, hex(poolB), ppB)));
    // a pre-snapshot (bootstrap) registration deposit for c3, and a folded one for c1.
    s.seedStakeDeposits(new HashMap<>(Map.of(c3, 3_000_000L)));
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(c1),
            List.of(),
            List.of(),
            List.of(),
            new HashMap<>(Map.of(c1, 2_000_000L))));
    // a tabled gov-action deposit awaiting return (the σ reward-half accumulator), returning to c3.
    s.seedProposalDeposits(
        Map.of(
            new Governance.GovActionId(filled(32, 0xDD), 0),
            new Governance.ProposalProcedure(
                1_000L, rewardAccount(c3), new Governance.GovAction.InfoAction())),
        Map.of(new Governance.GovActionId(filled(32, 0xDD), 0), 40L));

    return s;
  }

  /**
   * poolId hex → total active stake, extracted from a distribution for order-independent compare.
   */
  private static Map<String, Long> byPool(PoolDistribution pd) {
    Map<String, Long> out = new HashMap<>();
    for (PoolDistribution.PoolStake p : pd.pools()) {
      out.put(HEX.formatHex(p.poolId()), p.totalStake());
    }
    return out;
  }

  @Test
  void richStateRoundTripsThroughCborAcrossEveryQuerySurface() {
    LedgerState orig = buildRich();

    byte[] cbor = LedgerStateCheckpointCodec.encode(orig.snapshot());
    LedgerState.Snapshot decoded = LedgerStateCheckpointCodec.decode(cbor);
    LedgerState restored = new LedgerState();
    restored.restore(decoded);

    // currentEpoch.
    assertEquals(42L, restored.currentEpoch(), "operating epoch");

    // σ via poolDistributionForEpoch: current (set) and current+1 (mark).
    assertEquals(
        byPool(orig.poolDistributionForEpoch(42).orElseThrow()),
        byPool(restored.poolDistributionForEpoch(42).orElseThrow()),
        "set-snapshot σ (epoch 42)");
    assertEquals(
        orig.poolDistributionForEpoch(42).orElseThrow().totalActiveStake(),
        restored.poolDistributionForEpoch(42).orElseThrow().totalActiveStake(),
        "set-snapshot total active stake");
    assertEquals(
        byPool(orig.poolDistributionForEpoch(43).orElseThrow()),
        byPool(restored.poolDistributionForEpoch(43).orElseThrow()),
        "mark-snapshot σ (epoch 43)");

    // pots.
    assertEquals(orig.pots(), restored.pots(), "pots");

    // reward balances.
    assertEquals(orig.rewardBalanceOf(key(0x11)), restored.rewardBalanceOf(key(0x11)), "reward c1");
    assertEquals(orig.rewardBalanceOf(key(0x33)), restored.rewardBalanceOf(key(0x33)), "reward c3");

    // per-pool block counts.
    String poolA = hex(filled(28, 0xAA));
    String poolB = hex(filled(28, 0xBB));
    assertEquals(2L, restored.blocksThisEpochOf(poolA), "blocksThisEpoch poolA");
    assertEquals(1L, restored.blocksThisEpochOf(poolB), "blocksThisEpoch poolB");
    assertEquals(10L, restored.blocksPrevEpochOf(poolA), "blocksPrevEpoch poolA");
    assertEquals(5L, restored.blocksPrevEpochOf(poolB), "blocksPrevEpoch poolB");

    // delegations + registered stake.
    assertEquals(orig.delegationCount(), restored.delegationCount(), "delegation count");
    assertEquals(orig.delegatedPool(key(0x11)), restored.delegatedPool(key(0x11)), "c1 -> poolA");
    assertEquals(
        orig.delegatedPool(script(0x22)), restored.delegatedPool(script(0x22)), "c2 -> poolB");
    assertTrue(restored.isRegistered(key(0x11)), "c1 registered");
    assertTrue(restored.isRegistered(script(0x22)), "c2 registered");

    // registered pools + VRF keys + pending retirement.
    assertTrue(restored.isPoolRegistered(poolA), "poolA registered");
    assertArrayEquals(
        orig.poolVrfKeyHash(poolA).orElseThrow(),
        restored.poolVrfKeyHash(poolA).orElseThrow(),
        "poolA VRF key");
    assertEquals(Map.of(poolA, 50L), restored.pendingRetirements(), "pending retirement preserved");

    // v2 completeness fields: previously silently omitted, now round-tripped.
    assertEquals(500_000_000L, restored.poolDeposit(), "poolDeposit preserved");
    assertEquals(6L, restored.govActionLifetime(), "govActionLifetime preserved");
    assertEquals(
        Optional.of(2_000_000L),
        restored.stakeDepositOf(key(0x11)),
        "folded stake deposit (c1) preserved");
    assertEquals(
        Optional.of(3_000_000L),
        restored.stakeDepositOf(key(0x33)),
        "bootstrap stake deposit (c3) preserved");
    // currentPoolParams round-trips (value-compare its fields; PoolParameters keeps its raw-wire
    // byte[]s by reference, so the byte-exact re-encode test covers those bytes, not equals()).
    assertEquals(
        2,
        restored.currentPoolParams().size(),
        "both current pool params (poolA, poolB) preserved");
    PoolParameters curA = restored.currentPoolParametersOf(poolA).orElseThrow();
    assertEquals(1_000L, curA.pledge(), "current poolA pledge");
    assertEquals(key(0x99), curA.rewardAccount(), "current poolA reward account");
    assertEquals(
        orig.proposalDeposits(), restored.proposalDeposits(), "proposal deposits round-trip");
  }

  /**
   * The single boundary {@link #restoredStateTicksBoundaryRefundsIdenticallyToUncheckpointed}
   * crosses: 42 → 43.
   */
  private static final long BOUNDARY_EPOCH = 43L;

  /**
   * The {@code expiresAfter} of the tabled proposal, chosen so its deposit comes back at exactly
   * {@link #BOUNDARY_EPOCH} — the same boundary that reaps the retiring pool. A gov action is
   * removed at the boundary entering {@code expiresAfter + 2}, not {@code + 1}: the removal test is
   * {@code gasExpiresAfter < reCurrentEpoch} (cardano-ledger {@code 9edd1c66}, {@code
   * Conway/Rules/Ratify.hs:357}) and {@code reCurrentEpoch} is the epoch that just
   * <em>completed</em> ({@code Conway/Rules/Epoch.hs:372} creates the pulser at the boundary into
   * {@code eNo}; {@code Governance/DRepPulser.hs:404} consumes it one boundary later).
   */
  private static final long GOV_EXPIRES_AFTER = BOUNDARY_EPOCH - 2L;

  /**
   * A focused state that does nothing on its own but, when an epoch boundary is crossed, must
   * refund a retiring pool's deposit and return an expired gov-action's deposit — both to reward
   * balances (the σ reward half). Operating epoch 42; a pool retiring at {@link #BOUNDARY_EPOCH}
   * with a 500 deposit and a proposal expiring after {@link #GOV_EXPIRES_AFTER} with a 1000
   * deposit, so both land at the same boundary.
   */
  private static LedgerState buildBoundaryRefundState() {
    Credential poolReward = key(0x55); // the retiring pool's reward account (a registered staker)
    Credential govReturn = key(0x66); // the expired proposal's return account
    byte[] poolA = filled(28, 0xAA);
    byte[] vrfA = filled(32, 0xA0);

    LedgerState s = new LedgerState();

    // Operate at epoch 42 with empty frozen snapshots — the refunds don't depend on the σ bulk.
    StakeSnapshot empty = new StakeSnapshot(new HashMap<>(), new HashMap<>());
    s.seedSnapshots(empty, empty, empty, 42);

    // Register the pool (reward account = poolReward) and schedule it to retire entering
    // BOUNDARY_EPOCH.
    s.seedPoolVrfKeys(new HashMap<>(Map.of(hex(poolA), vrfA)));
    PoolParameters pp =
        new PoolParameters(0L, 340L, Ratio.of(1, 100), poolReward, List.of(), List.of());
    s.seedPoolParams(new HashMap<>(Map.of(hex(poolA), pp)));
    // Register both reward accounts as stakers: LED-6/B7 routes a refund/return for a DEREGISTERED
    // account to the treasury, so govReturn must be registered for the gov-action deposit to credit
    // its reward balance (as poolReward's must be for the POOLREAP refund).
    s.seedDelegations(new HashMap<>(Map.of(poolReward, poolA, govReturn, poolA)));
    s.seedPoolDeposit(500L);
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(new PoolRetirement(poolA, BOUNDARY_EPOCH))));

    // A tabled proposal returning 1000 to govReturn, expiring after GOV_EXPIRES_AFTER (= 41) and so
    // returned entering GOV_EXPIRES_AFTER + 2 = BOUNDARY_EPOCH.
    Governance.GovActionId ga = new Governance.GovActionId(filled(32, 0xDD), 0);
    s.seedGovActionLifetime(6L);
    s.seedProposalDeposits(
        Map.of(
            ga,
            new Governance.ProposalProcedure(
                1_000L, rewardAccount(govReturn), new Governance.GovAction.InfoAction())),
        Map.of(ga, GOV_EXPIRES_AFTER));

    s.seedPots(new Pots(10_000L, 45_000_000_000_000_000L, 0L));
    return s;
  }

  /**
   * The gap-closing regression: a checkpoint that omits {@code poolDeposit} / {@code
   * proposalDeposits} looks correct until an epoch boundary is crossed after restore — the POOLREAP
   * deposit refund and the gov-action-deposit return both credit the σ reward half, and a state
   * restored without those fields reaps/expires but refunds <em>nothing</em>, silently
   * undercounting σ (and, when a reward account is deregistered, the treasury). So we tick a
   * boundary <b>after</b> restore and assert the refund/return land exactly as in the
   * never-checkpointed state (hand-verifiable: +500 to the pool's reward account, +1000 to the
   * proposal's return account). With the pre-fix serializer this test fails — the restored state's
   * balances stay at zero.
   */
  @Test
  void restoredStateTicksBoundaryRefundsIdenticallyToUncheckpointed() {
    LedgerState orig = buildBoundaryRefundState();

    // snapshot -> CBOR -> decode -> restore into a FRESH LedgerState.
    LedgerState restored = new LedgerState();
    restored.restore(
        LedgerStateCheckpointCodec.decode(LedgerStateCheckpointCodec.encode(orig.snapshot())));

    // Cross the same boundary (epoch 42 -> BOUNDARY_EPOCH) on both: reap the pool retiring at
    // BOUNDARY_EPOCH and return the proposal that expired after GOV_EXPIRES_AFTER.
    orig.tickEpoch();
    restored.tickEpoch();

    Credential poolReward = key(0x55);
    Credential govReturn = key(0x66);

    // Hand-verifiable exact landings on the restored, checkpointed state.
    assertEquals(
        500L, restored.rewardBalanceOf(poolReward), "POOLREAP deposit refunded to the reward acct");
    assertEquals(
        1_000L, restored.rewardBalanceOf(govReturn), "expired gov-action deposit returned");
    assertEquals(BOUNDARY_EPOCH, restored.currentEpoch(), "boundary crossed");

    // ...and identical to the never-checkpointed state that crossed the same boundary.
    assertEquals(
        orig.rewardBalanceOf(poolReward),
        restored.rewardBalanceOf(poolReward),
        "refund matches the uncheckpointed state");
    assertEquals(
        orig.rewardBalanceOf(govReturn),
        restored.rewardBalanceOf(govReturn),
        "return matches the uncheckpointed state");
    assertEquals(orig.pots(), restored.pots(), "pots identical after the boundary");
  }

  /**
   * A restart must not silently downgrade a key-bearing pool's {@code GetStakePoolParams} reply
   * back to the pre-w30 nine-element group: the captured {@code leios_key} has to survive the
   * checkpoint like {@code rawRelays}/{@code rawMetadata} do.
   */
  @Test
  void leiosKeySurvivesTheCheckpointRoundTrip() {
    byte[] keyed = filled(28, 0xAA);
    byte[] keyless = filled(28, 0xBB);
    byte[] rawLeiosKey =
        new com.zw3rk.bean.cbor.CborWriter()
            .writeArrayHeader(2)
            .writeBytes(filled(96, 0xC1))
            .writeBytes(filled(48, 0xD2))
            .toByteArray();
    LedgerState orig = new LedgerState();
    orig.seedPoolParams(
        new HashMap<>(
            Map.of(
                hex(keyed),
                new PoolParameters(
                        1_000L, 340L, Ratio.of(1, 50), key(0x99), List.of(key(0x77)), List.of())
                    .withLeiosKey(Optional.of(rawLeiosKey)),
                hex(keyless),
                new PoolParameters(
                    2_000L, 340L, Ratio.of(2, 50), script(0x88), List.of(key(0x66)), List.of()))));

    Map<String, PoolParameters> decoded =
        LedgerStateCheckpointCodec.decode(LedgerStateCheckpointCodec.encode(orig.snapshot()))
            .poolParams();
    assertArrayEquals(
        rawLeiosKey,
        decoded.get(hex(keyed)).rawLeiosKey().orElseThrow(),
        "the verbatim leios_key must round-trip");
    assertTrue(decoded.get(hex(keyless)).rawLeiosKey().isEmpty(), "a keyless pool stays keyless");
  }

  @Test
  void pointerStakeSurvivesTheCheckpointRoundTrip() {
    // SEC-B-3. The certificate registration pointers (Ptr(slot, txIx, certIx) -> credential) and
    // the flag that counts their coin toward the frozen stake snapshots must travel with the
    // checkpoint once pointer stake is active, or a resume resolves pointer-address UTxO
    // differently from the fold. The flag (not the map) gates the v15 layout, so an inactive
    // state keeps its exact v8–v14 bytes.
    Credential c1 = key(0x11);
    Credential c2 = script(0x22);
    LedgerState orig = new LedgerState();
    orig.setPointerStakeActive(true);
    orig.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            Map.of(),
            List.of(),
            List.of(
                new StakeDelegationCerts.StakeRegistration(
                    c1, java.util.OptionalLong.of(2_000_000L), 1),
                new StakeDelegationCerts.StakeRegistration(
                    c2, java.util.OptionalLong.of(2_000_000L), 0))),
        100L,
        3);
    LedgerState.Snapshot snap = orig.snapshot();
    assertTrue(snap.pointerStakeActive(), "precondition: the flag is set");
    assertEquals(
        Map.of(
            new Addresses.StakePointer(100L, 3, 1), c1,
            new Addresses.StakePointer(100L, 3, 0), c2),
        snap.stakePointers(),
        "precondition: both registration pointers are recorded");

    byte[] cbor = LedgerStateCheckpointCodec.encode(snap);
    assertEquals(
        LedgerStateCheckpointCodec.FORMAT_VERSION_V15,
        checkpointVersion(cbor),
        "an active pointer-stake state writes v15");

    LedgerState.Snapshot decoded = LedgerStateCheckpointCodec.decode(cbor);
    assertTrue(decoded.pointerStakeActive(), "the flag must travel with the checkpoint");
    assertEquals(
        snap.stakePointers(), decoded.stakePointers(), "the pointer table must round-trip");

    // The encoding is deterministic: a decode/re-encode cycle is byte-identical.
    assertArrayEquals(
        cbor,
        LedgerStateCheckpointCodec.encode(decoded),
        "the v15 encoding must be byte-deterministic");

    LedgerState restored = new LedgerState();
    restored.restore(decoded);
    assertTrue(restored.pointerStakeActive(), "restore() must reinstate the flag");
    assertEquals(
        snap.stakePointers(),
        restored.snapshot().stakePointers(),
        "restore() must reinstate the pointer table");

    // An inactive state — even the same pointers recorded — keeps its pre-v15 bytes.
    LedgerState plain = new LedgerState();
    plain.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            Map.of(),
            List.of(),
            List.of(
                new StakeDelegationCerts.StakeRegistration(
                    c1, java.util.OptionalLong.of(2_000_000L), 1))),
        100L,
        3);
    assertTrue(
        checkpointVersion(LedgerStateCheckpointCodec.encode(plain.snapshot()))
            < LedgerStateCheckpointCodec.FORMAT_VERSION_V15,
        "pointerStakeActive == false must not emit v15");
  }

  @Test
  void drepAnchorsSurviveTheCheckpointRoundTrip() {
    // DEBUG-EPOCHSTATE gate 1 / TRUST. Every snapshot boot seeds the recorded DRep anchors
    // (LedgerAccountingSnapshotSeed), so a checkpoint cut from a live state carries them and the
    // encoder writes v16. The reader must accept v16 — while it refused, every TRUST resume
    // decoded only the governance slice, fell back to the SNAPSHOT seed, and wedged on the
    // sigma-at-snapshot vs UTxO-at-checkpoint mismatch (#157/#149).
    Credential d1 = key(0xD1);
    Credential d2 = script(0xD2);
    byte[] anchor1 =
        new com.zw3rk.bean.cbor.CborWriter()
            .writeArrayHeader(2)
            .writeText("https://example.com/drep1.json")
            .writeBytes(filled(32, 0xA1))
            .toByteArray();
    byte[] anchor2 =
        new com.zw3rk.bean.cbor.CborWriter()
            .writeArrayHeader(2)
            .writeText("https://example.com/drep2.json")
            .writeBytes(filled(32, 0xA2))
            .toByteArray();
    LedgerState orig = new LedgerState();
    orig.seedDRepDeposits(Map.of(d1, 500_000_000L, d2, 500_000_000L));
    orig.seedDRepAnchors(Map.of(d1, anchor1, d2, anchor2));
    LedgerState.Snapshot snap = orig.snapshot();
    assertAnchorsEqual(
        Map.of(d1, anchor1, d2, anchor2), snap.drepAnchors(), "precondition: anchors recorded");

    byte[] cbor = LedgerStateCheckpointCodec.encode(snap);
    assertEquals(
        LedgerStateCheckpointCodec.FORMAT_VERSION_V16,
        checkpointVersion(cbor),
        "a state with recorded DRep anchors writes v16");

    LedgerState.Snapshot decoded = LedgerStateCheckpointCodec.decode(cbor);
    assertAnchorsEqual(
        Map.of(d1, anchor1, d2, anchor2),
        decoded.drepAnchors(),
        "the anchors must travel with the checkpoint");

    // The encoding is deterministic: a decode/re-encode cycle is byte-identical.
    assertArrayEquals(
        cbor,
        LedgerStateCheckpointCodec.encode(decoded),
        "the v16 encoding must be byte-deterministic");

    LedgerState restored = new LedgerState();
    restored.restore(decoded);
    assertAnchorsEqual(
        Map.of(d1, anchor1, d2, anchor2),
        restored.snapshot().drepAnchors(),
        "restore() must reinstate the anchors, or the resume falls back to the seed");
  }

  /**
   * Anchor maps compare by content: the values are verbatim CBOR item bytes, so two maps with
   * independently-decoded arrays are equal only per-key.
   */
  private static void assertAnchorsEqual(
      Map<Credential, byte[]> expected, Map<Credential, byte[]> actual, String what) {
    assertEquals(expected.keySet(), actual.keySet(), what + ": anchor keys");
    for (Map.Entry<Credential, byte[]> e : expected.entrySet()) {
      assertArrayEquals(e.getValue(), actual.get(e.getKey()), what + ": anchor of " + e.getKey());
    }
  }

  @Test
  void emptyAnchorsKeepTheirOlderVersion() {
    // The minimal-encoding rule: a state with no recorded anchor still writes its older version
    // byte-identically, so an empty anchor map does not force v16.
    LedgerState orig = buildRich();
    assertTrue(
        orig.snapshot().drepAnchors().isEmpty(), "precondition: the rich fixture has no anchors");
    byte[] cbor = LedgerStateCheckpointCodec.encode(orig.snapshot());
    assertTrue(
        checkpointVersion(cbor) < LedgerStateCheckpointCodec.FORMAT_VERSION_V16,
        "no anchors must not emit v16");
    assertEquals(
        Map.of(),
        LedgerStateCheckpointCodec.decode(cbor).drepAnchors(),
        "an older stream decodes with unknown anchors");
  }

  @Test
  void aV15CheckpointStillDecodesWithUnknownAnchors() {
    // Backward compatibility, the same property every prior bump kept: an existing on-disk
    // checkpoint must still load. A v15 payload carries no anchor field and must read as unknown
    // rather than failing.
    LedgerState orig = new LedgerState();
    Credential d1 = key(0xD1);
    orig.seedDRepDeposits(Map.of(d1, 500_000_000L));
    orig.seedDRepAnchors(
        Map.of(
            d1,
            new com.zw3rk.bean.cbor.CborWriter()
                .writeArrayHeader(2)
                .writeText("https://example.com/drep1.json")
                .writeBytes(filled(32, 0xA1))
                .toByteArray()));
    byte[] v16 = LedgerStateCheckpointCodec.encode(orig.snapshot());
    byte[] v15 = dropTrailingField(v16, 15);

    LedgerState.Snapshot decoded = LedgerStateCheckpointCodec.decode(v15);
    assertEquals(Map.of(), decoded.drepAnchors(), "a v15 checkpoint has no anchors");
    assertEquals(
        orig.snapshot().drepDeposits(),
        decoded.drepDeposits(),
        "downgrading only drops the anchor field");
  }

  /**
   * Re-frame a checkpoint encoding as its predecessor by dropping the trailing field: arity - 1,
   * the older version word, every other payload item verbatim. Built by re-reading the stream
   * rather than by hand-writing CBOR, so the fixture cannot drift away from what the encoder
   * actually produces.
   */
  private static byte[] dropTrailingField(byte[] higher, int lowerVersion) {
    com.zw3rk.bean.cbor.CborReader r =
        new com.zw3rk.bean.cbor.CborReader(java.lang.foreign.MemorySegment.ofArray(higher));
    long arity = r.readArrayHeader();
    com.zw3rk.bean.cbor.CborWriter w = new com.zw3rk.bean.cbor.CborWriter();
    w.writeArrayHeader(arity - 1).writeText(r.readTextString());
    r.readUInt(); // the higher version word
    w.writeUInt(lowerVersion);
    // Copy every payload item except the last (the bump's field), verbatim.
    for (long i = 0; i < arity - 3; i++) {
      w.writeEncoded(com.zw3rk.bean.cbor.CborSegments.bytes(r.readRawItem()));
    }
    return w.toByteArray();
  }

  /** The version word of a checkpoint stream: {@code [arity, magic, version, ...]}. */
  private static int checkpointVersion(byte[] cbor) {
    com.zw3rk.bean.cbor.CborReader r =
        new com.zw3rk.bean.cbor.CborReader(java.lang.foreign.MemorySegment.ofArray(cbor));
    r.readArrayHeader();
    r.readTextString();
    return Math.toIntExact(r.readUInt());
  }

  @Test
  void pendingTreasuryDonationSurvivesTheCheckpointRoundTrip() {
    // T21 / F12. A treasury_donation (tx body key 22) accrues in the UTxO rule and only reaches the
    // treasury at the EPOCH boundary. The checkpoint did not carry the accumulator, so a mid-epoch
    // resume forgot every donation accrued so far in that epoch and the treasury came up short by
    // exactly that sum at the next boundary. The field's own javadoc admitted the gap; this closes
    // it with a v5 -> v6 format bump.
    LedgerState orig = new LedgerState();
    orig.seedPots(new Pots(100L, 1_000L, 50L));
    Transaction donating =
        new Transaction(
            filled(32, 0x5A), List.of(), List.of(), 170_000L, 0L, 7_000_000L, Certificates.NONE);
    orig.accrueTreasuryDonation(donating);
    assertEquals(7_000_000L, orig.pendingTreasuryDonation(), "precondition: the donation accrued");

    LedgerState.Snapshot decoded =
        LedgerStateCheckpointCodec.decode(LedgerStateCheckpointCodec.encode(orig.snapshot()));
    assertEquals(
        7_000_000L,
        decoded.pendingTreasuryDonation(),
        "the pending donation must travel with the checkpoint");

    // And it must survive all the way back into a restored state, so the next boundary pays it.
    LedgerState restored = new LedgerState();
    restored.restore(decoded);
    assertEquals(
        7_000_000L,
        restored.pendingTreasuryDonation(),
        "restore() must reinstate the accumulator, else the boundary underpays the treasury");
  }

  @Test
  void aV5CheckpointStillDecodesWithNoPendingDonation() {
    // Backward compatibility, the same property every prior bump kept: an existing on-disk
    // checkpoint must still load, so a producer restart never needs a wipe. A v5 payload carries no
    // donation field, and must read as zero rather than failing.
    LedgerState orig = buildRich();
    byte[] v6 = LedgerStateCheckpointCodec.encode(orig.snapshot());
    byte[] v5 = downgradeToV5(v6);

    LedgerState.Snapshot decoded = LedgerStateCheckpointCodec.decode(v5);
    assertEquals(
        0L, decoded.pendingTreasuryDonation(), "a v5 checkpoint has no donation; it reads as zero");
    // The rest of the v5 payload must still arrive intact.
    assertEquals(
        orig.snapshot().poolParams().keySet(),
        decoded.poolParams().keySet(),
        "downgrading only drops the donation field");
  }

  /**
   * Re-frame a v6 encoding as the v5 it extends: arity 21 -> 20, version 6 -> 5, and drop the
   * trailing donation field. Built by re-reading the v6 stream rather than by hand-writing CBOR, so
   * the fixture cannot drift away from what the encoder actually produces.
   */
  private static byte[] downgradeToV5(byte[] v6) {
    com.zw3rk.bean.cbor.CborReader r =
        new com.zw3rk.bean.cbor.CborReader(java.lang.foreign.MemorySegment.ofArray(v6));
    long arity = r.readArrayHeader();
    com.zw3rk.bean.cbor.CborWriter w = new com.zw3rk.bean.cbor.CborWriter();
    w.writeArrayHeader(arity - 1).writeText(r.readTextString());
    r.readUInt(); // the v6 version word
    w.writeUInt(5);
    // Copy every payload item except the last (the donation), verbatim.
    for (long i = 0; i < arity - 3; i++) {
      w.writeEncoded(com.zw3rk.bean.cbor.CborSegments.bytes(r.readRawItem()));
    }
    return w.toByteArray();
  }

  @Test
  void encodeIsDeterministicAndByteExactAcrossReencode() {
    LedgerState orig = buildRich();
    byte[] first = LedgerStateCheckpointCodec.encode(orig.snapshot());

    LedgerState restored = new LedgerState();
    restored.restore(LedgerStateCheckpointCodec.decode(first));
    byte[] second = LedgerStateCheckpointCodec.encode(restored.snapshot());

    assertArrayEquals(
        first, second, "encode is byte-identical across a snapshot->restore round-trip");
  }

  @Test
  void emptyZeroStateRoundTripsCleanly() {
    LedgerState empty = new LedgerState();
    byte[] cbor = LedgerStateCheckpointCodec.encode(empty.snapshot());
    LedgerState.Snapshot decoded = LedgerStateCheckpointCodec.decode(cbor);
    LedgerState restored = new LedgerState();
    restored.restore(decoded);

    assertEquals(-1L, restored.currentEpoch(), "unseeded epoch");
    assertTrue(restored.pots().isEmpty(), "no pots");
    assertTrue(restored.poolDistributionForEpoch(0).isEmpty(), "no distribution before seeding");
    assertEquals(0, restored.delegationCount(), "no delegations");
    assertEquals(0, restored.registeredPoolCount(), "no pools");
    assertArrayEquals(
        cbor,
        LedgerStateCheckpointCodec.encode(restored.snapshot()),
        "empty state re-encodes identically");
  }

  @Test
  void truncatedCborFailsLoudlyRatherThanRestoringPartialState() {
    byte[] cbor = LedgerStateCheckpointCodec.encode(buildRich().snapshot());
    byte[] truncated = Arrays.copyOf(cbor, cbor.length / 2);
    assertThrows(
        RuntimeException.class,
        () -> LedgerStateCheckpointCodec.decode(truncated),
        "a truncated checkpoint must not decode to a partial state");
  }

  @Test
  void trailingGarbageIsRejected() {
    byte[] cbor = LedgerStateCheckpointCodec.encode(new LedgerState().snapshot());
    byte[] withTrailer = Arrays.copyOf(cbor, cbor.length + 1);
    withTrailer[cbor.length] = (byte) 0xFF;
    assertThrows(
        RuntimeException.class,
        () -> LedgerStateCheckpointCodec.decode(withTrailer),
        "trailing bytes after the checkpoint must be rejected");
  }

  @Test
  void aHugeWireMapCountFailsAtEofInsteadOfExhaustingMemory() {
    byte[] good = LedgerStateCheckpointCodec.encode(buildRich().snapshot());
    // The second top-level slot is the reward-balances credential->long map: keep the
    // magic/version/snapshots prefix, then declare a ~3.2e9-entry map with no entries behind it.
    com.zw3rk.bean.cbor.CborReader probe =
        new com.zw3rk.bean.cbor.CborReader(java.lang.foreign.MemorySegment.ofArray(good));
    probe.readArrayHeader();
    probe.readTextString();
    probe.readUInt();
    probe.skipValue(); // snapshots
    int cut = Math.toIntExact(probe.position());
    // 0xBB + 8-byte 0x00000000BFFFFFFF: pre-fix (int)(n * 2) == 0x7FFFFFFE (~2.1e9 slots).
    byte[] header = {(byte) 0xBB, 0, 0, 0, 0, (byte) 0xBF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF};
    byte[] evil = Arrays.copyOf(good, cut + header.length);
    System.arraycopy(header, 0, evil, cut, header.length);
    assertThrows(
        com.zw3rk.bean.cbor.CborException.class,
        () -> LedgerStateCheckpointCodec.decode(evil),
        "an unvalidated wire count must fail at EOF, not allocate gigabytes up front");
  }

  @Test
  void wrongMagicIsRejected() {
    // A well-formed top-level CBOR array (magic + version + 17 payload slots) whose first element
    // is
    // the wrong magic text; decode reads the arity then the magic, so the payload is never touched.
    com.zw3rk.bean.cbor.CborWriter w = new com.zw3rk.bean.cbor.CborWriter();
    w.writeArrayHeader(19).writeText("not-a-bean-checkpoint").writeUInt(2);
    for (int i = 0; i < 17; i++) {
      w.writeNull();
    }
    assertThrows(
        IllegalStateException.class,
        () -> LedgerStateCheckpointCodec.decode(w.toByteArray()),
        "an unknown magic must be rejected");
  }

  // ---- R2 NEW H-2: v18 carries the latest Peras cert round; Origin keeps older bytes ------------

  @Test
  void perasRoundSurvivesCheckpointRoundTripAsV18() {
    LedgerState withRound = buildRich();
    withRound.setPerasLatestCertOnChainRoundForCheckpoint(java.util.OptionalLong.of(42L));
    byte[] cbor = LedgerStateCheckpointCodec.encode(withRound.snapshot());
    assertEquals(
        LedgerStateCheckpointCodec.FORMAT_VERSION_V18,
        checkpointVersion(cbor),
        "a present Peras round writes v18");
    LedgerState.Snapshot decoded = LedgerStateCheckpointCodec.decode(cbor);
    assertEquals(java.util.OptionalLong.of(42L), decoded.latestPerasCertOnChainRound());
    LedgerState restored = new LedgerState();
    restored.restore(decoded);
    assertEquals(
        java.util.OptionalLong.of(42L), restored.perasLatestCertOnChainRoundForCheckpoint());
    // Re-encode byte-identical (the codec's byte-exact contract).
    assertArrayEquals(cbor, LedgerStateCheckpointCodec.encode(restored.snapshot()));
  }

  @Test
  void originPerasRoundKeepsPreV18BytesAndDecodesEmpty() {
    LedgerState plain = buildRich();
    byte[] cbor = LedgerStateCheckpointCodec.encode(plain.snapshot());
    assertTrue(
        checkpointVersion(cbor) < LedgerStateCheckpointCodec.FORMAT_VERSION_V18,
        "Origin keeps the exact older layout (minimal-encoding rule)");
    assertEquals(
        java.util.OptionalLong.empty(),
        LedgerStateCheckpointCodec.decode(cbor).latestPerasCertOnChainRound(),
        "pre-v18 checkpoints decode as Origin (pre-bump behaviour)");
  }

  // ---- R3 H-1/L-3: strict v18 arity (one item for item 33) and absent stakeDRep -----------------

  @Test
  void v18EncodingHasStrictArity33AndNoTrailingItems() {
    LedgerState withRound = buildRich();
    withRound.setPerasLatestCertOnChainRoundForCheckpoint(java.util.OptionalLong.of(42L));
    byte[] cbor = LedgerStateCheckpointCodec.encode(withRound.snapshot());
    com.zw3rk.bean.cbor.CborReader r =
        new com.zw3rk.bean.cbor.CborReader(java.lang.foreign.MemorySegment.ofArray(cbor));
    long arity = r.readArrayHeader();
    assertEquals(33, arity, "v18 top-level array declares exactly 33 items");
    for (int i = 0; i < arity; i++) {
      r.skipValue();
    }
    assertFalse(r.hasRemaining(), "no dangling CBOR item after the 33 declared v18 items");
  }

  @Test
  void v18AbsentStakeDRepWithDelegatorsRoundTripsLosslessly() {
    LedgerState.Snapshot base = buildRich().snapshot();
    LedgerState.Snapshot absent =
        new LedgerState.Snapshot(
            base.snapshots(),
            base.rewardBalances(),
            base.pots(),
            base.rewardParams(),
            base.poolParams(),
            base.registeredPools(),
            base.delegations(),
            base.registeredStake(),
            base.blocksThisEpoch(),
            base.blocksPrevEpoch(),
            base.pendingRetirements(),
            base.stakeDeposits(),
            base.bootstrapStakeDeposits(),
            base.currentPoolParams(),
            base.poolDeposit(),
            base.govActionLifetime(),
            base.proposalDeposits(),
            base.poolLeiosKeys(),
            base.pendingTreasuryDonation(),
            base.rewardFeeSnapshot(),
            base.stagedRewardParams(),
            base.drepDeposits(),
            base.poolRegistrationEpochs(),
            Map.of(key(0x44), java.util.Set.of(key(0x55))),
            base.futureStakePools(),
            base.poolDeposits(),
            base.keyDeposit(),
            base.w42BlsStamps(),
            base.stakePointers(),
            base.pointerStakeActive(),
            java.util.Optional.empty(),
            base.drepAnchors(),
            java.util.OptionalLong.of(42L));
    byte[] cbor = LedgerStateCheckpointCodec.encode(absent);
    assertEquals(
        LedgerStateCheckpointCodec.FORMAT_VERSION_V18,
        checkpointVersion(cbor),
        "a present Peras round writes v18 even with absent stakeDRep");
    LedgerState.Snapshot decoded = LedgerStateCheckpointCodec.decode(cbor);
    assertEquals(
        java.util.Optional.empty(),
        decoded.stakeDRep(),
        "absent stakeDRep must not become an authoritative-empty map under v18");
    assertEquals(
        Map.of(key(0x44), java.util.Set.of(key(0x55))), decoded.drepDelegators());
    assertEquals(java.util.OptionalLong.of(42L), decoded.latestPerasCertOnChainRound());
  }
}
