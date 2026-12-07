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

import com.zw3rk.bean.node.localclient.GenTx;
import com.zw3rk.bean.network.protocols.n2c.NodeToClientSession;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * Replay a transaction stream into a running bean node over its local socket.
 *
 * <p>Reads a dump-CBOR tx stream (see {@link TxStreamFrames} for the {@code framed} / {@code
 * concat} framings), wraps each bare item as a HardFork {@code GenTx}, and submits it through the
 * node's {@code NodeToClientServer} {@code LocalTxSubmission} responder — the same path {@code
 * cardano-cli} submits through — into the shared {@code Mempool}. Once admitted, propagation needs
 * no extra work: the N2N {@code TxSubmission2} provider ({@code MempoolTxProvider}) announces every
 * mempool entry to peers, so a replayed load diffuses across the cluster exactly like live client
 * traffic.
 *
 * <p>Mixed-cluster load plan: first point the workbench tx-generator at the Haskell nodes and let
 * bean receive the load over N2N {@code TxSubmission2} (bean is the device under test, Haskell
 * nodes are the load source); then point the tx-generator at bean's node socket directly (bean is
 * both entry and device under test, Haskell peers receive over N2N). This importer covers the
 * replayable middle ground: a captured stream re-enters bean deterministically at a paced rate.
 *
 * <p>Funding compatibility: fund the stream's source wallets with {@code cardano-cli} pinned to
 * the Conway era. {@code cardano-cli} cannot touch a Dijkstra ledger — every query dies with
 * {@code shelleyBasedEraConstraints: Dijkstra is not yet supported}, silently yielding zero
 * balances under {@code 2>/dev/null} (see {@code lode/runbooks/leios-darwin2-operations.md} §1) —
 * so build and fund on Conway, and only submit Dijkstra-shaped transactions to a bean node running
 * with the Dijkstra era enabled.
 *
 * <pre>{@code
 * java -cp "$(cat node-app/build/leios-classpath.txt)" \
 *   --enable-native-access=ALL-UNNAMED \
 *   com.zw3rk.bean.node.bench.TxStreamImportMain \
 *   --socket /run/bean/node.socket --magic 764824073 --stream /tmp/txs.framed \
 *   --era auto --rate 20
 * }</pre>
 *
 * <p>Exit status: {@code 0} when every submitted transaction was accepted, {@code 1} when any was
 * rejected, {@code 2} on usage or I/O errors.
 */
public final class TxStreamImportMain {

  private static final System.Logger LOG = System.getLogger(TxStreamImportMain.class.getName());

  private TxStreamImportMain() {}

