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
package com.zw3rk.bean.node.bench;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpoint;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointStore;
import com.zw3rk.bean.diagnostics.checkpoint.PulserFreezeSidecarStore;
import com.zw3rk.bean.diagnostics.checkpoint.SettledLedgerCheckpointer;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.node.CatchUpParityComposition;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The state digest of the catch-up parity gate (plan {@code
 * lode/plan/2026-10-07-fast-sync-node-default.md}, section 5.1, as changed by review R4): named
 * items read from one {@link CatchUpParityComposition}, each a number or a SHA-256, so two runs can
 * be compared by plain text across processes.
 *
 * <ol>
 *   <li><b>chain</b>: tip (slot, block number, hash), block count and a SHA-256 over every stored
 *       record in order (block number, slot, hash, header, body).
 *   <li><b>utxo</b>: live count, total lovelace and a multiset hash of the live set ({@link
 *       LiveUtxo#forEachLiveOutput}: input, address, coin). The hash is the sum, modulo 2^256, of
 *       the SHA-256 of every live output, so it needs no sort and no memory and does not depend on
 *       the order the store iterates. Also the LSM point and the follow-sink point.
 *   <li><b>ledger</b>: the SHA-256 of the sigma and governance checkpoint encodings of the live
 *       trackers (the form the #157 VERIFY mode compares byte for byte), the sigma-fold census, and
 *       {@code sigmaDependentStateReady}.
 *   <li><b>praos</b>: the SHA-256 and the point of the {@code PraosNonceCheckpoint} file in the
 *       database directory, when one is there.
 *   <li><b>settled checkpoint</b> (only when asked for): the settled sigma and governance
 *       checkpoint the production checkpointer writes at the settled tip, and the pulser freeze
 *       sidecar beside it.
 * </ol>
 *
 * <p>Not compared, with the reason: the leader schedule of a fixed pool key (it is a function of
 * the compared mark, the epoch nonce and the pool's VRF key, none of which this harness holds for a
 * test pool) and the per-boundary {@code SigmaOracleCapture} rows (the production composition
 * installs its own epoch-boundary observer; the boundary digests here take their place).
 */
public final class StateDigest {

  private final Map<String, String> items = new LinkedHashMap<>();

  private StateDigest() {}

  /** The items, in the order they were taken. */
  public Map<String, String> items() {
    return java.util.Collections.unmodifiableMap(items);
  }

  public StateDigest put(String key, Object value) {
    items.put(key, String.valueOf(value));
    return this;
  }

  /** A digest with no items, for a run to collect labelled digests into. */
  public static StateDigest empty() {
    return new StateDigest();
  }

  /** A copy without the items whose key starts with one of {@code prefixes}. */
  public StateDigest without(String... prefixes) {
    StateDigest d = new StateDigest();
    items.forEach(
        (k, v) -> {
          for (String p : prefixes) {
            if (k.startsWith(p)) {
              return;
            }
          }
          d.items.put(k, v);
        });
    return d;
  }

  /**
   * The items the gate compares between two runs: not the informational {@code run.} and {@code
   * time.} items, and not the {@code .file.} items (what the stage's handoff writer left on disk,
   * which only the stage has; {@link #handoffProblems} checks them against the same run's header
   * validator, which the other run's digest equals).
   */
  public StateDigest comparable() {
    StateDigest d = without("run.", "time.");
    d.items.keySet().removeIf(k -> k.contains(".file."));
    return d;
  }

  /**
   * The gate over two digest files' contents: every difference of {@link #comparable}, and every
   * way a digest's handoff checkpoint is missing or wrong. Empty means the gate holds.
   */
  public static List<String> gate(StateDigest a, StateDigest b) {
    List<String> out = new ArrayList<>(diff(a.comparable(), b.comparable()));
    out.addAll(a.handoffProblems("A"));
    out.addAll(b.handoffProblems("B"));
    return out;
  }

  private static final String[] NONCE_SUFFIXES = {
    "epoch",
    "eta",
    "evolving",
    "candidate",
    "lab",
    "lastEpochBlock",
    "opcert.count",
    "opcert.sha256"
  };

  /**
   * What is wrong with the handoff checkpoint of a run that had to write one ({@code
   * run.handoffRequired}, set for the stage driver when it reached the handoff block with its
   * writer): the writer refused, no file is there, or the file's nonce tuple is not the tuple of
   * the header validator that checked every header (the follower's reference). A run that does not
   * require a handoff has none of these problems.
   */
  public List<String> handoffProblems(String side) {
    List<String> out = new ArrayList<>();
    if (!"true".equals(items.get("run.handoffRequired"))) {
      return out;
    }
    String who = side + " (stage)";
    if (!"true".equals(items.get("run.handoffWritten"))) {
      out.add(
          who
              + ": the handoff writer refused (run.handoffWritten="
              + items.get("run.handoffWritten")
              + ")");
    }
    if (!"true".equals(items.get("H.file.nonce.present"))) {
      out.add(
          who
              + ": no nonce checkpoint file at H (H.file.nonce.present="
              + items.get("H.file.nonce.present")
              + ")");
      return out;
    }
    // H.chain.tip is slot:blockNo:hash, the file's point slot:hash.
    String[] tip = String.valueOf(items.get("H.chain.tip")).split(":");
    String fileTip = items.get("H.file.nonce.point");
    String[] fp = String.valueOf(fileTip).split(":");
    if (tip.length != 3 || fp.length != 2 || !tip[0].equals(fp[0]) || !tip[2].equals(fp[1])) {
      out.add(
          who
              + ": the nonce checkpoint point "
              + fileTip
              + " is not the chain tip "
              + items.get("H.chain.tip"));
    }
    boolean reference = items.containsKey("H.nonce.eta");
    if (!reference) {
      if ("true".equals(items.get("run.fullChecks"))) {
        out.add(who + ": no header validator tuple at H to hold the checkpoint file against");
      }
      return out;
    }
    for (String suffix : NONCE_SUFFIXES) {
      String file = items.get("H.file.nonce." + suffix);
      String validator = items.get("H.nonce." + suffix);
      if (!java.util.Objects.equals(file, validator)) {
        out.add(
            who
                + ": checkpoint file "
                + suffix
                + "="
                + file
                + " but the header validator has "
                + validator);
      }
    }
    String fileSlot = fp[0];
    if (!java.util.Objects.equals(fileSlot, items.get("H.nonce.lastFoldedSlot"))) {
      out.add(
          who
              + ": checkpoint slot "
              + fileSlot
              + " but the header validator folded to "
              + items.get("H.nonce.lastFoldedSlot"));
    }
    return out;
  }

  /** A digest from a text file written by {@link #write(Path)}. */
  public static StateDigest read(Path file) throws IOException {
    StateDigest d = new StateDigest();
    for (String line : Files.readAllLines(file)) {
      int eq = line.indexOf('=');
      if (eq > 0 && !line.startsWith("#")) {
        d.items.put(line.substring(0, eq), line.substring(eq + 1));
      }
    }
    return d;
  }

  public void write(Path file) throws IOException {
    Files.writeString(file, toString());
  }

  /** A text rendering for a report. The same text {@link #write(Path)} produces. */
  @Override
  public String toString() {
    StringBuilder sb = new StringBuilder();
    items.forEach((k, v) -> sb.append(k).append('=').append(v).append('\n'));
    return sb.toString();
  }

  /** Merge {@code other}'s items under {@code prefix + "."}. */
  public StateDigest absorb(String prefix, StateDigest other) {
    other.items.forEach((k, v) -> items.put(prefix + "." + k, v));
    return this;
  }

  /**
   * The items that differ between two digests. An item present on one side only differs. An item
   * that either side marks as {@code n/a} is not compared. Empty means the digests are equal.
   */
  public static List<String> diff(StateDigest a, StateDigest b) {
    List<String> out = new ArrayList<>();
    for (Map.Entry<String, String> e : a.items.entrySet()) {
      String other = b.items.get(e.getKey());
      if (other == null) {
        out.add(e.getKey() + ": only in A (" + e.getValue() + ")");
      } else if (isNotApplicable(e.getValue()) || isNotApplicable(other)) {
        continue; // AD40: an item either side marks n/a is not compared (the contract above)
      } else if (!e.getValue().equals(other)) {
        out.add(e.getKey() + ": A=" + e.getValue() + " B=" + other);
      }
    }
    for (String key : b.items.keySet()) {
      if (!a.items.containsKey(key)) {
        out.add(key + ": only in B (" + b.items.get(key) + ")");
      }
    }
    return out;
  }

  /** A value that is {@code n/a} or starts with {@code n/a } (a reason may follow) (AD40). */
  static boolean isNotApplicable(String value) {
    return value.equals("n/a") || value.startsWith("n/a ");
  }

  // ── taking a digest ──

  /** The cheap items: chain tip, sink points, sigma and governance. Safe at every boundary. */
  public static StateDigest light(CatchUpParityComposition c) {
    StateDigest d = new StateDigest();
    chainTip(d, c.chainDb());
    points(d, c);
    ledger(d, c);
    return d;
  }

  /**
   * The full digest: {@link #light} plus the stored-record hash, the UTxO outputs the processed
   * blocks touched, and the Praos checkpoint file.
   *
   * <p>The UTxO is digested in two ways. The <b>touched set</b> is every output the processed
   * blocks spent or created, read back from the live UTxO (the bytes of the query {@code
   * GetUTxOByTxIn}): cheap, so it is taken at every point. Both drivers start from one snapshot, so
   * the snapshot's untouched outputs are equal by construction and the touched set carries every
   * difference the blocks can make. The <b>whole live set</b> ({@code scanUtxo}) reads every
   * output; on mainnet that is several minutes of CPU, so it is taken once, at the end.
   *
   * @param touched the inputs and outputs of the transactions applied so far
   * @param scanUtxo also scan the whole live UTxO set
   * @param settled also write and hash the settled sigma and governance checkpoint and the pulser
   *     sidecar (needs the checkpoint mode on)
   */
  public static StateDigest full(
      CatchUpParityComposition c,
      boolean settled,
      java.util.Collection<Transaction.Input> touched,
      boolean scanUtxo) {
    StateDigest d = light(c);
    chainRecords(d, c.chainDb());
    utxoTouched(d, c.snapshotUtxo(), touched);
    if (scanUtxo) {
      utxo(d, c.snapshotUtxo());
    }
    headerNonce(d, c);
    praosCheckpoint(d, c.dbDir());
    pulserFreeze(d, c);
    if (settled) {
      settledCheckpoint(d, c);
    }
    return d;
  }

  /**
   * The pulser freeze the RATIFY monitor holds for the epoch of the chain tip, in the bytes the
   * sidecar of the ledger checkpoint carries. Taken from the live monitor, so it needs no settled
   * tip; "none" before the monitor has frozen the epoch.
   */
  private static void pulserFreeze(StateDigest d, CatchUpParityComposition c) {
    Optional<StoredBlock> tip = c.chainDb().tip();
    if (tip.isEmpty()) {
      d.put("pulser.freeze.sha256", "none");
      return;
    }
    d.put(
        "pulser.freeze.sha256",
        c.pulserSidecar(Point.at(tip.get().slotNo(), tip.get().hash()))
            .map(b -> hex(sha256(b)))
            .orElse("none"));
  }

  private static void utxoTouched(
      StateDigest d, LiveUtxo utxo, java.util.Collection<Transaction.Input> touched) {
    if (!(utxo instanceof SnapshotUtxoLsm lsm)) {
      d.put("utxo.touched", "n/a");
      return;
    }
    List<Transaction.Input> sorted = new ArrayList<>(touched);
    sorted.sort(
        (a, b) -> {
          int c = java.util.Arrays.compareUnsigned(a.txId(), b.txId());
          return c != 0 ? c : Long.compare(a.index(), b.index());
        });
    MessageDigest sha = sha256();
    for (int from = 0; from < sorted.size(); from += 512) {
      List<Transaction.Input> chunk = sorted.subList(from, Math.min(sorted.size(), from + 512));
      CborWriter w = new CborWriter().writeArrayHeader(chunk.size());
      for (Transaction.Input in : chunk) {
        w.writeArrayHeader(2).writeBytes(in.txId()).writeUInt(in.index());
      }
      sha.update(lsm.byTxIn(w.toByteArray()));
    }
    d.put("utxo.touched.queried", sorted.size())
        .put("utxo.touched.sha256", hex(sha.digest()))
        .put("utxo.flushedFrontier", lsm.highestFlushedSlot());
  }

  private static void chainTip(StateDigest d, ChainDb db) {
    d.put(
        "chain.tip",
        db.tip().map(b -> b.slotNo() + ":" + b.blockNo() + ":" + hex(b.hash())).orElse("empty"));
  }

  private static void chainRecords(StateDigest d, ChainDb db) {
    MessageDigest sha = sha256();
    ByteBuffer buf16 = ByteBuffer.allocate(16);
    ByteBuffer buf4 = ByteBuffer.allocate(4);
    long blocks = 0;
    Optional<StoredBlock> next = db.next(null);
    while (next.isPresent()) {
      StoredBlock b = next.get();
      buf16.clear();
      buf16.putLong(b.blockNo()).putLong(b.slotNo());
      sha.update(buf16.array(), 0, 16);
      sha.update(b.hash());
      buf4.clear();
      buf4.putInt(b.header().length);
      sha.update(buf4.array(), 0, 4);
      sha.update(b.header());
      buf4.clear();
      buf4.putInt(b.body().length);
      sha.update(buf4.array(), 0, 4);
      sha.update(b.body());
      blocks++;
      next = db.next(b.hash());
    }
    d.put("chain.blocks", blocks).put("chain.sha256", hex(sha.digest()));
  }

  private static void utxo(StateDigest d, LiveUtxo utxo) {
    if (utxo == null) {
      d.put("utxo", "none");
      return;
    }
    BigInteger mod = BigInteger.ONE.shiftLeft(256);
    BigInteger[] acc = {BigInteger.ZERO};
    long[] count = {0};
    long[] lovelace = {0};
    final MessageDigest recMd = sha256();
    final ByteBuffer scratch = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN);
    utxo.forEachLiveOutput(
        (input, address, coin) -> {
          recMd.reset();
          scratch.clear();
          scratch.putLong(input.index()).putLong(coin);
          recMd.update(input.txId());
          recMd.update(scratch.array(), 0, 16);
          recMd.update(address);
          acc[0] = acc[0].add(new BigInteger(1, recMd.digest())).mod(mod);
          count[0]++;
          lovelace[0] += coin;
        });
    d.put("utxo.count", count[0])
        .put("utxo.lovelace", lovelace[0])
        .put("utxo.multisetSha256", String.format("%064x", acc[0]));
  }

  private static void points(StateDigest d, CatchUpParityComposition c) {
    d.put(
            "utxo.lsmPoint",
            pointText(c.snapshotUtxo() == null ? null : c.snapshotUtxo().currentPoint()))
        .put(
            "sink.multiForkPoint",
            c.multiForkSink() == null
                ? "none"
                : pointText(c.multiForkSink().appliedPoint().orElse(null)))
        .put(
            "sink.followPoint",
            c.followSink() == null
                ? "none"
                : pointText(c.followSink().appliedPoint().orElse(null)));
  }

  private static void ledger(StateDigest d, CatchUpParityComposition c) {
    LedgerStateTracker sigma = c.ledgerStateTracker();
    GovernanceTracker gov = c.governanceTracker();
    if (sigma == null || gov == null) {
      d.put("ledger", "none");
      return;
    }
    d.put(
            "ledger.sigma.sha256",
            hex(sha256(LedgerStateCheckpointCodec.encode(sigma.ledgerState().snapshot()))))
        .put(
            "ledger.gov.sha256",
            hex(sha256(GovStateCheckpointCodec.encode(gov.govState(), gov.delegationState()))))
        .put("ledger.trackerPoint", pointText(sigma.trackerPoint().orElse(null)))
        .put("census.dropped", sigma.sigmaFoldCensus().dropped())
        .put("census.partial", sigma.sigmaFoldCensus().partial())
        .put("forge.sigmaDependentStateReady", c.forgeReady());
  }

  /**
   * The nonce tuple of the header validator that checked the headers (epoch, eta, evolving,
   * candidate, lab, last-epoch-block nonce, op-cert counters), at a point where every applied block
   * has been through it. This is the follower's own state, taken in both drivers, and the reference
   * the stage's checkpoint file is held against. Absent when the run has no header validator.
   */
  private static void headerNonce(StateDigest d, CatchUpParityComposition c) {
    Optional<CatchUpParityComposition.NonceTuple> t = c.headerNonce();
    if (t.isEmpty()) {
      d.put("nonce.validator", "none");
      return;
    }
    putNonce(d, "nonce.", t.get().epoch(), t.get().nonces(), t.get().opcert());
    d.put("nonce.lastFoldedSlot", t.get().lastFoldedSlot());
  }

  private static void putNonce(
      StateDigest d,
      String prefix,
      long epoch,
      com.zw3rk.bean.ledger.conway.PraosNonces n,
      Map<String, Long> opcert) {
    MessageDigest sha = sha256();
    new java.util.TreeMap<>(opcert)
        .forEach(
            (issuer, counter) -> {
              sha.update(issuer.getBytes(StandardCharsets.US_ASCII));
              sha.update(ByteBuffer.allocate(8).putLong(counter).array());
            });
    d.put(prefix + "epoch", epoch)
        .put(prefix + "eta", hex(n.epoch().value()))
        .put(prefix + "evolving", hex(n.evolving().value()))
        .put(prefix + "candidate", hex(n.candidate().value()))
        .put(prefix + "lab", hex(n.lab().value()))
        .put(prefix + "lastEpochBlock", hex(n.lastEpochBlock().value()))
        .put(prefix + "opcert.count", opcert.size())
        .put(prefix + "opcert.sha256", hex(sha.digest()));
  }

  /**
   * What the nonce checkpoint file in the database directory holds, decoded under the keys of
   * {@link #headerNonce} (prefix {@code file.nonce.}), and its raw hash. Not compared between runs
   * (see {@link #comparable}); {@link #handoffProblems} holds it against the header validator.
   */
  private static void praosCheckpoint(StateDigest d, Path dbDir) {
    Path file = com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint.defaultPath(dbDir);
    try {
      d.put(
          "file.praos.sha256", Files.exists(file) ? hex(sha256(Files.readAllBytes(file))) : "none");
    } catch (IOException e) {
      d.put("file.praos.sha256", "unreadable");
    }
    Optional<com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint> cp =
        com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint.readFrom(file);
    d.put("file.nonce.present", cp.isPresent());
    cp.ifPresent(
        c -> {
          d.put("file.nonce.point", c.slot() + ":" + hex(c.hash()));
          putNonce(d, "file.nonce.", c.epoch(), c.nonces(), c.opcertCounters());
        });
  }

  private static void settledCheckpoint(StateDigest d, CatchUpParityComposition c) {
    SettledLedgerCheckpointer checkpointer = c.ledgerCheckpointer();
    if (checkpointer == null) {
      d.put("settled.checkpoint", "n/a (checkpoint mode off)");
      return;
    }
    c.chainDb().awaitSettled();
    c.settledNonceAdvance().run();
    Optional<Long> written = checkpointer.advance(c.chainDb());
    d.put("settled.written", written.isPresent());
    Optional<LedgerCheckpoint> cp = LedgerCheckpointStore.load(c.dbDir());
    if (cp.isEmpty()) {
      d.put("settled.checkpoint", "none");
      return;
    }
    LedgerCheckpoint ck = cp.get();
    d.put("settled.point", ck.settledPoint().slotNo() + ":" + hex(ck.settledPoint().hash()))
        .put("settled.sigma.sha256", hex(sha256(ck.sigma())))
        .put("settled.gov.sha256", hex(sha256(ck.governance())));
    d.put(
        "settled.pulser.sha256",
        PulserFreezeSidecarStore.load(c.dbDir(), ck.settledPoint())
            .map(b -> hex(sha256(b)))
            .orElse("none"));
  }

  // ── helpers ──

  private static String pointText(LedgerPoint p) {
    return p == null ? "none" : p.slot() + ":" + hex(p.hash());
  }

  static String hex(byte[] b) {
    return HexFormat.of().formatHex(b);
  }

  private static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static byte[] sha256(byte[] bytes) {
    return sha256().digest(bytes);
  }

  /** Text of a point for the report. */
  public static String text(Point p) {
    return p == null ? "none" : p.slotNo() + ":" + hex(p.hash());
  }
}
