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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.consensus.SelectView;
import com.zw3rk.bean.node.NodeConfig;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * #171 Lever 2 — the WIRING bug that left the equal-height self-abandon DISABLED for the live leios
 * producer. The RCA ({@code lode/research/consensus/forge-fragility-rca.md}, {@code a9cd5e67})
 * found bean orphaned ~99% of its leios forges because it kept forging on a private minority fork:
 * the {@code abandonOwnForkAtEqualHeight} policy that fixes exactly this (Part B, pinned by {@link
 * Regression_171b_multipeer_producer_equal_height_abandon} at the selection level) was gated on
 * {@code producerMode && cfg.relays().isEmpty()} at the {@code followMultiPeer} call site. The
 * leios node runs {@code --relay 192.0.2.10:4003}, so {@code relays()} is non-empty and the
 * gate resolved to FALSE — bean applied strict Praos, kept its equal-height forge, and stranded on
 * a 100%-orphan fork, even though the leios supervisor's comment already claimed #171 was active
 * for it. The relay-present assumption ("a relayed producer's block reaches the network and wins")
 * holds on preview/preprod but is VIOLATED on magic-164, which orphans bean regardless.
 *
 * <p>The fix adds {@code --abandon-equal-height-fork} (resolved by {@link
 * NodeConfig#abandonOwnForkAtEqualHeight}) which forces the abandon ON despite an owned relay, and
 * leaves preview/preprod on the strict tiebreak they legitimately win. This regression pins BOTH
 * halves: with the flag ON a relayed leios producer resolves to abandon (and the resulting {@link
 * MultiPeerSelection} rejoins the network's equal-height branch); with the flag OFF a relayed
 * preview/preprod producer resolves to strict (and keeps its own equal-height tip). It fails
 * against the pre-fix resolution ({@code producerMode && relays.isEmpty()}), which ignores the
 * flag.
 */
final class Regression_leios_abandon_own_fork_at_equal_height {

  // The live leios launch: a PRODUCER that owns a --relay AND follows --peers, WITH the Lever-2
  // flag. The pre-fix gate (relay present ⇒ false) is the exact bug; the flag must override it.
  private static NodeConfig leiosProducerWithRelayAndFlag() {
    return NodeConfig.parse(
        new String[] {
          "--network",
          "leios",
          "--producer",
          "--relay",
          "192.0.2.10:4003",
          "--peers",
          "leios-node.play.dev.cardano.org:3001",
          "--abandon-equal-height-fork"
        });
  }

  // The live preview/preprod launch: a PRODUCER that owns a --relay and follows --peers, but with
  // NO flag — it wins with the relay assumption and MUST keep the strict VRF tiebreak.
  private static NodeConfig relayedProducerNoFlag() {
    return NodeConfig.parse(
        new String[] {
          "--network",
          "preview",
          "--producer",
          "--relay",
          "192.0.2.10:4001",
          "--peers",
          "preview-node.play.dev.cardano.org:3001"
        });
  }

  @Test
  void theLeiosProducerWithTheFlagAbandonsItsEqualHeightForkEvenWithARelay() {
    // The wiring: the leios config resolves to abandon DESPITE owning a relay (the fix). Pre-fix
    // this was false (relay present), which is the orphan-strand bug.
    assertTrue(
        leiosProducerWithRelayAndFlag().abandonOwnForkAtEqualHeight(),
        "--abandon-equal-height-fork must force the self-abandon ON for a relayed leios producer");

    // ...and the resulting selection actually rejoins the network's equal-height branch. Our tip is
    // the block WE forged (wins the strict VRF tiebreak, low VRF); the network is at the same
    // height
    // on a competing fork (different issuer, higher VRF) — a private forge no peer will pull.
    MultiPeerSelection selection =
        new MultiPeerSelection(
            ChainOrder.conway(), leiosProducerWithRelayAndFlag().abandonOwnForkAtEqualHeight());
    SelectView ourForge = tip(4_410_509L, 115_555_946L, 0xBE, 0x11);
    // Insertion-ordered (peerA first): the abandon race ranks same-height peers with the
    // unrestricted order, which ties on identical issuer+VRF, and a tie keeps the first entry
    // iterated. Map.of randomises iteration per JVM, which made the winner flip between runs.
    Map<String, SelectView> networkFork = new LinkedHashMap<>();
    networkFork.put("peerA", tip(4_410_509L, 115_555_949L, 0x77, 0x90));
    networkFork.put("peerB", tip(4_410_509L, 115_555_950L, 0x77, 0x90));
    assertEquals(
        Optional.of("peerA"),
        selection.bestPeer(ourForge, networkFork),
        "the relayed leios producer abandons its equal-height fork and rejoins the network");
  }

  @Test
  void thePreviewPreprodProducerWithoutTheFlagKeepsItsEqualHeightForkUnchanged() {
    // The wiring: a relayed producer WITHOUT the flag resolves to strict (byte-identical to the
    // pre-fix preview/preprod behaviour) — flipping it would forfeit blocks it wins via the relay.
    assertFalse(
        relayedProducerNoFlag().abandonOwnForkAtEqualHeight(),
        "a relayed producer without the flag must keep the strict VRF tiebreak (preview/preprod)");

    // ...and the resulting selection keeps our own equal-height fork (strict Praos), exactly as
    // preview/preprod do today.
    MultiPeerSelection selection =
        new MultiPeerSelection(
            ChainOrder.conway(), relayedProducerNoFlag().abandonOwnForkAtEqualHeight());
    SelectView ourForge = tip(4_410_509L, 115_555_946L, 0xBE, 0x11);
    // Insertion-ordered (peerA first): the abandon race ranks same-height peers with the
    // unrestricted order, which ties on identical issuer+VRF, and a tie keeps the first entry
    // iterated. Map.of randomises iteration per JVM, which made the winner flip between runs.
    Map<String, SelectView> networkFork = new LinkedHashMap<>();
    networkFork.put("peerA", tip(4_410_509L, 115_555_949L, 0x77, 0x90));
    networkFork.put("peerB", tip(4_410_509L, 115_555_950L, 0x77, 0x90));
    assertTrue(
        selection.bestPeer(ourForge, networkFork).isEmpty(),
        "a relayed producer keeps its equal-height fork (wins the strict VRF tiebreak)");
  }

  @Test
  void theHistoricalNoRelayLeiosProducerStillAbandonsAndAFollowerNever() {
    // The pre-existing gate is preserved: a producer with NO --relay still abandons (the original
    // NAT'd-edge case), and a pure follower (no --producer) never abandons regardless of the flag.
    NodeConfig noRelayProducer =
        NodeConfig.parse(
            new String[] {
              "--network", "leios", "--producer", "--peers", "leios-node.play.dev.cardano.org:3001"
            });
    assertTrue(
        noRelayProducer.abandonOwnForkAtEqualHeight(),
        "a producer with no relay still abandons (the historical NAT'd-edge gate)");

    NodeConfig follower =
        NodeConfig.parse(
            new String[] {
              "--peers", "preview-node.play.dev.cardano.org:3001", "--abandon-equal-height-fork"
            });
    assertFalse(
        follower.abandonOwnForkAtEqualHeight(),
        "a pure follower never abandons — it does not forge — even with the flag");
  }

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static SelectView tip(long blockNo, long slot, int issuer, int vrf) {
    return new SelectView(blockNo, slot, fill(28, issuer), 0, fill(64, vrf));
  }
}
