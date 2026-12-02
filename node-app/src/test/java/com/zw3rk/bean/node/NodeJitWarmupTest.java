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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * P3-C: the background startup JIT warmup runs asynchronously and cleanly, is skipped by the
 * opt-out property, and launches at most once per JVM.
 */
@DisplayName("NodeJitWarmup")
class NodeJitWarmupTest {

  @BeforeAll
  static void installBackendFirst() {
    // Mirror production order (installBootGuards before BootConfigStage.resolve): the warmup
    // verifies a signature, which latches the verifier, so arm libsodium first like the boot
    // does. Best-effort — without libsodium the BouncyCastle default still verifies.
    NativeCrypto.installLibsodiumEd25519();
  }

  @Test
  void warmupRunsAsynchronouslyAndCompletesCleanly() throws Exception {
    // The synchronous pass completes without throwing (direct, on the test thread).
    assertDoesNotThrow(NodeJitWarmup::runWarmup);

    // The async launch completes its future (the daemon runs the same pass).
    System.setProperty(NodeJitWarmup.ENABLED_PROPERTY, "true");
    try {
      CompletableFuture<Void> future = NodeJitWarmup.startAsync();
      future.get(60, TimeUnit.SECONDS);
      assertTrue(future.isDone());
    } finally {
      System.clearProperty(NodeJitWarmup.ENABLED_PROPERTY);
    }
  }

  @Test
  void optOutPropertySkipsWarmup() throws Exception {
    Set<Long> before = warmupThreadIds();
    System.setProperty(NodeJitWarmup.ENABLED_PROPERTY, "false");
    try {
      CompletableFuture<Void> future = NodeJitWarmup.startAsync();
      // Already completed: nothing was launched, nothing to wait for.
      assertTrue(future.isDone(), "opted-out warmup must return a completed future");
      future.get(5, TimeUnit.SECONDS);
    } finally {
      System.clearProperty(NodeJitWarmup.ENABLED_PROPERTY);
    }
    // No warmup thread may appear after the opted-out call (a stale daemon from another test
    // dying between the snapshots only removes ids, never adds one).
    Thread.sleep(200);
    Set<Long> after = warmupThreadIds();
    after.removeAll(before);
    assertTrue(after.isEmpty(), "opted-out warmup must not spawn a thread, saw: " + after);
  }

  @Test
  void repeatedStartAsyncCallsAreIdempotent() {
    System.setProperty(NodeJitWarmup.ENABLED_PROPERTY, "true");
    try {
      CompletableFuture<Void> first = NodeJitWarmup.startAsync();
      CompletableFuture<Void> second = NodeJitWarmup.startAsync();
      assertSame(first, second, "repeated launches must return the same future");
      assertTrue(warmupThreadIds().size() <= 1, "at most one warmup thread per JVM");
    } finally {
      System.clearProperty(NodeJitWarmup.ENABLED_PROPERTY);
    }
  }

  private static Set<Long> warmupThreadIds() {
    Set<Long> ids = new HashSet<>();
    for (Thread thread : Thread.getAllStackTraces().keySet()) {
      if ("bean-jit-warmup".equals(thread.getName())) {
        ids.add(thread.threadId());
      }
    }
    return ids;
  }
}
