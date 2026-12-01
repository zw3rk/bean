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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.node.NodeConfig.PeerGovernorMode;
import com.zw3rk.bean.node.NodeConfig.PeerRankMode;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * REUSE-4 (2026-07-13 review §REUSE-4): pins the {@link MultiPeerConfig} record that replaced the
 * nine post-construction {@code MultiPeerFollower.setXxx} setters. These are the characterization
 * tests proving <b>construction-with-config == the old setter sequence</b>: the compact constructor
 * normalises each field exactly as its retired setter did (clamp, null-default, defensive copy),
 * and building a follower with a config applies those values — including {@code setSeedPeers}'s
 * side effect of registering the seeds as the registry's trust anchors (#183) — at construction
 * time.
 */
final class MultiPeerConfigTest {

  /** A no-op sink for constructing a {@link ReorgCoordinator} the follower needs. */
  private static final class NoopSink implements BlockSink {
    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }

  /** Construct a bare follower (no follow is run) with the given config, to inspect its wiring. */
  private static MultiPeerFollower followerWith(ChainDb db, MultiPeerConfig config) {
    return new MultiPeerFollower(
        db,
        new ReorgCoordinator(db, new NoopSink()),
        new MultiPeerSelection(ChainOrder.conway()),
        () -> null, // validator factory — never invoked without a follow
        8,
        address -> null, // session factory — never invoked without a follow
        Point.ORIGIN,
        0L,
        config);
  }

  private static ChainDb emptyChain(java.nio.file.Path dir) {
    return new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
  }

  @Test
  void defaultsCarryEveryDocumentedDefault() {
    MultiPeerConfig c = MultiPeerConfig.defaults();
    assertTrue(c.liveEpochNonce().isEmpty(), "no producer η feed by default");
    assertTrue(c.tipEvents().isEmpty(), "no tip-event consumer by default");
    assertTrue(c.leiosHeaderDetector().isEmpty(), "no leios header detector by default");
    assertEquals(1, c.pipelineDepth(), "the legacy synchronous consume depth");
    assertEquals(
        MultiPeerConfig.DEFAULT_SECURITY_PARAM_K,
        c.securityParamK(),
        "k defaults to mainnet's 2160");
    assertEquals(2160, c.securityParamK());
    assertEquals(
        PeerGovernorMode.OFF, c.peerGovernorMode(), "the governor is OFF (no-op) by default");
    assertSame(MultiPeerFollower.RttView.NONE, c.rttView(), "no RTT signal by default");
    assertEquals(Set.of(), c.shadowLocalRoots());
    assertEquals(Set.of(), c.seedPeers());
    assertFalse(c.warmPool(), "warm/hot split off by default");
    assertEquals(
        MultiPeerConfig.DEFAULT_HOT_TARGET, c.hotTarget(), "unbounded hot ceiling by default");
    assertEquals(Integer.MAX_VALUE, c.hotTarget());
    assertEquals(Set.of(), c.bigLedgerView().get(), "no big-ledger protection by default");
    assertEquals(PeerRankMode.ADOPTION, c.peerRank(), "adoption-ranked retention by default");
  }

  @Test
  void compactConstructorClampsTheTwoIntegerKnobsToAtLeastOne() {
    // Exactly as the retired setPipelineDepth / setSecurityParam / setWarmPool did (Math.max(1,
    // x)).
    MultiPeerConfig c =
        MultiPeerConfig.builder().pipelineDepth(0).securityParamK(-5).warmPool(true, 0).build();
    assertEquals(1, c.pipelineDepth(), "pipelineDepth clamps up to 1 (matches setPipelineDepth)");
    assertEquals(1, c.securityParamK(), "securityParamK clamps up to 1 (matches setSecurityParam)");
    assertEquals(1, c.hotTarget(), "hotTarget clamps up to 1 (matches setWarmPool)");
    assertTrue(c.warmPool());
  }

  @Test
  void defaultsDisableTheStaleForkReanchor() {
    // Fix 1: the all-default config leaves the adopt-side fork-lock escape OFF, with no wall-clock
    // source (Long.MIN_VALUE ⇒ it can never arm) — byte-identical to pre-Fix-1 adoption.
    MultiPeerConfig c = MultiPeerConfig.defaults();
    assertEquals(
        com.zw3rk.bean.consensus.MultiPeerSelection.StaleForkReanchorMode.OFF,
        c.staleForkReanchorMode(),
        "the stale-fork re-anchor is OFF by default");
    assertEquals(
        Long.MIN_VALUE, c.wallClockSlot().getAsLong(), "no wall-clock source by default (unknown)");
  }

