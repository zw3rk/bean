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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** {@link EbPhaseTimers}: off by default, one line per announced EB with the expected fields. */
final class EbPhaseTimersTest {

  private static final byte[] EB = filled(32, 0xAB);

  @AfterEach
  void uninstall() {
    EbPhaseTimers.install(null);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  @Test
  void offByDefaultNothingIsInstalled() {
    assertFalse(EbPhaseTimers.propertyOn());
    assertNull(EbPhaseTimers.active());
  }

  @Test
  void aServeForAnEbThisNodeNeverAnnouncedProducesNoLine() {
    List<String> lines = new ArrayList<>();
    EbPhaseTimers t = new EbPhaseTimers(lines::add, -1);
    t.served(EB, "peer-a", 10, 1_000, 1_000, 1_000);
    t.notifySent(new DemoLeiosNotify.BlockTxsOffer(new DemoPoint(5, EB)), "peer-a");
    assertNull(t.flush(EB));
    assertTrue(lines.isEmpty());
  }

  @Test
  void anAnnouncedEbEmitsOneLineWithEveryField() throws Exception {
    List<String> lines = new ArrayList<>();
    List<EbPhaseTimers.Report> reports = new ArrayList<>();
    EbPhaseTimers t = new EbPhaseTimers(lines::add, -1);
    t.setReportListener(reports::add);
    t.announced(EB);
    t.published(EB, 3_000, 1_500_000L, 40_000_000L, 12_000_000L);
    Thread.sleep(5);
    t.notifySent(
        new DemoLeiosNotify.BlockAnnouncement(new DemoLeiosNotify.Announcement(EB, 9)), "a");
    t.notifySent(new DemoLeiosNotify.BlockOffer(new DemoPoint(7, EB), 9), "a");
    t.notifySent(new DemoLeiosNotify.BlockTxsOffer(new DemoPoint(7, EB)), "b");
    // Two replies of 1000 and 2000 txs: 3 ms and 6 ms (lookup 1/2, encode 1/2, write 1/2).
    t.served(EB, "a", 1_000, 1_000_000L, 1_000_000L, 1_000_000L);
    t.served(EB, "b", 2_000, 2_000_000L, 2_000_000L, 2_000_000L);

    String line = t.flush(EB);
    assertEquals(List.of(line), lines);
    assertNull(t.flush(EB), "a flushed EB is forgotten");
    assertTrue(
        line.startsWith(
            "⏱ eb-phases: eb=abababababab txs=3000 bytes=1500000 build=40ms store=12ms"),
        line);
    assertTrue(line.contains(" firstOffer="), line);
    assertTrue(
        line.contains(
            "serve{peers=2, reqs=2, txs=3000, p50=3ms, max=6ms, perTxUs=3, lookupUs=3000,"
                + " encodeUs=3000, writeUs=3000} lastServed="),
        line);
    EbPhaseTimers.Report r = reports.getFirst();
    assertEquals(2, r.requests());
    assertEquals(3_000L, r.servedTxs());
    assertTrue(r.firstOfferMs() >= 0 && r.lastServedMs() >= 0, r.toString());
  }

  @Test
  void anEbServedBeforeAnyAnnouncementStampRendersNotAvailable() {
    List<String> lines = new ArrayList<>();
    EbPhaseTimers t = new EbPhaseTimers(lines::add, -1);
    t.published(EB, 0, 0, 1_000_000L, 0);
    String line = t.flush(EB);
    assertTrue(line.contains("firstOffer=n/a"), line);
    assertTrue(line.contains("serve{peers=0, reqs=0, txs=0, p50=n/a, max=n/a, perTxUs=n/a"), line);
    assertTrue(line.endsWith("lastServed=n/a"), line);
  }
}
