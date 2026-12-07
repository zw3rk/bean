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

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.node.CatchUpParityComposition;
import com.zw3rk.bean.node.NativeCrypto;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * The catch-up parity gate (plan {@code lode/plan/2026-10-07-fast-sync-node-default.md}, section 5,
 * as changed by review R4). Run one driver over the real blocks that follow a snapshot, offline,
 * and write its state digests; then compare two digest files.
 *
 * <pre>
 *   run:      --driver conventional|stage|residue --snapshot DIR --chunks DIR --network NAME
 *             --work DIR --out FILE [--tail N] [--rollback N] [--limit N] [--batch N]
 *             [--fault body@I|kes@I] [--restart-after N] [--no-checks] [--no-settled]
 *             [--no-utxo-scan] [--no-handoff] [--shelley-genesis FILE]
 *   compare:  --compare FILE_A FILE_B     (exit 0 when every compared item is equal)
 * </pre>
 *
 * <p>The node is the production composition ({@link CatchUpParityComposition}), booted from the
 * snapshot with the ledger checkpoint mode on, so the settled bracket, the checkpointer and the
 * pulser sidecar are the node's own. {@code --driver residue} is the retired turbo path, kept only
 * so the gate can be shown to fail on it. Opens no network connection: the peers handed to the boot
 * are never dialed.
 */
public final class CatchUpParityMain {

  private CatchUpParityMain() {}

  public static void main(String[] args) throws Exception {
    if (args.length == 3 && args[0].equals("--compare")) {
      System.exit(compare(Path.of(args[1]), Path.of(args[2])));
      return;
    }
    System.exit(runDriver(args));
  }

  /**
   * Compare two digest files: every difference of the compared items, and every way a stage's
   * handoff checkpoint is missing or differs from the header validator's nonce tuple.
   */
  static int compare(Path a, Path b) throws IOException {
    StateDigest da = StateDigest.read(a);
    StateDigest db = StateDigest.read(b);
    List<String> problems = StateDigest.gate(da, db);
    if (problems.isEmpty()) {
      System.out.println(
          "PARITY OK: " + da.comparable().items().size() + " items equal (" + a + " vs " + b + ")");
      return 0;
    }
    System.out.println("PARITY FAILED: " + problems.size() + " problem(s)");
    problems.forEach(d -> System.out.println("  " + d));
    return 1;
  }

  private static int usage() {
    System.err.println(
          "usage: --driver conventional|stage|residue --snapshot DIR --chunks DIR --network NAME"
              + " --work DIR --out FILE [--tail N] [--rollback N] [--limit N] [--batch N] [--fault"
              + " body@I|kes@I] [--restart-after N] [--no-checks] [--no-settled] [--no-utxo-scan]"
              + " [--shelley-genesis FILE]  |  --compare A B");
    return 2;
  }

