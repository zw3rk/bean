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
package com.zw3rk.bean.ledger.conway;

import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

/**
 * The mempool's <b>tx-count-cap capacity policy</b>: the one seam through which every generation of
 * at-cap behaviour answers "the pool is at {@code maxTxCount} and the candidate fits the byte
 * budget — now what?".
 *
 * <p>Four generations coexist, each superseding an earlier one on a specific path. They were grown
 * one at a time against live evidence from the magic-164 stress producer and are composed here as a
 * fixed <b>SUPERSEDES chain</b>, most-specific first, built once by {@link #chain()}:
 *
 * <ol>
 *   <li><b>I6</b> {@link AtCapIncrementalShed} — the at-cap INCREMENTAL shed (2026-08-30). Armed,
 *       it governs the pure count-cap case outright: evict the oldest shed-eligible root plus its
 *       dependent closure in O(closure). Explicitly supersedes I5 and never falls through to the
 *       O(pool) legacy shed for this case. Carries its own I8 (leaf fallback) and I9 (root-probe
 *       budget) refinements.
 *   <li><b>I5</b> {@link AtCapReject} — the at-cap reject policy (2026-08-29). Armed, the pure
 *       count-cap case is rejected in O(candidate) — stock cardano-node semantics. Superseded by I6
 *       when both are armed; I6 degrades to exactly this reject wherever it cannot shed in bounds.
 *   <li><b>I3</b> {@link NoVictimFastExit} — PERF-15's full-mode twin. Unconditional: at the cap
 *       with nothing shed-eligible the rejection is decidable in O(1), <em>before</em> {@code
 *       admitWithEviction} copies the pool and hex-scans every held txid under the monitor.
 *       Byte-identical to the slow path, so it only shortcuts work, never a verdict.
 *   <li><b>I1</b> {@link ShedOrder} — the total shed order, and the chain's tail. It defines
 *       <em>which</em> held transactions may be shed at all (the predicate I3 tests and I6's root
 *       walk obeys) and in which order the legacy O(pool) shed picks victims. With its reserve at 0
 *       (the default) it is exactly the pre-I1 "Fix 2 / PERF-15" order — non-local only — so the
 *       disarmed chain is byte-for-byte the original behaviour.
 * </ol>
 *
 * <p><b>Why an interface and not five interleaved {@code if}s.</b> The precedence between the
 * generations is the load-bearing part: it decides accept-vs-reject on a live block producer, so it
 * is consensus-visible. Expressed as a chain it is stated once, in {@link #chain()}, and every
 * question the admit path asks — the action, the eligibility predicate, the local shed budget, the
 * victim order, the reject reason — resolves through that same order by construction. Each
 * generation's rationale lives with the two or three lines of code it owns.
 *
 * <p><b>Cost.</b> The chain is built once per mempool and is immutable in shape; only the armed
 * flags mutate. Every method is allocation-free except {@link #selectVictims} (which already
 * allocated its result list) and {@link #countCapReason} (called only on a reject, which already
 * allocated its reason string). Each link is monomorphic, so the JIT inlines the whole walk; the
 * fits-without-eviction admit path never consults the policy at all.
 *
 * <p>Not synchronized. Every method is called with the {@link Mempool} monitor held, except the
 * lock-free {@link AtCapIncrementalShed#armed()} read (see {@code Mempool.atCapShedOldestArmed}).
 */
interface CapacityPolicy {

  /**
   * The held-set facts a capacity generation reads. {@link Mempool} supplies one instance for its
   * lifetime, so consulting the policy allocates nothing.
   */
  interface Pool {
    /** The hard tx-count shed-cap; 0 disables it. Only ever read to name a rejection. */
    long maxTxCount();

    /** How many transactions are held. */
    int heldCount();

    /** How many held transactions are local-origin (the operator's own N2C submissions). */
    int localHeldCount();

    /** Whether the held transaction with this id hex is local-origin. */
    boolean localOrigin(String idHex);

    /** Whether the held transaction with this id hex has been served to at least one peer. */
    boolean diffused(String idHex);
  }

  /** Which admit path is asking — the two have different pre-validation exits. */
  enum Path {
    /** Full validation with a UTxO overlay ({@code admitWithEviction} is the legacy fallback). */
    FULL,
    /** Relaxed (witness-only) mode: no overlay, so no cascade and a later no-victim check. */
    RELAXED
  }

  /** What the pure count-cap case resolves to. The caller executes it; the policy only decides. */
  enum Decision {
    /** I6: shed incrementally (oldest root + closure, or the I8 leaf) and admit. */
    SHED_INCREMENTAL,
    /** I5/I3: reject the candidate in O(candidate), pool bit-for-bit unchanged. */
    REJECT,
    /** No generation claims the case: take the legacy O(pool) eviction path. */
    EVICT_LEGACY
  }

