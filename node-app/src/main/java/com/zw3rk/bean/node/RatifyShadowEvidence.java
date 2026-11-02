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

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * Chain evidence for the RATIFY-enact shadow ({@link RatifyEnactShadow}): what the transactions of
 * an adopted block show about the parameters the network had in force when it accepted them.
 *
 * <p>Every block on the chain passed the network's own ledger rules, so its transactions satisfy
 * the parameters the network enacted. Three kinds of evidence follow:
 *
 * <ul>
 *   <li><b>Cost models (exact, per language).</b> A Plutus transaction's {@code script_data_hash}
 *       binds the cost models of the languages it runs (UTXOW {@code PPViewHashesDontMatch}). If
 *       the shadow's models reproduce the declared hash for a language set, those languages' models
 *       are the network's: a match on a wrong model would be a hash collision. The set needs the
 *       spent scripts, which a block alone does not carry, so every subset of the known languages
 *       is tried. A transaction without redeemers binds no cost model (its language views are
 *       empty) and is no cost-model evidence.
 *   <li><b>Deposits (exact, per parameter).</b> A Conway stake registration, a DRep registration
 *       and a proposal declare a deposit that must equal {@code keyDeposit}, {@code dRepDeposit}
 *       and {@code govActionDeposit} (DELEG {@code IncorrectDepositDELEG}, GOVCERT {@code
 *       ConwayDRepIncorrectDeposit}, GOV {@code ProposalDepositIncorrect}). Valid transactions
 *       only: the ledger runs those rules only when {@code is_valid}.
 *   <li><b>Bounds (one-sided).</b> The fee is at least {@code minFeeA * size + minFeeB} plus the
 *       execution-unit price (the reference-script tier only adds), the size is at most {@code
 *       maxTxSize}, the execution units at most {@code maxTxExUnits} per transaction and {@code
 *       maxBlockExUnits} per block, the collateral inputs at most {@code maxCollateralInputs}. A
 *       violation proves the shadow too strict; a looser shadow is not seen here.
 * </ul>
 *
 * <p>Cost-model and bound failures run again on the control (the served parameters, which the block
 * validator used). A failure the control shares is an artefact of this probe, not a difference in
 * the parameters, and is never a disagreement. Without a control (no served state) such a failure
 * proves nothing and is counted unresolved.
 *
 * <p>Pure: nothing here holds state beyond the {@link Tally} it is handed.
 */
final class RatifyShadowEvidence {

  private RatifyShadowEvidence() {}

  /** At most this many examples are kept per epoch. */
  static final int EXAMPLES = 5;

  /** The number of Plutus languages a cost-model map can carry (V1 to V4). */
  static final int LANGUAGES = WitnessSet.PlutusScript.Language.values().length;

  /** The evidence of one epoch. Not thread-safe: the shadow's worker owns it. */
  static final class Tally {
    long blocks;
    long undecodedBlocks;
    long txs;
    long siMatch;
    long siMismatch;
    long siUnresolved;
    long depAgree;
    long depDisagree;
    long boundsOk;
    long boundsViolation;
    long boundsControl;
    long boundsUnresolved;

    /** Per language ordinal: Plutus transactions whose hash the shadow reproduced with it. */
    final long[] languageConfirmed = new long[LANGUAGES];

    /** Agreeing declarations of keyDeposit, dRepDeposit and govActionDeposit. */
    long keyDepositAgree;

    long dRepDepositAgree;
    long govActionDepositAgree;
    final List<String> examples = new ArrayList<>();

    void example(String line) {
      if (examples.size() < EXAMPLES) {
        examples.add(line);
      }
    }
  }

