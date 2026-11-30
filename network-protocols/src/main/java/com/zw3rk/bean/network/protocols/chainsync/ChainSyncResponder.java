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
package com.zw3rk.bean.network.protocols.chainsync;

import static com.zw3rk.bean.network.protocols.OwnerCallbackFailure.owner;

import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.OwnerCallbackFailure;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.Responders;
import java.time.Duration;
import java.util.Optional;

/**
 * The shared ChainSync responder state machine, used by both the N2N {@link ChainSyncServer} and
 * the N2C {@code LocalChainSyncServer}. The agency mirror of {@link ChainSyncClient}: answer
 * findIntersect by positioning the peer's cursor, then answer each requestNext with a roll
 * forward/backward (or AwaitReply once the peer has caught up to our tip, holding the reply open
 * until the chain grows).
 *
 * <p>Per-peer state is just the cursor (the point the peer is synced to) and a one-shot "rollback
 * pending" flag: chain-sync requires that the first requestNext after a findIntersect rolls the
 * peer back to the intersection before any roll-forward.
 *
 * <p>The single point of variation between N2N and N2C is the {@link RollForwardPayload} — N2N
 * serves the header bytes directly (CBOR-in-CBOR wrapping handled by the codec), N2C wraps the
 * whole block in CBOR-in-CBOR. Both wait for the chain to grow <b>event-driven</b> via {@link
 * ChainReader#awaitNextHeader} (no polling); previously the N2C server re-implemented a 50ms poll
 * (the old S18 item). Run {@link #run} on its own (virtual) thread; it returns when the peer says
 * it is done or the channel closes.
 */
public final class ChainSyncResponder {

  private static final System.Logger LOG = System.getLogger(ChainSyncResponder.class.getName());

  /**
   * Maps a served header to the bytes carried in {@code MsgRollForward}: the raw header (N2N) or
   * the whole block, CBOR-in-CBOR wrapped (N2C).
   */
  @FunctionalInterface
  public interface RollForwardPayload {
    byte[] encode(ChainReader.ServedHeader header);
  }

  // While holding a reply open at the tip we block on the reader's tip-change event (no polling),
  // so a forged block rolls forward with ~zero added latency. This bounded timeout only caps how
  // soon we notice a peer disconnect between blocks — it does NOT add latency to the announce path.
  private static final Duration LIVENESS_RECHECK = Duration.ofSeconds(1);

  /**
   * Idle timeout while the peer holds agency (upstream {@code defaultChainSyncIdleTimeout = 3373},
   * {@code stateToLimit SingIdle}): a peer that owes us a request must speak within this window or
   * {@link #run} exits, letting the connection supervisor tear the unresponsive peer down.
   * Overridable via {@code -Dcardano.bean.chainsync.serverIdleTimeoutMillis}; {@code <= 0} means
   * untimed.
   *
   * <p>The deadline arms only once the peer has sent its first message (WB-FIX1): upstream runs
   * the N2N ChainSync server {@code StartOnDemand} — the server thread does not even start until
   * the first data arrives — and the N2C bundle carries no time limits at all, so a peer that
   * never speaks ChainSync (a submission-only client) must never arm this timer. Timing out an
   * idle-from-connect channel tore the whole shared Bearer [REDACTED] TxSubmission2 + KeepAlive
   * active (6-dense-4h / WB-16). A peer that engaged ChainSync and then goes silent still times
   * out, as upstream does.
   */
  public static final long DEFAULT_IDLE_TIMEOUT_MILLIS = 3_373_000L;

  /**
   * The effective idle timeout: the system property above, or {@link #DEFAULT_IDLE_TIMEOUT_MILLIS}.
   */
  static long defaultIdleTimeoutMillis() {
    Long override = Long.getLong("cardano.bean.chainsync.serverIdleTimeoutMillis");
    return override == null ? DEFAULT_IDLE_TIMEOUT_MILLIS : override;
  }

