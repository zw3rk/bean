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

import java.util.Locale;

/**
 * #130: decide whether a peer's handshake refusal is <b>permanent</b> — a wrong-network /
 * incompatible-version-data mismatch that will never succeed on retry — so the peer should be
 * <b>banned</b> (never re-dialed), not reconnected.
 *
 * <p>Motivation (traced live, lode/research/consensus/forge-on-fork-stall.md): {@code
 * --ledger-peers} faithfully dials every relay registered on-chain, including a Preview-registered
 * pool whose DNS relay actually serves <em>preprod</em> ({@code 195.90.214.121:3001}). Every dial is
 * refused on {@code networkMagic}; with no ban, ledger-peer churn re-selects the dead peer
 * indefinitely (16× in a 59-min run), and the resulting adoption-error/reconnect churn is the
 * dominant trigger of the residual forge-loop freeze (#129). Banning it on the first
 * network-magic refusal removes that driver.
 *
 * <p>The signal is the remote's refuse reason. A stock cardano-node refuses a wrong {@code
 * networkMagic} (or any other {@code NodeToNodeVersionData} field) with the phrase "version data
 * mismatch"; we also match an explicit {@code networkMagic} mention defensively. A transient refusal
 * (server busy / too many peers / decode hiccup) or a plain protocol-version mismatch (which an
 * upgrade could fix) is <em>not</em> permanent, so it stays reconnectable.
 */
public final class PeerBanPolicy {

  private PeerBanPolicy() {}

  /**
   * {@code true} when {@code reason} indicates a permanent wrong-network / version-data mismatch
   * (ban the peer); {@code false} for transient refusals, plain version negotiation, or no reason.
   * Matching is case-insensitive.
   */
  public static boolean banOnHandshakeRefusal(String reason) {
    if (reason == null || reason.isEmpty()) {
      return false;
    }
    String r = reason.toLowerCase(Locale.ROOT);
    return r.contains("version data mismatch")
        || r.contains("networkmagic")
        || r.contains("network magic");
  }
}
