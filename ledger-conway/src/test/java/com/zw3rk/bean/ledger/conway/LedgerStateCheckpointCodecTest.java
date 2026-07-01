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
 * restart on a persistent bean-index backend restores the ledger-accounting state from this
 * checkpoint instead of re-folding from genesis, so the CBOR round-trip must reproduce every
 * accounting query surface (σ, pots, reward balances, block counts, delegations) and be
 * byte-identical.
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
            new HashMap<>(Map.of(c1, 100L, c2, 200L)),
            new HashMap<>(Map.of(c1, poolA, c2, poolB)));
    StakeSnapshot set =
        new StakeSnapshot(
            new HashMap<>(Map.of(c1, 150L, c2, 250L, c3, 50L)),
            new HashMap<>(Map.of(c1, poolA, c2, poolB, c3, poolA)));
    StakeSnapshot mark =
        new StakeSnapshot(
            new HashMap<>(Map.of(c1, 160L)), new HashMap<>(Map.of(c1, poolA)));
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
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(new PoolRetirement(poolA, 50L))));

    return s;
  }

  /** poolId hex → total active stake, extracted from a distribution for order-independent compare. */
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
    assertEquals(
        orig.rewardBalanceOf(key(0x11)), restored.rewardBalanceOf(key(0x11)), "reward c1");
    assertEquals(
        orig.rewardBalanceOf(key(0x33)), restored.rewardBalanceOf(key(0x33)), "reward c3");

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
    assertEquals(
        Map.of(poolA, 50L), restored.pendingRetirements(), "pending retirement preserved");
  }

  @Test
  void encodeIsDeterministicAndByteExactAcrossReencode() {
    LedgerState orig = buildRich();
    byte[] first = LedgerStateCheckpointCodec.encode(orig.snapshot());

    LedgerState restored = new LedgerState();
    restored.restore(LedgerStateCheckpointCodec.decode(first));
    byte[] second = LedgerStateCheckpointCodec.encode(restored.snapshot());

    assertArrayEquals(first, second, "encode is byte-identical across a snapshot->restore round-trip");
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
  void wrongMagicIsRejected() {
    // A well-formed CBOR array of 13 items whose first element is the wrong magic text.
    com.zw3rk.bean.cbor.CborWriter w = new com.zw3rk.bean.cbor.CborWriter();
    w.writeArrayHeader(13).writeText("not-a-bean-checkpoint").writeUInt(1);
    for (int i = 0; i < 11; i++) {
      w.writeNull();
    }
    assertThrows(
        IllegalStateException.class,
        () -> LedgerStateCheckpointCodec.decode(w.toByteArray()),
        "an unknown magic must be rejected");
  }
}
