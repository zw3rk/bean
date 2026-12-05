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
package com.zw3rk.bean.network.protocols.localstatequery;

import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.protocols.ProtocolException;

/**
 * The responder (node) side of LocalStateQuery. The state machine:
 *
 * <pre>
 *   Idle     --Acquire/ReAcquire--&gt; (send Acquired) --&gt; Acquired
 *   Acquired --Query--&gt; (handler -&gt; send Result)   --&gt; Acquired
 *   Acquired --ReAcquire--&gt; (send Acquired)         --&gt; Acquired
 *   Acquired --Release--&gt;                            --&gt; Idle   (no reply)
 *   Idle     --Done--&gt;                               --&gt; done
 * </pre>
 *
 * <p>We keep only the current state: the volatile-tip acquire succeeds with {@code MsgAcquired},
 * and an acquire of a specific point succeeds only if {@link LocalStateQueryHandler#acquire}
 * accepts it, else it is answered with {@code MsgFailure} (point too old / not on chain) so no
 * query is ever answered from a state the client did not ask for. A client such as {@code
 * cardano-cli query} runs Acquire, one or more Query/Result rounds, then Release and Done.
 *
 * <p>NET3-2: an accepted (Re)Acquire binds a point-pinned snapshot ({@link
 * LocalStateQueryHandler#snapshotForSession}) and every Query of the session is answered from it,
 * so the replies stay mutually consistent while the node advances or rolls back; ReAcquire
 * refreshes it, Release/Done (or a failed re-acquire) drops it.
 *
 * <p><b>A query bean cannot serve is a fatal protocol event, not a business error (fixes the
 * kes-period-info regression).</b> An earlier version of this class answered an unserved {@code
 * MsgQuery} with {@code MsgFailure} ({@code [2, 2]}) so a stuck client would fail fast instead of
 * hanging. That reused the wrong message: in the pinned {@code
 * Ouroboros.Network.Protocol.LocalStateQuery} state machine, {@code MsgFailure} is a valid reply
 * only to {@code MsgAcquire}/{@code MsgReAcquire} ({@code StAcquiring &rarr; StIdle}); after {@code
 * MsgQuery} the peer is in {@code StQuerying}, where the <em>only</em> legal reply is {@code
 * MsgResult}. A real {@code cardano-cli} in {@code SingQuerying} rejects the out-of-turn {@code [2,
 * 2]} outright with a codec {@code DeserialiseFailure}: {@code codecLocalStateQuery (SingQuerying)
 * unexpected key (2, 2)} — the exact failure {@code query kes-period-info} hit against bean before
 * its dispatcher served {@code GetGenesisConfig} and wrapped {@code DebugNewEpochState}
 * protocol-state replies (historical: only genuinely unsupported queries still land here). There is
 * no legal in-band way to say "I cannot answer this query" partway through an acquired session, so
 * we do what a real peer's decode failure does: end the whole N2C connection (every mini-protocol
 * shares one mux — see {@link MuxChannel#mux()} — so ending only this responder's loop would leave
 * the others silently unanswered forever if the client never drives them, which is the common case:
 * a {@code cardano-cli} invocation typically speaks exactly one N2C mini-protocol per connection).
 * The client's blocked {@code receive()} then fails fast with a clear "connection closed", never a
 * hang and never a wire-format lie.
 */
public final class LocalStateQueryServer {

  private static final System.Logger LOG = System.getLogger(LocalStateQueryServer.class.getName());

  private final MuxChannel channel;
  private final LocalStateQueryHandler handler;

  public LocalStateQueryServer(MuxChannel channel, LocalStateQueryHandler handler) {
    this.channel = channel;
    this.handler = handler;
  }

