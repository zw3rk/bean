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
package com.zw3rk.bean.node.relay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.function.IntSupplier;
import org.junit.jupiter.api.Test;

/**
 * Small relay-egress defects: ZD106 (era tag of pushed txs), ZD107 (served-tip failure log rate),
 * ZD226 (served-tip gauge re-anchor on reconnect) and ZD227 (zero probe timeout).
 */
final class Regression_zd106_zd107_zd226_zd227_relay_egress {

  private static final long SECOND = 1_000_000_000L;

  private static ChainReader failingReader() {
    return new ChainReader() {
      @Override
      public Tip tip() {
        throw new IllegalStateException("store is closed");
      }

      @Override
      public Optional<Point> findIntersect(List<Point> points) {
        return Optional.empty();
      }

      @Override
      public Optional<ServedHeader> nextHeader(Point cursor) {
        return Optional.empty();
      }

      @Override
      public Optional<byte[]> block(Point point) {
        return Optional.empty();
      }
    };
  }

  private static String stderrOf(Runnable call) {
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    PrintStream saved = System.err;
    try {
      System.setErr(new PrintStream(err, true));
      call.run();
    } finally {
      System.setErr(saved);
    }
    return err.toString();
  }

  private static int count(String haystack, String needle) {
    int n = 0;
    for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + 1)) {
      n++;
    }
    return n;
  }

  private static RelayUpstreamClient.ServeSpec spec(IntSupplier era) {
    return new RelayUpstreamClient.ServeSpec(
        "h", 1, 164L, new byte[32], null, null, null, () -> false, 1, null, null, null, null, era);
  }

  /** (-) ZD106: a supplied live-tip era is what the pushed txs are tagged with. */
  @Test
  void theLiveTipEraIsUsedForPushedTxs() {
    assertEquals(7, spec(() -> 7).eraIndexOrConway().getAsInt());
  }

  /** (+) ZD106: with no supplier the legacy Conway tag remains. */
  @Test
  void withoutASupplierTheEraIsConway() {
    assertEquals(TxSubmission2.CONWAY_ERA, spec(null).eraIndexOrConway().getAsInt());
  }

  /** (-) ZD107: a persistently failing reader logs once per interval, not once per call. */
  @Test
  void aFailingTipReadIsRateLimited() {
    RelayEgressStatus status = new RelayEgressStatus("h", 1, 0);
    String log =
        stderrOf(
            () -> {
              for (int i = 0; i < 20; i++) { // 20 s of one-second park-loop ticks
                assertEquals(
                    -1L, RelayUpstreamClient.servedTipBlockNo(failingReader(), status, i * SECOND));
              }
            });
    assertEquals(1, count(log, "served-tip read failed"), log);
  }

  /** (+) ZD107: once the interval has passed, and after a success, the failure logs again. */
  @Test
  void aFailureLogsAgainAfterTheIntervalAndAfterARecovery() {
    RelayEgressStatus status = new RelayEgressStatus("h", 1, 0);
    long interval = 31 * SECOND;
    String log =
        stderrOf(
            () -> {
              RelayUpstreamClient.servedTipBlockNo(failingReader(), status, 0);
              RelayUpstreamClient.servedTipBlockNo(failingReader(), status, interval);
              status.tipReadOk();
              RelayUpstreamClient.servedTipBlockNo(failingReader(), status, interval + SECOND);
            });
    assertEquals(3, count(log, "served-tip read failed"), log);
  }

  /** (-) ZD226: after a reconnect at an unchanged tip the served-tip age restarts. */
  @Test
  void markUpReAnchorsTheServedTipAge() {
    RelayEgressStatus status = new RelayEgressStatus("h", 1, 0);
    status.markUp(0);
    status.markServed(5, 0);
    status.markDown("dropped", 100 * SECOND);
    status.markUp(200 * SECOND);
    status.markServed(5, 200 * SECOND); // same tip as before the drop
    assertEquals(0L, status.lastServedAgeMillis(200 * SECOND));
    assertEquals(5L, status.lastServedBlockNo());
  }

  /** (+) ZD226: within one session an unchanged tip still ages. */
  @Test
  void anUnchangedTipStillAgesWithinASession() {
    RelayEgressStatus status = new RelayEgressStatus("h", 1, 0);
    status.markUp(0);
    status.markServed(5, 0);
    status.markServed(5, 60 * SECOND);
    assertEquals(60_000L, status.lastServedAgeMillis(60 * SECOND));
  }

  /** (-) ZD227: a zero probe budget must not become an infinite connect. */
  @Test
  void aZeroProbeTimeoutIsAFiniteConnectTimeout() {
    assertTrue(RelayHealthCheck.connectTimeoutMillis(Duration.ZERO) >= 1);
    assertTrue(RelayHealthCheck.connectTimeoutMillis(Duration.ofNanos(5)) >= 1);
  }

  /** (+) ZD227: an ordinary budget is passed through. */
  @Test
  void anOrdinaryProbeTimeoutIsUnchanged() {
    assertEquals(8_000, RelayHealthCheck.connectTimeoutMillis(Duration.ofSeconds(8)));
  }
}
