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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/** {@link NodeConfig} CLI parsing — the producer spin-to-boundary flags (#71). */
final class NodeConfigTest {

  @Test
  void spinToBoundaryDefaultsOffWithA15msPreBoundary() {
    NodeConfig c = NodeConfig.parse(new String[] {"--network", "preview"});
    assertFalse(c.forgeSpinToBoundary(), "spin-to-boundary is off unless asked");
    assertEquals(
        15, c.forgeSpinPreBoundaryMillis(), "default pre-boundary clears the ~12ms sleep jitter");
  }

  @Test
  void parsesTheSpinFlags() {
    NodeConfig c =
        NodeConfig.parse(
            new String[] {"--forge-spin-to-boundary", "--forge-spin-pre-boundary-ms", "20"});
    assertTrue(c.forgeSpinToBoundary(), "--forge-spin-to-boundary enables it");
    assertEquals(
        20, c.forgeSpinPreBoundaryMillis(), "--forge-spin-pre-boundary-ms sets the window");
  }

  @Test
  void spinPreBoundaryIsIndependentOfTheEnableFlag() {
    // Tuning the window without enabling is harmless (it only takes effect when spin is on).
    NodeConfig c = NodeConfig.parse(new String[] {"--forge-spin-pre-boundary-ms", "8"});
    assertFalse(c.forgeSpinToBoundary());
    assertEquals(8, c.forgeSpinPreBoundaryMillis());
  }

  @Test
  void followPipelineDepthDefaultsToSixteen() {
    // Owner directive 2026-10-07: "the fast path is always the default, the slow path only a
    // backup" (lode/plan/2026-10-07-fast-sync-node-default.md, W1). Reverses the earlier rule
    // "a deploy is an explicit operator opt-in, so the default must never pipeline on its own"
    // (adoption-latency.md): every live unit already passes --follow-pipeline-depth 16. Depth 1
    // (the legacy synchronous follow) stays reachable by the flag as the backup.
    NodeConfig c = NodeConfig.parse(new String[] {"--network", "preview"});
    assertEquals(16, c.followPipelineDepth(), "omitted => pipelined follow (depth 16)");
    NodeConfig backup = NodeConfig.parse(new String[] {"--follow-pipeline-depth", "1"});
    assertEquals(1, backup.followPipelineDepth(), "flag 1 => synchronous backup");
  }

  @Test
  void parsesTheFollowPipelineDepthFlag() {
    NodeConfig c = NodeConfig.parse(new String[] {"--follow-pipeline-depth", "16"});
    assertEquals(16, c.followPipelineDepth(), "--follow-pipeline-depth sets the window depth");
  }

  @Test
  void ledgerPeerMinDistinctDefaultsToZero() {
    // #110: off by default so preview/preprod keep the byte-identical stake-weighted ledger-peer
    // path — the upstream-diversity floor is an explicit leios opt-in, never on by default.
    NodeConfig c = NodeConfig.parse(new String[] {"--network", "preview"});
    assertEquals(
        0, c.ledgerPeerMinDistinct(), "omitted ⇒ floor off (stake-weighted path unchanged)");
  }

  @Test
  void parsesTheLedgerPeerMinDistinctFlag() {
    NodeConfig c = NodeConfig.parse(new String[] {"--ledger-peer-min-distinct", "5"});
    assertEquals(
        5, c.ledgerPeerMinDistinct(), "--ledger-peer-min-distinct sets the diversity floor");
  }

  @Test
  void relayHealthGateDefaultsOffWithAStartupTimeout() {
    NodeConfig c = NodeConfig.parse(new String[] {"--network", "preview"});
    assertTrue(c.relayHealth().isEmpty(), "no explicit relay-health endpoint ⇒ no startup gate");
    assertEquals(90, c.relayHealthTimeoutSeconds(), "default proof window is bounded");
  }

  @Test
  void parsesRelayHealthGateFlags() {
    NodeConfig c =
        NodeConfig.parse(
            new String[] {
              "--relay-health",
              "192.0.2.10:3003,relay2.example:3003",
              "--relay-health-timeout-seconds",
              "45"
            });
    assertEquals(List.of("192.0.2.10:3003", "relay2.example:3003"), c.relayHealth());
    assertEquals(45, c.relayHealthTimeoutSeconds());
  }