  @Test
  void nullInputsFallBackToTheDocumentedDefaults() {
    // Mirrors each setter's null-guard; passing nulls to the canonical constructor normalises them.
    MultiPeerConfig c =
        new MultiPeerConfig(
            null, null, null, 3, 7, null, null, null, null, false, 5, null, null, 0.0, false, null,
            null, null, null, null, null, null);
    assertTrue(c.liveEpochNonce().isEmpty());
    assertEquals(Set.of(), c.ownRelays().get());
    assertTrue(c.tipEvents().isEmpty());
    assertTrue(c.leiosHeaderDetector().isEmpty());
    assertEquals(3, c.pipelineDepth());
    assertEquals(7, c.securityParamK());
    assertEquals(PeerGovernorMode.OFF, c.peerGovernorMode());
    assertSame(MultiPeerFollower.RttView.NONE, c.rttView());
    assertEquals(Set.of(), c.shadowLocalRoots());
    assertEquals(Set.of(), c.seedPeers());
    assertEquals(5, c.hotTarget());
    assertEquals(Set.of(), c.bigLedgerView().get());
    assertEquals(PeerRankMode.ADOPTION, c.peerRank());
    // #23: the two new liveness feeds normalise null → empty (inert watchdog, no shed).
    assertTrue(c.mempoolDepth().isEmpty());
    assertTrue(c.livenessShed().isEmpty());
    // RCA option 3: the deep-re-anchor UTxO self-heal hook normalises null → empty (no self-heal).
    assertTrue(c.deepReanchorGuard().isEmpty());
    // Fix 1: a null wall-clock source normalises to "unknown" (Long.MIN_VALUE ⇒ escape never arms),
    // and a null mode normalises to OFF (byte-identical to today).
    assertEquals(Long.MIN_VALUE, c.wallClockSlot().getAsLong());
    assertEquals(
        com.zw3rk.bean.consensus.MultiPeerSelection.StaleForkReanchorMode.OFF,
        c.staleForkReanchorMode());
    // P0: the tentative-header pipelining normalises null → empty (inert pre-P0 serve path).
    assertTrue(c.tentativePipelining().isEmpty());
  }

  @Test
  void builderMirrorsTheRetiredSettersOneToOne() {
    LiveEpochNonce eta = new LiveEpochNonce();
    TipEvents bus = new TipEvents();
    MultiPeerFollower.RttView rtt = peer -> java.util.OptionalDouble.of(42.0);
    MultiPeerConfig c =
        MultiPeerConfig.builder()
            .liveEpochNonce(eta) // ← setLiveEpochNonce
            .tipEvents(bus) // ← setTipEvents
            .pipelineDepth(8) // ← setPipelineDepth
            .securityParamK(2) // ← setSecurityParam
            .peerGovernor(PeerGovernorMode.SHADOW, rtt, Set.of("root1")) // ← setPeerGovernor
            .seedPeers(Set.of("seedA")) // ← setSeedPeers
            .warmPool(true, 12) // ← setWarmPool
            .bigLedgerView(() -> Set.of("backbone")) // ← setBigLedgerView
            .peerRank(PeerRankMode.TIP_DELIVERY) // ← setPeerRank
            .build();
    assertSame(eta, c.liveEpochNonce().orElseThrow());
    assertSame(bus, c.tipEvents().orElseThrow());
    assertEquals(8, c.pipelineDepth());
    assertEquals(2, c.securityParamK());
    assertEquals(PeerGovernorMode.SHADOW, c.peerGovernorMode());
    assertSame(rtt, c.rttView());
    assertEquals(Set.of("root1"), c.shadowLocalRoots());
    assertEquals(Set.of("seedA"), c.seedPeers());
    assertTrue(c.warmPool());
    assertEquals(12, c.hotTarget());
    assertEquals(Set.of("backbone"), c.bigLedgerView().get());
    assertEquals(PeerRankMode.TIP_DELIVERY, c.peerRank());
  }

  @Test
  void peerSetsAreDefensivelyCopiedToImmutableSnapshots() {
    Set<String> seeds = new HashSet<>(Set.of("s1", "s2"));
    MultiPeerConfig c = MultiPeerConfig.builder().seedPeers(seeds).build();
    seeds.add("s3"); // mutate the caller's set after the fact
    assertEquals(Set.of("s1", "s2"), c.seedPeers(), "the config snapshot is not affected");
    assertThrows(
        UnsupportedOperationException.class,
        () -> c.seedPeers().add("x"),
        "the accessor returns an immutable copy");
  }

  @Test
  void constructionWiresSeedPeersAsRegistryTrustAnchors(@TempDir java.nio.file.Path dir) {
    // The equivalence proof: passing seedPeers in the config must register them in the follower's
    // CandidateRegistry as never-bannable trust anchors — exactly the side effect setSeedPeers had.
    MultiPeerFollower f =
        followerWith(
            emptyChain(dir), MultiPeerConfig.builder().seedPeers(Set.of("seedA", "seedB")).build());
    assertTrue(f.registry().isTrusted("seedA"), "config-supplied seed is a registry trust anchor");
    assertTrue(f.registry().isTrusted("seedB"), "config-supplied seed is a registry trust anchor");
    assertFalse(f.registry().isTrusted("other"), "a non-seed peer is not a trust anchor");
  }

  @Test
  void defaultConstructionRegistersNoTrustAnchors(@TempDir java.nio.file.Path dir) {
    // With no seedPeers configured (the old "no setSeedPeers call"), the registry trusts nobody.
    MultiPeerFollower f = followerWith(emptyChain(dir), MultiPeerConfig.defaults());
    assertFalse(f.registry().isTrusted("anyPeer"), "no seeds ⇒ no trust anchors");
  }

  @Test
  void convenienceConstructorEqualsDefaultsConfig(@TempDir java.nio.file.Path dir) {
    // The 8-arg convenience constructor must behave identically to passing
    // MultiPeerConfig.defaults().
    MultiPeerFollower viaDefaults =
        followerWith(emptyChain(dir.resolve("a")), MultiPeerConfig.defaults());
    ChainDb db2 = emptyChain(dir.resolve("b"));
    MultiPeerFollower viaConvenience =
        new MultiPeerFollower(
            db2,
            new ReorgCoordinator(db2, new NoopSink()),
            new MultiPeerSelection(ChainOrder.conway()),
            () -> null,
            8,
            address -> null,
            Point.ORIGIN,
            0L);
    // Both leave the registry with no trust anchors (the only construction-observable wiring here).
    assertFalse(viaDefaults.registry().isTrusted("x"));
    assertFalse(viaConvenience.registry().isTrusted("x"));
  }
}
