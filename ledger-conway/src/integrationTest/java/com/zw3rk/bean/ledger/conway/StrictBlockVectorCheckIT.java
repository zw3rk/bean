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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Proof (b) for the block-level {@link StrictBlockVectorCheck}: <b>zero false-rejects</b> over
 * settled history. The vendored real Preview Conway block (the same corpus the {@code
 * RejectDifferentialHarness} uses) is decoded to its four parallel body segments and run through the
 * strict check — which must return normally, since a node-rejected block can never appear on the
 * settled chain. This is the offline synthesis of the live zero-false-reject soak, so the evidence
 * is reproducible in CI rather than a one-off operational result: a real settled block replayed
 * through the check at disk speed.
 *
 * <p>Paired with the crafted-block negatives in {@code StrictBlockVectorCheckTest} (proof (a): the
 * monitor actually fires on a shorter witness vector / out-of-range index), this makes the "zero
 * over settled history" a real gate rather than a monitor that silently passes everything.
 */
final class StrictBlockVectorCheckIT {

  @Test
  @Timeout(60)
  void zeroDivergencesOverTheVendoredSettledBlock() throws IOException {
    byte[] block = readResource("/corpus/preview-conway-block-txs.cbor");
    BlockView view = BlockView.decode(block);

    assertTrue(view.isConway(), "the vendored fixture is a Conway block");
    List<byte[]> segments = view.bodySegments();
    assertTrue(segments.size() >= 2, "a Conway block body has the parallel witness segments");

    // Sanity: the lenient decoder accepts it (it is settled history) and carries transactions.
    ConwayBlockBody body = ConwayBlockBody.decode(segments);
    assertTrue(body.transactions().size() > 0, "the vendored block carries at least one tx");

    System.out.printf(
        "[block-vector] vendored: conway=%b segments=%d bodies=%d%n",
        view.isConway(), segments.size(), body.transactions().size());

    // The gate: the strict block-vector check must NOT fire on settled history (0 false-rejects).
    assertDoesNotThrow(
        () -> StrictBlockVectorCheck.inspect(segments),
        "a strict block-vector check must not reject a settled block (0 false-rejects)");
  }

  private static byte[] readResource(String path) throws IOException {
    try (InputStream in = StrictBlockVectorCheckIT.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IOException("classpath resource not found: " + path);
      }
      return in.readAllBytes();
    }
  }
}
