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

/** Outcome of the handshake mini-protocol: the peer accepted or refused. */
public sealed interface HandshakeResult permits HandshakeResult.Accepted, HandshakeResult.Refused {

  /**
   * The negotiated Peras support: {@code true} only on an {@link Accepted} handshake whose agreed
   * version data carries {@code perasSupport} (local && remote, version-gated). Future Peras
   * ObjectDiffusion channels (mux 16/17) may spawn on a connection only when this is {@code true};
   * the mux itself refuses SDUs on 16/17 while it is {@code false} (fail-closed).
   */
  default boolean acceptedPerasSupport() {
    return this instanceof Accepted accepted && accepted.data().perasSupport();
  }

  /** The peer accepted, negotiating {@code version} with the returned data. */
  record Accepted(int version, VersionData data) implements HandshakeResult {

    /** The negotiated Peras support carried by the agreed version data. */
    @Override
    public boolean acceptedPerasSupport() {
      return data.perasSupport();
    }
  }

  /**
   * The handshake did not produce a connection; {@code reason} carries a human-readable
   * description. HC82: {@code queryReply} marks the one non-refusal among these — the responder
   * answered a legal version-QUERY probe with {@code MsgQueryReply} (upstream's handshake server
   * ends that exchange with a {@code Right} query result, not an error). It is not a peer fault and
   * must not be recorded as one.
   */
  record Refused(String reason, boolean queryReply) implements HandshakeResult {
    /** An ordinary refusal (wrong magic, no common version, a decode error, …). */
    public Refused(String reason) {
      this(reason, false);
    }
  }
}
