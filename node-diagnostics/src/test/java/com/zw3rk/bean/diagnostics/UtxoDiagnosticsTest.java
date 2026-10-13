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
package com.zw3rk.bean.diagnostics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.diagnostics.UtxoDiagnostics.Verdict;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The cheap no-gap-invariant health predicate (#75): the overlay point vs the durable chain-store
 * tip. (+) the invariant violation (overlay ahead) is flagged loudly; (-) the healthy and absent
 * cases are quiet.
 */
final class UtxoDiagnosticsTest {

  private static OptionalLong at(long slot) {
    return OptionalLong.of(slot);
  }

  // --- (+) the invariant violation: overlay AHEAD of the chain store ---------------------------

  @Test
  void overlayAheadOfChainStoreIsFlaggedAsViolation() {
    // The field case: overlay at 2341791, chain store durable tip at 2296694.
    UtxoDiagnostics h = UtxoDiagnostics.check(at(2_341_791L), at(2_296_694L));
    assertEquals(Verdict.AHEAD, h.verdict());
    assertTrue(h.isInvariantViolated(), "overlay ahead violates the no-gap invariant");
    assertEquals(45_097L, h.divergenceSlots(), "reports the exact divergence magnitude");
    assertTrue(h.message().contains("AHEAD"), "message names the violation: " + h.message());
    assertTrue(h.message().startsWith("⚠"), "loud, operator-facing warning");
  }

  @Test
  void overlayOneSlotAheadIsStillAViolation() {
    UtxoDiagnostics h = UtxoDiagnostics.check(at(101L), at(100L));
    assertEquals(Verdict.AHEAD, h.verdict());
    assertEquals(1L, h.divergenceSlots());
  }

  // --- (-) the healthy cases: overlay at, or sanely behind, the chain store --------------------

  @Test
  void overlayEqualToChainStoreIsOk() {
    UtxoDiagnostics h = UtxoDiagnostics.check(at(500L), at(500L));
    assertEquals(Verdict.OK, h.verdict());
    assertFalse(h.isInvariantViolated());
    assertEquals(0L, h.divergenceSlots());
  }

  @Test
  void overlaySanelyBehindChainStoreIsOk() {
    // Behind by less than the threshold — the normal catch-up resume, not a violation.
    UtxoDiagnostics h = UtxoDiagnostics.check(at(1_000L), at(1_100L));
    assertEquals(Verdict.OK, h.verdict());
    assertEquals(100L, h.divergenceSlots());
  }

  @Test
  void overlayFarBehindChainStoreIsFlaggedButNotAViolation() {
    UtxoDiagnostics h =
        UtxoDiagnostics.check(
            at(1_000L), at(1_000L + UtxoDiagnostics.DEFAULT_BEHIND_THRESHOLD_SLOTS + 1));
    assertEquals(Verdict.FAR_BEHIND, h.verdict());
    assertFalse(h.isInvariantViolated(), "behind is not the no-gap invariant violation");
    assertTrue(h.message().startsWith("⚠"));
  }

  @Test
  void behindExactlyAtThresholdIsOk() {
    UtxoDiagnostics h =
        UtxoDiagnostics.check(
            at(1_000L), at(1_000L + UtxoDiagnostics.DEFAULT_BEHIND_THRESHOLD_SLOTS));
    assertEquals(
        Verdict.OK, h.verdict(), "at the threshold is still OK; only beyond it is flagged");
  }

  // --- (-) absent inputs impose no judgement ---------------------------------------------------

  @Test
  void absentOverlayOrChainStoreIsOk() {
    assertEquals(Verdict.OK, UtxoDiagnostics.check(OptionalLong.empty(), at(500L)).verdict());
    assertEquals(Verdict.OK, UtxoDiagnostics.check(at(500L), OptionalLong.empty()).verdict());
    assertEquals(
        Verdict.OK,
        UtxoDiagnostics.check(OptionalLong.empty(), OptionalLong.empty()).verdict(),
        "no overlay and no chain store — nothing to judge");
  }

  @Test
  void customThresholdIsHonoured() {
    // A tight threshold turns a small lag into FAR_BEHIND; a violation is independent of it.
    assertEquals(Verdict.FAR_BEHIND, UtxoDiagnostics.check(at(100L), at(160L), 50L).verdict());
    assertEquals(Verdict.OK, UtxoDiagnostics.check(at(100L), at(140L), 50L).verdict());
    assertEquals(
        Verdict.AHEAD,
        UtxoDiagnostics.check(at(200L), at(100L), 50L).verdict(),
        "ahead is a violation regardless of the behind-threshold");
  }

  @Test
  void rejectsNegativeSlotsAndThresholds() {
    assertThrows(
        IllegalArgumentException.class, () -> UtxoDiagnostics.check(at(-1L), OptionalLong.empty()));
    assertThrows(
        IllegalArgumentException.class,
        () -> UtxoDiagnostics.check(OptionalLong.empty(), at(Long.MIN_VALUE)));
    assertThrows(IllegalArgumentException.class, () -> UtxoDiagnostics.check(at(0L), at(0L), -1L));
    assertThrows(
        IllegalArgumentException.class, () -> new UtxoDiagnostics(Verdict.OK, at(-1L), at(0L), 0L));
  }

  @Test
  void zeroAndMaxSlotsHaveExactNonOverflowingDivergence() {
    UtxoDiagnostics ahead = UtxoDiagnostics.check(at(Long.MAX_VALUE), at(0L));
    assertEquals(Verdict.AHEAD, ahead.verdict());
    assertEquals(Long.MAX_VALUE, ahead.divergenceSlots());

    UtxoDiagnostics behind = UtxoDiagnostics.check(at(0L), at(Long.MAX_VALUE), Long.MAX_VALUE - 1);
    assertEquals(Verdict.FAR_BEHIND, behind.verdict());
    assertEquals(Long.MAX_VALUE, behind.divergenceSlots());

    UtxoDiagnostics equal = UtxoDiagnostics.check(at(Long.MAX_VALUE), at(Long.MAX_VALUE));
    assertEquals(Verdict.OK, equal.verdict());
    assertEquals(0L, equal.divergenceSlots());
  }

  @Test
  void inspectReadsAValidBoundedOverlayPoint(@TempDir Path dbDir) throws Exception {
    byte[] point =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeArrayHeader(2)
            .writeUInt(12_345L)
            .writeBytes(new byte[32])
            .toByteArray();
    Files.write(dbDir.resolve("utxo-overlay-lsm-point"), point);

    UtxoDiagnostics inspected = UtxoDiagnostics.inspect(dbDir);

    assertEquals(at(12_345L), inspected.overlaySlot());
    assertTrue(inspected.chainStoreSlot().isEmpty());
  }

  @Test
  void inspectRejectsAnOversizedPointWithoutReadingItUnbounded(@TempDir Path dbDir)
      throws Exception {
    Files.write(dbDir.resolve("utxo-overlay-lsm-point"), new byte[4_097]);

    UtxoDiagnostics inspected = UtxoDiagnostics.inspect(dbDir);

    assertTrue(inspected.overlaySlot().isEmpty());
    assertTrue(inspected.chainStoreSlot().isEmpty());
  }

  // --- task #27: a PRESENT-but-corrupt file must never be reported the same as absent -----------

  /**
   * Regression: before this fix, {@code inspect} folded "the overlay point file exists but is
   * corrupt" into the same {@link OptionalLong#empty()} as "no overlay yet", and {@code check}
   * treats absence as healthy — so a torn/corrupt write (exactly the class of failure the #74/#75
   * no-gap check exists to catch) was reported as a clean {@link Verdict#OK}. {@link
   * #inspectRejectsAnOversizedPointWithoutReadingItUnbounded} above already pinned the
   * empty-Optional shape; this pins the verdict, which is the part that was silently wrong.
   */
  @Test
  void inspectFlagsAnOversizedOverlayPointAsUnreadableNotOk(@TempDir Path dbDir) throws Exception {
    Files.write(dbDir.resolve("utxo-overlay-lsm-point"), new byte[4_097]);

    UtxoDiagnostics inspected = UtxoDiagnostics.inspect(dbDir);

    assertEquals(
        Verdict.UNREADABLE,
        inspected.verdict(),
        "a present-but-oversized point file is corrupt, not merely absent");
    assertTrue(inspected.message().startsWith("⚠"), "loud, operator-facing warning");
  }

  /** As above, for a bounded but structurally-undecodable point file (garbage, not truncated). */
  @Test
  void inspectFlagsAnUndecodableOverlayPointAsUnreadableNotOk(@TempDir Path dbDir)
      throws Exception {
    Files.write(dbDir.resolve("utxo-overlay-lsm-point"), new byte[] {(byte) 0xFF, 0x01, 0x02});

    UtxoDiagnostics inspected = UtxoDiagnostics.inspect(dbDir);

    assertEquals(Verdict.UNREADABLE, inspected.verdict());
  }

  /**
   * (+) The correct case pinned alongside the regression: a directory with neither file present
   * (the genuine cold-start case) must stay {@link Verdict#OK}, not be swept up by the new check.
   */
  @Test
  void inspectStaysOkWhenNothingIsPersistedYet(@TempDir Path dbDir) {
    UtxoDiagnostics inspected = UtxoDiagnostics.inspect(dbDir);

    assertEquals(Verdict.OK, inspected.verdict(), "a genuinely fresh node has nothing to judge");
  }

  // --- N33: inspect must never write to the immutable store ------------------------------------

  /**
   * N33. Bean-local diagnostics rule (no Haskell counterpart: cardano-ledger a8202cd7f3 and
   * conway-1.22.1.0 have no immutable-store health check). The documented read-only tip read must
   * not create segments or an index in an empty immutable directory.
   */
  @Test
  void inspectDoesNotWriteIntoAnEmptyImmutableDirectory(@TempDir Path dbDir) throws Exception {
    Path immutable = Files.createDirectory(dbDir.resolve("immutable"));

    UtxoDiagnostics inspected = UtxoDiagnostics.inspect(dbDir);

    assertEquals(Verdict.OK, inspected.verdict(), "an empty chain store is healthy");
    try (var files = Files.list(immutable)) {
      assertEquals(0L, files.count(), "inspect must leave an empty immutable dir empty");
    }
  }

  /** N33. As above: a symlinked immutable dir is refused and the link target is not written. */
  @Test
  void inspectDoesNotWriteThroughASymlinkedImmutableDirectory(@TempDir Path dbDir)
      throws Exception {
    Path target = Files.createDirectory(dbDir.resolve("elsewhere"));
    Path home = Files.createDirectory(dbDir.resolve("db"));
    Files.createSymbolicLink(home.resolve("immutable"), target);

    UtxoDiagnostics inspected = UtxoDiagnostics.inspect(home);

    assertEquals(Verdict.UNREADABLE, inspected.verdict());
    try (var files = Files.list(target)) {
      assertEquals(0L, files.count(), "nothing may be written into the link target");
    }
  }

  /** N33 neighbour: a populated store still reports its tip slot and is not modified. */
  @Test
  void inspectStillReadsThePopulatedImmutableTip(@TempDir Path dbDir) throws Exception {
    Path immutable = dbDir.resolve("immutable");
    try (com.zw3rk.bean.storage.ImmutableDb db =
        new com.zw3rk.bean.storage.ImmutableDb(immutable)) {
      byte[] h = new byte[32];
      java.util.Arrays.fill(h, (byte) 1);
      db.append(0, 10, h, new byte[] {(byte) 0x80}, new byte[] {(byte) 0x82, 0, 0});
    }

    UtxoDiagnostics inspected = UtxoDiagnostics.inspect(dbDir);

    assertEquals(at(10L), inspected.chainStoreSlot());
    assertEquals(Verdict.OK, inspected.verdict());
  }
}
