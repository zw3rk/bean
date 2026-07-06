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

import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link TipArrival} — the structured per-block arrival line the relay emits the
 * instant a new block enters its served window (the tip-diffusion wavefront's raw signal, TW-1).
 *
 * <p>Positive: {@link TipArrival#logLine()} renders the greppable line and {@link TipArrival#parse}
 * round-trips it (incl. through a fly-log style prefix). Negative: a non-arrival / malformed line
 * is {@link Optional#empty()}, never a bogus record.
 */
final class TipArrivalTest {

  @Test
  void logLineIsGreppableAndParsesBack() {
    TipArrival a = new TipArrival("preview", 50000, 1000000, "aabbccdd", "pull", 1667656042123L);
    String line = a.logLine();
    assertTrue(line.contains("[tip-arrival]"), line);
    assertTrue(line.contains("net=preview"), line);
    assertTrue(line.contains("blk=50000"), line);
    assertTrue(line.contains("slot=1000000"), line);
    assertTrue(line.contains("hash=aabbccdd"), line);
    assertTrue(line.contains("via=pull"), line);
    assertTrue(line.contains("tms=1667656042123"), line);

    TipArrival back = TipArrival.parse(line).orElseThrow();
    assertEquals(a, back);
  }

  @Test
  void parsesThroughAFlyLogPrefix() {
    // fly-log JSON delivers the raw message; a scraper may still prefix a timestamp/level. The
    // parser
    // locates the marker, so leading noise is tolerated.
    String prefixed =
        "2022-11-05T12:00:30Z info  📥 [tip-arrival] net=preprod blk=90000 slot=11972742"
            + " hash=deadbeef via=push tms=42";
    TipArrival a = TipArrival.parse(prefixed).orElseThrow();
    assertEquals("preprod", a.net());
    assertEquals(90000, a.blockNo());
    assertEquals(11972742, a.slot());
    assertEquals("deadbeef", a.hash8());
    assertEquals("push", a.via());
    assertEquals(42, a.timestampMillis());
  }

  @Test
  void hash8IsTheFirstFourBytes() {
    byte[] hash = new byte[] {(byte) 0xaa, (byte) 0xbb, (byte) 0xcc, (byte) 0xdd, 0x11, 0x22};
    assertEquals("aabbccdd", TipArrival.hash8(hash));
  }

  @Test
  void aNonArrivalLineIsEmpty() {
    assertTrue(TipArrival.parse("💓 [relay preview] tip slot=1 blk=2 Δ=0 | peers").isEmpty());
    assertTrue(TipArrival.parse("").isEmpty());
    assertTrue(TipArrival.parse(null).isEmpty());
  }

  @Test
  void aMarkedButMalformedLineIsEmpty() {
    // marker present but a required numeric field missing / non-numeric ⇒ no bogus record.
    assertTrue(
        TipArrival.parse("📥 [tip-arrival] net=preview blk=nope slot=1 hash=aa via=pull tms=1")
            .isEmpty());
    assertTrue(
        TipArrival.parse("📥 [tip-arrival] net=preview blk=1 slot=1 hash=aa via=pull").isEmpty());
  }
}
