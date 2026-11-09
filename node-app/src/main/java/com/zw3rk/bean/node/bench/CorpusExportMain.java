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

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.Optional;

/**
 * Export a fixed {@link BlockCorpus} from a local {@code ImmutableDb} — the blocks a prior {@code
 * make node} run already followed and settled. The corpus is the harness's reproducible input:
 * capture once, replay forever (see {@code lode/plan/sync-measurement-harness.md} §2).
 *
 * <p>Walks the settled store by contiguous block number from {@code --from-block} for {@code
 * --count} blocks (or until the store ends), copying each block's raw bytes verbatim. The corpus's
 * recorded snapshot point — the block the corpus follows from — is the predecessor of the first
 * exported block ({@code --from-block - 1}); pick a {@code --from-block} whose predecessor is in
 * the store so the replay can assert it matches the snapshot it bootstraps from.
 *
 * <pre>{@code
 * gradle :node-app:corpusExport -PcorpusArgs="\
 *   --immutable node-app/db/preview/immutable --out corpus/preview-A \
 *   --from-block 1234001 --count 4096 --network preview"
 * }</pre>
 */
public final class CorpusExportMain {

  private static final System.Logger LOG = System.getLogger(CorpusExportMain.class.getName());

  private CorpusExportMain() {}

  public static void main(String[] args) throws IOException {
    Path immutable = null;
    Path out = null;
    long fromBlock = -1;
    Path fromSnapshot = null;
    long count = -1;
    String network = "unknown";
    String commit = gitCommit();
    CliArgs.requirePairs(args);
    for (int i = 0; i + 1 < args.length; i += 2) {
      switch (args[i]) {
        case "--immutable" -> immutable = Path.of(args[i + 1]);
        case "--out" -> out = Path.of(args[i + 1]);
        case "--from-block" -> fromBlock = Long.parseLong(args[i + 1]);
        case "--from-snapshot" -> fromSnapshot = Path.of(args[i + 1]);
        case "--count" -> count = Long.parseLong(args[i + 1]);
        case "--network" -> network = args[i + 1];
        case "--commit" -> commit = args[i + 1];
        default -> throw new IllegalArgumentException("unknown argument: " + args[i]);
      }
    }
    // --from-snapshot derives --from-block from a bean ledger snapshot directory, so the corpus
    // follows exactly that snapshot (its predecessor = the snapshot's chain point). This is the
    // ergonomic path for a phase-2 / phase-1 is_valid aggregate: bench-replay against the same
    // snapshot the corpus follows (see lode/runbooks/phase2-divergence-forensics.md).
    if (fromSnapshot != null && immutable != null) {
      if (fromBlock >= 0) {
        throw new IllegalArgumentException("pass either --from-block or --from-snapshot, not both");
      }
      fromBlock = resolveFromBlock(immutable, fromSnapshot);
    }
    if (immutable == null || out == null || fromBlock < 0 || count <= 0) {
      LOG.log(
          System.Logger.Level.WARNING,
          "usage: corpusExport --immutable <file> --out <dir>"
              + " (--from-block <n> | --from-snapshot <dir>) --count <m>"
              + " [--network <net>] [--commit <hex>]");
      System.exit(2);
      return;
    }
    long exported =
        run(immutable, out, fromBlock, count, network, commit, LocalDate.now().toString());
    System.out.printf("📼 exported %d block(s) from #%d to %s%n", exported, fromBlock, out);
  }

  /**
   * Export {@code count} blocks starting at block {@code fromBlock} from the {@code ImmutableDb} at
   * {@code immutableFile} into the corpus directory {@code out}. Returns the number of blocks
   * actually written (capped by the end of the store). Pure of {@code System.exit} so it is
   * unit-testable.
   */
  public static long run(
      Path immutableFile,
      Path out,
      long fromBlock,
      long count,
      String network,
      String commit,
      String capturedAt)
      throws IOException {
    try (ImmutableDb db = new ImmutableDb(immutableFile)) {
      ImmutableDb.StoredBlock first =
          db.atNumber(fromBlock)
              .orElseThrow(
                  () ->
                      new IllegalArgumentException(
                          "no block #" + fromBlock + " in " + immutableFile));

      // The corpus follows from the predecessor of its first block. Prefer the real
      // predecessor (slot + hash); if the first block IS the store's baseline, recover the
      // snapshot point hash from that block's prev_hash (its slot is then unknown: -1).
      long snapSlot;
      byte[] snapHash;
      Optional<ImmutableDb.StoredBlock> pred = db.atNumber(fromBlock - 1);
      if (pred.isPresent()) {
        snapSlot = pred.get().slotNo();
        snapHash = pred.get().hash();
      } else {
        snapHash = BlockView.decode(first.body()).header().prevHash();
        snapSlot = -1;
      }

      long[] exported = {0};
      Iterator<BlockCorpus.ExportBlock> blocks =
          new Iterator<>() {
            long n = fromBlock;

            @Override
            public boolean hasNext() {
              return exported[0] < count && db.atNumber(n).isPresent();
            }

            @Override
            public BlockCorpus.ExportBlock next() {
              ImmutableDb.StoredBlock b = db.atNumber(n).orElseThrow(NoSuchElementException::new);
              n++;
              exported[0]++;
              return new BlockCorpus.ExportBlock(b.slotNo(), b.blockNo(), b.hash(), b.body());
            }
          };

      BlockCorpus.export(
          out, new BlockCorpus.ExportMeta(network, snapSlot, snapHash, commit, capturedAt), blocks);
      return exported[0];
    }
  }

