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
package com.zw3rk.bean.testkit.cbordataset;

import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Runs one decode under a wall-clock bound and classifies what happened into exactly one {@link
 * Outcome} (CBD rule 5):
 *
 * <ul>
 *   <li>{@code ACCEPT}: the codec returned;
 *   <li>{@code REJECT}: it threw one of the rejection types its mapping declares;
 *   <li>{@code CRASH}: it threw anything else, an {@link Error} included;
 *   <li>{@code HANG}: it did not finish within the bound.
 * </ul>
 *
 * <p>The decode runs on a worker thread with a fixed 1 MiB stack, the JVM's usual default, so a
 * decoder that recurses on hostile nesting overflows here as it would on a node thread. A worker
 * that exceeds the bound cannot be killed: it is interrupted and abandoned, a new one takes over,
 * and the run is aborted once too many are stuck.
 */
public final class SampleRunner implements AutoCloseable {

  private static final long STACK_BYTES = 1L << 20;
  private static final int MAX_ABANDONED = 32;

  /** What one run produced. */
  public record Result(Outcome outcome, byte[] reencoded, Throwable thrown) {}

  private final Duration timeout;
  private ExecutorService executor = newExecutor();
  private int abandoned;

  public SampleRunner(Duration timeout) {
    this.timeout = timeout;
  }

  private static ExecutorService newExecutor() {
    return Executors.newSingleThreadExecutor(
        r -> {
          Thread t = new Thread(null, r, "cbor-dataset-sample", STACK_BYTES);
          t.setDaemon(true);
          return t;
        });
  }

  /** Run {@code mapping}'s codec on {@code input}. */
  public Result run(RuleMapping mapping, byte[] input) {
    Future<Result> f = executor.submit(() -> attempt(mapping, input));
    try {
      return f.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
    } catch (TimeoutException e) {
      f.cancel(true);
      executor.shutdownNow();
      executor = newExecutor();
      if (++abandoned > MAX_ABANDONED) {
        throw new IllegalStateException(
            MAX_ABANDONED + " worker threads are stuck in decoders that never return; aborting");
      }
      return new Result(Outcome.HANG, null, null);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("the harness was interrupted", e);
    } catch (ExecutionException e) {
      throw new IllegalStateException("the harness worker failed", e.getCause());
    }
  }

  private static Result attempt(RuleMapping mapping, byte[] input) {
    try {
      return new Result(Outcome.ACCEPT, mapping.codec().run(input), null);
    } catch (Throwable thrown) {
      boolean declared = thrown instanceof Exception && mapping.isDeclaredRejection(thrown);
      return new Result(declared ? Outcome.REJECT : Outcome.CRASH, null, thrown);
    }
  }

  /** The number of worker threads abandoned after a HANG. */
  public int abandonedWorkers() {
    return abandoned;
  }

  @Override
  public void close() {
    executor.shutdownNow();
  }
}
