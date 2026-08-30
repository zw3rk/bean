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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The closure fetch must not depend on ONE peer. On 2026-08-25 a single transient miss against the
 * sole {@code --target} upstream (EB 9db9c96f625f, cert slot 1581015) folded a CertRB BODY-ONLY,
 * diverged the ledger, and cost 59 consecutive orphaned forges plus a day of suspended voting.
 */
final class LeiosClosureSourcesTest {

  private static final DemoPoint POINT = new DemoPoint(1581003, new byte[] {1, 2, 3});

  private static final LeiosClosureSource A = new LeiosClosureSource("a.example", 3001, 164);
  private static final LeiosClosureSource B = new LeiosClosureSource("b.example", 3001, 164);
  private static final LeiosClosureSource C = new LeiosClosureSource("c.example", 3001, 164);

  /** Records every (source, attempt) dial and answers from a scripted set of winners. */
  private static final class RecordingFetcher implements LeiosClosureSources.SourceFetcher {
    final List<String> dialed = new ArrayList<>();
    final List<LeiosClosureSource> winners;

    RecordingFetcher(LeiosClosureSource... winners) {
      this.winners = List.of(winners);
    }

    @Override
    public boolean fetch(LeiosClosureSource source, DemoPoint point, long replyTimeoutNanos) {
      dialed.add(source.host());
      return winners.contains(source);
    }
  }

  @Test
  @DisplayName("(+) the primary is tried first and alone when it answers")
  void primaryFirstAndAloneOnSuccess() {
    RecordingFetcher fetcher = new RecordingFetcher(A);
    LeiosClosureSources sources = LeiosClosureSources.of(A, List.of(B, C));

    assertTrue(sources.sweep(POINT, 1_000, fetcher));
    assertEquals(List.of("a.example"), fetcher.dialed, "a healthy primary must not fan out");
  }

  @Test
  @DisplayName("(+) THE FIX: a failing primary falls back to the next source")
  void failingPrimaryFallsBackToTheNextSource() {
    RecordingFetcher fetcher = new RecordingFetcher(B);
    LeiosClosureSources sources = LeiosClosureSources.of(A, List.of(B, C));

    assertTrue(sources.sweep(POINT, 1_000, fetcher));
    assertEquals(
        List.of("a.example", "b.example"),
        fetcher.dialed,
        "the sweep stops at the first source that answers");
  }

  @Test
  @DisplayName("(-) the pre-fix behaviour: one source, one miss, no closure")
  void singleSourceMissStillGivesUp() {
    RecordingFetcher fetcher = new RecordingFetcher();
    LeiosClosureSources sources = LeiosClosureSources.of(A, List.of());

    assertFalse(sources.sweep(POINT, 1_000, fetcher));
    assertEquals(List.of("a.example"), fetcher.dialed);
  }

  @Test
  @DisplayName("(-) every source missing is still a miss, but every source was asked")
  void allSourcesMissing() {
    RecordingFetcher fetcher = new RecordingFetcher();
    LeiosClosureSources sources = LeiosClosureSources.of(A, List.of(B, C));

    assertFalse(sources.sweep(POINT, 1_000, fetcher));
    assertEquals(List.of("a.example", "b.example", "c.example"), fetcher.dialed);
  }

  @Test
  @DisplayName("(+) duplicates collapse — darwin-2 passes the same host as --target AND --peers")
  void duplicateSourcesAreCollapsed() {
    RecordingFetcher fetcher = new RecordingFetcher();
    LeiosClosureSources sources =
        LeiosClosureSources.of(A, List.of(A, B, new LeiosClosureSource("a.example", 3001, 164)));

    assertFalse(sources.sweep(POINT, 1_000, fetcher));
    assertEquals(
        List.of("a.example", "b.example"),
        fetcher.dialed,
        "the same endpoint is never dialed twice");
    assertEquals(2, sources.size());
  }

  @Test
  @DisplayName("(+) a fetcher that throws is a miss, not an aborted sweep")
  void throwingFetcherDoesNotAbortTheSweep() {
    List<String> dialed = new ArrayList<>();
    LeiosClosureSources.SourceFetcher exploding =
        (source, point, timeout) -> {
          dialed.add(source.host());
          if (source.equals(A)) {
            throw new IllegalStateException("upstream error-kill");
          }
          return source.equals(C);
        };

    assertTrue(LeiosClosureSources.of(A, List.of(B, C)).sweep(POINT, 1_000, exploding));
    assertEquals(List.of("a.example", "b.example", "c.example"), dialed);
  }

  @Test
  @DisplayName("(+) the ladder rotates one source per rung, so a rung's reply budget is honest")
  void ladderRotatesOneSourcePerRung() {
    RecordingFetcher fetcher = new RecordingFetcher();
    LeiosClosureSources sources = LeiosClosureSources.of(A, List.of(B, C));
    LeiosClosurePuller.Dialer dialer = sources.rotatingDialer(fetcher);

    for (int rung = 0; rung < 5; rung++) {
      dialer.pull(POINT, 1_000, rung);
    }

    // Rung n dials source n % 3 — never a serial sweep, which would blow the rung's 1.5 s window.
    assertEquals(
        List.of("a.example", "b.example", "c.example", "a.example", "b.example"), fetcher.dialed);
  }

  @Test
  @DisplayName("(+) the legacy 2-arg Dialer still routes to the primary (contract preserved)")
  void legacyTwoArgDialerRoutesToPrimary() {
    RecordingFetcher fetcher = new RecordingFetcher(A);
    LeiosClosurePuller.Dialer dialer =
        LeiosClosureSources.of(A, List.of(B)).rotatingDialer(fetcher);

    assertTrue(dialer.pull(POINT, 1_000));
    assertEquals(List.of("a.example"), fetcher.dialed);
  }

  @Test
  @DisplayName("(-) a null primary is a wiring bug, not a silent no-source fetcher")
  void nullPrimaryIsRejected() {
    assertThrows(NullPointerException.class, () -> LeiosClosureSources.of(null, List.of(A)));
  }
}