  /**
   * The {@code --from-block} that makes a corpus follow the snapshot in {@code snapshotDir}: the
   * block <em>after</em> the snapshot's chain point, so the corpus's recorded predecessor (the
   * snapshot point) matches {@code SnapshotLoader.loadChainPoint} — exactly what {@link
   * ReplayBenchmarkMain} asserts ({@code corpus.snapshotHash() == basePoint.hash()}). Reads the
   * snapshot's {@code state} (a dir or the file itself), decodes the headerState chain point, and
   * looks up that block in the store.
   */
  static long resolveFromBlock(Path immutableFile, Path snapshotDir) throws IOException {
    Path stateFile =
        Files.isDirectory(snapshotDir) ? snapshotDir.resolve("state") : snapshotDir;
    LedgerPoint point = SnapshotLoader.loadChainPoint(Files.readAllBytes(stateFile));
    if (point == null) {
      throw new IllegalArgumentException(
          "snapshot " + snapshotDir + " is at origin (no chain point) — nothing to follow");
    }
    try (ImmutableDb db = new ImmutableDb(immutableFile)) {
      return fromBlockForSnapshot(db, point.hash());
    }
  }

  /**
   * The {@code --from-block} for a corpus that follows the block whose header hash is {@code
   * snapshotPointHash} (i.e. the snapshot's chain point): that block's number + 1. Throws if the
   * point is not in the store (the snapshot was taken on a different store/chain).
   */
  static long fromBlockForSnapshot(ImmutableDb db, byte[] snapshotPointHash) {
    // Common case: the snapshot point IS a stored block (corpus starts at its successor).
    Optional<ImmutableDb.StoredBlock> at = db.get(snapshotPointHash);
    if (at.isPresent()) {
      return at.get().blockNo() + 1;
    }
    // Aligned-bootstrap case: a node that BOOTSTRAPPED from this snapshot and then followed has an
    // immutable whose first block is the snapshot point's SUCCESSOR — the snapshot block itself was
    // never stored (it came from the snapshot, not the chain). The store's first block then has
    // prevHash == the snapshot point; the corpus starts AT that first block (its predecessor is the
    // snapshot). This is exactly the windowed phase-2 differential scenario (HE-C5).
    Optional<ImmutableDb.StoredBlock> first = db.next(null);
    if (first.isPresent()) {
      try {
        byte[] prev = BlockView.decode(first.get().body()).header().prevHash();
        if (java.util.Arrays.equals(prev, snapshotPointHash)) {
          return first.get().blockNo();
        }
      } catch (RuntimeException notDecodable) {
        // A non-block body (e.g. a synthetic test fixture) — fall through to the clear error.
      }
    }
    throw new IllegalArgumentException(
        "snapshot chain point "
            + HexFormat.of().formatHex(snapshotPointHash)
            + " is neither in the ImmutableDb nor its first block's predecessor — export from the"
            + " store the snapshot was taken on");
  }

  /** Best-effort short git commit for provenance; {@code "unknown"} if git is unavailable. */
  private static String gitCommit() {
    try {
      Process p = new ProcessBuilder("git", "rev-parse", "--short", "HEAD").start();
      String out = new String(p.getInputStream().readAllBytes()).trim();
      return p.waitFor() == 0 && !out.isEmpty() ? out : "unknown";
    } catch (IOException | InterruptedException e) {
      if (e instanceof InterruptedException) {
        Thread.currentThread().interrupt();
      }
      return "unknown";
    }
  }
}