  @Test
  void peerRankDefaultsToAdoption() {
    // adoption-latency.md Part B: ADOPTION is byte-identical to the pre-change selection — the
    // tip-delivery ranking is an explicit operator opt-in, so the default must never enable it.
    NodeConfig c = NodeConfig.parse(new String[] {"--network", "preview"});
    assertEquals(
        NodeConfig.PeerRankMode.ADOPTION,
        c.peerRank(),
        "omitted ⇒ legacy adoption-recency ranking");
  }

  @Test
  void parsesThePeerRankFlag() {
    assertEquals(
        NodeConfig.PeerRankMode.TIP_DELIVERY,
        NodeConfig.parse(new String[] {"--peer-rank", "tip-delivery"}).peerRank());
    assertEquals(
        NodeConfig.PeerRankMode.ADOPTION,
        NodeConfig.parse(new String[] {"--peer-rank", "adoption"}).peerRank());
  }

  @Test
  void peerRankParseIsCaseAndBlankTolerant() {
    assertEquals(NodeConfig.PeerRankMode.ADOPTION, NodeConfig.PeerRankMode.parse(null));
    assertEquals(NodeConfig.PeerRankMode.ADOPTION, NodeConfig.PeerRankMode.parse(""));
    assertEquals(NodeConfig.PeerRankMode.ADOPTION, NodeConfig.PeerRankMode.parse("  "));
    assertEquals(
        NodeConfig.PeerRankMode.TIP_DELIVERY, NodeConfig.PeerRankMode.parse("TIP-DELIVERY"));
    assertEquals(
        NodeConfig.PeerRankMode.TIP_DELIVERY, NodeConfig.PeerRankMode.parse("tip_delivery"));
  }

  @Test
  void peerRankRejectsAnUnknownMode() {
    org.junit.jupiter.api.Assertions.assertThrows(
        IllegalArgumentException.class, () -> NodeConfig.PeerRankMode.parse("fastest"));
    org.junit.jupiter.api.Assertions.assertThrows(
        IllegalArgumentException.class,
        () -> NodeConfig.parse(new String[] {"--peer-rank", "fastest"}));
  }

  @Test
  void peerSharingDiscoveryDefaultsOff() {
    // #100: live PeerSharing client discovery is opt-in — the default follow path is unchanged.
    NodeConfig c = NodeConfig.parse(new String[] {"--network", "preview"});
    assertFalse(c.peerSharingDiscovery(), "PeerSharing discovery is off unless asked");
  }

  @Test
  void parsesThePeerSharingDiscoveryFlag() {
    NodeConfig c = NodeConfig.parse(new String[] {"--peer-sharing-discovery"});
    assertTrue(c.peerSharingDiscovery(), "--peer-sharing-discovery enables live discovery");
  }

  @Test
  void historyRetentionAndChunkDefaultToNull() {
    NodeConfig c = NodeConfig.parse(new String[] {});
    assertEquals(null, c.historyRetention(), "omitted ⇒ archival (null)");
    assertEquals(null, c.immutableChunk(), "omitted ⇒ default chunk (null)");
  }

  @Test
  void parsesHistoryRetentionAndChunkFlags() {
    NodeConfig c =
        NodeConfig.parse(new String[] {"--history-retention", "14d", "--immutable-chunk", "256MB"});
    assertEquals("14d", c.historyRetention());
    assertEquals("256MB", c.immutableChunk());
  }

  @Test
  void enforceIsNowDefaultOn() {
    // HE-A5 + HE-B6 flip: header + phase-1 enforce is the default (was OFF). Assumes the
    // kill-switch
    // env var is unset, as in CI — skip rather than mis-assert if an operator has it set locally.
    Assumptions.assumeTrue(
        System.getenv("BEAN_ENFORCE_VALIDATION") == null,
        "BEAN_ENFORCE_VALIDATION is set in this environment; skipping the default-on assertion");
    NodeConfig c = NodeConfig.parse(new String[] {"--network", "preview"});
    assertTrue(c.enforceValidation(), "header + phase-1 enforce is default-on after the flip");
  }

  @Test
  void monitorFlagIsTheKillSwitch() {
    // --monitor (and its alias) reverts a default-on node to monitor mode — the always-available
    // kill-switch the runbook (HE-A5/HE-E3) requires.
    assertFalse(
        NodeConfig.parse(new String[] {"--monitor"}).enforceValidation(),
        "--monitor reverts to monitor mode");
    assertFalse(
        NodeConfig.parse(new String[] {"--no-enforce-validation"}).enforceValidation(),
        "--no-enforce-validation is the alias kill-switch");
  }

  @Test
  void explicitEnforceFlagStillForcesOn() {
    assertTrue(
        NodeConfig.parse(new String[] {"--enforce-validation"}).enforceValidation(),
        "--enforce-validation still forces enforce on (redundant but explicit)");
  }