  /**
   * Judge one block's transactions under {@code shadow}, with {@code control} as the control.
   *
   * @param control the served parameters; null when there are none (a failure is then unresolved)
   */
  static void judge(
      List<ConwayBlockBody.BlockTransaction> txs,
      ProtocolParams shadow,
      int shadowMajor,
      ProtocolParams control,
      int controlMajor,
      Tally t) {
    t.blocks++;
    BigInteger blockMem = BigInteger.ZERO;
    BigInteger blockSteps = BigInteger.ZERO;
    for (ConwayBlockBody.BlockTransaction bt : txs) {
      if (!bt.decoded()) {
        continue; // placeholders carry no content to judge
      }
      t.txs++;
      List<WitnessSet.Redeemer> redeemers = bt.witnessSet().redeemers();
      BigInteger mem = BigInteger.ZERO;
      BigInteger steps = BigInteger.ZERO;
      for (WitnessSet.Redeemer r : redeemers) {
        mem = mem.add(BigInteger.valueOf(r.exUnitsMem()));
        steps = steps.add(BigInteger.valueOf(r.exUnitsSteps()));
      }
      blockMem = blockMem.add(mem);
      blockSteps = blockSteps.add(steps);
      scriptIntegrity(bt, shadow, shadowMajor, control, controlMajor, t);
      if (bt.valid()) {
        deposits(bt, shadow, t);
      }
      String violated = boundViolated(bt, mem, steps, shadow);
      if (violated == null) {
        t.boundsOk++;
      } else {
        bound(
            t,
            control == null ? null : boundViolated(bt, mem, steps, control) != null,
            violated + " tx=" + hex(bt.tx().txId()));
      }
    }
    if (exceedsBlockExUnits(blockMem, blockSteps, shadow)) {
      bound(
          t,
          control == null ? null : exceedsBlockExUnits(blockMem, blockSteps, control),
          "maxBlockExUnits mem=" + blockMem + " steps=" + blockSteps);
    }
  }

  /** A bound the shadow fails: an artefact when the control fails it too, unknown without one. */
  private static void bound(Tally t, Boolean controlFails, String what) {
    if (controlFails == null) {
      t.boundsUnresolved++;
    } else if (controlFails) {
      t.boundsControl++;
    } else {
      t.boundsViolation++;
      t.example("bound " + what);
    }
  }

  // ---------------------------------------------------------------- script_data_hash

  private static void scriptIntegrity(
      ConwayBlockBody.BlockTransaction bt,
      ProtocolParams shadow,
      int shadowMajor,
      ProtocolParams control,
      int controlMajor,
      Tally t) {
    byte[] body = bt.bodyBytes();
    byte[] wits = bt.witnessBytes();
    if (body == null || wits == null || bt.witnessSet().redeemers().isEmpty()) {
      // No redeemers: the language views are empty and the hash binds no cost model.
      return;
    }
    Set<WitnessSet.PlutusScript.Language> shadowLangs =
        reproducing(body, wits, shadow, shadowMajor);
    if (shadowLangs != null && !shadowLangs.isEmpty()) {
      t.siMatch++;
      for (WitnessSet.PlutusScript.Language l : shadowLangs) {
        t.languageConfirmed[l.ordinal()]++;
      }
      return;
    }
    Set<WitnessSet.PlutusScript.Language> controlLangs =
        control == null ? null : reproducing(body, wits, control, controlMajor);
    // A shadow without cost models fails a hash the served models reproduce: that disagrees too.
    if (controlLangs != null && !controlLangs.isEmpty()) {
      t.siMismatch++;
      t.example(
          "script_data_hash reproduced by the served cost models "
              + controlLangs
              + " but not the shadow's tx="
              + hex(bt.tx().txId()));
    } else {
      t.siUnresolved++;
    }
  }

  /**
   * The language set whose cost models under {@code pp} reproduce the declared hash of a Plutus
   * transaction; empty when none does; null when nothing can be judged (no parameters or no cost
   * models).
   */
  static Set<WitnessSet.PlutusScript.Language> reproducing(
      byte[] body, byte[] wits, ProtocolParams pp, int major) {
    if (pp == null) {
      return null;
    }
    CostModels models = pp.costModels();
    if (models == null || models.isEmpty()) {
      return null; // scriptIntegrityMismatch answers "match" when it cannot judge
    }
    List<WitnessSet.PlutusScript.Language> known = new ArrayList<>();
    for (WitnessSet.PlutusScript.Language l : WitnessSet.PlutusScript.Language.values()) {
      if (models.containsLanguage(l.ordinal())) {
        known.add(l);
      }
    }
    int n = known.size();
    for (int mask = 1; mask < (1 << n); mask++) {
      Set<WitnessSet.PlutusScript.Language> langs =
          EnumSet.noneOf(WitnessSet.PlutusScript.Language.class);
      for (int i = 0; i < n; i++) {
        if ((mask & (1 << i)) != 0) {
          langs.add(known.get(i));
        }
      }
      if (LedgerValidator.scriptIntegrityMismatch(body, wits, langs, models, major).isEmpty()) {
        return langs;
      }
    }
    return Set.of();
  }

