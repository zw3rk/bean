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
 * DRY-2: thrown by {@link PeerConnector} when a dialled peer completes the handshake but the
 * negotiated result is not {@link HandshakeResult.Accepted} — a well-formed {@link
 * HandshakeResult.Refused}, not a protocol decode error (see {@link HandshakeException} for that).
 *
 * <p>{@link PeerConnector} throws this ONE canonical failure for every caller; each caller then
 * maps it to its own pre-existing policy (throw its own exception type, ban the peer, log +
 * disconnect, or return an empty/best-effort result) — see {@link #result()} for callers (such as a
 * peer-ban policy) that need to inspect the refusal itself, not just be told it happened.
 */
public final class PeerConnectionException extends RuntimeException {

  private final HandshakeResult result;

  public PeerConnectionException(String message, HandshakeResult result) {
    super(message);
    this.result = result;
  }

  /** The non-{@code Accepted} handshake outcome that caused this failure. */
  public HandshakeResult result() {
    return result;
  }
}
