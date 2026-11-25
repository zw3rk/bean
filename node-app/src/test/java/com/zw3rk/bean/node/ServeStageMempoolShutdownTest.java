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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * M3 (round-9 review): the shutdown steps end parked back-pressure admissions — {@code
 * mempool.shutdown()} is wired into the ServeStage shutdown steps, so parked submitters wake with
 * {@code SHUT_DOWN} instead of waiting for a drain that never comes.
 */
final class ServeStageMempoolShutdownTest {

  private static byte[] fixture(String path) throws IOException {
    try (InputStream in = ServeStageMempoolShutdownTest.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IOException("missing fixture: " + path);
      }
      return in.readAllBytes();
    }
  }

  /**
   * Rebuild a standalone Conway tx CBOR ({@code [body, wits, is_valid, aux/null]}) from a block
   * tx.
   */
  private static byte[] standalone(ConwayBlockBody.BlockTransaction bt) {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(bt.bodyBytes())
            .writeEncoded(bt.witnessBytes())
            .writeBool(bt.valid());
    if (bt.auxBytes() != null) {
      w.writeEncoded(bt.auxBytes());
    } else {
      w.writeNull();
    }
    return w.toByteArray();
  }

  private static java.util.ArrayList<byte[]> blockTxs(String path) throws IOException {
    byte[] rawBlock = fixture(path);
    BlockView view = BlockView.decode(rawBlock);
    ConwayBlockBody body = ConwayBlockBody.decode(view.bodySegments());
    java.util.ArrayList<byte[]> out = new java.util.ArrayList<>();
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      out.add(standalone(bt));
    }
    return out;
  }

  @Test
  @Timeout(60)
  void shutdownStepsEndParkedAdmissionWaits() throws Exception {
    // Two admittable txs: a preview block tx, then a standalone preprod tx. Relaxed admission
    // checks decoding plus witness signatures (no ledger inputs), so the second is a valid
    // candidate that parks once the count-capped pool holds the first.
    java.util.ArrayList<byte[]> txs = blockTxs("/block/preview-conway-block-txs.cbor");
    txs.add(fixture("/com/zw3rk/bean/node/preprod-133883340.tx3.cbor"));
    Assumptions.assumeTrue(txs.size() >= 2, "need two admittable txs to fill and park the pool");

    Mempool mempool = Mempool.witnessesValid(10_000_000);
    mempool.setMaxTxCount(1);
    mempool.setCapacityBackpressure(true);
    assertInstanceOf(
        Mempool.Accepted.class, mempool.admit(txs.get(0)), "the first tx fills the pool");

    // The second valid tx cannot fit, so it parks off-monitor waiting for a drain.
    AtomicReference<Mempool.Result> parked = new AtomicReference<>();
    Thread submitter = new Thread(() -> parked.set(mempool.admit(txs.get(1))));
    submitter.setDaemon(true);
    submitter.start();
    try {
      Thread.sleep(500);
      assertTrue(submitter.isAlive(), "the over-cap admit should be parked waiting for space");

      for (FullNodeMain.ShutdownStep step :
          ServeStage.shutdownPreSteps(
              new java.util.concurrent.atomic.AtomicReference<>(), null, null, mempool)) {
        step.action().run();
      }

      submitter.join(5_000);
      assertFalse(submitter.isAlive(), "shutdown must wake the parked submitter");
      assertInstanceOf(
          Mempool.Rejected.class, parked.get(), "the woken wait ends as a reject, not an accept");
      assertTrue(
          ((Mempool.Rejected) parked.get()).reason().contains("shutting down"),
          "with SHUT_DOWN, not a timeout or ledger reject: "
              + ((Mempool.Rejected) parked.get()).reason());
    } finally {
      mempool.shutdown();
      submitter.join(5_000);
    }
  }

  @Test
  void shutdownPreStepsTolerateNulls() {
    // A node without metrics (or without a mempool on some path) still runs every step.
    for (FullNodeMain.ShutdownStep step :
        ServeStage.shutdownPreSteps(new java.util.concurrent.atomic.AtomicReference<>(), null, null, null)) {
      step.action().run();
    }
    List<String> whats =
        ServeStage.shutdownPreSteps(
                new java.util.concurrent.atomic.AtomicReference<>(), null, null, null)
            .stream()
            .map(FullNodeMain.ShutdownStep::what)
            .toList();
    assertTrue(
        whats.stream().anyMatch(w -> w.contains("mempool")),
        "the pre-steps include the mempool shutdown, got: " + whats);
  }
}