  /**
   * The single decision: what the pure count-cap case does on {@code path}. Called only when the
   * pool is at the tx-count cap AND the candidate fits the byte budget — byte-budget pressure is
   * the #135 anti-wedge's business and never reaches here.
   */
  Decision decide(Pool pool, Path path);

  /**
   * How many <b>local-origin</b> held transactions this policy permits shedding. 0 under the
   * default absolute never-shed-local rule; {@code localCount - reserve} once I1's reserve is
   * armed.
   */
  int localShedBudget(Pool pool);

  /**
   * Select up to {@code needed} victim tx-id hexes from {@code candidates} (oldest-first, arrival
   * order) under this policy's shed order. Returns fewer than {@code needed} when infeasible; the
   * caller must then reject with nothing evicted (decide-then-commit, POOL-01). Purely a read.
   */
  List<String> selectVictims(Pool pool, List<Mempool.Tx> candidates, int needed);

  /**
   * The count-cap rejection text. ONE resolution site, walked in the same SUPERSEDES order, so
   * every reject path emits the byte-identical string and it always names the generation that
   * actually governed the refusal.
   */
  String countCapReason(Pool pool);

  /**
   * Is ANY held transaction shed-eligible under the resolved shed order? The base tier is non-local
   * (relayed) transactions; I1's reserve adds the locals beyond it. O(1) — two size reads plus the
   * budget arithmetic — because this is the backpressure path, which must cost less than acceptance
   * (PERF-15).
   */
  default boolean anySheddable(Pool pool) {
    return pool.localHeldCount() < pool.heldCount() || localShedBudget(pool) > 0;
  }

  /**
   * The four generations composed, plus the resolved policy they form. Every {@link CapacityPolicy}
   * method delegates to the head ({@link #atCapShed}, I6), so asking the chain a question walks the
   * SUPERSEDES order by construction. The named components exist so the owner can reach the knobs a
   * single generation owns without re-stating that order anywhere else.
   */
  record Chain(
      AtCapIncrementalShed atCapShed,
      AtCapReject atCapReject,
      NoVictimFastExit noVictimFastExit,
      ShedOrder shedOrder)
      implements CapacityPolicy {

    @Override
    public Decision decide(Pool pool, Path path) {
      return atCapShed.decide(pool, path);
    }

    @Override
    public int localShedBudget(Pool pool) {
      return atCapShed.localShedBudget(pool);
    }

    @Override
    public List<String> selectVictims(Pool pool, List<Mempool.Tx> candidates, int needed) {
      return atCapShed.selectVictims(pool, candidates, needed);
    }

    @Override
    public String countCapReason(Pool pool) {
      return atCapShed.countCapReason(pool);
    }
  }

  /**
   * Owner Decision 5B: the consolidated at-cap posture switch, read from {@code
   * -Dcardano.bean.mempool.atCapPolicy} (case-insensitive, surrounding whitespace ignored).
   *
   * <ul>
   *   <li>{@code SHED} (the default): the new bounded-shed posture — I6 armed, I8 armed, and a
   *       sane bounded I9 root-probe budget of {@value #DEFAULT_SHED_ROOT_PROBE_BUDGET} unless
   *       {@code cardano.bean.mempool.shedRootProbeBudget} is explicitly set (an explicit {@code
   *       0} keeps the walk unbounded).
   *   <li>{@code REJECT}: stock {@code cardano-node} O(1) hard-reject — {@code atCapReject}
   *       armed, {@code atCapShedOldest} disarmed.
   *   <li>{@code LEGACY}: the legacy O(pool) eviction path — {@code atCapShedOldest} and {@code
   *       atCapReject} both disarmed.
   * </ul>
   *
   * <p><b>Malformed values fail fast.</b> An explicitly set {@code atCapPolicy} that is none of
   * {@code shed}, {@code reject}, {@code legacy} (case-insensitive) throws {@link
   * IllegalArgumentException} from {@link #resolveAtCapPolicy()} and {@link #chain()} — loud at
   * startup instead of a silently misconfigured producer. An unset property never throws: it
   * falls back to the legacy-aware default below.
   *
   * <p><b>Backward compatibility with the explicit legacy flags</b> ({@code
   * cardano.bean.mempool.atCapShedOldest}, {@code atCapShedLeafFallback}, {@code atCapReject},
   * {@code shedRootProbeBudget}; {@code localShedReserve} is orthogonal and always honored
   * as-is):
   *
   * <ul>
   *   <li>When {@code atCapPolicy} is explicitly set, it sets the base posture above; any legacy
   *       flag that is <em>explicitly present</em> ({@code System.getProperty(...) != null})
   *       still overrides its own knob (e.g. {@code atCapPolicy=shed} with an explicit {@code
   *       atCapShedOldest=false} stays disarmed).
   *   <li>When {@code atCapPolicy} is unset, the legacy flags rule exactly as before: {@code
   *       atCapReject=true} with {@code atCapShedOldest} unset arms the reject; an explicit
   *       {@code atCapShedOldest=false} disarms to the legacy path; an explicit {@code
   *       atCapShedOldest=true} arms the shed.
   *   <li>When {@code atCapPolicy} AND all four at-cap legacy flags are unset, the default is
   *       {@code SHED} (I6 + I8 armed, probe budget {@value #DEFAULT_SHED_ROOT_PROBE_BUDGET}).
   * </ul>
   */
  public enum AtCapPolicy {
    /** Bounded oldest-first shed (I6), with the leaf fallback (I8) and a bounded probe budget. */
    SHED,
    /** Stock O(1) hard-reject (I5); the shed is disarmed. */
    REJECT,
    /** The legacy O(pool) eviction path; shed and reject are both disarmed. */
    LEGACY
  }

