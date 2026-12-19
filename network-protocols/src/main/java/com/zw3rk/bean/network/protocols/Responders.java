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

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.mux.Quarantine;
import java.util.function.Supplier;

/** Shared helpers for the N2N responder ({@code *Server}) loops. */
public final class Responders {

  private Responders() {}

  private static final System.Logger LOG = System.getLogger(Responders.class.getName());

  /**
   * A responder loop that can tell a CLEAN termination — the peer ended the mini-protocol with its
   * own {@code MsgDone} (or the protocol's equivalent) while the bearer stays up — from every other
   * exit (a violation, a timeout, our own fault, a disconnect).
   */
  public interface Restartable {
    /** Serve until the mini-protocol ends; never throws for a peer fault (see {@code *Server}). */
    void run();

    /** Whether the last {@link #run} ended because the peer terminated the protocol cleanly. */
    boolean endedCleanly();
  }

  /**
   * Upstream's restart-on-clean-termination for a responder: run a fresh responder from {@code
   * factory}; when it ends CLEANLY and {@code channel} is still open, start a new one on the same
   * channel, which waits for the peer's next message (upstream's inbound governor re-runs the
   * responder on demand: {@code MiniProtocolTerminated … Right _ -> runResponder tMux mpd},
   * ouroboros-network 1.2.0.0 {@code framework/lib/Ouroboros/Network/InboundGovernor.hs:409-440}).
   * That is what a peer that demotes us hot→warm and later re-promotes us relies on: it ends
   * ChainSync/BlockFetch/TxSubmission2 with {@code MsgDone} and restarts them on the same
   * connection. A factory may return the same responder when its run method resets protocol state
   * and it must retain connection-scoped budgets (as BlockFetch does). Any other exit returns,
   * leaving the caller's exit policy (MUX-W2 collapse for an essential responder, a retired channel
   * for a non-fatal one) unchanged.
   */
  public static void runRestartingOnCleanExit(
      MuxChannel channel, String peer, String protocol, Supplier<? extends Restartable> factory) {
    while (true) {
      Restartable responder = factory.get();
      responder.run();
      if (!responder.endedCleanly() || !channel.isOpen()) {
        return;
      }
      LOG.log(
          System.Logger.Level.DEBUG,
          protocol + ": " + peer + " ended the mini-protocol cleanly; responder restarted");
    }
  }

  /**
   * Log that an N2N responder loop is ending because an <em>untrusted</em> peer sent something
   * malformed or out-of-protocol — a {@link com.zw3rk.bean.cbor.CborException} or {@link
   * ProtocolException} (both unchecked). The {@code *Server.run} loops catch {@code RuntimeException}
   * and call this so the responder <b>returns</b> rather than dying on a bare virtual thread with no
   * uncaught-exception handler — a silent half-dead connection (F1, see
   * lode/audit-2026-06-19-network.md §3). The supervisor closes the mux on the responder's exit
   * (MUX-W2), tearing the whole connection down, as cardano-node does on a protocol violation.
   *
   * <p>A clean disconnect ({@link com.zw3rk.bean.network.mux.MuxException}) is expected and
   * <em>not</em> routed here — those loops return quietly.
   *
   * <p>This convenience routes the violation through the process-wide {@link
   * ProtocolViolationLog#shared()} sink with an unknown peer; prefer {@link #endOnViolation(
   * ProtocolViolationLog, String, String, RuntimeException)} from a call site that holds the peer's
   * identity, so the violation is attributable (and the peer de-peerable).
   */
  public static void endOnViolation(String protocol, RuntimeException violation) {
    endOnViolation(ProtocolViolationLog.shared(), "?", protocol, violation);
  }

  /**
   * As above, attributing the violation to {@code peer} and emitting a structured {@link
   * ProtocolViolation} (classified by exception type) through {@code log}. This is the
   * peer-attributable form the owner directive asks for: every adversarial responder message is
   * logged with the peer's identity and counted per type.
   *
   * @param log the violation sink (use {@link ProtocolViolationLog#shared()} in production)
   * @param peer the peer's connection label (e.g. {@code "in /1.2.3.4:3001"})
   * @param protocol the mini-protocol name ({@code "chain-sync"}, {@code "block-fetch"}, …)
   * @param violation the unchecked exception the peer's message raised
   */
  public static void endOnViolation(
      ProtocolViolationLog log, String peer, String protocol, RuntimeException violation) {
    String reason = violation.getMessage() != null ? violation.getMessage() : violation.toString();
    log.record(
        new ProtocolViolation(
            peer,
            classify(violation),
            protocol + ": " + reason + quarantined(violation, protocol, peer)));
  }

  /**
   * OWNER 2026-12-18: the offending bytes a violation carries ({@link Quarantine#attach}, or the
   * channel's own capture of a message its decoder refused) are quarantined, and the violation line
   * names the file, the sha256 and a hex prefix. Empty when nothing is carried. Never throws.
   */
  static String quarantined(RuntimeException violation, String protocol, String peer) {
    try {
      return Quarantine.quarantineCarried(violation, protocol, "responder", peer)
          .map(r -> " [" + r.describe() + "]")
          .orElse("");
    } catch (RuntimeException e) {
      return "";
    }
  }

  /**
   * Whether a responder-loop exception is the PEER's doing (a malformed or out-of-protocol message:
   * {@link CborException} or {@link ProtocolException}) rather than a fault of this node's own
   * handler behind the protocol (an NPE or other runtime failure in the mempool, say). The N2C
   * servers use it so a node-side fault is not logged as "a bad client message" (ZD153).
   */
  public static boolean isPeerFault(RuntimeException failure) {
    return failure instanceof CborException || failure instanceof ProtocolException;
  }

  /**
   * Map a responder-loop exception to its violation type: a decode failure is {@link
   * ProtocolViolationType#MALFORMED_CBOR} (depth-bomb refusals carry "nesting depth" → {@link
   * ProtocolViolationType#OVER_DEPTH_CBOR}), a framing/SDU fault is {@link
   * ProtocolViolationType#OVERSIZED_FRAME}, and everything else (the {@link ProtocolException}
   * out-of-state cases) is {@link ProtocolViolationType#PROTOCOL_STATE}.
   */
  static ProtocolViolationType classify(RuntimeException violation) {
    if (violation instanceof CborException) {
      String msg = violation.getMessage();
      if (msg != null && msg.contains("nesting depth")) {
        return ProtocolViolationType.OVER_DEPTH_CBOR;
      }
      return ProtocolViolationType.MALFORMED_CBOR;
    }
    if (violation instanceof MuxException) {
      return ProtocolViolationType.OVERSIZED_FRAME;
    }
    return ProtocolViolationType.PROTOCOL_STATE;
  }
}
