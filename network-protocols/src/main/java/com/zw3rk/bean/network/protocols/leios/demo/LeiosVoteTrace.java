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

import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * One join point for end-to-end vote-diffusion measurement.
 *
 * <p>A Leios certificate is frozen at the instant a node's verified weight first crosses tau, in
 * that node's arrival order, and a vote verified after that instant is tallied but permanently
 * absent from that certificate ({@code LeiosVoteState.hs} {@code psCert}). Inclusion is therefore a
 * sub-second arrival race, and winning it can only be engineered against measured per-hop times.
 * Every hop a vote crosses emits one record keyed on {@code (rb, seat)}:
 *
 * <pre>{@code
 * VTRACE hop=serve rb=7554ea190ed0 seat=39 t=1788333648252 node=fra link=peer:1.2.3.4 n=6 pos=5
 * VTRACE hop=recv rb=7554ea190ed0 seat=39 t=1788333648497 node=fra link=peer:1.2.3.4 n=6 pos=5
 * }</pre>
 *
 * <p>Records join offline across both repositories and every relay machine. Clocks here are good to
 * a fraction of a millisecond against effects of tens of milliseconds to seconds, so no skew
 * correction is applied.
 *
 * <p><b>The serve/recv pair is the only propagation measurement available to us.</b> Everything up
 * to the cast is already measured and already optimal: bean emits all six of its committee seats
 * atomically (0 ms spread across the whole batch in 131 of 134 measured batches) and casts at
 * announce+3, the earliest legal slot. Every remaining millisecond of the gap between casting 98%
 * of votable blocks and being credited with ~44% is therefore DOWNSTREAM of the cast, in
 * propagation — and a certificate is frozen inside a certifier we do not run and cannot instrument.
 * But our own votes echo back to us from the peers and the relay we are connected to, so joining
 * {@code hop=serve} to {@code hop=recv} on {@code (rb, seat)} times a full round trip through each
 * route, with no change to any other machine. {@code link} is the {@code Mux.peerLabel()} of the
 * connection on BOTH hops ({@code out host:port} for a link we dialled, {@code inbound:/addr:port}
 * for one we accepted), so the two sides join on the route as well as on the vote.
 *
 * <p><b>Cardinality</b> is bounded by an explicit traced-seat allow-list rather than by sampling. A
 * relay ring carries every pool's votes — 40+ per RB — but only our own seats need tracing, which
 * leaves ~6 records per hop per RB. That distinction matters: the previous {@code hopTrace} probe
 * sampled 1-in-20 AND stamped only the batch head, so it could never observe the batch TAIL, which
 * is the half that gets cut.
 */
public final class LeiosVoteTrace {

  /** Disabled instance: {@link #enabled()} is false and no record is ever built. */
  public static final LeiosVoteTrace OFF = new LeiosVoteTrace(Set.of());

  /**
   * The seats this bean currently holds, republished by the producer at every committee refresh.
   *
   * <p>Seats ROTATE at each epoch boundary, so a hand-maintained list goes stale silently — and a
   * union across epochs is worse than an incomplete one, because seats we used to hold now belong
   * to other pools and their votes get mixed into our trace. {@code seats=own} follows the real
   * set instead.
   */
  private static volatile Set<Integer> ownSeats = Set.of();

  /** Republish the seats this bean holds; called from the producer's committee refresh. */
  public static void registerOwnSeats(Set<Integer> seats) {
    ownSeats = Set.copyOf(seats);
  }

  private final Set<Integer> seats;
  private final boolean followOwn;

  /**
   * Trace every seat, whatever its index. This cannot be a materialised set: the committee is
   * redrawn at each boundary and may grow, so {@code all} has to answer for a seat index this
   * process has never observed. It is the whole-network diffusion mode — roughly one record per
   * vote per hop rather than per own-vote, so expect volume proportional to committee size.
   */
  private final boolean followAll;

  private LeiosVoteTrace(Set<Integer> seats) {
    this(seats, false, false);
  }

