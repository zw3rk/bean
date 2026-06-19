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

import java.util.ArrayList;
import java.util.List;

/**
 * Demonstrate PeerSharing discovery (M8-net): from the bootstrap seeds, discover the wider relay
 * set a parallel from-genesis sync can fan BlockFetch across.
 *
 * <pre>
 * gradle :node-app:discoverPeers -PdiscoverArgs="&lt;magic&gt; &lt;perSeed&gt; &lt;seed:port,...&gt;"
 * </pre>
 */
public final class PeerDiscoveryMain {

  private PeerDiscoveryMain() {}

  public static void main(String[] args) {
    long magic = args.length > 0 ? Long.parseLong(args[0]) : 764824073L; // mainnet
    int perSeed = args.length > 1 ? Integer.parseInt(args[1]) : 30;
    int target = args.length > 2 ? Integer.parseInt(args[2]) : 100; // transitive target pool size
    String seedsArg =
        args.length > 3
            ? args[3]
            : "backbone.cardano.iog.io:3001,backbone.mainnet.cardanofoundation.org:3001,"
                + "backbone.mainnet.emurgornd.com:3001";
    List<FromGenesisSync.Peer> seeds = new ArrayList<>();
    for (String s : seedsArg.split(",")) {
      String[] hp = s.trim().split(":");
      seeds.add(new FromGenesisSync.Peer(hp[0], Integer.parseInt(hp[1])));
    }

    System.out.printf(
        "[discovery] transitive BFS from %d seed(s), %d/peer, target %d…%n",
        seeds.size(), perSeed, target);
    long t0 = System.nanoTime();
    List<FromGenesisSync.Peer> peers =
        PeerDiscovery.discoverTransitive(seeds, magic, perSeed, target, 5_000);
    System.out.printf(
        "[discovery] pool of %d distinct peers in %.1fs (from %d seeds)%n",
        peers.size(), (System.nanoTime() - t0) / 1e9, seeds.size());
    int sample = Math.min(peers.size(), 12);
    for (int i = 0; i < sample; i++) {
      System.out.println("  " + peers.get(i).host() + ":" + peers.get(i).port());
    }
    if (peers.size() > sample) {
      System.out.println("  … +" + (peers.size() - sample) + " more");
    }
  }
}
