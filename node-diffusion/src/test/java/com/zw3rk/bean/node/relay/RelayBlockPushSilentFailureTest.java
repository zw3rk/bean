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

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import java.io.ByteArrayOutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.PrintStream;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A relay that never answers a push must be reported, not swallowed.
 *
 * <p><b>The incident this pins (magic-164 producer, 2026-08-25).</b> {@code
 * -Dbean.relay.blockPush=true} was enabled on the producer while the relay end did not understand
 * {@link MiniProtocolId#RELAY_BLOCK_PUSH}. Every push went unanswered — 1023 pushes, ZERO acks —
 * and {@link RelayBlockPushClient#run} ended each one <em>silently</em> ("end quietly;
 * RelayUpstreamClient re-dials"), so the operator had no signal at all: the push looked like it was
 * working. Worse, each unanswered push preceded the relay tearing the bearer down, and that duplex
 * also carries TxSubmission2 ingest — so the invisible fault starved the mempool.
 *
 * <p>The fix is observability, not behaviour: the client still ends and still lets the serve loop
 * re-dial, but a connection that pushed at least once and was acked ZERO times now logs a WARNING
 * naming the lockstep-deploy mismatch.
 */
final class RelayBlockPushSilentFailureTest {

  @Test
  @Timeout(30)
  void aRelayThatNeverAcksIsReportedNotSwallowed() throws Exception {
    // A loopback mux pair: A is the producer (push client), B is the "relay" that never acks.
    PipedInputStream aIn = new PipedInputStream(1 << 16);
    PipedOutputStream bOut = new PipedOutputStream(aIn);
    PipedInputStream bIn = new PipedInputStream(1 << 16);
    PipedOutputStream aOut = new PipedOutputStream(bIn);
    Mux muxA = new Mux(new StreamBearer(aIn, aOut));
    Mux muxB = new Mux(new StreamBearer(bIn, bOut));
    muxA.start();
    muxB.start();

    CountDownLatch pushSeen = new CountDownLatch(1);
    Thread relay =
        Thread.ofPlatform()
            .name("fake-relay-never-acks")
            .start(
                () -> {
                  try {
                    // Receive the push and deliberately send NO ack — the lockstep mismatch shape.
                    muxB.responderChannel(MiniProtocolId.RELAY_BLOCK_PUSH)
                        .receive(RelayBlockPush::decodeRequest);
                    pushSeen.countDown();
                  } catch (RuntimeException ignored) {
                    pushSeen.countDown();
                  }
                  muxB.close(); // the relay drops the bearer, exactly as observed in production
                });

    AtomicBoolean running = new AtomicBoolean(true);
    RelayBlockPushClient.BlockSource source =
        new RelayBlockPushClient.BlockSource() {
          @Override
          public long currentVersion() {
            return 0;
          }

          @Override
          public Optional<Next> awaitNext(long afterVersion, Duration timeout) {
            if (afterVersion < 1) {
              // canonicalBareBlock fails closed on undecodable bytes, so opaque bytes are fine.
              return Optional.of(new Next(1, new byte[] {(byte) 0x80}, new byte[] {(byte) 0x80}));
            }
            return Optional.empty();
          }
        };

    PrintStream originalErr = System.err;
    ByteArrayOutputStream captured = new ByteArrayOutputStream();
    try {
      System.setErr(new PrintStream(captured, true));
      new RelayBlockPushClient(
              muxA.channel(MiniProtocolId.RELAY_BLOCK_PUSH), source, running::get)
          .run();
    } finally {
      System.setErr(originalErr);
      running.set(false);
      muxA.close();
      relay.join(TimeUnit.SECONDS.toMillis(5));
    }

    assertTrue(pushSeen.await(5, TimeUnit.SECONDS), "the relay should have received our push");
    String log = captured.toString();
    assertTrue(
        log.contains("ZERO acks"),
        "a never-acked push connection must be reported, not swallowed; got: " + log);
  }
}
