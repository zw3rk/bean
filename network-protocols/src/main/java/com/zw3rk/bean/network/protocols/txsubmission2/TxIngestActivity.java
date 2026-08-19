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

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * The process-wide register of live <b>tx-ingest</b> sessions — one per {@link TxSubmission2Server}
 * (the {@code tx.r} responder that pulls a peer's mempool into ours). It exists for two reasons,
 * both from the 2026-08-05 mainnet incident in which the producer's mempool was blank for
 * 50.5 h because every peer's {@code tx.r} was parked in an unbounded {@code MuxChannel.receive}:
 *
 * <ol>
 *   <li><b>Observability.</b> {@link #samples()} / {@link #describe()} publish a per-connection
 *       <em>idle age</em> — how long since this peer last answered our {@code MsgRequestTxIds}. A
 *       recurrence is then visible in minutes instead of costing another 50 hours. This is the
 *       early-warning the RCA asked for.
 *   <li><b>The liveness discriminator.</b> TxSubmission2 <em>legitimately</em> blocks: a blocking
 *       {@code MsgRequestTxIds} against a peer whose mempool is empty waits indefinitely by design
 *       (ouroboros-network gives that state {@code waitForever} in its {@code ProtocolTimeLimits}).
 *       So elapsed silence alone can never distinguish "this peer correctly has nothing" from
 *       "this session is dead" — on a quiet network they look identical, and a bare timeout would
 *       collapse healthy bearers. What <em>does</em> distinguish them is the other peers: if
 *       another live session is <em>currently</em> being fed while this one has been silent, the
 *       network has transactions and this session is not getting them. {@link
 *       Session#anotherSessionFedWithin(long)} answers exactly that, cross-session.
 * </ol>
 *
 * <p>Thread-safe and lock-free on the hot path: a session publishes its last-offer timestamp to a
 * {@code volatile} field, and the (rare) cross-session scan reads those fields. Sessions are
 * registered on {@link #open} and removed on {@link Session#close}, which {@code
 * TxSubmission2Server.run} performs in a try-with-resources so a session never outlives its
 * responder.
 */
public final class TxIngestActivity {

  private static final TxIngestActivity SHARED = new TxIngestActivity(System::nanoTime);

  /** The process-wide registry every production {@link TxSubmission2Server} reports to. */
  public static TxIngestActivity shared() {
    return SHARED;
  }

  private final LongSupplier nanoClock;
  private final Set<Session> live = ConcurrentHashMap.newKeySet();
  private final AtomicLong sequence = new AtomicLong();

  // Process-lifetime totals. These deliberately OUTLIVE the sessions they came from: a session that
  // dies is removed from `live`, so anything derived only from `live` disappears at exactly the
  // moment ingest breaks (BEAN-ADR-20260817-09). These three survive that, so "ingest is dead" and
  // "ingest is churning" are both readable from the metric rather than from its absence.
  private final AtomicLong closedSessions = new AtomicLong();

  /**
   * BEAN-AR-20260818-17 — sessions ended by an ingest VERDICT, as distinct from sessions that merely
   * closed.
   *
   * <p>A conviction ends the responder and nothing restarts it: on an inbound relay link the stock
   * peer never redials its provider role, so that ingest source is gone for the life of the
   * connection. {@code closedSessions} cannot show this — a convicted session and a peer that simply
   * hung up look identical in it — so the only trace was a stderr line and a gauge quietly dropping
   * by one. On a quiet testnet, where peer-relative verdicts are routine, that is indistinguishable
   * from normal churn.
   */
  private final AtomicLong convictedSessions = new AtomicLong();

  /**
   * Record that an ingest session was ended by a verdict. Production wires this through {@code
   * TxSubmission2Server}'s {@code onDead}, which the class documents as the owner's decision point
   * and which both production call sites previously left unwired.
   */
  public void recordConviction() {
    convictedSessions.incrementAndGet();
  }

  /**
   * How many ingest sessions have been ended by a verdict for the life of this process.
   *
   * <p>BEAN-AR2-20260818-12: this must be <em>read</em> somewhere, or the counter is a fix that
   * changed nothing an operator can see. It is rendered here by {@link #describe()} (the operator
   * log line) and is the value the Prometheus exposition publishes as {@code
   * bean_txsub2_ingest_sessions_convicted_total} alongside its {@code …_sessions_closed_total}
   * sibling. Invariant: a conviction always ends its session, and {@link Session#close()} runs
   * before the verdict is handled (try-with-resources closes a resource before any catch clause), so
   * this can never exceed {@code totals().closedSessions()}.
   */
  public long convictedSessions() {
    return convictedSessions.get();
  }

  private final AtomicLong totalOffers = new AtomicLong();
  private final AtomicLong totalTxIds = new AtomicLong();

  /**
   * The sentinel meaning "the backstop has never fired". It cannot be a real reading, because 0 is a
   * legal {@code System.nanoTime()} value and so is every negative long — the origin is arbitrary.
   */
  private static final long NEVER_CLAIMED = Long.MIN_VALUE;

  /**
   * When the absolute backstop last convicted <em>any</em> session, or {@link #NEVER_CLAIMED} — the
   * process-wide rate limit that makes the staggering real. See {@link
   * Session#claimHardBackstop(long)}.
   */
  private final AtomicLong lastBackstopNanos = new AtomicLong(NEVER_CLAIMED);

  /**
   * When the PEER-RELATIVE arm last convicted <em>any</em> session, or {@link #NEVER_CLAIMED} —
   * BEAN-AR2-20260818-13. See {@link Session#claimPeerRelativeConviction(long)}.
   *
   * <p>A <b>separate</b> slot from {@link #lastBackstopNanos} on purpose. The two arms bound
   * different things over very different windows (10 min vs 2 h), and sharing one slot would let a
   * single peer-relative conviction disable the absolute backstop for two hours — the backstop being
   * the only recovery available when every session is silent at once, which is precisely the case
   * the peer-relative arm cannot see.
   */
  private final AtomicLong lastPeerRelativeNanos = new AtomicLong(NEVER_CLAIMED);

  /**
   * Reserve the single conviction allowed on {@code slot} per {@code cooldownNanos}, process-wide.
   * Returns true at most once per window, whoever asks: the compare-and-set makes concurrent pollers
   * on different sessions race for one slot instead of all winning. The first claim of the process
   * is always granted, so a genuine wedge is still convicted at the deadline, not a window later.
   *
   * <p>The reading is stored verbatim, and "never fired" is a distinct sentinel rather than 0.
   * Clamping the stored value into the positives (the shape this arrived with) is a fail-open on any
   * JVM where {@code System.nanoTime()} is negative — permitted, since its origin is arbitrary:
   * every subsequent {@code now - last} is then hugely negative, hence below any cooldown, so the
   * arm is disabled for the life of the process after its first fire. The sentinel is compared by
   * equality before any subtraction, so it cannot underflow either.
   */
  private boolean claim(AtomicLong slot, long cooldownNanos) {
    long now = nanoClock.getAsLong();
    while (true) {
      long last = slot.get();
      if (last != NEVER_CLAIMED && now - last < cooldownNanos) {
        return false;
      }
      if (slot.compareAndSet(last, now)) {
        return true;
      }
    }
  }

  /**
   * A registry over {@code nanoClock} (a monotonic nanosecond source). Production uses {@link
   * #shared()}; tests construct their own instance, both to stay isolated from other tests and to
   * drive a virtual clock.
   */
  public TxIngestActivity(LongSupplier nanoClock) {
    this.nanoClock = nanoClock;
  }

  /**
   * Register a tx-ingest session for {@code peer}, using {@code peer} itself as the metric series
   * label. The session starts "fed" at the current instant, so a freshly-opened connection is never
   * immediately judged idle.
   */
  public Session open(String peer) {
    return open(peer, peer);
  }

  /**
   * Register a tx-ingest session for {@code peer} whose exported metric series is labelled {@code
   * label}. The two are separate on purpose (BEAN-ADR-20260817-22): {@code peer} is the full
   * connection identity — it carries the ephemeral source port, which is what makes it unique per
   * accepted TCP connection and therefore useful in {@link #describe()} and in violation
   * attribution. A metric label must not be unique per connection: every redial would mint a fresh
   * time series (unbounded label cardinality) and no series would span the redial. Production
   * therefore passes {@link #stableLabel(String)} of the peer, which is the same string across
   * reconnects.
   */
  public Session open(String peer, String label) {
    Session session = new Session(peer, label, sequence.incrementAndGet());
    live.add(session);
    return session;
  }

  /**
   * Label prefixes marking a connection <b>we dialled</b>, whose trailing port is therefore the
   * DESTINATION's listen port and must be kept: {@code Mux.connect} stamps {@code "out host:port"},
   * and {@code OutboundN2nCaptureTransport.captureLabel} stamps {@code "capture/ip:port"}.
   *
   * <p>Every other producer of an ingest label names a connection we ACCEPTED — {@code RelayServer}
   * renders {@code "inbound:" + remoteSocketAddress} and {@code "in " + remoteSocketAddress} —
   * whose trailing port is the peer's ephemeral source port.
   */
  private static final List<String> DIALLED_PREFIXES = List.of("out ", "capture/");

  /**
   * The bounded-cardinality metric label for a connection label. A port that is unique per
   * connection is removed; a port that identifies WHICH PEER ENDPOINT we are talking to is kept.
   *
   * <p><b>Accepted connections lose the port.</b> {@code "inbound:/20.0.0.11:51234"} becomes {@code
   * "inbound:/20.0.0.11"}: the trailing group is the peer's ephemeral source port, so every redial
   * would otherwise mint a fresh time series (unbounded label cardinality) and no series would span
   * the reconnect. That is BEAN-ADR-20260817-22.
   *
   * <p><b>Dialled connections keep it</b> ({@link #DIALLED_PREFIXES}). {@code "out
   * relay.example.com:3000"} is returned verbatim, because there the port is the destination's
   * LISTENER and it is the only thing that says which network the session belongs to: this
   * repository's canonical map is mainnet 3000 / preview 3001 / preprod 3002 / leios 3003 on SHARED
   * hostnames, and one relay JVM serves them all. Collapsing it merged two networks into one {@code
   * bean_txsub2_ingest_*} series — wedge DETECTION survived (the exposition aggregates to the worst
   * idle age) but ATTRIBUTION did not, so an operator could not tell which network's ingest died.
   * It also partly re-opened BEAN-ADR-20260817-16, whose whole point was that {@code
   * captureLabel}'s port keeps two concurrent capture sessions against one host from publishing the
   * same label set — a duplicate Prometheus rejects, costing every bean metric from the process. A
   * listen port costs no cardinality: it comes from the handful of listeners we dial, not from the
   * 16-bit ephemeral range.
   *
   * <p>The split is by known DIALLED prefix, and an unrecognised label is stripped. That direction
   * is deliberate: stripping a label nobody produces loses attribution nobody was reading, whereas
   * keeping an unrecognised ephemeral port grows the series set without bound and can take the
   * whole scrape down with it. A new dialled-label producer must join {@link #DIALLED_PREFIXES}.
   *
   * <p>When the port is removed, only a trailing colon-plus-digits group goes, and only when what
   * remains is non-empty and does not itself end in a colon. That keeps bracketed IPv6 ({@code
   * "/[2001:db8::1]:51234"} → {@code "/[2001:db8::1]"}) and non-address labels ({@code "?"}) intact.
   * Java renders a socket address with its port always present, which is what makes the trailing
   * group unambiguous here.
   */
  public static String stableLabel(String peer) {
    for (String dialled : DIALLED_PREFIXES) {
      if (peer.startsWith(dialled)) {
        return peer; // a destination listen port — see the javadoc above
      }
    }
    int colon = peer.lastIndexOf(':');
    if (colon <= 0 || colon == peer.length() - 1 || peer.charAt(colon - 1) == ':') {
      return peer;
    }
    for (int i = colon + 1; i < peer.length(); i++) {
      char c = peer.charAt(i);
      if (c < '0' || c > '9') {
        return peer;
      }
    }
    return peer.substring(0, colon);
  }

  /**
   * One live session's public counters — the per-connection {@code tx.r} gauge. {@code peer} is the
   * full connection identity (with port); {@code label} is the bounded-cardinality metric series it
   * is exported under.
   */
  public record Sample(String peer, String label, long idleNanos, long offers, long txIds) {

    /** The idle age in whole milliseconds — the gauge value operators alert on. */
    public long idleMillis() {
      return idleNanos / 1_000_000L;
    }
  }

  /**
   * Registry-wide ingest totals that do NOT vanish with the sessions they describe — the fix for the
   * absence-reads-as-health failure mode (BEAN-ADR-20260817-09). {@code liveSessions} is {@code 0},
   * not missing, when every responder has died; {@code closedSessions} climbing while {@code
   * liveSessions} stays flat is the session-churn signature (a bearer collapsing and redialling
   * every few minutes) that no per-session gauge can show, because each redial presents a brand-new
   * session with zeroed counters; and {@code offers}/{@code txIds} are cumulative over every session
   * this process ever had, so a flat {@code offers} is positive evidence that ingest is delivering
   * nothing rather than an empty query result.
   *
   * <p>The fifth process-lifetime total, {@link TxIngestActivity#convictedSessions()}, is read
   * separately: it is the subset of {@code closedSessions} we ended by verdict rather than the peer
   * hanging up, and an exporter should publish both (BEAN-AR2-20260818-12).
   */
  public record Totals(long liveSessions, long closedSessions, long offers, long txIds) {}

  /** A consistent-enough snapshot of the registry-wide totals (each field is read once). */
  public Totals totals() {
    return new Totals(live.size(), closedSessions.get(), totalOffers.get(), totalTxIds.get());
  }

  /**
   * A snapshot of every live tx-ingest session, most-idle first — the per-connection {@code tx.r}
   * idle-age gauge. An entry whose {@link Sample#idleNanos()} is climbing without bound while other
   * entries stay near zero is the wedge signature from the 2026-08-05 incident.
   *
   * <p><b>Samples may share a peer label, and that is handled downstream</b> —
   * BEAN-AR-20260818-19. Two sessions collide whenever the caller has no identity to give (the
   * {@code "?"} placeholder of {@code TxSubmission2Server}'s two-argument form and of {@code
   * Mux.peerLabel} before a label is set) or when a redial overlaps the old session's close. It
   * matters because these labels become {@code bean_txsub2_ingest_*{peer="…"}} and a scrape
   * repeating one label set is rejected by Prometheus <em>in full</em> — one duplicate costs every
   * bean metric from the process, not just this family.
   *
   * <p>{@code MetricsServer} resolves it by AGGREGATING same-label samples into one series (pinned
   * by {@code MetricsServerTest}), which is why this method returns them verbatim.
   *
   * <p>This paragraph previously promised the opposite — that "the earliest-registered session keeps
   * the bare label and any later collision is suffixed with its registration sequence". No such
   * suffixing exists here. It was implemented on one side of the 2026-08-17 tx-ingest merge and
   * deliberately not taken: a {@code #seq} suffix defeats the downstream aggregation and mints an
   * unbounded label series per collision, which re-creates the cardinality problem
   * BEAN-ADR-20260817-22 exists to prevent. The code was right and the javadoc was left describing
   * the road not taken, so a reader had a documented invariant that was simply false.
   */
  public List<Sample> samples() {
    List<Sample> out = new ArrayList<>(live.size());
    for (Session s : live) {
      out.add(new Sample(s.peer, s.label, s.idleNanos(), s.offers.get(), s.txIds.get()));
    }
    out.sort(Comparator.comparingLong(Sample::idleNanos).reversed());
    return List.copyOf(out);
  }

  /**
   * A one-line log form of {@link #samples()}, e.g. {@code tx-ingest: 3 sessions; in/20.0.0.11:3000
   * idle=2s offers=9331 txs=41207, …} — the periodic diagnostic an operator watches. Empty string
   * when no session is live (nothing to say).
   *
   * <p>A trailing {@code convicted=N} is appended once this process has passed at least one ingest
   * verdict (BEAN-AR2-20260818-12). Without it the line is identical whether the missing sessions
   * were dropped by our own verdict or the peers hung up, and a conviction is the one of those two
   * that does not come back on an inbound link — so it is the one an operator must be able to see.
   * It is suppressed while the count is zero so a healthy node's line is unchanged.
   */
  public String describe() {
    List<Sample> samples = samples();
    if (samples.isEmpty()) {
      return "";
    }
    StringBuilder out = new StringBuilder("tx-ingest: ").append(samples.size()).append(" sessions");
    for (Sample s : samples) {
      out.append("; ")
          .append(s.peer())
          .append(" idle=")
          .append(s.idleMillis() / 1000L)
          .append("s offers=")
          .append(s.offers())
          .append(" txids=")
          .append(s.txIds());
    }
    long convicted = convictedSessions.get();
    if (convicted > 0) {
      out.append("; convicted=").append(convicted);
    }
    return out.toString();
  }

  /**
   * One connection's tx-ingest liveness. {@code TxSubmission2Server} opens one per {@code run()} and
   * reports every answered request to it.
   */
  public final class Session implements AutoCloseable {

    private final String peer;
    private final String label; // the metric series this session is exported under
    private final long seq; // registration order; the deterministic tie-break for isMostIdle()
    private final long openedNanos;

    /**
     * When the peer last answered us, or {@code 0} if it never has. The zero is load-bearing: an
     * open-but-never-fed session must NOT look like "fed at connection time", or two sessions that
     * merely opened a few milliseconds apart would appear to have different feed histories on a
     * network where nothing is flowing — and the older one would be collapsed for no reason.
     */
    private volatile long lastOfferNanos;

    private final AtomicLong offers = new AtomicLong();
    private final AtomicLong txIds = new AtomicLong();

    private Session(String peer, String label, long seq) {
      this.peer = peer;
      this.label = label;
      this.seq = seq;
      this.openedNanos = nanoClock.getAsLong();
    }

    /**
     * The last moment we had evidence this session was alive: an offer, else the connection open.
     *
     * <p>The {@code openedNanos} fallback exists so the GAUGE has a number to show for a session
     * that has not spoken yet. It must never be read as a feed: see {@link #everFed()}, which is
     * what the death verdict consults. BEAN-ADR-20260817-02 was exactly this conflation — the
     * fallback made a never-fed session indistinguishable from "fed at connection time", which is
     * the failure the {@link #lastOfferNanos} javadoc above forbids in so many words.
     */
    private long lastLivenessNanos() {
      long offer = lastOfferNanos;
      return offer == 0L ? openedNanos : offer;
    }

    /**
     * Whether this peer has EVER answered us. False for a session that opened and never spoke.
     *
     * <p>Load-bearing for the death verdict (BEAN-ADR-20260817-02). A peer that never opens the
     * mini-protocol is normal, not anomalous: a bean relay accepting our dial never sends MsgInit
     * at all, because {@code RelayServer} constructs no {@code TxSubmission2Client}. Convicting
     * such a session collapsed the bearer every {@code peerRelativeIdleNanos} — and on an OUTBOUND
     * link that bearer is the producer's block-egress path, so the cost was our own block
     * diffusion, repeatedly, against the peers we adopt from.
     *
     * <p>The wedge this feature exists for is a session that WAS being fed and went silent
     * (relay-3, {@code tx.r r303/s301}, 303 receives then 55.46 h of nothing). That is the only
     * shape that needs bounding, and it always has {@code lastOfferNanos != 0}.
     */
    public boolean everFed() {
      return lastOfferNanos != 0L;
    }

    /** The peer's full connection identity (with port), as it appears in {@link #describe()}. */
    public String peer() {
      return peer;
    }

    /** The bounded-cardinality metric series this session is exported under. */
    public String label() {
      return label;
    }

    /**
     * Record that the peer answered our request with {@code txIdCount} txids: the session's liveness
     * stamp, plus the two gauge counters. Every call stamps liveness, whatever the count — the
     * question this answers is "is this session still moving?", not "how much is it delivering".
     *
     * <p>Which answers are reported at all is the caller's policy, and {@code TxSubmission2Server}
     * does not report an EMPTY one (BEAN-ADR-20260817-04). An empty reply to a blocking request is a
     * protocol fault, and one to a non-blocking request delivers nothing; counting either as ingest
     * let a peer hold a session at zero throughput forever while this gauge read healthy — and made
     * its refreshed clock the false evidence {@link #anotherSessionFedWithin(long)} used against
     * genuinely quiet, healthy sessions.
     */
    public void noteOffer(int txIdCount) {
      offers.incrementAndGet();
      txIds.addAndGet(Math.max(0, txIdCount));
      totalOffers.incrementAndGet(); // survives this session's close, unlike the two above
      totalTxIds.addAndGet(Math.max(0, txIdCount));
      lastOfferNanos = Math.max(1L, nanoClock.getAsLong()); // never 0 — that means "never fed"
    }

    /** How long since this peer last answered us — the per-connection gauge value. */
    public long idleNanos() {
      return Math.max(0L, nanoClock.getAsLong() - lastLivenessNanos());
    }

    /**
     * Whether some OTHER live session was fed <b>within the last {@code windowNanos}</b>, and more
     * recently than this one — the liveness discriminator.
     *
     * <p>The window is what keeps a quiet network free. It is not enough that another session was
     * once fed more recently than us: when a busy network falls silent, every session stops at a
     * slightly different instant, and a bare "someone is newer than me" test would collapse whoever
     * happened to stop first. Requiring the other session to be fed <em>now</em> (inside the same
     * window we have been silent for) means this returns true only while transactions are
     * demonstrably still arriving at this node from some peer — and false the moment the network as
     * a whole goes quiet, however staggered the last offers were.
     *
     * <p>The {@code > lastLivenessNanos()} clause is implied whenever the caller has already been
     * idle for {@code windowNanos}; it is kept so the predicate is correct when read on its own.
     */
    public boolean anotherSessionFedWithin(long windowNanos) {
      long now = nanoClock.getAsLong();
      long mine = lastLivenessNanos();
      for (Session other : live) {
        if (other == this) {
          continue;
        }
        long theirs = other.lastOfferNanos;
        if (theirs != 0L && now - theirs <= windowNanos && theirs > mine) {
          return true;
        }
      }
      return false;
    }

    /**
     * Whether this is the idlest live session (registration order breaks a tie). The absolute
     * backstop fires only for the idlest session, so peers that all went silent together are
     * recovered one at a time rather than in lockstep — a producer never loses every bearer, and
     * therefore every block-diffusion path, at the same instant.
     */
    public boolean isMostIdle() {
      long mine = lastLivenessNanos();
      for (Session other : live) {
        if (other == this) {
          continue;
        }
        // Rank only sessions that have ever been fed. A never-fed session's liveness is frozen at
        // its openedNanos, so it is permanently "more idle" than any fed-then-wedged session — and
        // since exempting never-fed sessions from the death verdict (BEAN-ADR-20260817-02) means
        // such a session now never ends, it stays in `live` for the life of the connection. Ranking
        // it would therefore make claimHardBackstop unreachable for every other session, and the
        // 2 h absolute backstop would never fire while any older never-fed session was live: the
        // 50.5 h wedge -03 exists to bound, reopened on exactly the topology -02 documents (a bean
        // relay accepting our dial never sends MsgInit). Only fed sessions can wedge, so only fed
        // sessions compete for the staggered slot.
        if (!other.everFed()) {
          continue;
        }
        long theirs = other.lastLivenessNanos();
        if (theirs < mine || (theirs == mine && other.seq < seq)) {
          return false;
        }
      }
      return true;
    }

    /**
     * Whether this session may fire the absolute backstop <b>now</b>: it is the idlest live session
     * ({@link #isMostIdle()}) <em>and</em> no session has fired the backstop within the last {@code
     * cooldownNanos}. A true answer consumes the window, so a caller must convict when it gets one.
     *
     * <p>BEAN-ADR-20260817-03. {@link #isMostIdle()} on its own staggers nothing. {@code
     * TxSubmission2Server.run} holds its session in a try-with-resources, and Java closes a resource
     * <em>before</em> any catch clause runs — so a convicted session has already left {@code live}
     * by the time its verdict is handled, and the next-idlest session, which has been silent just as
     * long, is promoted and convicted on its very next poll slice. Every bearer went within N ×
     * {@code pollNanos} (N × 30 s by default) instead of the "one staggered redial per peer per two
     * hours" the policy documents. Two transaction-free hours are routine on preview, preprod and
     * Musashi, so no adversary was needed. Exempting never-fed sessions (BEAN-ADR-20260817-02) does
     * not help here: a fleet that was being fed and then went quiet together has {@code everFed()}
     * true on every session. The rate limit is what actually recovers peers one at a time.
     */
    public boolean claimHardBackstop(long cooldownNanos) {
      return isMostIdle() && claim(lastBackstopNanos, cooldownNanos);
    }

    /**
     * Whether this session may be convicted by the PEER-RELATIVE arm <b>now</b>: no session has been
     * convicted by that arm within the last {@code cooldownNanos}. A true answer consumes the
     * window, so a caller must convict when it gets one — and must call this LAST, after the
     * idle-age and {@link #anotherSessionFedWithin(long)} tests, so a session that was never going
     * to be convicted does not spend the window.
     *
     * <p>BEAN-AR2-20260818-13. BEAN-ADR-20260817-03 gave the absolute backstop a process-wide rate
     * limit and left this arm with none, although it is the arm that fires in practice. Its trigger
     * — "another live session was fed inside the window I have been silent for" — is a statement
     * about the NETWORK, not about this peer, so it is true simultaneously for every quiet session
     * the moment any one peer delivers. One peer trickling valid transactions therefore convicted
     * every ever-fed quiet session within a single poll slice, and on an inbound link that loss is
     * permanent: the responder ends, {@code startNonFatalResponder} keeps the bearer alive, and a
     * stock peer that dialled us never re-initiates its provider role. Restarting the responder is
     * not the answer either — a fresh one misreads the peer's buffered {@code ReplyTxIds} as a
     * missing {@code MsgInit} and slanders it — so the rate limit is what keeps the blast radius to
     * one ingest source per window.
     */
    public boolean claimPeerRelativeConviction(long cooldownNanos) {
      return claim(lastPeerRelativeNanos, cooldownNanos);
    }

    /**
     * Deregister the session; idempotent. The termination is counted (once, on the removal that
     * actually happened) so that a responder dying leaves a positive trace instead of only
     * subtracting itself from the gauge.
     */
    @Override
    public void close() {
      if (live.remove(this)) {
        closedSessions.incrementAndGet();
      }
    }
  }
}
