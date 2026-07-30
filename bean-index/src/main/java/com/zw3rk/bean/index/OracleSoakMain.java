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

import com.zw3rk.bean.index.ingest.ImmutableDbBackfill;
import com.zw3rk.bean.index.ingest.IndexIngestor;
import com.zw3rk.bean.storage.api.SettledBlockReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/**
 * The oracle cross-check soak (ADR-0011 — "the real proof the index is correct on live data"):
 * backfill the index from a node's settled block store ({@code --immutabledb}) and diff its unspent
 * UTxO against the node's own {@code query utxo} dump ({@code --oracle-utxo=<utxo.json>}, produced
 * by {@code cardano-cli query utxo --whole-utxo --output-json}). A clean report — no missing/extra/
 * mismatched outputs — is the correctness gate.
 *
 * <p><b>Alignment.</b> For a clean result the oracle must be queried at the index's tip: dump the
 * node's UTxO at the same point the {@code --immutabledb} ends (e.g. a stock node replaying the
 * same immutable chunks, or a snapshot-aligned bean+oracle pair). Querying a still-advancing node's
 * live tip leaves the volatile window (the last &lt;k blocks) as expected {@code
 * missingInBean}/{@code extraInBean} noise — reported, so it can be told apart from a real
 * divergence.
 *
 * <p>Exit code 0 = clean, 1 = divergences (so it gates a script).
 */
public final class OracleSoakMain {

  private OracleSoakMain() {}

  public static void main(String[] args) throws Exception {
    Map<String, String> opts = parse(args);
    String dbPath = require(opts, "--immutabledb");
    String oraclePath = require(opts, "--oracle-utxo");

    InMemoryIndex index = new InMemoryIndex();
    IndexIngestor ingestor = new IndexIngestor(index);
    try (SettledBlockReader db = SettledBlockReader.open(Path.of(dbPath))) {
      long applied = ImmutableDbBackfill.run(db, ingestor);
      System.out.println("[soak] backfilled " + applied + " blocks; tip=" + index.tip());
    }

    Map<OutputRef, OracleCrossCheck.OracleUtxo> oracle =
        OracleUtxoJson.parse(Files.readString(Path.of(oraclePath)));
    long indexUnspent = index.allMatches().stream().filter(Match::isUnspent).count();
    OracleCrossCheck.Report report = OracleCrossCheck.compareUtxo(index, oracle);

    System.out.printf(
        "[soak] oracle=%d utxos  index=%d unspent  divergences=%d (missingInBean=%d extraInBean=%d"
            + " mismatched=%d)%n",
        oracle.size(),
        indexUnspent,
        report.divergences(),
        report.missingInBean().size(),
        report.extraInBean().size(),
        report.mismatched().size());
    report.missingInBean().stream()
        .limit(5)
        .forEach(r -> System.out.println("    missingInBean: " + r));
    report.extraInBean().stream()
        .limit(5)
        .forEach(r -> System.out.println("    extraInBean:   " + r));
    report.mismatched().stream()
        .limit(5)
        .forEach(r -> System.out.println("    mismatched:    " + r));

    if (report.isClean()) {
      System.out.println("[soak] ✓ CLEAN — the index's UTxO matches the oracle exactly");
      System.exit(0);
    } else {
      System.out.println(
          "[soak] ✗ DIVERGENCES — if the node is at a later tip than --immutabledb, expect the"
              + " volatile window here; otherwise this is a real index bug");
      System.exit(1);
    }
  }

  private static Map<String, String> parse(String[] args) {
    Map<String, String> opts = new HashMap<>();
    for (String arg : args) {
      int eq = arg.indexOf('=');
      if (eq > 0) {
        opts.put(arg.substring(0, eq), arg.substring(eq + 1));
      }
    }
    return opts;
  }

  private static String require(Map<String, String> opts, String key) {
    String v = opts.get(key);
    if (v == null || v.isEmpty()) {
      throw new IllegalArgumentException("missing required arg " + key + "=<value>");
    }
    return v;
  }
}
