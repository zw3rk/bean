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
package com.zw3rk.bean.node.leios;

import com.zw3rk.bean.node.EbFoldingBlockSink.CertVerdict;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * The record of what local Leios certificate verification concluded, per certifying block.
 *
 * <p><b>Observe only (owner decision 2026-09-27).</b> bean's committee is not proven equal to the
 * network's, so no node acts on its own verdict by default: every certified closure folds, as it
 * did before L-CERT, and this class counts what verification would have said. The gate for acting
 * on the verdict is a real magic-164 CertRB fixture with its ledger state and a live verified-ratio
 * soak (C4); until then {@code -Dcardano.bean.leios.cert.enforce} is the only way to act on it.
 *
 * <p>One instance is shared by every fold sink on a node (UTxO, σ, governance). The verdict is
 * computed once per certifying block and cached, so a block seen by three sinks costs one pairing
 * and counts once. {@link #rollbackTo} drops verdicts for blocks after that slot. The evidence book
 * drops those certificates on the same rollback, and the supplier is what records them; a cached
 * verdict would skip that recording when the same block is adopted again.
 */
public final class LeiosCertObservation {

  private static final System.Logger LOG = System.getLogger(LeiosCertObservation.class.getName());

  /** Certifying blocks whose verdict is remembered; far more than any rollback depth in flight. */
  private static final int REMEMBERED = 512;

  /** A verdict and the slot of the block that carried it, so a rollback can drop both together. */
  private record Remembered(CertVerdict verdict, long certifyingSlot) {}

  private final Map<String, Remembered> byBlock =
      new LinkedHashMap<>(64, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Remembered> eldest) {
          return size() > REMEMBERED;
        }
      };

  private final AtomicLong verified = new AtomicLong();
  private final AtomicLong localInvalid = new AtomicLong();
  private final AtomicLong noCommittee = new AtomicLong();
  private final AtomicLong malformed = new AtomicLong();
  private final AtomicLong error = new AtomicLong();

  /**
   * The verdict for the certificate carried by {@code certBlockHex} at {@code certifyingSlot}:
   * computed by {@code verify} the first time this block is seen, counted then, and returned from
   * the cache afterwards. {@code certifyingSlot} is what {@link #rollbackTo} matches.
   */
  public CertVerdict observe(
      String certBlockHex, long certifyingSlot, Supplier<CertVerdict> verify) {
    synchronized (byBlock) {
      Remembered known = byBlock.get(certBlockHex);
      if (known != null) {
        return known.verdict();
      }
    }
    CertVerdict verdict;
    try {
      verdict = verify.get();
    } catch (RuntimeException failed) {
      // R1: building the committee can throw (parameters, seating, Math.addExact). Observation
      // must never cost the block: count it as its own class and treat it as UNVERIFIABLE, so
      // MONITOR folds as before and ENFORCE rejects as for any other unverified certificate.
      long n = error.incrementAndGet();
      if (Long.bitCount(n) == 1) {
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "🌿 Leios cert (observe-only): block %s — verification FAILED (%s); treated as"
                    + " UNVERIFIABLE. %s",
                shortHex(certBlockHex), failed, statusLine()));
      }
      synchronized (byBlock) {
        byBlock.putIfAbsent(certBlockHex, new Remembered(CertVerdict.UNVERIFIABLE, certifyingSlot));
      }
      return CertVerdict.UNVERIFIABLE;
    }
    synchronized (byBlock) {
      Remembered raced = byBlock.putIfAbsent(certBlockHex, new Remembered(verdict, certifyingSlot));
      if (raced != null) {
        return raced.verdict(); // another sink got here first and already counted it
      }
    }
    long n =
        switch (verdict) {
          case VALID -> verified.incrementAndGet();
          case INVALID -> localInvalid.incrementAndGet();
          case UNVERIFIABLE -> noCommittee.incrementAndGet();
        };
    if (verdict != CertVerdict.VALID && Long.bitCount(n) == 1) { // 1, 2, 4, 8, …
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "🌿 Leios cert (observe-only): block %s — %s. The closure folds anyway; bean's"
                  + " committee is not proven equal to the network's. %s",
              shortHex(certBlockHex),
              verdict == CertVerdict.INVALID
                  ? "the certificate does NOT verify against bean's committee"
                  : "no committee to verify against",
              statusLine()));
    }
    return verdict;
  }

  /**
   * A structurally inconsistent block: {@code leios_certified} disagrees with the body's
   * certificate segment, or a certifying block has no parent. Counted once per block.
   *
   * @return {@code true} the first time this block is reported, {@code false} for a repeat
   */
  public boolean malformed(String certBlockHex, long certifyingSlot, String what) {
    synchronized (byBlock) {
      if (byBlock.putIfAbsent(
              "malformed/" + certBlockHex, new Remembered(CertVerdict.INVALID, certifyingSlot))
          != null) {
        return false;
      }
    }
    long n = malformed.incrementAndGet();
    if (Long.bitCount(n) == 1) {
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "🌿 Leios cert (observe-only): block %s %s — applied as before. %s",
              shortHex(certBlockHex), what, statusLine()));
    }
    return true;
  }

  /**
   * Forget verdicts whose certifying block is after {@code slot}. The same cutoff as {@link
   * LeiosSeatEvidenceBook#rollbackTo}: a certificate in a rolled-back block is no longer evidence,
   * and adopting that block again must call {@code verify} so the book can record it again.
   */
  public void rollbackTo(long slot) {
    synchronized (byBlock) {
      byBlock.entrySet().removeIf(e -> e.getValue().certifyingSlot() > slot);
    }
  }

  public long verifiedCount() {
    return verified.get();
  }

  public long localInvalidCount() {
    return localInvalid.get();
  }

  public long noCommitteeCount() {
    return noCommittee.get();
  }

  public long malformedCount() {
    return malformed.get();
  }

  /** Verifications that threw, each treated as UNVERIFIABLE (not counted as no-committee). */
  public long errorCount() {
    return error.get();
  }

  /** For the periodic status line. Every counter prints its zero. */
  public String statusLine() {
    return "leios-cert (observe-only): verified="
        + verified.get()
        + " local-invalid="
        + localInvalid.get()
        + " no-committee="
        + noCommittee.get()
        + " malformed="
        + malformed.get()
        + " error="
        + error.get();
  }

  private static String shortHex(String hex) {
    return hex.length() > 8 ? hex.substring(0, 8) : hex;
  }
}
