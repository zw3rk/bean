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
package com.zw3rk.bean.network.protocols.txsubmission2;

import static com.zw3rk.bean.network.protocols.OwnerCallbackFailure.owner;

import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.mux.Quarantine;
import com.zw3rk.bean.network.protocols.OwnerCallbackFailure;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.Responders;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.network.protocols.era.GenTxWire;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Responder side of TxSubmission2 — the tx <em>consumer</em>: we pull a peer's mempool into ours.
 * After awaiting the provider's {@link TxSubmission2Message.Init}, each round acknowledges the
 * previous batch (FIFO), requests a fresh window of txids, requests the full transactions for any
 * we do not already hold, and hands them to the {@link TxConsumer}.
 *
 * <p>Policy: process-then-acknowledge. Each round acknowledges the whole previous batch, so no more
 * than {@code MAX_UNACKED} txids are ever outstanding and every request is blocking (nothing
 * remains outstanding once the ack is applied). By default the loop is serial — each batch is fully
 * handled before the next request is sent, one batch costing two round-trips. With {@code
 * -Dcardano.bean.txsub2.ingest.pipeline} the body request and the acknowledging next-window request
 * go out in one flight instead, halving the wire wait per batch while producing the identical
 * message sequence — see {@link #pullPipelined}. The provider answers a blocking request with at
 * least one txid or {@link TxSubmission2Message.Done} — enforced, see {@link #checkOfferedTxIds};
 * on Done we return. Run {@link #run} on its own (virtual) thread.
 *
 * <p><b>The ingest path cannot wedge forever.</b> Every inbound wait is bounded — see {@link
 * IdlePolicy} for how a peer that legitimately has nothing is told apart from a session that has
 * died, and {@link TxIngestActivity} for the per-connection idle-age gauge that makes a recurrence
 * visible. This is the fix for the 2026-08-05 mainnet incident, in which the unbounded receives
 * here left the producer's mempool blank for 50.5 h.
 */
public final class TxSubmission2Server implements Responders.Restartable {

  private static final System.Logger LOG = System.getLogger(TxSubmission2Server.class.getName());

  /**
   * Maximum unacknowledged txids in flight — matches cardano-node's {@code txSubmissionMaxUnacked}.
   */
  public static final int MAX_UNACKED = 10;

  /**
   * Every {@code MsgRequestTxIds} this responder sends is blocking: in both modes the request
   * acknowledges the <em>entire</em> previous announce, so the provider's unacked window is empty
   * once the ack is applied — and a non-blocking request with an empty window is itself a protocol
   * error. Named, rather than inlined as {@code true}, because the rules a reply must satisfy
   * depend on this flag: see {@link #checkOfferedTxIds}.
   */
  private static final boolean BLOCKING_REQUESTS = true;

  /**
   * Opt-in consumer pipelining ({@code -Dcardano.bean.txsub2.ingest.pipeline}) — see {@link
   * #pullPipelined}. Default off: the serial process-then-acknowledge loop, byte-identical to the
   * pre-flag behaviour, so a live producer can roll the change back without a rebuild.
   */
  private static final boolean PIPELINE_DEFAULT =
      Boolean.getBoolean("cardano.bean.txsub2.ingest.pipeline");

  /**
   * The idle-deadline policy for one tx-ingest session. All values are nanoseconds.
   *
   * <p><b>Why this is not one timeout.</b> TxSubmission2 legitimately blocks. A blocking {@code
   * MsgRequestTxIds} against a peer whose mempool is empty waits indefinitely <em>by design</em> —
   * ouroboros-network gives that very state {@code waitForever} in its {@code ProtocolTimeLimits},
   * and there is no in-protocol probe available to us: once we have sent a blocking request the
   * peer holds agency, and a non-blocking request with an empty unacked window is itself a protocol
   * error ({@code ProtocolErrorRequestNonBlocking}). So a bare elapsed-time timeout cannot tell
   * "this peer correctly has nothing" from "this session is dead", and would collapse healthy
   * bearers on a quiet network. The two legs are therefore bounded differently:
   *
   * <ul>
   *   <li>{@link #responseNanos} bounds a reply the peer <b>already owes us</b> — it just
   *       advertised these txids, so it holds the bodies. Upstream bounds this state too ({@code
   *       shortWait}); a breach is a peer fault and ends the session outright.
   *   <li>{@link #peerRelativeIdleNanos} bounds the <b>legitimately blocking</b> leg, but only
   *       together with positive evidence that the silence is anomalous: another live tx-ingest
   *       session was fed inside the very window we have been silent for ({@link
   *       TxIngestActivity.Session#anotherSessionFedWithin(long)}). On a quiet network no session
   *       is fed, so this never fires and a quiet network costs nothing.
   *   <li>{@link #hardIdleNanos} is the last-resort backstop for the case the peer-relative rule
   *       cannot see: every session silent at once (or only one peer configured). It fires only for
   *       the idlest session, and at most once per {@code hardIdleNanos} process-wide ({@link
   *       TxIngestActivity.Session#claimHardBackstop(long)}), so peers are recovered one at a time
   *       and a producer never loses every bearer together.
   *   <li>{@link #pollNanos} is only the slice length the blocking wait is re-armed in; it is not a
   *       deadline. A slice that expires with no verdict simply waits again — the partially
   *       buffered message is untouched by a timed-out {@code receive}, so re-arming is free.
   * </ul>
   */
  public record IdlePolicy(
      long responseNanos, long peerRelativeIdleNanos, long hardIdleNanos, long pollNanos) {

    /**
     * BEAN-ADR-20260817-15. The "a non-positive value disables that bound" convention holds for the
     * three deadlines and must NOT be extended to {@link #pollNanos}, which is not a bound: {@code
     * MuxChannel.receive(decoder, timeoutNanos)} treats a non-positive timeout as "no deadline" and
     * delegates to the original unbounded park. A zero poll slice therefore does not make the
     * responder poll less — it makes {@link #awaitPeer} block forever, so {@link #deadIngest} is
     * never consulted and <em>all three</em> deadlines are disabled at once. An operator setting
     * {@code -Dcardano.bean.txsub2.ingest.poll.seconds=0} to reduce wakeups would reproduce the
     * 2026-08-05 wedge exactly. There is no valid policy with a non-positive slice, so the record
     * refuses to hold one. {@link #responseNanos} is bounded by the same argument, so it is not
     * switchable either: a non-positive value is read through {@link #effectiveResponseNanos()}.
     */
    public IdlePolicy {
      if (pollNanos <= 0) {
        throw new IllegalArgumentException(
            "pollNanos must be positive (got "
                + pollNanos
                + "): it is the slice the blocking wait is re-armed in, not a deadline, and a"
                + " non-positive value restores the unbounded receive that left the mainnet"
                + " producer's mempool blank for 50.5 h. Set"
                + " -Dcardano.bean.txsub2.ingest.poll.seconds to a positive number of seconds.");
      }
    }

    /**
     * The bound the owed-reply waits actually use (ZD52). {@code MuxChannel.receive(decoder, t)}
     * treats {@code t <= 0} as "no deadline", so passing a non-positive {@link #responseNanos} on
     * would turn the bounded MsgReplyTxs wait into the unbounded park behind the 50.5 h ingest
     * wedge. A non-positive configured value therefore means "use the default", never "disabled";
     * upstream bounds this state too ({@code shortWait}).
     */
    public long effectiveResponseNanos() {
      return responseNanos > 0 ? responseNanos : DEFAULT_RESPONSE_NANOS;
    }

    /** A peer that advertised txids must deliver the bodies within this long. */
    public static final long DEFAULT_RESPONSE_NANOS = 60L * 1_000_000_000L;

    /** Silence this long, while another peer is being fed, means this session is dead. */
    public static final long DEFAULT_PEER_RELATIVE_IDLE_NANOS = 10L * 60 * 1_000_000_000L;

    /**
     * Silence this long ends the idlest session even when every peer is equally silent — the case
     * the peer-relative rule is blind to. Two hours is chosen against the producer's stake, not
     * against network politeness: a 5-day epoch offers one elected slot, so a wedge that outlives
     * it costs an empty forged block with no second chance. Because only the idlest session acts,
     * and only one conviction is allowed per this same window across the whole process, the worst
     * case on a genuinely transaction-free network is one redial every two hours; on mainnet, which
     * is never silent for two hours, it never fires at all.
     */
    public static final long DEFAULT_HARD_IDLE_NANOS = 2L * 3600 * 1_000_000_000L;

    /** How often an idle blocking wait re-checks the verdict (and refreshes the gauge). */
    public static final long DEFAULT_POLL_NANOS = 30L * 1_000_000_000L;

    /**
     * The production policy, each value overridable with a {@code
     * -Dcardano.bean.txsub2.ingest.<name>.seconds} system property so a live producer can retune
     * without a rebuild. A non-positive value disables that bound — for the two idle deadlines
     * only; {@code response} falls back to its default and {@code poll} is rejected outright (see
     * the compact constructor).
     */
    public static IdlePolicy defaults() {
      return new IdlePolicy(
          seconds("response", DEFAULT_RESPONSE_NANOS),
          seconds("peerIdle", DEFAULT_PEER_RELATIVE_IDLE_NANOS),
          seconds("hardIdle", DEFAULT_HARD_IDLE_NANOS),
          seconds("poll", DEFAULT_POLL_NANOS));
    }

    /**
     * The forensic-capture policy: a live poll slice, and every idle verdict disabled —
     * BEAN-ADR-20260817-16. A capture session exists to RECORD what a peer sends, so it must never
     * conclude that a peer sending nothing is a fault; the standing directive is to capture all
     * traffic and flag, never to terminate. Inheriting {@link #defaults()} meant a capture session
     * on a peer that had pushed transactions and then went quiet tore its own capture responder
     * down after ten minutes.
     *
     * <p>{@link #responseNanos} is deliberately kept. It bounds only a reply the peer already owes
     * us, having just advertised those txids; disabling it would restore an unbounded park (see the
     * compact constructor above for why that is never a good default here). A breach ends the
     * capture session with a named, logged reason instead of parking it silently for hours.
     */
    public static IdlePolicy observeOnly() {
      return new IdlePolicy(DEFAULT_RESPONSE_NANOS, 0L, 0L, DEFAULT_POLL_NANOS);
    }

    private static long seconds(String name, long fallbackNanos) {
      Long override = Long.getLong("cardano.bean.txsub2.ingest." + name + ".seconds");
      return override == null ? fallbackNanos : override * 1_000_000_000L;
    }
  }

  private final MuxChannel channel;
  private final TxConsumer consumer;
  private final String peer; // the connection label, for attributing a violation
  private final ProtocolViolationLog violations;
  private final TxIngestActivity activity;
  private final IdlePolicy policy;

  /**
   * What to do when the ingest session is judged dead. Default: nothing but end this responder.
   *
   * <p>BEAN-ADR-20260817-01. This used to be an unconditional {@code channel.mux().close()} inside
   * the catch, which is not scoped to one mini-protocol: {@code Mux.close()} does {@code
   * egress.shutdown()}, {@code bearer.close()} and closes every channel. That silently overrode the
   * contract its own caller still documents at {@code RelayServer:764-766} — "must drop only this
   * mini-protocol, never the block diffusion (ChainSync/BlockFetch) multiplexed on the same bearer"
   * — and {@code startNonFatalResponder} deliberately contains no {@code mux.close()}.
   *
   * <p>Worse on OUTBOUND links: {@code N2nResponders} runs this bundle on connections we dialled,
   * over the same mux as our own {@code ChainSyncClient} and {@code BlockFetchClient}, so a
   * tx-ingest verdict destroyed our follow of that peer AND that peer's ability to pull our forged
   * blocks. The log line even claimed "so the peer redials" — false when we are the dialler.
   *
   * <p>So the responder no longer decides. Only a call site that knows the connection's role can
   * choose to collapse a bearer, and it opts in explicitly.
   */
  private final Runnable onDead;

  /** Whether {@link #pull} runs the pipelined loop — see {@link #pullPipelined}. */
  private final boolean pipeline;

  /**
   * The inbound logic: {@link TxSubmissionLogicVersion#V1} is this class's own loops, {@link
   * TxSubmissionLogicVersion#V2} is {@link TxSubmission2InboundV2}. Read from {@link
   * TxInboundLogic#installed()} by every constructor but the last.
   */
  private final TxInboundLogic inbound;

  public TxSubmission2Server(MuxChannel channel, TxConsumer consumer) {
    this(channel, consumer, "?", ProtocolViolationLog.shared());
  }

  /**
   * As above, attributing any peer protocol violation to {@code peer} and routing it through {@code
   * violations} — the N2N-5 over-window / over-reply / wrong-type cases, and any malformed message,
   * are logged with the peer's identity and counted (so the peer is de-peerable).
   */
  public TxSubmission2Server(
      MuxChannel channel, TxConsumer consumer, String peer, ProtocolViolationLog violations) {
    this(channel, consumer, peer, violations, TxIngestActivity.shared(), IdlePolicy.defaults());
  }

  /**
   * As the four-argument form, with an explicit {@code onDead} action (BEAN-AR-20260818-17).
   *
   * <p>This exists because the {@code onDead} overload below also takes the ingest-registry and
   * idle-policy TEST seams, so wiring the owner's decision in production meant restating two
   * defaults at every call site — which is why both production sites had quietly resolved to the
   * no-op form instead, leaving the documented "the owner decides" wired to nobody.
   */
  public TxSubmission2Server(
      MuxChannel channel,
      TxConsumer consumer,
      String peer,
      ProtocolViolationLog violations,
      Runnable onDead) {
    this(
        channel,
        consumer,
        peer,
        violations,
        TxIngestActivity.shared(),
        IdlePolicy.defaults(),
        onDead);
  }

  /**
   * As above with an explicit ingest-activity registry and idle policy — the test seam for the
   * ingest-wedge regression (it needs a private registry and sub-second deadlines). Production goes
   * through the four-argument form, which uses {@link TxIngestActivity#shared()} and {@link
   * IdlePolicy#defaults()}; no call site needs to be wired for the deadline to apply.
   */
  public TxSubmission2Server(
      MuxChannel channel,
      TxConsumer consumer,
      String peer,
      ProtocolViolationLog violations,
      TxIngestActivity activity,
      IdlePolicy policy) {
    this(channel, consumer, peer, violations, activity, policy, () -> {});
  }

  /**
   * As above with an explicit {@code onDead} action, run when the ingest session is judged dead.
   *
   * <p>Only the owner of the bearer may choose to collapse it — see {@link #onDead}. Every existing
   * call site resolves to the no-op form, which ends this responder and leaves ChainSync/BlockFetch
   * on the same mux untouched.
   */
  public TxSubmission2Server(
      MuxChannel channel,
      TxConsumer consumer,
      String peer,
      ProtocolViolationLog violations,
      TxIngestActivity activity,
      IdlePolicy policy,
      Runnable onDead) {
    this(channel, consumer, peer, violations, activity, policy, onDead, PIPELINE_DEFAULT);
  }

  /**
   * As above with an explicit pipelining choice — the test seam for {@link #pullPipelined}.
   * Production resolves the flag from {@code -Dcardano.bean.txsub2.ingest.pipeline} (default off,
   * the serial loop) through the chained constructors.
   */
  public TxSubmission2Server(
      MuxChannel channel,
      TxConsumer consumer,
      String peer,
      ProtocolViolationLog violations,
      TxIngestActivity activity,
      IdlePolicy policy,
      Runnable onDead,
      boolean pipeline) {
    this(
        channel,
        consumer,
        peer,
        violations,
        activity,
        policy,
        onDead,
        pipeline,
        TxInboundLogic.installed());
  }

  /**
   * As above with an explicit inbound logic — the test seam for {@link TxSubmission2InboundV2}.
   * Production resolves it from {@link TxInboundLogic#installed()}, which the boot sets from the
   * node config's {@code TxSubmissionLogicVersion}.
   */
  public TxSubmission2Server(
      MuxChannel channel,
      TxConsumer consumer,
      String peer,
      ProtocolViolationLog violations,
      TxIngestActivity activity,
      IdlePolicy policy,
      Runnable onDead,
      boolean pipeline,
      TxInboundLogic inbound) {
    this.channel = channel;
    this.consumer = consumer;
    this.peer = peer;
    this.violations = violations;
    this.activity = activity;
    this.policy = policy;
    this.onDead = java.util.Objects.requireNonNull(onDead, "onDead");
    this.pipeline = pipeline;
    this.inbound = java.util.Objects.requireNonNull(inbound, "inbound");
  }

  private volatile boolean endedCleanly;

  /**
   * Whether the last {@link #run} ended on the peer's {@code MsgDone} with the bearer still up —
   * the provider left (e.g. it demoted us hot→warm) and may re-initiate with a new {@code MsgInit}.
   */
  @Override
  public boolean endedCleanly() {
    return endedCleanly;
  }

  /**
   * Pull the peer's transactions until it is done, the channel closes, or the session goes dead.
   */
  @Override
  public void run() {
    endedCleanly = false;
    // The session keeps the full peer identity (with the ephemeral port) for the operator log and
    // for violation attribution, but is EXPORTED under stableLabel: a metric label that is unique
    // per accepted connection mints a new time series on every redial, so cardinality grows without
    // bound and nothing is continuous across the reconnect (BEAN-ADR-20260817-22). Only an ACCEPTED
    // connection's port is dropped — a dialled peer's port is its listener, hence which network.
    try (TxIngestActivity.Session session =
        activity.open(peer, TxIngestActivity.stableLabel(peer))) {
      pull(session);
      // pull returns normally only on the provider's MsgDone or a closed channel.
      endedCleanly = channel.isOpen();
    } catch (MuxException disconnected) {
      // peer disconnected / channel closed — expected, quiet
    } catch (IngestWedged wedged) {
      // The tx-ingest session is dead and cannot be revived in-protocol: the peer holds agency and
      // we may not send, so there is no message that restarts the conversation. The ONLY recovery
      // is to collapse the bearer and let the peer redial — which is exactly (but 55 hours sooner
      // than) what ended the 2026-08-05 incident, when relay-3's own TCP reset finally released a
      // tx.r that had been silent 55.46 h and the first mempool INSERT in 50.5 h landed 12 s later.
      //
      // This is deliberately NOT the peer-violation path. A bad tx from an untrusted peer must cost
      // at most this mini-protocol (RelayServer runs us as a non-fatal responder for that reason),
      // because the same bearer carries block diffusion.
      //
      // BEAN-ADR-20260817-01: we no longer collapse the bearer ourselves. Ingest on this session is
      // gone either way, but the same mux carries ChainSync/BlockFetch — on an outbound link, our
      // own block egress — and this responder cannot know the connection's role. The owner decides,
      // via onDead; the default is to end only this responder.
      LOG.log(
          System.Logger.Level.WARNING,
          "tx-submission2: ingest session with "
              + peer
              + " is dead ("
              + wedged.getMessage()
              + "); ending the tx-submission2 responder (block diffusion on this bearer is"
              + " unaffected)");
      onDead.run();
    } catch (OwnerCallbackFailure ownerFailure) {
      // The owner capability (our mempool) failed. End this responder — we cannot admit anything —
      // but do not attribute it to the peer, and do NOT stay silent about it.
      //
      // BEAN-AR2-20260818-14: this used to be a catch with a comment and nothing else. The fault is
      // ours and it is not per-peer, so a persistent one (the mempool bug class) ends ingest on
      // every peer in turn as each next batch reaches the callback — the node stops taking
      // transactions entirely, and the only trace was the session gauge quietly draining. That is
      // exactly the "nothing on the node said so" shape of the 50.5 h incident this file exists to
      // prevent. One line, named as OUR fault, is what makes it diagnosable.
      Throwable cause = ownerFailure.getCause();
      LOG.log(
          System.Logger.Level.WARNING,
          "tx-submission2: the ingest sink rejected a callback while serving "
              + peer
              + " — this is OUR fault, not the peer's ("
              + (cause == null ? ownerFailure.toString() : cause.toString())
              + "); ending this tx-submission2 responder. A recurring one stops ingest on every"
              + " peer.");
    } catch (RuntimeException violation) {
      // F1: a malformed message, or a window-violation we raised against the untrusted peer (the
      // N2N-5 over-window / over-reply / wrong-type cases) — end cleanly, instead of dying on a
      // bare
      // virtual thread with no uncaught-exception handler. Attribute the violation to the peer so
      // it
      // is logged + counted (peer de-peerable).
      Responders.endOnViolation(violations, peer, "tx-submission2", violation);
      // OWNER 2026-12-18: a peer's tx-submission2 protocol violation (an undecodable or malformed
      // body, a reply out of protocol) closes the whole connection, as upstream does: the codec or
      // protocol error ends the mini-protocol thread and that ends the mux (ouroboros-network
      // TxSubmission2/Codec.hs, Network/Mux.hs, RethrowPolicy.hs). The peer side redials and
      // tx-submission2 starts afresh. Ending only this responder (BEAN-ADR-20260817-01's
      // isolation) left nothing that restarts it: 2026-12-16 one bad tx on each relay backhaul
      // link silenced the producer's only tx feed for 31 h while the links kept serving blocks.
      // The producer's backhaul loop (RelayUpstreamClient) and the follower redial a closed link.
      // Not on this path: a well-formed tx the mempool refuses (a consumer verdict, no exception),
      // our own fault (OwnerCallbackFailure, or a non-peer RuntimeException here), and a quiet
      // session (IngestWedged, which onDead owns).
      if (Responders.isPeerFault(violation)) {
        LOG.log(
            System.Logger.Level.WARNING,
            "tx-submission2: protocol violation by "
                + peer
                + " ("
                + (violation.getMessage() != null ? violation.getMessage() : violation.toString())
                + "); closing the connection so the peer side redials and tx-submission2"
                + " restarts");
        channel.mux().closeOnViolation();
      }
    }
  }

  /**
   * Wait for a message the peer may <em>legitimately</em> take forever to send (MsgInit, and the
   * reply to a blocking MsgRequestTxIds), in {@link IdlePolicy#pollNanos()} slices. A slice that
   * expires is not a verdict: the wait is simply re-armed — a timed-out {@code receive} consumes
   * nothing, so the partially buffered message survives — until {@link #deadIngest} says the
   * session is dead, or the channel really closes.
   */
  private TxSubmission2Message awaitPeer(TxIngestActivity.Session session, String expected) {
    long waitingSinceNanos = System.nanoTime();
    while (true) {
      try {
        return channel.receive(TxSubmission2::decode, policy.pollNanos());
      } catch (MuxException nothingYet) {
        if (!channel.isOpen()) {
          throw nothingYet; // a real disconnect, not a slice expiry
        }
        // Judge the PEER, never ourselves. The verdict uses the SHORTER of "how long the peer has
        // been silent" and "how long we have actually been listening", because the session's idle
        // clock also runs while we are busy in the consumer callback — and a peer must not be
        // convicted for a stretch in which we were not even waiting for it to speak.
        long idleNanos = Math.min(session.idleNanos(), System.nanoTime() - waitingSinceNanos);
        if (deadIngest(session, idleNanos)) {
          throw new IngestWedged("no " + expected + " for " + idleNanos / 1_000_000_000L + "s");
        }
      }
    }
  }

  /**
   * Whether this session's silence is anomalous rather than a quiet network — see {@link
   * IdlePolicy}. The peer-relative rule is the one that fires in practice; the hard backstop covers
   * the case where every session is silent at once, and only for the idlest of them.
   */
  private boolean deadIngest(TxIngestActivity.Session session, long idleNanos) {
    // BEAN-ADR-20260817-02/-03: a session that has NEVER been fed is not wedged, it is unused. A
    // bean relay accepting our dial sends no MsgInit at all (RelayServer constructs no
    // TxSubmission2Client), so "silent since the socket opened" is its steady state, not a fault.
    // Convicting it fired every peerRelativeIdleNanos forever — 216 collapses observed on the
    // darwin-2 Leios producer, 105 of them on OUTBOUND links, i.e. on our own block-egress path,
    // against the very peers we were adopting blocks from. Only a previously-fed session that went
    // silent can be wedged; that is the relay-3 shape this feature was written for.
    if (!session.everFed()) {
      return false;
    }
    // BEAN-AR2-20260818-13: claimPeerRelativeConviction LAST. The two tests before it are true
    // simultaneously for every ever-fed quiet session the moment any one peer delivers — the
    // trigger
    // is a statement about the network, not about this peer — so without a process-wide claim a
    // single peer trickling valid transactions convicted every quiet session inside one poll slice.
    // On an inbound link that is permanent: the responder ends, the bearer survives, and a stock
    // peer that dialled us never re-initiates its provider role. Claiming last means a session that
    // was never going to be convicted does not spend the window.
    if (policy.peerRelativeIdleNanos() > 0
        && idleNanos >= policy.peerRelativeIdleNanos()
        && session.anotherSessionFedWithin(policy.peerRelativeIdleNanos())
        && session.claimPeerRelativeConviction(policy.peerRelativeIdleNanos())) {
      return true;
    }
    // BEAN-ADR-20260817-03: claimHardBackstop, not isMostIdle. The idlest-only rule cannot stagger
    // anything by itself, because run()'s try-with-resources deregisters the convicted session
    // before the verdict is even handled — which promotes the next-idlest immediately. The claim
    // adds the process-wide rate limit that makes "one peer at a time" true.
    return policy.hardIdleNanos() > 0
        && idleNanos >= policy.hardIdleNanos()
        && session.claimHardBackstop(policy.hardIdleNanos());
  }

  /**
   * Validate a {@code MsgReplyTxIds} against the request it answers, before any of it counts as
   * ingest liveness.
   *
   * <p><b>Over-window</b> (N2N-5) has always been rejected: without it the provider can hand us up
   * to ~hundreds of thousands of txids in one round (bounded only by the 16 MiB mux message),
   * forcing unbounded per-round fetch and validation work.
   *
   * <p><b>Empty in reply to a blocking request</b> is rejected too — BEAN-ADR-20260817-04. This
   * class's contract already states that the provider answers a blocking request with at least one
   * txid or {@code MsgDone}, so an empty answer is outside the protocol; and it was the single
   * input that defeated the whole anti-wedge design. {@code noteOffer} refreshed the session's
   * liveness clock on any answer, so a peer could reply {@code ReplyTxIds([])} forever: one
   * round-trip per iteration with no backoff, zero transactions ingested, and an idle gauge reading
   * healthy — the exact 50.5 h outcome this file exists to prevent, reached through the mechanism
   * meant to detect it. It also poisoned the cross-session discriminator: that refreshed clock is
   * the evidence {@link TxIngestActivity.Session#anotherSessionFedWithin(long)} reads, so one
   * empty-spinning peer made every genuinely quiet, healthy session look convictable.
   *
   * <p>An empty reply to a <b>non-blocking</b> request stays legal — the peer has nothing new and
   * is not obliged to wait for any — it is simply not counted as ingest liveness.
   *
   * <p>Both cases are peer faults, so both are {@link ProtocolException}: logged with the peer's
   * identity and counted, exactly as the over-window case already was.
   */
  /**
   * CN120: the V1 inbound's typed faults, mirroring the reference's {@code
   * ProtocolErrorTxIdsNotRequested} (Inbound/V1.hs:309). Still {@link ProtocolException}s, so every
   * existing catch and message is unchanged.
   */
  public static final class TxIdsNotRequestedException extends ProtocolException {
    private static final long serialVersionUID = 1L;

    TxIdsNotRequestedException(String message) {
      super(message);
    }
  }

  /** CN120: mirrors the reference's {@code ProtocolErrorTxNotRequested} (Inbound/V1.hs:339). */
  public static final class TxNotRequestedException extends ProtocolException {
    private static final long serialVersionUID = 1L;

    TxNotRequestedException(String message) {
      super(message);
    }
  }

  static void checkOfferedTxIds(boolean blocking, int txIdCount) {
    checkOfferedTxIds(blocking, txIdCount, MAX_UNACKED);
  }

  /** AD120: as above, against an explicit window (the V2 request size can exceed the V1 10). */
  static void checkOfferedTxIds(boolean blocking, int txIdCount, int window) {
    if (txIdCount > window) {
      throw new TxIdsNotRequestedException(
          "provider replied with "
              + txIdCount
              + " txids, exceeding the requested window "
              + window);
    }
    if (blocking && txIdCount == 0) {
      throw new TxIdsNotRequestedException(
          "provider answered a blocking MsgRequestTxIds with an empty MsgReplyTxIds; a blocking"
              + " request must be answered with at least one txid, or MsgDone");
    }
  }

  private void pull(TxIngestActivity.Session session) {
    TxSubmission2Message init = awaitPeer(session, "MsgInit");
    if (!(init instanceof TxSubmission2Message.Init)) {
      throw new ProtocolException(
          "expected TxSubmission2 MsgInit, got " + init.getClass().getSimpleName());
    }
    // V2 identifies every body by its recomputed txid, so a consumer that waives the binding (a
    // forensic capture, which must record undecodable bodies) keeps the V1 loop.
    if (inbound.version() == TxSubmissionLogicVersion.V2
        && owner(consumer::enforceReturnedTxBinding)) {
      new TxSubmission2InboundV2(this, inbound).pull(session);
      return;
    }
    if (pipeline) {
      pullPipelined(session);
    } else {
      pullSerial(session);
    }
  }

  /** The default process-then-acknowledge loop — see the class contract. */
  private void pullSerial(TxIngestActivity.Session session) {
    int ackNext = 0; // txids announced last round, acknowledged on the next request
    while (true) {
      // Acknowledge last round's batch (already processed), then request a fresh window. With
      // everything acked, nothing is outstanding, so the request is blocking.
      channel.send(
          TxSubmission2.encode(
              new TxSubmission2Message.RequestTxIds(BLOCKING_REQUESTS, ackNext, MAX_UNACKED)));
      ackNext = 0;

      TxSubmission2Message.ReplyTxIds ids = awaitOffer(session);
      if (ids == null) {
        return; // MsgDone
      }
      List<TxSubmission2Message.TxIdAndSize> toRequest = unknownIds(ids.txIds());
      if (!toRequest.isEmpty()) {
        channel.send(
            TxSubmission2.encode(
                new TxSubmission2Message.RequestTxs(
                    toRequest.stream().map(TxSubmission2Message.TxIdAndSize::txId).toList(),
                    toRequest.stream().map(TxSubmission2Message.TxIdAndSize::era).toList())));
        awaitAndDeliverBodies(toRequest);
      }
      ackNext = ids.txIds().size(); // acknowledge this batch next round
    }
  }

  /**
   * The opt-in pipelined loop ({@code -Dcardano.bean.txsub2.ingest.pipeline}): the body request for
   * the last announce and the acknowledging request for the next window go out in ONE flight, and
   * both replies are collected in order.
   *
   * <p><b>Why.</b> Measured on the live magic-164 flood (2026-08-29, 15 concurrently fed sessions):
   * a serial round is ~107 ms of which &le;10 ms is bean-side work — mempool admission itself
   * streams at ~0.4 ms/tx — so ~95% of every round is wire wait, and the per-session ingest ceiling
   * is {@code MAX_UNACKED / (2·RTT)}. Pipelining removes one of the two round-trips: {@code
   * MAX_UNACKED / RTT}, and the admit work of a batch overlaps the provider preparing the next
   * announce instead of extending the round.
   *
   * <p><b>Why it is safe.</b> The provider receives <em>exactly the message sequence the serial
   * loop produces</em>: … ReplyTxIds(batch k) → RequestTxs(k's unknowns) → RequestTxIds(ack k) → …
   * — fetch-before-ack, the ack always emptying the window so the request stays legally blocking.
   * Only the SEND TIME differs (we no longer wait for ReplyTxs in between), and the bearer is a TCP
   * stream, so a provider that processes messages in order cannot distinguish the two consumers.
   * Verified against ouroboros-network (4b3ab76): {@code recvMsgRequestTxs} requires requested ids
   * to still be unacknowledged (fetch-before-ack is mandatory — and preserved), the window rule is
   * {@code unacked − ack + req ≤ maxUnacked} (10; our ack always empties it), and upstream's own
   * {@code txSubmissionProtocolLimits} states the consumer "can pipeline both 'MsgRequestTxIds' and
   * 'MsgRequestTx'" — its ingress queue is sized for exactly this. bean's own provider ({@code
   * TxSubmission2Client}) holds announced entries until they are acked, so the early ack cannot
   * un-serve a pipelined fetch there either.
   *
   * <p>{@code MAX_UNACKED} itself is NOT raised: upstream's provider throws {@code
   * ProtocolErrorRequestedTooManyTxids} past its {@code maxUnacknowledgedTxIds = 10}, so a larger
   * window would tear the session down against every stock peer.
   *
   * <p>Everything else is the serial leg, shared: the D1 subsequence rule and verify-before-deliver
   * atomicity ({@link #awaitAndDeliverBodies}), {@link #checkOfferedTxIds}, and the {@link
   * IdlePolicy} bounded waits ({@code responseNanos} for the owed bodies, the polled {@link
   * #awaitPeer} for the legitimately open-ended announce).
   */
  private void pullPipelined(TxIngestActivity.Session session) {
    // The batch announced by the last ReplyTxIds; its unknowns are fetched — and the WHOLE batch
    // acknowledged — by the next flight. Empty only before the first announce.
    List<TxSubmission2Message.TxIdAndSize> announced = List.of();
    while (true) {
      List<TxSubmission2Message.TxIdAndSize> toRequest = unknownIds(announced);
      if (!toRequest.isEmpty()) {
        channel.send(
            TxSubmission2.encode(
                new TxSubmission2Message.RequestTxs(
                    toRequest.stream().map(TxSubmission2Message.TxIdAndSize::txId).toList(),
                    toRequest.stream().map(TxSubmission2Message.TxIdAndSize::era).toList())));
      }
      channel.send(
          TxSubmission2.encode(
              new TxSubmission2Message.RequestTxIds(
                  BLOCKING_REQUESTS, announced.size(), MAX_UNACKED)));
      if (!toRequest.isEmpty()) {
        // Replies arrive in request order: the owed bodies first, then the (possibly open-ended)
        // next announce.
        awaitAndDeliverBodies(toRequest);
      }
      TxSubmission2Message.ReplyTxIds ids = awaitOffer(session);
      if (ids == null) {
        return; // MsgDone
      }
      announced = ids.txIds();
    }
  }

  /**
   * Await the answer to a blocking {@code MsgRequestTxIds}: the polled, idle-policed wait ({@link
   * #awaitPeer} — the peer may legitimately hold it open forever), then the N2N-5 over-window and
   * BEAN-ADR-20260817-04 empty-blocking-reply checks, both peer faults that must be caught before
   * the reply is treated as ingest. Returns {@code null} on {@code MsgDone}.
   */
  private TxSubmission2Message.ReplyTxIds awaitOffer(TxIngestActivity.Session session) {
    return awaitOffer(session, MAX_UNACKED, false);
  }

  /**
   * {@link #awaitOffer(TxIngestActivity.Session)} for a request of {@code requested} txids. With
   * {@code v2}, more than that is upstream's {@code ProtocolErrorTxIdsNotRequested} ({@code
   * Inbound/V2.hs:362-363}), checked before the V1 window and empty-reply rules.
   */
  TxSubmission2Message.ReplyTxIds awaitOffer(
      TxIngestActivity.Session session, int requested, boolean v2) {
    TxSubmission2Message reply = awaitPeer(session, "MsgReplyTxIds");
    if (reply instanceof TxSubmission2Message.Done) {
      return null;
    }
    if (!(reply instanceof TxSubmission2Message.ReplyTxIds ids)) {
      throw new ProtocolException(
          "expected TxSubmission2 MsgReplyTxIds, got " + reply.getClass().getSimpleName());
    }
    if (v2 && ids.txIds().size() > requested) {
      throw new TxSubmissionV2ProtocolError(
          TxSubmissionV2ProtocolError.Kind.TX_IDS_NOT_REQUESTED,
          ids.txIds().size() + " txids for " + requested + " requested");
    }
    checkOfferedTxIds(BLOCKING_REQUESTS, ids.txIds().size(), v2 ? requested : MAX_UNACKED);
    // The peer offered us something: this session is alive. Recorded before any consumer work, so
    // the gauge and the cross-session discriminator measure the PEER's silence, never our own
    // processing. An EMPTY offer is deliberately not recorded — see checkOfferedTxIds.
    if (!ids.txIds().isEmpty()) {
      session.noteOffer(ids.txIds().size());
    }
    return ids;
  }

  /**
   * The announced entries the consumer does not already hold — the ones worth fetching. HC20: each
   * txid once — a provider may legally announce one txid twice in a window (a re-advertise), and
   * requesting it twice in one {@code MsgRequestTxs} only asks for a duplicate body. V2 keeps the
   * same seen-set ({@code TxSubmission2InboundV2}).
   */
  private List<TxSubmission2Message.TxIdAndSize> unknownIds(
      List<TxSubmission2Message.TxIdAndSize> announced) {
    List<TxSubmission2Message.TxIdAndSize> toRequest = new ArrayList<>();
    Set<ByteBuffer> seen = new HashSet<>();
    for (TxSubmission2Message.TxIdAndSize e : announced) {
      if (seen.add(ByteBuffer.wrap(e.txId()))
          && !PoisonTxIds.contains(e.txId())
          && !owner(() -> consumer.hasTx(e.txId()))) {
        toRequest.add(e);
      }
    }
    return toRequest;
  }

  /**
   * Await the {@code MsgReplyTxs} for {@code toRequest}, verify it, and deliver it — the leg both
   * loops share.
   *
   * <p>Unlike a txid request, this reply is NOT legitimately open-ended: the peer has just told us
   * it holds these transactions, so it owes them now. Upstream bounds this state too
   * (ouroboros-network ProtocolTimeLimits: shortWait). A breach ends the session.
   */
  private void awaitAndDeliverBodies(List<TxSubmission2Message.TxIdAndSize> toRequest) {
    TxSubmission2Message.ReplyTxs txs = null;
    // D1: a provider may legitimately return FEWER transactions than requested — a tx can be
    // committed or evicted between announcing its id and the body being asked for. bean's OWN
    // provider does exactly this: TxSubmission2Client.serve skips an entry it no longer holds
    // ("a tx we no longer hold is simply omitted (allowed)") and stops early once the reply
    // exceeds its byte budget ("the consumer can re-request the remainder"). Treating a short
    // reply as a protocol violation therefore convicted honest peers — including other bean
    // nodes — and, because the responder is not restarted for the connection, ended tx ingest
    // from that peer for good (46 teardowns and the "pulled 532 then stopped" stall measured on
    // magic-164, 2026-08-29). An omitted id is simply not delivered this round; the peer may
    // re-announce it later. MORE bodies than requested is still a fault: the peer owes us a
    // subset, never a superset.
    List<Integer> answered;
    try {
      txs = awaitBodies(toRequest.size());
      boolean enforceBinding = owner(consumer::enforceReturnedTxBinding);
      answered = verifyReply(toRequest, txs, enforceBinding);
    } catch (RuntimeException fault) {
      // A broken reply closes the connection (run); keep the peer's redial from fetching the same
      // bodies again and cycling the link (OWNER 2026-12-18). A reply that did not decode at all
      // (txs still null) poisons the whole request; see PoisonTxIds#onBadReply.
      if (poisonsOn(fault)) {
        PoisonTxIds.onBadReply(toRequest, txs, peer, fault);
      }
      throw fault;
    }
    for (int t : answered) {
      byte[] tx = txs.txs().get(t);
      int arm = txs.eraOf(t);
      // issue#1: hand over the tx's arm, so the mempool can match a historical-era tx to its tip.
      owner(() -> consumer.receive(tx, arm));
    }
  }

  /** Check a {@code MsgReplyTxs} against {@code toRequest}; the indices of bodies to deliver. */
  private List<Integer> verifyReply(
      List<TxSubmission2Message.TxIdAndSize> toRequest,
      TxSubmission2Message.ReplyTxs txs,
      boolean enforceBinding) {
    // RV4: upstream keys the reply by txid first, txsMap = Map.fromList [(txId tx, tx) | tx <- txs]
    // (ouroboros-network 34831d6 Inbound/V1.hs:325-339), and checks only that the keys are a
    // subset of the request: a txid sent twice is one entry, the LAST body, and no violation.
    // Under the binding the reply is that map, in first-occurrence order; a capture consumer (no
    // binding) records every body as sent. The count is of the map in BOTH modes (RV4 review
    // B4-1): a capture consumer that asked for A and got [A, A] keeps its session too.
    List<Integer> folded = enforceBinding ? lastBodyPerTxId(txs) : null;
    int distinct = enforceBinding ? folded.size() : distinctBodyCount(txs);
    if (distinct > toRequest.size()) {
      throw new ProtocolException(
          "provider returned " + distinct + " txs for " + toRequest.size() + " requested");
    }
    List<Integer> answered = enforceBinding ? folded : allBodies(txs);
    // FAD-13/N2N-5: enforce the returned-tx anti-spoof binding for consumers that want it (the
    // mempool). A CAPTURE consumer opts out (enforceReturnedTxBinding()=false) so it can RECORD
    // adversarial / malformed / spoofed-txid bodies — its whole purpose — instead of the binding
    // ending the responder before those bodies ever reach receive().
    //
    // D1 / CN40: the binding is matched by the body's RECOMPUTED txid against the set of ids we
    // asked for, exactly as upstream: txidsReceived `Set.isSubsetOf` txidsRequested
    // (ouroboros-network 34831d6 Inbound/V1.hs:325-339; Type.hs: txs are returned "in any
    // order"). The reply may be any subset in any order; a body whose id was never requested is
    // ProtocolErrorTxNotRequested. A repeated id was already folded into one entry (RV4).
    //
    // Omission is tolerated because providers legitimately omit (above).
    // The whole reply is verified BEFORE any of it is delivered, so a faulty batch still admits
    // nothing — the atomicity the up-front count check used to provide. Delivering as we verify
    // would hand the consumer the good prefix of a batch we are about to reject.
    if (enforceBinding) {
      for (int t : answered) {
        byte[] tx = txs.txs().get(t);
        byte[] returnedId = txIdOf(tx, txs.eraOf(t));
        TxSubmission2Message.TxIdAndSize match = null;
        for (TxSubmission2Message.TxIdAndSize asked : toRequest) {
          // issue#1 review N2: the era-tagged GenTxId, as upstream keys it — a body served under
          // another arm than the one requested was not requested.
          if (Arrays.equals(asked.txId(), returnedId) && armsAgree(asked.era(), txs.eraOf(t))) {
            match = asked;
            break;
          }
        }
        if (match == null) {
          // A requested id served under another era arm names that id; an unrequested id names
          // none (PoisonTxIds poisons nothing for it, the redial backoff covers a repeat).
          List<byte[]> armMismatch = new ArrayList<>();
          for (TxSubmission2Message.TxIdAndSize asked : toRequest) {
            if (Arrays.equals(asked.txId(), returnedId)) {
              armMismatch.add(returnedId);
              break;
            }
          }
          throw PoisonTxIds.offending(
              Quarantine.attach(
                  new TxNotRequestedException(
                      "provider returned a tx body we did not request "
                          + describeTx(tx, txs.eraOf(t))),
                  tx,
                  "a tx of MsgReplyTxs whose id was not requested",
                  txs.eraOf(t)),
              armMismatch);
        }
        try {
          verifyReturnedTx(match, returnedId);
        } catch (RuntimeException wrongBody) {
          throw PoisonTxIds.offending(wrongBody, List.of(returnedId));
        }
      }
    }
    return answered;
  }

  /**
   * RV4: the indices of {@code reply}'s bodies as {@code Map.fromList [(txId tx, tx) | tx <- txs]}
   * keeps them: one per txid, the LAST body of a repeated txid, at the position of its first
   * occurrence (ouroboros-network {@code 34831d6} {@code Inbound/V1.hs:325-339}).
   */
  private static List<Integer> lastBodyPerTxId(TxSubmission2Message.ReplyTxs reply) {
    Map<ByteBuffer, Integer> last = new LinkedHashMap<>();
    for (int t = 0; t < reply.txs().size(); t++) {
      last.put(ByteBuffer.wrap(txIdOf(reply.txs().get(t), reply.eraOf(t))), t);
    }
    return List.copyOf(last.values());
  }

  /**
   * RV4 (review B4-1): the size of {@code Map.fromList [(txId tx, tx) | tx <- txs]} for a capture
   * consumer, which records adversarial bodies too. A body whose txid cannot be read (the binding
   * would refuse it; capture records it) is counted on its own, so it is never folded into another
   * and never ends the session here.
   */
  private static int distinctBodyCount(TxSubmission2Message.ReplyTxs reply) {
    Set<ByteBuffer> ids = new HashSet<>();
    int unreadable = 0;
    for (int t = 0; t < reply.txs().size(); t++) {
      try {
        ids.add(ByteBuffer.wrap(txIdOf(reply.txs().get(t), reply.eraOf(t))));
      } catch (RuntimeException unreadableBody) {
        unreadable++;
      }
    }
    return ids.size() + unreadable;
  }

  /** Every body index of {@code reply}, in order. */
  private static List<Integer> allBodies(TxSubmission2Message.ReplyTxs reply) {
    List<Integer> all = new ArrayList<>(reply.txs().size());
    for (int t = 0; t < reply.txs().size(); t++) {
      all.add(t);
    }
    return all;
  }

  /**
   * Await the {@code MsgReplyTxs} the peer owes for {@code requested} txids, within {@link
   * IdlePolicy#responseNanos()} — the bounded leg both logics share.
   */
  TxSubmission2Message.ReplyTxs awaitBodies(int requested) {
    TxSubmission2Message txsReply;
    try {
      txsReply = channel.receive(TxSubmission2::decode, policy.effectiveResponseNanos());
    } catch (MuxException noBodies) {
      if (!channel.isOpen()) {
        throw noBodies;
      }
      throw new IngestWedged(
          "peer advertised "
              + requested
              + " txid(s) then sent no MsgReplyTxs within "
              + policy.effectiveResponseNanos() / 1_000_000_000L
              + "s");
    }
    if (!(txsReply instanceof TxSubmission2Message.ReplyTxs txs)) {
      throw new UnexpectedReply(
          "expected TxSubmission2 MsgReplyTxs, got " + txsReply.getClass().getSimpleName());
    }
    return txs;
  }

  /** A well-formed message of the wrong kind where {@code MsgReplyTxs} was owed. */
  static final class UnexpectedReply extends ProtocolException {
    UnexpectedReply(String message) {
      super(message);
    }
  }

  /**
   * Whether a fault on the way to and through a {@code MsgReplyTxs} poisons txids: a peer's codec
   * or protocol fault in the reply, but not a quiet peer ({@link IngestWedged}) and not a wrong
   * kind of message, which concern no tx.
   */
  static boolean poisonsOn(RuntimeException fault) {
    return Responders.isPeerFault(fault)
        && !(fault instanceof IngestWedged)
        && !(fault instanceof UnexpectedReply);
  }

  /**
   * Await the reply to a non-blocking {@code MsgRequestTxIds} for {@code requested} txids. Unlike a
   * blocking request it is owed at once ({@code shortWait} upstream), so it is bounded by {@link
   * IdlePolicy#responseNanos()}; it may be empty, must not be {@code MsgDone}, and more txids than
   * requested is {@code ProtocolErrorTxIdsNotRequested} ({@code Inbound/V2.hs:395-396}).
   */
  TxSubmission2Message.ReplyTxIds awaitOwedOffer(TxIngestActivity.Session session, int requested) {
    TxSubmission2Message reply;
    try {
      reply = channel.receive(TxSubmission2::decode, policy.effectiveResponseNanos());
    } catch (MuxException none) {
      if (!channel.isOpen()) {
        throw none;
      }
      throw new IngestWedged(
          "no MsgReplyTxIds to a non-blocking request within "
              + policy.effectiveResponseNanos() / 1_000_000_000L
              + "s");
    }
    if (!(reply instanceof TxSubmission2Message.ReplyTxIds ids)) {
      throw new ProtocolException(
          "expected TxSubmission2 MsgReplyTxIds to a non-blocking request, got "
              + reply.getClass().getSimpleName());
    }
    if (ids.txIds().size() > requested) {
      throw new TxSubmissionV2ProtocolError(
          TxSubmissionV2ProtocolError.Kind.TX_IDS_NOT_REQUESTED,
          ids.txIds().size() + " txids for " + requested + " requested");
    }
    checkOfferedTxIds(false, ids.txIds().size(), requested); // AD120: the V2 request's window
    if (!ids.txIds().isEmpty()) {
      session.noteOffer(ids.txIds().size());
    }
    return ids;
  }

  /** Whether {@code -Dcardano.bean.txsub2.ingest.pipeline} (or the test seam) asks to pipeline. */
  boolean pipeline() {
    return pipeline;
  }

  /** Send one message on this responder's channel. */
  void send(TxSubmission2Message message) {
    channel.send(TxSubmission2.encode(message));
  }

  /** Whether the channel is still open. */
  boolean channelOpen() {
    return channel.isOpen();
  }

  /** The peer label this responder attributes violations to. */
  String peer() {
    return peer;
  }

  /** The tx sink. */
  TxConsumer consumer() {
    return consumer;
  }

  /** The bound on a reply the peer already owes. */
  long responseNanos() {
    return policy.effectiveResponseNanos();
  }

  /**
   * PERF-ALLOC-R5-01: the caller already computed {@code returnedId} (decoding the {@code
   * TxEnvelope} and hashing the body) to route this batch — verify that identical digest instead of
   * decoding + hashing a second time.
   *
   * <p>HC20 (OWNER 2026-11-16, superseding the 2026-07-19 "no tolerance band" call): the size is
   * judged as upstream V2 and amaru judge it. The returned size is the {@code GenTx (HardForkBlock
   * xs)} {@code txWireSize} of the body — the tag-24 wrapper plus the 2-byte era arm, {@link
   * TxSubmission2#advertisedTxSize} (ouroboros-consensus 0ce94ef21 {@code
   * HardFork/Combinator/Mempool.hs:312-324}, passed as V2's {@code txSize} at {@code
   * Network/NodeToNode.hs:352-360}). It may differ from the advertised size by at most {@code
   * const_MAX_TX_SIZE_DISCREPANCY} = 32 bytes, either sign, inclusive (ouroboros-network 1.2.0.0
   * {@code Inbound/V2/Types.hs:102-103}, {@code checkTxSize} at {@code V2.hs:423-431}; amaru
   * 0c2cc7be2 {@code tx_submission/responder.rs:45-47, 650-671}). Every honest accounting sits
   * inside the band: bean's per-era model (2 below), the stock node's (exact), and amaru's bare
   * standalone-tx length ({@code to_cbor(tx).len()}, 5-9 below). bean's V2 loop applies the same
   * rule ({@link TxSubmission2InboundV2#MAX_TX_SIZE_DISCREPANCY}). Upstream V1 checks no size at
   * all ({@code Inbound/V1.hs}), and neither does this V1 gate (CN39, OWNER 2026-12-06: align with
   * cardano-node); the size band lives in the V2 inbound only.
   */
  private static void verifyReturnedTx(
      TxSubmission2Message.TxIdAndSize requested, byte[] returnedId) {
    if (!Arrays.equals(returnedId, requested.txId())) {
      throw new TxNotRequestedException("provider returned a tx body with the wrong txid");
    }
  }

  /**
   * The txid of a returned standalone transaction: Blake2b-256 of its body, the first element in
   * both the Conway 4-element and the Dijkstra 3-element form, so it is the same across the fork.
   *
   * <p>WS71: the envelope is read by {@link TxEnvelope#read}, the grammar the mempool's {@code
   * ConwayTx} and Gate B's {@code DijkstraTx} share. This gate used to accept any definite arity 3
   * or 4 without reading the rest, and to refuse every indefinite record. It therefore raised a
   * protocol violation against a peer for a transaction admission accepts (an indefinite record
   * upstream decodes), and passed bytes admission refuses ({@code 84 B W null null}). Now it
   * accepts exactly what admission's envelope grammar accepts. A grammar refusal is still the
   * peer's violation: a stock node re-encodes every relayed tx as a definite {@code Rec}
   * (cardano-ledger {@code a8202cd7f3} {@code Alonzo/Tx.hs:489-513}), and bean relays only its
   * canonical stored form.
   *
   * <p>WS73: the reader also types the auxiliary-data slot, at the era-neutral decoder version 12,
   * which accepts every aux item either era's admission accepts — so this gate is never stricter
   * than what a bean peer relays. A stock node is stricter: its codec decodes every tx of a {@code
   * MsgReplyTxs}, and a failure ends the mini-protocol with {@code DecoderFailure}, which fails the
   * whole mux and shuts the connection down (ouroboros-network {@code 1.2.0.0}: {@code
   * TxSubmission2/Codec.hs:432-436}, {@code Driver/Limits.hs:139}, {@code Network/Mux.hs:458-463},
   * {@code RethrowPolicy.hs:99-103}). Bean does the same since 2026-12-18 ({@link #run} closes the
   * mux on a peer's violation); the violation names the arm, length and a hex prefix of the tx.
   *
   * <p>WS75: the node decodes each tx with the decoder of the era its HardFork arm names, at that
   * era's version (Conway 9, Dijkstra 12), and the two versions frame a {@code RecD} record
   * differently (TxPartGrammar). So the version is the arm's. A stock Conway node relays a body
   * holding a header-first record ({@code 9f ff f1 … fk}) verbatim — its body is memoized — and
   * refusing it here cut tx ingest from every stock peer that relayed one. {@code era} is {@code
   * -1} for a reply that did not come off the wire; that tx is read at version 12.
   *
   * <p>issue#1: {@code era} is an arm code ({@link GenTxWire}). A historical Shelley-family arm is
   * read at its own era's decoder version ({@code eraProtVerLow}: Shelley 2, Allegra 3, Mary 4,
   * Alonzo 5, Babbage 7), as upstream's source-era codec reads it; it used to fall through to 12. A
   * Byron arm's id is its {@code MempoolPayload}'s ({@link GenTxWire#byronPayloadId}).
   */
  static byte[] txIdOf(byte[] standaloneTx, int era) {
    try {
      if (GenTxWire.eraOf(era) == GenTxWire.BYRON) {
        GenTxWire.requireByronPayload(standaloneTx);
        return GenTxWire.byronPayloadId(standaloneTx);
      }
      // Body-only: the id hashes the body, so skip the witness-set/auxiliary copies and the
      // typed arm decode — readBody validates the envelope exactly as read does. Each arm reads at
      // its era's version; an unknown arm (-1, which only a bean-built reply carries) at 12.
      return Blake2b.hash256(TxEnvelope.readBody(standaloneTx, decoderVersionOfArm(era)));
    } catch (TxEnvelope.Malformed malformed) {
      throw Quarantine.attach(
          new ProtocolException(
              "provider returned a malformed tx envelope: "
                  + malformed.getMessage()
                  + " "
                  + describeTx(standaloneTx, era),
              malformed),
          standaloneTx,
          SUB_ITEM_NOTE,
          era);
    } catch (RuntimeException malformed) {
      throw Quarantine.attach(
          new ProtocolException(
              "provider returned an undecodable tx body ("
                  + malformed
                  + ") "
                  + describeTx(standaloneTx, era),
              malformed),
          standaloneTx,
          SUB_ITEM_NOTE,
          era);
    }
  }

  /** The quarantine note for a tx: the message decoded, this tx inside it did not. */
  static final String SUB_ITEM_NOTE =
      "one tx of MsgReplyTxs: the message decoded, this tx did not; the bytes are the tx alone";

  /** The most bytes of an offending tx a violation line carries. */
  static final int VIOLATION_TX_PREFIX_BYTES = 64;

  /**
   * The era arm, length and a bounded hex prefix of a tx the peer served, for the violation line:
   * 12-16 a relay link's tx feed died on an undecodable tx nobody could identify afterwards, because
   * the line named neither the cause nor the bytes.
   */
  static String describeTx(byte[] tx, int era) {
    int n = Math.min(tx.length, VIOLATION_TX_PREFIX_BYTES);
    return "[arm="
        + era
        + " len="
        + tx.length
        + " prefix="
        + java.util.HexFormat.of().formatHex(tx, 0, n)
        + (tx.length > n ? "…" : "")
        + "]";
  }

  /**
   * issue#1 review N2: whether a body served under arm {@code served} answers an id requested under
   * arm {@code requested}. Upstream's inbound keys the requested ids by the era-tagged {@code
   * GenTxId} (an {@code NS} over the eras: {@code HardFork/Combinator/Mempool.hs:527-545} at
   * ouroboros-consensus {@code 0ce94ef21}; {@code Inbound/V1.hs}/{@code V2.hs} check the received
   * ids against the requested ones), so the same hash under another arm is a different id. An arm
   * of {@code -1} (a reply or request not off the wire) agrees with any.
   */
  static boolean armsAgree(int requested, int served) {
    return requested < 0 || served < 0 || requested == served;
  }

  /** The decoder version ({@code eraProtVerLow}) of a Shelley-family arm code; 12 when unknown. */
  private static int decoderVersionOfArm(int arm) {
    int era = GenTxWire.eraOf(arm);
    return Era.forTelescopeIndex(era)
        .filter(e -> e != Era.BYRON)
        .map(e -> TxEnvelope.decoderVersionFor(e.protocolMajorLow()))
        .orElse(TxEnvelope.DIJKSTRA_DECODER_VERSION);
  }

  /** {@link #txIdOf(byte[], int)} for a tx whose era arm is not known: read at version 12. */
  private static byte[] txIdOf(byte[] standaloneTx) {
    return txIdOf(standaloneTx, -1);
  }

  /**
   * The tx-ingest session is dead — raised by the idle deadline, handled in {@link #run} by
   * collapsing the bearer. Deliberately NOT a {@link MuxException} (which {@code run} treats as a
   * quiet, already-gone connection) and NOT a {@code ProtocolException} (which would attribute a
   * violation to a peer that may simply have crashed).
   */
  static final class IngestWedged extends RuntimeException {
    IngestWedged(String reason) {
      super(reason);
    }
  }
}
