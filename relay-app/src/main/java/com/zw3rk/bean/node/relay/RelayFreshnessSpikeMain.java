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

import com.zw3rk.bean.network.protocols.Tip;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Phase-0 canary spike (2026-07-17 relay-freshness RCA): does a relay-side network follow of the
 * bootstrap keep a served window FRESH? Reuses {@link RelayFollower#follow} (the same initiator
 * ChainSync&rarr;BlockFetch&rarr;window path the topology-(ii) relay uses) to fill a fresh in-RAM
 * {@link WindowedChainReader} from a public network node, and logs the window tip every few seconds
 * so it can be compared to a wall-clock/Hetzner reference. Throwaway diagnostic (like {@code
 * RelayProbeMain}); it writes no fleet state and takes no config.
 *
 * <p>Usage: {@code RelayFreshnessSpikeMain <host> <port> <networkMagic> [seconds]}
 */
public final class RelayFreshnessSpikeMain {

  private RelayFreshnessSpikeMain() {}

  public static void main(String[] args) throws Exception {
    if (args.length < 3) {
      System.err.println("usage: RelayFreshnessSpikeMain <host> <port> <networkMagic> [seconds]");
      System.exit(2);
      return;
    }
    String host = args[0];
    int port = Integer.parseInt(args[1]);
    long magic = Long.parseLong(args[2]);
    int seconds = args.length >= 4 ? Integer.parseInt(args[3]) : 240;

    // A RAM window sized like the fly relay (k + margin); no upstream refetch — the follow fills
    // it.
    WindowedChainReader window = new WindowedChainReader(2500, 2500);
    AtomicBoolean running = new AtomicBoolean(true);

    System.out.printf(
        "🔬 spike: following %s:%d (magic %d) into a fresh window for %ds%n",
        host, port, magic, seconds);
    Thread follower =
        Thread.ofVirtual()
            .name("spike-follow")
            .start(
                () -> RelayFollower.followNetwork(host, port, magic, window, running::get, 5_000L));

    long end = System.currentTimeMillis() + seconds * 1000L;
    while (System.currentTimeMillis() < end && running.get()) {
      Tip tip = window.tip();
      System.out.printf(
          "%tT  headers=%-6d  tipSlot=%-12d  tipBlockNo=%d%n",
          new java.util.Date(),
          window.headerCount(),
          tip.point().isOrigin() ? -1 : tip.point().slotNo(),
          tip.blockNo());
      Thread.sleep(10_000L);
    }
    running.set(false);
    follower.interrupt();
    System.out.println("🔬 spike done");
    System.exit(0);
  }
}