  public static void main(String[] args) throws Exception {
    Path socket = null;
    long magic = -1;
    Path stream = null;
    TxStreamFrames.Framing framing = TxStreamFrames.Framing.FRAMED;
    int eraOverride = -1;
    double rate = 0;
    long limit = Long.MAX_VALUE;
    boolean dryRun = false;
    try {
      for (int i = 0; i < args.length; i++) {
        switch (args[i]) {
          case "--socket" -> socket = Path.of(requireArg(args, ++i, "--socket"));
          case "--magic" -> magic = Long.parseLong(requireArg(args, ++i, "--magic"));
          case "--stream" -> stream = Path.of(requireArg(args, ++i, "--stream"));
          case "--framing" -> framing = parseFraming(requireArg(args, ++i, "--framing"));
          case "--era" -> eraOverride = parseEra(requireArg(args, ++i, "--era"));
          case "--rate" -> rate = Double.parseDouble(requireArg(args, ++i, "--rate"));
          case "--limit" -> limit = Long.parseLong(requireArg(args, ++i, "--limit"));
          case "--dry-run" -> dryRun = true;
          default -> usage("unknown argument: " + args[i]);
        }
      }
    } catch (IllegalArgumentException e) {
      // AD126: a bad number, name or missing value is the documented usage error (exit 2).
      usage(e.getMessage());
    }
    if (stream == null) {
      usage("missing --stream");
    }
    if (!dryRun && (socket == null || magic < 0)) {
      usage("missing --socket / --magic (or pass --dry-run to parse without submitting)");
    }
    // AD125: NaN and Infinity pass "rate < 0" but would run the import unpaced.
    if (!Double.isFinite(rate) || rate < 0 || limit < 0) {
      usage("--rate must be a finite non-negative number and --limit non-negative");
    }

    List<byte[]> items = null;
    try {
      items = TxStreamFrames.readStream(stream, framing);
    } catch (IOException e) {
      usage("cannot read " + stream + ": " + e); // AD126
    }
    if (items.size() > limit) {
      items = items.subList(0, (int) Math.min(limit, Integer.MAX_VALUE));
    }
    // AD124: an empty selection (empty stream file or --limit 0) submitted nothing, so a "success"
    // exit would be a vacuous pass of the load run.
    if (items.isEmpty()) {
      usage("no transactions selected: " + stream + " is empty or --limit is 0");
    }
    List<byte[]> genTxs = new ArrayList<>(items.size());
    int preWrapped = 0;
    for (byte[] item : items) {
      if (TxStreamFrames.looksWrapped(item)) {
        preWrapped++;
      }
      genTxs.add(TxStreamFrames.toGenTx(item, eraOverride));
    }
    LOG.log(System.Logger.Level.INFO,
        "tx stream: {0} items ({1} pre-wrapped), era={2}, framing={3}",
        genTxs.size(), preWrapped,
        eraOverride < 0 ? "auto" : "telescope-" + eraOverride, framing);

    if (dryRun) {
      System.out.println(summaryJson(genTxs.size(), preWrapped, 0, 0, List.of(), true));
      return;
    }

    long accepted = 0;
    long rejected = 0;
    List<String> rejectNotes = new ArrayList<>();
    long nanosPerTx = rate > 0 ? (long) (1_000_000_000L / rate) : 0;
    long nextDue = System.nanoTime();
    try (NodeToClientSession session = NodeToClientSession.connect(socket, magic)) {
      int index = 0;
      for (byte[] genTx : genTxs) {
        if (nanosPerTx > 0) {
          long now = System.nanoTime();
          if (now < nextDue) {
            Thread.sleep((nextDue - now) / 1_000_000, (int) ((nextDue - now) % 1_000_000));
          }
          nextDue = Math.max(System.nanoTime(), nextDue) + nanosPerTx;
        }
        NodeToClientSession.SubmissionResult result = session.submit(genTx);
        switch (result) {
          case NodeToClientSession.SubmissionResult.Accepted ignored -> accepted++;
          case NodeToClientSession.SubmissionResult.Rejected r -> {
            rejected++;
            if (rejectNotes.size() < 10) {
              rejectNotes.add(
                  "tx#" + index + " era=" + GenTx.eraName(genTx)
                      + " reason=" + HexFormat.of().formatHex(r.reasonCbor()));
            }
            LOG.log(System.Logger.Level.WARNING,
                "tx#{0} rejected (era={1})", index, GenTx.eraName(genTx));
          }
        }
        index++;
      }
    }
    System.out.println(summaryJson(genTxs.size(), preWrapped, accepted, rejected, rejectNotes,
        false));
    if (rejected > 0) {
      System.exit(1);
    }
  }

  private static String summaryJson(
      long total, long preWrapped, long accepted, long rejected, List<String> notes,
      boolean dryRun) {
    StringBuilder sb = new StringBuilder(256);
    sb.append("{\"total\":").append(total)
        .append(",\"preWrapped\":").append(preWrapped)
        .append(",\"accepted\":").append(accepted)
        .append(",\"rejected\":").append(rejected)
        .append(",\"dryRun\":").append(dryRun)
        .append(",\"rejectNotes\":[");
    for (int i = 0; i < notes.size(); i++) {
      if (i > 0) {
        sb.append(',');
      }
      sb.append('"').append(notes.get(i).replace("\"", "'")).append('"');
    }
    return sb.append("]}").toString();
  }

  private static TxStreamFrames.Framing parseFraming(String value) {
    return switch (value) {
      case "framed" -> TxStreamFrames.Framing.FRAMED;
      case "concat" -> TxStreamFrames.Framing.CONCAT;
      default -> throw usageError("unknown --framing: " + value + " (want framed|concat)");
    };
  }

  private static int parseEra(String value) {
    return switch (value) {
      case "auto" -> -1;
      case "conway" -> GenTx.CONWAY_ERA_INDEX;
      case "dijkstra" -> GenTx.DIJKSTRA_ERA_INDEX;
      default -> throw usageError("unknown --era: " + value + " (want auto|conway|dijkstra)");
    };
  }

  private static String requireArg(String[] args, int i, String flag) {
    if (i >= args.length) {
      throw usageError("missing value for " + flag);
    }
    return args[i];
  }

  private static IllegalArgumentException usageError(String message) {
    return new IllegalArgumentException(message); // main reports it as the usage error (AD126)
  }

  private static void usage(String message) {
    System.err.println("error: " + message);
    System.err.println(USAGE);
    System.exit(2);
    throw new AssertionError("unreachable");
  }

  private static final String USAGE =
      """
      usage: TxStreamImportMain --stream FILE [--framing framed|concat] [--era auto|conway|dijkstra]
                                [--rate TX_PER_S] [--limit N] (--socket PATH --magic N | --dry-run)""";
}
