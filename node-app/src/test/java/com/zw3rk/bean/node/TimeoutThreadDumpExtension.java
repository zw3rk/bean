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

import com.sun.management.HotSpotDiagnosticMXBean;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.LifecycleMethodExecutionExceptionHandler;
import org.junit.jupiter.api.extension.TestExecutionExceptionHandler;

/**
 * Hang diagnostics for the node-app suite: when a test or lifecycle method fails on a JUnit
 * timeout (the default {@code junit.jupiter.execution.timeout.default} the build sets, or an
 * explicit {@code @Timeout}), print a full thread dump — virtual threads included — to stderr and
 * attach it to the failure, so a CI hang names the test AND shows what every thread was doing.
 *
 * <p>Registered for every node-app test class through {@code META-INF/services} with extension
 * autodetection (see {@code junit-platform.properties}). It never changes an outcome: the original
 * throwable is always rethrown.
 *
 * <p>Virtual threads matter here: {@link Thread#getAllStackTraces()} omits them, and starvation of
 * the virtual-thread carrier pool (parallelism = the CPU count, so 2 on a CI runner) is exactly the
 * failure a hang on a small runner tends to be. {@link HotSpotDiagnosticMXBean#dumpThreads} lists
 * them with their carriers.
 */
public final class TimeoutThreadDumpExtension
    implements TestExecutionExceptionHandler, LifecycleMethodExecutionExceptionHandler {

  /** Bound on the attached text, so a dump of thousands of leaked threads stays readable. */
  private static final int MAX_CHARS = 2_000_000;

  @Override
  public void handleTestExecutionException(ExtensionContext context, Throwable throwable)
      throws Throwable {
    throw dumpIfTimeout(context, throwable);
  }

  @Override
  public void handleBeforeAllMethodExecutionException(ExtensionContext context, Throwable t)
      throws Throwable {
    throw dumpIfTimeout(context, t);
  }

  @Override
  public void handleBeforeEachMethodExecutionException(ExtensionContext context, Throwable t)
      throws Throwable {
    throw dumpIfTimeout(context, t);
  }

  @Override
  public void handleAfterEachMethodExecutionException(ExtensionContext context, Throwable t)
      throws Throwable {
    throw dumpIfTimeout(context, t);
  }

  @Override
  public void handleAfterAllMethodExecutionException(ExtensionContext context, Throwable t)
      throws Throwable {
    throw dumpIfTimeout(context, t);
  }

  private static Throwable dumpIfTimeout(ExtensionContext context, Throwable t) {
    if (!isTimeout(t)) {
      return t;
    }
    String dump = threadDump();
    System.err.println(
        "=== JUnit timeout in " + context.getUniqueId() + ": thread dump follows ===");
    System.err.println(dump);
    System.err.println("=== end of thread dump ===");
    t.addSuppressed(new ThreadDump(dump));
    return t;
  }

  /**
   * JUnit 5.10 reports a same-thread timeout as {@link TimeoutException} and a separate-thread one
   * as an {@code AssertionFailedError} "execution timed out after"; accept either, anywhere in the
   * cause chain.
   */
  static boolean isTimeout(Throwable t) {
    for (Throwable c = t; c != null; c = c.getCause()) {
      if (c instanceof TimeoutException) {
        return true;
      }
      String m = c.getMessage();
      if (m != null && m.contains("timed out after")) {
        return true;
      }
    }
    return false;
  }

  static String threadDump() {
    try {
      Path dir = Files.createTempDirectory("junit-timeout-dump");
      Path file = dir.resolve("threads.txt"); // dumpThreads refuses an existing file
      try {
        ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class)
            .dumpThreads(file.toString(), HotSpotDiagnosticMXBean.ThreadDumpFormat.TEXT_PLAIN);
        String text = Files.readString(file, StandardCharsets.UTF_8);
        return text.length() <= MAX_CHARS
            ? text
            : text.substring(0, MAX_CHARS) + "\n... (truncated at " + MAX_CHARS + " chars)";
      } finally {
        Files.deleteIfExists(file);
        Files.deleteIfExists(dir);
      }
    } catch (IOException | RuntimeException e) {
      return "thread dump failed: " + e;
    }
  }

  /** Carries the dump on the failure (stack trace suppressed: the message is the payload). */
  static final class ThreadDump extends RuntimeException {
    private static final long serialVersionUID = 1L;

    ThreadDump(String dump) {
      super("thread dump at the timeout:\n" + dump, null, false, false);
    }
  }
}
