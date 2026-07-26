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
package com.zw3rk.bean.node.forge;

import com.zw3rk.bean.node.relay.NetworkForkMain;
import java.util.Arrays;

/** Distribution entry point for external forge-adoption and network-fork operations. */
public final class ForgeOpsMain {

  private ForgeOpsMain() {}

  public static void main(String[] args) throws Exception {
    if (args.length == 0 || args[0].equals("--help") || args[0].equals("-h")) {
      System.out.print(help());
      return;
    }
    String[] commandArgs = Arrays.copyOfRange(args, 1, args.length);
    switch (args[0]) {
      case "authoritative" -> ForgeAdoptionAuthoritativeMain.main(commandArgs);
      case "sentry" -> SentryAdoptionMain.main(commandArgs);
      case "n2n" -> N2NAdoptionMain.main(commandArgs);
      case "fork-scan", "am-i-forked", "diverge" -> NetworkForkMain.main(args);
      default -> throw new IllegalArgumentException("unknown forge-ops command: " + args[0]);
    }
  }

  static String help() {
    return """
    usage: forge-ops <command> [options]

    commands:
      authoritative   Koios/KleioScan adoption CSV and summary
      sentry          passive sentry /v1/chain shadow adoption CSV
      n2n             direct peer ChainSync shadow adoption CSV
      fork-scan       detect same-height forks across direct N2N peers
      am-i-forked     classify a producer tip against direct N2N peers
      diverge         analyze competing branches through sentry /v1/chain
    """;
  }
}
