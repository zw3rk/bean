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
package com.zw3rk.bean.node.leios;

import com.zw3rk.bean.network.protocols.leios.demo.ClosureFetchOutcome;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosClosureSource;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosClosureSources;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The <b>self-diagnosing record of every targeted closure dial</b> — which source, which outcome,
 * how long — so a body-only concession can say WHAT actually happened instead of a bare attempt
 * count.
 *
 * <p><b>Why.</b> On 2026-08-30T00:28Z a certified EB's closure could not be fetched and the
 * certifying RB folded BODY-ONLY, diverging the ledger until a from-genesis rebuild. The forensic
 * review named the log line — {@code "could not be obtained after 3 targeted fetch attempts"} — as
 * the single biggest obstacle to root-causing the loss: transient connectivity, a timing squeeze
 * and a fetch-path defect all collapse into that one count. This journal is the {@link
 * LeiosClosureSources.AttemptObserver} the live fetch sweep reports into; {@code
 * EbFoldingBlockSink} renders {@link #summarize} into the concession banner.
 *
 * <h2>Bounded on purpose — this feeds a 1-second-slot producer's fold path</h2>
 *
 * <ul>
 *   <li><b>Log volume:</b> at most {@link #MAX_LOGGED_ATTEMPTS_PER_EB} per-attempt lines per EB,
 *       then one suppression notice; recording continues silently. A long stall or the 60 s repair
 *       sweep can dial the same EB many times — the record keeps counting, the log does not scroll.
 *   <li><b>Memory:</b> attempts aggregate per (source, outcome) — never a raw list — and at most
 *       {@link #MAX_CAMPAIGNS} EB campaigns are retained, LRU. Steady state (no missing closures)
 *       touches this class not at all.
 * </ul>
 *
 * <p>Campaigns are keyed by the P1 closure identity (announce slot AND EB hash) — two EBs at one
 * announce slot (a slot battle, an equivocating announcer) never share a record. Never throws: the
 * line sink is contained, and {@code summarize} only reads.
 */
public final class LeiosClosureFetchJournal implements LeiosClosureSources.AttemptObserver {

  private static final System.Logger LOG =
      System.getLogger(LeiosClosureFetchJournal.class.getName());

  /** Per-attempt LINES logged per EB before the journal goes record-only (bounded log). */
  static final int MAX_LOGGED_ATTEMPTS_PER_EB = 12;

  /** Distinct EB campaigns retained, LRU (bounded memory). */
  static final int MAX_CAMPAIGNS = 16;

  /** Where the per-attempt lines go — the production default is {@link #LOG}; tests collect. */
  @FunctionalInterface
  interface LineSink {
    void line(System.Logger.Level level, String text);
  }

  private record GroupKey(String source, ClosureFetchOutcome outcome) {}

  private static final class Group {
    long dials;
    long lastElapsedMillis;
  }

  /** One EB's whole fetch campaign, aggregated per (source, outcome). */
  private static final class Campaign {
    long totalDials;
    long totalElapsedMillis;
    final LinkedHashMap<GroupKey, Group> groups = new LinkedHashMap<>();
  }

  /**
   * Whether the dialled source had OFFERED this point when the dial was made — the {@code dial=}
   * stamp on every attempt line: {@code dial=OFFERED} (the source announced it holds this point) or
   * {@code dial=UNOFFERED} (the ladder dialled it without such an announcement).
   *
   * <p>This stamp is the <b>dial provenance</b>, not a failure policy: it says why this source was
   * asked, never what happens when it fails. (It was rendered {@code policy=BLIND} before BF-3,
   * which read as an unnamed degradation policy. What a failed dial leads to is the outcome on the
   * same line — {@link ClosureFetchOutcome} — and an EB whose closure is not held is never voted on
   * and never applied, whatever the provenance.)
   *
   * <p>It is what makes the un-offered fallback measurable instead of assumed. The offer graph
   * keeps un-offered dials deliberately — absence of an offer is evidence about OUR subscription
   * set, not about the network — so the two have to be separable in the record: the expected
   * signature of a working offer graph is {@code EB_ABSENT} collapsing on {@code dial=OFFERED}
   * dials and surviving on {@code dial=UNOFFERED} ones. Pooled, they say nothing.
   *
   * <p>{@link #NO_OFFER_GRAPH} is the default and is honest when the offer graph is off: every dial
   * then IS un-offered.
   */
  @FunctionalInterface
  public interface OfferProvenance {
    boolean offered(DemoPoint point, LeiosClosureSource source);

    /** No offer graph attached: no dial is known to be offered. */
    OfferProvenance NO_OFFER_GRAPH = (point, source) -> false;
  }

  private volatile OfferProvenance provenance = OfferProvenance.NO_OFFER_GRAPH;

  /** Attach the offer-provenance predicate ({@code null} restores "no dial is offered"). */
  public void setOfferProvenance(OfferProvenance provenance) {
    this.provenance = provenance == null ? OfferProvenance.NO_OFFER_GRAPH : provenance;
  }

  private final LineSink sink;

  /** Guarded by {@code this}; access-ordered so summarize/attempted both refresh recency. */
  private final LinkedHashMap<String, Campaign> campaigns =
      new LinkedHashMap<>(MAX_CAMPAIGNS, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Campaign> eldest) {
          return size() > MAX_CAMPAIGNS;
        }
      };

  public LeiosClosureFetchJournal() {
    this(LOG::log);
  }

  LeiosClosureFetchJournal(LineSink sink) {
    this.sink = sink;
  }

  @Override
  public void attempted(
      LeiosClosureSource source, DemoPoint point, ClosureFetchOutcome outcome, long elapsedMillis) {
    long attemptNo;
    synchronized (this) {
      Campaign campaign =
          campaigns.computeIfAbsent(key(point.slot(), point.ebHash()), k -> new Campaign());
      campaign.totalDials++;
      campaign.totalElapsedMillis += Math.max(0, elapsedMillis);
      Group group =
          campaign.groups.computeIfAbsent(
              new GroupKey(source.toString(), outcome), k -> new Group());
      group.dials++;
      group.lastElapsedMillis = elapsedMillis;
      attemptNo = campaign.totalDials;
    }
    try {
      if (attemptNo <= MAX_LOGGED_ATTEMPTS_PER_EB) {
        sink.line(
            outcome.held() ? System.Logger.Level.INFO : System.Logger.Level.WARNING,
            String.format(
                "🌿 Leios closure fetch attempt #%d: EB %s (announce slot %d) source %s → %s (%s)"
                    + " in %d ms dial=%s",
                attemptNo,
                shortHex(point.ebHash()),
                point.slot(),
                source,
                outcome.name(),
                outcome.detail(),
                elapsedMillis,
                dialProvenance(point, source)));
      } else if (attemptNo == MAX_LOGGED_ATTEMPTS_PER_EB + 1) {
        sink.line(
            System.Logger.Level.WARNING,
            String.format(
                "🌿 Leios closure fetch attempt #%d+: EB %s (announce slot %d) — further attempts"
                    + " are recorded (and summarized at any concession) but not logged"
                    + " individually.",
                attemptNo, shortHex(point.ebHash()), point.slot()));
      }
    } catch (RuntimeException sinkBug) {
      // Observability must never cost the fold — the record above is already written.
    }
  }

  /**
   * The whole recorded campaign for one EB, one line: {@code "12 dial(s) across 2 source(s), 60122
   * ms in-dial: a:3001:164 → NO_EB_REPLY ×6 (last 10003 ms); b:3001:164 → CONNECT_FAILED ×6 (last
   * 21 ms)"}. Empty when this EB was never dialled (the caller keeps its historical bare count) —
   * and empty is also what a long-evicted campaign returns, which is the bounded-memory trade
   * documented above.
   */
  public synchronized String summarize(long announceSlot, byte[] ebHash) {
    Campaign campaign = campaigns.get(key(announceSlot, ebHash));
    if (campaign == null) {
      return "";
    }
    long distinctSources =
        campaign.groups.keySet().stream().map(GroupKey::source).distinct().count();
    StringBuilder sb =
        new StringBuilder()
            .append(campaign.totalDials)
            .append(" dial(s) across ")
            .append(distinctSources)
            .append(" source(s), ")
            .append(campaign.totalElapsedMillis)
            .append(" ms in-dial: ");
    boolean firstGroup = true;
    for (Map.Entry<GroupKey, Group> e : campaign.groups.entrySet()) {
      if (!firstGroup) {
        sb.append("; ");
      }
      firstGroup = false;
      sb.append(e.getKey().source())
          .append(" → ")
          .append(e.getKey().outcome().name())
          .append(" ×")
          .append(e.getValue().dials)
          .append(" (last ")
          .append(e.getValue().lastElapsedMillis)
          .append(" ms)");
    }
    return sb.toString();
  }

  /** {@code OFFERED} iff this source had offered this point; {@code UNOFFERED} otherwise. */
  private String dialProvenance(DemoPoint point, LeiosClosureSource source) {
    try {
      return provenance.offered(point, source) ? "OFFERED" : "UNOFFERED";
    } catch (RuntimeException provenanceBug) {
      return "UNOFFERED"; // observability must never cost the fold
    }
  }

  private static String key(long announceSlot, byte[] ebHash) {
    return announceSlot + ":" + (ebHash == null ? "?" : HexFormat.of().formatHex(ebHash));
  }

  private static String shortHex(byte[] bytes) {
    if (bytes == null) {
      return "?";
    }
    String hex = HexFormat.of().formatHex(bytes);
    return hex.length() <= 12 ? hex : hex.substring(0, 12);
  }
}