  /**
   * Milliseconds to nanoseconds, saturating (ZD149). The plain product wraps negative for an
   * override above ~9.2e12 ms, and a non-positive timeout means "untimed" to {@code
   * MuxChannel.receive}. A huge override therefore clamps to a very long (~146 years) but still
   * finite deadline; the clamp stays below {@code Long.MAX_VALUE} so {@code nanoTime() + timeout}
   * cannot overflow either. A non-positive input stays "untimed" (0).
   */
  static long millisToNanos(long millis) {
    if (millis <= 0) {
      return 0L;
    }
    long max = Long.MAX_VALUE / 2;
    return millis > max / 1_000_000L ? max : millis * 1_000_000L;
  }

  private final MuxChannel channel;
  private final ChainReader reader;
  private final RollForwardPayload payload;
  private final boolean answerInitialTipProbe;
  private final String peer; // the connection label, for attributing a violation
  private final ProtocolViolationLog violations;
  private final long idleTimeoutMillis;
  private Point cursor = Point.ORIGIN;
  private boolean rollbackPending;
  private boolean firstRequest = true;

  public ChainSyncResponder(MuxChannel channel, ChainReader reader, RollForwardPayload payload) {
    this(
        channel,
        reader,
        payload,
        false,
        "?",
        ProtocolViolationLog.shared(),
        defaultIdleTimeoutMillis());
  }

  /**
   * As above, optionally answering an initial, intersection-free tip probe on a non-archival reader
   * with a rollback to the current tip. This is only for LocalChainSync: cardano-api's {@code
   * getLocalChainTip} sends {@code MsgRequestNext} immediately, while an untrusted N2N peer must
   * still intersect explicitly before a non-genesis anchor can be trusted.
   */
  public ChainSyncResponder(
      MuxChannel channel,
      ChainReader reader,
      RollForwardPayload payload,
      boolean answerInitialTipProbe) {
    this(
        channel,
        reader,
        payload,
        answerInitialTipProbe,
        "?",
        ProtocolViolationLog.shared(),
        answerInitialTipProbe ? 0L : defaultIdleTimeoutMillis());
  }

  /**
   * As above, attributing any peer protocol violation to {@code peer} and routing it through {@code
   * violations} (so an adversarial peer's out-of-protocol / malformed ChainSync message is logged
   * with its identity and counted).
   */
  public ChainSyncResponder(
      MuxChannel channel,
      ChainReader reader,
      RollForwardPayload payload,
      String peer,
      ProtocolViolationLog violations) {
    this(channel, reader, payload, false, peer, violations, defaultIdleTimeoutMillis());
  }

  /**
   * As above, with an explicit agency idle timeout in milliseconds ({@code <= 0} means untimed:
   * block without a deadline).
   */
  public ChainSyncResponder(
      MuxChannel channel, ChainReader reader, RollForwardPayload payload, long idleTimeoutMillis) {
    this(channel, reader, payload, false, "?", ProtocolViolationLog.shared(), idleTimeoutMillis);
  }

  /**
   * As above, attributing any peer protocol violation to {@code peer} and routing it through {@code
   * violations}, with an explicit agency idle timeout in milliseconds ({@code <= 0} means untimed).
   */
  public ChainSyncResponder(
      MuxChannel channel,
      ChainReader reader,
      RollForwardPayload payload,
      String peer,
      ProtocolViolationLog violations,
      long idleTimeoutMillis) {
    this(channel, reader, payload, false, peer, violations, idleTimeoutMillis);
  }

  private ChainSyncResponder(
      MuxChannel channel,
      ChainReader reader,
      RollForwardPayload payload,
      boolean answerInitialTipProbe,
      String peer,
      ProtocolViolationLog violations,
      long idleTimeoutMillis) {
    this.channel = channel;
    this.reader = reader;
    this.payload = payload;
    this.answerInitialTipProbe = answerInitialTipProbe;
    this.peer = peer;
    this.violations = violations;
    this.idleTimeoutMillis = idleTimeoutMillis;
  }

  private volatile boolean endedCleanly;

  /** Whether the last {@link #run} ended on the peer's {@code MsgDone}. */
  public boolean endedCleanly() {
    return endedCleanly;
  }

