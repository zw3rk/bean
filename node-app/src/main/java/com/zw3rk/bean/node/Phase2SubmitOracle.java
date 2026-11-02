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

import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.protocols.n2c.NodeToClientSession;
import com.zw3rk.bean.node.localclient.GenTx;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.function.LongSupplier;
import java.util.concurrent.TimeUnit;

/**
 * H1 (count only, OFF by default): a direct Haskell verdict for every script-bearing transaction
 * bean's from-genesis mempool judged. Each one is submitted over LocalTxSubmission to a Haskell
 * node of the same network (for magic 164 the darwin-5 reference node; reach its socket by an
 * operator tunnel, never by anything this class wires) and the node's accept/reject is crossed with
 * bean's verdict.
 *
 * <p>Configured only by {@code -Dcardano.bean.phase2.oracle.socket=<unix socket>} together with
 * {@code -Dcardano.bean.phase2.oracle.magic=<network magic>}; either missing leaves it off.
 *
 * <p>What a verdict means. A submission is a real submission: an accepted tx enters that node's
 * mempool and diffuses, as it would from bean's own diffusion. A rejection is the Haskell mempool's
 * phase-1 + phase-2 verdict at its tip, but it is also what a tx the node already holds gets (its
 * inputs are spent in its own mempool state) and what a tx whose inputs are gone gets, so a
 * disagreement is triaged from the logged reason (hex CBOR), not counted as a script mismatch by
 * itself. Submissions run on one daemon thread off a bounded queue; a full queue drops (counted).
 *
 * <p>Failure handling. Each submission has a reply deadline ({@code
 * -Dcardano.bean.phase2.oracle.timeoutMs}, default 10000): a node (or tunnel) that accepts the
 * connection and never answers is counted ({@code timeouts}), its connection closed, and the next
 * submission opens a new one. A missing socket is counted ({@code connect_failures}). After either,
 * the worker backs off (1 s doubling to 60 s, reset by the next success); jobs taken during the
 * backoff are discarded and counted ({@code backoff_skipped}), so a dead tunnel is never hammered.
 * Failure logs are rate limited (one line per 60 s, with the running counts). None of this is on
 * the admission path: {@link #offer} is a non-blocking queue offer.
 */
final class Phase2SubmitOracle implements AutoCloseable {

  private static final System.Logger LOG = System.getLogger(Phase2SubmitOracle.class.getName());

  static final String SOCKET_PROPERTY = "cardano.bean.phase2.oracle.socket";
  static final String MAGIC_PROPERTY = "cardano.bean.phase2.oracle.magic";
  static final String TIMEOUT_PROPERTY = "cardano.bean.phase2.oracle.timeoutMs";
  static final long DEFAULT_TIMEOUT_MS = 10_000;
  static final long BACKOFF_MIN_NANOS = TimeUnit.SECONDS.toNanos(1);
  static final long BACKOFF_MAX_NANOS = TimeUnit.SECONDS.toNanos(60);
  static final long LOG_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(60);
  static final int QUEUE_CAP = 1_024;
  static final int EXAMPLES = 20;
  static final String RETRY_PROPERTY = "cardano.bean.phase2.oracle.retryDelayMs";
  static final long DEFAULT_RETRY_MS = TimeUnit.MINUTES.toMillis(20);
  static final int RETRY_CAP = 256;
  private static final HexFormat HEX = HexFormat.of();

  /** The node did not reply within the per-submission deadline. */
  static final class SubmitTimeoutException extends IOException {
    private static final long serialVersionUID = 1L;

    SubmitTimeoutException(long timeoutMs) {
      super("no LocalTxSubmission reply within " + timeoutMs + " ms");
    }
  }

  /** The node's socket could not be connected (the tunnel is down, the path is gone). */
  static final class ConnectFailedException extends IOException {
    private static final long serialVersionUID = 1L;

    ConnectFailedException(Throwable cause) {
      super("connect failed: " + cause, cause);
    }
  }

  /** One LocalTxSubmission round trip. */
  @FunctionalInterface
  interface Submitter {
    /** Submit one era-wrapped GenTx; throws on a transport failure. */
    Result submit(byte[] genTx) throws Exception;
  }

  /** The node's verdict: accepted, or rejected with its raw era-specific reason. */
  record Result(boolean accepted, byte[] reasonCbor) {}