  /**
   * Answer an Acquire/ReAcquire: {@code MsgAcquired} when the point (or the volatile tip, {@code
   * null}) is the state the handler serves, else {@code MsgFailure} with the reason. Both leave the
   * client in the state the pinned protocol prescribes ({@code StAcquiring -> StAcquired} or {@code
   * StIdle}); a failed ReAcquire releases the earlier acquisition.
   *
   * @return the session-pinned handler for an accepted acquisition, else {@code null}
   */
  private LocalStateQueryHandler acquire(byte[] pointCbor, boolean immutableTip) {
    LocalStateQueryHandler.Acquisition acquisition;
    try {
      acquisition = handler.acquireSession(pointCbor, immutableTip);
    } catch (RuntimeException failed) {
      // HC21 F8.6: a past-point acquire reads storage (the UTxO pin, the chain store's headers);
      // a storage failure there is node-wide, as on the Query path (WS81 item 3). Otherwise the
      // connection ends, as for any failure handling a message.
      NodeFatal.failIfNodeWide("local-state-query server (acquire)", failed);
      throw failed;
    }
    if (acquisition.outcome() == LocalStateQueryHandler.AcquireOutcome.ACQUIRED) {
      // HC21: the session is bound before MsgAcquired goes out, so it answers exactly the state the
      // acquire resolved (NET3-2 bound it afterwards, so a block adopted in between moved it).
      held = acquisition.release();
      channel.send(LocalStateQuery.acquired());
      return acquisition.session();
    }
    channel.send(LocalStateQuery.failure(acquisition.outcome().failureCode()));
    return null;
  }

  /** HC21: releases the state the current acquisition holds; a no-op when nothing is held. */
  private Runnable held = () -> {};

  /** HC21: release the held state (upstream closes the forker: Server.hs:68-72). */
  private void release() {
    Runnable r = held;
    held = () -> {};
    r.run();
  }

  /**
   * Fail a client protocol-state violation: end the whole mux (never an in-band lie) and throw so
   * the run loop's handler closes out and returns.
   */
  private void failState(String message) {
    closeMux();
    throw new ProtocolException(message);
  }

  /** End the whole mux connection, tolerating a channel without a mux (tests). */
  private void closeMux() {
    if (channel.mux() != null) {
      channel.mux().close();
    }
  }

  /**
   * Serve queries until the client sends {@code MsgDone} or the channel closes. HC21: whatever the
   * session still holds is released on the way out, as upstream's per-connection resource
   * registry releases a held forker.
   */
  public void run() {
    try {
      serve();
    } finally {
      release();
    }
  }

