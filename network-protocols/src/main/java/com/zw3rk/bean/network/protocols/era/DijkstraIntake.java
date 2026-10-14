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
 * LF2 (gate G2 of the Leios flag): a process that does not run the Dijkstra era ({@code --leios}
 * off, {@link Era#dijkstraEnabled()} false) refuses Dijkstra data <b>by name</b> where it enters —
 * a peer's header and block, a peer's transaction, a client's submission and state query, and a
 * stored chain at open. Counted ({@link #refused}), and logged once per item (per block hash).
 *
 * <p><b>Why a policy check and not a decoder change.</b> Decoders dispatch by wire tag, never by a
 * capability flag ({@link Era}'s class note), so tools, replays and tests decode Dijkstra data as
 * before. The check runs after the tag has named the era, at the decode sites the intake paths go
 * through, and throws {@link Refused}. It never turns a Dijkstra item into an unknown era: the
 * follower and the UTxO sinks skip an unknown era silently, which would half-process the chain.
 *
 * <p><b>The rule.</b> A node whose ledger is in Conway refuses every item of another era: a header
 * ({@code HardForkEnvelopeErrWrongEra}, {@code HardForkValidationErrWrongEra}), a block ({@code
 * HardForkLedgerErrorWrongEra}), a transaction ({@code HardForkApplyTxErrWrongEra}), and a query of
 * another era gets no answer of that era ({@code MismatchEraInfo}) — ouroboros-consensus {@code
 * release-ouroboros-consensus-3.0.1.0} {@code
 * Ouroboros/Consensus/HardFork/Combinator/Ledger.hs:336-354, 246-258}, {@code Protocol.hs:288-311},
 * {@code Mempool.hs:61-66, 450-457}, {@code Ledger/Query.hs:365-387}. bean ends the exchange
 * instead of answering a mismatch, as it already does for every era it does not serve. Without
 * {@code ExperimentalHardForksEnabled} the stock node's ledger never leaves Conway: its highest
 * major is 11 (cardano-node 11.0.1 {@code
 * cardano-node/src/Cardano/Node/Protocol/Cardano.hs:183-185}) and Dijkstra starts at 12 in both
 * ledger trees (cardano-ledger {@code a8202cd7f3} {@code
 * libs/cardano-ledger-core/internal/Cardano/Ledger/Internal/Definition/Era.hs:127-141}; {@code
 * cardano-ledger-conway-1.22.1.0} {@code :126-140}). bean without {@code --leios} is that node
 * (LF1), so no Dijkstra item can be in its era.
 *
 * <p>With {@code --leios} (and in every process that never boots the node: {@link
 * Era#dijkstraEnabled()} defaults on) nothing here changes anything.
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
   * Refuse {@code era} at {@code intake} unless this process runs it. Only Dijkstra is ever
   * refused, and only while {@link Era#dijkstraEnabled()} is false. {@code what} names the item for
   * the log line ("block &lt;hash&gt;", "tx &lt;hash&gt;"); it is evaluated only on a refusal, and
   * a failure to evaluate it does not stop the refusal.
   *
   * @throws Refused when the item is refused
   */
  public static void admit(Intake intake, Era era, Supplier<String> what) {
    if (era != Era.DIJKSTRA || Era.dijkstraEnabled()) {
      return;
    }
    throw refuse(intake, what);
  }

  /**
   * At open: refuse a chain store whose tip header ({@code ns8}, {@code [eraIndex, header]}) is a
   * Dijkstra header. Eras only move forward along a chain, so a Conway tip means no Dijkstra block
   * is on the selected chain. {@code hash} is the stored block hash, for the log line.
   *
   * @throws Refused when the stored tip is a Dijkstra block and this process does not run it
   */
  public static void admitStoredTip(byte[] ns8Header, byte[] hash) {
    if (Era.dijkstraEnabled()) {
      return;
    }
    CborReader r = new CborReader(MemorySegment.ofArray(ns8Header));
    if (r.peekMajorType() == 6) { // the Serialised (tag-24) form
      r = new CborReader(r.readCborInCbor());
    }
    r.readArrayHeader();
    long eraIndex = r.readUInt();
    if (eraIndex == Era.DIJKSTRA.telescopeIndex()) {
      throw refuse(Intake.STORED_BLOCK, () -> "block " + HexFormat.of().formatHex(hash));
    }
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
              + " — this node runs without --leios (the Dijkstra era is off); "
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
