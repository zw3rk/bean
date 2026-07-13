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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Regression for FORGE-6 (2026-07-13 deep review §FORGE-6) — the single-{@code --target} producer
 * path runs with every network-sync gate inert.
 *
 * <p><b>The dormant hazard.</b> On the single-peer path {@code FullNodeMain} passes {@code () ->
 * Long.MIN_VALUE} for {@code networkTipSlot}/{@code observedAtMillis}, so {@code ProducerWiring}
 * computes {@code netFresh=true} and {@code following=false}: the #177 peer-ahead-by-height floor,
 * {@code tipTooStaleToForge}, the caught-up gate and the fork-choice gate all <b>fail open</b>.
 * That is deliberate for a sole-producer devnet (its own tip IS the chain) — but the same wiring
 * covers a real-network producer following one relay, where forging on a stale tip is the orphan
 * class #68/#137. Only {@code SinglePeerForkReorg} guards it.
 *
 * <p><b>The fix (log loudly).</b> Rather than silently running gate-open, the producer emits a loud
 * startup warning whenever no network-tip signal source is wired. This pins the pure decision
 * behind that warning: {@link ProducerWiring#gateOpenStartupWarning} returns a warning when the tip
 * signals are NOT wired (the gate-open path) and nothing when they ARE — so the single-target
 * producer either gets real tip signals or announces that it is running gate-open.
 */
final class Regression_forge6_single_target_producer_gate_open_warning {

  @Test
  void warnsWhenNoNetworkTipSignalIsWired() {
    // The single --target / sole-producer path: liveEpochNonce == null, so the tip-signal suppliers
    // are () -> Long.MIN_VALUE and all sync gates fail open.
    Optional<String> warning =
        ProducerWiring.gateOpenStartupWarning(/* networkTipSignalsWired= */ false);
    assertTrue(
        warning.isPresent(), "no tip-signal source ⇒ a gate-open startup warning is emitted");
    String w = warning.get();
    assertTrue(
        w.toLowerCase().contains("gate") && w.toLowerCase().contains("open"),
        "the warning names the hazard (sync gates open): " + w);
  }

  @Test
  void silentWhenNetworkTipSignalsAreWired() {
    // The multi-peer path (liveEpochNonce != null): real tip signals flow, so no warning.
    assertFalse(
        ProducerWiring.gateOpenStartupWarning(/* networkTipSignalsWired= */ true).isPresent(),
        "real tip signals wired ⇒ the gates are live ⇒ no warning");
  }
}
