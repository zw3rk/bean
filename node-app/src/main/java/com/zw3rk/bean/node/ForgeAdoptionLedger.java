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

import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.node.forge.BlockProducer;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Final per-led-slot adoption ledger for the 90% KPI.
 *
 * <p>{@code led-slot-outcomes-<network>.csv} records the producer-side reason. {@link
 * ForgeAdoptionTracker} records the later network-side verdict for forged blocks. This class joins
 * those streams into {@code forge-adoption-ledger-<network>.csv}: one final row per KPI-relevant
 * led slot, with {@code eligible_led=true} as the denominator and {@code adopted=true} as the
 * numerator.
 *
 * <p>Forged slots are recorded twice (FORGE-7): a durable {@code adoption_status=pending} row the
 * instant the block is forged (so the led slot survives a restart / wedged follow — it stays in the
 * eligible-led denominator even if the verdict never arrives), then a final ADOPTED/ORPHANED row
 * once the adoption tracker resolves it. Both rows carry the same hash, so the offline #152
 * pipeline dedupes by hash and the verdict row supersedes the pending one; the pending row's {@code
 * adopted=""} keeps it out of the win-rate numerator. Led slots that never produced a block are
 * terminal immediately and carry the producer skip reason.
 */
public final class ForgeAdoptionLedger {

  static final String ADOPTION_LEDGER_CSV_PROPERTY = "bean.forge.adoption.ledger.csv";
  static final String ADOPTION_LEDGER_CSV_BASE = "forge-adoption-ledger.csv";
  static final String CSV_HEADER =
      "ts_iso,network,slot,pool,eligible_led,outcome_reason,forged,block_no,hash,"
          + "verdict_source,adoption_status,adopted,skip_reason,latency_slots,reorg_depth,"
          + "slot_gap,loss_kind\n";

  private static final int MAX_PENDING = 512;
  private static final HexFormat HEX = HexFormat.of();
  private static final System.Logger LOG =
      System.getLogger(ForgeAdoptionLedger.class.getName());

  private final Path csvPath;
  private final Consumer<String> rowSink;
  private final Object csvLock = new Object();
  private final Map<String, PendingLedSlot> pendingByHash = new ConcurrentHashMap<>();

  /** Production: append to network-scoped {@code forge-adoption-ledger-<network>.csv}. */
  public ForgeAdoptionLedger(String network) {
    this(network, null);
  }

  /**
   * Test/DI seam: rows are sent directly to {@code rowSink}, with no header/file I/O. Public so
   * out-of-package regression tests (e.g. the FORGE-7 restart-durability pin) can capture the exact
   * rows written, mirroring {@link ForgeAdoptionTracker}'s public verdict-sink seam.
   */
  public ForgeAdoptionLedger(Consumer<String> rowSink) {
    this(null, rowSink);
  }

  private ForgeAdoptionLedger(String network, Consumer<String> rowSink) {
    this.csvPath =
        MetricsCsvPath.fromProperty(
            ADOPTION_LEDGER_CSV_PROPERTY, network, ADOPTION_LEDGER_CSV_BASE);
    this.rowSink = rowSink != null ? rowSink : this::appendToFile;
  }

  /**
   * Record the producer-side outcome for one pool/slot. Non-led slots are intentionally ignored; a
   * pre-leadership veto with unknown eligibility is recorded but does not enter the denominator.
   */
  public void onLedSlot(
      String network,
      long slot,
      String poolId,
      BlockProducer.OutcomeReason reason,
      Boolean eligibleLed,
      Optional<ForgeLoop.Forged> forged,
      String tsIso) {
    if (!shouldRecord(reason, eligibleLed)) {
      return;
    }
    String shortPool = poolId.substring(0, Math.min(16, poolId.length()));
    if (forged.isPresent()) {
      ForgeLoop.Forged b = forged.get();
      String hashHex = HEX.formatHex(b.hash());
      pendingByHash.put(
          hashHex,
          new PendingLedSlot(
              tsIso,
              network,
              slot,
              shortPool,
              eligibleLed,
              reasonName(reason),
              b.blockNo(),
              hashHex));
      if (pendingByHash.size() > MAX_PENDING) {
        evictOldest();
      }
      // FORGE-7: write a DURABLE pending row the instant the block is forged, BEFORE the network
      // verdict resolves. The old path wrote the KPI row only on the verdict, so a restart (deploys
      // are frequent + lockstep) or a wedged follow dropped every in-flight forge — the led slot
      // vanished from the CSV entirely (neither denominator nor numerator), biasing the KPI exactly
      // when adoption is worst. The pending row carries hash + slot so the offline #152 pipeline
      // dedupes by hash and the later verdict row supersedes it; it carries eligible_led so a
      // forged-but-unresolved slot still counts in the denominator; and its adopted="" keeps it out
      // of the win-rate numerator (only an ADOPTED verdict row counts). onAdoptionVerdict later
      // appends the resolved row for the same hash.
      writeRow(
          csvRow(
              tsIso,
              network,
              slot,
              shortPool,
              eligibleLed,
              reasonName(reason),
              true,
              Long.toString(b.blockNo()),
              hashHex,
              "pending",
              "pending",
              "",
              "",
              "",
              "",
              "",
              ""));
      return;
    }

    String status = eligibleLed == null ? "unknown_eligibility" : "not_forged";
    String adopted = eligibleLed == null ? "" : "false";
    writeRow(
        csvRow(
            tsIso,
            network,
            slot,
            shortPool,
            eligibleLed,
            reasonName(reason),
            false,
            "",
            "",
            "producer",
            status,
            adopted,
            reasonName(reason),
            "",
            "",
            "",
            ""));
  }