  private static int runDriver(String[] args) throws Exception {
    CatchUpParityRun.Driver driver = null;
    Path snapshot = null;
    Path chunks = null;
    Path work = null;
    Path out = null;
    Path genesis = null;
    String network = "mainnet";
    int tail = 1000;
    int rollback = 0;
    int limit = 0;
    int batch = 100;
    int restartAfter = 0;
    boolean checks = true;
    boolean settled = true;
    boolean scan = true;
    boolean handoff = true;
    CatchUpParityRun.Fault fault = CatchUpParityRun.Fault.NONE;
    int faultAt = 0;
    try {
      for (int i = 0; i < args.length; i++) {
        switch (args[i]) {
          case "--driver" ->
              driver = CatchUpParityRun.Driver.valueOf(CliArgs.value(args, ++i).toUpperCase(java.util.Locale.ROOT));
          case "--snapshot" -> snapshot = Path.of(CliArgs.value(args, ++i));
          case "--chunks" -> chunks = Path.of(CliArgs.value(args, ++i));
          case "--work" -> work = Path.of(CliArgs.value(args, ++i));
          case "--out" -> out = Path.of(CliArgs.value(args, ++i));
          case "--network" -> network = CliArgs.value(args, ++i);
          case "--shelley-genesis" -> genesis = Path.of(CliArgs.value(args, ++i));
          case "--tail" -> tail = Integer.parseInt(CliArgs.value(args, ++i));
          case "--rollback" -> rollback = Integer.parseInt(CliArgs.value(args, ++i));
          case "--limit" -> limit = Integer.parseInt(CliArgs.value(args, ++i));
          case "--batch" -> batch = Integer.parseInt(CliArgs.value(args, ++i));
          case "--restart-after" -> restartAfter = Integer.parseInt(CliArgs.value(args, ++i));
          case "--no-checks" -> checks = false;
          case "--no-settled" -> settled = false;
          case "--no-utxo-scan" -> scan = false;
          case "--no-handoff" -> handoff = false;
          case "--fault" -> {
            // AD34: the spec is NAME@INDEX; anything else is a usage error, not an AIOOBE.
            String[] spec = CliArgs.value(args, ++i).split("@");
            if (spec.length != 2) {
              throw new IllegalArgumentException("--fault expects body@I or kes@I, got " + args[i]);
            }
            fault = CatchUpParityRun.Fault.valueOf(spec[0].toUpperCase(java.util.Locale.ROOT));
            faultAt = Integer.parseInt(spec[1]);
          }
          default -> throw new IllegalArgumentException("unknown argument: " + args[i]);
        }
      }
    } catch (IllegalArgumentException e) {
      // AD34: a missing value, a bad number or an unknown name is the usage error (exit 2).
      System.err.println("error: " + e.getMessage());
      return usage();
    }
    if (driver == null || snapshot == null || chunks == null || work == null || out == null) {
      return usage();
    }
    NativeCrypto.requireLibsodiumEd25519();
    NativeCrypto.installLibsodiumBlake2b();
    if (settled) {
      // The settled sigma and governance checkpointer, and with it the pulser sidecar, only exist
      // when the checkpoint mode is on. VERIFY is what the mainnet unit runs.
      System.setProperty("cardano.bean.ledger.checkpoint", "true");
    }
    Path ledgerDir = ledgerDir(snapshot);
    LedgerPoint point =
        SnapshotLoader.loadChainPoint(Files.readAllBytes(ledgerDir.resolve("state")));
    if (point == null) {
      throw new IllegalArgumentException("snapshot has no chain point: " + ledgerDir);
    }
    deleteRecursively(work);
    Path db = Files.createDirectories(work.resolve("db"));
    List<String> boot = new ArrayList<>();
    boot.addAll(
        List.of(
            "--network",
            network,
            "--db-dir",
            db.toString(),
            "--socket",
            db.resolve("node.socket").toString(),
            "--snapshot",
            ledgerDir.toString(),
            "--insecure-snapshot",
            "--peers",
            "127.0.0.1:1,127.0.0.1:2"));
    if (genesis != null) {
      boot.addAll(List.of("--shelley-genesis", genesis.toString()));
    }
    String[] bootArgs = boot.toArray(String[]::new);

    long readStart = System.nanoTime();
    List<byte[]> blocks = ParityBlocks.fromChunks(chunks, point.hash(), limit);
    System.out.printf(
        "parity: %d blocks read from %s in %d ms%n",
        blocks.size(), chunks, (System.nanoTime() - readStart) / 1_000_000L);
    CatchUpParityRun.Plan plan =
        new CatchUpParityRun.Plan(
            driver,
            checks,
            tail,
            rollback,
            batch,
            limit,
            fault,
            faultAt,
            restartAfter,
            settled,
            scan,
            handoff,
            CatchUpParityRun.Stop.NONE);
    CatchUpParityRun.Outcome outcome =
        CatchUpParityRun.run(
            () -> {
              try {
                return CatchUpParityComposition.boot(bootArgs);
              } catch (Exception e) {
                throw new IllegalStateException("boot failed: " + e, e);
              }
            },
            blocks,
            plan,
            EpochSchedule.forNetwork(network));
    outcome.digest().write(out);
    System.out.printf(
        "parity: driver=%s blocks=%d stored=%d refusal=%s time=%d ms out=%s%n",
        driver, outcome.blocks(), outcome.stored(), outcome.refusal(), outcome.millis(), out);
    return 0;
  }

  /** The ledger directory (state + tables) of a snapshot or of an ancillary extract. */
  static Path ledgerDir(Path snapshot) throws IOException {
    if (Files.isRegularFile(snapshot.resolve("state"))
        && Files.isRegularFile(snapshot.resolve("tables"))) {
      return snapshot;
    }
    Path ledger = snapshot.resolve("ledger");
    if (Files.isDirectory(ledger)) {
      try (var children = Files.list(ledger)) {
        // AD35: the extracts are named by timestamp; take the newest, deterministically.
        return children
            .filter(path -> Files.isRegularFile(path.resolve("state")))
            .max(Comparator.comparing(path -> path.getFileName().toString()))
            .orElseThrow(() -> new IllegalArgumentException("no ledger state under " + snapshot));
      }
    }
    throw new IllegalArgumentException("no state+tables under " + snapshot);
  }

  private static void deleteRecursively(Path dir) throws IOException {
    if (!Files.exists(dir)) {
      return;
    }
    try (var paths = Files.walk(dir)) {
      for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
