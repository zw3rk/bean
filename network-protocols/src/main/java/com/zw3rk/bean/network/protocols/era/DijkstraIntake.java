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
package com.zw3rk.bean.network.protocols.era;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.function.Supplier;

/**
 * Dijkstra intake admission, at the sites where Dijkstra data enters a node: a peer's header and
 * block, a peer's transaction, a client's submission and state query, and a stored chain at open.
 *
 * <p><b>cardano-node 12.0.0 released PV12/Dijkstra</b> ({@code #6822}: protocol version 12 is
 * advertised whether or not {@code ExperimentalHardForksEnabled} is set). Bean therefore admits
 * Dijkstra data in every process, flag or none, and {@link #admit}/{@link #admitStoredTip} no
 * longer refuse anything: the ceiling is {@code Era.highestForgeableProtocolMajor()} == 12
 * unconditionally, so a flagless node follows the hard fork instead of halting {@code
 * ObsoleteNode} at PV11. An item of an era the <em>ledger</em> is not in is still refused where
 * upstream refuses it — by the era-envelope checks ({@code HardForkEnvelopeErrWrongEra} and
 * kin) and, for queries, the in-band mismatch reply — never by a capability flag here.
 *
 * <p><b>History.</b> Under the retired LF2 gate a process without {@code --leios} refused every
 * Dijkstra item by name here, counted it ({@link #refused}) and logged one line per block hash.
 * The counters, the {@link Refused} type and the Prometheus series are kept (they now stay at
 * zero) so dashboards and call sites that catch the type keep working unchanged; the refusal
 * path itself is gone. {@code --leios} still gates arming a Leios <em>generation</em> and Leios
 * production/mini-protocols — not era admission.
 */
public final class DijkstraIntake {

  private static final System.Logger LOG = System.getLogger(DijkstraIntake.class.getName());

  private DijkstraIntake() {}

  /** Where a Dijkstra item entered. The metric label is {@link #label()}. */
  public enum Intake {
    /** A ChainSync header from a peer (the era-tagged {@code ns8} header). */
    HEADER("header"),
    /** A fetched block (the {@code cardanoBlock} arm 8). */
    BLOCK("block"),
    /** A TxSubmission2 transaction or transaction id from a peer. */
    PEER_TX("peer_tx"),
    /** A LocalTxSubmission {@code GenTx} from a client. */
    CLIENT_TX("client_tx"),
    /** A LocalStateQuery {@code QueryIfCurrent} in the Dijkstra era. */
    LOCAL_STATE_QUERY("local_state_query"),
    /** The tip of the chain store when the node opens it. */
    STORED_BLOCK("stored_block");

    private final String label;

    Intake(String label) {
      this.label = label;
    }

    /** The metric label and the word in the log line. */
    public String label() {
      return label;
    }
  }

  /**
   * The refusal. A {@link ProtocolException}: the peer or client sent data of an era this node does
   * not run, so the connection's handling ends that exchange (the follower reconnects, the
   * TxSubmission2 responder ends, the client's submission is rejected, the query connection
   * closes). It is not a malformed-data verdict and is never caught as one.
   */
  public static final class Refused extends ProtocolException {
    private final Intake intake;

    Refused(Intake intake, String what) {
      super(
          "Dijkstra "
              + intake.label()
              + " refused ("
              + what
              + "): this node does not run the Dijkstra era; start it with --leios to follow a"
              + " Dijkstra chain");
      this.intake = intake;
    }

    /** Where the item entered. */
    public Intake intake() {
      return intake;
    }
  }

  private static final AtomicLongArray REFUSED = new AtomicLongArray(Intake.values().length);
  private static final AtomicLong LOG_LINES = new AtomicLong();

  /** Items already logged, bounded: one line per block hash (or item) while it is remembered. */
  private static final int LOGGED_ITEMS = 4096;

  private static final Map<String, Boolean> LOGGED =
      new LinkedHashMap<>(256, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
          return size() > LOGGED_ITEMS;
        }
      };

  /**
   * Admit {@code era} at {@code intake}. Since cardano-node 12.0.0 (#6822) released
   * PV12/Dijkstra this never refuses; {@code what} is retained for call-site compatibility and
   * is not evaluated.
   *
   * @throws Refused when the item is refused
   */
  public static void admit(Intake intake, Era era, Supplier<String> what) {
    // cardano-node 12.0.0 (#6822): PV12/Dijkstra is released — admitted in every process. The
    // retired LF2 gate threw refuse(intake, what) here under a flagless boot.
  }

  /**
   * At open: admit a chain store whatever its tip era. {@code hash} is retained for call-site
   * compatibility.
   *
   * @throws Refused when the stored tip is a Dijkstra block and this process does not run it
   */
  public static void admitStoredTip(byte[] ns8Header, byte[] hash) {
    // cardano-node 12.0.0 (#6822): a stored Dijkstra tip opens in every process, flag or none
    // (the retired LF2 gate refused it here under a flagless boot).
  }

  /** "block &lt;Blake2b-256 of the header bytes&gt;": the block hash, for the log line. */
  public static String blockOf(MemorySegment headerBytes) {
    return "block " + HexFormat.of().formatHex(Blake2b.hash256(bytes(headerBytes)));
  }

  /** "tx &lt;Blake2b-256 of the transaction bytes&gt;", for the log line. */
  public static String txOf(byte[] txBytes) {
    return "tx " + HexFormat.of().formatHex(Blake2b.hash256(txBytes));
  }

  private static byte[] bytes(MemorySegment s) {
    return s.toArray(ValueLayout.JAVA_BYTE);
  }

  private static Refused refuse(Intake intake, Supplier<String> what) {
    String item;
    try {
      item = what == null ? null : what.get();
    } catch (RuntimeException unreadable) {
      item = null;
    }
    if (item == null) {
      item = intake.label() + " (unidentified)";
    }
    long total = REFUSED.incrementAndGet(intake.ordinal());
    boolean first;
    synchronized (LOGGED) {
      first = LOGGED.put(item, Boolean.TRUE) == null;
    }
    if (first) {
      LOG_LINES.incrementAndGet();
      LOG.log(
          System.Logger.Level.WARNING,
          "⛔ Dijkstra "
              + intake.label()
              + " refused: "
              + item
              + " — refusal (retired LF2 gate; unreachable since 12.0.0); "
              + total
              + " "
              + intake.label()
              + " refusal(s) so far");
    }
    return new Refused(intake, item);
  }

  /** How many items were refused at {@code intake} in this process. */
  public static long refused(Intake intake) {
    return REFUSED.get(intake.ordinal());
  }

  /** How many items were refused in this process, at every intake. */
  public static long refusedTotal() {
    long total = 0;
    for (int i = 0; i < REFUSED.length(); i++) {
      total += REFUSED.get(i);
    }
    return total;
  }

  /** How many log lines the refusals wrote (one per item while it is remembered). */
  public static long logLines() {
    return LOG_LINES.get();
  }

  /** The refusal counter in Prometheus text form, one series per intake. */
  public static String prometheus() {
    StringBuilder b = new StringBuilder(512);
    b.append("# HELP bean_dijkstra_intake_refused_total Dijkstra items refused where they entered")
        .append(" because this node runs without --leios (cumulative)\n")
        .append("# TYPE bean_dijkstra_intake_refused_total counter\n");
    for (Intake i : Intake.values()) {
      b.append("bean_dijkstra_intake_refused_total{intake=\"")
          .append(i.label())
          .append("\"} ")
          .append(refused(i))
          .append('\n');
    }
    return b.toString();
  }
}
