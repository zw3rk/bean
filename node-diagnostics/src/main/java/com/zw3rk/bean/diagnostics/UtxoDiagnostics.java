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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.InputStream;
import java.lang.foreign.MemorySegment;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Objects;
import java.util.OptionalLong;

/**
 * A cheap startup/on-demand health check for the no-gap invariant between the two persisted views
 * of the chain position: the UTxO overlay (what {@code query utxo} serves) and the durable
 * chain-store tip (#74, #75). It compares only the two slot numbers — no scan — so it is safe to
 * run at startup and on demand.
 *
 * <p>The invariant: <b>the overlay point must never exceed the durable chain-store tip.</b> When it
 * does, a restart lost the chain store's volatile (&lt;k) blocks above its durable tip while the
 * overlay checkpoint persisted further; the follow then re-fetches the window the overlay raced
 * past but {@link com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm#apply}'s idempotency guard
 * would silently SKIP re-applying it — a permanent gap in {@code query utxo} (a real 10,000-ADA
 * funding UTxO vanished this way, root-caused live on magic-164, 2026-06-25). {@link Verdict#AHEAD}
 * flags exactly that.
 *
 * <p>It also reports {@link Verdict#FAR_BEHIND} when the overlay lags the chain store by more than
 * {@code behindThresholdSlots} — not the invariant violation, but a large lag worth surfacing (a
 * long re-follow ahead, possibly a divergent restart). {@link Verdict#OK} is the healthy case
 * (overlay at, or sanely behind, the chain-store tip).
 */