  private LeiosVoteTrace(Set<Integer> seats, boolean followOwn) {
    this(seats, followOwn, false);
  }

  private LeiosVoteTrace(Set<Integer> seats, boolean followOwn, boolean followAll) {
    this.seats = seats;
    this.followOwn = followOwn;
    this.followAll = followAll;
  }

  private Set<Integer> effectiveSeats() {
    return followOwn ? ownSeats : seats;
  }

  /**
   * Parse a comma-separated seat allow-list, e.g. {@code "4,5,35,39,47,49"}. The whole-value
   * keywords {@code own} (this bean's seats, followed across boundaries) and {@code all} (every
   * seat on the committee) are also accepted; neither is recognised as a CSV member, so a stray
   * token cannot silently widen a numeric list. Blank, null, or a list with no usable entry yields
   * {@link #OFF} — tracing is off unless explicitly asked for.
   */
  public static LeiosVoteTrace forSeats(String csv) {
    if (csv == null || csv.isBlank()) {
      return OFF;
    }
    if ("own".equalsIgnoreCase(csv.trim())) {
      return new LeiosVoteTrace(Set.of(), true); // follows registerOwnSeats across boundaries
    }
    if ("all".equalsIgnoreCase(csv.trim())) {
      return new LeiosVoteTrace(Set.of(), false, true); // every seat, including unseen indices
    }
    Set<Integer> parsed =
        java.util.Arrays.stream(csv.split(","))
            .map(String::trim)
            .filter(s -> !s.isEmpty())
            .filter(s -> s.chars().allMatch(Character::isDigit))
            .flatMap(s -> parseSeat(s).stream())
            .collect(Collectors.toUnmodifiableSet());
    return parsed.isEmpty() ? OFF : new LeiosVoteTrace(parsed);
  }

  /** A seat token as an int, or empty when it does not fit (ZD152: never throw on a bad flag). */
  private static java.util.Optional<Integer> parseSeat(String token) {
    try {
      return java.util.Optional.of(Integer.valueOf(token));
    } catch (NumberFormatException outOfRange) {
      return java.util.Optional.empty();
    }
  }

  /** Whether any seat is traced. Callers must check this before building a record. */
  public boolean enabled() {
    return followAll || !effectiveSeats().isEmpty();
  }

  /** Whether this seat is traced. Always false when disabled. */
  public boolean traces(int seat) {
    return followAll || effectiveSeats().contains(seat);
  }

  /**
   * One record for one vote at one hop.
   *
   * @param hop where this observation was taken: {@code cast}, {@code egress}, {@code admit},
   *     {@code serve}
   * @param node the observing host or fly region, so records from six machines stay separable
   * @param link the peer or source this hop crossed, e.g. {@code producer}, {@code gossip:fra}
   * @param batchSize the size of the REAL batch, not of the traced subset
   * @param position this vote's 1-based index in that real batch
   */
  public String record(
      String hop,
      byte[] rbHash,
      int seat,
      String node,
      String link,
      int batchSize,
      int position,
      long millis) {
    return "VTRACE hop="
        + hop
        + " rb="
        + shortHex(rbHash)
        + " seat="
        + seat
        + " t="
        + millis
        + " node="
        + node
        + " link="
        + link
        + " n="
        + batchSize
        + " pos="
        + position;
  }

  /**
   * Records for every traced vote in {@code batch}, head THROUGH tail. Positions are indices into
   * the real batch, so an untraced vote still advances the position of the ones after it — the
   * whole point is to see where in a batch the cut falls.
   */
  public List<String> recordBatch(
      String hop, List<DemoLeiosNotify.Vote> batch, String node, String link, long millis) {
    if (!enabled() || batch.isEmpty()) {
      return List.of();
    }
    List<String> out = new ArrayList<>();
    for (int i = 0; i < batch.size(); i++) {
      DemoLeiosNotify.Vote vote = batch.get(i);
      if (traces(vote.voterId())) {
        out.add(record(hop, vote.rbHash(), vote.voterId(), node, link, batch.size(), i + 1, millis));
      }
    }
    return out;
  }

