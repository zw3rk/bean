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
package com.zw3rk.bean.sentry.validator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The node cross-check oracle as a runnable soak (ADR-0025 §2): replay a real settled-block range,
 * bootstrapped from a real Mithril snapshot, through the production dry-run validator and assert
 * every {@code is_valid} tx the network adopted <b>accepts</b> (a reject on a settled tx is a
 * validator bug). This is the synthesize-soaks accept-side gate over real Conway txs (witnesses,
 * value/asset conservation, scripts).
 *
 * <p><b>Gated</b> — it runs only when pointed at real data on a box (skipped in CI otherwise):
 *
 * <pre>{@code
 * nix develop -c gradle :sentry-validator:test \
 *   --tests "com.zw3rk.bean.sentry.validator.OracleReplayIT" \
 *   -Dsentry.validator.oracle.snapshot=/path/to/snapshot \   # a bean/Mithril snapshot dir (state + tables)
 *   -Dsentry.validator.oracle.blocks=/path/to/blocks-dir \   # raw settled block .cbor files, chain order = sorted name
 *   -Dsentry.validator.oracle.networkId=0                    # 0 testnet (preview/preprod) / 1 mainnet
 * }</pre>
 *
 * Dump the block range from a co-located bean node's ImmutableDB into the blocks dir (one raw block
 * per file, zero-padded names so a lexical sort is chain order). A non-zero reject count fails with
 * the first few offenders — investigate each as a validator bug (mirrors the node's from-genesis
 * replay; the synthetic on-chain block fixture in {@link OracleReplayTest} covers the mechanics).
 */
final class OracleReplayIT {

  private static final String SNAPSHOT = "sentry.validator.oracle.snapshot";
  private static final String BLOCKS = "sentry.validator.oracle.blocks";

  @Test
  void settledChainReplayAcceptsEveryAdoptedTx(@TempDir Path storeRoot) throws Exception {
    String snapshot = System.getProperty(SNAPSHOT);
    String blocks = System.getProperty(BLOCKS);
    assumeTrue(
        snapshot != null && blocks != null,
        "set -D" + SNAPSHOT + " and -D" + BLOCKS + " to run the soak");

    int networkId = Integer.parseInt(System.getProperty("sentry.validator.oracle.networkId", "0"));
    String network =
        System.getProperty(
            "sentry.validator.oracle.network", networkId == 1 ? "mainnet" : "preview");

    try (LiveLedgerState state =
        LiveLedgerState.bootstrap(
            Path.of(snapshot), networkId, storeRoot, LiveLedgerState.chainIdentity(network))) {
      Iterator<byte[]> rawBlocks = blockFiles(Path.of(blocks));
      OracleReplay.Result r =
          OracleReplay.run(network, state, new DryRunValidator(networkId), rawBlocks, 50);
      System.err.printf("oracle soak: validated=%d rejected=%d%n", r.validated(), r.rejected());
      for (OracleReplay.Reject rj : r.rejects()) {
        System.err.printf("  REJECT %s @slot %d: %s%n", rj.txId(), rj.slot(), rj.reason());
      }
      assertEquals(
          0,
          r.rejected(),
          () -> "a settled, network-adopted tx must accept — validator bug(s): " + r.rejects());
    }
  }

  /** Raw block {@code *.cbor} files under {@code dir}, in lexical (= chain) order, lazily read. */
  private static Iterator<byte[]> blockFiles(Path dir) throws IOException {
    try (Stream<Path> s = Files.list(dir)) {
      List<Path> files =
          s.filter(p -> p.toString().endsWith(".cbor")).sorted(Comparator.naturalOrder()).toList();
      return files.stream()
          .map(
              p -> {
                try {
                  return Files.readAllBytes(p);
                } catch (IOException e) {
                  throw new UncheckedIOException("reading block " + p, e);
                }
              })
          .iterator();
    }
  }
}
