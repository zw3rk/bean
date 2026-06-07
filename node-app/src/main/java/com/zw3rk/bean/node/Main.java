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

import com.zw3rk.bean.storage.VolatileDb;
import java.nio.file.Files;
import java.nio.file.Path;

/** Entry point for {@code make run NETWORK=preview}: connect and follow the tip. */
public final class Main {

  private record NetworkTarget(String host, int port, long magic) {}

  private Main() {}

  private static NetworkTarget resolve(String network) {
    return switch (network) {
      case "preview" -> new NetworkTarget("preview-node.play.dev.cardano.org", 3001, 2L);
      case "preprod" -> new NetworkTarget("preprod-node.play.dev.cardano.org", 3001, 1L);
      case "mainnet" -> new NetworkTarget("backbone.cardano.iog.io", 3001, 764824073L);
      default -> throw new IllegalArgumentException("unknown network: " + network);
    };
  }

  public static void main(String[] args) throws Exception {
    String network = "preview";
    for (int i = 0; i + 1 < args.length; i++) {
      if ("--network".equals(args[i])) {
        network = args[i + 1];
      }
    }

    NetworkTarget target = resolve(network);
    Path dbDir = Path.of("db", network);
    Files.createDirectories(dbDir);

    System.out.printf(
        "🫘 cardano-bean: following %s (%s:%d, magic %d)%n",
        network, target.host(), target.port(), target.magic());

    try (VolatileDb db = new VolatileDb(dbDir.resolve("volatile.dat"))) {
      NodeFollower.Summary s =
          NodeFollower.followOnce(target.host(), target.port(), target.magic(), db, 3);
      System.out.printf("  handshake negotiated version %d%n", s.negotiatedVersion());
      System.out.printf("  keep-alive cookie echoed: 0x%04x%n", s.keepAliveCookie());
      System.out.printf("  tip: blockNo=%d slot=%d%n", s.tip().blockNo(), s.tip().point().slotNo());
      System.out.printf(
          "  persisted block %d; followed %d header(s) up to blockNo=%d%n",
          s.persistedBlockNo(), s.headersFollowed(), s.lastFollowedBlockNo());
      System.out.printf("  VolatileDb holds %d block(s) under %s%n", db.size(), dbDir);
    }
  }
}
