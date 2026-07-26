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
package com.zw3rk.bean.node.replay;

import com.zw3rk.bean.ledger.conway.PParamsScalars;
import com.zw3rk.bean.diagnostics.internal.json.DiagnosticsJson;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The oracle-compare harness of the from-genesis recurring-RATIFY certification (#47): read the
 * per-boundary RATIFY candidates {@link GenesisStakingReplayMain} logged, and for each epoch with a
 * captured oracle {@code query protocol-parameters} JSON ({@code <dir>/oracle-pparams-epoch<N>.json},
 * the same layout the Preview soak used), diff bean's candidate gov pparams against the node's. A
 * mismatch at a boundary that enacted a real change is the divergence to chase; a clean diff there
 * certifies the recurring enactment and unblocks the flip.
 *
 * <pre>
 *   --log &lt;file&gt;          the `make genesis-ratify` stdout (its RATIFY-candidate lines)
 *   --oracle-dir &lt;dir&gt;    directory of oracle-pparams-epoch&lt;N&gt;.json (e.g. snapshots/b1-soak)
 * </pre>
 *
 * Exits non-zero if any compared epoch mismatches, so it doubles as the certification gate.
 */
public final class GenesisRatifyCompareMain {

  // `[genesis-ratify] epoch N: … | RATIFY enacted=X pparams=<hex>` — capture the epoch + the hex.
  private static final Pattern CANDIDATE =
      Pattern.compile("epoch (\\d+):.*pparams=([0-9a-fA-F]+)");

  private GenesisRatifyCompareMain() {}

  public static void main(String[] args) throws Exception {
    Path log = null;
    Path oracleDir = null;
    for (int i = 0; i < args.length; i++) {
      if (args[i].isEmpty()) {
        continue;
      }
      switch (args[i]) {
        case "--log" -> log = Path.of(args[++i]);
        case "--oracle-dir" -> oracleDir = Path.of(args[++i]);
        default -> throw new IllegalArgumentException("unknown argument: " + args[i]);
      }
    }
    if (log == null || oracleDir == null) {
      System.err.println(
          "usage: GenesisRatifyCompareMain --log <genesis-ratify-output> --oracle-dir <dir>");
      System.exit(2);
      return;
    }

    int compared = 0;
    int mismatched = 0;
    int missingOracle = 0;
    for (String line : Files.readAllLines(log)) {
      Matcher m = CANDIDATE.matcher(line);
      if (!m.find()) {
        continue;
      }
      long epoch = Long.parseLong(m.group(1));
      byte[] candidate = HexFormat.of().parseHex(m.group(2));
      Path oracleFile = oracleDir.resolve("oracle-pparams-epoch" + epoch + ".json");
      if (!Files.isRegularFile(oracleFile)) {
        missingOracle++;
        System.out.printf("epoch %d: (no oracle pparams captured — skipped)%n", epoch);
        continue;
      }
      @SuppressWarnings("unchecked")
      Map<String, Object> oracle =
          (Map<String, Object>) DiagnosticsJson.parse(Files.readString(oracleFile));
      List<String> diffs = PParamsCompare.diff(PParamsScalars.decode(candidate), oracle);
      compared++;
      if (diffs.isEmpty()) {
        System.out.printf("epoch %d: MATCH (all gov pparams agree with the oracle)%n", epoch);
      } else {
        mismatched++;
        System.out.printf("epoch %d: MISMATCH%n", epoch);
        diffs.forEach(d -> System.out.println("    " + d));
      }
    }

    System.out.printf(
        "%n[genesis-ratify-compare] compared=%d match=%d mismatch=%d (oracle-missing=%d)%n",
        compared, compared - mismatched, mismatched, missingOracle);
    if (mismatched > 0) {
      System.err.println("[genesis-ratify-compare] FAILED — bean diverged from the node oracle");
      System.exit(1);
    }
    if (compared == 0) {
      System.err.println("[genesis-ratify-compare] no epochs compared (no candidates / no oracle)");
      System.exit(2);
    }
    System.out.println("[genesis-ratify-compare] OK — every compared boundary matches the oracle");
  }
}
