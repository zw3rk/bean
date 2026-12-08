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

import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * OCERT-BASELINE: upstream's op-cert counter rule for an issuer with no recorded counter, judged
 * where bean's own seed map may be incomplete (no {@code ocertBaselineComplete}).
 *
 * <p>Upstream (ouroboros-consensus {@code d6856cd1}, {@code Protocol/PolyPraos.hs}): the counter
 * for an issuer is its {@code praosStateOCertCounters} entry; with none, {@code Just 0} when the
 * issuer is in the ledger view's pool distribution, else {@code Nothing} (:1090-1097). {@code
 * Nothing} refuses as {@code NoCounterForKeyHashOCERT} (:1072-1074); {@code Just m} bounds {@code m
 * <= n <= m + 1}, refusing {@code CounterOverIncrementedOCERT m n} above (:1075-1079). So a
 * first-seen staked issuer is bounded to {@code n ∈ {0, 1}} and an unstaked one is refused. The
 * out-of-context Leios announcement check drops the upper bound ({@code DoNotUpperBoundOCERT},
 * :815-855); bean judges announcements nowhere on this path and that stays so.
 *
 * <p>Bean records a first-seen counter as it comes unless the boot declared its seed map complete
 * (HC11). On a snapshot-less boot that is always, so a third-party issuer's first counter of 2 is
 * adopted and served, and upstream peers drop the session ({@code CounterOverIncrementedOCERT 0
 * 2}). Owner policy: count first, flip after zero disagreements on real data. This gate counts and
 * logs every would-be refusal; {@code -Dcardano.bean.opcert.baseline.enforce=true} (default off)
 * refuses as upstream does. With no stake distribution for the epoch, the staked/unstaked arm
 * cannot be chosen: the header is admitted and counted {@code undecidable}, never refused.
 */
public final class OcertBaselineGate {

  private OcertBaselineGate() {}

  /** The upstream verdict on a first-seen counter. */
  enum Verdict {
    /** Staked issuer, {@code n ∈ {0, 1}}. */
    PASS,
    /**
     * Staked issuer (baseline {@code Just 0}) with {@code n > 1}, refused as {@code
     * CounterOverIncrementedOCERT}; also an absent issuer with {@code n > 1} against an unsettled
     * distribution, which both upstream arms refuse.
     */
    COUNTER_OVER_INCREMENTED,
    /** Issuer absent from an in-force, settled distribution: {@code NoCounterForKeyHashOCERT}. */
    NO_COUNTER_FOR_KEY_HASH,
    /** No distribution to choose the arm (or absent from an unsettled one): admitted, counted. */
    UNDECIDABLE;

    boolean refuses() {
      return this == COUNTER_OVER_INCREMENTED || this == NO_COUNTER_FOR_KEY_HASH;
    }

    /** The upstream error text for a log line. */
    String upstream(long counter) {
      return switch (this) {
        case PASS -> "pass";
        case COUNTER_OVER_INCREMENTED ->
            "CounterOverIncrementedOCERT 0 " + Long.toUnsignedString(counter);
        case NO_COUNTER_FOR_KEY_HASH -> "NoCounterForKeyHashOCERT";
        case UNDECIDABLE -> "undecidable (no settled stake distribution)";
      };
    }
  }

  /**
   * The ENFORCE switch (default OFF). Package-private non-final so tests exercise both modes, as
   * {@code PeerHeaderValidator.OPCERT_WORD64_ENFORCE}; never flipped by production code.
   */
  static volatile boolean ENFORCE = Boolean.getBoolean("cardano.bean.opcert.baseline.enforce");

  private static final LongAdder WOULD_REJECT = new LongAdder();
  private static final LongAdder UNDECIDABLE_COUNT = new LongAdder();
  private static final LongAdder FAST_FORWARD_WOULD_REJECT = new LongAdder();

  /** At most one log line per interval, process-wide; the rest are counted as suppressed. */
  private static final long LOG_INTERVAL_NANOS = 10_000_000_000L;

  private static final AtomicLong LAST_LOG_NANOS =
      new AtomicLong(System.nanoTime() - LOG_INTERVAL_NANOS);
  private static final AtomicLong SUPPRESSED = new AtomicLong();

  private static final System.Logger LOG = System.getLogger(OcertBaselineGate.class.getName());

