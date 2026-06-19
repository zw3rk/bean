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

import com.zw3rk.bean.node.NativeCrypto;
import com.zw3rk.bean.node.replay.MultiEraReplay;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;

/**
 * Drive {@link FromGenesisSync} — the trustless from-genesis N2N sync (M8-net). Builds a validated
 * {@link ImmutableDb} from a peer with no Mithril snapshot.
 *
 * <pre>
 *   --host &lt;h&gt; --port &lt;p&gt; --magic &lt;m&gt;   peer + network (default mainnet backbone)
 *   --db &lt;file&gt;                        the ImmutableDb to build (resumable)
 *   --max &lt;n&gt;                          stop after n blocks (default: all, to the peer's tip)
 *   --window &lt;w&gt;                       ChainSync pipeline / BlockFetch range size (default 1000)
 *   --byron-slots-per-epoch &lt;n&gt;        default 21600 (mainnet/Preprod)
 * </pre>
 */
public final class FromGenesisSyncMain {

  private FromGenesisSyncMain() {}

  public static void main(String[] args) throws Exception {
    String host = "backbone.cardano.iog.io";
    int port = 3001;
    long magic = 764824073L; // mainnet
    long byronSlotsPerEpoch = 21600;
    long max = Long.MAX_VALUE;
    int window = 500; // ChainSync pipeline / BlockFetch range; the mainnet peer resets at ~1000
    Path dbPath = Path.of("from-genesis.immutabledb");
    for (int i = 0; i < args.length; i++) {
      switch (args[i]) {
        case "--host" -> host = args[++i];
        case "--port" -> port = Integer.parseInt(args[++i]);
        case "--magic" -> magic = Long.parseLong(args[++i]);
        case "--db" -> dbPath = Path.of(args[++i]);
        case "--max" -> max = Long.parseLong(args[++i]);
        case "--window" -> window = Integer.parseInt(args[++i]);
        case "--byron-slots-per-epoch" -> byronSlotsPerEpoch = Long.parseLong(args[++i]);
        default -> throw new IllegalArgumentException("unknown argument: " + args[i]);
      }
    }

    NativeCrypto.installLibsodiumEd25519(); // segwit witness verify (settled history; CRY-1)
    NativeCrypto.installLibsodiumBlake2b();

    System.out.printf(
        "[from-genesis] %s:%d magic=%d window=%d db=%s max=%s%n",
        host, port, magic, window, dbPath, max == Long.MAX_VALUE ? "all" : max);
    long start = System.nanoTime();
    try (ImmutableDb db = new ImmutableDb(dbPath)) {
      MultiEraReplay replay = new MultiEraReplay(2_000_000L, 16_000_000);
      ChainStore store = new ChainStore(replay, db, byronSlotsPerEpoch);
      FromGenesisSync sync =
          new FromGenesisSync(host, port, magic, byronSlotsPerEpoch, store, window);
      FromGenesisSync.Result r = sync.run(max);
      double secs = (System.nanoTime() - start) / 1e9;
      System.out.printf(
          "[from-genesis] done: stored=%d in %.1fs (%.0f blk/s) chainLinkViol=%d witnessViol=%d"
              + " storeTip=%d%n",
          r.blocksStored(),
          secs,
          r.blocksStored() / Math.max(secs, 1e-9),
          r.chainLinkViolations(),
          r.witnessViolations(),
          db.size());
      if (r.chainLinkViolations() != 0 || r.witnessViolations() != 0) {
        System.err.println("[from-genesis] FAILED — validation violations");
        System.exit(1);
      }
      System.out.println("[from-genesis] OK");
    }
  }
}
