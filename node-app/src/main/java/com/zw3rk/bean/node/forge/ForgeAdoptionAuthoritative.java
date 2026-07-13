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
package com.zw3rk.bean.node.forge;

import com.zw3rk.bean.node.forge.AuthoritativeVerdictCsv.Verdict;
import com.zw3rk.bean.node.forge.ForgeMetricsCsv.ForgedBlock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * The <b>oracle-join</b> at the heart of the authoritative win-rate generator (task #152): given
 * the blocks we forged (from {@code forge-metrics-<net>.csv}) and any verdicts already decided on a
 * prior run, ask the {@link ForgeAdoptionOracle} (#150, Koios/KleioScan) for the on-chain fate of
 * every block that still needs one, and return the merged, complete verdict list.
 *
 * <p>Four rules make it cheap, safe and idempotent:
 *
 * <ul>
 *   <li><b>Idempotent.</b> A prior {@code ADOPTED} verdict (a hash found on-chain — authoritative
 *       at first sight) or a prior <em>confirmed</em> {@code ORPHANED} (the two-strike rule below)
 *       is <em>terminal</em> — a settled block's on-chain fate never changes — so it is reused
 *       verbatim, with no oracle call.
 *   <li><b>Settle window.</b> A block still inside the settle window (too recent to have propagated
 *       / been indexed) is <em>not</em> queried — it would risk a false {@code ORPHANED} from a
 *       not-yet-indexed hash. It is emitted as {@code UNKNOWN} with a blank {@code checked_at} and
 *       re-tried on a later run once it settles.
 *   <li><b>Two-strike ORPHANED (FORGE-2, task #196).</b> The settle window is only the first guard
 *       against Koios indexer lag; a lag longer than the window would otherwise turn a genuinely
 *       adopted block into a terminal {@code ORPHANED} forever. So a <em>single</em> empty ( {@code
 *       ORPHANED}) answer is <b>provisional</b>, not terminal: it is surfaced as pending ( {@code
 *       UNKNOWN}, so the report/#152 pipeline never count it as a confirmed orphan) with the
 *       first-sighting instant remembered in {@code checked_at} (see {@link #ORPHAN_SINCE_PREFIX}),
 *       and re-queried next run. {@code ORPHANED} becomes terminal only on a <em>second</em> empty
 *       answer at least {@code orphanConfirmGap} later; an {@code ADOPTED} arriving in between (
 *       Koios caught up) wins immediately. {@code ADOPTED} therefore stays first-sight-terminal;
 *       only {@code ORPHANED} is deferred.
 *   <li><b>Fail-soft.</b> The oracle already maps every ambiguity to {@code UNKNOWN} (never a false
 *       {@code ORPHANED}); such a block keeps its {@code checked_at} stamp but is re-queried next
 *       run — while preserving any provisional-orphan sighting so a transient blip between two
 *       empty answers cannot reset the strike count.
 * </ul>
 *
 * <p>Only the blocks that actually hit the oracle invoke {@code throttle} (a public rate-limit is
 * gentle when a steady-state run only queries the 1–2 newly-settled forges).
 */
public final class ForgeAdoptionAuthoritative {

  private ForgeAdoptionAuthoritative() {}

  /**
   * Whether a block forged at {@code slot} is old enough to have a trustworthy on-chain verdict.
   */
  @FunctionalInterface
  public interface SettlePredicate {
    boolean settled(long slot);
  }

  /**
   * Merge prior verdicts with fresh oracle queries for every forged block, honouring idempotency
   * and the settle window. Returns one {@link Verdict} per forged block (keyed on hash), in the
   * input order.
   *
   * @param forged the forged blocks (typically slot-ordered) to reach a verdict for
   * @param prior verdicts from a previous run, keyed by normalized hash (see {@link
   *     AuthoritativeVerdictCsv#readByHash})
   * @param settled whether a block's slot is past the settle window
   * @param oracle the authoritative on-chain oracle (#150)
   * @param checkedAt supplies the ISO-8601 UTC instant stamped on a freshly-queried verdict — also
   *     the wall-clock "now" the two-strike gap is measured against
   * @param throttle invoked once after each block that actually hit the oracle (rate-limit
   *     courtesy)
   * @param orphanConfirmGap the minimum wall-clock gap between the two empty ({@code ORPHANED})
   *     answers that confirm a terminal {@code ORPHANED} (FORGE-2). A single empty answer, or a
   *     second one sooner than this, stays provisional (pending)
   */
  public static List<Verdict> refresh(
      List<ForgedBlock> forged,
      Map<String, Verdict> prior,
      SettlePredicate settled,
      ForgeAdoptionOracle oracle,
      Supplier<String> checkedAt,
      Runnable throttle,
      Duration orphanConfirmGap) {
    List<Verdict> out = new ArrayList<>(forged.size());
    for (ForgedBlock b : forged) {
      String key = AuthoritativeVerdictCsv.canonHash(b.hash());
      String hashKey = key == null ? b.hash() : key;
      Verdict known = key == null ? null : prior.get(key);
      // Idempotent: a prior ADOPTED (first-sight authoritative) or a prior CONFIRMED ORPHANED (two
      // empty answers a gap apart, below) is terminal — a settled block's fate never changes. A
      // provisional orphan is persisted as UNKNOWN (see below), so it is NOT caught here and is
      // correctly re-queried.
      if (known != null && known.status() != AdoptionStatus.UNKNOWN) {
        out.add(new Verdict(b.blockNo(), key, known.status(), known.checkedAt()));
        continue;
      }
      // Settle window (guard #1): too recent to trust — emit pending (blank checked_at), do not
      // query. Guards against a false ORPHANED on a hash the chain has simply not indexed yet.
      if (!settled.settled(b.slot())) {
        out.add(new Verdict(b.blockNo(), hashKey, AdoptionStatus.UNKNOWN, ""));
        continue;
      }
      // Settled + undecided (new block, a provisional orphan, or a prior UNKNOWN worth retrying):
      // ask the oracle. It fail-softs every ambiguity to UNKNOWN — never a false ORPHANED (#150).
      AdoptionStatus status = oracle.verdict(b.blockNo(), b.hash());
      throttle.run();
      String now = checkedAt.get();
      Verdict decided =
          switch (status) {
            // ADOPTED is first-sight terminal: a hash found on-chain is authoritative immediately,
            // and wins even over a prior provisional-orphan sighting (Koios caught up).
            case ADOPTED -> new Verdict(b.blockNo(), hashKey, AdoptionStatus.ADOPTED, now);
            // FORGE-2 two-strike (guard #2): an empty answer is provisional until confirmed a gap
            // later — Koios lag manifests as an empty result that clears within minutes.
            case ORPHANED -> orphanVerdict(b.blockNo(), hashKey, known, now, orphanConfirmGap);
            // Fail-soft: preserve a provisional-orphan strike through a transient blip (so a later
            // empty answer can still confirm); otherwise a plain stamped, re-queryable UNKNOWN.
            case UNKNOWN ->
                isProvisionalOrphan(known)
                    ? new Verdict(b.blockNo(), hashKey, AdoptionStatus.UNKNOWN, known.checkedAt())
                    : new Verdict(b.blockNo(), hashKey, AdoptionStatus.UNKNOWN, now);
          };
      out.add(decided);
    }
    return out;
  }

  /**
   * The {@code checked_at} sentinel prefix for a <b>provisional orphan</b>: one empty ({@code
   * ORPHANED}) answer seen, awaiting a confirming second. The verdict is persisted as {@link
   * AdoptionStatus#UNKNOWN} (so the report / #152 pipeline count it as pending, not a confirmed
   * orphan — and the frozen {@code block_no,hash,status,checked_at} schema is untouched), with the
   * ISO-8601 instant of the first sighting stored after this prefix so the next run can measure the
   * confirm-gap.
   */
  static final String ORPHAN_SINCE_PREFIX = "orphan-since:";

  /**
   * Decide an empty ({@code ORPHANED}) oracle answer under the two-strike rule: terminal {@code
   * ORPHANED} only if this is a second empty answer at least {@code gap} after the first sighting;
   * otherwise a provisional (pending) verdict that records the first-sighting instant.
   */
  private static Verdict orphanVerdict(
      long blockNo, String hashKey, Verdict known, String now, Duration gap) {
    Instant nowInstant = parseInstant(now);
    Instant firstSeen =
        orphanSince(known); // an earlier provisional sighting, or null (first strike)
    if (firstSeen == null) {
      firstSeen = nowInstant; // this empty answer is the first strike
    }
    boolean confirmed =
        nowInstant != null
            && firstSeen != null
            && !Duration.between(firstSeen, nowInstant).minus(gap).isNegative();
    if (confirmed) {
      // Second strike, >= gap after the first: a genuine orphan, not indexer lag. Terminal
      // ORPHANED.
      return new Verdict(blockNo, hashKey, AdoptionStatus.ORPHANED, now);
    }
    // First strike (or a second still inside the gap): stay provisional, remembering the first
    // sighting so a later run can confirm. An unparseable clock leaves firstSeen null → never
    // confirms (a safe fail-soft: we would rather re-ask than lock a false ORPHANED).
    String since = firstSeen != null ? firstSeen.toString() : now;
    return new Verdict(blockNo, hashKey, AdoptionStatus.UNKNOWN, ORPHAN_SINCE_PREFIX + since);
  }

  /** Whether {@code v} is a provisional orphan (one empty answer seen, awaiting confirmation). */
  private static boolean isProvisionalOrphan(Verdict v) {
    return v != null
        && v.status() == AdoptionStatus.UNKNOWN
        && v.checkedAt() != null
        && v.checkedAt().startsWith(ORPHAN_SINCE_PREFIX);
  }

  /** The first-orphan-sighting instant carried by a provisional-orphan verdict, or {@code null}. */
  private static Instant orphanSince(Verdict v) {
    if (!isProvisionalOrphan(v)) {
      return null;
    }
    return parseInstant(v.checkedAt().substring(ORPHAN_SINCE_PREFIX.length()));
  }

  /** Parse an ISO-8601 instant, or {@code null} for a blank/non-ISO stamp (never in production). */
  private static Instant parseInstant(String iso) {
    if (iso == null || iso.isBlank()) {
      return null;
    }
    try {
      return Instant.parse(iso.trim());
    } catch (RuntimeException e) {
      return null;
    }
  }
}
