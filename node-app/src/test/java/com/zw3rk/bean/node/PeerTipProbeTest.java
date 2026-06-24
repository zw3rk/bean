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
package com.zw3rk.bean.node;

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.node.MultiPeerFollower.PeerSession;
import com.zw3rk.bean.node.MultiPeerFollower.PeerSessionFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * Forge-fragility RCA — a diagnostic, NOT a unit test. Probes a list of N2N peers for their CURRENT
 * ChainSync tip (one {@code findIntersect([origin])} round-trip; the reply's {@code Tip} is the
 * peer's tip) to answer the open question: when bean's adopted tip is frozen, are bean's <em>own
 * followed peers</em> AHEAD of it (⇒ bean isn't pulling — a bean-side follow stall, cause (a)) or at
 * bean's tip too (⇒ under-connected/poor peer set, cause (b))?
 *
 * <p>File-driven to sidestep gradle's sysprop/stdout handling: runs iff {@code
 * /tmp/bean-probe-input.txt} exists (line 1 = magic, line 2 = beanTip slot, line 3 = comma-separated
 * host:port peers); writes results to {@code /tmp/bean-probe-output.txt}. No input file ⇒ no-op, so a
 * normal test run never touches the network.
 */
final class PeerTipProbeTest {

  private static final Path IN = Path.of("/tmp/bean-probe-input.txt");
  private static final Path OUT = Path.of("/tmp/bean-probe-output.txt");

  @Test
  void probePeerTips() throws Exception {
    if (!Files.exists(IN)) {
      return; // opt-in only — drop the input file to run
    }
    List<String> lines = Files.readAllLines(IN);
    long magic = Long.parseLong(lines.get(0).trim());
    long beanTip = Long.parseLong(lines.get(1).trim());
    List<String> peers = new ArrayList<>();
    for (String p : lines.get(2).split(",")) {
      if (!p.isBlank()) {
        peers.add(p.trim());
      }
    }
    PeerSessionFactory factory = MultiPeerFollower.tcpFactory(magic);
    List<String> out = new ArrayList<>();
    out.add(String.format("=== PEER TIP PROBE  magic=%d beanTip=%d  %d peers ===", magic, beanTip, peers.size()));

    try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
      List<Future<String>> futures = new ArrayList<>();
      for (String addr : peers) {
        futures.add(exec.submit(() -> probeOne(factory, addr, beanTip)));
      }
      for (int i = 0; i < peers.size(); i++) {
        try {
          out.add(futures.get(i).get(9, TimeUnit.SECONDS));
        } catch (Exception e) {
          futures.get(i).cancel(true);
          out.add(String.format("%-26s  ERROR %s", peers.get(i), e.getClass().getSimpleName()));
        }
      }
    }
    // Summary: how many peers are AHEAD of bean (cause (a) evidence) vs at/below (cause (b)).
    long ahead = peers.size() == 0 ? 0 : out.stream().filter(s -> s.contains("Δ=+") && !s.contains("Δ=+0 ")).count();
    out.add(String.format("=== %d/%d peers AHEAD of bean's tip ===", ahead, peers.size()));
    Files.write(OUT, out);
    Files.deleteIfExists(IN); // one-shot
  }

  private static String probeOne(PeerSessionFactory factory, String addr, long beanTip) {
    long t0 = System.nanoTime();
    try (PeerSession s = factory.connect(addr)) {
      ChainSyncMessage m = s.findIntersect(List.of(Point.ORIGIN));
      Tip tip =
          switch (m) {
            case ChainSyncMessage.IntersectFound f -> f.tip();
            case ChainSyncMessage.IntersectNotFound nf -> nf.tip();
            default -> null;
          };
      long ms = (System.nanoTime() - t0) / 1_000_000;
      if (tip == null) {
        return String.format("%-26s  no-tip (%s) %dms", addr, m.getClass().getSimpleName(), ms);
      }
      long peerSlot = tip.point().slotNo();
      String d = beanTip >= 0 ? String.format("  Δ=%+d", peerSlot - beanTip) : "";
      return String.format("%-26s  tip_slot=%d block=%d %dms%s", addr, peerSlot, tip.blockNo(), ms, d);
    } catch (RuntimeException e) {
      long ms = (System.nanoTime() - t0) / 1_000_000;
      return String.format("%-26s  FAIL %s %dms", addr, e.getClass().getSimpleName(), ms);
    }
  }
}