  /** System property selecting the {@link AtCapPolicy}; unset means the legacy-aware default. */
  String AT_CAP_POLICY_PROPERTY = "cardano.bean.mempool.atCapPolicy";

  /** System property arming the I6 at-cap shed. */
  String AT_CAP_SHED_OLDEST_PROPERTY = "cardano.bean.mempool.atCapShedOldest";

  /** System property arming the I8 leaf fallback. */
  String AT_CAP_SHED_LEAF_FALLBACK_PROPERTY = "cardano.bean.mempool.atCapShedLeafFallback";

  /** System property arming the I5 at-cap reject. */
  String AT_CAP_REJECT_PROPERTY = "cardano.bean.mempool.atCapReject";

  /** System property bounding the I9 shed-root walk ({@code 0} = unbounded). */
  String SHED_ROOT_PROBE_BUDGET_PROPERTY = "cardano.bean.mempool.shedRootProbeBudget";

  /** The I9 root-probe budget the SHED posture applies unless explicitly overridden. */
  int DEFAULT_SHED_ROOT_PROBE_BUDGET = 256;

  /**
   * Parse an explicitly set {@code atCapPolicy} value (case-insensitive, whitespace ignored).
   *
   * @throws IllegalArgumentException when the value is none of {@code shed}, {@code reject},
   *     {@code legacy} — fail fast instead of running a misconfigured producer.
   */
  private static AtCapPolicy parseAtCapPolicy(String raw) {
    switch (raw.trim().toLowerCase(Locale.ROOT)) {
      case "shed":
        return AtCapPolicy.SHED;
      case "reject":
        return AtCapPolicy.REJECT;
      case "legacy":
        return AtCapPolicy.LEGACY;
      default:
        throw new IllegalArgumentException(
            "cardano.bean.mempool.atCapPolicy must be one of shed, reject, legacy"
                + " (case-insensitive); got: '"
                + raw
                + "'");
    }
  }

  /**
   * Resolve the effective at-cap posture: the explicit {@code atCapPolicy} when set (fail-fast
   * on a malformed value — see {@link AtCapPolicy}), otherwise the legacy-aware default — the
   * armed legacy flags when any at-cap flag is explicitly present, else {@link AtCapPolicy#SHED}.
   * Reports the <em>base</em> posture; when {@code atCapPolicy} is set, explicitly present
   * legacy flags may still override individual knobs — see {@link #chain()}.
   */
  static AtCapPolicy resolveAtCapPolicy() {
    String raw = System.getProperty(AT_CAP_POLICY_PROPERTY);
    if (raw != null) {
      return parseAtCapPolicy(raw);
    }
    boolean shedSet = System.getProperty(AT_CAP_SHED_OLDEST_PROPERTY) != null;
    boolean leafSet = System.getProperty(AT_CAP_SHED_LEAF_FALLBACK_PROPERTY) != null;
    boolean rejectSet = System.getProperty(AT_CAP_REJECT_PROPERTY) != null;
    boolean probeSet = System.getProperty(SHED_ROOT_PROBE_BUDGET_PROPERTY) != null;
    boolean shedArmed;
    boolean rejectArmed;
    if (!shedSet && !leafSet && !rejectSet && !probeSet) {
      shedArmed = true; // the new default: SHED (I6 + I8, probe budget 256 — see chain())
      rejectArmed = false;
    } else {
      shedArmed = Boolean.getBoolean(AT_CAP_SHED_OLDEST_PROPERTY);
      rejectArmed = Boolean.getBoolean(AT_CAP_REJECT_PROPERTY);
    }
    // The label follows the effective verdict: an armed shed governs (it supersedes the
    // reject), otherwise an armed reject, otherwise the legacy path.
    if (shedArmed) {
      return AtCapPolicy.SHED;
    }
    return rejectArmed ? AtCapPolicy.REJECT : AtCapPolicy.LEGACY;
  }

