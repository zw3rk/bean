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

/** Shared helpers for the N2N responder ({@code *Server}) loops. */
public final class Responders {

  private Responders() {}

  /**
   * Log that an N2N responder loop is ending because an <em>untrusted</em> peer sent something
   * malformed or out-of-protocol — a {@link com.zw3rk.bean.cbor.CborException} or {@link
   * ProtocolException} (both unchecked). The {@code *Server.run} loops catch {@code
   * RuntimeException} and call this so the responder <b>returns</b> rather than dying on a bare
   * virtual thread with no uncaught-exception handler — a silent half-dead connection (F1, see
   * lode/audit-2026-06-19-network.md §3). The supervisor closes the mux on the responder's exit
   * (MUX-W2), tearing the whole connection down, as cardano-node does on a protocol violation.
   *
   * <p>A clean disconnect ({@link com.zw3rk.bean.network.mux.MuxException}) is expected and
   * <em>not</em> routed here — those loops return quietly.
   */
  public static void endOnViolation(String protocol, RuntimeException violation) {
    String reason = violation.getMessage() != null ? violation.getMessage() : violation.toString();
    System.err.println(
        "[n2n] "
            + protocol
            + " responder ended (peer protocol violation, connection dropped): "
            + reason);
  }
}
