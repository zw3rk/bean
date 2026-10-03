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
package com.zw3rk.bean.network.mux;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * <b>A peer EOF must say WHERE it landed, and the N2C bearer must not warn about its own normal
 * end-of-session.</b>
 *
 * <p>Observed on the magic-164 producer on 2026-09-11: {@code mux[?] terminated PEER after 30 ms (4
 * SDUs, 165 bytes) ... bearer reached end of stream (peer closed) after 0/8 bytes} at ~33/s —
 * 237,845 of the 263,659 lines in a two-hour window, about 720 MB/day, on a host at 94% disk. The
 * source was one local tool opening {@code node.socket}, running a single LocalStateQuery, and
 * exiting: the normal life of an N2C client. Two defects made it unreadable AND unattributable:
 *
 * <ul>
 *   <li>{@code NodeToClientServer} was the only Mux construction site that never set a peer label,
 *       so the line said {@code mux[?]} and named no client.
 *   <li>{@code quietTermination} classified it as a real conversation dropped by the peer, because
 *       it had no way to tell a frame-boundary EOF from a truncated one, nor an N2C bearer from an
 *       N2N one.
 * </ul>
 *
 * <p>The suppression must stay narrow: a truncated close, and any N2N close, still log.
 */
final class Regression_leios_n2c_idle_close_is_not_a_fault {

  /** A bearer that yields {@code available} bytes and then EOF, so a read can straddle the end. */
  private static StreamBearer bearerYielding(int available) {
    return new StreamBearer(
        new ByteArrayInputStream(new byte[available]), new ByteArrayOutputStream());
  }

  @Test
  @DisplayName("(+) EOF on a frame boundary is marked idle; the message is unchanged")
  void frameBoundaryEofIsMarkedIdle() {
    MuxException thrown =
        assertThrows(MuxException.class, () -> bearerYielding(0).readFully(new byte[8], 0, 8));

    assertTrue(
        thrown.idlePeerClose(),
        "read==0 means the peer hung up between SDUs — it finished what it was saying");
    assertEquals(
        "bearer reached end of stream (peer closed) after 0/8 bytes",
        thrown.getMessage(),
        "the operator-visible text must not drift; only the typed marker is new");
  }

  @Test
  @DisplayName("(-) EOF MID-FRAME is a truncated SDU and must NOT be marked idle")
  void midFrameEofIsNotIdle() {
    MuxException thrown =
        assertThrows(MuxException.class, () -> bearerYielding(3).readFully(new byte[8], 0, 8));

    assertFalse(
        thrown.idlePeerClose(), "3 of 8 header bytes read is a truncated frame, which is abnormal");
    assertTrue(thrown.getMessage().contains("after 3/8 bytes"));
  }

  @Test
  @DisplayName("the live shape: 4 SDUs, peer-closed, N2C, frame boundary — suppressed")
  void theObservedProducerShapeIsSuppressed() {
    // Exactly what the producer logged 237,845 times.
    assertTrue(Mux.quietTermination(4, false, true, true));
  }

  @Test
  @DisplayName("the same shape on an N2N bearer still logs")
  void theSameShapeOnN2nStillLogs() {
    assertFalse(Mux.quietTermination(4, false, false, true));
  }

  @Test
  @DisplayName("localClient() is fluent and off by default")
  void localClientMarkerIsOptIn() {
    Mux plain = new Mux(bearerYielding(0));
    Mux marked = new Mux(bearerYielding(0)).localClient();

    assertEquals("?", plain.peerLabel(), "an unlabelled mux still reports the sentinel");
    assertEquals(marked, marked.localClient(), "fluent: returns itself for chaining");
    // The marker is private; its effect is the predicate above. What is asserted here is that
    // opting in does not disturb the label, which is set independently at the accept site.
    assertEquals("?", marked.peerLabel());
  }
}