public record UtxoDiagnostics(
    Verdict verdict, OptionalLong overlaySlot, OptionalLong chainStoreSlot, long divergenceSlots) {

  private static final int MAX_POINT_FILE_BYTES = 4_096;
  private static final System.Logger LOG = System.getLogger(UtxoDiagnostics.class.getName());

  public UtxoDiagnostics {
    Objects.requireNonNull(verdict, "verdict");
    requireNonNegativeSlot(Objects.requireNonNull(overlaySlot, "overlaySlot"), "overlaySlot");
    requireNonNegativeSlot(
        Objects.requireNonNull(chainStoreSlot, "chainStoreSlot"), "chainStoreSlot");
    if (divergenceSlots < 0) {
      throw new IllegalArgumentException("divergenceSlots must be non-negative");
    }
  }

  /** The health verdict over the overlay-point vs chain-store-tip comparison. */
  public enum Verdict {
    /** Overlay at, or sanely behind, the chain-store tip — the invariant holds. */
    OK,
    /**
     * The overlay point is AHEAD of the durable chain-store tip — the no-gap invariant is violated;
     * {@code query utxo} may be gapped until the overlay is realigned + the window re-followed.
     */
    AHEAD,
    /** The overlay lags the chain-store tip by more than the sane threshold (a long re-follow). */
    FAR_BEHIND,
    /**
     * A persisted overlay point file or immutable chain-store directory <b>exists</b> but could not
     * be read/decoded — health is UNKNOWN, not OK. {@link #inspect} used to fold this into
     * "absent", which is the one class of failure this whole check exists to catch: a corrupt/torn
     * write is at least as suspicious as the overlay racing ahead, and reporting it as a clean
     * {@link #OK} would defeat the check (task #27).
     */
    UNREADABLE
  }

  /** A behind-lag of more than this many slots is reported as {@link Verdict#FAR_BEHIND}. */
  public static final long DEFAULT_BEHIND_THRESHOLD_SLOTS = 50_000L;

  /**
   * Compare the overlay point against the durable chain-store tip. Either may be absent (a cold
   * start with no overlay, or an empty chain store) — absence is healthy (no divergence to judge).
   *
   * @param overlaySlot the overlay's applied/resume slot, or empty
   * @param chainStoreSlot the durable chain-store tip slot, or empty
   * @param behindThresholdSlots a behind-lag larger than this is {@link Verdict#FAR_BEHIND}
   */
  public static UtxoDiagnostics check(
      OptionalLong overlaySlot, OptionalLong chainStoreSlot, long behindThresholdSlots) {
    Objects.requireNonNull(overlaySlot, "overlaySlot");
    Objects.requireNonNull(chainStoreSlot, "chainStoreSlot");
    requireNonNegativeSlot(overlaySlot, "overlaySlot");
    requireNonNegativeSlot(chainStoreSlot, "chainStoreSlot");
    if (behindThresholdSlots < 0) {
      throw new IllegalArgumentException("behindThresholdSlots must be non-negative");
    }
    if (overlaySlot.isEmpty() || chainStoreSlot.isEmpty()) {
      return new UtxoDiagnostics(Verdict.OK, overlaySlot, chainStoreSlot, 0);
    }
    long over = overlaySlot.getAsLong();
    long store = chainStoreSlot.getAsLong();
    if (over > store) {
      // The invariant violation: the overlay raced ahead of the durable chain-store tip.
      return new UtxoDiagnostics(
          Verdict.AHEAD, overlaySlot, chainStoreSlot, Math.subtractExact(over, store));
    }
    long behind = Math.subtractExact(store, over);
    if (behind > behindThresholdSlots) {
      return new UtxoDiagnostics(Verdict.FAR_BEHIND, overlaySlot, chainStoreSlot, behind);
    }
    return new UtxoDiagnostics(Verdict.OK, overlaySlot, chainStoreSlot, behind);
  }

  /** {@link #check} with the {@link #DEFAULT_BEHIND_THRESHOLD_SLOTS}. */
  public static UtxoDiagnostics check(OptionalLong overlaySlot, OptionalLong chainStoreSlot) {
    return check(overlaySlot, chainStoreSlot, DEFAULT_BEHIND_THRESHOLD_SLOTS);
  }

  /**
   * Inspect the two persisted resume positions under a node network database directory. The small
   * overlay point is decoded directly and the immutable database is opened read-only for its tip;
   * neither operation scans the UTxO.
   *
   * <p>Either side may be genuinely <b>absent</b> (a cold start with no overlay yet, or an empty
   * chain store) — that is healthy, no divergence to judge. A side that <b>exists but fails to
   * read/decode</b> is a different, more alarming case ({@link Verdict#UNREADABLE}): the #74/#75
   * gap this whole check exists to catch is exactly a persisted-but-wrong resume position, so
   * "corrupt" must never be reported the same as "not there yet".
   */
  public static UtxoDiagnostics inspect(Path dbDir) {
    OptionalLong overlaySlot;
    OptionalLong chainStoreSlot;
    try {
      overlaySlot = readOverlayPointSlot(dbDir.resolve("utxo-overlay-lsm-point"));
      chainStoreSlot = readImmutableTipSlot(dbDir.resolve("immutable"));
    } catch (Unreadable unreadable) {
      LOG.log(System.Logger.Level.WARNING, "⚠ UTxO diagnostics: " + unreadable.getMessage());
      return new UtxoDiagnostics(Verdict.UNREADABLE, OptionalLong.empty(), OptionalLong.empty(), 0);
    }
    return check(overlaySlot, chainStoreSlot);
  }

  /**
   * Internal signal that a persisted file/dir exists but could not be read/decoded — distinct from
   * "absent" (a plain {@link OptionalLong#empty()}, which is the healthy cold-start case). Never
   * escapes {@link #inspect}.
   */
  private static final class Unreadable extends RuntimeException {
    Unreadable(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /** Whether the no-gap invariant is violated (the overlay is ahead of the chain store). */
  public boolean isInvariantViolated() {
    return verdict == Verdict.AHEAD;
  }

  /**
   * A LOUD, operator-facing one-line message — the warning a startup banner / health query prints.
   * {@link Verdict#OK} returns a quiet confirmation; the divergent verdicts lead with {@code ⚠}.
   */
  public String message() {
    return switch (verdict) {
      case AHEAD ->
          String.format(
              "⚠ UTxO overlay point (slot %d) is AHEAD of the chain-store tip (slot %d) by %d"
                  + " slot(s) — query utxo may be gapped; a clean re-sync is recommended (or let"
                  + " the follower realign + re-apply the window, #74/#75).",
              overlaySlot.orElse(-1), chainStoreSlot.orElse(-1), divergenceSlots);
      case FAR_BEHIND ->
          String.format(
              "⚠ UTxO overlay point (slot %d) lags the chain-store tip (slot %d) by %d slot(s) — a"
                  + " long re-follow lies ahead (possibly a divergent restart).",
              overlaySlot.orElse(-1), chainStoreSlot.orElse(-1), divergenceSlots);
      case OK ->
          String.format(
              "✓ UTxO overlay (slot %s) ≤ chain-store tip (slot %s) — no-gap invariant holds.",
              overlaySlot.isPresent() ? overlaySlot.getAsLong() : "—",
              chainStoreSlot.isPresent() ? chainStoreSlot.getAsLong() : "—");
      case UNREADABLE ->
          "⚠ UTxO diagnostics INCONCLUSIVE — a persisted overlay point or chain-store directory"
              + " exists but could not be read; health is UNKNOWN, not confirmed OK (see the stderr"
              + " line logged at inspection time for the cause).";
    };
  }

  /**
   * Absent (no such file) is the healthy cold-start case → {@link OptionalLong#empty()}. Present
   * but empty, oversized, or undecodable is a genuine corruption signal → throws {@link Unreadable}
   * rather than folding into "absent" (task #27).
   */
  private static OptionalLong readOverlayPointSlot(Path pointFile) {
    if (!Files.exists(pointFile, LinkOption.NOFOLLOW_LINKS)) {
      return OptionalLong.empty();
    }
    // A symlink (or any non-regular entry) is refused, not followed (ZD216), as the immutable-dir
    // read below does: it exists, so it is corrupt-or-hostile, never "absent".
    if (!Files.isRegularFile(pointFile, LinkOption.NOFOLLOW_LINKS)) {
      throw new Unreadable(
          "overlay point file " + pointFile + " is not a plain regular file — refusing to follow",
          null);
    }
    try (InputStream in = Files.newInputStream(pointFile, LinkOption.NOFOLLOW_LINKS)) {
      byte[] encoded = in.readNBytes(MAX_POINT_FILE_BYTES + 1);
      if (encoded.length == 0 || encoded.length > MAX_POINT_FILE_BYTES) {
        throw new Unreadable(
            "overlay point file "
                + pointFile
                + " is empty or oversized ("
                + encoded.length
                + " bytes) — treating as corrupt, not absent",
            null);
      }
      CborReader r = new CborReader(MemorySegment.ofArray(encoded));
      r.readArrayHeader(); // [version, point]
      r.readUInt(); // version
      r.readArrayHeader(); // [slot, hash]
      long slot = r.readUInt();
      // A truncated file that still parses to a slot must not pass as valid (ZD216): the hash and
      // the end of the file are part of the point.
      int hashBytes = (int) r.readByteString().byteSize();
      if (hashBytes != POINT_HASH_BYTES || r.hasRemaining()) {
        throw new Unreadable(
            "overlay point file " + pointFile + " is truncated or has trailing bytes", null);
      }
      return OptionalLong.of(slot);
    } catch (RuntimeException e) {
      throw new Unreadable(
          "overlay point file " + pointFile + " exists but could not be decoded: " + e, e);
    } catch (java.io.IOException e) {
      throw new Unreadable(
          "overlay point file " + pointFile + " exists but could not be read: " + e, e);
    }
  }

  private static void requireNonNegativeSlot(OptionalLong slot, String name) {
    if (slot.isPresent() && slot.getAsLong() < 0) {
      throw new IllegalArgumentException(name + " must be non-negative");
    }
  }

  /** Size of the block hash in a persisted overlay point. */
  private static final int POINT_HASH_BYTES = 32;

  /** Upper bound on blocks the read-only tip open will index. */
  private static final long MAX_TIP_BLOCKS = 1_000_000_000L;

  /**
   * As {@link #readOverlayPointSlot}: absent → empty; present but unopenable → {@link Unreadable}.
   * The store is opened strictly read-only: nothing is created, migrated or published, and a
   * symbolic-link directory is refused rather than followed.
   */
  private static OptionalLong readImmutableTipSlot(Path immutableDir) {
    if (!Files.exists(immutableDir, LinkOption.NOFOLLOW_LINKS)) {
      return OptionalLong.empty();
    }
    if (!Files.isDirectory(immutableDir, LinkOption.NOFOLLOW_LINKS)) {
      throw new Unreadable(
          "immutable chain store at " + immutableDir + " is not a plain directory", null);
    }
    try (var entries = Files.list(immutableDir)) {
      if (entries.findAny().isEmpty()) {
        return OptionalLong.empty(); // an empty store is healthy; opening it would create files
      }
    } catch (java.io.IOException | RuntimeException e) {
      throw new Unreadable(
          "immutable chain store at " + immutableDir + " exists but could not be listed: " + e, e);
    }
    try (ImmutableDb db = ImmutableDb.openReadOnly(immutableDir, MAX_TIP_BLOCKS)) {
      return db.tip().map(t -> OptionalLong.of(t.slotNo())).orElse(OptionalLong.empty());
    } catch (RuntimeException e) {
      throw new Unreadable(
          "immutable chain store at " + immutableDir + " exists but could not be opened: " + e, e);
    }
  }
}