  /** Serve requests until the peer is done or the channel closes. */
  public void run() {
    endedCleanly = false;
    // WB-FIX1: upstream StartOnDemand parity — the idle deadline arms only once the peer has sent
    // its first message. A submission-only peer never speaks ChainSync; timing out its
    // idle-from-connect channel would end this responder and collapse the shared bearer (MUX-W2)
    // while TxSubmission2 + KeepAlive are active. Restarting after ClientDone resets this, as
    // upstream re-arms the completed mini-protocol StartOnDemand — do not hoist it to a field.
    boolean engaged = false;
    try {
      while (true) {
        ChainSyncRequest request;
        if (idleTimeoutMillis > 0 && engaged) {
          try {
            request =
                channel.receive(ChainSync::decodeRequest, millisToNanos(idleTimeoutMillis));
          } catch (MuxException idle) {
            if (channel.isOpen()) {
              // OUR deadline fired on a live channel (not a peer disconnect): this responder is
              // ending a bearer the supervisor will tear down, so attribute it instead of
              // staying silent — names the peer, the protocol and the reason.
              LOG.log(
                  System.Logger.Level.WARNING,
                  "chain-sync: peer "
                      + peer
                      + " idle for "
                      + idleTimeoutMillis
                      + " ms with no request (chain-sync idle timeout); ending this responder —"
                      + " the connection supervisor will close the bearer.");
            }
            return;
          }
        } else {
          request = channel.receive(ChainSync::decodeRequest);
        }
        engaged = true;
        switch (request) {
          case ChainSyncRequest.ClientDone ignored -> {
            endedCleanly = true; // the peer's MsgDone: upstream restarts the responder
            return;
          }
          case ChainSyncRequest.FindIntersect find -> handleIntersect(find);
          case ChainSyncRequest.RequestNext ignored -> {
            if (!handleNext()) {
              // DIFF-1: the peer's cursor is un-serveable (off our chain, no rollback we can
              // offer). END the responder — MUX-W2 collapses the connection, forcing the peer to
              // reconnect and re-intersect, rather than wedging it in an unbounded MustReply park.
              return;
            }
          }
        }
      }
    } catch (MuxException disconnected) {
      // peer disconnected / channel closed (also a send after the peer left) — expected, quiet
    } catch (OwnerCallbackFailure ownerFailure) {
      // The owner capability (our chain store) failed. End this responder — we cannot serve
      // anything — but do not attribute it to the peer, and do NOT stay silent about it (N-MED-03:
      // this used to be a catch with a comment and nothing else, so a storage/disk failure surfaced
      // to the peer as a bare EOF and the operator got no alert).
      Throwable cause = ownerFailure.getCause();
      if (cause instanceof com.zw3rk.bean.network.protocols.OwnerEndsConnection) {
        return; // the owner decided to end the connection and reports it itself
      }
      // WS81 item 3: a storage failure is node-wide even on a peer's thread (upstream
      // consensusRethrowPolicy, Node/RethrowPolicy.hs:55-90): it halts the node.
      NodeFatal.failIfNodeWide("chain-sync server for " + peer, cause);
      LOG.log(
          System.Logger.Level.WARNING,
          "chain-sync: the chain store rejected a callback while serving "
              + peer
              + " — this is OUR fault, not the peer's ("
              + (cause == null ? ownerFailure.toString() : cause.toString())
              + "); ending this chain-sync responder.");
    } catch (RuntimeException violation) {
      // F1: a malformed / out-of-protocol message from the untrusted peer. End cleanly instead of
      // dying silently on a bare thread; the supervisor closes the mux on exit (MUX-W2). Attribute
      // the violation to the peer so it is logged + counted (and the peer de-peerable).
      Responders.endOnViolation(violations, peer, "chain-sync", violation);
    }
  }

  private void handleIntersect(ChainSyncRequest.FindIntersect find) {
    firstRequest = false;
    Point intersection = owner(() -> reader.findIntersect(find.points())).orElse(null);
    if (intersection == null) {
      channel.send(ChainSync.intersectNotFound(owner(reader::tip)));
      return;
    }
    cursor = intersection;
    rollbackPending = true; // the peer must be rolled back to the intersection first
    channel.send(ChainSync.intersectFound(intersection, owner(reader::tip)));
  }