  /** bean's verdict crossed with the node's. */
  enum Cross {
    AGREE_VALID("agree_valid"),
    AGREE_INVALID("agree_invalid"),
    BEAN_ADMITS_NODE_REFUSES("bean_admits_node_refuses"),
    BEAN_REFUSES_NODE_ADMITS("bean_refuses_node_admits"),
    /**
     * The node refused only because it lacks the tx's inputs (its parent was not carried there
     * yet): no verdict, see {@link NodeRefusalClassifier}.
     */
    NODE_LACKS_INPUTS("node_lacks_inputs");

    final String label;

    Cross(String label) {
      this.label = label;
    }
  }

  record Job(
      byte[] txId,
      Phase2InclusionDifferential.Verdict verdict,
      byte[] standalone,
      boolean retry) {
    Job(byte[] txId, Phase2InclusionDifferential.Verdict verdict, byte[] standalone) {
      this(txId, verdict, standalone, false);
    }
  }

  /** A retry waiting for its due time (monotonic nanos). */
  private record Delayed(long dueNanos, Job job) {}

  private final Submitter submitter;
  private final BlockingQueue<Job> queue = new ArrayBlockingQueue<>(QUEUE_CAP);
  private final long[] cross = new long[Cross.values().length];
  private long dropped;
  private long failures;
  private long timeouts;
  private long connectFailures;
  private long backoffSkipped;
  private final int[] examples = new int[Cross.values().length];
  private final LongSupplier nanoClock;
  // node_lacks_inputs txs get one re-submission after retryDelayNanos (<= 0: no retries).
  private final long retryDelayNanos;
  private final java.util.ArrayDeque<Delayed> retries = new java.util.ArrayDeque<>();
  private long retriesScheduled;
  private long retriesDropped;
  private long retriesStillLacking;
  // Worker-thread state (handle is only called by the worker, or by a single test thread).
  private long backoffNanos;
  private long notBeforeNanos;
  private boolean backingOff;
  private long lastLogNanos;
  private boolean logged;
  private volatile boolean running = true;
  private final Thread worker;

  Phase2SubmitOracle(Submitter submitter) {
    this(submitter, System::nanoTime);
  }

  Phase2SubmitOracle(Submitter submitter, LongSupplier nanoClock) {
    this(submitter, nanoClock, retryDelayFromProperty());
  }

  Phase2SubmitOracle(Submitter submitter, LongSupplier nanoClock, long retryDelayMs) {
    this.submitter = submitter;
    this.nanoClock = nanoClock;
    this.retryDelayNanos = TimeUnit.MILLISECONDS.toNanos(retryDelayMs);
    this.worker = new Thread(this::run, "phase2-submit-oracle");
    this.worker.setUncaughtExceptionHandler(NodeFatal.HANDLER); // WS78: node-wide
    this.worker.setDaemon(true);
    this.worker.start();
  }

  private static long retryDelayFromProperty() {
    String v = System.getProperty(RETRY_PROPERTY, "").trim();
    if (v.isEmpty()) {
      return DEFAULT_RETRY_MS;
    }
    try {
      return Long.parseLong(v);
    } catch (NumberFormatException bad) {
      LOG.log(
          System.Logger.Level.WARNING,
          "PHASE2-ORACLE bad -D" + RETRY_PROPERTY + "=" + v + "; using " + DEFAULT_RETRY_MS);
      return DEFAULT_RETRY_MS;
    }
  }

