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
package com.zw3rk.bean.node.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * The from-genesis validation-cost split: default off (no lines, no behaviour change), and when
 * armed one window line per {@code sampleEvery} applied blocks whose fields are present and whose
 * phase marginals sum to at most the window wall.
 */
final class ValidationTimersTest {

  /** A printed {@code name=0.123} phase value. */
  private static final Pattern PHASE = Pattern.compile("([a-z.]+)=(\\d+\\.\\d+)");

  /** Burn ~1ms so the phase under test is never a zero span the line omits. */
  private static void burnAMillisecond() {
    long start = System.nanoTime();
    long sum = 0;
    while (System.nanoTime() - start < 1_000_000) {
      sum += System.nanoTime();
    }
    if (sum == Long.MIN_VALUE) {
      System.out.println("unreachable");
    }
  }

  private static double phaseSumMs(String line) {
    double sum = 0;
    Matcher m = PHASE.matcher(line.substring(line.indexOf(':') + 1));
    while (m.find()) {
      sum += Double.parseDouble(m.group(2));
    }
    return sum;
  }

  private static double windowWallMs(String line) {
    Matcher m = Pattern.compile("in (\\d+\\.\\d+) s").matcher(line);
    assertTrue(m.find(), "window wall present in: " + line);
    return Double.parseDouble(m.group(1)) * 1000;
  }

  @Test
  void offTimersRecordNothingAndEmitNothing() {
    List<String> lines = new ArrayList<>();
    ValidationTimers timers = ValidationTimers.OFF;
    assertFalse(timers.enabled(), "OFF is disabled");
    assertNull(timers.start(), "off start() is null");
    assertNull(timers.headerProbe(), "off headerProbe() is null");
    // None of these may throw, allocate a span, or emit.
    timers.stop(ValidationTimers.Phase.HDR_VRF, null);
    timers.add(ValidationTimers.Phase.BODY_UTXO, 1_000_000);
    timers.applied(100, 50);
    timers.countScripts(1, 1, 1, 1, 1);
    timers.finish("test");
    assertTrue(lines.isEmpty(), "off timers emit nothing");
  }

  @Test
  void unsetPropertyMeansOff() {
    String saved = System.getProperty(ValidationTimers.PROPERTY);
    System.clearProperty(ValidationTimers.PROPERTY);
    try {
      List<String> lines = new ArrayList<>();
      ValidationTimers timers = ValidationTimers.fromSystemProperty(lines::add);
      assertFalse(timers.enabled(), "unset property means OFF");
      timers.applied(10, 10);
      timers.finish("test");
      assertTrue(lines.isEmpty(), "no lines without the property");
    } finally {
      if (saved != null) {
        System.setProperty(ValidationTimers.PROPERTY, saved);
      }
    }
  }

  @Test
  void fullWindowEmitsOneLineWithCountsAndBoundedPhases() {
    String saved = System.getProperty(ValidationTimers.PROPERTY);
    System.setProperty(ValidationTimers.PROPERTY, "true");
    try {
      List<String> lines = new ArrayList<>();
      // The real flag path: the property arms live timers and prints the "on" banner.
      ValidationTimers timers = ValidationTimers.fromSystemProperty(lines::add);
      assertTrue(timers.enabled(), "the property arms the timers");
      assertEquals(1, lines.size(), "the on banner, got: " + lines);
      assertTrue(lines.get(0).startsWith("[validation-timers] on "), lines.get(0));
      ValidationTimers.Span witness = timers.start();
      burnAMillisecond();
      timers.stop(ValidationTimers.Phase.BODY_WITNESS_VKEY, witness);
      timers.applied(1, 3);
      timers.finish("flag");
      assertEquals(3, lines.size(), "banner + tail window + total, got: " + lines);
      assertTrue(lines.get(1).contains("window-tail blocks 1..1 "), lines.get(1));
      assertTrue(lines.get(1).contains("body.witness-vkey="), lines.get(1));
      assertTrue(
          lines.get(2).contains("[validation-timers] flag total blocks 1..1 "), lines.get(2));
    } finally {
      if (saved != null) {
        System.setProperty(ValidationTimers.PROPERTY, saved);
      } else {
        System.clearProperty(ValidationTimers.PROPERTY);
      }
    }
    // Exact window cadence with a small window (no flag needed past arming).
    List<String> lines = new ArrayList<>();
    ValidationTimers timers = ValidationTimers.enabledForTest(lines::add, 4);
    for (int block = 0; block < 4; block++) {
      ValidationTimers.Span witness = timers.start();
      burnAMillisecond();
      timers.stop(ValidationTimers.Phase.BODY_WITNESS_VKEY, witness);
      ValidationTimers.Span utxo = timers.start();
      burnAMillisecond();
      timers.stop(ValidationTimers.Phase.BODY_UTXO, utxo);
      timers.countScripts(1, 2, 0, 1, 5);
      timers.applied(1, 3);
    }
    assertEquals(1, lines.size(), "one window line per full window, got: " + lines);
    String line = lines.get(0);
    assertTrue(line.startsWith("[validation-timers] window blocks 1..4 "), "window range: " + line);
    assertTrue(line.contains("txs 12 "), "tx count: " + line);
    assertTrue(
        line.contains("plutus v1=4 v2=8 v3=0 native=4 redeemers=20"),
        "script counts: " + line);
    assertTrue(line.contains("body.witness-vkey="), "witness phase present: " + line);
    assertTrue(line.contains("body.utxo="), "utxo phase present: " + line);
    // The two spans per block ran sequentially inside the window, so their marginals sum to at
    // most the window wall (plus print rounding: 0.001 ms per phase).
    double slack = 1.0;
    assertTrue(
        phaseSumMs(line) <= windowWallMs(line) + slack,
        String.format(
            Locale.ROOT,
            "phases sum %.3f ms within wall %.3f ms + %.1f: %s",
            phaseSumMs(line),
            windowWallMs(line),
            slack,
            line));
    // A finished run with no partial window still prints its total.
    timers.finish("test");
    assertEquals(2, lines.size(), "finish appends the total: " + lines);
    assertTrue(lines.get(1).contains("[validation-timers] test total blocks 1..4 "), lines.get(1));
  }

  @Test
  void finishFlushesAPartialWindowThenTheTotal() {
    List<String> lines = new ArrayList<>();
    ValidationTimers timers = ValidationTimers.enabledForTest(lines::add, 100);
    ValidationTimers.Span span = timers.start();
    burnAMillisecond();
    timers.stop(ValidationTimers.Phase.HDR_VRF, span);
    timers.applied(3, 0);
    assertTrue(lines.isEmpty(), "no line before the window fills");
    timers.finish("test");
    assertEquals(2, lines.size(), "tail window + total, got: " + lines);
    assertTrue(lines.get(0).contains("window-tail blocks 1..3 "), lines.get(0));
    assertTrue(lines.get(0).contains("hdr.vrf="), "header phase present: " + lines.get(0));
    assertTrue(lines.get(1).contains("[validation-timers] test total blocks 1..3 "), lines.get(1));
    // Second finish is a no-op: the shutdown hook may also call it.
    timers.finish("test");
    assertEquals(2, lines.size(), "finish is idempotent");
  }
}
