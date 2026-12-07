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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.Point;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Wave 3 batch J4 relay rows: AD162, AD163, AD164, AD165. */
final class Regression_w3_j4_relay_rows {

  private static final Duration HUGE = Duration.ofSeconds(Long.MAX_VALUE / 2);

  // AD162 (+): well-formed flags parse.
  @Test
  void ad162WellFormedFlagsParse() {
    N2nPeerHealth.ProbeArgs a =
        N2nPeerHealth.parseProbeArgs(
            new String[] {"--region", "ams", "--timeout", "3", "--table", "--tip", "5:abcd", "net:h:3001:42"},
            "-");
    assertEquals("ams", a.region());
    assertEquals(Duration.ofSeconds(3), a.timeout());
    assertTrue(a.asTable());
    assertEquals(5L, a.ourTip().slotNo());
    assertEquals(1, a.targets().size());
  }

  // AD162 (-): a trailing flag or a malformed --tip is an IllegalArgumentException (usage), not a
  // raw ArrayIndexOutOfBounds.
  @Test
  void ad162TrailingOrMalformedFlagIsAUsageError() {
    for (String[] bad :
        new String[][] {
          {"--region"}, {"--timeout"}, {"--tip"}, {"--tip", "nocolon"}, {"--tip", "x:ab"}, {"--timeout", "z"}
        }) {
      assertThrows(IllegalArgumentException.class, () -> N2nPeerHealth.parseProbeArgs(bad, "-"));
    }
  }

  // AD163 (+): a 32-byte nonce decodes.
  @Test
  void ad163ThirtyTwoByteNonceDecodes() {
    byte[] cbor = new CborWriter().writeBytes(new byte[RelayAuth.NONCE_SIZE]).toByteArray();
    assertEquals(RelayAuth.NONCE_SIZE, RelayAuth.Challenge.decode(cbor).nonce().length);
  }

  // AD163 (-/regression): any other length is refused before respond() could sign it.
  @Test
  void ad163WrongLengthNonceIsRefused() {
    for (int len : new int[] {0, 1, 31, 33, 4096}) {
      byte[] cbor = new CborWriter().writeBytes(new byte[len]).toByteArray();
      assertThrows(IllegalArgumentException.class, () -> RelayAuth.Challenge.decode(cbor));
    }
  }

  // AD164/AD165 (+): an ordinary timeout converts exactly.
  @Test
  void ad164OrdinaryTimeoutConvertsExactly() {
    assertEquals(5_000_000_000L, RelayHealthCheck.saturatedNanos(Duration.ofSeconds(5)));
  }

  // AD164/AD165 (-/regression): an overflowing timeout saturates; connect timeout stays sane; the
  // gate returns a verdict instead of throwing.
  @Test
  void ad164ad165HugeTimeoutSaturatesInsteadOfThrowing() {
    long n = RelayHealthCheck.saturatedNanos(HUGE);
    assertTrue(n > 0 && n <= Long.MAX_VALUE / 4);
    assertEquals(Integer.MAX_VALUE, RelayHealthCheck.connectTimeoutMillis(HUGE));
    RelayProducerHealthGate.Verdict v =
        RelayProducerHealthGate.waitForHealthy(
            List.of(), 42L, () -> Point.ORIGIN, HUGE, Duration.ofSeconds(1), Duration.ofMillis(1), null);
    assertTrue(v.healthy(), "no endpoints configured is healthy; the point is that it returns");
  }
}
