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
package com.zw3rk.bean.node.mithril.history;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.mithril.ImmutableFileReconstructor;
import com.zw3rk.bean.node.mithril.MithrilVerificationException;
import java.io.IOException;
import java.net.SocketException;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * The bounded retry of a network-class fetch failure that outlasts the CDN client's own retries
 * (the live full-mainnet backfill stopped for 5.5 h on one "Connection reset").
 */
final class RetryingChunkSourceTest {

  private static final ImmutableFileReconstructor.Trio TRIO =
      new ImmutableFileReconstructor.Trio(new byte[1], new byte[2], new byte[3]);

  /** A fake clock that only moves when the fake sleep is called. */
  private static final class Clock {
    long nanos;
    final List<Duration> sleeps = new ArrayList<>();

    void sleep(Duration d) {
      sleeps.add(d);
      nanos += d.toNanos();
    }
  }

  private static RetryingChunkSource retrying(
      ImmutableChunkSource inner, Duration window, Clock clock, List<String> warnings) {
    return new RetryingChunkSource(
        inner,
        window,
        Duration.ofSeconds(5),
        Duration.ofSeconds(60),
        warnings::add,
        clock::sleep,
        () -> clock.nanos);
  }

  /** Fails with the given exceptions in order, then answers. */
  private static ImmutableChunkSource failingThenOk(AtomicInteger calls, IOException... failures) {
    return chunk -> {
      int n = calls.getAndIncrement();
      if (n < failures.length) {
        throw failures[n];
      }
      return TRIO;
    };
  }

  @Test
  void aConnectionResetIsRetriedWithAWarningPerAttemptThenSucceeds() throws IOException {
    AtomicInteger calls = new AtomicInteger();
    Clock clock = new Clock();
    List<String> warnings = new ArrayList<>();
    ImmutableChunkSource src =
        retrying(
            failingThenOk(
                calls,
                new SocketException("Connection reset"),
                new SocketException("Connection reset")),
            Duration.ofMinutes(30),
            clock,
            warnings);
    assertSame(TRIO, src.fetch(7));
    assertEquals(3, calls.get());
    assertEquals(2, warnings.size());
    assertTrue(warnings.get(0).startsWith("WARNING"), warnings.get(0));
    assertTrue(warnings.get(0).contains("chunk 7"), warnings.get(0));
    assertEquals(List.of(Duration.ofSeconds(5), Duration.ofSeconds(10)), clock.sleeps);
  }

  @Test
  void backoffDoublesUpToTheCap() throws IOException {
    AtomicInteger calls = new AtomicInteger();
    Clock clock = new Clock();
    IOException[] fails = new IOException[6];
    java.util.Arrays.fill(fails, new HttpTimeoutException("request timed out"));
    retrying(failingThenOk(calls, fails), Duration.ofHours(1), clock, new ArrayList<>()).fetch(1);
    assertEquals(
        List.of(5L, 10L, 20L, 40L, 60L, 60L),
        clock.sleeps.stream().map(Duration::toSeconds).toList());
  }

  @Test
  void aNetworkClassCauseInsideAnotherIoExceptionIsRetried() throws IOException {
    AtomicInteger calls = new AtomicInteger();
    ImmutableChunkSource src =
        retrying(
            failingThenOk(calls, new IOException("reading chunk", new SocketException("reset"))),
            Duration.ofMinutes(1),
            new Clock(),
            new ArrayList<>());
    assertSame(TRIO, src.fetch(1));
    assertEquals(2, calls.get());
  }

  @Test
  void aServerErrorIsRetriedButAClientErrorIsNot() throws IOException {
    AtomicInteger c5 = new AtomicInteger();
    assertSame(
        TRIO,
        retrying(
                failingThenOk(c5, new IOException("chunk 3 (u) -> HTTP 503")),
                Duration.ofMinutes(1),
                new Clock(),
                new ArrayList<>())
            .fetch(3));
    assertEquals(2, c5.get());

    AtomicInteger c4 = new AtomicInteger();
    IOException e =
        assertThrows(
            IOException.class,
            () ->
                retrying(
                        failingThenOk(c4, new IOException("chunk 3 (u) -> HTTP 404")),
                        Duration.ofMinutes(1),
                        new Clock(),
                        new ArrayList<>())
                    .fetch(3));
    assertEquals(1, c4.get());
    assertTrue(e.getMessage().contains("404"));
  }

  @Test
  void aVerificationFailureIsNeverRetried() {
    AtomicInteger calls = new AtomicInteger();
    Clock clock = new Clock();
    ImmutableChunkSource src =
        retrying(
            chunk -> {
              calls.incrementAndGet();
              throw new MithrilVerificationException("digest list is not certified");
            },
            Duration.ofHours(1),
            clock,
            new ArrayList<>());
    assertThrows(MithrilVerificationException.class, () -> src.fetch(1));
    assertEquals(1, calls.get());
    assertTrue(clock.sleeps.isEmpty());
  }

  @Test
  void anOtherIoFailureIsNeverRetried() {
    AtomicInteger calls = new AtomicInteger();
    ImmutableChunkSource src =
        retrying(
            failingThenOk(calls, new IOException("no .primary entry in the archive")),
            Duration.ofHours(1),
            new Clock(),
            new ArrayList<>());
    assertThrows(IOException.class, () -> src.fetch(1));
    assertEquals(1, calls.get());
  }

  @Test
  void theRetryStopsWhenTheWallClockWindowIsUsedUpAndThrowsTheLastFailure() {
    AtomicInteger calls = new AtomicInteger();
    Clock clock = new Clock();
    List<String> warnings = new ArrayList<>();
    ImmutableChunkSource src =
        retrying(
            chunk -> {
              calls.incrementAndGet();
              throw new SocketException("Connection reset");
            },
            Duration.ofMinutes(2),
            clock,
            warnings);
    SocketException e = assertThrows(SocketException.class, () -> src.fetch(1));
    assertEquals("Connection reset", e.getMessage());
    assertTrue(clock.nanos <= Duration.ofMinutes(2).toNanos(), "never sleeps past the window");
    assertTrue(calls.get() > 2 && calls.get() < 20, "bounded: " + calls.get());
    assertEquals(calls.get() - 1, warnings.size());
  }

  @Test
  void aZeroWindowTurnsTheRetryOff() {
    AtomicInteger calls = new AtomicInteger();
    ImmutableChunkSource src =
        retrying(
            failingThenOk(calls, new SocketException("Connection reset")),
            Duration.ZERO,
            new Clock(),
            new ArrayList<>());
    assertThrows(SocketException.class, () -> src.fetch(1));
    assertEquals(1, calls.get());
    assertFalse(src == null);
  }

  @Test
  void bothToolsDefaultToTheFastPathAndTheRetryIsOnByDefault() {
    String[] base = {"--to-chunk", "9", "--work-dir", "/tmp/w", "--digests-file", "/tmp/d.json"};
    MithrilHistoryBackfillMain.Args a = MithrilHistoryBackfillMain.parseArgs(base);
    assertEquals(8, a.fetchThreads());
    assertFalse(a.perRangeFsync(), "one range-store commit per chunk is the default");
    assertEquals(Duration.ofMinutes(30), a.fetchRetryWindow());
    String[] off = java.util.Arrays.copyOf(base, base.length + 2);
    off[base.length] = "--fetch-retry-minutes";
    off[base.length + 1] = "0";
    assertEquals(Duration.ZERO, MithrilHistoryBackfillMain.parseArgs(off).fetchRetryWindow());
  }
}