  @Test
  void isEnvFalseRecognisesTheKillSwitchValues() {
    assertTrue(NodeConfig.isEnvFalse("0"));
    assertTrue(NodeConfig.isEnvFalse("false"));
    assertTrue(NodeConfig.isEnvFalse("FALSE"));
    assertTrue(NodeConfig.isEnvFalse("no"));
    assertFalse(NodeConfig.isEnvFalse("1"));
    assertFalse(NodeConfig.isEnvFalse("true"));
    assertFalse(NodeConfig.isEnvFalse(null));
  }

  // --- #137 event-driven forge veto flags ---

  @Test
  void forgeVetoDefaultsOffWithK45AndW2000() {
    NodeConfig c = NodeConfig.parse(new String[] {"--network", "preview"});
    assertEquals(
        NodeConfig.ForgeVetoMode.OFF,
        c.forgeVetoMode(),
        "veto OFF by default ⇒ the legacy caughtUp/onBest gate, no behaviour change");
    assertEquals(
        45, c.forgeMaxSlotsBehind(), "default K separates live orphans (62-87) from lands");
    assertEquals(2_000, c.forgeLateSpinMillis(), "default W < the Δ=5s VRF-tiebreak window");
  }

  @Test
  void parsesTheForgeVetoFlags() {
    NodeConfig c =
        NodeConfig.parse(
            new String[] {
              "--forge-veto", "enforce",
              "--forge-max-slots-behind", "30",
              "--forge-late-spin-ms", "1500"
            });
    assertEquals(NodeConfig.ForgeVetoMode.ENFORCE, c.forgeVetoMode());
    assertEquals(30, c.forgeMaxSlotsBehind());
    assertEquals(1_500, c.forgeLateSpinMillis());
  }

  @Test
  void forgeVetoModeParsesAllThreeCaseInsensitively() {
    assertEquals(
        NodeConfig.ForgeVetoMode.MONITOR,
        NodeConfig.parse(new String[] {"--forge-veto", "Monitor"}).forgeVetoMode());
    assertEquals(
        NodeConfig.ForgeVetoMode.OFF,
        NodeConfig.parse(new String[] {"--forge-veto", "OFF"}).forgeVetoMode());
  }

  @Test
  void forgeVetoRejectsAnUnknownMode() {
    assertThrows(
        IllegalArgumentException.class,
        () -> NodeConfig.parse(new String[] {"--forge-veto", "loud"}),
        "an unknown mode fails fast rather than silently defaulting");
  }

  // --- peer-selection-governor rollout flag (SHADOW stage) ---

  @Test
  void peerGovernorDefaultsOff() {
    NodeConfig c = NodeConfig.parse(new String[] {"--network", "preview"});
    assertEquals(
        NodeConfig.PeerGovernorMode.OFF,
        c.peerGovernorMode(),
        "the governor is OFF by default ⇒ zero change to live peer selection");
  }

  @Test
  void peerGovernorParseMapsOffAndShadow() {
    assertEquals(NodeConfig.PeerGovernorMode.OFF, NodeConfig.PeerGovernorMode.parse("off"));
    assertEquals(NodeConfig.PeerGovernorMode.SHADOW, NodeConfig.PeerGovernorMode.parse("shadow"));
    // case-insensitive, like ForgeVetoMode
    assertEquals(NodeConfig.PeerGovernorMode.SHADOW, NodeConfig.PeerGovernorMode.parse("SHADOW"));
    assertEquals(NodeConfig.PeerGovernorMode.OFF, NodeConfig.PeerGovernorMode.parse("OFF"));
  }

  @Test
  void peerGovernorParseTreatsNullAndBlankAsOff() {
    assertEquals(NodeConfig.PeerGovernorMode.OFF, NodeConfig.PeerGovernorMode.parse(null));
    assertEquals(NodeConfig.PeerGovernorMode.OFF, NodeConfig.PeerGovernorMode.parse(""));
    assertEquals(NodeConfig.PeerGovernorMode.OFF, NodeConfig.PeerGovernorMode.parse("   "));
  }