  /**
   * Build the SUPERSEDES chain. <b>This declaration order is the policy</b>: most-specific first,
   * I6 → I5 → I3 → I1, each generation deferring to the next for everything it does not own.
   *
   * <p>The chain then applies {@link AtCapPolicy}: the explicit {@code atCapPolicy} sets the base
   * posture with explicitly present legacy flags overriding their own knobs; with no explicit
   * {@code atCapPolicy} and no explicit at-cap legacy flag the SHED default is armed.
   */
  static Chain chain() {
    ShedOrder i1 = new ShedOrder(); // the tail: which transactions may be shed, and in what order
    NoVictimFastExit i3 = new NoVictimFastExit(i1); // the unconditional O(1) full-mode exit
    AtCapReject i5 = new AtCapReject(i3); // supersedes I3 when armed
    AtCapIncrementalShed i6 = new AtCapIncrementalShed(i5); // supersedes I5 when armed
    applyAtCapPolicy(i6, i5);
    return new Chain(i6, i5, i3, i1);
  }

  /**
   * Apply {@link AtCapPolicy} to a freshly built chain, whose generations already read the
   * explicit legacy flags in their constructors. Only knobs WITHOUT an explicitly present
   * legacy property are touched here, so explicit flags always win.
   */
  private static void applyAtCapPolicy(AtCapIncrementalShed i6, AtCapReject i5) {
    String raw = System.getProperty(AT_CAP_POLICY_PROPERTY);
    if (raw != null) {
      AtCapPolicy base = parseAtCapPolicy(raw); // fail fast on a malformed explicit value
      switch (base) {
        case SHED:
          if (System.getProperty(AT_CAP_SHED_OLDEST_PROPERTY) == null) {
            i6.arm(true);
          }
          if (System.getProperty(AT_CAP_SHED_LEAF_FALLBACK_PROPERTY) == null) {
            i6.armLeafFallback(true);
          }
          if (System.getProperty(SHED_ROOT_PROBE_BUDGET_PROPERTY) == null) {
            i6.setRootProbeBudget(DEFAULT_SHED_ROOT_PROBE_BUDGET);
          }
          break;
        case REJECT:
          if (System.getProperty(AT_CAP_SHED_OLDEST_PROPERTY) == null) {
            i6.arm(false);
          }
          if (System.getProperty(AT_CAP_REJECT_PROPERTY) == null) {
            i5.arm(true);
          }
          break;
        case LEGACY:
          if (System.getProperty(AT_CAP_SHED_OLDEST_PROPERTY) == null) {
            i6.arm(false);
          }
          if (System.getProperty(AT_CAP_REJECT_PROPERTY) == null) {
            i5.arm(false);
          }
          break;
      }
      return;
    }
    if (System.getProperty(AT_CAP_SHED_OLDEST_PROPERTY) == null
        && System.getProperty(AT_CAP_SHED_LEAF_FALLBACK_PROPERTY) == null
        && System.getProperty(AT_CAP_REJECT_PROPERTY) == null
        && System.getProperty(SHED_ROOT_PROBE_BUDGET_PROPERTY) == null) {
      i6.arm(true);
      i6.armLeafFallback(true);
      i6.setRootProbeBudget(DEFAULT_SHED_ROOT_PROBE_BUDGET);
    }
    // Otherwise at least one at-cap legacy flag is explicit, and the constructors above already
    // honored every explicit flag: nothing to do.
  }

  /** Shared delegation: a generation answers only the questions it owns and defers the rest. */
  abstract class Generation implements CapacityPolicy {
    /** The next, less specific generation. Never null — {@link ShedOrder} terminates the chain. */
    final CapacityPolicy next;

    Generation(CapacityPolicy next) {
      this.next = next;
    }

    @Override
    public Decision decide(Pool pool, Path path) {
      return next.decide(pool, path);
    }

    @Override
    public int localShedBudget(Pool pool) {
      return next.localShedBudget(pool);
    }

    @Override
    public List<String> selectVictims(Pool pool, List<Mempool.Tx> candidates, int needed) {
      return next.selectVictims(pool, candidates, needed);
    }

    @Override
    public String countCapReason(Pool pool) {
      return next.countCapReason(pool);
    }
  }

