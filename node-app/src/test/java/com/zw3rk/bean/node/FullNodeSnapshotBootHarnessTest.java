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
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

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
 * The <b>snapshot-path twin</b> of {@link FullNodeBootHarnessTest}: the same deterministic
 * drive-the-real-boot-to-the-follow-seam harness, but through {@code --snapshot} instead of the
 * from-genesis path. Together the two tests cover both boot paths {@link FullNodeMain#run} can
 * take to the seam, so future carves of the validators block (the {@code snapshotStateBytes !=
 * null} guarded construction of {@link BlockValidator} + {@link HeaderMonitor}) are
 * harness-verified on both sides: this test pins that the block RUNS with a snapshot (both
 * validators wired, the full outer-try ledger seed succeeding), while the from-genesis twin pins
 * that it is SKIPPED without one (both validators null).
 *
 * <p>The snapshot is fully <b>synthesized</b> — see {@link SnapshotBootFixture} for the exact CBOR
 * layout and which green test each section mirrors. {@code --insecure-snapshot} short-circuits
 * Mithril verification to the unverified selection (a follower on a public magic without pinned
 * roots is not a protected boot, so no env override is needed); {@code --peers 127.0.0.1:3001} is
 * never dialed because the hook throws at the seam, strictly before the follow dispatch.
 */
final class FullNodeSnapshotBootHarnessTest {

  /**
   * Thrown by the test's {@link BootHooks} the instant it observes the wired {@link BootProbe}, to
   * unwind {@link FullNodeMain#run} out of its try-with-resources before the follow dispatch dials
   * anything. A dedicated type (rather than a generic {@link RuntimeException}) so {@link
   * org.junit.jupiter.api.Assertions#assertThrows} cannot mistake a genuine boot failure for the
   * intended unwind. (Same pattern as {@link FullNodeBootHarnessTest}.)
   */
  private static final class StopBoot extends RuntimeException {}

  /**
   * K-KPARAM (owner decision 2026-09-24): no network has an assumable security parameter any more,
   * so every boot must be handed its genesis — including this one, which previously relied on
   * Preview's k being compiled in. The fixture is Preview's own published genesis, so the boot this
   * harness pins is unchanged; only the source of k moved from a constant to the file.
   */
  private static Path previewGenesis(Path dir) throws Exception {
    try (InputStream in =
        FullNodeSnapshotBootHarnessTest.class.getResourceAsStream(
            "/genesis/preview-shelley-genesis.json")) {
      if (in == null) {
        throw new IllegalStateException("preview genesis fixture not found");
      }
      Path file = dir.resolve("shelley-genesis.json");
      Files.write(file, in.readAllBytes());
      return file;
    }
  }


  @Test
  void snapshotBootWiresValidatorsToTheFollowSeam(@TempDir Path dir) throws Exception {
    Path snap = SnapshotBootFixture.writeSnapshotDir(dir);
    List<String> configuredPeers = List.of("127.0.0.1:3001");
    String[] args = {
      "--network", "preview",
      "--shelley-genesis", previewGenesis(dir).toString(),
      "--db-dir", dir.toString(),
      "--socket", dir.resolve("node.socket").toString(),
      "--snapshot", snap.toString(),
      "--insecure-snapshot",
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
        probe.snapshotUtxo(),
        "the snapshot dir carries a `tables` file, so StorageWiring builds the live UTxO overlay"
            + " from it (RawUtxoBootstrap.fromTables handles the 0-entry map)");
    assertNotNull(
        probe.ledgerStateTracker(),
        "the FULL outer-try snapshot seed (SnapshotLedgerStateFactory.build) must succeed over the"
            + " synthesized state — this is why the 31-field pparams with tag-30 rationals at 9-11"
            + " matter: loadRewardParams reads them inside that try, and any throw there degrades"
            + " the tracker to null");
    assertNotNull(
        probe.blockValidator(),
        "with snapshotStateBytes + snapshotUtxo + rawUtxo all present the validators block runs"
            + " under the default enforce posture — a null BlockValidator means the guard or the"
            + " pparams load regressed");
    assertNotNull(
        probe.headerMonitor(),
        "preview has a known system start, so the HeaderMonitor is built from the snapshot's"
            + " PraosState (loadNonces/loadOcertCounters over the chainDep telescope) — under"
            + " enforce a build failure is fatal, so null here means the guard regressed");
    assertEquals(
        configuredPeers,
        probe.peers(),
        "with --ledger-peers unset (target 0) the configured --peers list survives to the seam");
    assertFalse(probe.producerMode(), "no --producer flag was given");
    assertTrue(
        probe.mempool().isFullValidationEnabled(),
        "the snapshot path calls mempool.setFullValidation over the live UTxO view — the mempool"
            + " must be ARMED at the seam");
    // OWNER 2026-11-02, "align to tip+1": preview has a known system start, which used to wire a
    // wall-clock slot into the mempool. Validity now follows the tip like cardano-node's mempool.
    assertFalse(
        probe.mempool().wallClockWired(), "the snapshot boot wires no wall clock into the mempool");
    long tip = probe.snapshotUtxo().currentPoint().slot();
    assertEquals(
        tip + 1,
        probe.mempool().currentSlot(),
        "the mempool judges at the successor of the live view's tip, seeded at boot");
  }

  /** Drive the real boot to the follow seam and return the captured {@link BootProbe}. */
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

  /**
   * The <b>double-boot (resume-path)</b> arm of the snapshot twin: boot #2 over the SAME {@code
   * --db-dir} makes run()'s snapshot-path overlay reconciliation — gated on {@code snapshotUtxo
   * != null && basePoint != null && snapshotUtxo.currentPoint() != null}, decided by {@link
   * OverlayResumePolicy} — reconcile a persisted overlay checkpoint that is AHEAD of the snapshot
   * base. (Boot #1 technically enters the same block too, but with {@code currentPoint ==
   * basePoint} the decision is trivially not-ahead and nothing observable happens; only a second
   * boot over a persisted ahead checkpoint drives a real decision.)
   *
   * <p>Mechanics mirror {@link FullNodeBootHarnessTest#fromGenesisSecondBootResumesTheOverlay}
   * exactly (see there for the close/persist analysis): after boot #1 unwinds, {@code setLivePoint}
   * + {@code persist()} fabricate a durable checkpoint 900 slots past the snapshot base (the
   * empty-memtable flush advances the LSM manifest's highestFlushedSlot to the same slot, so boot
   * #2's loadCheckpoint consistency guard ACCEPTS it); then boot #1's stores close in production
   * order (LSM overlay + its single-writer lock via Stores.close, then the chain db).
   *
   * <p><b>Which arm runs, and what pins it.</b> The snapshot carries ledger state ({@code
   * snapshotStateBytes != null} ⇒ a live σ tracker will be built) and the default-OFF #157
   * ledger
   * checkpoint is absent, so {@code OverlayResumePolicy.decide(true, ahead, base, false)} =
   * FRESH_FOLD_FROM_SNAPSHOT — resuming the UTxO ahead of the un-persisted σ would freeze σ at
   * the
   * snapshot epoch (the #149/#157 wedge). The ahead-and-unequal guard then calls {@code
   * snapshotUtxo.reset(basePoint)}, whose observables the seam pins: {@code currentPoint()} back
   * at the snapshot base (slot {@link SnapshotBootFixture#SLOT}, hash 0xAB…) — a skipped branch
   * would leave the resumed overlay at base+900 — and the point file REWRITTEN at the base by
   * reset()'s checkpoint (the fail-closed loadCheckpoint self-heal would have DELETED it, and a
   * fresh re-create removes it, so its presence excludes both).
   */
  @Test
  void snapshotSecondBootResumesFromCheckpoint(@TempDir Path dir) throws Exception {
    Path snap = SnapshotBootFixture.writeSnapshotDir(dir);
    String[] args = {
      "--network", "preview",
      "--shelley-genesis", previewGenesis(dir).toString(),
      "--db-dir", dir.toString(),
      "--socket", dir.resolve("node.socket").toString(),
      "--snapshot", snap.toString(),
      "--insecure-snapshot",
      "--peers", "127.0.0.1:3001",
    };

    // Boot #1: the proven snapshot boot, to the seam.
    BootProbe first = bootToSeam(args);
    assertNotNull(first.stores(), "the probe must carry the off-heap store pair");
    assertTrue(
        first.snapshotUtxo() instanceof SnapshotUtxoLsm,
        "the snapshot live UTxO is the durable LSM overlay (ADR-0022)");
    SnapshotUtxoLsm overlay = (SnapshotUtxoLsm) first.snapshotUtxo();
    assertEquals(
        SnapshotBootFixture.SLOT,
        overlay.currentPoint().slot(),
        "boot #1's fresh overlay sits at the snapshot base point — the double-boot premise");

    // Fabricate a persisted overlay checkpoint AHEAD of the snapshot base (what a relay follow +
    // clean shutdown leaves behind), then close boot #1's stores in production order.
    byte[] aheadHash = new byte[32];
    Arrays.fill(aheadHash, (byte) 0xCD);
    overlay.setLivePoint(new LedgerPoint(SnapshotBootFixture.SLOT + 900, aheadHash));
    overlay.persist();
    Path pointFile = dir.resolve("utxo-overlay-lsm-point");
    assertTrue(
        Files.isRegularFile(pointFile),
        "persist() must write the durable overlay checkpoint boot #2 resumes from");
    first.stores().close();
    first.chainDb().close();

    // Boot #2: same args, same --db-dir — the resume path.
    BootProbe second = bootToSeam(args);
    assertNotSame(
        first.snapshotUtxo(), second.snapshotUtxo(), "boot #2 must build its own overlay");
    assertNotNull(
        second.ledgerStateTracker(),
        "the FULL snapshot seed must succeed again on the second boot");
    assertNotNull(second.blockValidator(), "the validators block must run again (snapshot path)");
    assertNotNull(second.headerMonitor(), "the validators block must run again (snapshot path)");
    LedgerPoint at = second.snapshotUtxo().currentPoint();
    assertNotNull(at, "the reconciled overlay must expose its point at the seam");
    assertEquals(
        SnapshotBootFixture.SLOT,
        at.slot(),
        "FRESH_FOLD_FROM_SNAPSHOT must have reset the ahead overlay to the snapshot base: the"
            + " reopened overlay resumed at base+900 (loadCheckpoint accepted the consistent"
            + " checkpoint), and with a live σ tracker and no #157 checkpoint the policy must NOT"
            + " resume it — only reset(basePoint) can put the seam back at the base slot");
    byte[] baseHash = new byte[32];
    Arrays.fill(baseHash, (byte) 0xAB);
    assertArrayEquals(
        baseHash, at.hash(), "the reset returns the overlay to the snapshot base point (0xAB…)");
    assertTrue(
        Files.isRegularFile(pointFile),
        "reset() REWRITES the checkpoint at the base — an absent file would mean the fail-closed"
            + " loadCheckpoint self-heal (or a fresh re-create) ran instead of the"
            + " OverlayResumePolicy fresh-fold reset");

    // Hygiene: close boot #2's stores too (same production order).
    second.stores().close();
    second.chainDb().close();
  }
}
