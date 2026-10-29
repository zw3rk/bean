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
package com.zw3rk.bean.network.protocols.leios.demo;

import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.Responders;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import java.util.List;
import java.util.Optional;
import java.util.function.BooleanSupplier;

/**
 * The <b>responder</b> (relay/server) side of the testnet <b>LeiosFetch</b> mini-protocol (mux id
 * <b>19</b>) — the counterpart to {@link DemoLeiosFetch} consumed by a follower. Serves EB bodies
 * and their transactions from a {@link Store} so a downstream peer can fetch the Leios layer from
 * bean (i.e. bean acting as a Leios relay). Mirrors IOG's {@code leiosFetchServerPeer}: await a
 * request, answer it, repeat until {@code MsgDone}.
 *
 * <p>Same offer-driven contract as the live relay (verified): a peer requests txs only after we
 * offered them over {@link DemoLeiosNotify}. The served {@code Block} re-emits the EB's verbatim
 * bytes, so its {@code ebHash} stays byte-exact for the requester (see {@code
 * DemoLeiosFetch.Block#computeEbHash}). Mocked/throwaway demo wire; see {@code
 * lode/research/leios/testnet-wire.md}.
 */
public final class DemoLeiosFetchServer {

  private static final System.Logger LOG = System.getLogger(DemoLeiosFetchServer.class.getName());

  /** Supplies the EB bodies + transactions this relay can serve. */
  public interface Store {
    /** The EB body at {@code point}, if this relay has it. */
    Optional<DemoLeiosFetch.Block> block(DemoPoint point);

    /** The raw transaction bodies of the EB at {@code point} selected by {@code bitmaps}. */
    List<byte[]> txs(DemoPoint point, List<DemoLeiosFetch.ChunkBitmap> bitmaps);

    /**
     * A W42 {@code MsgLeiosBlockTxs} layout this store fixes for every peer (a public listener
     * never sees a reply to learn from). Empty, the default, keeps the per-host registry.
     */
    default Optional<DemoLeiosFetch.BlockTxsShape> fixedBlockTxsShape() {
      return Optional.empty();
    }
  }

  private final MuxChannel channel;
  private final Store store;
  private final String peer;
  private final ProtocolViolationLog violations;
  private final WireGeneration wire;

  /**
   * Used only when {@code store} is not the node's {@link LeiosRelayStore}. A connection-local
   * registry cannot see replies learned on another link, so those servers stay on the tag pin until
   * this connection itself is observed.
   */
  private LeiosFetchReplyShapes localShapes;

  public DemoLeiosFetchServer(MuxChannel channel, Store store) {
    this(channel, store, "?", ProtocolViolationLog.shared());
  }

  /**
   * As above, but attributing a malformed / out-of-protocol Leios message to {@code peer} through
   * {@code violations} — the peer-attributable form the essential N2N responders use ({@code
   * Responders.endOnViolation}). Prefer this on a served connection so an adversarial peer is
   * logged, counted, and de-peerable rather than dropping the responder silently.
   */
  public DemoLeiosFetchServer(
      MuxChannel channel, Store store, String peer, ProtocolViolationLog violations) {
    this(channel, store, peer, violations, WireGeneration.W36);
  }

  /** As above, speaking {@code wire}'s LeiosFetch table. */
  public DemoLeiosFetchServer(
      MuxChannel channel,
      Store store,
      String peer,
      ProtocolViolationLog violations,
      WireGeneration wire) {
    this.channel = channel;
    this.store = store;
    this.peer = peer;
    this.violations = violations;
    this.wire = java.util.Objects.requireNonNull(wire, "wire");
  }

  /** The generation this server speaks. */
  public WireGeneration wire() {
    return wire;
  }

  /**
   * The registry this server answers from. The node's {@link LeiosRelayStore} shares one instance
   * with the follower. Any other store gets a registry that lives only on this server.
   */
  LeiosFetchReplyShapes replyShapes() {
    if (store instanceof LeiosRelayStore relay) {
      return relay.replyShapes();
    }
    LeiosFetchReplyShapes local = localShapes;
    if (local == null) {
      local = new LeiosFetchReplyShapes();
      localShapes = local;
    }
    return local;
  }