  /**
   * I6 (the at-cap INCREMENTAL shed; magic-164 stress producer, 2026-08-30): when armed, a NEW
   * transaction arriving while the pool sits at the tx-count cap (byte budget fitting) is admitted
   * by evicting the <b>oldest</b> shed-eligible transaction — plus its dependent closure — in time
   * bounded by that closure, not by the pool.
   *
   * <p>Why: I5's {@link AtCapReject} fixed the at-cap admission convoy but stops the pool churning
   * entirely — on magic-164 confirmations run ~5&nbsp;tx/s, so a full pool never drains on its own,
   * and the TTL backstop expires whole arrival cohorts at once (measured live at {@code
   * maxAgeSlots=30}: {@code kept=2465} &rarr; {@code kept=0 dropped=2498} 62&nbsp;ms later), making
   * outbound diffusion bursty by construction. Continuous oldest-first churn keeps a steady stream
   * of fresh txids to announce — the quantity outbound diffusion is bounded by.
   *
   * <p>How it stays bounded AND sound: removing a held transaction can only invalidate its
   * <em>dependents</em> — the held transactions that transitively read its outputs — because the
   * working overlay layers exactly the held set's tombstones and outputs, and the account/cert/gov
   * pass state is position-independent of any transaction that carries none of it. So the shed (i)
   * picks the oldest root whose removal is policy-permitted AND pass-state-free ({@code
   * Mempool.touchesPassState}), (ii) collects its dependent closure through the R1 watched-input
   * index ({@code Mempool.watchedInputRefs} — set members are the readers), (iii) undoes exactly
   * the closure's overlay contributions in place, journaling each touched key for a bit-for-bit
   * restore if the candidate is then rejected (POOL-01 hazard i), and (iv) commits through the
   * store funnels. Measured at 10&nbsp;k depth this replaces the legacy 60&nbsp;ms / 89&nbsp;MB
   * O(pool) scratch replay per admission with O(closure) work.
   *
   * <p>Policy narrowings vs the legacy shed, deliberate and bounded: victims are strictly
   * oldest-first among shed-eligible transactions (no diffused-local tiering — continuous arrival-
   * order churn is the point); a transaction touching pass-replayed state (withdrawals,
   * certificates, governance) is never a shed <em>root</em> (the walk skips it), and a closure that
   * contains one aborts to the same O(1) reject I5 produces — never to the O(pool) legacy shed.
   * Byte-budget pressure still takes the legacy eviction path (the #135 anti-wedge), a duplicate is
   * still accepted idempotently, and below the cap nothing changes.
   *
   * <p><b>Composition: when both this and {@link AtCapReject} are armed, this policy wins</b> — it
   * sits ahead of I5 in the chain, so the pure count-cap case sheds incrementally, and wherever it
   * cannot (no eligible root, a pass-state-coupled closure, a closure past {@code MAX_EVICTIONS})
   * the caller degrades to exactly the I5-style bounded reject. Default OFF ({@code
   * -Dcardano.bean.mempool.atCapShedOldest} / {@code Mempool.setAtCapShedOldest}): today's
   * behaviour byte-for-byte.
   */
  final class AtCapIncrementalShed extends Generation {
    private volatile boolean armed = Boolean.getBoolean("cardano.bean.mempool.atCapShedOldest");

    /**
     * I8 ({@code -Dcardano.bean.mempool.atCapShedLeafFallback}, default off): when this armed
     * at-cap shed cannot shed the OLDEST root within its bounds — its dependent closure exceeds
     * {@code MAX_EVICTIONS} or is coupled to pass state — fall back to evicting the newest
     * shed-eligible <b>leaf</b> instead of rejecting the candidate: a held transaction none of
     * whose outputs is read by another held transaction, i.e. a dependent closure of exactly one,
     * undone with the same journal mechanics in O(1).
     *
     * <p><b>Why.</b> The 2026-08-29 magic-164 flood wove the whole pool into one dependency closure
     * (each 45 s wave chains onto the previous; braid transactions merge the per-wallet chains), so
     * the oldest root's closure spanned most of the 10,000-tx pool. The I6 shed then found "no
     * victim sheddable within its bounds" for EVERY admission — 262,144+ live refusals at ~600/s
     * while armed — which severed the flood generator's tx chains ("input not found in UTxO"
     * refusals for every descendant of a refused parent) and stalled the whole run. In a woven pool
     * the only bounded victims are leaves; the newest-first scan finds one in O(1) probes because
     * the most recently admitted transaction is a leaf until something chains onto it.
     *
     * <p><b>Semantics.</b> Freshest-wins stays intact: the candidate is fresher than the newest
     * leaf, so the leaf loses. Steady state (exactly one missing slot) only — a runtime cap
     * decrease keeps the I6 bounded closure-only decision. Off keeps the I6 bounded reject byte for
     * byte.
     *
     * <p>F4 ({@code -Dcardano.bean.mempool.capacityBackpressure}, default off): when armed the
     * mempool waits for a block drain instead of evicting or refusing, so a full pool never
     * reaches this shed — the 2026-08-29 magic-164 flood eviction policy above stays exactly as
     * specified while the flag is off (opt-in), and this generation governs again the moment it
     * is disarmed.
     */
    private volatile boolean leafFallback =
        Boolean.getBoolean("cardano.bean.mempool.atCapShedLeafFallback");

