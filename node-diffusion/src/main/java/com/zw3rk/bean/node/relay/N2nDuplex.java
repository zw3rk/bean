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
package com.zw3rk.bean.node.relay;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.PeerThreadFailures;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.txsubmission2.TxConsumer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Client;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;

/**
 * The <b>full per-connection diffusion bundle</b> on a duplex {@link Mux} — the single composition
 * that turns a followed connection into a diffusing one (plan {@code
 * lode/plan/n2n-multipeer-diffusion.md} Stage 1, the "extract the Stage-0 bundle" step). It is what
 * both the single-peer follow ({@code NodeFollower}) and the multi-peer follow ({@code
 * MultiPeerFollower}) run on <em>every</em> connection so a block we forge or a tx we admit reaches
 * the peer:
 *
 * <ul>
 *   <li>the <b>transaction-provider initiator</b> ({@link TxSubmission2Client}) — pushes the
 *       caller-supplied transaction view to the peer, so a locally submitted tx reaches the
 *       network; and
 *   <li>the <b>responder half</b> ({@link N2nResponders}) — serves our selected chain (ChainSync +
 *       BlockFetch over a {@link ChainReader}), so the peer can sync our chain and our forged
 *       blocks diffuse, answers KeepAlive, and consumes the peer's txs into the shared mempool.
 * </ul>
 *
 * <p>The peer's own ChainSync/BlockFetch <em>initiators</em> (which drive fork choice) are started
 * by the follow loop, not here — this is only the diffusion (serve-our-chain + push-our-mempool)
 * half of the duplex. Each part runs on its own virtual thread and ends when the mux closes.
 *
 * <p>Direction-agnostic: started identically on an <b>outbound</b> connection we dialed (the peer
 * pulls our chain over the same TCP connection — NAT-friendly, no inbound listener needed) and an
 * <b>inbound</b> connection accepted by a relay listener.
 */
public final class N2nDuplex {

  private N2nDuplex() {}

  /** Neutral transaction diffusion endpoints supplied by a node or relay adapter. */
  public record TxSide(TxProvider provider, TxConsumer consumer) {}

  /**
   * Start the diffusion bundle on {@code mux}. {@code reader} serves our chain; {@code
   * transactions} (nullable) provides both the initiator and responder endpoints — when null,
   * neither transaction half is started (chain diffusion only).
   */
  public static void start(Mux mux, ChainReader reader, TxSide transactions) {
    start(mux, reader, transactions, () -> TxSubmission2.CONWAY_ERA);
  }

  /**
   * As above, tagging diffused txids/txs with {@code eraIndex} — the live tip era, so a peer past
   * the Conway→Dijkstra fork accepts what we push (a Conway-tagged tx is rejected by a Dijkstra
   * ledger as an era mismatch).
   */
  public static void start(Mux mux, ChainReader reader, TxSide transactions, IntSupplier eraIndex) {
    start(mux, reader, transactions, eraIndex, () -> false);
  }

  /**
   * As above, plus the #23 liveness {@code shedding} gate: while it returns true the follow loop
   * has detected a self-inflicted consensus stall and is shedding best-effort load, so the mempool
   * provider announces nothing to this peer until it clears (reversible — diffusion resumes when
   * the shed releases). {@code () -> false} keeps the provider byte-identical to the un-gated path.
   */
  public static void start(
      Mux mux,
      ChainReader reader,
      TxSide transactions,
      IntSupplier eraIndex,
      BooleanSupplier shedding) {
    startProvider(mux, transactions, eraIndex, shedding);
    // Responder bundle: serve our chain (forged blocks diffuse) + consume the peer's txs.
    N2nResponders.start(mux, reader, transactions == null ? null : transactions.consumer());
  }

  /**
   * Start only the transaction-provider <em>initiator</em> half ({@link TxSubmission2Client}, whose
   * first act is {@code MsgInit} on mini-protocol 4). No-op when {@code transactions} or its
   * provider is null. Split out for N-PROMO: the relay backhaul starts the responder half at once
   * but this initiator only after the relay has promoted the bearer.
   */
  public static void startProvider(
      Mux mux, TxSide transactions, IntSupplier eraIndex, BooleanSupplier shedding) {
    // Provider (initiator): push our mempool to the peer so an N2C-submitted tx reaches the
    // network.
    if (transactions != null && transactions.provider() != null) {
      TxSubmission2Client client =
          new TxSubmission2Client(
              mux.channel(MiniProtocolId.TX_SUBMISSION2), transactions.provider(), eraIndex);
      Thread.ofVirtual()
          .name("tx-diffuse")
          // WS78: the body ends on a RuntimeException (below); an Error ends the connection.
          .uncaughtExceptionHandler(PeerThreadFailures.endsConnection("tx-diffuse", mux))
          .start(
              () -> {
                // TD-1 (#181): per-peer isolation — a failure diffusing to THIS peer must never
                // kill the tx-diffuse thread and silently stop mempool diffusion for the node.
                // run()
                // already ends cleanly on a MuxException (peer bearer gone); this backstop isolates
                // any other RuntimeException too (e.g. a deliberate ProtocolException teardown),
                // matching the sibling call sites FollowSession + RelayUpstreamListener. Every peer
                // gets its own tx-diffuse thread, so the remaining peers keep being served.
                try {
                  client.run();
                } catch (RuntimeException ended) {
                  // Peer misbehaved or the provider threw — the follow loop reconnects and restarts
                  // this bundle. Report it like every other connection failure (counted, logged,
                  // connection closed): swallowing it left tx diffusion to this peer silently dead
                  // on a live bearer (ZD224). A peer that simply went away ends run() quietly.
                  // The log line is TxDiffuseFailures' rate-limited WARN, not a per-failure ERROR.
                  TxDiffuseFailures.shared().record(mux.peerLabel(), ended);
                  PeerThreadFailures.connectionFailedQuietly(
                      "tx-diffuse", mux.peerLabel(), ended, mux);
                }
              });
    }
  }
}