  /** The oracle the properties configure, or {@code null} (off, the default). Logs either way. */
  static Phase2SubmitOracle fromProperties() {
    String socket = System.getProperty(SOCKET_PROPERTY, "").trim();
    String magic = System.getProperty(MAGIC_PROPERTY, "").trim();
    if (socket.isEmpty() || magic.isEmpty()) {
      LOG.log(
          System.Logger.Level.INFO,
          "PHASE2-ORACLE off (-D" + SOCKET_PROPERTY + " and -D" + MAGIC_PROPERTY + " unset)");
      return null;
    }
    long networkMagic;
    try {
      networkMagic = Long.parseLong(magic);
    } catch (NumberFormatException bad) {
      LOG.log(System.Logger.Level.WARNING, "PHASE2-ORACLE off: bad magic " + magic);
      return null;
    }
    long timeoutMs = DEFAULT_TIMEOUT_MS;
    String t = System.getProperty(TIMEOUT_PROPERTY, "").trim();
    if (!t.isEmpty()) {
      try {
        timeoutMs = Long.parseLong(t);
        if (timeoutMs <= 0) {
          throw new NumberFormatException("non-positive");
        }
      } catch (NumberFormatException bad) {
        LOG.log(
            System.Logger.Level.WARNING,
            "PHASE2-ORACLE bad -D" + TIMEOUT_PROPERTY + "=" + t + "; using " + DEFAULT_TIMEOUT_MS);
        timeoutMs = DEFAULT_TIMEOUT_MS;
      }
    }
    LOG.log(
        System.Logger.Level.INFO,
        "PHASE2-ORACLE armed: socket="
            + socket
            + " magic="
            + networkMagic
            + " timeoutMs="
            + timeoutMs
            + "; every script-bearing tx the mempool judges is ALSO SUBMITTED to the"
            + " node at "
            + socket
            + " (magic "
            + networkMagic
            + ") over LocalTxSubmission; its verdict is counted, nothing reads it");
    return new Phase2SubmitOracle(new SocketSubmitter(Path.of(socket), networkMagic, timeoutMs));
  }

  /** Enqueue; never blocks (called under the mempool monitor). */
  void offer(byte[] txId, Phase2InclusionDifferential.Verdict verdict, byte[] standalone) {
    if (!queue.offer(new Job(txId.clone(), verdict, standalone))) {
      synchronized (this) {
        dropped++;
      }
    }
  }

  private void run() {
    while (running) {
      Job job;
      try {
        job = queue.poll(200, TimeUnit.MILLISECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
      if (job != null) {
        handle(job);
      }
      runDueRetry();
    }
  }

  /** Submit the oldest retry once it is due (worker; tests call it directly). */
  void runDueRetry() {
    Job due = null;
    synchronized (this) {
      Delayed head = retries.peekFirst();
      if (head != null && nanoClock.getAsLong() - head.dueNanos() >= 0) {
        due = retries.pollFirst().job();
      }
    }
    if (due != null) {
      handle(due);
    }
  }

  /** Queue one re-submission of a tx the node could not judge yet; bounded, counted. */
  private synchronized void scheduleRetry(Job job) {
    if (retryDelayNanos <= 0 || job.retry()) {
      return;
    }
    if (retries.size() >= RETRY_CAP) {
      retriesDropped++;
      return;
    }
    retries.addLast(
        new Delayed(
            nanoClock.getAsLong() + retryDelayNanos,
            new Job(job.txId(), job.verdict(), job.standalone(), true)));
    retriesScheduled++;
  }

  /** One submission (the worker; tests call it directly). */
  void handle(Job job) {
    long now = nanoClock.getAsLong();
    if (backingOff && now - notBeforeNanos < 0) {
      synchronized (this) {
        backoffSkipped++;
      }
      return;
    }
    Result r;
    try {
      r = submitter.submit(GenTx.wrapInCbor(GenTx.eraIndexOf(job.standalone()), job.standalone()));
      backingOff = false;
      backoffNanos = 0;
    } catch (Exception e) {
      synchronized (this) {
        if (e instanceof SubmitTimeoutException) {
          timeouts++;
        } else if (e instanceof ConnectFailedException) {
          connectFailures++;
        } else {
          failures++;
        }
      }
      if (e instanceof SubmitTimeoutException || e instanceof ConnectFailedException) {
        backoffNanos =
            backoffNanos == 0 ? BACKOFF_MIN_NANOS : Math.min(BACKOFF_MAX_NANOS, backoffNanos * 2);
        notBeforeNanos = nanoClock.getAsLong() + backoffNanos;
        backingOff = true;
      }
      logFailure(e);
      return;
    }
    boolean beanValid = job.verdict() == Phase2InclusionDifferential.Verdict.VALID;
    boolean lacks = !r.accepted() && NodeRefusalClassifier.nodeLacksInputs(r.reasonCbor());
    if (lacks && job.retry()) {
      synchronized (this) {
        retriesStillLacking++; // the parent still has not arrived: no second count
      }
      return;
    }
    Cross c =
        lacks
            ? Cross.NODE_LACKS_INPUTS
            : r.accepted()
                ? (beanValid ? Cross.AGREE_VALID : Cross.BEAN_REFUSES_NODE_ADMITS)
                : (beanValid ? Cross.BEAN_ADMITS_NODE_REFUSES : Cross.AGREE_INVALID);
    boolean log;
    synchronized (this) {
      cross[c.ordinal()]++;
      log =
          (c == Cross.BEAN_ADMITS_NODE_REFUSES
                  || c == Cross.BEAN_REFUSES_NODE_ADMITS
                  || c == Cross.NODE_LACKS_INPUTS)
              && examples[c.ordinal()]++ < EXAMPLES;
    }
    if (lacks) {
      scheduleRetry(job);
    }
    if (log) {
      String reason = r.reasonCbor() == null ? "" : HEX.formatHex(r.reasonCbor());
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              Locale.ROOT,
              "[phase2-oracle] %s tx=%s bean=%s retry=%s node_reason=%s",
              c.label.toUpperCase(Locale.ROOT),
              HEX.formatHex(job.txId()),
              job.verdict(),
              job.retry(),
              reason.length() > 512 ? reason.substring(0, 512) + "..." : reason));
    }
  }