    /**
     * I9 ({@code -Dcardano.bean.mempool.shedRootProbeBudget}, default {@code 0} = unbounded =
     * today's behaviour byte-for-byte): how many held entries the I6 root walk ({@code
     * Mempool.selectShedRoots}) may probe before giving up to the bounded outcome.
     *
     * <p>Why: the walk is advertised as O(1) "when the head is eligible", but the entries it skips
     * are the ones that are <em>permanently</em> ineligible as roots — a local-origin transaction
     * (protected outright while {@link ShedOrder}'s reserve is 0, the default) and one that touches
     * pass state. Neither is ever shed by this policy, so neither leaves the head of the arrival
     * order on its own; only a confirming block or the TTL backstop removes it. Every subsequent
     * at-cap admit therefore re-walks the whole protected prefix. The O(1) {@link #anySheddable}
     * pre-check does not stop this: it is satisfied by any relayed entry anywhere in the pool. So a
     * producer holding a few thousand unconfirmed local submissions pays O(prefix) per admit — at
     * the cap, under the monitor, at the inflow rate — which is the O(pool)-per-admit cost the
     * whole I5/I6 line of work exists to remove.
     *
     * <p>Armed, the walk gives up after the budget and returns "no shed within bounds", which is an
     * outcome the caller already handles: with {@link #leafFallbackArmed()} armed it sheds a fresh
     * leaf instead (bounded from the NEWEST end, so it never touches the prefix), otherwise it
     * takes the I5-style O(1) reject. Both degrade the pool correctly — a pool whose head is
     * entirely unsheddable SHOULD backpressure rather than rescan itself once per admit.
     */
    private volatile int rootProbeBudget =
        Integer.getInteger("cardano.bean.mempool.shedRootProbeBudget", 0);

    AtCapIncrementalShed(CapacityPolicy next) {
      super(next);
    }

    @Override
    public Decision decide(Pool pool, Path path) {
      // Governs BOTH paths when armed, superseding I5 below: full mode sheds the oldest root plus
      // its dependent closure on the live overlay; relaxed mode sheds the same roots without a
      // cascade (it has no overlay). Where the shed cannot stay in bounds the caller degrades to
      // the I5-style bounded reject — never to the O(pool) legacy shed.
      return armed ? Decision.SHED_INCREMENTAL : next.decide(pool, path);
    }

    @Override
    public String countCapReason(Pool pool) {
      // I6 wins the reason too: it governs the at-cap case when armed (superseding I5), so the
      // reject names the -D whose bounds could not be met — no eligible root under the shed
      // policy, or a dependent closure coupled to pass state / past MAX_EVICTIONS.
      return armed
          ? "mempool tx-count budget exceeded ("
              + pool.maxTxCount()
              + "); at-cap shed-oldest policy armed (-Dcardano.bean.mempool.atCapShedOldest) but"
              + " no victim is sheddable within its bounds"
          : next.countCapReason(pool);
    }

    /**
     * A lock-free {@code volatile} read, NOT a {@code synchronized} one: the inbound ingest gate
     * consults it per relayed tx while the mempool monitor can be held for seconds by the
     * adopt-path reconciliation. See {@code Mempool.atCapShedOldestArmed}.
     */
    boolean armed() {
      return armed;
    }

    void arm(boolean value) {
      this.armed = value;
    }

    /** I8: whether the leaf fallback is armed — see the {@link #leafFallback} rationale. */
    boolean leafFallbackArmed() {
      return leafFallback;
    }

    void armLeafFallback(boolean value) {
      this.leafFallback = value;
    }

    /** I9: the root-walk probe budget, {@code 0} = unbounded — see {@link #rootProbeBudget}. */
    int rootProbeBudget() {
      return rootProbeBudget;
    }

    void setRootProbeBudget(int budget) {
      this.rootProbeBudget = Math.max(0, budget);
    }
  }

