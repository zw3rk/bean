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

/**
 * WS78 — what an unhandled failure on a <b>node-wide</b> thread does: one FATAL line, then the JVM
 * halts with {@link #EXIT_CODE}.
 *
 * <p><b>Upstream.</b> A node-wide consensus thread is forked with {@code forkLinkedThread} (for
 * example {@code NodeKernel.blockForging}, ouroboros-consensus {@code
 * release-ouroboros-consensus-4.2.0.0} {@code NodeKernel.hs:379}). That links it to the thread that
 * created the registry ({@code linkToRegistry}, in-tree at {@code
 * release-ouroboros-consensus-0.20.0.0} {@code Util/ResourceRegistry.hs:1247-1265}), so an
 * exception in it is rethrown there as {@code ExceptionInLinkedThread}. {@code runWith} traces it
 * and rethrows it ({@code release-ouroboros-consensus-4.2.0.0} {@code Node.hs:484-501}), and
 * cardano-node's top-level handler prints it and exits with {@code ExitFailure 1} (cardano-node
 * {@code 11.1.0} {@code Handlers/TopLevel.hs:182-195}). The node does not keep running without the
 * thread. bean's long-running threads are not linked to {@code main}, so an {@link Error} killed
 * the thread and left the node running without it (WS77 "thread death"). Halting lets the
 * supervisor restart the node from its on-disk state, as upstream does.
 *
 * <p><b>Two ways in.</b> A node-wide thread gets {@link #HANDLER} as its uncaught-exception
 * handler, so whatever its loop does not handle ends in {@link #fail}. Node-wide work that runs on
 * another thread (fork selection and the sink apply on a peer thread) catches the {@link Error}
 * itself, calls {@link #fail}, and rethrows.
 *
 * <p><b>Armed only by the node.</b> The halt is a process-wide action, so the halter is
 * process-wide state, set once by {@code FullNodeMain.main}. Unarmed (a test JVM, a tool, a
 * boot-harness test that drives {@code FullNodeMain.run}), {@link #fail} logs the FATAL line and
 * returns, and the thread dies as it did before WS78; a test JVM can never be halted by accident. A
 * test arms a recording halter with {@link #arm} and restores the previous one.
 *
 * <p><b>Placement.</b> This is the lowest module that every thread-owning module can see, except
 * {@code storage}, a dependency-free leaf (ADR-0006). {@code storage} takes the handler as a plain
 * {@link Thread.UncaughtExceptionHandler}.
 */
public final class NodeFatal {

  private static final System.Logger LOG = System.getLogger(NodeFatal.class.getName());

  /**
   * The exit status of a halt: {@code EX_SOFTWARE} ("internal software error", {@code
   * <sysexits.h>}). It is distinct from {@code 1}, which the JVM returns when {@code main} throws
   * (for example at boot), and from the {@code 2}/{@code 3} of the command-line tools.
   */
  public static final int EXIT_CODE = 70;

  /** Ends the process. Production: {@code Runtime.getRuntime()::halt}. */
  @FunctionalInterface
  public interface Halter {
    void halt(int status);
  }

  /** {@code null} until {@code FullNodeMain.main} arms it: unarmed, {@link #fail} only logs. */
  private static volatile Halter halter;

  /**
   * The failure {@link #fail} last reported. Node-wide work that catches an {@link Error}, reports
   * it and rethrows (fork selection inside the {@code chain-select} thread) would otherwise reach
   * {@link #HANDLER} with the same throwable and report it twice.
   */
  private static volatile Throwable lastReported;

  /** The uncaught-exception handler of every node-wide thread. */
  public static final Thread.UncaughtExceptionHandler HANDLER = (t, e) -> fail(t.getName(), e);

  /** Classifies nothing as node-wide: the default until {@code FullNodeMain.main} registers. */
  private static final java.util.function.Predicate<Throwable> NONE = failure -> false;

  /**
   * WS81 item 3: the failures that are node-wide WHEREVER they occur — on a per-connection thread
   * too. {@code FullNodeMain.main} registers the storage classifier ({@code
   * StorageFailures::isStorageFailure}); this module cannot see the storage module, so it holds
   * only the predicate. Unregistered (a test JVM, a tool) nothing is classified.
   */
  private static volatile java.util.function.Predicate<Throwable> nodeWide = NONE;

  private NodeFatal() {}

  /**
   * Arm the process halt. {@code FullNodeMain.main} passes {@code Runtime.getRuntime()::halt}; a
   * test passes a recording halter and restores the returned previous one in a {@code finally}.
   *
   * @param next the halter to use, or {@code null} to disarm
   * @return the previous halter ({@code null} when unarmed)
   */
  public static synchronized Halter arm(Halter next) {
    Halter previous = halter;
    halter = next;
    return previous;
  }

  /**
   * Register what is node-wide wherever it occurs (WS81 item 3). {@code FullNodeMain.main} passes
   * the storage classifier; a test passes one and restores the returned previous one.
   *
   * @param next the classifier, or {@code null} to classify nothing
   * @return the previous classifier
   */
  public static synchronized java.util.function.Predicate<Throwable> classifyNodeWide(
      java.util.function.Predicate<Throwable> next) {
    java.util.function.Predicate<Throwable> previous = nodeWide;
    nodeWide = next == null ? NONE : next;
    return previous;
  }

  /** Whether {@code failure} is node-wide wherever it occurs (the registered classifier). */
  public static boolean isNodeWide(Throwable failure) {
    if (failure == null) {
      return false;
    }
    try {
      return nodeWide.test(failure);
    } catch (Throwable classifierFailed) {
      return false; // a classifier that fails classifies nothing; the caller's handling stands
    }
  }

