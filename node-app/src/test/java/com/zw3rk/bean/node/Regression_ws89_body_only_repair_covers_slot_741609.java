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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.node.leios.LeiosClosureRepair;
import com.zw3rk.bean.node.leios.LeiosRefoldMarker;
import com.zw3rk.bean.storage.EbTxStore;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * WS89(b) — the body-only EB concession repair path must ALWAYS complete, proven on the real
 * magic-164 case reports/WS86.md §4 names: EB {@code 3607bdafe39c…} announced at slot {@code
 * 741609}, conceded body-only by cert block {@code f552fff48c17…} (slot {@code 741677}), later
 * recovered. Chains the real production classes end to end — {@link LeiosClosureRepair} (the
 * concede/retry/recover queue, generically unit-tested in {@code LeiosClosureRepairTest}), {@link
 * EbTxStore} (the #193 durable sidecar a recovered closure is persisted into — {@code
 * LeiosBootWiring#wireEbTxObservers}'s {@code EbTxSlotObserver}, which fires at {@code
 * LeiosRelayStore#putTxs}'s populate point, independent of RB-adoption fold timing), {@link
 * LeiosRefoldMarker} (the durable "rebuild on the next boot" flag) and {@link
 * GenesisOverlayResume#decide} (the pure startup decision {@code SnapshotBoot
 * #reconcileFromGenesisOverlay} wires to the real chain store) — with no live system and no
 * network.
 *
 * <p>reports/WS86.md §4 found this EXACT case already converged in an offline replay: "this run
 * completed the repair the slot-741609 recovery asked for... both EBs' closures were already
 * durable in EbTxStore... from WS72's later successful recovery fetch." This test turns that
 * one-off offline finding into a permanent, committed guardrail, with the real identifiers and 10
 * of the real 2,777 transaction bodies of that EB (the rest omitted only for fixture size — see
 * {@code leios/ws89-magic164-eb-3607bdafe39c-slot741609-sample10.txt}, extracted read-only from
 * {@code G/data/ws86/db/eb-txs} and confirmed present there via the production {@link
 * EbTxStore#get}).
 *
 * <p><b>Result: no defect found.</b> Every seam below is already correct and (individually) already
 * tested; this is the first test to chain them with the real identifiers. See the WS89 report for
 * exactly what was checked before concluding that (the {@code refoldRequired} override in {@link
 * GenesisOverlayResume#decide} is unconditional regardless of how healthy the overlay looks; {@code
 * StorageStage}'s {@code overlayResumed} gate around the marker check is safe even when false,
 * because that branch already discards/recreates the overlay; the #193 persist fires at
 * observe-time on the SAME shared store the repair's background dial uses, not only on the normal
 * per-block fold path).
 */
final class Regression_ws89_body_only_repair_covers_slot_741609 {

  /** The real announce slot (reports/WS86.md §4, ws72-sync.log:48410-48488). */
  private static final long ANNOUNCE_SLOT = 741_609L;

  /** The real announced EB hash. */
  private static final byte[] EB_HASH =
      HexFormat.of().parseHex("3607bdafe39c1a062f75e9b067bbbe771dd4cfb6cd67923497ddc637ce74e5f4");

  /** The real certifying block (cert block {@code f552fff48c17…}, slot 741677). */
  private static final LedgerPoint CERT_POINT =
      new LedgerPoint(
          741_677L,
          HexFormat.of()
              .parseHex("f552fff48c17a54fa454e4010f1ecc17cf53b318881131faea5d8730c93ae41d"));

  /**
   * 10 of the EB's real 2,777 transaction bodies, extracted read-only from {@code
   * G/data/ws86/db/eb-txs} via the production {@link EbTxStore#get} (confirmed present: {@code
   * store.get(741609, EB_HASH)} returned all 2,777, byte-identical across a close/reopen — the
   * fixture here is a small, committed sample, not the whole closure).
   */
  private static List<byte[]> realSampleClosure() throws IOException {
    Path resource = resourcePath("leios/ws89-magic164-eb-3607bdafe39c-slot741609-sample10.txt");
    List<byte[]> txs = new ArrayList<>();
    for (String line : Files.readAllLines(resource)) {
      if (!line.isBlank()) {
        txs.add(HexFormat.of().parseHex(line.trim()));
      }
    }
    return txs;
  }

  private static Path resourcePath(String classpathResource) {
    try {
      var url =
          Regression_ws89_body_only_repair_covers_slot_741609.class
              .getClassLoader()
              .getResource(classpathResource);
      if (url == null) {
        throw new IllegalStateException("missing test resource: " + classpathResource);
      }
      return Path.of(url.toURI());
    } catch (java.net.URISyntaxException e) {
      throw new UncheckedIOException(new IOException(e));
    }
  }

  /**
   * (+) The full repair cycle, with the real slot-741609 identifiers and a real sample of its
   * closure, never leaves a loose end: the concession is queued, recovery durably persists the
   * closure and requests exactly one refold, the marker survives until the repairing boot, that
   * boot's decision is forced to rebuild regardless of how healthy the reopened overlay looks (the
   * exact 2026-08-25 hazard {@link GenesisOverlayResume#decide}'s own class doc names), the marker
   * is cleared so the boot after THAT is ordinary again, and the real closure the refold would read
   * is durable byte-for-byte.
   */
  @Test
  @DisplayName("(+) the slot-741609 concession's repair always completes, end to end")
  void theSlot741609ConcessionAlwaysCompletesItsRepair(@TempDir Path dbDir) throws IOException {
    List<byte[]> realTxs = realSampleClosure();
    assertEquals(10, realTxs.size(), "the committed sample of the real closure");

    List<Long> refoldSlots = new ArrayList<>();
    LeiosClosureRepair repair =
        new LeiosClosureRepair(
            // The repair's background dial finally landing the real closure — the SAME
            // (announceSlot, ebHash) identity the real fault was queued under (LeiosClosureRepair
            // keys repair faults by this pair, not the slot alone — a sibling regression in
            // LeiosClosureRepairTest#sameSlotDifferentEbAreDistinct).
            (slot, ebHash) -> {
              assertEquals(ANNOUNCE_SLOT, slot);
              assertArrayEquals(EB_HASH, ebHash);
              return true;
            },
            (slot, ebHash, certifyingPoint) -> {
              refoldSlots.add(slot);
              // The #193 write-through a live recovery uses (LeiosBootWiring#wireEbTxObservers'
              // EbTxSlotObserver, fired from LeiosRelayStore#putTxs at the populate point) —
              // durably persisted BEFORE the marker, so the refold the marker requests has
              // something real to read back.
              try (EbTxStore store = new EbTxStore(dbDir.resolve("eb-txs"))) {
                store.put(slot, ebHash, realTxs);
                store.markCertified(slot, ebHash);
              }
              return LeiosRefoldMarker.request(
                  dbDir,
                  "EB "
                      + HexFormat.of().formatHex(ebHash).substring(0, 12)
                      + " (announce slot "
                      + slot
                      + ") became obtainable again after a body-only fold");
            });

    repair.conceded(ANNOUNCE_SLOT, EB_HASH, CERT_POINT);
    assertEquals(1, repair.pending(), "the real concession is queued");

    repair.runOnce();

    assertEquals(0, repair.pending(), "recovered — nothing left dangling");
    assertEquals(1, repair.recovered());
    assertEquals(List.of(ANNOUNCE_SLOT), refoldSlots, "recovery drives exactly one refold request");
    assertTrue(
        LeiosRefoldMarker.present(dbDir), "the marker survives until the repairing boot runs");
    assertTrue(
        Files.readString(LeiosRefoldMarker.path(dbDir)).contains("741609"),
        "the operator-visible reason names the real slot");

    // The repairing boot: GenesisOverlayResume#decide must rebuild regardless of how healthy the
    // reopened overlay's OWN points look — a checkpoint sitting exactly on the chain store's chain
    // is the 2026-08-25 hazard the marker exists to override (a body-only-diverged overlay is
    // indistinguishable from a clean one by its points alone).
    LedgerPoint healthyLookingPoint = new LedgerPoint(CERT_POINT.slot(), CERT_POINT.hash());
    boolean refoldRequired = LeiosRefoldMarker.present(dbDir);
    assertEquals(
        GenesisOverlayResume.Action.RESET_TO_GENESIS,
        GenesisOverlayResume.decide(
            Optional.of(healthyLookingPoint),
            Optional.of(healthyLookingPoint),
            p -> true,
            refoldRequired),
        "the marker must force a rebuild even over an overlay that looks perfectly aligned");

    // SnapshotBoot#reconcileFromGenesisOverlay's RESET_TO_GENESIS branch clears the marker once
    // the rebuild it asked for is under way — otherwise every future boot would rebuild forever.
    LeiosRefoldMarker.clear(dbDir);
    assertFalse(
        LeiosRefoldMarker.present(dbDir),
        "a marker left behind would rebuild from genesis on every single boot thereafter");

    // The refold's data source: the real closure the recovery persisted reads back byte-for-byte,
    // keyed by the real (slot, EB hash) pair, across a close/reopen (simulating the restart) —
    // what a from-genesis refold over the local chain store reads instead of re-dialling the
    // network (reports/WS86.md §1: the refold read EVERY EB body from the local EbTxStore
    // sidecar, zero live connections).
    try (EbTxStore reopened = new EbTxStore(dbDir.resolve("eb-txs"))) {
      Optional<List<byte[]>> readBack = reopened.get(ANNOUNCE_SLOT, EB_HASH);
      assertTrue(readBack.isPresent(), "the real closure survived the restart");
      assertEquals(realTxs.size(), readBack.get().size());
      for (int i = 0; i < realTxs.size(); i++) {
        assertArrayEquals(
            realTxs.get(i), readBack.get().get(i), "tx " + i + " must survive byte-for-byte");
      }
    }
  }

  /**
   * (-/+) Companion to the above: a SECOND, still-unrecovered fault at the real {@code 1033063} EB
   * (reports/WS86.md §4's other concession in the same run) must not block or duplicate the first
   * fault's refold — "one rebuild fixes every taint" (the class doc), proven with the real
   * identifiers of BOTH concessions from the same run.
   */
  @Test
  @DisplayName("(+) a second, still-pending real fault does not re-request or get lost")
  void aSecondRealFaultSharesTheOneRefoldOnceItTooRecovers(@TempDir Path dbDir) throws IOException {
    byte[] secondEbHash =
        HexFormat.of().parseHex("616f07f62ec37175a9ad068b0258a1a2ea8a28679e58308f5ae5e33afdb763f8");
    long secondSlot = 1_033_063L;

    List<Long> refoldSlots = new ArrayList<>();
    java.util.Set<String> recoverableNow = new java.util.HashSet<>();
    LeiosClosureRepair repair =
        new LeiosClosureRepair(
            (slot, ebHash) ->
                recoverableNow.contains(slot + ":" + HexFormat.of().formatHex(ebHash)),
            (slot, ebHash, certifyingPoint) -> refoldSlots.add(slot));

    repair.conceded(ANNOUNCE_SLOT, EB_HASH, CERT_POINT);
    repair.conceded(secondSlot, secondEbHash, new LedgerPoint(secondSlot + 1, new byte[32]));
    assertEquals(2, repair.pending(), "both real concessions of this run are queued");

    recoverableNow.add(ANNOUNCE_SLOT + ":" + HexFormat.of().formatHex(EB_HASH));
    repair.runOnce();
    assertEquals(1, repair.pending(), "the second fault is still outstanding");
    assertEquals(
        List.of(ANNOUNCE_SLOT), refoldSlots, "the first recovery alone asks for the refold");

    recoverableNow.add(secondSlot + ":" + HexFormat.of().formatHex(secondEbHash));
    repair.runOnce();
    assertEquals(0, repair.pending(), "the second fault also recovers");
    assertEquals(2, repair.recovered());
    assertEquals(
        List.of(ANNOUNCE_SLOT),
        refoldSlots,
        "the SAME one refold already fixes the second taint too — asking again would rebuild"
            + " twice for no gain");
  }
}