  // ---------------------------------------------------------------- deposits

  private static void deposits(
      ConwayBlockBody.BlockTransaction bt, ProtocolParams shadow, Tally t) {
    for (Cert c : bt.tx().certificates().certs()) {
      switch (c) {
        case Cert.RegStaking r when r.deposit().isPresent() ->
            deposit(t, bt, "keyDeposit", r.deposit().getAsLong(), shadow.keyDeposit());
        case Cert.RegDeleg r -> deposit(t, bt, "keyDeposit", r.deposit(), shadow.keyDeposit());
        case Cert.RegDRep r -> deposit(t, bt, "dRepDeposit", r.deposit(), shadow.drepDeposit());
        default -> {}
      }
    }
    for (Governance.ProposalProcedure p : bt.tx().governanceProposals()) {
      deposit(t, bt, "govActionDeposit", p.deposit(), shadow.govActionDeposit());
    }
  }

  private static void deposit(
      Tally t, ConwayBlockBody.BlockTransaction bt, String name, long declared, long expected) {
    if (declared != expected) {
      t.depDisagree++;
      t.example(
          name + " declared=" + declared + " shadow=" + expected + " tx=" + hex(bt.tx().txId()));
      return;
    }
    t.depAgree++;
    switch (name) {
      case "keyDeposit" -> t.keyDepositAgree++;
      case "dRepDeposit" -> t.dRepDepositAgree++;
      default -> t.govActionDepositAgree++;
    }
  }

  // ---------------------------------------------------------------- bounds

  /** The first bound {@code bt} exceeds under {@code pp}, or null. */
  static String boundViolated(
      ConwayBlockBody.BlockTransaction bt, BigInteger mem, BigInteger steps, ProtocolParams pp) {
    long size = bt.size();
    if (pp.maxTxSizePresent() && Long.compareUnsigned(size, pp.maxTxSize()) > 0) {
      return "maxTxSize size=" + size + " max=" + pp.maxTxSize();
    }
    BigInteger floor;
    try {
      floor = pp.minFeeExact(size, 0, mem, steps);
    } catch (ArithmeticException unrepresentable) {
      floor = null;
    }
    BigInteger fee = BigInteger.valueOf(bt.tx().fee());
    if (bt.tx().fee() < 0) {
      fee = fee.add(BigInteger.ONE.shiftLeft(64)); // uint64 on the wire
    }
    if (floor != null && fee.compareTo(floor) < 0) {
      return "minFee fee=" + fee + " floor=" + floor;
    }
    if (pp.maxTxExUnitsPresent()
        && (mem.compareTo(uint64(pp.maxTxExUnitsMem())) > 0
            || steps.compareTo(uint64(pp.maxTxExUnitsSteps())) > 0)) {
      return "maxTxExUnits mem=" + mem + " steps=" + steps;
    }
    int collateral = bt.tx().collateral() == null ? 0 : bt.tx().collateral().inputs().size();
    if (collateral > 0 && Long.compareUnsigned(collateral, pp.maxCollateralInputs()) > 0) {
      return "maxCollateralInputs n=" + collateral + " max=" + pp.maxCollateralInputs();
    }
    return null;
  }

  private static boolean exceedsBlockExUnits(BigInteger mem, BigInteger steps, ProtocolParams pp) {
    if (pp.maxBlockExUnitsMem() == 0 && pp.maxBlockExUnitsSteps() == 0) {
      return false; // not set: nothing to compare (a zero cap is never a mainnet value)
    }
    return mem.compareTo(uint64(pp.maxBlockExUnitsMem())) > 0
        || steps.compareTo(uint64(pp.maxBlockExUnitsSteps())) > 0;
  }

  private static BigInteger uint64(long v) {
    return v >= 0 ? BigInteger.valueOf(v) : BigInteger.valueOf(v & Long.MAX_VALUE).setBit(63);
  }

  private static String hex(byte[] b) {
    return b == null ? "?" : java.util.HexFormat.of().formatHex(b);
  }
}