  /** Finalize a pending forged led slot once the network-side adoption tracker resolves it. */
  public void onAdoptionVerdict(ForgeAdoptionTracker.AdoptionVerdict verdict) {
    if (verdict == null) {
      return;
    }
    // Not removed: the tracker REVISES a verdict when a reorg flips the answer (FORGE-5), and each
    // revision must append a row (the last row per hash wins offline). The map is bounded by
    // MAX_PENDING (oldest slot evicted), so a finalized entry costs nothing lasting.
    PendingLedSlot pending = pendingByHash.get(verdict.hashHex());
    if (pending == null) {
      return;
    }
    boolean adopted = verdict.verdict() == ForgeAdoptionTracker.Verdict.ADOPTED;
    writeRow(
        csvRow(
            pending.tsIso(),
            pending.network(),
            pending.slot(),
            pending.pool(),
            pending.eligibleLed(),
            pending.reason(),
            true,
            Long.toString(pending.blockNo()),
            pending.hashHex(),
            // #151: the verdict is read off bean's own local-canonical chain (chainDb.atNumber(N)),
            // not a follow-it-back hash match — record the source so the CSV is self-describing.
            "local-canonical",
            adopted ? "adopted" : "orphaned",
            Boolean.toString(adopted),
            adopted ? "" : "orphaned",
            adopted ? Long.toString(verdict.latencySlots()) : "",
            adopted ? "" : Long.toString(verdict.reorgDepth()),
            "",
            ""));
  }

  private static boolean shouldRecord(BlockProducer.OutcomeReason reason, Boolean eligibleLed) {
    return recordsLedSlot(reason, eligibleLed);
  }

  /**
   * Whether an outcome belongs in the led-slot accounting (this ledger and the led-slot CSV). A
   * pool that led the slot always does. A pool that did not lead does not, except for the
   * reasons that say something about the producer (a missing nonce or stake). E24: the
   * per-slot chain gate runs BEFORE the leadership check, so its {@code CHAIN_VETO} outcome carries
   * no eligibility ({@code null}); writing it put one row per pool, none of which led the slot.
   * That veto is recorded only when leadership is known ({@code eligibleLed} not null): the
   * schedule-driven path marks the scheduled leaders {@code FORGE_VETO} with eligibility {@code
   * true} and the rest {@code NOT_LED}.
   */
  public static boolean recordsLedSlot(BlockProducer.OutcomeReason reason, Boolean eligibleLed) {
    if (Boolean.TRUE.equals(eligibleLed)) {
      return true;
    }
    if (reason == BlockProducer.OutcomeReason.CHAIN_VETO && eligibleLed == null) {
      return false;
    }
    return reason != BlockProducer.OutcomeReason.NOT_LED;
  }

  private static String reasonName(BlockProducer.OutcomeReason reason) {
    return reason.name().toLowerCase(Locale.ROOT);
  }

  private static String eligibleText(Boolean eligibleLed) {
    return eligibleLed == null ? "" : Boolean.toString(eligibleLed.booleanValue());
  }

  static String csvRow(
      String tsIso,
      String network,
      long slot,
      String pool,
      Boolean eligibleLed,
      String outcomeReason,
      boolean forged,
      String blockNo,
      String hash,
      String verdictSource,
      String adoptionStatus,
      String adopted,
      String skipReason,
      String latencySlots,
      String reorgDepth,
      String slotGap,
      String lossKind) {
    return String.join(
            ",",
            tsIso,
            network,
            Long.toString(slot),
            pool,
            eligibleText(eligibleLed),
            outcomeReason,
            Boolean.toString(forged),
            blockNo,
            hash,
            verdictSource,
            adoptionStatus,
            adopted,
            skipReason,
            latencySlots,
            reorgDepth,
            slotGap,
            lossKind)
        + "\n";
  }

  private void writeRow(String row) {
    rowSink.accept(row);
  }

  private void appendToFile(String row) {
    synchronized (csvLock) {
      try {
        if (!Files.exists(csvPath) || Files.size(csvPath) == 0) {
          Files.writeString(
              csvPath, CSV_HEADER, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }
        Files.writeString(csvPath, row, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
      } catch (IOException e) {
        LOG.log(System.Logger.Level.WARNING, "forge-adoption-ledger csv: append failed: " + e);
      }
    }
  }

  private void evictOldest() {
    pendingByHash.values().stream()
        .min((a, b) -> Long.compare(a.slot(), b.slot()))
        .ifPresent(oldest -> pendingByHash.remove(oldest.hashHex()));
  }

  private record PendingLedSlot(
      String tsIso,
      String network,
      long slot,
      String pool,
      Boolean eligibleLed,
      String reason,
      long blockNo,
      String hashHex) {}
}