  /**
   * Upstream's verdict on first-seen counter {@code counter} (a word64).
   *
   * @param distributionInForce a stake distribution answers for the header's epoch
   * @param staked the issuer has an entry in it
   * @param settled that distribution is settled (the #149 frontier covers the epoch)
   */
  static Verdict judge(long counter, boolean distributionInForce, boolean staked, boolean settled) {
    if (!distributionInForce) {
      return Verdict.UNDECIDABLE;
    }
    boolean aboveOne = counter != 0L && counter != 1L; // word64 n > 1
    if (staked) {
      return aboveOne ? Verdict.COUNTER_OVER_INCREMENTED : Verdict.PASS;
    }
    // Absent issuer: upstream refuses whatever n is. An absent entry in an unsettled distribution
    // may be a mark a reorg re-freezes (#149); there only n > 1, refused by both arms, is decided.
    if (settled) {
      return Verdict.NO_COUNTER_FOR_KEY_HASH;
    }
    return aboveOne ? Verdict.COUNTER_OVER_INCREMENTED : Verdict.UNDECIDABLE;
  }

  /**
   * The validator path: count {@code verdict}, log a would-be refusal (rate-limited), and answer
   * whether the header is admitted. It is refused only under {@link #ENFORCE} on a refusing
   * verdict; {@link Verdict#UNDECIDABLE} is always admitted.
   */
  static boolean admit(BlockHeader header, String issuerHex, Verdict verdict) {
    long counter = header.opcertCounter();
    if (verdict == Verdict.UNDECIDABLE) {
      UNDECIDABLE_COUNT.increment();
      if (counter != 0L && counter != 1L) {
        log("validator", header, issuerHex, verdict, "admitted (no distribution to judge)");
      }
      return true;
    }
    if (!verdict.refuses()) {
      return true;
    }
    WOULD_REJECT.increment();
    boolean enforce = ENFORCE;
    log(
        "validator",
        header,
        issuerHex,
        verdict,
        enforce
            ? "REFUSED (-Dcardano.bean.opcert.baseline.enforce=true)"
            : "admitted (count only; -Dcardano.bean.opcert.baseline.enforce=true refuses)");
    return !enforce;
  }

  /**
   * The fast-forward path ({@code PeerHeaderValidator#fastForwardThrough}): headers already on our
   * chain, recorded without the check. Count and log a would-be refusal; never refuse.
   */
  static void observeFastForward(BlockHeader header, String issuerHex, Verdict verdict) {
    if (verdict.refuses()) {
      FAST_FORWARD_WOULD_REJECT.increment();
      log("fast-forward", header, issuerHex, verdict, "recorded (stored header, never refused)");
    }
  }

  /** Validator-path headers upstream would refuse (counted in both modes). */
  public static long wouldRejectCount() {
    return WOULD_REJECT.sum();
  }

  /** Validator-path first-seen headers admitted because the arm could not be chosen. */
  public static long undecidableCount() {
    return UNDECIDABLE_COUNT.sum();
  }

  /** Fast-forwarded stored headers upstream would refuse (recorded anyway). */
  public static long fastForwardWouldRejectCount() {
    return FAST_FORWARD_WOULD_REJECT.sum();
  }

  private static void log(
      String path, BlockHeader header, String issuerHex, Verdict verdict, String outcome) {
    long now = System.nanoTime();
    long last = LAST_LOG_NANOS.get();
    if (now - last < LOG_INTERVAL_NANOS || !LAST_LOG_NANOS.compareAndSet(last, now)) {
      SUPPRESSED.incrementAndGet();
      return;
    }
    String hash;
    try {
      hash = HexFormat.of().formatHex(header.headerHash());
    } catch (RuntimeException unhashable) {
      hash = "?";
    }
    LOG.log(
        System.Logger.Level.WARNING,
        String.format(
            "[multipeer] OCERT_BASELINE %s: issuer %s… slot %d hash %s counter %s (no recorded"
                + " counter): upstream %s — %s; suppressed %d since last line",
            path,
            issuerHex.substring(0, Math.min(12, issuerHex.length())),
            header.slot(),
            hash,
            Long.toUnsignedString(header.opcertCounter()),
            verdict.upstream(header.opcertCounter()),
            outcome,
            SUPPRESSED.getAndSet(0)));
  }
}
