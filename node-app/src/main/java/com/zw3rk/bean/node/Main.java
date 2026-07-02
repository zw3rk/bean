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

import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.VolatileDb;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;

/** Entry point for {@code make run NETWORK=preview}: connect and follow the tip. */
public final class Main {

  private Main() {}

  /** The security parameter k — the maximum rollback depth (Praos). */
  private static final int SECURITY_PARAM_K = 2160;

  /** The args with every occurrence of {@code flag} removed (for sub-mode delegation). */
  private static String[] withoutFlag(String[] args, String flag) {
    return java.util.Arrays.stream(args).filter(a -> !a.equals(flag)).toArray(String[]::new);
  }

  public static void main(String[] args) throws Exception {
    // Light fan-out relay mode (bean --relay-mode): follow ONE upstream and fan its chain out to
    // public peers — no ledger, no validation, no block production, so NO native crypto is loaded
    // (handled before requireLibsodiumEd25519). See RelayMain / light-relay-design.md.
    if (java.util.Arrays.asList(args).contains("--relay-mode")) {
      com.zw3rk.bean.node.relay.RelayMain.run(withoutFlag(args, "--relay-mode"));
      return;
    }
    // Leios follower/relay mode (bean --leios-follow): follow the live Leios testnet's RB + EB layer
    // and optionally serve it (--listen PORT) / vote (--vote-key). Delegates to LeiosFollowMain
    // (which inits its own crypto), so route before requireLibsodiumEd25519 — the same shape as
    // --relay-mode. Lets the `make dist` bundle launch the :3003 leios relay via
    // `bin/cardano-bean --leios-follow …` (RL1), not only the :node-app:leiosFollow Gradle task.
    if (java.util.Arrays.asList(args).contains("--leios-follow")) {
      com.zw3rk.bean.node.leios.LeiosFollowMain.main(withoutFlag(args, "--leios-follow"));
      return;
    }
    NativeCrypto
        .requireLibsodiumEd25519(); // match cardano-node's Ed25519 accept set (CRY-1/POOLCRY-1)
    String network = "preview";
    boolean once = false;
    String historyRetention = null; // null ⇒ archival (keep the full chain); ADR-0020
    String immutableChunk = null; // null ⇒ default 512MB + epoch-break segments
    for (int i = 0; i < args.length; i++) {
      if ("--network".equals(args[i]) && i + 1 < args.length) {
        network = args[++i];
      } else if ("--once".equals(args[i])) {
        once = true;
      } else if ("--history-retention".equals(args[i]) && i + 1 < args.length) {
        historyRetention = args[++i];
      } else if ("--immutable-chunk".equals(args[i]) && i + 1 < args.length) {
        immutableChunk = args[++i];
      }
    }

    NetworkTarget target = NetworkTarget.resolve(network);
    Path dbDir = Path.of("db", network);
    Files.createDirectories(dbDir);

    System.out.printf(
        "🫘 cardano-bean: following %s (%s:%d, magic %d)%n",
        network, target.host(), target.port(), target.magic());

    if (once) {
      // One-shot probe (handy for a quick connectivity check): connect, fetch the tip, follow a
      // few headers, print a summary, and exit.
      try (VolatileDb db = new VolatileDb(dbDir.resolve("volatile.dat"))) {
        NodeFollower.Summary s =
            NodeFollower.followOnce(target.host(), target.port(), target.magic(), db, 3);
        System.out.printf("  handshake negotiated version %d%n", s.negotiatedVersion());
        System.out.printf("  keep-alive cookie echoed: 0x%04x%n", s.keepAliveCookie());
        System.out.printf(
            "  tip: blockNo=%d slot=%d%n", s.tip().blockNo(), s.tip().point().slotNo());
        System.out.printf(
            "  persisted block %d; followed %d header(s) up to blockNo=%d%n",
            s.persistedBlockNo(), s.headersFollowed(), s.lastFollowedBlockNo());
        System.out.printf("  VolatileDb holds %d block(s) under %s%n", db.size(), dbDir);
      }
      return;
    }

    // Durable follow: persist every block, roll the store back on a reorg, reconnect on a drop, and
    // run until interrupted (Ctrl-C / SIGTERM). The shutdown hook stops the loop and flushes +
    // fsyncs the chain DB (H-6, and C-2 for durability).
    ChainDb chainDb =
        new ChainDb(
            new ImmutableDb(
                dbDir.resolve("immutable"), HistoryRetention.sealPolicy(immutableChunk, target)),
            SECURITY_PARAM_K);
    AtomicBoolean running = new AtomicBoolean(true);
    Runtime.getRuntime()
        .addShutdownHook(
            new Thread(
                () -> {
                  running.set(false);
                  chainDb.close();
                },
                "follow-shutdown"));
    // Optional history truncation: prune settled segments older than the retention window so the
    // on-disk store stays bounded (ADR-0020). Archival (the default) starts no pruner. Follow-only,
    // so no ledger-checkpoint floor (a restart resumes from chainDb.tip()).
    HistoryRetention.startPruner(
        HistoryRetention.policy(historyRetention, target), chainDb, running::get);
    System.out.println("  following the tip continuously (Ctrl-C to stop)…");
    NodeFollower.follow(
        target.host(),
        target.port(),
        target.magic(),
        chainDb,
        running::get,
        5_000,
        null,
        null,
        null);
  }
}
