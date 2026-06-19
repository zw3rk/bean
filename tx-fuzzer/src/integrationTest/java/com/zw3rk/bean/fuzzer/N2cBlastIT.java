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
package com.zw3rk.bean.fuzzer;

import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.fuzzer.N2cBlaster.BlastResult;
import com.zw3rk.bean.fuzzer.N2cBlaster.Verdict;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.node.localclient.NodeToClientServer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * End-to-end proof that the runnable blaster ({@link N2cBlaster}) and a real bean N2C server
 * survive the adversarial corpus over the actual Unix-socket + mux + handshake + GenTx-unwrap path
 * — not just the in-process {@link Mempool#admit} the unit oracle exercises. Starts a {@link
 * NodeToClientServer} backed by a relaxed (witness-only) mempool over a short relative socket and
 * blasts it.
 *
 * <p>State-independent invariants (true against any bean node): the server never hangs, never drops
 * the connection on a bad submission, and never accepts a fundamentally-invalid transaction.
 */
final class N2cBlastIT {

  private static final long MAGIC = 2L; // Preview

  @Test
  void serverSurvivesTheAdversarialCorpusOverTheWire() throws Exception {
    // A short, relative socket path — the deep worktree path would overflow sun_path (~104B).
    Path socket = Path.of("build", "fuzz-it.sock");
    Files.createDirectories(socket.getParent());
    Files.deleteIfExists(socket);

    Mempool mempool = Mempool.witnessesValid(1 << 20);
    try (NodeToClientServer server = new NodeToClientServer(socket, MAGIC, mempool)) {
      server.start();

      try (N2cBlaster blaster = connectWithRetry(socket)) {
        Duration timeout = Duration.ofSeconds(5);

        // 1) The deterministic corpus: nothing may hang/drop, and every fundamentally-invalid tx
        // must be rejected (state-independent — holds even against this relaxed mempool).
        for (AdversarialTx t : ConwayTxFuzzer.corpus()) {
          BlastResult r = blaster.submit(N2cBlaster.wrapGenTx(t.cbor()), timeout);
          assertNotEquals(Verdict.HANG, r.verdict(), () -> "server hung on " + t.name());
          assertNotEquals(
              Verdict.DROPPED,
              r.verdict(),
              () -> "connection dropped on " + t.name() + ": " + r.detail());
          if (t.expect() == AdversarialTx.Expect.REJECT_ANY) {
            assertNotEquals(
                Verdict.ACCEPTED,
                r.verdict(),
                () -> "server ACCEPTED a fundamentally-invalid tx: " + t.name() + " — " + t.note());
          }
        }

        // 2) A burst of random mutations over the same connection: never hang/drop.
        Random rng = new Random(20260619L);
        for (int i = 0; i < 500; i++) {
          BlastResult r =
              blaster.submit(N2cBlaster.wrapGenTx(ConwayTxFuzzer.nextRandom(rng)), timeout);
          assertTrue(
              r.verdict() == Verdict.ACCEPTED || r.verdict() == Verdict.REJECTED,
              () -> "random mutation made the server " + r.verdict() + " — " + r.detail());
        }
      }
    } finally {
      Files.deleteIfExists(socket);
    }
  }

  private static N2cBlaster connectWithRetry(Path socket) throws Exception {
    Exception last = null;
    for (int i = 0; i < 40; i++) { // the server's accept loop may not be bound yet
      try {
        return N2cBlaster.connect(socket, MAGIC);
      } catch (Exception e) {
        last = e;
        Thread.sleep(50);
      }
    }
    throw new IllegalStateException("could not connect to the in-process N2C server", last);
  }
}
