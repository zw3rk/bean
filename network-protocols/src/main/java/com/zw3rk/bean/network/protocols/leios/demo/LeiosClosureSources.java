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
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;

/**
 * The ordered set of peers an EB tx closure may be fetched from — <b>primary first</b>.
 *
 * <p><b>Why this exists.</b> Until 2026-08-26 every closure fetch — all six {@link
 * LeiosClosurePuller} ladder rungs <em>and</em> the targeted CertRB backstop — dialed the single
 * {@code --target} upstream. One transient miss was therefore unrecoverable: on 2026-08-25 the
 * closure for EB {@code 9db9c96f625f} (announce slot 1581003) could not be obtained inside the
 * ~40 s ladder budget, the certifying RB at slot 1581015 applied BODY-ONLY, and the local UTxO/σ
 * diverged from the chain. The cost was 59 consecutive orphaned forges and a terminal vote/certify
 * suspension that only a from-genesis rebuild cleared. The data was never actually gone — the same
 * host served that closure fine during the rebuild — so a second source would have prevented all
 * of it.
 *
 * <h2>Two policies, because the two callers have different budgets</h2>
 *
 * <ul>
 *   <li>{@link #rotatingDialer} — <b>one source per rung</b>. The ladder's early rungs live inside
 *       the vote window with a 1.5 s per-reply bound; sweeping N sources serially inside one rung
 *       would spend N × 1.5 s and eat the next rung's slot, silently breaking the front-loaded
 *       schedule {@link LeiosClosurePuller} documents. Rotating keeps every rung's cost identical
 *       to the single-source case while still reaching every source across the six rungs.
 *   <li>{@link #sweep} — <b>every source, in order, until one answers</b>. Used by the targeted
 *       CertRB backstop, which runs after the vote window is already lost. There is no schedule
 *       left to protect there, so breadth beats timing.
 * </ul>
 *
 * <p>Duplicates collapse by value: passing the same host as both {@code --target} and {@code
 * --peers} (exactly how the magic-164 producer is configured) must not dial it twice.
 */
public final class LeiosClosureSources {

  private final List<LeiosClosureSource> sources;

  /**
   * Fetches {@code point}'s closure from ONE named source. Must never throw — an upstream
   * error-kill is an expected outcome — but a violation is contained here anyway, because a
   * throwing source must not cost the remaining sources their turn.
   */
  @FunctionalInterface
  public interface SourceFetcher {
    boolean fetch(LeiosClosureSource source, DemoPoint point, long replyTimeoutNanos);
  }

  private LeiosClosureSources(List<LeiosClosureSource> sources) {
    this.sources = List.copyOf(sources);
  }

  /**
   * The primary ({@code --target}) followed by {@code extras} in the order given, de-duplicated.
   * A null entry in {@code extras} is skipped so a partially-configured peer list cannot NPE the
   * fold path; a null {@code primary} is a wiring bug and fails loudly.
   */
  public static LeiosClosureSources of(
      LeiosClosureSource primary, Collection<LeiosClosureSource> extras) {
    Objects.requireNonNull(primary, "primary closure source");
    LinkedHashSet<LeiosClosureSource> ordered = new LinkedHashSet<>();
    ordered.add(primary);
    if (extras != null) {
      for (LeiosClosureSource extra : extras) {
        if (extra != null) {
          ordered.add(extra);
        }
      }
    }
    return new LeiosClosureSources(new ArrayList<>(ordered));
  }

  /** Just the primary — the pre-2026-08-26 behaviour, kept for callers with nothing else to try. */
  public static LeiosClosureSources single(LeiosClosureSource primary) {
    return of(primary, List.of());
  }

  /** The sources in dial order, primary first. */
  public List<LeiosClosureSource> all() {
    return sources;
  }

  /** How many distinct sources will be dialed. */
  public int size() {
    return sources.size();
  }

  /**
   * Try every source in order, stopping at the first that reports the closure held. Returns {@code
   * false} only when all of them missed. Never throws.
   */
  public boolean sweep(DemoPoint point, long replyTimeoutNanos, SourceFetcher fetcher) {
    for (LeiosClosureSource source : sources) {
      if (attempt(source, point, replyTimeoutNanos, fetcher)) {
        return true;
      }
    }
    return false;
  }

  /**
   * A {@link LeiosClosurePuller.Dialer} that dials source {@code attempt % size()} — one source per
   * ladder rung, so each rung costs exactly one dial (see the class doc). The 2-arg legacy form
   * routes to the primary, preserving the original contract for callers that have no rung index.
   */
  public LeiosClosurePuller.Dialer rotatingDialer(SourceFetcher fetcher) {
    return new LeiosClosurePuller.Dialer() {
      @Override
      public boolean pull(DemoPoint point, long replyTimeoutNanos) {
        return pull(point, replyTimeoutNanos, 0);
      }

      @Override
      public boolean pull(DemoPoint point, long replyTimeoutNanos, int attempt) {
        LeiosClosureSource source = sources.get(Math.floorMod(attempt, sources.size()));
        return LeiosClosureSources.this.attempt(source, point, replyTimeoutNanos, fetcher);
      }
    };
  }

  private boolean attempt(
      LeiosClosureSource source, DemoPoint point, long replyTimeoutNanos, SourceFetcher fetcher) {
    try {
      return fetcher.fetch(source, point, replyTimeoutNanos);
    } catch (RuntimeException contractViolation) {
      // The SourceFetcher contract is never-throw. Containing it here is the whole point: the
      // fault this class exists to fix was one bad source ending the acquisition entirely.
      return false;
    }
  }
}
