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
package com.zw3rk.bean.network.mux;

/**
 * Node-to-Node mini-protocol identifiers, as carried in the 15-bit conversation-id field of the mux
 * SDU header. Verified against Ouroboros.Network.NodeToNode (see lode/research/ouroboros-network/).
 */
public enum MiniProtocolId {
  HANDSHAKE(0),
  // 1 = TxSubmission (Node-to-Client)
  CHAIN_SYNC(2),
  BLOCK_FETCH(3),
  TX_SUBMISSION2(4),
  // 5 = LocalChainSync (Node-to-Client)
  // 6 = LocalTxSubmission (Node-to-Client)
  // 7 = LocalStateQuery (Node-to-Client)
  KEEP_ALIVE(8),
  // 9 = LocalTxMonitor (Node-to-Client)
  PEER_SHARING(10),

  // Ouroboros Leios N2N mini-protocols. The rc-2026w49 pin fixed the shared numbers (network
  // #5473): LeiosNotify = 18, LeiosFetch = 19 (ouroboros-consensus b7e5a9447,
  // leiosFetchMiniProtocolNum / leiosNotifyMiniProtocolNum). LEIOS_ANNOUNCE (16) and
  // LEIOS_BLOCK_NOTIFY (17) stay bean-local for the pre-freeze W36..W42 notify split; they are not
  // upstream numbers and nothing outside the N2N path may depend on them.
  LEIOS_ANNOUNCE(16),
  LEIOS_BLOCK_NOTIFY(17),
  LEIOS_FETCH(18),
  LEIOS_VOTES(19),

  // bean-custom (NOT a standard N2N id): the light relay's upstream-auth challenge-response (#58),
  // run ONLY on the authenticated producer↔relay duplex link (both ends are bean). 0x5241 = "RA"
  // (Relay Auth), a high id well clear of the standard N2N range (and within the 15-bit SDU limit).
  RELAY_UPSTREAM_AUTH(0x5241),

  // bean-custom (NOT a standard N2N id): the trusted forge-time block PUSH (SW-2 / #172), run ONLY
  // on the same authenticated producer↔relay duplex link (both ends are bean, gated by the
  // RELAY_UPSTREAM_AUTH challenge). The producer is the initiator (pushes a forged block's
  // header+body the instant it is confirmed on-chain); the relay is the responder (ingests it into
  // its served window, extend-only). 0x5250 = "RP" (Relay Push), a high id clear of the standard
  // N2N range and the RA id, within the 15-bit SDU limit. See
  // lode/plan/relay-swarm-bidirectional-rework.md §3.3.
  RELAY_BLOCK_PUSH(0x5250);

  private final int number;

  MiniProtocolId(int number) {
    this.number = number;
  }

  /** The on-the-wire protocol number. */
  public int number() {
    return number;
  }
}
