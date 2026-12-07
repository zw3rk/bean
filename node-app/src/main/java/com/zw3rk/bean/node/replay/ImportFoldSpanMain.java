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
package com.zw3rk.bean.node.replay;

import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.ledger.conway.api.LedgerSnapshotReader;
import com.zw3rk.bean.node.NativeCrypto;
import com.zw3rk.bean.node.sync.ChainStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

/**
 * Measure and prove the import fold ({@link MultiEraReplay}, as {@code ChainStore} drives it) on a
 * span of real chunks that does not start at the genesis: the fold's UTxO is seeded from a ledger
 * snapshot of the node, and the chunks after the snapshot's block are folded one chunk per batch,
 * as the chunk import does (C7).
 *
 * <pre>
 *   --snapshot &lt;dir&gt;     a ledger snapshot directory (state, tables, meta)
 *   --immutable &lt;dir&gt;    the chunk directory that holds the snapshot's block and its successors
 *   --chunks &lt;n&gt;         fold at most n chunks (default: all)
 *   --network-id &lt;n&gt;     the address network of the snapshot (default 1, mainnet)
 *   --expected-utxo &lt;n&gt;  sizing hint of the fold's table (default 16000000, as the tools)
 *   --checkpoint &lt;file&gt;  also write the fold to this checkpoint file and read it back, timed
 *   --key-deposit &lt;n&gt;    the stake-key deposit the value rule judges with (default mainnet's)
 *   --pool-deposit &lt;n&gt;   the pool deposit the value rule judges with (default mainnet's)
 *   --no-witness-rule    fold without the required-witness rule and without the outputs'
 *                        credentials: the 48-byte table, for a before/after comparison
 * </pre>
 *
 * <p>It prints the rate (blocks/s of the batches), the wall time per phase, the off-heap bytes of
 * the UTxO table, the heap in use after a collection, and the fold's verdicts. It exits non-zero
 * when the fold refuses anything: these are blocks of the real chain, so a refusal is a defect of
 * the fold (or a snapshot that is not this chain's).
 *
 * <p><b>QUARANTINE — a harness, off the production path</b>, like the rest of this package: nothing
 * reachable from {@code FullNodeMain} calls it, and its output is a measurement, not consensus
 * evidence.
 */
public final class ImportFoldSpanMain {

  private ImportFoldSpanMain() {}

  public static void main(String[] args) throws Exception {
    Path snapshot = null;
    Path immutable = null;
    int maxChunks = Integer.MAX_VALUE;
    int networkId = 1;
    int expectedUtxo = 16_000_000;
    Path checkpoint = null;
    long keyDeposit = GenesisFoldSeed.MAINNET_KEY_DEPOSIT;
    long poolDeposit = GenesisFoldSeed.MAINNET_POOL_DEPOSIT;
    boolean witnessRule = true;
    for (int i = 0; i < args.length; i++) {
      switch (args[i]) {
        case "--snapshot" -> snapshot = Path.of(args[++i]);
        case "--immutable" -> immutable = Path.of(args[++i]);
        case "--chunks" -> maxChunks = Integer.parseInt(args[++i]);
        case "--network-id" -> networkId = Integer.parseInt(args[++i]);
        case "--expected-utxo" -> expectedUtxo = Integer.parseInt(args[++i]);
        case "--checkpoint" -> checkpoint = Path.of(args[++i]);
        case "--key-deposit" -> keyDeposit = Long.parseLong(args[++i]);
        case "--pool-deposit" -> poolDeposit = Long.parseLong(args[++i]);
        case "--no-witness-rule" -> witnessRule = false;
        default -> throw new IllegalArgumentException("unknown argument: " + args[i]);
      }
    }
    if (snapshot == null || immutable == null) {
      throw new IllegalArgumentException("--snapshot and --immutable are required");
    }
    NativeCrypto.requireLibsodiumEd25519();
    NativeCrypto.installLibsodiumBlake2b();

    MultiEraReplay replay = new MultiEraReplay(keyDeposit, poolDeposit, expectedUtxo, witnessRule);
    replay.timePhases(true);
    System.out.printf(
        "[span] value rule: %s; witness rule: %s%n",
        replay.deposits(), witnessRule ? "on (80-byte slots)" : "off (48-byte slots)");
    byte[] snapshotBlock = seed(replay, snapshot, networkId);

    List<Path> chunks;
    try (Stream<Path> files = Files.list(immutable)) {
      chunks = files.filter(p -> p.getFileName().toString().endsWith(".chunk")).sorted().toList();
    }
    boolean pastSnapshot = false;
    long blocks = 0;
    long foldNanos = 0;
    int folded = 0;
    for (Path chunk : chunks) {
      if (folded >= maxChunks) {
        break;
      }
      List<byte[]> batch = new ArrayList<>();
      for (ImmutableChunk.Block block : ImmutableChunk.blocks(Files.readAllBytes(chunk))) {
        if (pastSnapshot) {
          batch.add(block.raw());
        } else if (Arrays.equals(ChainStore.headerHashOf(block.raw()), snapshotBlock)) {
          pastSnapshot = true;
        }
      }
      if (batch.isEmpty()) {
        continue;
      }
      long t = System.nanoTime();
      replay.applyBlocks(batch);
      foldNanos += System.nanoTime() - t;
      blocks += batch.size();
      folded++;
    }
    if (!pastSnapshot) {
      throw new IllegalStateException("the snapshot's block is not in " + immutable);
    }
    double seconds = foldNanos / 1e9;
    System.out.printf(
        "[span] folded: chunks=%d blocks=%d txs=%d in %.1fs (%.0f blk/s, %.0f tx/s)%n",
        folded,
        blocks,
        replay.txApplied(),
        seconds,
        blocks / seconds,
        replay.txApplied() / seconds);
    System.out.printf("[span] phases (wall ms): %s%n", replay.phaseMillis());
    System.out.printf(
        "[span] utxo: outputs=%d offHeapBytes=%d (%.2f GiB)%n",
        replay.utxoSize(),
        replay.utxoOffHeapBytes(),
        replay.utxoOffHeapBytes() / (double) (1 << 30));
    System.gc();
    Runtime rt = Runtime.getRuntime();
    System.out.printf(
        "[span] heap in use after a collection: %d MiB%n",
        (rt.totalMemory() - rt.freeMemory()) >> 20);
    if (checkpoint != null) {
      timeCheckpoint(replay, checkpoint, expectedUtxo);
    }
    System.out.printf(
        "[span] verdicts: witnessViolations=%d danglingInputs=%d conservationChecked=%d"
            + " conservationViolations=%d missingWitnesses=%d"
            + " invalidUnneededBootstrapWitnesses=%d missingScriptWitnesses=%d%s%n",
        replay.witnessViolations(),
        replay.danglingInputs(),
        replay.conservationChecked(),
        replay.conservationViolations(),
        replay.missingWitnesses(),
        FoldWitnessRule.invalidUnneededBootstrapWitnesses(),
        FoldWitnessRule.missingScriptWitnesses(),
        (replay.danglingInputs() == 0 ? "" : " firstDangling=" + replay.firstDanglingInput())
            + (replay.conservationViolations() == 0
                ? ""
                : " firstValueViolation=" + replay.firstValueViolation())
            + (replay.missingWitnesses() == 0
                ? ""
                : " firstMissingWitness=" + replay.firstMissingWitness()));
    if (replay.witnessViolations() != 0
        || replay.danglingInputs() != 0
        || replay.conservationViolations() != 0
        || replay.missingWitnesses() != 0) {
      System.out.println("[span] FAILED: the fold refuses a block of the real chain");
      System.exit(1);
    }
    System.out.println("[span] OK");
  }

