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

import com.zw3rk.bean.network.protocols.Point;
import java.time.Duration;
import java.util.HexFormat;

/**
 * Standalone end-to-end probe of a relay's PUBLIC fan-out port — the same check a real peer does:
 * open TCP, complete the N2N handshake on the given network magic, then one ChainSync {@code
 * findIntersect}. It reports the relay's current tip slot (is it serving a recent chain, or empty?)
 * and, when given a tip, whether the relay {@code carries our chain}. Reuses {@link
 * RelayHealthCheck#probe} verbatim — this is just a CLI shell around it.
 *
 * <pre>
 * gradle :node-app:relayProbe -PprobeArgs="&lt;host&gt; &lt;port&gt; &lt;magic&gt; [tipSlot tipHashHex]"
 * </pre>
 */
public final class RelayProbeMain {

  private RelayProbeMain() {}

  public static void main(String[] args) {
    if (args.length < 3) {
      System.err.println(
          "usage: RelayProbeMain <host> <port> <networkMagic> [ourTipSlot ourTipHashHex]");
      System.exit(2);
    }
    String host = args[0];
    int port = Integer.parseInt(args[1]);
    long magic = Long.parseLong(args[2]);
    Point ourTip = Point.ORIGIN;
    if (args.length >= 5) {
      ourTip = Point.at(Long.parseLong(args[3]), HexFormat.of().parseHex(args[4]));
    }

    RelayHealthCheck.Result r =
        RelayHealthCheck.probe(
            "probe",
            "",
            new RelayHealthCheck.Host(host, port),
            magic,
            ourTip,
            Duration.ofSeconds(10));
    System.out.println(r.describe());
    System.out.printf(
        "reachable=%b version=%d carriesOurChain=%b relayTipSlot=%d latencyMs=%d detail=%s%n",
        r.reachable(),
        r.version(),
        r.carriesOurChain(),
        r.relayTipSlot(),
        r.latencyMillis(),
        r.detail());
  }
}
