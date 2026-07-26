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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (RELAY-12 / PERF-7): a body read from the served window must NOT be done under the
 * {@link WindowedChainReader} instance monitor. The off-heap {@link DiskBodyStore} read is a
 * positional disk pread that, on a page-cache miss, blocks for real I/O; holding it under {@code
 * this} would serialize the whole serve path — every parked ChainSync responder's {@code
 * tip()}/{@code nextHeader()}, every other peer's body read, and ingest ({@code addBlock}) — behind
 * one cold read (deep review 2026-07-13, RELAY-12).
 *
 * <p>The fix resolves the read plan ({@link BodyStore#locate}, an index lookup) under the monitor
 * but executes {@link BodyStore.PendingRead#read} OUTSIDE it. This pins both halves: (1) a body
 * read in flight does not block a concurrent {@code addBlock}; (2) a body whose segment is unlinked
 * by a concurrent reorg mid-read reads back as an empty miss (the caller refetches) rather than
 * torn or partial bytes.
 */
final class Regression_relay12_window_body_read_outside_monitor {

  @Test
  @Timeout(30)
  void aBodyReadInFlightDoesNotBlockConcurrentIngestUnderTheMonitor() throws Exception {
    List<RelayChainFixtures.Blk> chain = RelayChainFixtures.chain(3);
    CountDownLatch readerEntered =
        new CountDownLatch(1); // the reader has begun its off-monitor read
    CountDownLatch releaseReader = new CountDownLatch(1); // gate that keeps the read blocked
    LatchBodyStore bodies = new LatchBodyStore(readerEntered, releaseReader);
    WindowedChainReader window = new WindowedChainReader(100, bodies, null);

    assertTrue(window.addBlock(chain.get(0).followBlock()), "seed block 0 (stores its body)");

    // A serve thread reads block 0's body — it blocks INSIDE the (off-monitor) read on
    // releaseReader.
    AtomicReference<Optional<byte[]>> served = new AtomicReference<>();
    Thread reader =
        Thread.ofVirtual()
            .name("relay12-reader")
            .start(() -> served.set(window.block(chain.get(0).point())));
    assertTrue(
        readerEntered.await(5, TimeUnit.SECONDS),
        "the reader reached the body read (locate() resolved under the monitor, read() runs outside"
            + " it)");

    // With the read in flight (and blocked), a concurrent ingest MUST still acquire the monitor and
    // advance the window. Before the fix (read under `this`) this addBlock deadlocks on the reader.
    CountDownLatch ingestDone = new CountDownLatch(1);
    Thread ingest =
        Thread.ofVirtual()
            .name("relay12-ingest")
            .start(
                () -> {
                  window.addBlock(chain.get(1).followBlock());
                  window
                      .tip(); // also a monitored read — must not be serialized behind the body read
                  ingestDone.countDown();
                });
    assertTrue(
        ingestDone.await(5, TimeUnit.SECONDS),
        "ingest + tip() proceed while a body read is in flight — the read is not held under the"
            + " monitor");

    releaseReader.countDown(); // let the reader finish
    reader.join(5_000);
    ingest.join(5_000);
    assertArrayEquals(
        chain.get(0).body(),
        served.get().orElseThrow(),
        "the in-flight read still served the body");

    window.close();
  }

  @Test
  @Timeout(20)
  void aBodyLocatedThenEvictedMidReadReadsBackAsAnEmptyMissNotTornBytes(@TempDir Path tmp) {
    try (DiskBodyStore store = new DiskBodyStore(tmp.resolve("bodies"), 1L)) {
      // segmentBytes=1 ⇒ every put after the first rolls to a fresh segment, so a body's segment
      // can
      // be sealed and unlinked independently — the reorg/eviction race we must tolerate.
      byte[] h1 = hash(1);
      byte[] b1 = body(1);
      store.put(h1, b1);

      // A read located while the body is held serves it (positive control).
      assertArrayEquals(
          b1, store.locate(h1).orElseThrow().read().orElseThrow(), "located body reads back");

      // Now capture a read plan, THEN evict the body (its segment is sealed by the next put and
      // unlinked by remove → its FileChannel is closed) BEFORE executing the read.
      BodyStore.PendingRead pending = store.locate(h1).orElseThrow();
      store.put(hash(2), body(2)); // rolls + seals segment 0
      store.remove(h1); // segment 0 live→0, sealed → closeAndDelete: its channel is closed

      assertTrue(
          pending.read().isEmpty(),
          "a read whose segment was unlinked mid-flight is an empty miss (caller refetches), never"
              + " torn bytes");
    }
  }

  /** 32-byte distinct hash. */
  private static byte[] hash(int n) {
    byte[] h = new byte[32];
    h[0] = (byte) n;
    return h;
  }

  /** A small distinct body. */
  private static byte[] body(int n) {
    return ("body-" + n).getBytes();
  }

  /**
   * A {@link BodyStore} over an in-memory delegate whose {@link PendingRead#read} blocks on a gate
   * — standing in for a slow (page-cache-missing) disk read so the test can prove the read runs
   * outside the monitor. {@code locate()} resolves the bytes synchronously (as the real store does
   * under the monitor); only {@code read()} blocks.
   */
  private static final class LatchBodyStore implements BodyStore {
    private final InMemoryBodyStore delegate = new InMemoryBodyStore(1024);
    private final CountDownLatch readerEntered;
    private final CountDownLatch releaseReader;

    LatchBodyStore(CountDownLatch readerEntered, CountDownLatch releaseReader) {
      this.readerEntered = readerEntered;
      this.releaseReader = releaseReader;
    }

    @Override
    public void put(byte[] hash, byte[] body) {
      delegate.put(hash, body);
    }

    @Override
    public Optional<byte[]> get(byte[] hash) {
      return delegate.get(hash);
    }

    @Override
    public Optional<PendingRead> locate(byte[] hash) {
      Optional<byte[]> body = delegate.get(hash); // resolved under the caller's monitor
      if (body.isEmpty()) {
        return Optional.empty();
      }
      return Optional.of(
          () -> {
            readerEntered.countDown();
            try {
              releaseReader.await(); // block OUTSIDE the monitor, as a cold disk pread would
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
            return body;
          });
    }

    @Override
    public void remove(byte[] hash) {
      delegate.remove(hash);
    }

    @Override
    public void clear() {
      delegate.clear();
    }
  }
}
