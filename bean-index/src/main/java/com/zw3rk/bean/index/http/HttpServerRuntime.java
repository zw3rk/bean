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
package com.zw3rk.bean.index.http;

import com.sun.net.httpserver.HttpServer;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Shared lifecycle helpers for the JDK HTTP servers. */
public final class HttpServerRuntime {

  private static final int STOP_DELAY_SECONDS = 1;
  private static final int EXECUTOR_DRAIN_SECONDS = 10;

  private HttpServerRuntime() {}

  public static ExecutorService newExecutor() {
    return Executors.newVirtualThreadPerTaskExecutor();
  }

  public static void close(HttpServer server, ExecutorService executor) {
    if (server != null) {
      server.stop(STOP_DELAY_SECONDS);
    }
    shutdownExecutor(executor);
  }

  /** Graceful executor drain (up to {@link #EXECUTOR_DRAIN_SECONDS}), then force; null-safe. */
  public static void shutdownExecutor(ExecutorService executor) {
    if (executor == null) {
      return;
    }
    executor.shutdown();
    try {
      if (!executor.awaitTermination(EXECUTOR_DRAIN_SECONDS, TimeUnit.SECONDS)) {
        executor.shutdownNow();
      }
    } catch (InterruptedException e) {
      executor.shutdownNow();
      Thread.currentThread().interrupt();
    }
  }
}
