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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.era.Era;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/**
 * The signer loop's <b>shutdown contract</b>: {@link MithrilSignerLoop#stopAndJoin} must not return
 * while a tick is still in flight, and must not wait for a wedged one forever.
 *
 * <p>Why it matters: the signer reads the {@link com.zw3rk.bean.storage.ImmutableDb} (the
 * {@code CardanoDatabase} digest fold) and it is step 1 of the node's ordered shutdown, several
 * steps ahead of {@code close chain db}. Interrupting the loop thread without waiting for it only
 * <em>requests</em> that it stop — an in-flight tick keeps reading the store while later steps
 * close it. So the stop step has to join. Bounded, because a wedged tick must never hold the whole
 * shutdown (the final UTxO/ledger checkpoints still have to run inside the SIGTERM grace window).
 */
final class MithrilSignerLoopShutdownTest {

  /** A fast tick interval: the loop re-enters {@code tick()} promptly, so the races are tight. */
  private static final Duration TICK = Duration.ofMillis(20);

  /**
   * An observer that parks inside {@code currentEpoch()} — i.e. inside {@code tick()} — until
   * released, standing in for a tick busy in the store. {@code interruptible} models the ordinary
   * tick (it observes the interrupt, restores the flag, and unwinds after a short tail of work);
   * {@code false} models a wedged tick that never notices (a long uninterruptible fold).
   */
  private static final class ParkedObserver implements MithrilChainObserver {

    /** How long a tick keeps touching the store AFTER being interrupted. */
    private static final long UNWIND_NANOS = Duration.ofMillis(250).toNanos();

    final CountDownLatch entered = new CountDownLatch(1);
    final AtomicBoolean released = new AtomicBoolean();
    final AtomicBoolean inFlight = new AtomicBoolean();
    private final boolean interruptible;

    ParkedObserver(boolean interruptible) {
      this.interruptible = interruptible;
    }

    void release() {
      released.set(true);
    }

    @Override
    public long currentEpoch() {
      inFlight.set(true);
      entered.countDown();
      try {
        while (!released.get()) {
          try {
            Thread.sleep(10);
          } catch (InterruptedException interrupted) {
            if (interruptible) {
              // An ordinary tick: note the interrupt for the loop's own check, then finish the
              // work already under way before returning — the window this test is about.
              Thread.currentThread().interrupt();
              long deadline = System.nanoTime() + UNWIND_NANOS;
              while (System.nanoTime() < deadline) {
                Thread.onSpinWait();
              }
              return -1L; // INIT: the tick ends without touching aggregator/custody/context
            }
            // A wedged tick: never notices it was asked to stop.
          }
        }
        return -1L;
      } finally {
        inFlight.set(false);
      }
    }

    @Override
    public MithrilBeacon beacon() {
      throw new UnsupportedOperationException("not reached: currentEpoch() < 0 ends the tick");
    }

    @Override
    public Era currentEra() {
      return Era.CONWAY;
    }

    @Override
    public Optional<Tip> tip() {
      return Optional.empty();
    }

    @Override
    public Map<String, Long> stakeDistribution(long epoch) {
      return Map.of();
    }
  }

  /**
   * A loop over {@code observer}. The aggregator/custody/context collaborators are never reached:
   * {@code tick()} returns {@code INIT} on a negative epoch before touching any of them.
   */
  private static MithrilSignerLoop loopOver(ParkedObserver observer) {
    return new MithrilSignerLoop(
        observer, null, null, null, new MithrilSignerLoop.Config(TICK, true));
  }

  @Test
  void stopAndJoinWaitsForAnInFlightTick() throws InterruptedException {
    ParkedObserver observer = new ParkedObserver(true);
    MithrilSignerLoop loop = loopOver(observer);
    loop.start();
    assertTrue(observer.entered.await(10, TimeUnit.SECONDS), "the loop thread entered a tick");

    assertTrue(
        loop.stopAndJoin(Duration.ofSeconds(5)), "the signer thread exited within the bound");
    assertFalse(
        observer.inFlight.get(),
        "no tick may still be running once the stop step returns — the next shutdown steps"
            + " checkpoint and close the very stores a tick reads");
  }

  @Test
  void stopAndJoinIsBoundedWhenATickWedges() {
    ParkedObserver observer = new ParkedObserver(false);
    MithrilSignerLoop loop = loopOver(observer);
    try {
      loop.start();
      assertTrue(observer.entered.await(10, TimeUnit.SECONDS), "the loop thread entered a tick");

      long startNanos = System.nanoTime();
      boolean exited = loop.stopAndJoin(Duration.ofMillis(300));
      long elapsedMillis = Duration.ofNanos(System.nanoTime() - startNanos).toMillis();

      assertFalse(exited, "a wedged tick cannot be joined — it is reported, not waited out");
      assertTrue(
          elapsedMillis < 5_000,
          "the join is bounded so a wedged tick cannot hang shutdown (took "
              + elapsedMillis
              + "ms)");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    } finally {
      observer.release(); // never leave the wedged tick running past the test
    }
  }

  @Test
  void stopAndJoinWithoutAStartIsANoOp() {
    assertTrue(
        loopOver(new ParkedObserver(true)).stopAndJoin(Duration.ofSeconds(5)),
        "a loop that was never started is already stopped");
  }
}
