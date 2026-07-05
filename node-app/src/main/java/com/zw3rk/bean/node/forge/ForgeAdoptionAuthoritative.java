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
 * <p>Three rules make it cheap, safe and idempotent:
 *
 * <ul>
 *   <li><b>Idempotent.</b> A prior {@code ADOPTED}/{@code ORPHANED} verdict is <em>terminal</em> —
 *       a settled block's on-chain fate never changes — so it is reused verbatim, with no oracle
 *       call.
 *   <li><b>Settle window.</b> A block still inside the settle window (too recent to have propagated
 *       / been indexed) is <em>not</em> queried — it would risk a false {@code ORPHANED} from a
 *       not-yet-indexed hash. It is emitted as {@code UNKNOWN} with a blank {@code checked_at} and
 *       re-tried on a later run once it settles.
 *   <li><b>Fail-soft.</b> The oracle already maps every ambiguity to {@code UNKNOWN} (never a false
 *       {@code ORPHANED}); such a block keeps its {@code checked_at} stamp but is re-queried next
 *       run.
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
   * @param checkedAt supplies the ISO-8601 timestamp stamped on a freshly-queried verdict
   * @param throttle invoked once after each block that actually hit the oracle (rate-limit
   *     courtesy)
   */
  public static List<Verdict> refresh(
      List<ForgedBlock> forged,
      Map<String, Verdict> prior,
      SettlePredicate settled,
      ForgeAdoptionOracle oracle,
      Supplier<String> checkedAt,
      Runnable throttle) {
    List<Verdict> out = new ArrayList<>(forged.size());
    for (ForgedBlock b : forged) {
      String key = AuthoritativeVerdictCsv.canonHash(b.hash());
      Verdict known = key == null ? null : prior.get(key);
      // Idempotent: a prior ADOPTED/ORPHANED is terminal — a settled block's fate never changes.
      if (known != null && known.status() != AdoptionStatus.UNKNOWN) {
        out.add(new Verdict(b.blockNo(), key, known.status(), known.checkedAt()));
        continue;
      }
      // Settle window: too recent to trust — emit pending (blank checked_at), do not query. This is
      // the guard against a false ORPHANED on a hash the chain has simply not indexed yet.
      if (!settled.settled(b.slot())) {
        out.add(new Verdict(b.blockNo(), key == null ? b.hash() : key, AdoptionStatus.UNKNOWN, ""));
        continue;
      }
      // Settled + undecided (new block, or a prior UNKNOWN worth retrying): ask the oracle. The
      // oracle fail-softs every ambiguity to UNKNOWN — never a false ORPHANED (#150).
      AdoptionStatus status = oracle.verdict(b.blockNo(), b.hash());
      throttle.run();
      out.add(new Verdict(b.blockNo(), key == null ? b.hash() : key, status, checkedAt.get()));
    }
    return out;
  }
}
