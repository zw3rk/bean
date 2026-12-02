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

import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.time.Duration;
import java.util.Optional;
import java.util.function.BooleanSupplier;

/**
 * The <b>producer side</b> of the trusted block-push (SW-2 / #172): the initiator that PUSHES each
 * freshly forged block down the authenticated {@code :400x} duplex to the relay, the instant the
 * forge is confirmed on-chain, so the relay ingests it into its served window without the pull's
 * {@code RollForward}-announce + {@code BlockFetch} round trips.
 *
 * <p>It is the block-diffusion mirror of the relay runtime's transaction forwarder (the reverse
 * push — the relay forwarding its inbound-tx buffer UP to bean over the same duplex): where that
 * forwarder is a {@code TxProvider} the relay drains upstream, this is a {@link BlockSource} the
 * producer drains downstream. Both ride the one authenticated connection ({@link
 * RelayUpstreamClient}); the producer still knows exactly one opaque anycast endpoint and never
 * learns the fleet exists.
 *
 * <p>Run {@link #run} on its own virtual thread, started by {@link RelayUpstreamClient} after auth.
 * It returns (letting the outer serve loop reconnect) when {@code running} goes false or the mux
 * closes — it never reconnects itself. Each push awaits a {@code msgAck} both as confirmation and
 * as a per-push liveness signal, but the block is already ingested + fannable on the relay before
 * the ack returns, so the ack is off the fan-out critical path.
 */
public final class RelayBlockPushClient {

  private static final System.Logger LOG = System.getLogger(RelayBlockPushClient.class.getName());

  /** How long a push waits for the relay's {@code msgAck} before treating the backhaul as dead. */
  private static final long ACK_DEADLINE_MILLIS = 5_000;

  /** Poll cadence for the next forged block (re-checks {@code running} so shutdown is prompt). */
  private static final Duration NEXT_BLOCK_POLL = Duration.ofMillis(1_000);

  private final MuxChannel channel;
  private final BlockSource source;
  private final BooleanSupplier running;

  private final Runnable closeLink;

  // Counts of THIS client's run (one connection). Written only by the run() thread; volatile so a
  // test or a status reader on another thread sees them.
  private volatile long pushedCount;
  private volatile long ackedCount;
  private volatile long nackedCount;

  /** Pushes sent on this client's connection. */
  long pushedCount() {
    return pushedCount;
  }

  /** Replies whose {@code accepted} verdict was true. */
  long ackedCount() {
    return ackedCount;
  }

  /**
   * Replies whose verdict was false: the relay answered but did not take the block (for example a
   * re-push of a block it already holds, or one that does not link its tip).
   */
  long nackedCount() {
    return nackedCount;
  }

  public RelayBlockPushClient(MuxChannel channel, BlockSource source, BooleanSupplier running) {
    this(channel, source, running, () -> {});
  }

  /**
   * As above; {@code closeLink} closes the whole backhaul when a push's ack is late while the
   * session is still up (otherwise the push thread would end silently and push would stay dead
   * until the next unrelated drop). The serve loop then logs the drop and redials.
   */
  public RelayBlockPushClient(
      MuxChannel channel, BlockSource source, BooleanSupplier running, Runnable closeLink) {
    this.channel = channel;
    this.source = source;
    this.running = running;
    this.closeLink = closeLink;
  }