  private void serve() {
    LocalStateQueryHandler pinned = null;
    while (true) {
      LocalStateQueryMessage message;
      try {
        message = channel.receive(LocalStateQuery::decode);
      } catch (MuxException closed) {
        return; // the client disconnected (the mux already closed the channel)
      } catch (RuntimeException malformed) {
        // A malformed/undecodable LocalStateQuery message: fatal, per the class javadoc.
        // DELIBERATE divergence from the shared N2N responder taxonomy (DRY-4, owner-reviewed):
        // the N2N responders attribute violations to a NETWORK peer (ProtocolViolationLog ->
        // countable, de-peerable) and end only the responder; this serves the LOCAL N2C unix
        // socket, where the client is the operator's own cardano-cli — there is no peer identity
        // to attribute or ban, and closing the whole mux on garbage is the correct local-socket
        // fail-fast. Do not "equalize" this onto the shared harness.
        LOG.log(
            System.Logger.Level.WARNING,
            "n2c lsq: malformed message, closing the connection: " + malformed);
        channel.mux().close();
        return;
      }
      try {
        switch (message) {
          // NET3-2: (Re)Acquire (re)binds the session snapshot; a failed ReAcquire releases the
          // earlier acquisition (acquire returns null), per the state machine.
          case LocalStateQueryMessage.Acquire a -> {
            if (pinned != null) {
              failState("LocalStateQuery: Acquire is not valid in StAcquired");
            }
            pinned = acquire(a.pointCbor(), a.immutableTip());
          }
          case LocalStateQueryMessage.ReAcquire a -> {
            if (pinned == null) {
              failState("LocalStateQuery: ReAcquire is not valid in StIdle");
            }
            pinned = null;
            release(); // upstream: close; handleAcquire (Server.hs:68)
            pinned = acquire(a.pointCbor(), a.immutableTip());
          }
          case LocalStateQueryMessage.Query q -> {
            if (pinned == null) {
              throw new ProtocolException("LocalStateQuery: Query before Acquire");
            }
            boolean streamed;
            try {
              // Buffered: the streamed reply's framing heads are single bytes, and one send is
              // one mux chunk — buffer them into 64 KiB chunks (the spool pump already is).
              java.io.BufferedOutputStream chunked =
                  new java.io.BufferedOutputStream(new ChannelMessageStream(channel), 65536);
              streamed =
                  pinned.answerTo(q.queryCbor(), chunked, () -> !channel.isClosed());
              if (streamed) {
                try {
                  chunked.flush();
                } catch (java.io.IOException e) {
                  throw new java.io.UncheckedIOException(e);
                }
              }
            } catch (RuntimeException unsupported) {
              // A query bean cannot decode or does not serve (e.g. a query tag bean doesn't
              // implement yet — ADR-0007's "deliberately partial surface"): fatal, per the class
              // javadoc. There is no legal MsgResult to send, and MsgFailure is not a legal reply
              // to MsgQuery, so the connection ends rather than lying on the wire. WS81 item 3: a
              // storage failure answering it is node-wide (upstream RethrowPolicy.hs:55-90).
              NodeFatal.failIfNodeWide("local-state-query server", unsupported);
              LOG.log(
                  System.Logger.Level.WARNING,
                  "n2c lsq: unsupported/failed query, closing the connection: " + unsupported);
              channel.mux().close();
              return;
            }
            if (!streamed) {
              // No streamed form: the materialised path, unchanged (a false from answerTo
              // wrote nothing).
              byte[] result;
              try {
                result = pinned.answer(q.queryCbor(), () -> !channel.isClosed());
              } catch (RuntimeException unsupported) {
                NodeFatal.failIfNodeWide("local-state-query server", unsupported);
                LOG.log(
                    System.Logger.Level.WARNING,
                    "n2c lsq: unsupported/failed query, closing the connection: " + unsupported);
                channel.mux().close();
                return;
              }
              channel.send(LocalStateQuery.result(result));
            }
          }
          // NET3-2: leaving the Acquired state drops the snapshot; the next Acquire binds a
          // fresh one. (Done ends the run, so clearing there is belt-and-braces.)
          case LocalStateQueryMessage.Release ignored -> {
            if (pinned == null) {
              failState("LocalStateQuery: Release is not valid in StIdle");
            }
            pinned = null;
            release();
          }
          case LocalStateQueryMessage.Done ignored -> {
            if (pinned != null) {
              failState("LocalStateQuery: Done is not valid in StAcquired");
            }
            pinned = null;
            return;
          }
          case LocalStateQueryMessage.Acquired ignored ->
              throw new ProtocolException("client must not send MsgAcquired");
          case LocalStateQueryMessage.Failure ignored ->
              throw new ProtocolException("client must not send MsgFailure");
          case LocalStateQueryMessage.Result ignored ->
              throw new ProtocolException("client must not send MsgResult");
        }
      } catch (RuntimeException sendFailed) {
        // A send failure or a protocol-state violation by the client: fatal, per the class javadoc.
        LOG.log(System.Logger.Level.WARNING, "n2c lsq: closing the connection: " + sendFailed);
        closeMux();
        return;
      }
    }
  }

  /**
   * An {@link java.io.OutputStream} that sends each write as one mux message chunk (R4/B2: the
   * streamed tag-8 reply). The receiver reassembles the channel bytes and frames the one CBOR
   * item, so consecutive chunks concatenate into the single message — the same layering the
   * mux's own SDU split already relies on. Empty writes are skipped (a zero-length SDU is a
   * protocol violation, ZD145). Each send copies synchronously into the egress frame, so the
   * caller's buffer may be reused after the write returns.
   */
  static final class ChannelMessageStream extends java.io.OutputStream {
    private final MuxChannel channel;

    ChannelMessageStream(MuxChannel channel) {
      this.channel = channel;
    }

    @Override
    public void write(int b) {
      channel.send(new byte[] {(byte) b});
    }

    @Override
    public void write(byte[] b, int off, int len) {
      if (len <= 0) {
        return;
      }
      byte[] chunk = new byte[len];
      System.arraycopy(b, off, chunk, 0, len);
      channel.send(chunk);
    }
  }
}