  @Test
  void peerGovernorParseMapsFlagAndEnforce() {
    // #59: flag/enforce are now implemented (the governor actually drives churn) — they parse to
    // their modes instead of the old reserved-guard throw.
    assertEquals(NodeConfig.PeerGovernorMode.FLAG, NodeConfig.PeerGovernorMode.parse("flag"));
    assertEquals(NodeConfig.PeerGovernorMode.ENFORCE, NodeConfig.PeerGovernorMode.parse("enforce"));
    assertEquals(NodeConfig.PeerGovernorMode.FLAG, NodeConfig.PeerGovernorMode.parse("FLAG"));
    // and the same through the full CLI parse
    assertEquals(
        NodeConfig.PeerGovernorMode.FLAG,
        NodeConfig.parse(new String[] {"--peer-governor", "flag"}).peerGovernorMode());
    assertEquals(
        NodeConfig.PeerGovernorMode.ENFORCE,
        NodeConfig.parse(new String[] {"--peer-governor", "enforce"}).peerGovernorMode());
  }

  @Test
  void peerGovernorRejectsAnUnknownMode() {
    assertThrows(
        IllegalArgumentException.class,
        () -> NodeConfig.PeerGovernorMode.parse("loud"),
        "an unknown mode fails fast rather than silently defaulting");
    assertThrows(
        IllegalArgumentException.class,
        () -> NodeConfig.parse(new String[] {"--peer-governor", "loud"}));
  }

  @Test
  void parsesThePeerGovernorShadowFlag() {
    NodeConfig c = NodeConfig.parse(new String[] {"--peer-governor", "shadow"});
    assertEquals(NodeConfig.PeerGovernorMode.SHADOW, c.peerGovernorMode());
  }

  // --- #64 warm/hot follow-loop split + #63 forwarded-inbound flags (both default OFF) ---

  @Test
  void warmPoolDefaultsOff() {
    // The warm/hot split is opt-in: OFF ⇒ every connected peer consumes (Stage-1 hot=wanted),
    // byte-identical to today's flat connect-all follow.
    NodeConfig c = NodeConfig.parse(new String[] {"--network", "preview"});
    assertFalse(c.warmPool(), "the warm pool is off unless asked");
  }

  @Test
  void parsesTheWarmPoolFlag() {
    NodeConfig c = NodeConfig.parse(new String[] {"--warm-pool"});
    assertTrue(c.warmPool(), "--warm-pool enables the oversample + deterministic hot ceiling");
  }

  @Test
  void inboundForwardedDefaultsOff() {
    NodeConfig c = NodeConfig.parse(new String[] {"--network", "preview"});
    assertFalse(c.inboundForwarded(), "the per-IP cap waiver is off unless asked");
  }

  @Test
  void parsesTheInboundForwardedFlag() {
    NodeConfig c = NodeConfig.parse(new String[] {"--inbound-forwarded"});
    assertTrue(
        c.inboundForwarded(),
        "--inbound-forwarded waives the per-IP cap (producer behind a forwarder)");
  }

  @Test
  void expectProxyHeaderDefaultsOff() {
    NodeConfig c = NodeConfig.parse(new String[] {"--network", "preview"});
    assertFalse(c.expectProxyHeader(), "PROXY parsing is off unless asked");
  }

  @Test
  void parsesTheExpectProxyHeaderFlag() {
    NodeConfig c = NodeConfig.parse(new String[] {"--expect-proxy-header"});
    assertTrue(c.expectProxyHeader(), "--expect-proxy-header turns on PROXY v1/v2 at accept");
  }

  // --- topology (i) (#58): the producer dials its relays ---

  @Test
  void parsesTheTopologyIRelayFlags() {
    NodeConfig c =
        NodeConfig.parse(
            new String[] {
              "--relay", "relay1.example:3001,relay2.example:3001",
              "--relay-auth-skey", "/keys/relay-auth.skey",
              "--relay-auth-cert", "/keys/relay-auth.cert"
            });
    assertEquals(java.util.List.of("relay1.example:3001", "relay2.example:3001"), c.relays());
    assertEquals(java.nio.file.Path.of("/keys/relay-auth.skey"), c.relayAuthSkey());
    assertEquals(java.nio.file.Path.of("/keys/relay-auth.cert"), c.relayAuthCert());
  }

  @Test
  void relaysDefaultToEmptyWithNoAuthFiles() {
    NodeConfig c = NodeConfig.parse(new String[] {"--network", "preview"});
    assertTrue(c.relays().isEmpty());
    org.junit.jupiter.api.Assertions.assertNull(c.relayAuthSkey());
    org.junit.jupiter.api.Assertions.assertNull(c.relayAuthCert());
  }

  // --- DNS resolver tuning flags (TP-2/3/4): mapped to -Dbean.dns.* system properties ---

