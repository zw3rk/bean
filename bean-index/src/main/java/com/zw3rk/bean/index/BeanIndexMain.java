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
package com.zw3rk.bean.index;

import com.zw3rk.bean.index.http.KupoHttpServer;
import com.zw3rk.bean.index.http.OgmiosServer;
import com.zw3rk.bean.index.http.RichHttpServer;
import com.zw3rk.bean.index.ingest.ImmutableDbBackfill;
import com.zw3rk.bean.index.ingest.IndexIngestor;
import com.zw3rk.bean.index.utxorpc.UtxoRpcServer;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/**
 * The {@code bean-index} entrypoint (ADR-0011): build the in-memory index, optionally backfill it
 * from a co-located bean node's settled block store ({@code --immutabledb}), and serve the interop
 * surfaces — Kupo HTTP, the Ogmios JSON-RPC bridge, and the UtxoRPC (Connect-JSON) endpoint.
 *
 * <p>This entrypoint serves the <b>backfilled snapshot</b>; the live chain-sync follower (the
 * {@code ChainEvent} producer that keeps the index at the tip) is the documented integration seam
 * (ADR-0011, Tier&nbsp;0) — wire it to a running node's N2C socket to follow live. Glue only; the
 * tested logic lives in the index, servers, and ingest pipeline.
 */
public final class BeanIndexMain {

  private BeanIndexMain() {}

  public static void main(String[] args) throws Exception {
    Map<String, String> opts = parse(args);

    InMemoryIndex index = new InMemoryIndex();
    IndexIngestor ingestor = new IndexIngestor(index);

    String dbPath = opts.get("--immutabledb");
    if (dbPath != null) {
      try (ImmutableDb db = new ImmutableDb(Path.of(dbPath))) {
        long applied = ImmutableDbBackfill.run(db, ingestor);
        System.out.println("[bean-index] backfilled " + applied + " blocks; tip=" + index.tip());
      }
    } else {
      System.out.println("[bean-index] no --immutabledb given; serving an empty index");
    }

    int kupoPort = port(opts, "--kupo-port", 1442);
    int ogmiosPort = port(opts, "--ogmios-port", 1337);
    int utxorpcPort = port(opts, "--utxorpc-port", 50051);
    int richPort = port(opts, "--rich-port", 1443);

    KupoHttpServer kupo = new KupoHttpServer(index);
    OgmiosServer ogmios = new OgmiosServer(index);
    UtxoRpcServer utxorpc = new UtxoRpcServer(index);
    RichHttpServer rich = new RichHttpServer(index);
    kupo.start(kupoPort);
    ogmios.start(ogmiosPort);
    utxorpc.start(utxorpcPort);
    rich.start(richPort);

    Runtime.getRuntime()
        .addShutdownHook(
            new Thread(
                () -> {
                  kupo.close();
                  ogmios.close();
                  utxorpc.close();
                  rich.close();
                }));

    System.out.println(
        "[bean-index] serving Kupo http://127.0.0.1:" + kupoPort + ", Ogmios JSON-RPC :" + ogmiosPort
            + ", UtxoRPC (Connect) :" + utxorpcPort + ", rich entity API http://127.0.0.1:" + richPort);
    System.out.println(
        "[bean-index] live chain-sync follow is not wired in this entrypoint (offline backfill only) — see ADR-0011");
    Thread.currentThread().join(); // serve until interrupted
  }

  private static Map<String, String> parse(String[] args) {
    Map<String, String> opts = new HashMap<>();
    for (String arg : args) {
      int eq = arg.indexOf('=');
      if (eq > 0) {
        opts.put(arg.substring(0, eq), arg.substring(eq + 1));
      } else {
        opts.put(arg, "");
      }
    }
    return opts;
  }

  private static int port(Map<String, String> opts, String key, int dflt) {
    String v = opts.get(key);
    return v == null || v.isEmpty() ? dflt : Integer.parseInt(v);
  }
}