  /** One line per {@link #LOG_INTERVAL_NANOS} at most, with the running counts. */
  private void logFailure(Exception e) {
    long now = nanoClock.getAsLong();
    if (logged && now - lastLogNanos < LOG_INTERVAL_NANOS) {
      return;
    }
    logged = true;
    lastLogNanos = now;
    long t;
    long c;
    long f;
    long s;
    synchronized (this) {
      t = timeouts;
      c = connectFailures;
      f = failures;
      s = backoffSkipped;
    }
    LOG.log(
        System.Logger.Level.WARNING,
        String.format(
            Locale.ROOT,
            "[phase2-oracle] submission failed (%s); backoff %d ms; totals timeouts=%d"
                + " connect_failures=%d failures=%d backoff_skipped=%d (log rate limited)",
            e,
            TimeUnit.NANOSECONDS.toMillis(backoffNanos),
            t,
            c,
            f,
            s));
  }

  /** Test seam: the job the worker would take for these arguments. */
  static Job jobForTesting(
      byte[] txId, Phase2InclusionDifferential.Verdict verdict, byte[] standalone) {
    return new Job(txId, verdict, standalone);
  }

  synchronized long cross(Cross c) {
    return cross[c.ordinal()];
  }

  synchronized long retriesScheduled() {
    return retriesScheduled;
  }

  synchronized long retriesDropped() {
    return retriesDropped;
  }

  synchronized long retriesStillLacking() {
    return retriesStillLacking;
  }

  synchronized long failures() {
    return failures;
  }

  synchronized long timeouts() {
    return timeouts;
  }

  synchronized long connectFailures() {
    return connectFailures;
  }

  synchronized long backoffSkipped() {
    return backoffSkipped;
  }

  synchronized void prometheus(StringBuilder out) {
    out.append("# HELP bean_phase2_oracle_total Script-bearing txs submitted to the configured")
        .append(" Haskell node, by bean's verdict crossed with the node's. A node refusal is")
        .append(
            " triaged from the logged reason; node_lacks_inputs is a refusal for missing inputs only.")
        .append("\n# TYPE bean_phase2_oracle_total counter\n");
    for (Cross c : Cross.values()) {
      out.append("bean_phase2_oracle_total{cross=\"")
          .append(c.label)
          .append("\"} ")
          .append(cross[c.ordinal()])
          .append('\n');
    }
    out.append("# HELP bean_phase2_oracle_dropped_total Submissions dropped: the queue was full.\n")
        .append("# TYPE bean_phase2_oracle_dropped_total counter\n")
        .append("bean_phase2_oracle_dropped_total ")
        .append(dropped)
        .append('\n');
    out.append("# HELP bean_phase2_oracle_failures_total Submissions that failed in transport.\n")
        .append("# TYPE bean_phase2_oracle_failures_total counter\n")
        .append("bean_phase2_oracle_failures_total ")
        .append(failures)
        .append('\n');
    counter(
        out,
        "retries_scheduled",
        "node_lacks_inputs txs queued for one re-submission.",
        retriesScheduled);
    counter(
        out,
        "retries_dropped",
        "node_lacks_inputs txs not queued for retry: the retry queue was full.",
        retriesDropped);
    counter(
        out,
        "retries_still_lacking",
        "Retried txs the node still lacked the inputs for (not counted again).",
        retriesStillLacking);
    counter(out, "timeouts", "Submissions with no reply within the deadline.", timeouts);
    counter(
        out,
        "connect_failures",
        "Connection attempts to the node's socket that failed.",
        connectFailures);
    counter(
        out,
        "backoff_skipped",
        "Jobs discarded while backing off after a timeout or connect failure.",
        backoffSkipped);
  }

