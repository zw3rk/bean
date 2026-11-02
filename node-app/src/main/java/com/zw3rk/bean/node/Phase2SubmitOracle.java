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
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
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
 */
final class Phase2SubmitOracle implements AutoCloseable {

  private static final System.Logger LOG = System.getLogger(Phase2SubmitOracle.class.getName());

  static final String SOCKET_PROPERTY = "cardano.bean.phase2.oracle.socket";
  static final String MAGIC_PROPERTY = "cardano.bean.phase2.oracle.magic";
  static final int QUEUE_CAP = 1_024;
  static final int EXAMPLES = 20;
  private static final HexFormat HEX = HexFormat.of();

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
    BEAN_REFUSES_NODE_ADMITS("bean_refuses_node_admits");

    final String label;

    Cross(String label) {
      this.label = label;
    }
  }

  record Job(byte[] txId, Phase2InclusionDifferential.Verdict verdict, byte[] standalone) {}

  private final Submitter submitter;
  private final BlockingQueue<Job> queue = new ArrayBlockingQueue<>(QUEUE_CAP);
  private final long[] cross = new long[Cross.values().length];
  private long dropped;
  private long failures;
  private int examples;
  private volatile boolean running = true;
  private final Thread worker;

  Phase2SubmitOracle(Submitter submitter) {
    this.submitter = submitter;
    this.worker = new Thread(this::run, "phase2-submit-oracle");
    this.worker.setUncaughtExceptionHandler(NodeFatal.HANDLER); // WS78: node-wide
    this.worker.setDaemon(true);
    this.worker.start();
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
    LOG.log(
        System.Logger.Level.INFO,
        "PHASE2-ORACLE armed: every script-bearing tx the mempool judges is ALSO SUBMITTED to the"
            + " node at "
            + socket
            + " (magic "
            + networkMagic
            + ") over LocalTxSubmission; its verdict is counted, nothing reads it");
    return new Phase2SubmitOracle(new SocketSubmitter(Path.of(socket), networkMagic));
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
    }
  }

  /** One submission (the worker; tests call it directly). */
  void handle(Job job) {
    Result r;
    try {
      r = submitter.submit(GenTx.wrapInCbor(GenTx.eraIndexOf(job.standalone()), job.standalone()));
    } catch (Exception e) {
      synchronized (this) {
        failures++;
      }
      return;
    }
    boolean beanValid = job.verdict() == Phase2InclusionDifferential.Verdict.VALID;
    Cross c =
        r.accepted()
            ? (beanValid ? Cross.AGREE_VALID : Cross.BEAN_REFUSES_NODE_ADMITS)
            : (beanValid ? Cross.BEAN_ADMITS_NODE_REFUSES : Cross.AGREE_INVALID);
    boolean log;
    synchronized (this) {
      cross[c.ordinal()]++;
      log =
          (c == Cross.BEAN_ADMITS_NODE_REFUSES || c == Cross.BEAN_REFUSES_NODE_ADMITS)
              && examples++ < EXAMPLES;
    }
    if (log) {
      String reason = r.reasonCbor() == null ? "" : HEX.formatHex(r.reasonCbor());
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              Locale.ROOT,
              "[phase2-oracle] %s tx=%s bean=%s node_reason=%s",
              c.label.toUpperCase(Locale.ROOT),
              HEX.formatHex(job.txId()),
              job.verdict(),
              reason.length() > 512 ? reason.substring(0, 512) + "..." : reason));
    }
  }

  /** Test seam: the job the worker would take for these arguments. */
  static Job jobForTesting(
      byte[] txId, Phase2InclusionDifferential.Verdict verdict, byte[] standalone) {
    return new Job(txId, verdict, standalone);
  }

  synchronized long cross(Cross c) {
    return cross[c.ordinal()];
  }

  synchronized long failures() {
    return failures;
  }

  synchronized void prometheus(StringBuilder out) {
    out.append("# HELP bean_phase2_oracle_total Script-bearing txs submitted to the configured")
        .append(" Haskell node, by bean's verdict crossed with the node's. A node refusal is")
        .append(
            " triaged from the logged reason (an already-held or spent-input tx is refused too).")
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
  }

  @Override
  public void close() {
    running = false;
    worker.interrupt();
    if (submitter instanceof AutoCloseable c) {
      try {
        c.close();
      } catch (Exception ignored) {
        // closing a local socket
      }
    }
  }

  /** LocalTxSubmission over one unix socket, (re)connected on demand. */
  static final class SocketSubmitter implements Submitter, AutoCloseable {
    private final Path socket;
    private final long magic;
    private NodeToClientSession session;

    SocketSubmitter(Path socket, long magic) {
      this.socket = socket;
      this.magic = magic;
    }

    @Override
    public synchronized Result submit(byte[] genTx) throws Exception {
      if (session == null || session.isClosed()) {
        session = NodeToClientSession.connect(socket, magic);
      }
      try {
        return switch (session.submit(genTx)) {
          case NodeToClientSession.SubmissionResult.Accepted a -> new Result(true, null);
          case NodeToClientSession.SubmissionResult.Rejected j -> new Result(false, j.reasonCbor());
        };
      } catch (RuntimeException e) {
        close();
        throw e;
      }
    }

    @Override
    public synchronized void close() {
      if (session != null) {
        session.close();
        session = null;
      }
    }
  }
}
