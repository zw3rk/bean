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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The peerless boot harness (w-peerless): a node with no upstream boots with the genesis magic and
 * dials nothing. It drives the <b>real</b> {@link FullNodeMain#run} to the follow seam (the {@link
 * FullNodeBootHarnessTest} StopBoot unwind — every stage wired, the blocking follow not yet
 * started) on a custom {@code --network devnet} label that {@link NetworkTarget#resolve} does not
 * know, in the two peerless shapes:
 *
 * <ul>
 *   <li>explicit {@code --target peerless:<magic>} — the form both shims emit peerless
 *       (cardano-node.sh peerless, bean-bwrap.sh unseeded node0);
 *   <li>no {@code --target} at all — the launcher node0 shape, resolved from the shelley genesis
 *       networkMagic by {@code BootConfigStage} instead of throwing {@code unknown network}.
 * </ul>
 *
 * <p>Reaching the seam proves the whole pre-follow wiring tolerates the magic-only target: the
 * resolve itself (explicit or the genesis-magic fallback), the serve log line, and the
 * closure-source ladder (empty — a null host would NPE its record). The standing EB-layer dial is
 * not exercised here at all: {@code --leios-wire none} keeps the whole demo EB layer unwired
 * (the peerless guard inside {@code startDemoLeiosWire} is never reached). The follow loop's
 * park-until-shutdown branch is not entered (the hook unwinds first); the shell suites pin the
 * emitted argv instead.
 *
 * <p>The recipe mirrors {@link FullNodeBootHarnessTest}: the magic-164 resource fixture
 * (major 11, Conway-born, rewritten to magic 42 on write) with the W41 dijkstra sibling beside
 * it, {@code --leios --leios-wire none}, {@code --db-dir}/{@code --socket} under {@code
 * @TempDir}, no {@code --peers}, no {@code --producer}.
 */
final class PeerlessBootHarnessTest {

  /** The from-genesis fixture (major 11; resource magic 164, rewritten to 42 on write). */
  private static byte[] genesisBytes() throws Exception {
    try (InputStream in =
        PeerlessBootHarnessTest.class.getResourceAsStream(
            "/genesis/leios-164-shelley-genesis.json")) {
      if (in == null) {
        throw new IllegalStateException("genesis fixture not found");
      }
      return in.readAllBytes();
    }
  }

  /**
   * The fixture written out with a rewritten magic, with the dijkstra sibling a --leios boot
   * requires. The resource carries magic 164 (the leios devnet); the copy uses 42 so the
   * magic-42 assertion below proves the peerless target took its magic from the genesis file
   * rather than any named-network default.
   */
  private static Path genesisFile(Path dir) throws Exception {
    Path file = dir.resolve("shelley-genesis.json");
    String rewritten =
        new String(genesisBytes(), java.nio.charset.StandardCharsets.UTF_8)
            .replace("\"networkMagic\": 164", "\"networkMagic\": 42");
    if (rewritten.contains("\"networkMagic\": 164")) {
      throw new IllegalStateException("fixture magic rewrite missed its anchor");
    }
    Files.writeString(file, rewritten, java.nio.charset.StandardCharsets.UTF_8);
    W36LeiosSibling.writeBeside(file);
    return file;
  }

  /** Thrown by the test hook at the follow seam to unwind before anything is dialed. */
  private static final class StopBoot extends RuntimeException {}

  /** Drive the real boot to the follow seam and return the captured {@link BootProbe}. */
  private static BootProbe bootToSeam(String[] args) {
    BootProbe[] box = new BootProbe[1];
    BootHooks hook =
        probe -> {
          box[0] = probe;
          throw new StopBoot(); // unwind before the follow dispatch can dial anything
        };
    assertThrows(StopBoot.class, () -> FullNodeMain.run(args, hook));
    assertNotNull(box[0], "the hook must observe a BootProbe before run() unwinds");
    return box[0];
  }

  /** The peerless argv on a custom label: no --peers, devnet resolves via the target/genesis. */
  private static String[] peerlessArgs(Path dir, Path genesis, boolean explicitTarget) {
    java.util.List<String> args = new java.util.ArrayList<>();
    args.add("--network");
    args.add("devnet");
    args.add("--db-dir");
    args.add(dir.toString());
    args.add("--socket");
    args.add(dir.resolve("node.socket").toString());
    args.add("--shelley-genesis");
    args.add(genesis.toString());
    args.add("--leios");
    args.add("--leios-wire");
    args.add("none");
    if (explicitTarget) {
      args.add("--target");
      args.add("peerless:42");
    }
    return args.toArray(new String[0]);
  }

  private static void assertPeerlessSeam(BootProbe probe) {
    assertNotNull(probe.chainDb(), "the chain store must be opened by the follow seam");
    assertNotNull(probe.mempool(), "the mempool must be constructed by the follow seam");
    assertNotNull(
        probe.ledgerStateTracker(),
        "the from-genesis path seeds σ/rewards via GenesisStakeDistribution");
    assertNotNull(
        probe.snapshotUtxo(),
        "a from-genesis boot (--shelley-genesis, no --snapshot) always wires the live UTxO"
            + " overlay from initialFunds");
    assertTrue(
        probe.peers().isEmpty(), "peerless means no --peers: the follow set must stay empty");
    assertNotNull(probe.target(), "the resolved network target must be captured at the seam");
    assertTrue(
        probe.target().isPeerless(),
        "no --target on a custom label resolves to a magic-only target with no upstream to dial");
    assertEquals(
        42L,
        probe.target().magic(),
        "the peerless magic is the rewritten shelley genesis networkMagic (42), not a default");
    assertFalse(probe.producerMode(), "no --producer flag was given");
  }

  @Test
  void explicitPeerlessTargetBootsToTheSeam(@TempDir Path dir) throws Exception {
    BootProbe probe = bootToSeam(peerlessArgs(dir, genesisFile(dir), true));
    assertPeerlessSeam(probe);
  }

  @Test
  void node0ShapeWithoutTargetFallsBackToGenesisMagic(@TempDir Path dir) throws Exception {
    // The launcher node0 shape: --network devnet with NO --target. Before w-peerless this threw
    // IllegalArgumentException("unknown network: devnet") in BootConfigStage.resolve; now the
    // shelley genesis networkMagic (rewritten 164 -> 42) supplies the magic-only target.
    BootProbe probe = bootToSeam(peerlessArgs(dir, genesisFile(dir), false));
    assertPeerlessSeam(probe);
    assertEquals(
        java.util.List.of(),
        probe.peers(),
        "no --peers and no --target: nothing to follow, nothing to dial");
  }
}