  private static void counter(StringBuilder out, String name, String help, long v) {
    out.append("# HELP bean_phase2_oracle_")
        .append(name)
        .append("_total ")
        .append(help)
        .append("\n# TYPE bean_phase2_oracle_")
        .append(name)
        .append("_total counter\nbean_phase2_oracle_")
        .append(name)
        .append("_total ")
        .append(v)
        .append('\n');
  }

  @Override
  public void close() {
    running = false;
    worker.interrupt();
    if (submitter instanceof AutoCloseable c) {
      try {
        if (submitter instanceof SocketSubmitter ss) {
          ss.shutdown();
        } else {
          c.close();
        }
      } catch (Exception ignored) {
        // closing a local socket
      }
    }
  }

  /** The slice of a session the submitter needs (a seam for tests). */
  interface Conn extends AutoCloseable {
    /** Blocks until the verdict; throws if the connection is closed meanwhile. */
    Result submit(byte[] genTx) throws Exception;

    boolean isClosed();

    @Override
    void close();
  }

  /** Opens a connection to the node. */
  @FunctionalInterface
  interface Connector {
    Conn connect() throws IOException;
  }

  /**
   * LocalTxSubmission over one unix socket, (re)connected on demand, each submission bounded by a
   * reply deadline: a watchdog closes the connection at the deadline, which unblocks the pending
   * round trip, and the call throws {@link SubmitTimeoutException}.
   */
  static final class SocketSubmitter implements Submitter, AutoCloseable {
    private final Connector connector;
    private final long timeoutMs;
    private final ScheduledExecutorService watchdog =
        Executors.newSingleThreadScheduledExecutor(
            r -> {
              Thread t = new Thread(r, "phase2-oracle-deadline");
              t.setUncaughtExceptionHandler(NodeFatal.HANDLER); // WS78: node-wide, as the worker
              t.setDaemon(true);
              return t;
            });
    private Conn session;

    SocketSubmitter(Path socket, long magic, long timeoutMs) {
      this(() -> realConn(socket, magic), timeoutMs);
    }

    SocketSubmitter(Connector connector, long timeoutMs) {
      this.connector = connector;
      this.timeoutMs = timeoutMs;
    }

    private static Conn realConn(Path socket, long magic) throws IOException {
      NodeToClientSession s = NodeToClientSession.connect(socket, magic);
      return new Conn() {
        @Override
        public Result submit(byte[] genTx) {
          return switch (s.submit(genTx)) {
            case NodeToClientSession.SubmissionResult.Accepted a -> new Result(true, null);
            case NodeToClientSession.SubmissionResult.Rejected j ->
                new Result(false, j.reasonCbor());
          };
        }

        @Override
        public boolean isClosed() {
          return s.isClosed();
        }

        @Override
        public void close() {
          s.close();
        }
      };
    }

    @Override
    public synchronized Result submit(byte[] genTx) throws Exception {
      if (session == null || session.isClosed()) {
        session = null;
        try {
          session = connector.connect();
        } catch (IOException | RuntimeException e) {
          throw new ConnectFailedException(e);
        }
      }
      Conn mine = session;
      boolean[] expired = {false};
      ScheduledFuture<?> deadline =
          watchdog.schedule(
              () -> {
                synchronized (expired) {
                  expired[0] = true;
                }
                mine.close();
              },
              timeoutMs,
              TimeUnit.MILLISECONDS);
      try {
        return mine.submit(genTx);
      } catch (Exception e) {
        close();
        synchronized (expired) {
          if (expired[0]) {
            throw new SubmitTimeoutException(timeoutMs);
          }
        }
        throw e;
      } finally {
        deadline.cancel(false);
      }
    }

    @Override
    public synchronized void close() {
      if (session != null) {
        session.close();
        session = null;
      }
    }

    /** Stop the watchdog thread (oracle shutdown). */
    void shutdown() {
      close();
      watchdog.shutdownNow();
    }
  }
}