  /**
   * I5 (the at-cap admission convoy; magic-164 stress producer, 2026-08-29): when armed, a NEW
   * transaction arriving while the pool sits at the tx-count cap (and the byte budget would fit) is
   * <b>rejected in O(candidate)</b> instead of shedding held transactions for it — stock
   * cardano-node semantics (a full mempool hard-rejects).
   *
   * <p>Why: at the cap every <em>accepted</em> admission takes the legacy {@code
   * Mempool.admitWithEviction} — an O(pool) scratch replay (each held input re-resolved through the
   * live base), an O(pool) accounts-pass scan, and an O(pool) commit rebuild. Measured at 10&nbsp;k
   * depth: 60&nbsp;ms per admission on an idle dev box (410&times; the 0.15&nbsp;ms below-cap cost,
   * 89&nbsp;MB allocated), the same cost as the whole reconciliation pass — and seconds each on the
   * loaded producer, where such admissions hold the mempool monitor and barge ahead of the
   * adopt-path reconcile, stretching forge-readiness windows from ~2.2&nbsp;s (the pass alone) to
   * 51&ndash;55&nbsp;s. On a chained pool one admission also cascade-evicted 1,993 held
   * transactions in a single commit.
   *
   * <p>Scope: governs only the pure count-cap case, exactly like the I3 O(1) no-victim exit — a
   * candidate that does not fit the BYTE budget still takes the eviction path (the #135 anti-wedge
   * is untouched), a duplicate of a held tx is still accepted idempotently, and below the cap
   * nothing changes. Default OFF (today's shed-oldest behaviour byte-for-byte); arm with {@code
   * -Dcardano.bean.mempool.atCapReject} or {@code Mempool.setAtCapReject}.
   */
  final class AtCapReject extends Generation {
    private boolean armed = Boolean.getBoolean("cardano.bean.mempool.atCapReject");

    AtCapReject(CapacityPolicy next) {
      super(next);
    }

    @Override
    public Decision decide(Pool pool, Path path) {
      // The pure count-cap case is decided in O(candidate) — like the I3 no-victim exit below,
      // BEFORE the legacy path copies the pool, replays every held tx against the live base, and
      // rebuilds the commit. At the cap each such accepted admission costs a full reconciliation
      // pass and holds the mempool monitor for it (the 2026-08-29 forge-readiness convoy); the
      // policy trades shed-oldest for stock cardano-node hard-reject semantics. Byte-budget
      // pressure still takes the eviction path (it never reaches this decision).
      return armed ? Decision.REJECT : next.decide(pool, path);
    }

    @Override
    public String countCapReason(Pool pool) {
      // The policy reason names its own switch, so an operator reading the reject knows both why
      // the tx was refused and which -D to disarm to restore the shed behaviour.
      return armed
          ? "mempool tx-count budget exceeded ("
              + pool.maxTxCount()
              + "); at-cap reject policy armed (-Dcardano.bean.mempool.atCapReject)"
          : next.countCapReason(pool);
    }

    boolean armed() {
      return armed;
    }

    void arm(boolean value) {
      this.armed = value;
    }
  }

  /**
   * I3 (PERF-15's full-mode twin; {@code lode/plan/mempool-flood-ingest-and-diffusion.md} §2.2): at
   * the tx-count cap with no sheddable victim the rejection is decidable in O(1), BEFORE the legacy
   * {@code Mempool.admitWithEviction} copies the pool and hex-scans every held txid under the
   * monitor (~420/s during the 2026-08-29 all-local flood — the lock convoy against the revalidate
   * holds).
   *
   * <p><b>Byte-identical to the slow path</b>, which is why it is unconditional rather than a flag:
   * when the candidate fits the byte budget the byte step evicts nothing (byteSurvivors == held),
   * step 1b then needs &ge;&nbsp;1 count-victim and a pool with nothing shed-eligible provably has
   * none, so it rejects with exactly this reason — before any validation, so skipping validation
   * cannot flip an outcome. The rare byte-and-count case (candidate does not fit the byte budget)
   * still takes the full path, whose origin-blind byte eviction can change what survives the count
   * shed; that case never reaches this decision. The no-victim predicate is {@link #anySheddable},
   * so it widens with I1's reserve exactly as {@link #selectVictims} does and the exit still fires
   * only when the slow path would reject.
   *
   * <p><b>Full mode only.</b> Relaxed (witness-only) mode runs the same no-victim test, but
   * <em>after</em> validation ({@code Mempool.admit}'s legacy relaxed shed), so an invalid
   * candidate is still rejected as INVALID rather than RESOURCE. Hoisting it there would change the
   * reject class, so this generation defers on {@link Path#RELAXED}.
   */
  final class NoVictimFastExit extends Generation {
    NoVictimFastExit(CapacityPolicy next) {
      super(next);
    }

    @Override
    public Decision decide(Pool pool, Path path) {
      if (path == Path.FULL && !anySheddable(pool)) {
        return Decision.REJECT;
      }
      return next.decide(pool, path);
    }
  }

