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
package com.zw3rk.bean.network.mux;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * WS81 item 3 (owner decision 2026-10-01): a storage failure is node-wide wherever it occurs —
 * upstream's {@code consensusRethrowPolicy} shuts the node down for one even on a peer's thread
 * ({@code release-ouroboros-consensus-4.2.0.0} {@code Node/RethrowPolicy.hs:55-90}). A
 * per-connection thread's handler therefore halts the node for a failure the registered classifier
 * calls node-wide, and keeps ending only the connection for anything else.
 *
 * <p>This module cannot see the storage module; {@code FullNodeMain} registers the storage
 * classifier. Here a stand-in type is registered, which is exactly the contract.
 */
final class Regression_ws81_node_wide_failure_on_a_peer_thread {

  /** A stand-in for a storage failure (the storage module is not on this test classpath). */
  private static final class SimulatedStorageFailure extends RuntimeException {
    SimulatedStorageFailure() {
      super("injected: reading a block from disk failed");
    }
  }

  private final List<Integer> halts = new CopyOnWriteArrayList<>();
  private NodeFatal.Halter previousHalter;
  private Predicate<Throwable> previousClassifier;

  @BeforeEach
  void armAndClassify() {
    previousHalter = NodeFatal.arm(halts::add);
    previousClassifier = NodeFatal.classifyNodeWide(t -> t instanceof SimulatedStorageFailure);
  }

  @AfterEach
  void restore() {
    NodeFatal.arm(previousHalter);
    NodeFatal.classifyNodeWide(previousClassifier);
  }

  private static void runOn(Thread.UncaughtExceptionHandler handler, Throwable thrown)
      throws InterruptedException {
    Thread t =
        Thread.ofVirtual()
            .uncaughtExceptionHandler(handler)
            .start(
                () -> {
                  if (thrown instanceof RuntimeException r) {
                    throw r;
                  }
                  throw (Error) thrown;
                });
    t.join(TimeUnit.SECONDS.toMillis(5));
  }

  /** − A storage failure that escapes a per-connection thread halts the node. */
  @Test
  @Timeout(10)
  void aStorageFailureOnAPerConnectionThreadHaltsTheNode() throws Exception {
    Mux mux = new Mux(new PeerThreadFailuresTest.IdleBearer()).peerLabel("ws81-peer");
    mux.start();
    runOn(PeerThreadFailures.endsConnection("ws81-role", mux), new SimulatedStorageFailure());
    assertEquals(List.of(NodeFatal.EXIT_CODE), halts, "a storage failure is node-wide");
  }

  /** − Also on a non-essential responder, whose RuntimeException otherwise keeps the bearer. */
  @Test
  @Timeout(10)
  void aStorageFailureOnANonEssentialResponderHaltsTheNode() throws Exception {
    Mux mux = new Mux(new PeerThreadFailuresTest.IdleBearer()).peerLabel("ws81-peer");
    mux.start();
    runOn(
        PeerThreadFailures.endsConnectionOnError("ws81-txsub", mux), new SimulatedStorageFailure());
    assertEquals(List.of(NodeFatal.EXIT_CODE), halts, "a storage failure is node-wide");
  }

  /** − Also when per-connection work hands the failure back ({@code connectionFailed}). */
  @Test
  void aStorageFailureHandedBackFromPerConnectionWorkHaltsTheNode() {
    PeerThreadFailures.connectionFailed(
        "ws81-fetch", "ws81-peer", new SimulatedStorageFailure(), () -> {});
    assertEquals(List.of(NodeFatal.EXIT_CODE), halts, "a storage failure is node-wide");
  }

  /** + Anything else still ends only the connection: counted, closed, no halt. */
  @Test
  @Timeout(10)
  void anyOtherFailureStillEndsOnlyTheConnection() throws Exception {
    Mux mux = new Mux(new PeerThreadFailuresTest.IdleBearer()).peerLabel("ws81-peer");
    mux.start();
    long before = PeerThreadFailures.shared().failures("ws81-other");
    runOn(PeerThreadFailures.endsConnection("ws81-other", mux), new IllegalStateException("x"));
    assertTrue(mux.isClosed());
    assertEquals(before + 1, PeerThreadFailures.shared().failures("ws81-other"));
    assertEquals(List.of(), halts);
  }

  /** + The FATAL line names the storage remedy for a classified failure. */
  @Test
  void theRemedyOfAStorageFailureNamesTheDisk() {
    String line = NodeFatal.fatalLine("t", new SimulatedStorageFailure(), true);
    assertTrue(line.contains("storage failure"), line);
    assertFalse(NodeFatal.remedy(new IllegalStateException("x")).contains("storage"));
  }
}
