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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.node.DiffusionObserver;
import com.zw3rk.bean.node.DiffusionPath;
import com.zw3rk.bean.node.relay.RelayChainFixtures.Blk;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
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
  private static final long EXPIRES = 4_102_444_800L;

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
    RelayAuthKeygen.Credential cred = RelayAuthKeygen.mint(coldSecret, MAGIC, 0, EXPIRES);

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

  // ---------------------------------------------------------------------------------------------
  // A2: the relay-egress serve path is wrapped so a relay pulling our forged block is recorded on
  // the RELAY_EGRESS diffusion path (forge-diffusion-<net>.csv relay_announce_ms/relay_n_pulls).
  // ---------------------------------------------------------------------------------------------

  /** A reader that serves a block for any point — the egress delegate under wrap. */
  private static final class FakeReader implements ChainReader {
    @Override
    public Tip tip() {
      return new Tip(Point.ORIGIN, 0);
    }

    @Override
    public Optional<Point> findIntersect(List<Point> points) {
      return Optional.of(Point.ORIGIN);
    }

    @Override
    public Optional<ServedHeader> nextHeader(Point cursor) {
      return Optional.empty();
    }

    @Override
    public Optional<byte[]> block(Point point) {
      return Optional.of(new byte[] {(byte) point.slotNo()});
    }

    @Override
    public List<byte[]> blockRange(Point from, Point to) {
      return List.of(new byte[] {1});
    }
  }

  @Test
  void egressReaderTagsAnnounceAndPullWithRelayEgress() {
    // The production wrap RelayUpstreamClient.serve now hands N2nDuplex: every announce/pull it
    // feeds the observer must carry DiffusionPath.RELAY_EGRESS so the tracker attributes the
    // egress.
    List<DiffusionPath> announces = new ArrayList<>();
    List<DiffusionPath> pulls = new ArrayList<>();
    DiffusionObserver capture =
        new DiffusionObserver() {
          @Override
          public void onAnnounce(byte[] h, long slot, String peer, DiffusionPath path) {
            announces.add(path);
          }

          @Override
          public void onPull(byte[] h, long slot, String peer, DiffusionPath path) {
            pulls.add(path);
          }
        };

    ChainReader served =
        RelayUpstreamClient.egressReader(new FakeReader(), "10.0.0.9", 4002, capture);
    served.onServedForward(Point.at(42L, new byte[32])); // a ChainSync RollForward
    served.block(Point.at(42L, new byte[32])); // a BlockFetch pull

    assertEquals(List.of(DiffusionPath.RELAY_EGRESS), announces, "announce tagged RELAY_EGRESS");
    assertEquals(List.of(DiffusionPath.RELAY_EGRESS), pulls, "pull tagged RELAY_EGRESS");
  }

  @Test
  void egressReaderWithNoopObserverIsATransparentDecorator() {
    // Negative / back-compat: the legacy serve overload passes no observer (NOOP). The wrap must
    // still serve the block verbatim and never throw — the relay follow is unaffected.
    ChainReader served =
        RelayUpstreamClient.egressReader(
            new FakeReader(), "10.0.0.9", 4002, DiffusionObserver.NOOP);
    Optional<byte[]> body = served.block(Point.at(7L, new byte[32]));
    served.onServedForward(Point.at(7L, new byte[32]));
    assertTrue(body.isPresent(), "the NOOP-wrapped egress reader serves the block transparently");
    assertEquals(7, body.orElseThrow()[0], "returns the delegate's bytes unchanged");
  }

  @Test
  @Timeout(30)
  void theRelayEgressServePathFiresRelayEgressDiffusionEvents(@TempDir Path dir) throws Exception {
    // End-to-end exact-gap regression: with A2, serving our chain over the producer→relay upstream
    // link fires the observer with RELAY_EGRESS as the relay follows + pulls. Pre-A2 the egress
    // handed a bare reader → zero relay diffusion events (the measured blind spot).
    int k = 6;
    ChainDb producerDb = new ChainDb(new ImmutableDb(dir.resolve("up")), 2160);
    List<Blk> chain = RelayChainFixtures.chain(k);
    RelayChainFixtures.seed(producerDb, chain);

    byte[] coldSecret = seed(0x22);
    byte[] coldVKey = Ed25519.derivePublicKey(coldSecret);
    RelayAuthKeygen.Credential cred = RelayAuthKeygen.mint(coldSecret, MAGIC, 0, EXPIRES);

    List<DiffusionPath> pullPaths = Collections.synchronizedList(new ArrayList<>());
    List<DiffusionPath> announcePaths = Collections.synchronizedList(new ArrayList<>());
    DiffusionObserver capture =
        new DiffusionObserver() {
          @Override
          public void onAnnounce(byte[] h, long slot, String peer, DiffusionPath path) {
            announcePaths.add(path);
          }

          @Override
          public void onPull(byte[] h, long slot, String peer, DiffusionPath path) {
            pullPaths.add(path);
          }
        };

    WindowedChainReader window = new WindowedChainReader(1000, 1000);
    AtomicBoolean running = new AtomicBoolean(true);
    Thread producer = null;
    try (RelayUpstreamListener relay =
        new RelayUpstreamListener(0, MAGIC, coldVKey, window, null, running::get)) {
      relay.start();

      producer =
          Thread.ofVirtual()
              .name("test-producer-egress")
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
                          500,
                          capture));

      // The relay follows (headers roll → announces) and pulls the bodies (→ pulls).
      await(() -> window.headerCount() == k && !pullPaths.isEmpty(), 25_000);

      assertTrue(!announcePaths.isEmpty(), "the relay was announced our headers over the egress");
      assertTrue(!pullPaths.isEmpty(), "the relay pulled our blocks over the egress");
      assertTrue(
          announcePaths.stream().allMatch(DiffusionPath::isRelayEgress),
          "every egress announce is tagged RELAY_EGRESS");
      assertTrue(
          pullPaths.stream().allMatch(DiffusionPath::isRelayEgress),
          "every egress pull is tagged RELAY_EGRESS");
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