  /**
   * I1 (total shed order; {@code lode/plan/mempool-flood-ingest-and-diffusion.md} §3) and the
   * chain's tail: <em>which</em> held transactions may be shed for the count cap, and in which
   * order. The <b>local reserve</b> is how many local-origin transactions are unconditionally
   * protected.
   *
   * <p>0 (the default) keeps the absolute "never shed local" rule of the original Fix 2 / PERF-15
   * order, byte-for-byte today's behaviour — under which an all-local pool at the cap has no victim
   * and the node refuses everything, relayed traffic included (measured live 2026-08-29: 181,330
   * rejects, 0 accepts). When positive, the binary rule becomes a strict priority order,
   * oldest-first within each tier: (1) non-local (relayed) transactions — unchanged; (2) local
   * transactions already served to at least one peer ({@code Mempool.markDiffused} — the network
   * can re-request those); (3) local transactions beyond this reserve; (4) within the reserve a
   * local transaction is truly unsheddable and the candidate is rejected exactly as today. Above
   * the reserve the wedge is impossible by construction. Read from {@code
   * -Dcardano.bean.mempool.localShedReserve} (the {@code cardano.bean.mempool.txcount} naming
   * style); {@code Mempool.setLocalShedReserve} overrides.
   *
   * <p>As the tail it also supplies the base answers: no generation ahead of it claimed the case,
   * so the legacy O(pool) eviction path runs, and the reject (when the legacy path finds the shed
   * infeasible) is named after whichever of the two orders is in force.
   */
  final class ShedOrder implements CapacityPolicy {
    private static final HexFormat HEX = HexFormat.of();

    private long reserve = Long.getLong("cardano.bean.mempool.localShedReserve", 0L);

    @Override
    public Decision decide(Pool pool, Path path) {
      return Decision.EVICT_LEGACY; // nothing more specific claimed the case
    }

    @Override
    public int localShedBudget(Pool pool) {
      // The reserve is a floor: inside it a local transaction is unsheddable regardless of
      // diffusion. Disarmed (0) no local is ever a victim — the pre-I1 rule, byte for byte.
      return reserve > 0 ? (int) Math.max(0, pool.localHeldCount() - reserve) : 0;
    }

    @Override
    public List<String> selectVictims(Pool pool, List<Mempool.Tx> candidates, int needed) {
      List<String> victims = selectNonLocalVictims(pool, candidates, needed);
      if (reserve <= 0 || victims.size() >= needed) {
        return victims; // policy disarmed (unchanged behaviour), or relayed victims suffice
      }
      victims = new ArrayList<>(victims);
      List<String> diffusedLocal = new ArrayList<>();
      List<String> undiffusedLocal = new ArrayList<>();
      for (Mempool.Tx candidate : candidates) {
        String idHex = HEX.formatHex(candidate.transaction().txId());
        if (pool.localOrigin(idHex)) {
          (pool.diffused(idHex) ? diffusedLocal : undiffusedLocal).add(idHex);
        }
      }
      long localBudget = (long) diffusedLocal.size() + undiffusedLocal.size() - reserve;
      for (String idHex : diffusedLocal) {
        if (victims.size() >= needed || localBudget <= 0) {
          break;
        }
        victims.add(idHex);
        localBudget--;
      }
      for (String idHex : undiffusedLocal) {
        if (victims.size() >= needed || localBudget <= 0) {
          break;
        }
        victims.add(idHex);
        localBudget--;
      }
      return victims;
    }

    @Override
    public String countCapReason(Pool pool) {
      if (reserve > 0) {
        // "non-local" would be a lie with the reserve armed — locals beyond it ARE sheddable then.
        return "mempool tx-count budget exceeded ("
            + pool.maxTxCount()
            + "); no sheddable transaction (local-shed reserve "
            + reserve
            + ")";
      }
      return "mempool tx-count budget exceeded ("
          + pool.maxTxCount()
          + "); no non-local transaction available to shed";
    }

    long reserve() {
      return reserve;
    }

    void setReserve(long value) {
      this.reserve = Math.max(0, value);
    }

    /**
     * Fix 2 (tx-count shed-cap) tier 1: from {@code candidates} (oldest-first — the held set's
     * arrival order, so no new ordering structure is introduced) select up to {@code needed}
     * <b>non-local</b> victim tx-id hexes. Returns fewer than {@code needed} when there are not
     * enough; with the reserve disarmed this is the whole selection, so the disarmed policy is
     * byte-identical to the pre-I1 one.
     */
    private static List<String> selectNonLocalVictims(
        Pool pool, List<Mempool.Tx> candidates, int needed) {
      if (needed <= 0) {
        return List.of();
      }
      List<String> victims = new ArrayList<>(needed);
      for (Mempool.Tx candidate : candidates) {
        if (victims.size() >= needed) {
          break;
        }
        String idHex = HEX.formatHex(candidate.transaction().txId());
        if (!pool.localOrigin(idHex)) {
          victims.add(idHex);
        }
      }
      return victims;
    }
  }
}