  @Test
  void dnsFlagsMapToSystemProperties() {
    // The flags set the -Dbean.dns.* properties LedgerPeerDiscovery / SystemDnsResolver / the
    // FullNodeMain resolver chain read statically. Save + restore the GLOBAL props so this test
    // does not leak into others.
    String threads = System.getProperty("bean.dns.resolver.threads");
    String timeout = System.getProperty("bean.dns.lookup.timeout.ms");
    String nonblock = System.getProperty("bean.dns.nonblocking");
    try {
      System.clearProperty("bean.dns.resolver.threads");
      System.clearProperty("bean.dns.lookup.timeout.ms");
      System.clearProperty("bean.dns.nonblocking");
      NodeConfig.parse(
          new String[] {
            "--dns-resolver-threads", "4", "--dns-timeout-ms", "250", "--dns-nonblocking"
          });
      assertEquals("4", System.getProperty("bean.dns.resolver.threads"));
      assertEquals("250", System.getProperty("bean.dns.lookup.timeout.ms"));
      assertEquals("true", System.getProperty("bean.dns.nonblocking"));
    } finally {
      restoreProp("bean.dns.resolver.threads", threads);
      restoreProp("bean.dns.lookup.timeout.ms", timeout);
      restoreProp("bean.dns.nonblocking", nonblock);
    }
  }

  @Test
  void dnsNonBlockingIsOptIn() {
    // Absent --dns-nonblocking, the property stays untouched ⇒ the resolver keeps the system path.
    String nonblock = System.getProperty("bean.dns.nonblocking");
    try {
      System.clearProperty("bean.dns.nonblocking");
      NodeConfig.parse(new String[] {"--network", "preview"});
      org.junit.jupiter.api.Assertions.assertNull(
          System.getProperty("bean.dns.nonblocking"),
          "--dns-nonblocking is opt-in; absent ⇒ the property is untouched");
    } finally {
      restoreProp("bean.dns.nonblocking", nonblock);
    }
  }

  // --- A4 (de-static plan): a conflicting second --dns-* value must fail loudly, not silently
  // no-op. parse()'s System.setProperty only takes effect because it happens to run before
  // LedgerPeerDiscovery/SystemDnsResolver classload and freeze the same keys — an undocumented
  // load-order dependency a second parse() (a test harness, or a future multi-network composition
  // root) used to hit silently. ---

  @AfterEach
  void clearDnsPropertiesSoTestsCannotLeakIntoEachOther() {
    System.clearProperty("bean.dns.resolver.threads");
    System.clearProperty("bean.dns.lookup.timeout.ms");
    System.clearProperty("bean.dns.nonblocking");
  }