  /**
   * Push forged blocks to the relay until {@code running} goes false or the connection drops. On a
   * drop (a {@code send}/{@code receive} throws {@link MuxException}) this returns quietly — the
   * {@link RelayUpstreamClient} serve loop reaps the mux and re-dials, and the next connection
   * starts a fresh push client that resumes from the source's latest forge.
   */
  public void run() {
    // Start from version 0, not the current one: on a fresh/reconnecting client this immediately
    // (re)pushes bean's LATEST forged block so a relay that just (re)connected re-anchors to bean's
    // tip at once, then follows each subsequent forge. The feed is single-slot (only the latest is
    // held), so this pushes ONE block, never a backlog; a re-push of a block the relay already
    // holds
    // simply does not link its tip and is a harmless accepted=false.
    long cursor = 0;
    long pushed = 0;
    long acked = 0;
    long nacked = 0;
    try {
      while (running.getAsBoolean()
          && !channel.isClosed()
          && !Thread.currentThread().isInterrupted()) {
        Optional<BlockSource.Next> next = source.awaitNext(cursor, NEXT_BLOCK_POLL);
        if (!running.getAsBoolean()
            || channel.isClosed()
            || Thread.currentThread().isInterrupted()) {
          return;
        }
        if (next.isEmpty()) {
          continue; // timeout with no newer forge — re-check connection and interruption
        }
        BlockSource.Next n = next.get();
        cursor = n.version();
        // Egress guard (#199): re-frame a non-segregated Dijkstra body's tx array to the framing
        // its header committed before pushing it to the relay — the same healer
        // BlockFetch-serve and LocalChainSync-serve apply, so the trusted push never forwards an
        // indefinite-corrupted body downstream. A no-op for Conway / segregated /
        // already-consistent
        // blocks (bean's own forge is always definite-framed today). See
        // BlockView#canonicalBareBlock.
        channel.send(
            RelayBlockPush.pushBlock(
                n.headerReadOnly(), BlockView.canonicalBareBlock(n.blockReadOnly())));
        pushed++;
        pushedCount = pushed;
        // Await the relay's verdict, bounded — a relay that accepts the push but never acks (a
        // black-holed backhaul) must not pin this thread. A miss throws MuxException → we return
        // and
        // the serve loop re-dials. The block is already ingested + fannable on the relay by now.
        // The verdict matters: a reply of accepted=false is an answer, but not an ack of the block
        // (E18 d: every reply used to count as acked).
        boolean accepted =
            channel.receive(RelayBlockPush::decodeAck, ACK_DEADLINE_MILLIS * 1_000_000L);
        if (accepted) {
          acked++;
          ackedCount = acked;
        } else {
          nacked++;
          nackedCount = nacked;
        }
      }
    } catch (MuxException dropped) {
      if (!channel.isClosed() && running.getAsBoolean()) {
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "📤 relay block-push: no ack within %d ms while the session is up (%d pushed, %d"
                    + " acked, %d nacked) - closing the backhaul to redial: %s",
                ACK_DEADLINE_MILLIS, pushed, acked, nacked, dropped.getMessage()));
        closeLink.run();
      }
      // Connection dropped / ack timed out. Ending here is correct — RelayUpstreamClient re-dials —
      // but ending SILENTLY is not: a relay that never answers a single push is indistinguishable
      // from a healthy one, so a lockstep-deploy mismatch (the push flag flipped on THIS end only,
      // the relay not understanding MiniProtocolId.RELAY_BLOCK_PUSH) reads as "push is working".
      // Observed on the magic-164 producer 2026-08-25: 1023 pushes, ZERO acks, invisible for a day
      // while every unanswered push preceded the relay tearing the bearer down — which interrupted
      // the tx-submission ingest riding the SAME duplex, starving the mempool. Distinguish the two
      // cases loudly: never-acked (a wiring/version fault the operator must fix) vs acked-then-lost
      // (an ordinary drop).
      // A nack is still an answer: only a connection with NO reply at all is "not answering".
      if (pushed > 0 && acked + nacked == 0) {
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "📤 relay block-push: %d push(es) on this connection, ZERO acks — the relay is not"
                    + " answering RELAY_BLOCK_PUSH. Push is NOT working (and an unanswered push can"
                    + " cost the connection, which also carries tx ingest). Both ends must enable"
                    + " block-push together (bean.relay.blockPush): %s",
                pushed, dropped));
      }
    }
  }

  /**
   * The producer-side source of forged blocks to push — the seam between the forge and the push
   * client. The node's relay block-push feed is the production implementation (fed by the
   * producer's block-published adapter at the #169 publish site); a test drives a fake.
   */
  public interface BlockSource {

    /** One forged block to push, versioned so the client only ever pushes strictly-newer forges. */
    record Next(long version, byte[] header, byte[] block) {
      public Next {
        header = header.clone();
        block = block.clone();
      }

      @Override
      public byte[] header() {
        return header.clone();
      }

      @Override
      public byte[] block() {
        return block.clone();
      }

      /**
       * The header bytes without the defensive copy {@link #header()} makes: for read-only hot-path
       * use (framing) where the caller never mutates them. The canonical constructor cloned at
       * construction, so they are privately owned.
       */
      byte[] headerReadOnly() {
        return header;
      }

      /**
       * The block bytes without the defensive copy {@link #block()} makes: for read-only hot-path
       * use (framing) where the caller never mutates them. The canonical constructor cloned at
       * construction, so they are privately owned.
       */
      byte[] blockReadOnly() {
        return block;
      }
    }

    /**
     * The current publish version — the cursor a fresh push client starts from (skip the backlog).
     */
    long currentVersion();

    /**
     * Block up to {@code timeout} for a forged block with a version strictly greater than {@code
     * lastVersion}; return the latest such block (older, superseded forges are skipped — the
     * relay's pull follow is the backstop for any the push missed), or empty on timeout / shutdown.
     */
    Optional<Next> awaitNext(long lastVersion, Duration timeout);
  }
}
