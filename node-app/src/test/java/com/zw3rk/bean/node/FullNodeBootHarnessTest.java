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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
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
 *   <li>{@code --network leios} — {@link NetworkTarget#resolve} maps the name directly to magic
 *       164 (no {@code --target} spec needed; that flag exists only to override host/port for an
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
 *       dispatch (line ~3441 of {@code FullNodeMain}), and the hook throws before that line runs.
 *       A non-empty list is used (rather than omitting the flag) so the wiring exercises the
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

  /** The from-genesis magic-164 fixture; see {@link Regression_extra_config_genesis_seeds_nothing}. */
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

  @Test
  void bootWiresTheNodeToTheFollowSeam(@TempDir Path dir) throws Exception {
    List<String> configuredPeers = List.of("127.0.0.1:3001");
    String[] args = {
      "--network", "leios",
      "--db-dir", dir.toString(),
      "--socket", dir.resolve("node.socket").toString(),
      "--shelley-genesis", genesisFile(dir).toString(),
      "--leios-wire", "none",
      "--peers", String.join(",", configuredPeers),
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
      "--network", "leios",
      "--db-dir", dir.toString(),
      "--socket", dir.resolve("node.socket").toString(),
      "--shelley-genesis", genesisFile(dir).toString(),
      "--leios-wire", "cip",
      "--peers", String.join(",", configuredPeers),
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
    assertNull(
        probe.blockValidator(),
        "the WP6 arm arms the MEMPOOL only — no snapshot, so no BlockValidator");
    assertNull(
        probe.headerMonitor(), "the WP6 arm arms the MEMPOOL only — no snapshot, so no monitor");
    assertTrue(
        probe.mempool().isFullValidationEnabled(),
        "WP6: from-genesis + a Leios wire must ARM full phase-1 validation (armFromGenesisMempool)"
            + " — a relaxed mempool here would leave the EB producer refusing to forge");
  }
}
