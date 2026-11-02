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
import com.zw3rk.bean.ledger.conway.ConwayTx;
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
 *   <li><b>Cost models (exact).</b> A transaction's {@code script_data_hash} binds the cost models
 *       of the languages it runs (UTXOW {@code PPViewHashesDontMatch}). If the shadow's cost models
 *       reproduce the declared hash for some set of languages, those models are the network's. The
 *       language set needs the spent scripts, which a block alone does not carry, so every subset
 *       of the known languages is tried: a match on a wrong model would be a hash collision.
 *   <li><b>Deposits (exact).</b> A Conway stake registration, a DRep registration and a proposal
 *       each declare a deposit that must equal {@code keyDeposit}, {@code dRepDeposit} and {@code
 *       govActionDeposit} (DELEG {@code IncorrectDepositDELEG}, GOVCERT {@code
 *       ConwayDRepIncorrectDeposit}, GOV {@code ProposalDepositIncorrect}). Valid transactions
 *       only: the ledger runs those rules only when {@code is_valid}.
 *   <li><b>Bounds (one-sided).</b> The fee is at least {@code minFeeA * size + minFeeB} plus the
 *       execution-unit price (the reference-script tier only adds), the size is at most {@code
 *       maxTxSize}, the execution units at most {@code maxTxExUnits} per transaction and {@code
 *       maxBlockExUnits} per block, the collateral inputs at most {@code maxCollateralInputs}. A
 *       violation proves the shadow too strict; a looser shadow is not seen here.
 * </ul>
 *
 * <p>Each check also runs on the control (the served parameters, which the block validator used). A
 * cost-model or bound failure that the control shares is an artefact of this probe, not a
 * difference in the parameters: it is counted apart and never as a disagreement.
 *
 * <p>Pure: nothing here holds state beyond the {@link Tally} it is handed.
 */
final class RatifyShadowEvidence {

  private RatifyShadowEvidence() {}

  /** At most this many examples are kept per epoch. */
  static final int EXAMPLES = 5;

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
      String txId = hex(bt.tx().txId());
      String violated = boundViolated(bt, mem, steps, shadow);
      if (violated == null) {
        t.boundsOk++;
      } else if (control != null && boundViolated(bt, mem, steps, control) != null) {
        t.boundsControl++;
      } else {
        t.boundsViolation++;
        t.example("bound " + violated + " tx=" + txId);
      }
    }
    if (exceedsBlockExUnits(blockMem, blockSteps, shadow)) {
      if (control != null && exceedsBlockExUnits(blockMem, blockSteps, control)) {
        t.boundsControl++;
      } else {
        t.boundsViolation++;
        t.example("bound maxBlockExUnits mem=" + blockMem + " steps=" + blockSteps);
      }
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
    if (body == null || wits == null) {
      return;
    }
    boolean scripts = !bt.witnessSet().redeemers().isEmpty();
    byte[] declared;
    try {
      declared = ConwayTx.scriptDataHash(body);
    } catch (RuntimeException unreadable) {
      return;
    }
    if (declared == null && !scripts) {
      return; // nothing is bound: no evidence either way
    }
    Boolean shadowMatch = reproduces(body, wits, scripts, shadow, shadowMajor);
    if (Boolean.TRUE.equals(shadowMatch)) {
      t.siMatch++;
      return;
    }
    Boolean controlMatch =
        control == null ? null : reproduces(body, wits, scripts, control, controlMajor);
    if (Boolean.TRUE.equals(controlMatch)) {
      t.siMismatch++;
      t.example(
          "script_data_hash not reproduced by the shadow's cost models tx=" + hex(bt.tx().txId()));
    } else {
      t.siUnresolved++;
    }
  }

  /**
   * Whether some language set reproduces the declared hash under {@code pp}'s cost models; null
   * when nothing can be judged (a Plutus transaction and no cost models).
   */
  static Boolean reproduces(
      byte[] body, byte[] wits, boolean scripts, ProtocolParams pp, int major) {
    if (pp == null) {
      return null;
    }
    CostModels models = pp.costModels();
    if (!scripts) {
      // Datums only: the language views are empty, whatever the cost models.
      return LedgerValidator.scriptIntegrityMismatch(body, wits, Set.of(), models, major).isEmpty();
    }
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
        return true;
      }
    }
    return false;
  }

  // ---------------------------------------------------------------- deposits

  private static void deposits(
      ConwayBlockBody.BlockTransaction bt, ProtocolParams shadow, Tally t) {
    String txId = null;
    for (Cert c : bt.tx().certificates().certs()) {
      long declared;
      long expected;
      String name;
      switch (c) {
        case Cert.RegStaking r when r.deposit().isPresent() -> {
          declared = r.deposit().getAsLong();
          expected = shadow.keyDeposit();
          name = "keyDeposit";
        }
        case Cert.RegDeleg r -> {
          declared = r.deposit();
          expected = shadow.keyDeposit();
          name = "keyDeposit";
        }
        case Cert.RegDRep r -> {
          declared = r.deposit();
          expected = shadow.drepDeposit();
          name = "dRepDeposit";
        }
        default -> {
          continue;
        }
      }
      if (declared == expected) {
        t.depAgree++;
      } else {
        t.depDisagree++;
        txId = txId == null ? hex(bt.tx().txId()) : txId;
        t.example(name + " declared=" + declared + " shadow=" + expected + " tx=" + txId);
      }
    }
    for (Governance.ProposalProcedure p : bt.tx().governanceProposals()) {
      if (p.deposit() == shadow.govActionDeposit()) {
        t.depAgree++;
      } else {
        t.depDisagree++;
        txId = txId == null ? hex(bt.tx().txId()) : txId;
        t.example(
            "govActionDeposit declared="
                + p.deposit()
                + " shadow="
                + shadow.govActionDeposit()
                + " tx="
                + txId);
      }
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
