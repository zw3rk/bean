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
package com.zw3rk.bean.testkit;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * issue#1 fixtures (see {@code src/main/resources/issue1/README.md}): the upstream-encoded {@code
 * GenTx}/{@code GenTxId}/{@code WrongEra} goldens of ouroboros-consensus {@code 0ce94ef21}, and
 * real historical-era transactions taken from chain blocks.
 */
public final class HistoricalEraFixtures {

  private HistoricalEraFixtures() {}

  /** The eight Cardano era names, by telescope index. */
  public static final List<String> ERAS =
      List.of("Byron", "Shelley", "Allegra", "Mary", "Alonzo", "Babbage", "Conway", "Dijkstra");

  /** One real transaction ({@code historical-txs.tsv}). */
  public record ChainTx(
      int era, String name, String label, String source, byte[] txId, byte[] tx) {}

  /** An upstream golden file, e.g. {@code golden("GenTx_Byron")}. */
  public static byte[] golden(String name) {
    return resource("/issue1/upstream-golden/" + name);
  }

  /** Every real transaction, in file order. */
  public static List<ChainTx> chainTxs() {
    String text = new String(resource("/issue1/historical-txs.tsv"), StandardCharsets.US_ASCII);
    List<ChainTx> out = new ArrayList<>();
    for (String line : text.split("\n")) {
      if (line.isBlank() || line.startsWith("#")) {
        continue;
      }
      out.add(parseLine(line));
    }
    return List.copyOf(out);
  }

  /** AD176: one TSV line; a malformed line is a diagnosed error naming the line. */
  static ChainTx parseLine(String line) {
    String[] f = line.split("\t");
    if (f.length != 6) {
      throw new IllegalStateException(
          "historical-txs.tsv: expected 6 tab-separated fields, got " + f.length + ": " + line);
    }
    try {
      return new ChainTx(
          Integer.parseInt(f[0]),
          f[1],
          f[2],
          f[3],
          HexFormat.of().parseHex(f[4]),
          HexFormat.of().parseHex(f[5]));
    } catch (IllegalArgumentException e) {
      throw new IllegalStateException("historical-txs.tsv: malformed line: " + line, e);
    }
  }

  /** The real transaction with {@code label}. */
  public static ChainTx chainTx(String label) {
    return chainTxs().stream()
        .filter(t -> t.label().equals(label))
        .findFirst()
        .orElseThrow(() -> new IllegalArgumentException("no issue#1 fixture " + label));
  }

  private static byte[] resource(String path) {
    try (InputStream in = HistoricalEraFixtures.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IllegalStateException("missing test resource " + path);
      }
      return in.readAllBytes();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
