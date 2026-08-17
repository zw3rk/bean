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
package com.zw3rk.bean.ledger.conway;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * The <b>reject-differential harness</b> — the CI-able gate that must prove a strict decode check
 * has <b>zero false-rejects</b> over settled history <em>before</em> it can ever be flipped to
 * enforce (review workstream B; the "monitor-first, reject-differential, zero-false-reject soak"
 * rule). It replays real settled Conway transaction bodies through the <b>production</b> lenient
 * decode path ({@link ConwayBlockBody#decode}/{@link ConwayTx#decodeBody}) and runs one or more
 * strict {@link Check}s <em>alongside</em> the lenient decode — <b>never</b> changing the accept
 * outcome. A check that throws where the lenient path accepted is recorded as a {@link Divergence}.
 *
 * <p><b>Why zero is the gate.</b> Settled history is, by definition, network-accepted: every body
 * on the immutable chain was deserialized and validated by the whole network. So a strict check
 * that fires on a settled body is asserting the network accepted something it should have rejected
 * — an impossibility, hence a <b>false-reject</b> in the check, which must be fixed before the
 * check can enforce. The harness therefore asserts {@code divergences == 0} over the settled
 * corpus. This is the offline synthesis of the live zero-false-reject soak — a soak whose evidence
 * must be reproducible in CI, not a one-off operational result: the settled ImmutableDB replayed
 * through the production path reproduces the soak at disk speed, over far more transactions than a
 * wall-clock run, as a reusable artifact.
 *
 * <p><b>Corpus.</b> Two sources, both feeding the same per-body engine:
 *
 * <ul>
 *   <li>a small <b>vendored</b> real Preview Conway block (always on the test classpath), so the
 *       harness exercises end-to-end in CI with no external state; and
 *   <li>an optional real <b>ImmutableDB</b> directory of {@code NNNNN.chunk} files (the full soak),
 *       enabled with {@code -Dcardano.bean.strictdiff.immutable=<dir>} and skipped when absent.
 * </ul>
 *
 * <p>This class is the engine (pure — corpus in, {@link Result} out); {@code
 * RejectDifferentialHarnessIT} wires the corpus sources and the assertions.
 */
final class RejectDifferentialHarness {

  private RejectDifferentialHarness() {}

  /**
   * A monitor-mode strict check over one raw Conway {@code transaction_body}. Implementations throw
   * (any {@link RuntimeException}, typically {@link com.zw3rk.bean.cbor.CborException})
   * exactly when the strict grammar would reject the body; they return normally when the strict
   * grammar accepts. The template B-check is {@link StrictMintQuantityCheck} (adapt via {@code
   * Check.of}).
   */
  interface Check {
    String id();

    void inspect(byte[] conwayTxBody);

    default void inspect(byte[] conwayTxBody, byte[] witnesses, byte[] auxiliaryData) {
      inspect(conwayTxBody);
    }

    /** Adapt a {@code (id, static inspect)} pair — e.g. {@code Check.of(ID, C::inspect)}. */
    static Check of(String id, java.util.function.Consumer<byte[]> inspect) {
      return new Check() {
        @Override
        public String id() {
          return id;
        }

        @Override
        public void inspect(byte[] conwayTxBody) {
          inspect.accept(conwayTxBody);
        }
      };
    }

    static Check ofWire(String id, WireInspector inspect) {
      return new Check() {
        @Override
        public String id() {
          return id;
        }

        @Override
        public void inspect(byte[] conwayTxBody) {
          // Body-only vectors do not say whether auxiliary data was absent or merely omitted by
          // the caller. Only a decoded block transaction supplies the complete wire context.
        }

        @Override
        public void inspect(byte[] conwayTxBody, byte[] witnesses, byte[] auxiliaryData) {
          inspect.inspect(conwayTxBody, witnesses, auxiliaryData);
        }
      };
    }
  }

  @FunctionalInterface
  interface WireInspector {
    void inspect(byte[] body, byte[] witnesses, byte[] auxiliaryData);
  }

  /**
   * One recorded divergence: a check that would reject a body the lenient path accepted. On settled
   * history the divergence list must be empty; a non-empty list names the offending transaction so
   * a too-strict check can be triaged and fixed before it enforces.
   */
  record Divergence(String checkId, int blockIndex, int txIndex, String txIdHex, String reason) {}

  /** The outcome of a replay: corpus counts plus the (ideally empty) divergence list. */
  record Result(
      long conwayBlocksSeen,
      long bodiesSeen,
      long lenientRejectedBodies,
      List<Divergence> divergences) {

    long divergenceCount(String checkId) {
      return divergences.stream().filter(d -> d.checkId().equals(checkId)).count();
    }
  }

  /**
   * Run the checks over a list of raw {@code transaction_body} bytes (the injected-vector /
   * negative-control entry point). Each body is first put through the production lenient {@link
   * ConwayTx#decodeBody}: a body the lenient path <em>rejects</em> is not part of the accepted set,
   * so it is counted and skipped (both reject ⇒ no divergence). Only a body the lenient path
   * accepts is handed to the strict checks, so a recorded divergence is always a genuine
   * accept-vs-reject split.
   */
  static Result runBodies(List<byte[]> bodies, List<Check> checks) {
    List<Divergence> divergences = new ArrayList<>();
    long seen = 0;
    long lenientRejected = 0;
    for (int i = 0; i < bodies.size(); i++) {
      byte[] body = bodies.get(i);
      try {
        ConwayTx.decodeBody(body, false); // production lenient decode = the accept oracle
      } catch (RuntimeException lenientReject) {
        lenientRejected++;
        continue; // lenient also rejects ⇒ not a divergence
      }
      seen++;
      inspectBody(body, null, null, false, -1, i, checks, divergences);
    }
    return new Result(0, seen, lenientRejected, divergences);
  }

  /**
   * Replay a stream of settled block bytes (each the {@code [blockArm, eraBlock]} item the
   * ImmutableDB / BlockFetch carry). Non-Conway arms are skipped; each Conway block is decoded with
   * the production {@link ConwayBlockBody#decode} (whose success is itself the lenient-accept
   * evidence for its transactions), then every body is handed to the strict checks.
   */
  static Result runConwayBlocks(Iterable<byte[]> blocks, List<Check> checks) {
    List<Divergence> divergences = new ArrayList<>();
    long conwayBlocks = 0;
    long seen = 0;
    long lenientRejected = 0;
    int blockIndex = -1;
    for (byte[] blk : blocks) {
      blockIndex++;
      BlockView view;
      try {
        view = BlockView.decode(blk);
      } catch (RuntimeException notABlock) {
        continue;
      }
      if (!view.isConway()) {
        continue; // this Conway-tx-body check applies to the Conway segregated body only
      }
      ConwayBlockBody body;
      try {
        body = ConwayBlockBody.decode(view.bodySegments());
      } catch (RuntimeException lenientReject) {
        lenientRejected++; // a settled block the production decoder rejects is a bean bug, not ours
        continue;
      }
      conwayBlocks++;
      List<ConwayBlockBody.BlockTransaction> txs = body.transactions();
      for (int ti = 0; ti < txs.size(); ti++) {
        seen++;
        ConwayBlockBody.BlockTransaction tx = txs.get(ti);
        inspectBody(
            tx.bodyBytes(),
            tx.witnessBytes(),
            tx.auxBytes(),
            true,
            blockIndex,
            ti,
            checks,
            divergences);
      }
    }
    return new Result(conwayBlocks, seen, lenientRejected, divergences);
  }

  /** Run every check on one accepted body, recording each strict-reject as a divergence. */
  private static void inspectBody(
      byte[] body,
      byte[] witnesses,
      byte[] auxiliaryData,
      boolean wireComponentsKnown,
      int blockIndex,
      int txIndex,
      List<Check> checks,
      List<Divergence> out) {
    String txIdHex = null; // computed lazily, only when a divergence must be reported
    for (Check check : checks) {
      try {
        if (wireComponentsKnown) {
          check.inspect(body, witnesses, auxiliaryData);
        } else {
          check.inspect(body);
        }
      } catch (RuntimeException strictReject) {
        if (txIdHex == null) {
          txIdHex = HexFormat.of().formatHex(ConwayTx.txId(body));
        }
        out.add(
            new Divergence(
                check.id(),
                blockIndex,
                txIndex,
                txIdHex,
                strictReject.getClass().getSimpleName() + ": " + strictReject.getMessage()));
      }
    }
  }

  /**
   * Split a raw ImmutableDB {@code .chunk} file into its back-to-back {@code [blockArm, eraBlock]}
   * block items. The chunk stores each block as one self-delimiting CBOR item concatenated with no
   * outer framing, so reading raw items until the input is exhausted reproduces the block list
   * exactly. (Re-implemented here with the {@code cbor} reader rather than depending on {@code
   * node-app}'s {@code ImmutableChunk}, which sits above ledger-conway.)
   */
  static List<byte[]> readChunkBlocks(byte[] chunk) {
    List<byte[]> blocks = new ArrayList<>();
    CborReader r = new CborReader(MemorySegment.ofArray(chunk));
    while (r.hasRemaining()) {
      blocks.add(r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
    }
    return blocks;
  }
}