  /**
   * Serve one RequestNext. Returns {@code true} to keep serving, or {@code false} to END the
   * responder (DIFF-1: the peer's cursor is un-serveable — off our chain with no rollback we can
   * offer — so parking would wedge it forever; ending collapses the mux and forces a reconnect).
   */
  private boolean handleNext() {
    boolean initialTipProbe = firstRequest;
    firstRequest = false;
    // Consumer observability (#48): record the peer's poll cadence on every RequestNext, before we
    // answer — covers the rollback request below (which serves no header) too. A no-op by default.
    owner(reader::onRequestNext);
    if (rollbackPending) {
      rollbackPending = false;
      channel.send(ChainSync.rollBackward(cursor, owner(reader::tip)));
      return true;
    }
    // Reorg detection: if our chain rolled back past the peer's cursor (a fork dropped the block it
    // was synced to), a RollBackward to the common ancestor must precede any further roll forward
    // (the ChainSync contract). nextHeader can't express this — it returns empty both at the tip
    // and
    // for an off-chain cursor — so rollbackPoint disambiguates. Empty for an append-only reader.
    Optional<Point> reorg = owner(() -> reader.rollbackPoint(cursor));
    if (reorg.isPresent()) {
      cursor = reorg.get();
      channel.send(ChainSync.rollBackward(cursor, owner(reader::tip)));
      return true;
    }
    // Looped only when a payload reports its header withdrawn (HeaderWithdrawn): the header was
    // never sent, so this same request is answered again from the chain as it now is. After an
    // AwaitReply the server is in MustReply and must not send a second one (awaitSent).
    boolean awaitSent = false;
    while (true) {
      ChainReader.ServedHeader header = owner(() -> reader.nextHeader(cursor)).orElse(null);
      if (header == null && awaitSent) {
        header = awaitNextHeader();
        if (header == null) {
          Optional<Point> parkedReorg =
              channel.isOpen() ? owner(() -> reader.rollbackPoint(cursor)) : Optional.empty();
          if (parkedReorg.isPresent()) {
            cursor = parkedReorg.get();
            channel.send(ChainSync.rollBackward(cursor, owner(reader::tip)));
            return true;
          }
          if (channel.isOpen() && !owner(() -> reader.servesCursor(cursor))) {
            owner(() -> reader.onUnserveableCursor(cursor));
          }
          return false;
        }
      }
      if (header == null) {
        // DIFF-1: an empty nextHeader is either AT OUR TIP (serveable — park) or UN-SERVEABLE (the
        // cursor is off our chain and rollbackPoint above gave us nothing to roll it back to: an
        // origin cursor on a non-archival window, or a cursor that fell off the back / was
        // re-anchored past). A ChainSync client never re-intersects mid-stream, so parking on an
        // un-serveable cursor wedges it forever. End instead — the mux collapse forces a reconnect.
        if (!owner(() -> reader.servesCursor(cursor))) {
          if (initialTipProbe && answerInitialTipProbe && cursor.isOrigin()) {
            // cardano-api's getLocalChainTip intentionally skips FindIntersect and accepts either a
            // RollForward or RollBackward solely to read the response's Tip. A strict,
            // snapshot-bootstrapped N2C reader cannot honestly stream the snapshot base as an
            // origin
            // successor; position this local tip-only client at the real tip instead of ending the
            // responder (which previously left cardano-cli parked forever).
            var tip = owner(reader::tip);
            cursor = tip.point();
            channel.send(ChainSync.rollBackward(cursor, tip));
            return true;
          }
          owner(() -> reader.onUnserveableCursor(cursor));
          return false;
        }
        // The peer has caught up to our tip. Enter MustReply: send AwaitReply, then hold the reply
        // open until our chain grows and roll forward. We keep agency here and must NOT loop back
        // to
        // receive — the client is already blocked waiting for our roll, so receiving would deadlock
        // both sides (review H-3). awaitNextHeader returns null on peer disconnect OR a reorg / a
        // re-anchor that dropped our cursor while we were parked.
        channel.send(ChainSync.awaitReply());
        awaitSent = true;
        header = awaitNextHeader();
        if (header == null) {
          // The wait ended without a header. Distinguish a reorg-while-parked (roll the peer back
          // and
          // keep serving) from an un-serveable cursor or a real disconnect (END — DIFF-1: the peer
          // is
          // now off our chain with no rollback we can offer, and cannot re-intersect mid-stream).
          Optional<Point> parkedReorg =
              channel.isOpen() ? owner(() -> reader.rollbackPoint(cursor)) : Optional.empty();
          if (parkedReorg.isPresent()) {
            cursor = parkedReorg.get();
            channel.send(ChainSync.rollBackward(cursor, owner(reader::tip)));
            return true;
          }
          if (channel.isOpen() && !owner(() -> reader.servesCursor(cursor))) {
            owner(() -> reader.onUnserveableCursor(cursor));
            // parked, then the tail dropped past our cursor
          }
          return false;
        }
      }
      ChainReader.ServedHeader servedHeader = header;
      Point previous = cursor;
      cursor = servedHeader.point();
      byte[] payloadBytes;
      try {
        payloadBytes = owner(() -> payload.encode(servedHeader));
      } catch (OwnerCallbackFailure failure) {
        if (!(failure.getCause()
            instanceof com.zw3rk.bean.network.protocols.HeaderWithdrawn)) {
          throw failure;
        }
        // The header left our chain while its payload was built, and was never sent. Answer the
        // request again: roll the peer back if its cursor left the chain too, else the next header.
        cursor = previous;
        Optional<Point> moved = owner(() -> reader.rollbackPoint(cursor));
        if (moved.isPresent()) {
          cursor = moved.get();
          channel.send(ChainSync.rollBackward(cursor, owner(reader::tip)));
          return true;
        }
        continue;
      }
      boolean blocking = awaitSent;
      owner(() -> reader.onServedForward(servedHeader.point(), blocking));
      channel.send(ChainSync.rollForward(payloadBytes, owner(reader::tip)));
      return true;
    }
  }

