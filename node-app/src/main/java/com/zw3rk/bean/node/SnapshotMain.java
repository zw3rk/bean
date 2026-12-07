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

import java.nio.file.Path;

/**
 * Entry point for in-node Mithril snapshot download (ADR-0014): {@code --network <preview|preprod|
 * mainnet>} (default {@code preview}) and an optional {@code --db <dir>} (default {@code
 * db/<network>/db}, where the node loads from), and an optional {@code --artifact <hash>} to take
 * that cardano-database artifact instead of the newest. Downloads + verifies the certified snapshot
 * fail-closed; exits non-zero on failure so {@code make snapshot} fails fast.
 */
public final class SnapshotMain {

  private SnapshotMain() {}

  public static void main(String[] args) throws Exception {
    String network = "preview";
    Path dbRoot = null;
    String artifact = null;
    for (int i = 0; i < args.length; i++) {
      switch (args[i]) {
        case "--network" -> network = value(args, i++);
        case "--db" -> dbRoot = Path.of(value(args, i++));
        case "--artifact" -> artifact = value(args, i++);
        default -> throw new IllegalArgumentException("unknown argument: " + args[i]);
      }
    }
    if (dbRoot == null) {
      dbRoot = Path.of("db", network, "db");
    }
    SnapshotDownloader.download(network, dbRoot, artifact);
  }

  /** AD32: the value of the flag at {@code args[flagIndex]}, or a usage error when it is missing. */
  static String value(String[] args, int flagIndex) {
    if (flagIndex + 1 >= args.length) {
      throw new IllegalArgumentException(
          args[flagIndex]
              + " needs a value. usage: SnapshotMain [--network <preview|preprod|mainnet>]"
              + " [--db <dir>] [--artifact <hash>]");
    }
    return args[flagIndex + 1];
  }
}
