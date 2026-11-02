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
package com.zw3rk.bean.network.protocols.localchainsync;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncResponder;

/**
 * The responder side of the Node-to-Client <b>LocalChainSync</b> (mini-protocol 5). A thin adapter
 * over the shared {@link ChainSyncResponder} state machine (same machine as the N2N {@link
 * com.zw3rk.bean.network.protocols.chainsync.ChainSyncServer}, reusing the {@code ChainSync}
 * codec) whose only difference is the {@code RollForward} payload: it carries the whole
 * <b>block</b> (not just the header) that a local client such as {@code cardano-db-sync} follows,
 * {@code [2, #6.24(bytes .cbor block), tip]} (CBOR-in-CBOR wrapped, as ouroboros-consensus' {@code
 * SerialiseNodeToClient (CardanoBlock)} = {@code wrapCBORinCBOR}).
 *
 * <p>The shared responder waits for the chain to grow <b>event-driven</b> via {@link
 * ChainReader#awaitNextHeader} (no polling) — this server previously re-implemented a 50ms tip poll
 * (the S18 duplication that has now been removed). Run on its own virtual thread; returns when the
 * client is done or the channel closes.
 *
 * <p><b>CertRBs (rc-2026w44).</b> A certifying ranking block is sent with its certified EB's
 * transactions inlined ({@link CertRbInline}). When they cannot be added, the server ends the
 * client's connection with {@link CertRbWithoutEbTxs} instead of sending the block as stored
 * (ouroboros-consensus {@code ef057f7b}; {@code Server.hs:188-246} at {@code 2416493b}). When the
 * responder stops on it, {@link #run} reports it to the {@link CertRbInline.ServeObserver} and runs
 * the {@code endConnection} action, which closes the whole connection; without one it rethrows it,
 * so the thread's handler closes the connection. The system property {@value
 * #INLINE_PROPERTY}{@code =false} restores the earlier behaviour: every block as stored.
 */
public final class LocalChainSyncServer {

  /** {@code false} sends every block as stored: no inlining, no CertRB disconnect. */
  public static final String INLINE_PROPERTY = "cardano.bean.n2c.inlineCertifiedEbTxs";

  private final ChainSyncResponder responder;
  private final ChainReader reader;
  private final CertRbInline.ClosureSource closures;
  private final CertRbInline.ServeObserver observer;
  private final Runnable endConnection;
  private final boolean inline;

  /** The CertRB failure that stopped the responder, handled by {@link #run}. */
  private volatile CertRbWithoutEbTxs ended;

  /** How often the same CertRB may leave the chain mid-wait before the connection ends. */
  static final int MAX_WITHDRAWALS = 3;

  private final MuxChannel channel;
  private Point lastWithdrawn; // the responder thread only
  private int withdrawals;

  /** With no EB source: a CertRB ends the connection (unless {@value #INLINE_PROPERTY} is off). */
  public LocalChainSyncServer(MuxChannel channel, ChainReader reader) {
    this(channel, reader, CertRbInline.ClosureSource.NONE);
  }

  /**
   * Inlining CertRBs from {@code closures}, as {@value #INLINE_PROPERTY} says (default on); {@link
   * #run} rethrows a {@link CertRbWithoutEbTxs}.
   */
  public LocalChainSyncServer(
      MuxChannel channel, ChainReader reader, CertRbInline.ClosureSource closures) {
    this(channel, reader, closures, CertRbInline.ServeObserver.NONE, null, inlineEnabled());
  }

  /**
   * As above, reporting each CertRB to {@code observer}; a {@link CertRbWithoutEbTxs} runs {@code
   * endConnection} (which must close the whole connection) instead of being rethrown.
   */
  public LocalChainSyncServer(
      MuxChannel channel,
      ChainReader reader,
      CertRbInline.ClosureSource closures,
      CertRbInline.ServeObserver observer,
      Runnable endConnection) {
    this(channel, reader, closures, observer, endConnection, inlineEnabled());
  }

