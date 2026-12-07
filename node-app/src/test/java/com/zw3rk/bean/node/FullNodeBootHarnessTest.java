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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The deterministic boot harness for {@link FullNodeMain#run}.
 *
 * <p>{@link FullNodeMain#run} is the extracted boot body {@code main()} delegates to; {@link
 * BootHooks#onWired} fires exactly once, at the "follow seam" — every component wired, the
 * (blocking, network) follow loop <b>not yet started</b> — with a {@link BootProbe} snapshot of
 * what was built. A hook that captures the probe and throws unwinds out of {@code run}'s
 * try-with-resources (closing every opened resource, exactly as a real shutdown would) before any
 * peer is dialed. This test drives the <b>real</b> boot sequence to that seam and asserts the wired
 * components — no real outbound sockets, no snapshot download, no network. It is the regression
 * harness for future carves of {@code main()}/{@code run()}: extending {@link BootProbe} (a
 * distinct type per field, so a transposition at the construction site is a compile error) lets a
 * refactor be verified behaviour-preserving by re-running this test.
 *
 * <p><b>The boot recipe.</b> The simplest config that reaches the seam is the snapshot-less
 * from-genesis path on the magic-164 Leios devnet:
 *
 * <ul>
 *   <li>{@code --network leios} — {@link NetworkTarget#resolve} maps the name directly to magic 164
 *       (no {@code --target} spec needed; that flag exists only to override host/port for an
 *       arbitrary relay, and the magic table already knows "leios").
 *   <li>{@code --shelley-genesis <fixture>} — the re-pinned magic-164 genesis fixture (same file
 *       {@link Regression_extra_config_genesis_seeds_nothing} uses), copied byte-for-byte into the
 *       temp dir. With no {@code --snapshot}, {@code run()} takes the from-genesis branch: {@code
 *       StorageWiring.buildLiveUtxo} seeds the live UTxO overlay from {@code initialFunds}, and
 *       {@code buildLedgerStateTracker} seeds σ/rewards from the staking block via {@code
 *       GenesisStakeDistribution} — both proven non-throwing over this exact fixture by the
 *       regression above.
 *   <li>{@code --leios-wire none} — the conservative "RB-forging-only" wire profile. It keeps the
 *       from-genesis boot to its smallest reliable surface: with any other profile {@code run()}
 *       also constructs the EB tx sidecar, Gate B's {@code EbFoldingBlockSink}s and the demo/CIP EB
 *       observers — all traced safe-to-construct here too, but not needed to reach the seam, so
 *       leaving them out narrows what this harness has to keep working.
 *   <li>{@code --db-dir}/{@code --socket} under {@code @TempDir} — an isolated, disposable node
 *       state directory; {@code --socket} is written explicitly even though {@code run()} would
 *       default it to {@code <db-dir>/node.socket}, so the harness does not depend on that default.
 *   <li>{@code --peers 127.0.0.1:3001} — a placeholder that is <b>never dialed</b>: {@code run()}
 *       invokes {@code hooks.onWired(...)} strictly before the {@code if (!peers.isEmpty())} follow
 *       dispatch (line ~3441 of {@code FullNodeMain}), and the hook throws before that line runs. A
 *       non-empty list is used (rather than omitting the flag) so the wiring exercises the
 *       peers-configured branches (e.g. {@code LiveEpochNonce} construction) and so {@link
 *       BootProbe#peers()} asserts something more meaningful than an empty list.
 *   <li>No {@code --producer}, {@code --relay}, {@code --relay-health}, {@code --ledger-peers},
 *       {@code --listen}, or {@code --metrics-port} — each of those gates a construction or a
 *       background thread that either needs real infrastructure (a relay to dial, a listener port)
 *       or is simply irrelevant to reaching the seam; omitting them keeps every one of those
 *       branches a no-op, per {@code NodeConfig}'s documented defaults.
 * </ul>
 */
final class FullNodeBootHarnessTest {

  /**
   * The from-genesis magic-164 fixture; see {@link Regression_extra_config_genesis_seeds_nothing}.
   */
  private static byte[] genesisBytes() throws Exception {
    try (InputStream in =
        FullNodeBootHarnessTest.class.getResourceAsStream(
            "/genesis/leios-164-shelley-genesis.json")) {
      if (in == null) {
        throw new IllegalStateException("genesis fixture not found");
      }
      return in.readAllBytes();
    }
  }

  /** The fixture written out verbatim, so the node reads the same bytes it would in production. */
  private static Path genesisFile(Path dir) throws Exception {
    Path file = dir.resolve("shelley-genesis.json");
    Files.write(file, genesisBytes());
    W36LeiosSibling.writeBeside(file);
    return file;
  }

  /**
   * Thrown by the test's {@link BootHooks} the instant it observes the wired {@link BootProbe}, to
   * unwind {@link FullNodeMain#run} out of its try-with-resources before the follow dispatch dials
   * anything. A dedicated type (rather than a generic {@link RuntimeException}) so {@link
   * org.junit.jupiter.api.Assertions#assertThrows} cannot mistake a genuine boot failure for the
   * intended unwind.
   */
  private static final class StopBoot extends RuntimeException {}

  /**
   * Drive the real boot to the follow seam and return the captured {@link BootProbe} (the StopBoot
   * unwind pattern the tests above use inline) — shared by the double-boot test, which boots twice.
   */
  private static BootProbe bootToSeam(String[] args) {
    BootProbe[] box = new BootProbe[1];
    BootHooks hook =
        probe -> {
          box[0] = probe;
          throw new StopBoot(); // unwind before the follow dispatch can dial `peers`
        };
    assertThrows(StopBoot.class, () -> FullNodeMain.run(args, hook));
    assertNotNull(box[0], "the hook must observe a BootProbe before run() unwinds");
    return box[0];
  }

  @Test
  void egressIsInstalledBeforeStorageAndClosedOnBootAbort(@TempDir Path dir) throws Exception {
    String property = com.zw3rk.bean.node.egress.EgressSettings.BUDGET_PROPERTY;
    String previous = System.getProperty(property);
    System.setProperty(property, "10");
    try {
      String[] args = {
        "--network", "leios",
        "--db-dir", dir.toString(),
        "--socket", dir.resolve("node.socket").toString(),
        "--shelley-genesis", genesisFile(dir).toString(),
        "--leios", "--leios-wire", "none"
      };
      BootHooks hooks =
          new BootHooks() {
            @Override
            public void onWired(BootProbe probe) {
              throw new AssertionError("must stop before storage");
            }

            @Override
            public void onStage(String stage) {
              if (stage.equals("storage")) {
                assertNotNull(
                    com.zw3rk.bean.node.egress.EgressWiring.installedFresh(),
                    "relay clients started by storage must see the egress policy");
                throw new StopBoot();
              }
            }
          };
      assertThrows(StopBoot.class, () -> FullNodeMain.run(args, hooks));
      assertNull(com.zw3rk.bean.node.egress.EgressWiring.installedFresh());
    } finally {
      if (previous == null) {
        System.clearProperty(property);
      } else {
        System.setProperty(property, previous);
      }
    }
  }

  @Test
  void bootWiresTheNodeToTheFollowSeam(@TempDir Path dir) throws Exception {
    List<String> configuredPeers = List.of("127.0.0.1:3001");
    String[] args = {
      "--network",
      "leios",
      "--db-dir",
      dir.toString(),
      "--socket",
      dir.resolve("node.socket").toString(),
      "--shelley-genesis",
      genesisFile(dir).toString(),
      "--leios",
      "--leios-wire",
      "none",
      "--peers",
      String.join(",", configuredPeers),
    };

    BootProbe[] box = new BootProbe[1];
    BootHooks hook =
        probe -> {
          box[0] = probe;
          throw new StopBoot(); // unwind before the follow dispatch can dial `peers`
        };

    assertThrows(StopBoot.class, () -> FullNodeMain.run(args, hook));

    BootProbe probe = box[0];
    assertNotNull(probe, "the hook must observe a BootProbe before run() unwinds");
    assertNotNull(probe.chainDb(), "the chain store must be opened by the follow seam");
    assertNotNull(probe.mempool(), "the mempool must be constructed by the follow seam");
    assertNotNull(
        probe.ledgerStateTracker(),
        "the from-genesis path seeds σ/rewards via GenesisStakeDistribution — a seeding failure"
            + " here is thrown, not swallowed (see FullNodeMain.buildLedgerStateTracker)");
    assertNotNull(
        probe.snapshotUtxo(),
        "a from-genesis boot (--shelley-genesis, no --snapshot) always wires the live UTxO"
            + " overlay from initialFunds — null would mean StorageWiring silently dropped it");
    assertEquals(
        configuredPeers,
        probe.peers(),
        "with --ledger-peers unset (target 0) the configured --peers list is never reassigned to"
            + " a governor sample, so it survives to the seam unchanged");
    assertFalse(probe.producerMode(), "no --producer flag was given");
    // On the from-genesis path (no --snapshot ⇒ snapshotStateBytes == null) the validators block
    // in run() is skipped entirely — its guard is `snapshotStateBytes != null && ...` — so both
    // validators must be null here. The snapshot-path twin (FullNodeSnapshotBootHarnessTest)
    // asserts the non-null half; together they pin the guard from both sides.
    assertNull(
        probe.blockValidator(),
        "snapshotStateBytes == null skips the validators block — no BlockValidator from genesis");
    assertNull(
        probe.headerMonitor(),
        "snapshotStateBytes == null skips the validators block — no HeaderMonitor from genesis");
    assertFalse(
        probe.mempool().isFullValidationEnabled(),
        "--leios-wire none + no --snapshot arms NEITHER full-validation path — the mempool stays"
            + " relaxed (witnesses only) at the seam");
  }

  /**
   * The WP6 arm — the LIVE musashi producer's config shape (from-genesis + a Leios wire): with
   * {@code --leios-wire cip} (the production default) and no {@code --snapshot}, run() takes the
   * {@code else if} arm and calls {@code armFromGenesisMempool}, promoting the mempool to full
   * Conway phase-1 validation over the genesis-seeded live UTxO view. The validators block still
   * does not run (no snapshot), so both validators stay null — this pins the arm SELECTION and its
   * observable effect from a third angle, alongside the none-wire test above and the snapshot twin.
   */
  @Test
  void fromGenesisLeiosWireArmsFullValidationAtTheSeam(@TempDir Path dir) throws Exception {
    List<String> configuredPeers = List.of("127.0.0.1:3001");
    String[] args = {
      "--network",
      "leios",
      "--db-dir",
      dir.toString(),
      "--socket",
      dir.resolve("node.socket").toString(),
      "--shelley-genesis",
      genesisFile(dir).toString(),
      "--leios",
      "--leios-wire",
      "cip",
      "--peers",
      String.join(",", configuredPeers),
    };

    BootProbe[] box = new BootProbe[1];
    BootHooks hook =
        probe -> {
          box[0] = probe;
          throw new StopBoot();
        };

    assertThrows(StopBoot.class, () -> FullNodeMain.run(args, hook));

    BootProbe probe = box[0];
    assertNotNull(probe, "the hook must observe a BootProbe before run() unwinds");
    assertNotNull(probe.ledgerStateTracker(), "the from-genesis σ/reward seed must still succeed");
    assertNotNull(probe.snapshotUtxo(), "the genesis-seeded live UTxO overlay must be wired");
    // B5 (2026-11-10): a from-genesis boot now builds a MONITOR BlockValidator from B1; it counts,
    // never refuses, and never feeds the forge (ProductionStage.forgeRulesSource).
    assertNotNull(probe.blockValidator(), "B5: the from-genesis boot builds a MONITOR validator");
    assertFalse(
        probe.blockValidator().enforcing(), "B5: the from-genesis validator is MONITOR only");
    // I3: the WP6 arm wires the single-peer header monitor from the same from-genesis seed the
    // multi-peer validators take — MONITOR, like the block validator beside it.
    assertNotNull(
        probe.headerMonitor(),
        "I3: the from-genesis boot wires a header monitor — no longer OFF (not wired)");
    assertFalse(
        probe.headerMonitor().enforcing(),
        "I3: the from-genesis header monitor is MONITOR only without --enforce-from-genesis");
    assertTrue(
        probe.mempool().isFullValidationEnabled(),
        "WP6: from-genesis + a Leios wire must ARM full phase-1 validation (armFromGenesisMempool)"
            + " — a relaxed mempool here would leave the EB producer refusing to forge");
  }

  /**
   * The sigma-8b conway-genesis arm: a sibling {@code conway-genesis.json} (the musashi/upstream
   * convention — NEXT TO the shelley genesis) carrying a {@code govActionLifetime} must be parsed
   * by {@code FullNodeMain.loadGenesisGovActionLifetime} and seeded into the from-genesis ledger
   * ({@code LedgerState.seedGovActionLifetime}, via {@code buildLedgerStateTracker}'s genesis
   * bootstrap), arming proposal-deposit tracking from genesis. Every other arm in this harness
   * boots WITHOUT the sibling file (absent → unseeded, the prior behaviour), so before this test
   * the parse arm had no execution coverage at all. The fixture shape is the parse contract: a JSON
   * object whose top-level {@code "govActionLifetime"} is a Number (the real musashi conway-genesis
   * carries more keys; only this one is read).
   */
  @Test
  void conwayGenesisSiblingSeedsGovActionLifetime(@TempDir Path dir) throws Exception {
    Path shelley = genesisFile(dir);
    Files.writeString(shelley.resolveSibling("conway-genesis.json"), "{\"govActionLifetime\": 30}");
    String[] args = {
      "--network",
      "leios",
      "--db-dir",
      dir.toString(),
      "--socket",
      dir.resolve("node.socket").toString(),
      "--shelley-genesis",
      shelley.toString(),
      "--leios-wire",
      "none",
      "--peers",
      "127.0.0.1:3001",
    };

    BootProbe probe = bootToSeam(args);
    assertNotNull(
        probe.ledgerStateTracker(),
        "the from-genesis σ/reward seed must still succeed with the conway sibling present");
    assertEquals(
        30L,
        probe.ledgerStateTracker().ledgerState().govActionLifetime(),
        "the sibling conway-genesis.json's govActionLifetime must be parsed"
            + " (loadGenesisGovActionLifetime) and seeded into the from-genesis LedgerState —"
            + " -1 here would mean the parse arm silently regressed to the unseeded default");
  }

  /**
   * The <b>double-boot (resume-path)</b> arm: boot #1 is the exact none-wire from-genesis recipe
   * above; boot #2 runs over the SAME {@code --db-dir}, so run()'s snapshot-less overlay
   * reconciliation block — gated on {@code snapshotUtxo != null && basePoint == null &&
   * overlayResumed} (the {@link GenesisOverlayResume#decide} wiring) — actually EXECUTES. A
   * single-boot test can never reach it: a fresh {@code @TempDir} has no persisted overlay
   * checkpoint, so {@code overlayResumed} stays false.
   *
   * <p><b>What boot #1 leaves behind, and what the test adds.</b> The StopBoot unwind closes only
   * run()'s try-with-resources members (the N2C localClient — which unlinks its socket, so boot #2
   * can rebind the same path); ChainDb and the off-heap UTxO stores are closed by the
   * JVM-shutdown-hook steps, which never run mid-JVM. Nothing at the seam has written the overlay's
   * point file either ({@code utxo-overlay-lsm-point} is written only by {@code
   * SnapshotUtxoLsm.checkpoint}, reached via persist/persistUpTo/reset). So the test fabricates
   * what a live follow + clean shutdown would leave: {@code setLivePoint} (the adoptHandle-mode
   * production API) advances the overlay to a non-genesis point NO chain store holds, and {@code
   * persist()} — the unbounded shutdown checkpoint: fold + flush + point-file write — persists it.
   * (The bounded {@code persistUpTo} would no-op here: the harness chain store has no durable tip.)
   * The empty-memtable flush still advances the LSM manifest's highestFlushedSlot to the fabricated
   * slot, so boot #2's {@code loadCheckpoint} consistency guard (checkpoint slot ==
   * highestFlushedSlot) ACCEPTS the checkpoint rather than self-healing it away.
   *
   * <p><b>The between-boots close, in production order.</b> The LSM overlay holds a single-writer
   * directory lock for its lifetime (LsmUtxoStore LOCK, RCA a09faa6f), released in production only
   * at process exit — a second boot in the SAME JVM refuses to open while it is held. {@link
   * BootProbe#stores()} is the production close unit: {@code Stores.close()} releases the overlay
   * (and its lock) BEFORE unmapping the raw base; the chain db closes last, mirroring the
   * shutdown-hook step order. Boot #1's JVM-exit hook will later re-close these — harmless, since
   * {@code runIsolatedShutdownSteps} isolates per-step failures by design.
   *
   * <p><b>What pins the branch.</b> Boot #2 reopens the overlay ({@code overlayResumed} true) at
   * the fabricated checkpoint; the chain store is EMPTY (boot #1 never followed a block), so {@code
   * GenesisOverlayResume.decide(checkpoint, empty tip, onChain=false)} is the genuine-divergence
   * outcome RESET_TO_GENESIS, whose two observable effects the seam pins: (a) {@code
   * currentPoint()} back at the genesis point {@code (0, 32 zero bytes)} — a skipped or regressed
   * branch would leave the seam at the fabricated slot, because loadCheckpoint had already resumed
   * there; and (b) the point file REWRITTEN at genesis by {@code reset()}'s checkpoint — which
   * separates the reset from the constructor's fail-closed self-heal ({@code
   * discardOverlayAfterInvalidCheckpoint} DELETES the file) and from a fresh re-create ({@code
   * SnapshotUtxoStores} removes the checkpoint before creating a fresh overlay).
   */
  @Test
  void fromGenesisSecondBootResumesTheOverlay(@TempDir Path dir) throws Exception {
    String[] args = {
      "--network",
      "leios",
      "--db-dir",
      dir.toString(),
      "--socket",
      dir.resolve("node.socket").toString(),
      "--shelley-genesis",
      genesisFile(dir).toString(),
      "--leios-wire",
      "none",
      "--peers",
      "127.0.0.1:3001",
    };

    // Boot #1: the proven none-wire from-genesis boot, to the seam.
    BootProbe first = bootToSeam(args);
    assertNotNull(first.stores(), "the probe must carry the off-heap store pair");
    assertSame(
        first.snapshotUtxo(),
        first.stores().snapshotUtxo(),
        "stores() must be the SAME pair the probe's overlay came from (wiring pin)");
    assertTrue(
        first.snapshotUtxo() instanceof SnapshotUtxoLsm,
        "the from-genesis live UTxO is the durable LSM overlay (ADR-0022)");
    SnapshotUtxoLsm overlay = (SnapshotUtxoLsm) first.snapshotUtxo();
    assertEquals(
        0,
        overlay.currentPoint().slot(),
        "boot #1's fresh overlay sits at the genesis point — the double-boot premise");

    // Fabricate the persisted residue of a follow the chain store then lost: a non-genesis
    // checkpoint over an (empty) store — GenesisOverlayResume's genuine-divergence shape.
    byte[] fabricatedHash = new byte[32];
    Arrays.fill(fabricatedHash, (byte) 0x11);
    LedgerPoint fabricated = new LedgerPoint(4_242, fabricatedHash);
    overlay.setLivePoint(fabricated);
    overlay.persist();
    Path pointFile = dir.resolve("utxo-overlay-lsm-point");
    assertTrue(
        Files.isRegularFile(pointFile),
        "persist() must write the durable overlay checkpoint boot #2 resumes from");

    // Close boot #1's stores in production order: LSM overlay (+ its single-writer lock) before
    // the raw base (Stores.close), then the chain db last (the shutdown-hook step order).
    first.stores().close();
    first.chainDb().close();

    // Boot #2: same args, same --db-dir — the resume path.
    BootProbe second = bootToSeam(args);
    assertNotSame(
        first.snapshotUtxo(), second.snapshotUtxo(), "boot #2 must build its own overlay");
    assertNotNull(
        second.ledgerStateTracker(), "the second boot must still seed σ/rewards from genesis");
    assertNotNull(second.blockValidator(), "B5: the second boot builds the MONITOR validator too");
    assertFalse(second.blockValidator().enforcing(), "B5: still MONITOR only on the second boot");
    assertNotNull(
        second.headerMonitor(), "I3: the second boot wires the from-genesis header monitor too");
    assertFalse(
        second.headerMonitor().enforcing(), "I3: still MONITOR only on the second boot");
    LedgerPoint at = second.snapshotUtxo().currentPoint();
    assertNotNull(at, "the reconciled overlay must expose its point at the seam");
    assertEquals(
        0,
        at.slot(),
        "RESET_TO_GENESIS must have run: the reopened overlay resumed at the fabricated slot 4242"
            + " (loadCheckpoint accepted the consistent checkpoint), so only the reconciliation"
            + " block's reset(LedgerPoint.GENESIS) can put the seam back at slot 0");
    assertArrayEquals(
        new byte[32],
        at.hash(),
        "the reset returns the overlay to LedgerPoint.GENESIS (zero hash)");
    assertTrue(
        Files.isRegularFile(pointFile),
        "reset() REWRITES the checkpoint at genesis — an absent file would mean the fail-closed"
            + " loadCheckpoint self-heal (or a fresh re-create) ran instead of the"
            + " GenesisOverlayResume reset branch");

    // Hygiene: close boot #2's stores too (same production order), so the JVM-exit hooks and the
    // @TempDir sweep meet already-closed stores.
    second.stores().close();
    second.chainDb().close();
  }
}