  /**
   * One <b>bound</b> observation point: a {@link LeiosVoteTrace}, the hop name it stamps, the link
   * it watches, and the sink its records go to.
   *
   * <p><b>Why a bundle and not three parameters.</b> The inbound hop sits at the bottom of long
   * overload chains — {@code LeiosEbFollower.followInto} has six public/package forms and {@code
   * LeiosOfferIntake.drain} another — while the only code that knows the link label is the code
   * that dialled the socket, several frames up. One immutable value rebound per connection ({@link
   * #on}) carries the same information at a fraction of the churn, and keeps the sink injectable so
   * the wiring itself is testable rather than merely present.
   *
   * <p><b>Off costs nothing.</b> {@link #observe} returns on the same single boolean the serve hop
   * pays, before it builds a timestamp, a node label, or a record. With {@code
   * -Dcardano.bean.leios.vote.trace.seats} unset every ingest path holds {@link #OFF}, allocates
   * nothing per vote and logs nothing at all.
   */
  public record Hop(LeiosVoteTrace trace, String hop, String link, Consumer<String> sink) {

    /** Observes nothing, ever — the default every call site that predates this probe keeps. */
    public static final Hop OFF = new Hop(LeiosVoteTrace.OFF, "recv", "?", line -> {});

    /**
     * The {@code recv} hop, armed from {@code -Dcardano.bean.leios.vote.trace.seats} and not yet
     * bound to a link.
     *
     * <p>Read from the property HERE, exactly as {@link DemoLeiosNotifyServer} reads it for the
     * serve hop, and for the same reason: an earlier revision of the serve probe plumbed a trace
     * through but left every call site passing {@code OFF}, so the property armed nothing while the
     * code looked correctly deployed.
     */
    public static Hop recv(Consumer<String> sink) {
      LeiosVoteTrace trace = fromSystemProperty();
      return trace == LeiosVoteTrace.OFF ? OFF : new Hop(trace, "recv", "?", sink);
    }

    /**
     * The same hop bound to {@code label} — the {@code Mux.peerLabel()} of the connection the votes
     * arrived on, so a record joins the serve side on the route as well as on the vote. Called once
     * per connection, never per vote; an unarmed hop rebinds to itself.
     */
    public Hop on(String label) {
      return trace == LeiosVoteTrace.OFF ? this : new Hop(trace, hop, label, sink);
    }

    /**
     * Emit one record per traced vote in {@code batch}, head THROUGH tail.
     *
     * <p>This runs on the vote-INGEST path, so a measurement fault must never become an ingest
     * fault: anything thrown while building or sinking a record is swallowed here, because the
     * alternative is aborting the drain loop and taking the connection down with it. Measuring
     * diffusion is not worth losing diffusion.
     */
    public void observe(List<DemoLeiosNotify.Vote> batch) {
      if (!trace.enabled()) {
        return;
      }
      try {
        long now = System.currentTimeMillis();
        for (String line : trace.recordBatch(hop, batch, node(), link, now)) {
          sink.accept(line);
        }
      } catch (RuntimeException traceFault) {
        // deliberately swallowed — see the method doc
      }
    }
  }

  /**
   * This observer's identity, so records from six relay machines and the producer stay separable
   * when joined. Fly sets {@code FLY_REGION}; elsewhere fall back to a stable local label.
   */
  public static String node() {
    String region = System.getenv("FLY_REGION");
    if (region != null && !region.isBlank()) {
      return region;
    }
    String override = System.getProperty("cardano.bean.leios.vote.trace.node");
    return override == null || override.isBlank() ? "local" : override;
  }

  /** The configured allow-list, from {@code -Dcardano.bean.leios.vote.trace.seats}. */
  public static LeiosVoteTrace fromSystemProperty() {
    return forSeats(System.getProperty("cardano.bean.leios.vote.trace.seats"));
  }

  private static String shortHex(byte[] hash) {
    int n = Math.min(6, hash.length);
    return HexFormat.of().formatHex(hash, 0, n);
  }
}