  @Test
  void secondParseWithADifferentDnsResolverThreadsValueThrowsNamingBoth() {
    NodeConfig.parse(new String[] {"--dns-resolver-threads", "4"});
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () -> NodeConfig.parse(new String[] {"--dns-resolver-threads", "8"}));
    assertTrue(ex.getMessage().contains("4"), ex.getMessage());
    assertTrue(ex.getMessage().contains("8"), ex.getMessage());
  }

  @Test
  void secondParseWithTheSameDnsResolverThreadsValueDoesNotThrow() {
    // Re-parsing with the IDENTICAL value (e.g. a config-reload path re-running parse() with an
    // unchanged argv) must stay silent — only a genuinely DIFFERENT value is a misconfiguration.
    NodeConfig.parse(new String[] {"--dns-resolver-threads", "4"});
    assertDoesNotThrow(() -> NodeConfig.parse(new String[] {"--dns-resolver-threads", "4"}));
  }

  @Test
  void secondParseWithADifferentDnsTimeoutValueThrowsNamingBoth() {
    NodeConfig.parse(new String[] {"--dns-timeout-ms", "250"});
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () -> NodeConfig.parse(new String[] {"--dns-timeout-ms", "500"}));
    assertTrue(ex.getMessage().contains("250"), ex.getMessage());
    assertTrue(ex.getMessage().contains("500"), ex.getMessage());
  }

  private static void restoreProp(String key, String saved) {
    if (saved == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, saved);
    }
  }

  // --- T1.3 (#49) --db-dir: per-node state directory for co-located instances ---

  @Test
  void dbDirDefaultsToNull() {
    // Absent ⇒ null, the signal for FullNodeMain to fall back to its `db/<network>` default — so
    // existing deployments (no --db-dir) keep writing to the same place, byte-identically.
    NodeConfig c = NodeConfig.parse(new String[] {"--network", "preview"});
    assertNull(c.dbDir(), "omitted ⇒ null ⇒ FullNodeMain uses db/<network>");
  }

  @Test
  void parsesTheDbDirFlag() {
    NodeConfig c = NodeConfig.parse(new String[] {"--db-dir", "/tmp/foo"});
    assertEquals(Path.of("/tmp/foo"), c.dbDir(), "--db-dir sets the per-node state directory");
  }

  @Test
  void dbDirWithNoValueErrorsCleanly() {
    // A value-taking flag at the end of args has no following token; parsing fails fast with an
    // index error rather than silently ignoring the flag (consistent with every other value flag).
    assertThrows(
        IndexOutOfBoundsException.class,
        () -> NodeConfig.parse(new String[] {"--db-dir"}),
        "--db-dir without a path argument fails fast");
  }

  // --- #171 Lever 2: --abandon-equal-height-fork + abandonOwnForkAtEqualHeight() resolution ---
  // (RCA a9cd5e67; the full selection-level pin is
  // Regression_leios_abandon_own_fork_at_equal_height)

  @Test
  void abandonEqualHeightForkDefaultsOff() {
    NodeConfig c = NodeConfig.parse(new String[] {"--network", "leios", "--producer"});
    assertFalse(c.abandonEqualHeightFork(), "the raw flag is off unless asked");
  }

  @Test
  void parsesTheAbandonEqualHeightForkFlag() {
    NodeConfig c = NodeConfig.parse(new String[] {"--abandon-equal-height-fork"});
    assertTrue(c.abandonEqualHeightFork(), "--abandon-equal-height-fork sets the raw flag");
  }

  @Test
  void relayedProducerAbandonsOnlyWithTheFlag() {
    // The exact leios wiring: a producer that owns a --relay. Without the flag the default gate
    // (producerMode && relays.isEmpty()) disables abandon (the ~99% orphan bug); the flag forces
    // it.
    String[] relayed = {"--producer", "--relay", "192.0.2.10:4003"};
    assertFalse(
        NodeConfig.parse(relayed).abandonOwnForkAtEqualHeight(),
        "a relayed producer without the flag keeps the strict tiebreak (preview/preprod)");
    String[] relayedWithFlag = {
      "--producer", "--relay", "192.0.2.10:4003", "--abandon-equal-height-fork"
    };
    assertTrue(
        NodeConfig.parse(relayedWithFlag).abandonOwnForkAtEqualHeight(),
        "the flag forces abandon ON for a relayed leios producer");
  }

  @Test
  void abandonResolutionPreservesTheNoRelayAndFollowerGates() {
    // A no-relay producer still abandons (the historical NAT'd-edge gate); a pure follower never
    // does — it does not forge — even with the flag set.
    assertTrue(
        NodeConfig.parse(new String[] {"--producer"}).abandonOwnForkAtEqualHeight(),
        "a producer with no relay abandons (historical gate, unchanged)");
    assertFalse(
        NodeConfig.parse(new String[] {"--abandon-equal-height-fork"})
            .abandonOwnForkAtEqualHeight(),
        "a follower never abandons even with the flag");
  }

  // --- --tip-sink-api-key / --tip-sink-node-id / --tip-sink-platform (native tip reporting) -----

  @Test
  void tipSinkFlagsDefaultToOffWithABeanPlatform() {
    // (−) no flag ⇒ no api key ⇒ FullNodeMain's gate never discovers a sink provider and never
    // publishes a tip event. Assumes the operator env is unset, as in CI.
    Assumptions.assumeTrue(
        System.getenv("BEAN_TIP_SINK_API_KEY") == null,
        "BEAN_TIP_SINK_API_KEY is set in this environment; skipping the default-off assertion");
    NodeConfig c = NodeConfig.parse(new String[] {"--network", "preview"});
    assertNull(c.tipSinkApiKey(), "omitted ⇒ reporting stays off");
    assertNull(c.tipSinkNodeId(), "omitted ⇒ nodeId is unset; a sink that ignores it sees nothing");
    assertEquals("bean", c.tipSinkPlatform(), "default platform label");
  }

  @Test
  void parsesTheTipSinkFlags() {
    NodeConfig c =
        NodeConfig.parse(
            new String[] {
              "--tip-sink-api-key", "00000000-0000-4000-8000-000000000000",
              "--tip-sink-node-id", "test-node-id",
              "--tip-sink-platform", "cardano-bean"
            });
    assertEquals("00000000-0000-4000-8000-000000000000", c.tipSinkApiKey());
    assertEquals("test-node-id", c.tipSinkNodeId());
    assertEquals("cardano-bean", c.tipSinkPlatform());
  }

  // --- A-HIGH-15: a blank comma-list flag must never silently re-route the node ----------------

  @Test
  void blankPeersFlagIsRejectedRatherThanYieldingOneUndialablePeer() {
    // (−) THE DEFECT: `List.of("".split(","))` is a ONE-element list holding "", so peers.isEmpty()
    // was false — the node took the multi-peer path with a single undialable peer, installed
    // LiveEpochNonce as its η source, never adopted, and therefore forged NOTHING FOREVER with no
    // error, on an invocation that would have forged fine on the single-peer path. The realistic
    // trigger is `--peers "$PEERS"` with an unset variable in a supervisor script.
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class, () -> NodeConfig.parse(new String[] {"--peers", ""}));
    assertTrue(e.getMessage().contains("--peers"), e.getMessage());
    // whitespace-only, and a list of nothing but separators, are the same mistake
    assertThrows(
        IllegalArgumentException.class, () -> NodeConfig.parse(new String[] {"--peers", "   "}));
    assertThrows(
        IllegalArgumentException.class, () -> NodeConfig.parse(new String[] {"--peers", " , ,"}));
  }

  @Test
  void blankRelayAndRelayHealthListsAreRejectedToo() {
    // The same shape on the other comma-list flags. `--relay-health ""` is the worst of them: it
    // used to arm a startup gate over a one-element blank endpoint list whose failure path calls
    // System.exit(1).
    assertThrows(
        IllegalArgumentException.class, () -> NodeConfig.parse(new String[] {"--relay", ""}));
    assertThrows(
        IllegalArgumentException.class,
        () -> NodeConfig.parse(new String[] {"--relay-health", ""}));
    assertThrows(
        IllegalArgumentException.class,
        () -> NodeConfig.parse(new String[] {"--pool-keys", "  ,  "}));
  }

  @Test
  void commaListsTrimAndDropStrayBlanksButKeepEveryRealEntry() {
    // (+) the positive case: a real list still parses, is trimmed, and survives a stray separator —
    // the --pool-keys behaviour, now shared by every comma-list flag.
    NodeConfig c =
        NodeConfig.parse(
            new String[] {
              "--peers", "a.example:3001, ,b.example:3001 ",
              "--relay", " r1.example:4003,r2.example:4003",
              "--relay-health", "r1.example:3003,",
              "--pool-keys", "keys/one, keys/two,"
            });
    assertEquals(List.of("a.example:3001", "b.example:3001"), c.peers());
    assertEquals(List.of("r1.example:4003", "r2.example:4003"), c.relays());
    assertEquals(List.of("r1.example:3003"), c.relayHealth());
    assertEquals(List.of(Path.of("keys/one"), Path.of("keys/two")), c.poolKeysDirs());
  }

  @Test
  void absentCommaListFlagsStayEmpty() {
    // (+) omitting the flag — not passing it blank — is how a surface stays off, and that path is
    // unchanged: an empty peer list selects the single-peer follow.
    NodeConfig c = NodeConfig.parse(new String[] {"--network", "preview"});
    assertTrue(c.peers().isEmpty(), "no --peers ⇒ the single-peer path");
    assertTrue(c.relays().isEmpty());
    assertTrue(c.relayHealth().isEmpty());
    assertTrue(c.poolKeysDirs().isEmpty());
  }

  // --- A-MED-20: malformed / out-of-range numbers fail loudly instead of degrading silently ----

  @Test
  void malformedNumericEnvValueFailsLoudlyInsteadOfReturningTheDefault() {
    // (−) THE DEFECT: parseIntEnv swallowed NumberFormatException and returned the default with no
    // log and no throw, while the identical CLI flag threw. A BEAN_METRICS_PORT of "9100/tcp" (or
    // an unexpanded "${PORT}") became 0, so LiveMetrics/MetricsServer/the summary loop were never
    // constructed and NO line said so — a Prometheus scraper silently saw a down target on a live
    // block producer.
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> NodeConfig.parseIntEnv("BEAN_METRICS_PORT", "9100/tcp", 0));
    assertTrue(e.getMessage().contains("BEAN_METRICS_PORT"), e.getMessage());
    assertThrows(
        IllegalArgumentException.class,
        () -> NodeConfig.parseIntEnv("BEAN_FOLLOW_PIPELINE_DEPTH", "${DEPTH}", 1));
  }

  @Test
  void wellFormedAndUnsetNumericEnvValuesAreUnchanged() {
    // (+) the only silent path left is the documented one: unset/blank ⇒ the default.
    assertEquals(9100, NodeConfig.parseIntEnv("BEAN_METRICS_PORT", "9100", 0));
    assertEquals(9100, NodeConfig.parseIntEnv("BEAN_METRICS_PORT", " 9100 ", 0));
    assertEquals(0, NodeConfig.parseIntEnv("BEAN_METRICS_PORT", null, 0));
    assertEquals(0, NodeConfig.parseIntEnv("BEAN_METRICS_PORT", "   ", 0));
  }

  @Test
  void explicitPortFlagsRejectZeroAndOutOfRangeValues() {
    // (−) `--listen 0` silently skipped the inbound RelayServer, so every forged block orphaned;
    // `--metrics-port 0` silently disabled the metrics surface. An operator who writes the flag
    // wants the port — omitting the flag is how the surface is turned off.
    assertThrows(
        IllegalArgumentException.class, () -> NodeConfig.parse(new String[] {"--listen", "0"}));
    assertThrows(
        IllegalArgumentException.class,
        () -> NodeConfig.parse(new String[] {"--metrics-port", "0"}));
    assertThrows(
        IllegalArgumentException.class, () -> NodeConfig.parse(new String[] {"--listen", "70000"}));
    assertThrows(
        IllegalArgumentException.class, () -> NodeConfig.parse(new String[] {"--listen", "-1"}));
    assertThrows(
        IllegalArgumentException.class,
        () -> NodeConfig.parse(new String[] {"--metrics-port", "9100/tcp"}));
  }

  @Test
  void realPortFlagsStillParse() {
    // (+) the deployed invocation (node-1: --listen 3000 --metrics-port 12798) is unchanged, and an
    // absent flag still means "off" (0).
    NodeConfig c = NodeConfig.parse(new String[] {"--listen", "3000", "--metrics-port", "12798"});
    assertEquals(3000, c.listenPort());
    assertEquals(12798, c.metricsPort());
    NodeConfig off = NodeConfig.parse(new String[] {"--network", "preview"});
    assertEquals(0, off.listenPort(), "omitted ⇒ outbound-only");
  }

  @Test
  void degenerateNumericKnobsAreRejected() {
    // A pipelined follow of depth 0 requests nothing; a negative count/interval is meaningless.
    assertThrows(
        IllegalArgumentException.class,
        () -> NodeConfig.parse(new String[] {"--follow-pipeline-depth", "0"}));
    assertThrows(
        IllegalArgumentException.class,
        () -> NodeConfig.parse(new String[] {"--ledger-peers", "-1"}));
    assertThrows(
        IllegalArgumentException.class,
        () -> NodeConfig.parse(new String[] {"--churn-interval-seconds", "-5"}));
    assertThrows(
        IllegalArgumentException.class,
        () -> NodeConfig.parse(new String[] {"--forge-max-slots-behind", "-1"}));
    assertThrows(
        IllegalArgumentException.class,
        () -> NodeConfig.parse(new String[] {"--relay-health-timeout-seconds", "0"}));
  }

  @Test
  void requireRangeAcceptsTheBoundsItDocuments() {
    // (+) the validator itself: inclusive bounds, and the message names the knob.
    assertEquals(1, NodeConfig.requireRange("--x", 1, 1, 10));
    assertEquals(10, NodeConfig.requireRange("--x", 10, 1, 10));
    assertEquals(0L, NodeConfig.requireRange("--y", 0L, 0L, 10L));
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class, () -> NodeConfig.requireRange("--x", 11, 1, 10));
    assertTrue(e.getMessage().contains("--x"), e.getMessage());
  }

  // --- A-MED-19: the metrics bind is loopback unless explicitly named -------------------------

  @Test
  void metricsBindDefaultsToNullMeaningLoopback() {
    Assumptions.assumeTrue(
        System.getenv("BEAN_METRICS_BIND") == null,
        "BEAN_METRICS_BIND is set in this environment; skipping the default assertion");
    assertNull(
        NodeConfig.parse(new String[] {"--network", "preview"}).metricsBind(),
        "omitted ⇒ null ⇒ MetricsServer binds loopback only");
  }

  @Test
  void parsesTheMetricsBindFlag() {
    assertEquals(
        "20.0.0.21",
        NodeConfig.parse(new String[] {"--metrics-bind", " 20.0.0.21 "}).metricsBind(),
        "--metrics-bind names the interface (the explicit off-box opt-in)");
    assertNull(
        NodeConfig.parse(new String[] {"--metrics-bind", "  "}).metricsBind(),
        "a blank value is 'unset', never 'all interfaces'");
  }
}