  /** As above with the switch given, for tests. */
  LocalChainSyncServer(
      MuxChannel channel, ChainReader reader, CertRbInline.ClosureSource closures, boolean inline) {
    this(channel, reader, closures, CertRbInline.ServeObserver.NONE, null, inline);
  }

  private LocalChainSyncServer(
      MuxChannel channel,
      ChainReader reader,
      CertRbInline.ClosureSource closures,
      CertRbInline.ServeObserver observer,
      Runnable endConnection,
      boolean inline) {
    this.channel = channel;
    this.reader = reader;
    this.closures = closures;
    this.observer = observer;
    this.endConnection = endConnection;
    this.inline = inline;
    // N2C RollForward carries the whole block, CBOR-in-CBOR wrapped.
    this.responder =
        new ChainSyncResponder(channel, reader, header -> wrappedBlock(header.point()), true);
  }

  /** Whether {@value #INLINE_PROPERTY} leaves inlining on (anything but {@code false}). */
  public static boolean inlineEnabled() {
    return !"false".equalsIgnoreCase(System.getProperty(INLINE_PROPERTY, "true").trim());
  }

  /**
   * Serve requests until the client is done or the channel closes.
   *
   * @throws CertRbWithoutEbTxs when a CertRB could not be sent with its EB's transactions and no
   *     {@code endConnection} action was given; the thread's handler then ends the connection, as
   *     upstream's exception does
   */
  public void run() {
    responder.run();
    CertRbWithoutEbTxs failure = ended;
    if (failure == null) {
      return;
    }
    try {
      observer.ended(failure);
    } catch (RuntimeException observerBug) {
      // accounting must never keep the connection open
    }
    if (endConnection == null) {
      throw failure;
    }
    endConnection.run();
  }

  /** The whole block at {@code point}, CBOR-in-CBOR (tag 24) wrapped for the wire. */
  private byte[] wrappedBlock(Point point) {
    byte[] block =
        reader
            .block(point)
            .orElseThrow(() -> new MuxException("LocalChainSync: no block at " + point));
    // Egress guard (#199): re-frame a non-segregated Dijkstra body's tx array to the framing its
    // header committed, so an N2C client (cardano-cli, cardano-db-sync, a wallet backend) never
    // receives an indefinite-corrupted body over LocalChainSync — the same healer BlockFetch-serve
    // applies (BlockFetchServer#serveRange). A no-op for Conway / segregated / already-consistent
    // blocks. See BlockView#canonicalBareBlock. CertRbInline applies it to every non-CertRB; a
    // CertRB is re-encoded whole instead.
    byte[] served;
    if (inline) {
      try {
        served = CertRbInline.forServe(block, point, closures, observer, channel::isOpen);
        withdrawals = 0;
      } catch (CertRbWithoutEbTxs failure) {
        ended = failure; // the responder stops on it quietly; run() ends the connection
        throw failure;
      } catch (CertRbWithdrawn withdrawn) {
        // The CertRB left the chain while we waited: the responder answers again from the chain
        // as it is now. Bound it: a block that keeps coming back and leaving again ends the
        // connection instead of spinning.
        withdrawals = point.equals(lastWithdrawn) ? withdrawals + 1 : 1;
        lastWithdrawn = point;
        if (withdrawals > MAX_WITHDRAWALS) {
          CertRbWithoutEbTxs failure =
              new CertRbWithoutEbTxs(
                  point,
                  CertRbWithoutEbTxs.Reason.LEFT_CHAIN,
                  "left the chain " + withdrawals + " times while awaited");
          ended = failure;
          throw failure;
        }
        throw withdrawn;
      }
    } else {
      served = BlockView.canonicalBareBlock(block);
    }
    // Pre-size for the tag-24 wrapper around the block: no buffer regrow on the serve path.
    return new CborWriter(served.length + 16).writeCborInCbor(served).toByteArray();
  }
}
