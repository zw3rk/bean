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
package com.zw3rk.bean.network.protocols.leios.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.mux.PeerThreadFailures;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.relay.LoopbackBind;
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * WS81 item 1, Leios EB fetch: the check of a peer's EB-layer body (the EB body and its closure's
 * txs: decode, hash against the offered point and the EB's references) is per-connection work.
 *
 * <p><b>Upstream.</b> The Leios prototype checks an EB body and a closure's txs on the per-peer
 * LeiosFetch client thread and raises an {@code error} on a mismatch, which ends that connection
 * ({@code ouroboros-consensus-leios} {@code 6dc84b8} {@code LeiosDemoLogic.hs:563-568} "on the main
 * peer thread", {@code :584-590}, {@code :676-681}, {@code :846-855}).
 *
 * <p><b>Before WS81.</b> The standing EB connection runs on {@code leios-eb-fetch}, and the closure
 * ladder's throwaway fetches on the puller's threads; WS78 made all of them node-wide. So an {@link
 * Error} raised by one peer's body halted the node, and a malformed EB body read as "no reply" with
 * the connection kept.
 *
 * <p>An upstream relay holds one EB and its closure. The decode is the production decoder; the seam
 * raises the failure inside the body check on the FIRST reply only.
 */
final class Regression_ws81_eb_body_check_is_per_connection {

  private static final long MAGIC = 164;
  private static final String ROLE = "leios-eb-body-check";

  private final List<Integer> halts = new CopyOnWriteArrayList<>();
  private NodeFatal.Halter previousHalter;
  private Function<byte[], DemoLeiosFetch> previousDecoder;

  @BeforeEach
  void armRecordingHalter() {
    previousHalter = NodeFatal.arm(halts::add);
  }

  @AfterEach
  void restore() {
    NodeFatal.arm(previousHalter);
    LeiosEbFollower.useFetchReplyDecoderForTest(previousDecoder);
  }

  /** − Standing link: an Error in the EB body check ends that connection; no halt; it goes on. */
  @Test
  @Timeout(60)
  void anErrorInTheStandingBodyCheckEndsTheConnectionAndTheFollowGoesOn() throws Exception {
    Standing s = standing(() -> new StackOverflowError("injected in the EB body check"));
    assertEquals(List.of(), halts, "a peer's EB body check failing must never halt the node");
    assertTrue(s.counted >= 1, "the failure is counted under " + ROLE + ": " + s.counted);
    assertTrue(s.closureHeld, "the follow reconnected and stored the EB and its closure");
    assertTrue(s.followAlive, "the standing follow is still running");
  }

  /** − Standing link: a malformed EB body ends that connection, counted (was: read as no reply). */
  @Test
  @Timeout(60)
  void aMalformedStandingBodyEndsTheConnectionCounted() throws Exception {
    Standing s = standing(() -> new CborException("injected: the EB body is malformed"));
    assertEquals(List.of(), halts);
    assertTrue(s.counted >= 1, "the failure is counted under " + ROLE + ": " + s.counted);
    assertTrue(s.closureHeld, "the follow reconnected and stored the EB and its closure");
  }

  /** − Throwaway (ladder) fetch: an Error in the body check is a failed fetch, never a halt. */
  @Test
  @Timeout(60)
  void anErrorInAThrowawayBodyCheckIsAFailedFetchNotAHalt() throws Exception {
    Fixture f = new Fixture();
    try (RelayServer relay = f.relay()) {
      failFirstDecode(() -> new StackOverflowError("injected in the closure-ladder body check"));
      long before = PeerThreadFailures.shared().failures(ROLE);
      LeiosRelayStore client = new LeiosRelayStore();
      AtomicReference<Object> outcome = new AtomicReference<>();
      // The ladder's fetch runs on a node-wide thread (NodeFatal.HANDLER), as LeiosClosureSources'
      // race attempts and the puller's tasks do.
      Thread attempt =
          Thread.ofVirtual()
              .uncaughtExceptionHandler(NodeFatal.HANDLER)
              .start(
                  () ->
                      outcome.set(
                          LeiosEbFollower.fetchClosureOutcome(
                              LoopbackBind.host(),
                              relay.port(),
                              MAGIC,
                              f.point,
                              client,
                              LeiosEbFollower.TARGETED_REPLY_TIMEOUT_NANOS)));
      attempt.join(30_000);
      assertEquals(List.of(), halts, "a peer's EB body check failing must never halt the node");
      assertEquals(ClosureFetchOutcome.FETCH_FAILED, outcome.get(), "a failed fetch, reported");
      assertEquals(before + 1, PeerThreadFailures.shared().failures(ROLE), "counted");
      assertEquals(
          ClosureFetchOutcome.SERVED,
          LeiosEbFollower.fetchClosureOutcome(
              LoopbackBind.host(),
              relay.port(),
              MAGIC,
              f.point,
              client,
              LeiosEbFollower.TARGETED_REPLY_TIMEOUT_NANOS),
          "the next attempt is served");
    }
  }

  private record Standing(long counted, boolean closureHeld, boolean followAlive) {}

  private Standing standing(Supplier<? extends Throwable> firstFailure) throws Exception {
    Fixture f = new Fixture();
    LeiosRelayStore client = new LeiosRelayStore();
    AtomicBoolean running = new AtomicBoolean(true);
    Thread follower = null;
    try (RelayServer relay = f.relay()) {
      failFirstDecode(firstFailure);
      long before = PeerThreadFailures.shared().failures(ROLE);
      LeiosClosureSource source = new LeiosClosureSource(LoopbackBind.host(), relay.port(), MAGIC);
      // The production standing thread is node-wide: LeiosBootWiring starts it with
      // NodeFatal.HANDLER.
      follower =
          Thread.ofVirtual()
              .name("leios-eb-fetch")
              .uncaughtExceptionHandler(NodeFatal.HANDLER)
              .start(
                  () ->
                      LeiosEbFollower.follow(
                          source.host(),
                          source.port(),
                          source.magic(),
                          LeiosClosureSources.of(source, List.of()),
                          client,
                          running::get,
                          LeiosClosurePuller.AcquisitionListener.NONE,
                          LeiosClosureSources.AttemptObserver.NONE,
                          puller -> {},
                          new LeiosEbFollower.Tuning(5_000, 50, false)));
      for (int i = 0; i < 400 && !client.hasTxs(f.point) && halts.isEmpty(); i++) {
        Thread.sleep(50);
      }
      Thread.sleep(200); // let a late halt (if any) land before the asserts
      return new Standing(
          PeerThreadFailures.shared().failures(ROLE) - before,
          client.hasTxs(f.point),
          follower.isAlive());
    } finally {
      running.set(false);
      if (follower != null) {
        follower.interrupt();
        follower.join(5_000);
      }
    }
  }

  /** The seam raises {@code failure} inside the body check on the first reply decoded. */
  private void failFirstDecode(Supplier<? extends Throwable> failure) {
    AtomicInteger decoded = new AtomicInteger();
    previousDecoder =
        LeiosEbFollower.useFetchReplyDecoderForTest(
            reply -> {
              if (decoded.getAndIncrement() == 0) {
                Throwable t = failure.get();
                if (t instanceof Error e) {
                  throw e;
                }
                throw (RuntimeException) t;
              }
              return DemoLeiosFetch.decode(reply);
            });
  }

  /** One EB with a two-tx closure, held by an upstream relay. */
  private static final class Fixture {
    final List<byte[]> txs = List.of(new byte[] {1, 2, 3}, new byte[] {4, 5});
    final DemoLeiosFetch.Block eb =
        new DemoLeiosFetch.Block(
            List.of(
                new DemoLeiosFetch.TxRef(Blake2b.hash256(txs.get(0)), 3),
                new DemoLeiosFetch.TxRef(Blake2b.hash256(txs.get(1)), 2)));
    final DemoPoint point = new DemoPoint(8181, eb.computeEbHash());

    RelayServer relay() throws java.io.IOException {
      LeiosRelayStore store = new LeiosRelayStore();
      store.putEb(point, eb);
      store.putTxs(point, txs);
      RelayServer relay = LoopbackBind.relay(MAGIC, emptyReader()).leiosRelay(store);
      relay.start();
      return relay;
    }
  }

  private static ChainReader emptyReader() {
    return new ChainReader() {
      @Override
      public Tip tip() {
        return new Tip(Point.ORIGIN, 0);
      }

      @Override
      public Optional<Point> findIntersect(List<Point> points) {
        return Optional.empty();
      }

      @Override
      public Optional<ServedHeader> nextHeader(Point cursor) {
        return Optional.empty();
      }

      @Override
      public Optional<byte[]> block(Point point) {
        return Optional.empty();
      }
    };
  }
}
