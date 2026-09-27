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
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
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
 * <p><b>Resolution (owner decision 2026-09-24).</b> There is exactly one source of k: the {@code
 * shelley-genesis.json} the operator supplies. {@link SecurityParam#resolve} never falls back, so a
 * boot with no {@code --shelley-genesis} <b>fails closed on every network, mainnet included</b>.
 * {@link SecurityParam#published} survives as a CROSS-CHECK only — failing closed catches a missing
 * genesis and says nothing about a WRONG one, so a mainnet node pointed at preview's genesis still
 * warns rather than silently adopting a bound five times too tight. An earlier revision of this test asserted the intermediate design — a published
 * table that let a public Cardano magic boot without a genesis — and those arms are now inverted:
 * a value "as published as the magic" is still a value nobody checked against the network the node
 * is actually on, and getting it wrong is silent.
 *
 * <p>Each boot arm drives the <b>real</b> boot ({@link FullNodeMain#run}) to the follow seam,
 * exactly as {@link FullNodeBootHarnessTest} documents, and inspects the committed store that boot
 * actually opened — or, for a fail-closed arm, the refusal that replaces it.
 */
final class Regression_k_kparam_security_parameter_comes_from_genesis {

  /** magic-164's genesis declares {@code securityParam: 108}. */
  private static final int MAGIC_164_K = 108;

  /** Preview's published genesis declares {@code securityParam: 432}. */
  private static final int PREVIEW_K = 432;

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

  /** Drive the real boot to the seam and return the {@link BootProbe} it wired. */
  private static BootProbe bootToSeam(String[] args) {
    BootProbe[] box = new BootProbe[1];
    BootHooks hook =
        probe -> {
          box[0] = probe;
          throw new StopBoot();
        };
    assertThrows(StopBoot.class, () -> FullNodeMain.run(args, hook));
    assertNotNull(box[0], "the hook must observe a BootProbe before run() unwinds");
    return box[0];
  }

  /**
   * Drive the real boot and require it to <b>refuse</b>: no genesis means no k, and the refusal
   * must both name the parameter and tell the operator which flag supplies it. The hook would
   * unwind with {@link StopBoot} if the boot ever reached the seam, so a reached seam fails the
   * {@link IllegalStateException} expectation rather than passing silently.
   */
  private static void assertBootFailsClosed(String[] args, String why) {
    IllegalStateException refused =
        assertThrows(
            IllegalStateException.class,
            () ->
                FullNodeMain.run(
                    args,
                    probe -> {
                      throw new StopBoot();
                    }),
            why);
    String message = String.valueOf(refused.getMessage()).toLowerCase(Locale.ROOT);
    assertTrue(
        message.contains("securityparam") || message.contains("security parameter"),
        "the refusal must name the security parameter, got: " + refused.getMessage());
    assertTrue(
        message.contains("--shelley-genesis"),
        "the refusal must tell the operator how to fix it, got: " + refused.getMessage());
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
   * (−) The mechanism the resolved k feeds: at magic-164's k=108 a 200-deep rollback is deeper than
   * the protocol permits and the committed store must refuse it, leaving the settled chain intact.
   * Red before the fix: with k compiled to 2160 the roll is ACCEPTED and truncates 200 blocks of
   * history.
   *
   * <p>A 50-deep roll on the same store still succeeds, so this pins the <em>depth</em> guard
   * rather than a blanket refusal — that pairing is the whole assertion, and either half alone
   * would pass against a broken store.
   *
   * <p>This arm drives the <b>real</b> magic-164 boot ({@link FullNodeMain#run}) and works on the
   * very store it opened, which carries the production settled-content verifier (S-IMM-CRC). The
   * blocks come from {@link SettledBlockFixtures}, whose bytes genuinely hash to the identity they
   * are indexed under, so the settled prefix reads back through that verifier rather than being
   * refused as made-up fixtures would be.
   */
  @Test
  void aTwoHundredDeepRollbackIsRefusedOnMagic164(@TempDir Path dir) throws Exception {
    List<ChainDb.Block> chain = SettledBlockFixtures.chainFromOrigin(201, 100);
    AtomicBoolean ran = new AtomicBoolean();
    String[] args = magic164Args(dir);
    assertThrows(
        StopBoot.class,
        () ->
            FullNodeMain.run(
                args,
                probe -> {
                  ChainDb db = probe.chainDb();
                  assertEquals(MAGIC_164_K, db.maxRollbackDepth(), "the boot's own k=108 store");
                  for (ChainDb.Block b : chain) {
                    assertTrue(db.addBlock(b), "block " + b.blockNo() + " links and is stored");
                  }
                  db.awaitSettled();
                  assertEquals(
                      200, db.tip().orElseThrow().blockNo(), "tip is block 200 before any roll");
                  long settled = db.immutable().tip().orElseThrow().blockNo();
                  assertTrue(settled > 0, "part of the chain settled into the verified store");
                  assertEquals(
                      settled,
                      db.immutable().atNumber(settled).orElseThrow().blockNo(),
                      "a settled block reads back through the production content verifier");

                  assertFalse(
                      db.rollbackTo(chain.get(0).hash()),
                      "a 200-deep rollback exceeds magic-164's k=108 — the common-prefix bound"
                          + " must refuse it (K-KPARAM: with k compiled to 2160 bean accepted it)");
                  assertEquals(
                      200,
                      db.tip().orElseThrow().blockNo(),
                      "the settled chain is left byte-intact by the refused deep roll");

                  assertTrue(
                      db.rollbackTo(chain.get(150).hash()),
                      "a 50-deep roll is within k=108 and must still succeed — the guard is"
                          + " depth-based, not a blanket refusal");
                  assertEquals(
                      150, db.tip().orElseThrow().blockNo(), "rolled back to the shallow point");
                  ran.set(true);
                  throw new StopBoot();
                }));
    assertTrue(ran.get(), "the assertions ran inside the real boot, on the store it opened");
  }

  /**
   * (−) A Preview node is routinely booted from a Mithril snapshot with no {@code
   * --shelley-genesis}, and until the owner decision of 2026-09-24 that boot silently adopted
   * Preview's published k=432. It no longer may: a published constant is still a number nobody
   * checked against the network the node is on, so the whole no-genesis path is gone and this boot
   * must refuse to start. This is the deliberate operational cost of that decision — every Preview
   * deployment now has to pass its genesis.
   */
  @Test
  void previewBootWithoutAGenesisNowFailsClosed(@TempDir Path dir) throws Exception {
    Path snap = SnapshotBootFixture.writeSnapshotDir(dir);
    String[] args = {
      "--network", "preview",
      "--db-dir", dir.toString(),
      "--socket", dir.resolve("node.socket").toString(),
      "--snapshot", snap.toString(),
      "--insecure-snapshot",
      "--peers", "127.0.0.1:3001",
    };
    assertBootFailsClosed(
        args,
        "Preview has no assumable k any more — a snapshot boot with no --shelley-genesis must"
            + " refuse to start rather than adopt a compiled-in 432 (K-KPARAM)");
  }

  /**
   * (+) The positive companion to the arm above, and the reason the fail-closed posture is a
   * tightening rather than a breakage: the same Preview snapshot boot, handed Preview's own
   * published genesis, resolves the same 432 it always had. k moved from a constant to the file —
   * it did not change value.
   */
  @Test
  void previewBootWithAGenesisStillResolves432(@TempDir Path dir) throws Exception {
    Path snap = SnapshotBootFixture.writeSnapshotDir(dir);
    String[] args = {
      "--network", "preview",
      "--db-dir", dir.toString(),
      "--socket", dir.resolve("node.socket").toString(),
      "--shelley-genesis", writeGenesis(dir, "/genesis/preview-shelley-genesis.json").toString(),
      "--snapshot", snap.toString(),
      "--insecure-snapshot",
      "--peers", "127.0.0.1:3001",
    };
    BootProbe probe = bootToSeam(args);
    assertEquals(
        PREVIEW_K,
        probe.chainDb().maxRollbackDepth(),
        "Preview's shelley-genesis declares securityParam 432, and the committed store must be"
            + " bounded by it (K-KPARAM)");
  }

  /**
   * (−) The 2160 networks are <b>not</b> exempt. Preprod and mainnet were the two magics whose
   * published k happened to equal the old compiled constant, which is precisely why the defect
   * never surfaced there — and precisely why leaving them a no-genesis path would have preserved
   * the shape of the defect for the networks that carry real value. Both must now refuse a boot
   * with no {@code --shelley-genesis}, exactly like any other magic.
   *
   * <p>No mainnet or preprod genesis is reachable from this source set, so the WITH-a-genesis half
   * is not asserted here; {@link #previewBootWithAGenesisStillResolves432} and {@link
   * #magic164BootBoundsTheCommittedStoreAtTheGenesisK} already pin that a supplied genesis is what
   * the store is bounded by, on two different k.
   */
  @Test
  void the2160NetworksNowFailClosedWithoutAGenesisToo(@TempDir Path dir) throws Exception {
    Path preprodDir = Files.createDirectories(dir.resolve("preprod"));
    assertBootFailsClosed(
        new String[] {
          "--network", "preprod",
          "--db-dir", preprodDir.toString(),
          "--socket", preprodDir.resolve("node.socket").toString(),
          "--leios-wire", "none",
          "--peers", "127.0.0.1:3001",
        },
        "preprod publishes 2160, but a published value is still one nobody checked against this"
            + " network — with no --shelley-genesis the boot must refuse (K-KPARAM)");

    Path mainnetDir = Files.createDirectories(dir.resolve("mainnet"));
    assertBootFailsClosed(
        new String[] {
          "--network", "mainnet",
          "--db-dir", mainnetDir.toString(),
          "--socket", mainnetDir.resolve("node.socket").toString(),
          "--leios-wire", "none",
          "--peers", "127.0.0.1:3001",
        },
        "mainnet is not exempt either: the owner decision removed the assumable k for EVERY"
            + " network, mainnet included (K-KPARAM)");
  }

  /**
   * (−) The original fail-closed arm, from when it was the only one. On a magic that is not a
   * published Cardano network there was never an honest default for k, so a boot with no {@code
   * --shelley-genesis} must refuse to start rather than silently adopt mainnet's 2160. Red before
   * the fix: the node boots happily all the way to the seam. It is now the same verdict every
   * network gets, and is kept as the arm that pins the refusal's wording.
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
    assertBootFailsClosed(
        args,
        "magic 164 is not a published Cardano network — with no shelley-genesis the node cannot"
            + " know k and must refuse to boot (K-KPARAM)");
  }
}
