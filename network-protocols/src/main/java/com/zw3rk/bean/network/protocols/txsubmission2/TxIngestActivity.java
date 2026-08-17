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
 * both from the 2026-08-05 ZW3RK mainnet incident in which the producer's mempool was blank for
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
  private final AtomicLong totalOffers = new AtomicLong();
  private final AtomicLong totalTxIds = new AtomicLong();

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
   * The connection label with a trailing {@code :port} removed — the bounded-cardinality metric
   * label for a socket-address peer. {@code "inbound:/20.0.0.11:51234"} becomes {@code
   * "inbound:/20.0.0.11"}, so the two ends of a redial share one series.
   *
   * <p>Only a trailing colon-plus-digits group is removed, and only when what remains is non-empty
   * and does not itself end in a colon. That keeps bracketed IPv6 ({@code "/[2001:db8::1]:51234"} →
   * {@code "/[2001:db8::1]"}) and non-address labels ({@code "?"}) intact. Java renders a socket
   * address with its port always present, which is what makes the trailing group unambiguous here.
   */
  public static String stableLabel(String peer) {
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

    /** The last moment we had evidence this session was alive: an offer, else the connection open. */
    private long lastLivenessNanos() {
      long offer = lastOfferNanos;
      return offer == 0L ? openedNanos : offer;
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
     * Record that the peer answered our request with {@code txIdCount} txids. ANY answer counts as
     * ingest liveness — even an empty one — because the discriminator asks "is this session still
     * moving?", not "how much is it delivering".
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
        long theirs = other.lastLivenessNanos();
        if (theirs < mine || (theirs == mine && other.seq < seq)) {
          return false;
        }
      }
      return true;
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