  /**
   * Block until a header past the cursor is available, or the channel closes — <b>event-driven</b>:
   * the reader wakes us the instant our chain grows (no polling), so we roll the new block forward
   * immediately. {@link #LIVENESS_RECHECK} only bounds how soon we re-check {@link
   * MuxChannel#isOpen} to notice a peer that disconnected while we were parked; it adds no latency
   * to the roll-forward.
   */
  private ChainReader.ServedHeader awaitNextHeader() {
    // Consumer observability (#48): the peer is now caught up to our tip and parked here waiting
    // for
    // our chain to grow — mark it "ready at our tip" for the wait's duration. onTipAvailable always
    // fires (header found OR peer disconnected) so the parked flag is cleared. No-op by default.
    owner(reader::onAwaitTip);
    try {
      while (channel.isOpen()) {
        // A reorg may have dropped our cursor while we were parked; bail so handleNext rolls the
        // peer back (awaitNextHeader would otherwise wait forever for a header past a vanished
        // cursor). Checked each LIVENESS_RECHECK tick — adds no latency to the roll-forward path.
        if (owner(() -> reader.rollbackPoint(cursor)).isPresent()) {
          return null;
        }
        // DIFF-1: a re-anchor may have dropped the whole tail PAST our cursor while we were parked
        // —
        // then rollbackPoint is also empty (nothing to roll back to) yet nextHeader will never
        // yield. Bail so handleNext ENDS the responder rather than parking forever for a header
        // past
        // a cursor that is no longer on our chain.
        if (!owner(() -> reader.servesCursor(cursor))) {
          return null;
        }
        Optional<ChainReader.ServedHeader> header =
            owner(() -> reader.awaitNextHeader(cursor, LIVENESS_RECHECK));
        if (header.isPresent()) {
          return header.get();
        }
      }
      return null;
    } finally {
      owner(reader::onTipAvailable);
    }
  }
}
