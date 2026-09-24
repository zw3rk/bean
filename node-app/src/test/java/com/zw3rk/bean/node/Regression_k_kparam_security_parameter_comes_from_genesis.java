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

import com.zw3rk.bean.storage.ChainDb;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for <b>K-KPARAM</b> (2026-09-21 full-codebase adversarial review): the Ouroboros
 * security parameter k was a compile-time {@code 2160} on every network.
 *
 * <p>{@code ChainDb.rollbackDepthExceedsK} is the <em>only</em> structural enforcement of the
 * common-prefix bound, and {@code MultiPeerFollower}'s BAN-vs-re-anchor decision and each candidate
 * fragment's window derive from the same number. magic-164 declares {@code securityParam: 108} and
 * Preview declares {@code 432}, so bean accepted (and destructively re-folded) reorgs 20× / 5×
 * deeper than the protocol permits, and never banned a peer offering one. Mainnet and Preprod
 * coincide at 2160, which is why it never surfaced.
 *
 * <p>The boot must take k from the network it is actually on: the {@code shelley-genesis.json} when
 * one is supplied, the published constant for a public Cardano magic otherwise, and <b>nothing at
 * all</b> — a refused boot — for any other magic with no genesis, because on such a network there
 * is no honest default to fall back to.
 *
 * <p>Each arm drives the <b>real</b> boot ({@link FullNodeMain#run}) to the follow seam, exactly as
 * {@link FullNodeBootHarnessTest} documents, and inspects the committed store that boot actually
 * opened. The rollback arm runs <em>inside</em> the hook, while the store is still open.
 */
final class Regression_k_kparam_security_parameter_comes_from_genesis {

  /** magic-164's genesis declares {@code securityParam: 108}. */
  private static final int MAGIC_164_K = 108;

  /** Preview's published genesis declares {@code securityParam: 432}. */
  private static final int PREVIEW_K = 432;

  /** Mainnet and Preprod both declare {@code securityParam: 2160}. */
  private static final int MAINNET_K = 2160;

  /** Unwinds {@link FullNodeMain#run} at the follow seam, before any peer is dialed. */
  private static final class StopBoot extends RuntimeException {}

  private static byte[] genesisBytes(String resource) throws Exception {
    try (InputStream in =
        Regression_k_kparam_security_parameter_comes_from_genesis.class.getResourceAsStream(
            resource)) {
      if (in == null) {
        throw new IllegalStateException("genesis fixture not found: " + resource);
      }
      return in.readAllBytes();
    }
  }

  private static Path writeGenesis(Path dir, String resource) throws Exception {
    Path file = dir.resolve("shelley-genesis.json");
    Files.write(file, genesisBytes(resource));
    return file;
  }

  /** Drive the real boot to the seam, run {@code atSeam} while everything is open, then unwind. */
  private static BootProbe bootToSeam(String[] args, Consumer<BootProbe> atSeam) {
    BootProbe[] box = new BootProbe[1];
    BootHooks hook =
        probe -> {
          box[0] = probe;
          atSeam.accept(probe);
          throw new StopBoot();
        };
    assertThrows(StopBoot.class, () -> FullNodeMain.run(args, hook));
    assertNotNull(box[0], "the hook must observe a BootProbe before run() unwinds");
    return box[0];
  }

  private static BootProbe bootToSeam(String[] args) {
    return bootToSeam(args, probe -> {});
  }

  /** The magic-164 from-genesis recipe {@link FullNodeBootHarnessTest} documents. */
  private static String[] magic164Args(Path dir) throws Exception {
    return new String[] {
      "--network", "leios",
      "--db-dir", dir.toString(),
      "--socket", dir.resolve("node.socket").toString(),
      "--shelley-genesis", writeGenesis(dir, "/genesis/leios-164-shelley-genesis.json").toString(),
      "--leios-wire", "none",
      "--peers", "127.0.0.1:3001",
    };
  }

  /** A deterministic 32-byte hash for block {@code n} (distinct per block). */
  private static byte[] hash32(int n) {
    byte[] b = new byte[32];
    b[0] = (byte) (n & 0xFF);
    b[1] = (byte) ((n >>> 8) & 0xFF);
    b[31] = (byte) 0xAB;
    return b;
  }

  /** An opaque synthetic block; the store's depth guard never looks inside the bytes. */
  private static ChainDb.Block block(int n) {
    return new ChainDb.Block(
        n,
        100L * n,
        hash32(n),
        n == 0 ? new byte[0] : hash32(n - 1),
        new byte[] {(byte) n},
        new byte[] {0x02});
  }

  /**
   * (−) The store the magic-164 boot opens must carry that network's k, not mainnet's. Red before
   * the fix: {@code expected: <108> but was: <2160>}.
   */
  @Test
  void magic164BootBoundsTheCommittedStoreAtTheGenesisK(@TempDir Path dir) throws Exception {
    BootProbe probe = bootToSeam(magic164Args(dir));
    assertEquals(
        MAGIC_164_K,
        probe.chainDb().maxRollbackDepth(),
        "magic-164's shelley-genesis declares securityParam 108 — the committed store must be"
            + " bounded by it, not by the compiled mainnet 2160 (K-KPARAM)");
  }

  /**
   * (−) The mechanism itself: on magic-164 a 200-deep rollback is deeper than the protocol permits
   * and the committed store must refuse it, leaving the settled chain intact. Red before the fix:
   * with k compiled to 2160 the roll is ACCEPTED and truncates 200 blocks of history.
   *
   * <p>A 50-deep roll on the same store still succeeds, so this pins the depth guard rather than a
   * blanket refusal.
   */
  @Test
  void aTwoHundredDeepRollbackIsRefusedOnMagic164(@TempDir Path dir) throws Exception {
    bootToSeam(
        magic164Args(dir),
        probe -> {
          ChainDb db = probe.chainDb();
          for (int n = 0; n <= 200; n++) {
            assertTrue(db.addBlock(block(n)), "synthetic block " + n + " links and is stored");
          }
          assertEquals(200, db.tip().orElseThrow().blockNo(), "tip is block 200 before any roll");

          assertFalse(
              db.rollbackTo(hash32(0)),
              "a 200-deep rollback exceeds magic-164's k=108 — the common-prefix bound must refuse"
                  + " it (K-KPARAM: with k compiled to 2160 bean accepted it)");
          assertEquals(
              200,
              db.tip().orElseThrow().blockNo(),
              "the settled chain is left byte-intact by the refused deep roll");

          assertTrue(
              db.rollbackTo(hash32(150)),
              "a 50-deep roll is within k=108 and must still succeed — the guard is depth-based,"
                  + " not a blanket refusal");
          assertEquals(150, db.tip().orElseThrow().blockNo(), "rolled back to the shallow point");
        });
  }

  /**
   * (−) Preview's published k is 432, and a Preview node is routinely booted from a Mithril
   * snapshot with no {@code --shelley-genesis}. Red before the fix: {@code expected: <432> but
   * was: <2160>}.
   */
  @Test
  void previewBootWithoutAGenesisUsesPreviewsPublishedK(@TempDir Path dir) throws Exception {
    Path snap = SnapshotBootFixture.writeSnapshotDir(dir);
    String[] args = {
      "--network", "preview",
      "--db-dir", dir.toString(),
      "--socket", dir.resolve("node.socket").toString(),
      "--snapshot", snap.toString(),
      "--insecure-snapshot",
      "--peers", "127.0.0.1:3001",
    };
    BootProbe probe = bootToSeam(args);
    assertEquals(
        PREVIEW_K,
        probe.chainDb().maxRollbackDepth(),
        "Preview's published shelley-genesis declares securityParam 432 (K-KPARAM)");
  }

  /**
   * (+) The no-regression arm. Preprod and mainnet both declare 2160, so every 2160 network must
   * keep the exact bound it had before this change — with a genesis and without one.
   */
  @Test
  void the2160NetworksAreUnchanged(@TempDir Path dir) throws Exception {
    Path preprodDir = Files.createDirectories(dir.resolve("preprod"));
    String[] preprod = {
      "--network", "preprod",
      "--db-dir", preprodDir.toString(),
      "--socket", preprodDir.resolve("node.socket").toString(),
      "--leios-wire", "none",
      "--peers", "127.0.0.1:3001",
    };
    assertEquals(
        MAINNET_K,
        bootToSeam(preprod).chainDb().maxRollbackDepth(),
        "preprod's k is 2160 — byte-identical to the compiled constant this change removes");

    Path mainnetDir = Files.createDirectories(dir.resolve("mainnet"));
    String[] mainnet = {
      "--network", "mainnet",
      "--db-dir", mainnetDir.toString(),
      "--socket", mainnetDir.resolve("node.socket").toString(),
      "--leios-wire", "none",
      "--peers", "127.0.0.1:3001",
    };
    assertEquals(
        MAINNET_K,
        bootToSeam(mainnet).chainDb().maxRollbackDepth(),
        "mainnet's k is 2160 — byte-identical to the compiled constant this change removes");
  }

  /**
   * (−) Fail closed. On a magic that is not a published Cardano network there is no honest default
   * for k, so a boot with no {@code --shelley-genesis} must refuse to start rather than silently
   * adopt mainnet's 2160. Red before the fix: the node boots happily all the way to the seam.
   */
  @Test
  void aNonPublicMagicWithNoGenesisFailsClosed(@TempDir Path dir) {
    String[] args = {
      "--network", "leios",
      "--db-dir", dir.toString(),
      "--socket", dir.resolve("node.socket").toString(),
      "--leios-wire", "none",
      "--peers", "127.0.0.1:3001",
    };
    IllegalStateException refused =
        assertThrows(
            IllegalStateException.class,
            () ->
                FullNodeMain.run(
                    args,
                    probe -> {
                      throw new StopBoot();
                    }),
            "magic 164 is not a published Cardano network — with no shelley-genesis the node"
                + " cannot know k and must refuse to boot (K-KPARAM)");
    String message = String.valueOf(refused.getMessage()).toLowerCase(Locale.ROOT);
    assertTrue(
        message.contains("securityparam") || message.contains("security parameter"),
        "the refusal must name the security parameter, got: " + refused.getMessage());
    assertTrue(
        message.contains("--shelley-genesis"),
        "the refusal must tell the operator how to fix it, got: " + refused.getMessage());
  }
}