  /**
   * WS81 item 3: a failure caught where it would otherwise end only a peer's connection (or be
   * logged and swallowed) goes to {@link #fail} when it is node-wide wherever it occurs — a storage
   * failure, as upstream's {@code consensusRethrowPolicy} shuts the node down for one even on a
   * peer's thread. Returns whether it was; the caller then goes on with its own handling, which is
   * reached only when unarmed, during JVM shutdown, or when a test halter returns.
   *
   * @param where the thread or work, for the FATAL line
   */
  public static boolean failIfNodeWide(String where, Throwable failure) {
    if (!isNodeWide(failure)) {
      return false;
    }
    fail(where, failure);
    return true;
  }

  /**
   * A node-wide thread died, or node-wide work failed in a way its contract does not handle. Log
   * one FATAL line (thread, cause, remedy) with the stack trace, then halt with {@link #EXIT_CODE}.
   * Returns only when unarmed, during JVM shutdown, or when a test halter returns; the caller then
   * lets the failure propagate as before.
   *
   * <p>During JVM shutdown a dying thread is expected (its resources are being closed), so it is
   * logged at WARNING and the shutdown hooks finish; a halt would skip them.
   */
  public static void fail(String thread, Throwable cause) {
    if (cause != null && cause == lastReported) {
      return; // already reported (and, when armed, the halt already ran) on its way out
    }
    lastReported = cause;
    Halter h = halter;
    boolean shuttingDown = jvmShuttingDown();
    try {
      if (shuttingDown) {
        LOG.log(
            System.Logger.Level.WARNING,
            "[node-fatal] thread "
                + thread
                + " died during JVM shutdown: "
                + describe(cause)
                + " (no halt: the shutdown hooks are running)");
      } else {
        LOG.log(System.Logger.Level.ERROR, fatalLine(thread, cause, h != null), cause);
      }
    } catch (Throwable logFailed) {
      // Logging can fail (an OutOfMemoryError while formatting): the halt below still runs.
    }
    if (h != null && !shuttingDown) {
      // The FATAL line is already out: the node's console logger writes each line with println on
      // an autoflush stream (StdioTimestamps), and a halt runs no shutdown hook.
      h.halt(EXIT_CODE);
    }
  }

  /** The FATAL line: thread, cause, remedy, and what happens next. Package-visible for its test. */
  static String fatalLine(String thread, Throwable cause, boolean armed) {
    return "FATAL [node-wide] thread "
        + thread
        + " died: "
        + describe(cause)
        + ". Remedy: "
        + remedy(cause)
        + (armed
            ? ". Halting the JVM with exit code "
                + EXIT_CODE
                + " so the supervisor restarts the node from its on-disk state."
            : ". NOT halting: the process halt is not armed (a test or a tool, not FullNodeMain).");
  }

  /**
   * The remedy, by the class of the cause — as upstream classifies a shutdown by the exception
   * ({@code Ouroboros.Consensus.Node.Exit.toExitReason}, {@code
   * release-ouroboros-consensus-4.2.0.0} {@code Node/Exit.hs:96-129}).
   */
  static String remedy(Throwable cause) {
    if (cause instanceof OutOfMemoryError) {
      return "the JVM ran out of memory; raise -Xmx (BEAN_JAVA_OPTS) or lower the load and"
          + " restart (the restart recovers from disk)";
    }
    if (cause instanceof StackOverflowError) {
      return "a bug: work nested deeper than this thread's stack; report this line with the node"
          + " log (the restart recovers from disk)";
    }
    if (cause instanceof LinkageError) {
      return "the installed jars are inconsistent (a class failed to load or link); reinstall the"
          + " build, then restart";
    }
    if (cause instanceof VirtualMachineError) {
      return "the JVM is in an undefined state; restart (the restart recovers from disk) and report"
          + " this line if it recurs";
    }
    if (isNodeWide(cause)) {
      return "a storage failure (disk I/O, corruption, or a closed store): check the disk (space,"
          + " I/O errors in the kernel log) and the database directory, then restart; the restart"
          + " runs the store's recovery";
    }
    return "a bug: this thread does not handle this failure; report this line with the node log"
        + " (the restart recovers from disk)";
  }

  /** {@code Type: message <- Type: message …}, the whole cause chain on one line. */
  static String describe(Throwable cause) {
    StringBuilder b = new StringBuilder();
    int depth = 0;
    for (Throwable t = cause; t != null && depth < 8; t = t.getCause(), depth++) {
      if (depth > 0) {
        b.append(" <- ");
      }
      b.append(t.getClass().getName());
      if (t.getMessage() != null) {
        b.append(": ").append(t.getMessage());
      }
      if (t.getCause() == t) {
        break;
      }
    }
    return b.toString();
  }

  /**
   * Whether the JVM shutdown sequence has started. {@link Runtime#addShutdownHook} refuses a hook
   * with {@link IllegalStateException} once it has (JDK 25 {@code ApplicationShutdownHooks.add},
   * {@code ApplicationShutdownHooks.java:65-67}), so this is exact, not a flag that a hook may set
   * too late.
   */
  static boolean jvmShuttingDown() {
    try {
      Thread probe = new Thread(() -> {});
      Runtime.getRuntime().addShutdownHook(probe);
      Runtime.getRuntime().removeShutdownHook(probe);
      return false;
    } catch (IllegalStateException inProgress) {
      return true;
    } catch (Throwable unknown) {
      return false; // cannot tell (for example an OutOfMemoryError): treat as running
    }
  }
}