  /**
   * Serve requests until the peer sends {@code Done} or {@code running} goes false / the link
   * drops.
   */
  public void serve(BooleanSupplier running) {
    try {
      while (running.getAsBoolean()) {
        switch (DemoLeiosFetch.decode(channel.receiveItem(), wire)) {
          case DemoLeiosFetch.BlockRequest req -> {
            // #126 resilience: a missing EB body must NEVER kill this serve thread. An uncaught
            // IllegalStateException here (the store lacks the requested body — e.g. a point was
            // offered before its body was retained, or the body was pruned) dropped the per-peer
            // responder, degrading the follow-adjacent relay so the node lagged the tip and forged
            // stale. Guard the lookup: on a miss, log a WARN and skip — the thread stays alive to
            // serve the next request and the base-chain follow keeps running. Fetch-before-fold
            // (LeiosEbFollower retains every EB body it fetches) keeps this path defensive: an
            // offered point normally has its body.
            Optional<DemoLeiosFetch.Block> eb = store.block(req.point());
            if (eb.isPresent()) {
              channel.send(eb.get().encode(wire));
            } else {
              LOG.log(
                  System.Logger.Level.WARNING,
                  "⚠️ LeiosFetch: no EB body for "
                      + req.point()
                      + " — skipping (offered without a retained body); serve stays alive");
            }
          }
          case DemoLeiosFetch.BlockTxsRequest req -> {
            // The request bytes are the same at be822b1f and 840e789b, so they do not say which
            // reply shape this peer decodes. Answer in the shape its host has used, or the tag
            // pin until then. The node's LeiosRelayStore holds that registry.
            DemoLeiosFetch.BlockTxsShape shape =
                wire != WireGeneration.W42
                    ? DemoLeiosFetch.BlockTxsShape.PUBLISHED
                    : store
                        .fixedBlockTxsShape()
                        .orElseGet(() -> replyShapes().answer(peer, channel.mux().peerLabel()));
            // Default-off EB phase timers: null (one volatile read) when the flag is off.
            final EbPhaseTimers phaseTimers = EbPhaseTimers.active();
            final long t0 = phaseTimers == null ? 0 : System.nanoTime();
            List<byte[]> bodies = store.txs(req.point(), req.bitmaps());
            final long t1 = phaseTimers == null ? 0 : System.nanoTime();
            byte[] reply =
                DemoLeiosFetch.encodeBlockTxs(req.point(), req.bitmaps(), bodies, shape, wire);
            final long t2 = phaseTimers == null ? 0 : System.nanoTime();
            channel.send(reply);
            if (phaseTimers != null) {
              phaseTimers.served(
                  req.point().ebHash(),
                  peer,
                  bodies.size(),
                  t1 - t0,
                  t2 - t1,
                  System.nanoTime() - t2);
            }
          }
          case DemoLeiosFetch.Done ignored -> {
            return;
          }
          default ->
              throw new IllegalStateException("LeiosFetch server received a server-only message");
        }
      }
    } catch (MuxException closed) {
      // peer disconnected — nothing to serve
    } catch (RuntimeException violation) {
      // An untrusted peer sent something this codec refuses: DemoLeiosFetch.decode throws on any
      // unknown key, and the default branch above throws on a server-only message. Attribute it to
      // the peer (the owner directive: adversary actions are logged + counted per type) and END
      // ONLY
      // THIS mini-protocol. The Leios layer is best-effort and shares its bearer with the
      // consensus-critical ChainSync/BlockFetch, so one malformed Leios message must never collapse
      // the connection — the supervisor therefore starts this responder NON-FATALLY (see
      // RelayServer.startNonFatalResponder), and this catch is what makes the drop attributable
      // instead of a bare unchecked throw on a virtual thread.
      Responders.endOnViolation(violations, peer, "leios-fetch", violation);
    }
  }
}
