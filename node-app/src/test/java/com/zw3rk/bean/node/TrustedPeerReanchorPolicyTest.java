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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.TrustedPeerReanchorPolicy.Action;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * #183 (LF-2): the pure trusted-peer deep-fork classifier. A configured trust anchor ({@code
 * --peers} / {@code --target} / bootstrap) that offers a {@code >k} fork is RE-ANCHORED to (it is
 * authoritative — bean is on the wrong fork), never banned; an untrusted discovered/ledger peer is
 * still banned (the long-range-attack defense).
 */
final class TrustedPeerReanchorPolicyTest {

  private static final String SEED = "leios-node.play.dev.cardano.org:3001";
  private static final Set<String> TRUSTED = Set.of(SEED, "relay.example:3001");

  // (a) a TRUSTED bootstrap peer serving a >k fork is RE-ANCHORED to — not banned.
  @Test
  void trustedPeerOnDeepForkReanchorsNeverBans() {
    Action action = TrustedPeerReanchorPolicy.onDeepFork(SEED, TRUSTED);
    assertEquals(
        Action.REANCHOR, action, "the operator-trusted seed is re-anchored to, not banned");
    assertTrue(action != Action.BAN, "a trusted seed must NEVER be banned on a >k fork (#183)");
  }

  // (b) an UNTRUSTED (ledger/discovered) peer serving a >k fork IS still banned (attack defense).
  @Test
  void untrustedPeerOnDeepForkIsStillBanned() {
    Action action = TrustedPeerReanchorPolicy.onDeepFork("203.0.113.9:3001", TRUSTED);
    assertEquals(
        Action.BAN, action, "an untrusted discovered peer's >k fork is still banned (LRA defense)");
  }

  // (c) the trusted membership test recognises exactly the configured anchors.
  @Test
  void isTrustedRecognisesConfiguredAnchorsOnly() {
    assertTrue(
        TrustedPeerReanchorPolicy.isTrusted(SEED, TRUSTED), "the configured seed is trusted");
    assertTrue(
        TrustedPeerReanchorPolicy.isTrusted("relay.example:3001", TRUSTED),
        "a second configured root is trusted");
    assertFalse(
        TrustedPeerReanchorPolicy.isTrusted("203.0.113.9:3001", TRUSTED),
        "a discovered ledger peer is NOT trusted");
  }

  // Defaults: no trusted set configured ⇒ every peer is untrusted ⇒ ban (byte-identical to before).
  @Test
  void emptyTrustedSetLeavesEveryPeerBannable() {
    assertEquals(Action.BAN, TrustedPeerReanchorPolicy.onDeepFork(SEED, Set.of()));
    assertFalse(TrustedPeerReanchorPolicy.isTrusted(SEED, Set.of()));
  }

  // Null-safety at the boundary (a peer key or set may be absent during wiring).
  @Test
  void nullPeerOrSetIsNeverTrusted() {
    assertFalse(TrustedPeerReanchorPolicy.isTrusted(null, TRUSTED));
    assertFalse(TrustedPeerReanchorPolicy.isTrusted(SEED, null));
    assertEquals(Action.BAN, TrustedPeerReanchorPolicy.onDeepFork(null, TRUSTED));
  }
}
