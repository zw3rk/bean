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
package com.zw3rk.bean.network.protocols.handshake;

/**
 * The Node-to-Node handshake version data. For versions ≤ 10 the wire form is {@code [networkMagic,
 * initiatorOnly]}; for versions ≥ 11 it is {@code [networkMagic, initiatorOnly, peerSharing,
 * query]}; at and above {@link Handshake#perasSupportFromVersion()} a trailing {@code perasSupport}
 * bool is appended (v16 on the prototype line, v17 on the rc-2026w49 pin, whose v16 stays
 * four-field).
 *
 * <p>{@code initiatorOnly} maps to the {@code InitiatorOnlyDiffusionMode} bool (verified in
 * NodeToNode/Version.hs: {@code True == InitiatorOnly}). A pure syncing client sets it true. See
 * lode/research/ouroboros-network/handshake.md.
 *
 * <p>{@code perasSupport} is the decoded fifth field, stored verbatim (false when the wire form
 * carried none). The <em>negotiated</em> support is {@code local && remote} gated on the version
 * carrying the field (see {@link Handshake#agreedPerasSupport}); this record never negotiates on
 * its own, and the 4-arg constructor defaults it to {@code false} so existing local version data
 * offers no Peras until explicitly enabled.
 */
public record VersionData(
    long networkMagic,
    boolean initiatorOnly,
    int peerSharing,
    boolean query,
    boolean perasSupport,
    String decodeError) {

  /** Well-formed version data with no Peras support (the pre-Peras local default). */
  public VersionData(long networkMagic, boolean initiatorOnly, int peerSharing, boolean query) {
    this(networkMagic, initiatorOnly, peerSharing, query, false, null);
  }

  /** Well-formed version data with an explicit {@code perasSupport} offer/answer. */
  public VersionData(
      long networkMagic, boolean initiatorOnly, int peerSharing, boolean query, boolean perasSupport) {
    this(networkMagic, initiatorOnly, peerSharing, query, perasSupport, null);
  }

  /**
   * N-HS-RESIDUE: a proposed version whose data did not decode. Upstream decodes a version's data
   * only when it chooses that version, and then replies {@code HandshakeDecodeError}; it does not
   * fail the proposal. The magic is {@code -1}, which no real network magic (a {@code Word32})
   * equals.
   */
  public static VersionData malformed(String decodeError) {
    return new VersionData(-1, false, 0, false, false, decodeError);
  }

  /** Whether this version's data did not decode (see {@link #malformed}). */
  public boolean malformed() {
    return decodeError != null;
  }

  public static VersionData client(long networkMagic) {
    return new VersionData(networkMagic, true, 0, false);
  }

  /** A relay/responder's version data: it accepts inbound peers, so not initiator-only. */
  public static VersionData server(long networkMagic) {
    return new VersionData(networkMagic, false, 0, false);
  }

  /** A client's version data with an explicit {@code perasSupport} offer. */
  public static VersionData client(long networkMagic, boolean perasSupport) {
    return new VersionData(networkMagic, true, 0, false, perasSupport);
  }

  /** A relay/responder's version data with an explicit {@code perasSupport} answer. */
  public static VersionData server(long networkMagic, boolean perasSupport) {
    return new VersionData(networkMagic, false, 0, false, perasSupport);
  }
}
