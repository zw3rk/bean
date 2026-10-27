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
package com.zw3rk.bean.ledger.conway.ndc;

import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.testkit.ledgerrules.LedgerFixture;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Applies one ledger-rules fixture through bean's production code and returns what bean did, raw.
 *
 * <p>Routing is fixed by the goal and never chosen by the expected outcome: the transaction's own
 * {@code is_valid} byte decides. {@code true} goes through {@link Mempool#admit(byte[], boolean)}
 * (production admission); {@code false} goes through {@link
 * LedgerValidator#applyBlockTransaction(ConwayBlockBody.BlockTransaction, long)} (the block-apply
 * path), because the mempool refuses a standalone {@code is_valid=false} transaction by design
 * (M-ISVALID) and that rule is not touched here.
 *
 * <p>Posture is the production default: no enforcement flag is flipped, with one exception that
 * mirrors production. The block path enables the script-purpose plan as {@code BlockValidator} does
 * with the node's enforcing posture (its switch defaults on); a bare {@link LedgerValidator} would
 * otherwise leave it off. Every other monitored rule keeps whatever its default is, and a monitored
 * rule that fired is reported in {@link Observed#monitored()}.
 */
final class FixtureRunner {

  /** Where the verdict came from. */
  enum Path {
    /** {@link Mempool#admit}: the transaction declared {@code is_valid=true}. */
    ADMISSION,
    /** {@link LedgerValidator#applyBlockTransaction}: the transaction declared false. */
    BLOCK,
    /** The envelope did not decode, so no route could be chosen; admission gave the verdict. */
    DECODE
  }

  /** What bean produced. */
  enum Outcome {
    /** Bean accepted the transaction. */
    ACCEPTED,
    /** Bean's rules rejected it. */
    REJECTED,
    /** Bean could not decode the transaction. */
    DECODE_FAILURE,
    /** Production code threw something that is not a rule verdict. */
    EXCEPTION,
    /** The adapter cannot represent the fixture's inputs (not a bean result). */
    UNSUPPORTED,
    /** The adapter failed building the state (a tooling bug, never a bean result). */
    BUILDER_ERROR
  }

  /**
   * The raw result.
   *
   * @param path the route taken
   * @param isValid the envelope's {@code is_valid} byte, null when the envelope did not decode
   * @param outcome what bean did
   * @param message bean's own text (rejection reason, exception message), null on acceptance
   * @param structured simple name of the {@link ConwayApplyTxErr} variant, null when none
   * @param structuredDetail that variant's {@code toString}, null when none
   * @param exceptionClass class name of an unexpected exception, null otherwise
   * @param monitored block-path rules that noticed a violation but, being monitor-only, did not
   *     reject: rule name to messages (empty on admission)
   * @param enforcedCause block-path: the individually-enforced rule that last rejected, or null
   * @param unwired fixture state with no seam in bean, carried by this fixture
   * @param elapsedMs wall time of the whole attempt
   * @param error the structured error itself, null when none (the mapping reads its fields)
   * @param allErrors every collected structured error, primary first (NDC-11 multi-predicate
   *     collection); empty when none
   */
  record Observed(
      Path path,
      Boolean isValid,
      Outcome outcome,
      String message,
      String structured,
      String structuredDetail,
      String exceptionClass,
      Map<String, List<String>> monitored,
      String enforcedCause,
      List<String> unwired,
      long elapsedMs,
      ConwayApplyTxErr error,
      List<ConwayApplyTxErr> allErrors) {}

  private static final long MEMPOOL_BYTES = 1L << 24;

  private FixtureRunner() {}

  /** Run {@code fx} in isolation: fresh state, a fresh mempool or validator, nothing shared. */
  static Observed run(LedgerFixture fx) {
    long t0 = System.nanoTime();
    FixtureStateBuilder.Built b;
    InitialLedgerState st;
    try {
      b = FixtureStateBuilder.build(fx);
      st = InitialLedgerState.build(fx, fx.params().stakePoolDeposit(), b.epochOfSlot());
    } catch (FixtureStateBuilder.UnsupportedFixture e) {
      return failed(Outcome.UNSUPPORTED, e, t0);
    } catch (RuntimeException e) {
      return failed(Outcome.BUILDER_ERROR, e, t0);
    }
    ConwayTx.DecodedTransaction d = null;
    try {
      d = ConwayTx.decodeConwayTransaction(fx.transaction());
    } catch (RuntimeException undecodable) {
      // Fall through: admission decodes with its own rules and gives the verdict.
    }
    try {
      if (d == null) {
        return admit(fx, b, st, null, Path.DECODE, t0);
      }
      return d.valid() ? admit(fx, b, st, d, Path.ADMISSION, t0) : block(fx, b, st, d, t0);
    } catch (RuntimeException e) {
      // Admission returns a verdict and the block path catches its own ValidationException, so
      // anything arriving here is not a rule verdict: production code (or a setter) threw.
      return new Observed(
          d == null ? Path.DECODE : d.valid() ? Path.ADMISSION : Path.BLOCK,
          d == null ? null : d.valid(),
          Outcome.EXCEPTION,
          String.valueOf(e.getMessage()),
          null,
          null,
          e.getClass().getName(),
          Map.of(),
          null,
          st.unwired(),
          ms(t0),
          null,
          List.of());
    }
  }

  // ---- admission ------------------------------------------------------------------------------

  private static Observed admit(
      LedgerFixture fx,
      FixtureStateBuilder.Built b,
      InitialLedgerState st,
      ConwayTx.DecodedTransaction decoded,
      Path path,
      long t0) {
    Boolean isValid = decoded == null ? null : Boolean.TRUE;
    Mempool mempool = new Mempool(st.freshUtxo(), b.pparams(), b.networkId(), MEMPOOL_BYTES);
    mempool.setFullValidation(st.freshUtxo(), b.pparams(), b.networkId(), b.slotTime());
    mempool.setEpochOfSlot(b.epochOfSlot());
    mempool.setRewardAccounts(st.rewardAccounts());
    mempool.setCertStateSource((credentials, pools) -> st.certState());
    mempool.requireCertState();
    mempool.setGovStateSource(st::govState);
    mempool.requireGovState();
    mempool.setHardForkBaseSource(st::hardForkBase);
    mempool.setEnactedGovViewSource(st::enactedGovView);
    mempool.setDRepDelegations(st.drepDelegations());
    mempool.setDRepDelegatorIndex(st.drepDelegatorIndex());
    mempool.setTreasury(st.treasury());
    mempool.setProtocolMajor(b.protocolMajor());
    mempool.setCurrentSlot(fx.point().slot());

    Mempool.Result r = mempool.admit(fx.transaction(), true);
    if (r instanceof Mempool.Accepted) {
      return new Observed(
          path,
          isValid,
          Outcome.ACCEPTED,
          null,
          null,
          null,
          null,
          Map.of(),
          null,
          st.unwired(),
          ms(t0),
          null,
          List.of());
    }
    Mempool.Rejected rej = (Mempool.Rejected) r;
    if (decoded != null && isMempoolOnly(rej.structured())) {
      // The reference harness judges a transaction as part of a block: a failure that only the
      // MEMPOOL rule raises is dropped (amaru ValidatePhaseOne/Run.hs:345-356). Judge the LEDGER
      // rule the way a followed block would be, on the same state.
      return ledgerRule(fx, b, st, decoded, path, t0);
    }
    boolean malformed = rej.reason().startsWith("malformed transaction: ");
    Optional<ConwayApplyTxErr> s = rej.structured();
    // NDC-11: match the fixture's expected error against every collected phase-1 structured
    // error, not just the primary.
    return new Observed(
        path,
        isValid,
        malformed ? Outcome.DECODE_FAILURE : Outcome.REJECTED,
        rej.reason(),
        s.map(e -> e.getClass().getSimpleName()).orElse(null),
        s.map(FixtureRunner::describe).orElse(null),
        null,
        Map.of(),
        null,
        st.unwired(),
        ms(t0),
        s.orElse(null),
        rej.allStructuredErrors());
  }

  /**
   * Whether {@code error} is a refusal only the MEMPOOL rule raises, never a block's LEDGER rule:
   * the unelected-committee-voters policy below protocol major 11 ({@code ConwayMempoolFailure},
   * cardano-ledger {@code a8202cd7f3} {@code Conway/Rules/Mempool.hs:126-140}). Recognised by its
   * structured error and the upstream text prefix, never by a fixture id. The other {@code
   * ConwayMempoolFailure} (all inputs spent) is not a LEDGER rule either, but bean raises it as
   * {@code BadInputsUtxo}, which the reference normalises the same way.
   */
  static boolean isMempoolOnly(Optional<ConwayApplyTxErr> error) {
    return error.orElse(null) instanceof ConwayApplyTxErr.MempoolFailure f
        && f.isUnelectedVotersPolicy();
  }

  // ---- block path -----------------------------------------------------------------------------

  private static Observed block(
      LedgerFixture fx,
      FixtureStateBuilder.Built b,
      InitialLedgerState st,
      ConwayTx.DecodedTransaction d,
      long t0) {
    return ledgerRule(fx, b, st, d, Path.BLOCK, t0);
  }

  /**
   * {@link LedgerValidator#applyBlockTransaction} over the fixture state, reported on {@code path}.
   */
  private static Observed ledgerRule(
      LedgerFixture fx,
      FixtureStateBuilder.Built b,
      InitialLedgerState st,
      ConwayTx.DecodedTransaction d,
      Path path,
      long t0) {
    LedgerValidator lv =
        new LedgerValidator(st.freshUtxo(), b.pparams(), b.networkId(), b.slotTime());
    lv.setForecastHorizon(b.horizon());
    lv.setProtocolMajor(b.protocolMajor());
    lv.setEpochOfSlot(b.epochOfSlot());
    lv.setTreasury(st.treasury());
    lv.setDRepDelegations(st.drepDelegations());
    lv.setDRepDelegatorIndex(st.drepDelegatorIndex());
    // Production enforcing posture (BlockValidator: scriptPlanEnforce defaults on).
    lv.setScriptPlanEnforce(true);
    lv.requireCertState();
    lv.requireGovState();
    lv.setGovState(st.govState());
    lv.setHardForkBase(st.hardForkBase());
    lv.setEnactedGovView(st.enactedGovView());
    lv.setCertState(st.certState());
    lv.setRewardAccounts(st.rewardAccounts());

    ConwayBlockBody.BlockTransaction bt =
        new ConwayBlockBody.BlockTransaction(
            d.body(),
            d.rawBody(),
            d.witnessSet(),
            d.rawWitnessSet(),
            d.rawAuxiliaryData(),
            d.valid());
    lv.beginBlock();
    lv.beginAccountsPass(List.of(d.body()));
    try {
      lv.applyBlockTransaction(bt, fx.point().slot());
    } catch (ValidationException rejected) {
      Optional<ConwayApplyTxErr> s = rejected.structuredError();
      // NDC-11: match the fixture's expected error against every collected phase-1 structured
      // error, not just the primary.
      return new Observed(
          path,
          d.valid(),
          Outcome.REJECTED,
          rejected.getMessage(),
          s.map(e -> e.getClass().getSimpleName()).orElse(null),
          s.map(FixtureRunner::describe).orElse(null),
          null,
          monitored(lv),
          lv.lastEnforcedBlockRejectionCause().orElse(null),
          st.unwired(),
          ms(t0),
          s.orElse(null),
          rejected.allStructuredErrors());
    }
    return new Observed(
        path,
        d.valid(),
        Outcome.ACCEPTED,
        null,
        null,
        null,
        null,
        monitored(lv),
        null,
        st.unwired(),
        ms(t0),
        null,
        List.of());
  }

  /** The block-path rules that noticed a violation and, being monitor-only, let it through. */
  private static Map<String, List<String>> monitored(LedgerValidator lv) {
    Map<String, List<String>> out = new LinkedHashMap<>();
    for (MonitoredRule rule : MonitoredRule.values()) {
      if (lv.monitoredDivergenceCount(rule) > 0) {
        out.put(rule.name(), lv.monitoredDivergenceDetails(rule));
      }
    }
    List<String> integrity = lv.scriptIntegrityDivergenceDetails();
    if (!integrity.isEmpty()) {
      out.put("SCRIPT_INTEGRITY", integrity);
    }
    List<String> plan = lv.scriptPlanDivergenceDetails();
    if (!plan.isEmpty()) {
      out.put("SCRIPT_PLAN", new ArrayList<>(plan));
    }
    return out;
  }

  // ---- helpers --------------------------------------------------------------------------------

  private static Observed failed(Outcome outcome, RuntimeException e, long t0) {
    return new Observed(
        null,
        null,
        outcome,
        String.valueOf(e.getMessage()),
        null,
        null,
        e.getClass().getName(),
        Map.of(),
        null,
        List.of(),
        ms(t0),
        null,
        List.of());
  }

  /**
   * A deterministic rendering of a structured error: records by component, byte arrays as hex.
   * {@code toString} of a record prints {@code [B@<identity hash>} for a byte array, which differs
   * from run to run.
   */
  static String describe(Object o) {
    if (o == null) {
      return "null";
    }
    if (o instanceof byte[] b) {
      return java.util.HexFormat.of().formatHex(b);
    }
    if (o instanceof java.util.Optional<?> opt) {
      return opt.isPresent() ? "Some(" + describe(opt.get()) + ")" : "None";
    }
    if (o instanceof java.util.Collection<?> c) {
      java.util.StringJoiner j = new java.util.StringJoiner(", ", "[", "]");
      for (Object e : c) {
        j.add(describe(e));
      }
      return j.toString();
    }
    if (o instanceof Map<?, ?> m) {
      java.util.StringJoiner j = new java.util.StringJoiner(", ", "{", "}");
      for (Map.Entry<?, ?> e : m.entrySet()) {
        j.add(describe(e.getKey()) + "=" + describe(e.getValue()));
      }
      return j.toString();
    }
    if (o.getClass().isRecord()) {
      StringBuilder sb = new StringBuilder(o.getClass().getSimpleName()).append('[');
      boolean first = true;
      for (java.lang.reflect.RecordComponent rc : o.getClass().getRecordComponents()) {
        try {
          java.lang.reflect.Method accessor = rc.getAccessor();
          accessor.setAccessible(true);
          sb.append(first ? "" : ", ").append(rc.getName()).append('=');
          sb.append(describe(accessor.invoke(o)));
          first = false;
        } catch (ReflectiveOperationException e) {
          sb.append("<unreadable>");
        }
      }
      return sb.append(']').toString();
    }
    return o.toString();
  }

  private static long ms(long t0) {
    return (System.nanoTime() - t0) / 1_000_000L;
  }
}
