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
import java.util.HashSet;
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

  /**
   * When the absolute backstop last convicted <em>any</em> session, or {@code 0} if it never has —
   * the process-wide rate limit that makes the staggering real. See {@link
   * Session#claimHardBackstop(long)}.
   */
  private final AtomicLong lastBackstopNanos = new AtomicLong();

  /**
   * A registry over {@code nanoClock} (a monotonic nanosecond source). Production uses {@link
   * #shared()}; tests construct their own instance, both to stay isolated from other tests and to
   * drive a virtual clock.
   */
  public TxIngestActivity(LongSupplier nanoClock) {
    this.nanoClock = nanoClock;
  }

  /**
   * Register a tx-ingest session for {@code peer}. The session starts "fed" at the current instant,
   * so a freshly-opened connection is never immediately judged idle.
   */
  public Session open(String peer) {
    Session session = new Session(peer, sequence.incrementAndGet());
    live.add(session);
    return session;
  }

  /**
   * Reserve the single backstop conviction allowed per {@code cooldownNanos}, process-wide. Returns
   * true at most once per window, whoever asks: the compare-and-set makes concurrent pollers on
   * different sessions race for one slot instead of all winning. The first claim of the process is
   * always granted, so a genuine wedge is still convicted at the deadline, not a window later.
   */
  private boolean claimBackstop(long cooldownNanos) {
    long now = nanoClock.getAsLong();
    while (true) {
      long last = lastBackstopNanos.get();
      if (last != 0L && now - last < cooldownNanos) {
        return false;
      }
      if (lastBackstopNanos.compareAndSet(last, Math.max(1L, now))) {
        return true; // never 0 — that means "no backstop has ever fired"
      }
    }
  }

  /** One live session's public counters — the per-connection {@code tx.r} gauge. */
  public record Sample(String peer, long idleNanos, long offers, long txIds) {

    /** The idle age in whole milliseconds — the gauge value operators alert on. */
    public long idleMillis() {
      return idleNanos / 1_000_000L;
    }
  }

  /**
   * A snapshot of every live tx-ingest session, most-idle first — the per-connection {@code tx.r}
   * idle-age gauge. An entry whose {@link Sample#idleNanos()} is climbing without bound while other
   * entries stay near zero is the wedge signature from the 2026-08-05 incident.
   *
   * <p><b>Every sample carries a distinct peer label</b> — BEAN-ADR-20260817-16. These labels become
   * {@code bean_txsub2_ingest_*{peer="…"}}, and a scrape that repeats one label set is rejected by
   * Prometheus <em>in full</em>: one duplicate costs every bean metric from the process, not just
   * this family. Two sessions can share a label whenever the caller has no identity to give (the
   * {@code "?"} placeholder of {@code TxSubmission2Server}'s two-argument form and of {@code
   * Mux.peerLabel} before a label is set) or when a redial overlaps the old session's close. The
   * earliest-registered session keeps the bare label and any later collision is suffixed with its
   * registration sequence, so the common case stays byte-identical for existing dashboards.
   */
  public List<Sample> samples() {
    List<Session> sessions = new ArrayList<>(live);
    sessions.sort(Comparator.comparingLong(s -> s.seq));
    Set<String> used = new HashSet<>();
    List<Sample> out = new ArrayList<>(sessions.size());
    for (Session s : sessions) {
      String label = used.add(s.peer) ? s.peer : s.peer + "#" + s.seq;
      used.add(label);
      out.add(new Sample(label, s.idleNanos(), s.offers.get(), s.txIds.get()));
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

    private Session(String peer, long seq) {
      this.peer = peer;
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

    /** The peer's connection label, as it appears in the gauge. */
    public String peer() {
      return peer;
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
      return isMostIdle() && claimBackstop(cooldownNanos);
    }

    /** Deregister the session; idempotent. */
    @Override
    public void close() {
      live.remove(this);
    }
  }
}
