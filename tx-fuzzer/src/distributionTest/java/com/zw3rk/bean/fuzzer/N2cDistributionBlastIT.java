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
import static org.junit.jupiter.api.Assertions.fail;

import com.zw3rk.bean.fuzzer.N2cBlaster.BlastResult;
import com.zw3rk.bean.fuzzer.N2cBlaster.Verdict;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Cross-repository proof that the runnable fuzzer can drive a verified extracted Bean node solely
 * through the public Node-to-Client wire contract. The node is an external distribution process:
 * this source set has no {@code node-app} source/project dependency and cannot import its classes.
 *
 * <p>The distribution's {@code local-n2c} mode opens only the temporary Unix socket below and makes
 * no external network connection.
 */
final class N2cDistributionBlastIT {

  private static final long MAGIC = 2L;

  @Test
  @Timeout(60)
  void extractedNodeSurvivesTheAdversarialCorpusOverPublicN2c() throws Exception {
    String configuredDistribution = System.getProperty("cardano.bean.node.distribution");
    assertTrue(
        configuredDistribution != null && !configuredDistribution.isBlank(),
        "cardano.bean.node.distribution was not provided");
    Path distribution = Path.of(configuredDistribution);
    Path launcher = distribution.resolve("bin/cardano-bean");
    assertTrue(Files.isExecutable(launcher), "distribution launcher is not executable");

    // Keep the Unix-domain path short: macOS sun_path is approximately 104 bytes.
    String suffix = Long.toUnsignedString(ProcessHandle.current().pid(), 36);
    Path socket = Path.of("build", "dist-fuzz-" + suffix + ".sock");
    Path log = Path.of("build", "dist-fuzz-" + suffix + ".log");
    Files.createDirectories(socket.getParent());
    Files.deleteIfExists(socket);
    Files.deleteIfExists(log);

    Process node =
        new ProcessBuilder(
                launcher.toAbsolutePath().toString(),
                "local-n2c",
                "--socket",
                socket.toString(),
                "--magic",
                Long.toString(MAGIC))
            .directory(Path.of("").toAbsolutePath().toFile())
            .redirectErrorStream(true)
            .redirectOutput(log.toFile())
            .start();
    try {
      try (N2cBlaster blaster = connectWithRetry(node, socket, log)) {
        Duration timeout = Duration.ofSeconds(5);
        for (AdversarialTx tx : ConwayTxFuzzer.corpus()) {
          BlastResult result = blaster.submit(N2cBlaster.wrapGenTx(tx.cbor()), timeout);
          assertNotEquals(Verdict.HANG, result.verdict(), () -> "node hung on " + tx.name());
          assertNotEquals(
              Verdict.DROPPED,
              result.verdict(),
              () -> "connection dropped on " + tx.name() + ": " + result.detail());
          if (tx.expect() == AdversarialTx.Expect.REJECT_ANY) {
            assertNotEquals(
                Verdict.ACCEPTED,
                result.verdict(),
                () -> "node accepted fundamentally-invalid tx " + tx.name() + ": " + tx.note());
          }
          assertTrue(node.isAlive(), () -> "distributed node exited:\n" + readLog(log));
        }

        Random random = new Random(20260726L);
        for (int i = 0; i < 500; i++) {
          BlastResult result =
              blaster.submit(N2cBlaster.wrapGenTx(ConwayTxFuzzer.nextRandom(random)), timeout);
          assertTrue(
              result.verdict() == Verdict.ACCEPTED || result.verdict() == Verdict.REJECTED,
              () ->
                  "random mutation made the distributed node "
                      + result.verdict()
                      + ": "
                      + result.detail());
        }
      }
    } finally {
      node.destroy();
      if (!node.waitFor(5, TimeUnit.SECONDS)) {
        node.destroyForcibly();
        node.waitFor(5, TimeUnit.SECONDS);
      }
      Files.deleteIfExists(socket);
    }
  }

  private static N2cBlaster connectWithRetry(Process node, Path socket, Path log) throws Exception {
    Exception last = null;
    for (int i = 0; i < 80; i++) {
      if (!node.isAlive()) {
        fail("distributed node exited before binding N2C:\n" + readLog(log));
      }
      try {
        return N2cBlaster.connect(socket, MAGIC);
      } catch (Exception e) {
        last = e;
        Thread.sleep(50);
      }
    }
    throw new IllegalStateException(
        "could not connect to distributed node at " + socket + ":\n" + readLog(log), last);
  }

  private static String readLog(Path log) {
    try {
      return Files.exists(log) ? Files.readString(log) : "<no log>";
    } catch (Exception e) {
      return "<unreadable log: " + e + ">";
    }
  }
}