  /** Put the snapshot's outputs into the fold; returns the header hash of the snapshot's block. */
  private static byte[] seed(MultiEraReplay replay, Path snapshot, int networkId)
      throws IOException {
    LedgerSnapshotReader.Limits d = LedgerSnapshotReader.Limits.defaults();
    LedgerSnapshotReader.Limits limits =
        new LedgerSnapshotReader.Limits(
            2L << 30, // a mainnet ledger state is larger than the default bound
            d.maxTableBytes(),
            d.maxOutputs(),
            d.maxMemPackTxOutBytes(),
            d.maxValueCborBytes(),
            d.maxAssetsPerOutput(),
            d.maxDatumBytes(),
            d.maxReferenceScriptBytes());
    long t = System.nanoTime();
    long outputs = 0;
    byte[] hash;
    try (LedgerSnapshotReader reader = LedgerSnapshotReader.open(snapshot, networkId, limits)) {
      if (!(reader.header().frontier() instanceof LedgerSnapshotReader.At at)) {
        throw new IllegalStateException("the snapshot stands at the origin");
      }
      hash = at.hash();
      try (LedgerSnapshotReader.OutputCursor cursor = reader.openOutputs()) {
        while (cursor.hasNext()) {
          LedgerSnapshotReader.Output o = cursor.next();
          replay.seedOutput(
              o.reference().transactionId(), o.reference().index(), o.lovelace(), o.address());
          outputs++;
        }
      }
      System.out.printf(
          "[span] seeded %d outputs of the snapshot at slot %d in %.1fs%n",
          outputs, at.slot(), (System.nanoTime() - t) / 1e9);
    }
    return hash;
  }

  private static void timeCheckpoint(MultiEraReplay replay, Path file, int expectedUtxo) {
    FoldCheckpoint.Tip tip = new FoldCheckpoint.Tip(0, 0, new byte[32]);
    long t = System.nanoTime();
    FoldCheckpoint.write(file, tip, replay);
    double writeSeconds = (System.nanoTime() - t) / 1e9;
    MultiEraReplay loaded =
        new MultiEraReplay(2_000_000L, -1, expectedUtxo, replay.requiresWitnesses());
    t = System.nanoTime();
    boolean whole = FoldCheckpoint.load(file, loaded).isPresent();
    double loadSeconds = (System.nanoTime() - t) / 1e9;
    long bytes;
    try {
      bytes = Files.size(file);
    } catch (IOException e) {
      bytes = -1;
    }
    System.out.printf(
        "[span] checkpoint: outputs=%d bytes=%d write=%.1fs load=%.1fs whole=%s sameCount=%s%n",
        replay.utxoSize(),
        bytes,
        writeSeconds,
        loadSeconds,
        whole,
        loaded.utxoSize() == replay.utxoSize());
  }
}
