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
package com.zw3rk.bean.node.relay;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.node.relay.RelayChainFixtures.Blk;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Closed-loop test of topology (i) with BOTH real ends: the producer ({@link RelayUpstreamClient})
 * dials the relay ({@link RelayUpstreamListener}), authenticates with a credential minted by {@link
 * RelayAuthKeygen}, and serves its chain; the relay follows it into its window. This is the
 * end-to-end producer→relay round trip the NAT-traversal answer rests on.
 */
final class RelayUpstreamClientTest {

  private static final long MAGIC = 2L; // Preview

  private static byte[] seed(int b) {
    byte[] s = new byte[Ed25519.SECRET_KEY_SIZE];
    Arrays.fill(s, (byte) b);
    return s;
  }

  private static void await(BooleanSupplier cond, long timeoutMillis) throws InterruptedException {
    long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
    while (!cond.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("condition not met within " + timeoutMillis + " ms");
      }
      Thread.sleep(20);
    }
  }

  @Test
  @Timeout(30)
  void theProducerDialsTheRelayAuthenticatesAndIsFollowed(@TempDir Path dir) throws Exception {
    int k = 6;
    ChainDb producerDb = new ChainDb(new ImmutableDb(dir.resolve("up")), 2160);
    List<Blk> chain = RelayChainFixtures.chain(k);
    RelayChainFixtures.seed(producerDb, chain);

    // The pool cold key (offline) authorizes a fresh relay-auth credential.
    byte[] coldSecret = seed(0x11);
    byte[] coldVKey = Ed25519.derivePublicKey(coldSecret);
    RelayAuthKeygen.Credential cred = RelayAuthKeygen.mint(coldSecret, 0);

    WindowedChainReader window = new WindowedChainReader(1000, 1000);
    AtomicBoolean running = new AtomicBoolean(true);
    Thread producer = null;
    try (RelayUpstreamListener relay =
        new RelayUpstreamListener(0, MAGIC, coldVKey, window, null, running::get)) {
      relay.start();

      producer =
          Thread.ofVirtual()
              .name("test-producer")
              .start(
                  () ->
                      RelayUpstreamClient.serve(
                          "localhost",
                          relay.port(),
                          MAGIC,
                          cred.authSecret(),
                          cred.cert(),
                          new ChainDbChainReader(producerDb),
                          null,
                          running::get,
                          500));

      await(() -> window.headerCount() == k, 25_000);
      assertEquals(
          chain.get(k - 1).blockNo(),
          window.tip().blockNo(),
          "the relay followed the producer that dialed in");
    } finally {
      running.set(false);
      if (producer != null) {
        producer.interrupt();
        producer.join(2_000);
      }
      producerDb.close();
    }
  }
}
