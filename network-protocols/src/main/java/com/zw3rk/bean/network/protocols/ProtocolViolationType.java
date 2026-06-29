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
package com.zw3rk.bean.network.protocols;

/**
 * The kinds of peer protocol violation / adversarial behaviour we attribute and count. One value per
 * defended class across the network surface, so a {@link ProtocolViolationLog} can tally each
 * independently (which class a misbehaving peer is tripping) and an operator can de-peer on it.
 *
 * <p>Kept deliberately coarse: a free-text {@code detail} on the {@link ProtocolViolation} carries
 * the specifics, while the type is the stable bucket for metrics.
 */
public enum ProtocolViolationType {
  /**
   * A handshake was refused: no common version, a network-magic mismatch (wrong network), or a peer
   * that "accepted" a version/magic we never offered (a downgrade / MITM lever). See {@link
   * com.zw3rk.bean.network.protocols.handshake.HandshakeResult.Refused}.
   */
  HANDSHAKE_REFUSED,

  /**
   * A message could not be decoded — a {@link com.zw3rk.bean.cbor.CborException} (malformed /
   * non-canonical / truncated CBOR) bubbling out of a protocol decoder.
   */
  MALFORMED_CBOR,

  /**
   * A CBOR structure exceeded the nesting-depth backstop — a nesting bomb the decoder refused to
   * descend (a {@link com.zw3rk.bean.cbor.CborException} whose cause is depth, not encoding).
   */
  OVER_DEPTH_CBOR,

  /**
   * A frame / SDU exceeded the per-mini-protocol size cap, or a peer addressed a mini-protocol not
   * valid on the bearer — a {@link com.zw3rk.bean.network.mux.MuxException} (MUX-A1 / MUX-A2),
   * a memory-amplification or mis-addressing vector.
   */
  OVERSIZED_FRAME,

  /**
   * A mini-protocol received an unexpected / out-of-state message — a {@link ProtocolException}
   * (e.g. a TxSubmission2 over-window / over-reply, ChainSync in the wrong state).
   */
  PROTOCOL_STATE,

  /**
   * An inbound header failed cryptographic validation: KES signature, VRF proof, or operational
   * certificate. Attributed to the issuing pool. See {@code PeerHeaderValidator}.
   */
  HEADER_CRYPTO
}
