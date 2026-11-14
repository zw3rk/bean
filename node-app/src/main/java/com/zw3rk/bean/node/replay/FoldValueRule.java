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
package com.zw3rk.bean.node.replay;

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.ValueConservation;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.util.HashSet;
import java.util.Set;

/**
 * The value rule of the import fold ({@link MultiEraReplay}): {@code consumed == produced} for a
 * valid transaction (C7), as far as a fold that carries the UTxO and nothing else can judge it.
 *
 * <p>The ledger's rule (cardano-ledger a8202cd7f3 {@code validateValueNotConservedUTxO}, {@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:513-526}; relays' revision
 * cardano-ledger-conway-1.22.1.0 {@code :511-524}) compares
 *
 * <pre>
 *   consumed = inputs + withdrawals + refunds            (Shelley/UTxO.hs:145-159)
 *   produced = outputs + fee + deposits [+ donation]     (Shelley/UTxO.hs:131-141, Conway/UTxO.hs:107-117)
 * </pre>
 *
 * with the deposits and refunds taken from the protocol parameters and the certificate state:
 * {@code keyDeposit} per stake registration, {@code poolDeposit} per pool that is not yet
 * registered ({@code Shelley/TxCert.hs:611-630}), the deposit <em>recorded</em> for a credential
 * per deregistration ({@code :633-660}), and from Conway on the DRep and proposal deposits ({@code
 * Conway/TxCert.hs:862-905}).
 *
 * <p><b>What this fold knows, and judges exactly:</b>
 *
 * <ul>
 *   <li>the inputs (its UTxO), the outputs, the fee and the donation;
 *   <li>{@code keyDeposit} and {@code poolDeposit} of the Shelley genesis. Every stake registration
 *       is charged {@code keyDeposit} and every deregistration refunds {@code keyDeposit}; a Conway
 *       certificate that states its own deposit or refund must state exactly that. This is the
 *       ledger's result as long as no protocol-parameter update changed {@code keyDeposit} (then
 *       the recorded deposit of every credential is the genesis value). On mainnet neither deposit
 *       has changed (epochs 208 to 661).
 * </ul>
 *
 * <p><b>What it takes as the transaction states it, because the state that decides it is not in
 * this fold:</b>
 *
 * <ul>
 *   <li><b>withdrawals</b>: the ledger requires a withdrawal to empty its reward account, whose
 *       balance comes from the reward calculation;
 *   <li>whether a deregistered credential was registered (each such certificate is worth {@code
 *       keyDeposit});
 *   <li>whether a registered pool is new: a transaction with {@code n} distinct pool registrations
 *       must balance with {@code k * poolDeposit} for some {@code 0 <= k <= n}, where the ledger
 *       requires the one {@code k} that counts the pools not yet registered;
 *   <li>the DRep deposits and refunds and the proposal deposits a Conway transaction states: the
 *       ledger takes them from the Conway parameters and the DRep state.
 * </ul>
 *
 * <p><b>What it gets wrong, loudly:</b> on a network whose {@code keyDeposit} or {@code
 * poolDeposit} was changed by an update, a valid transaction that registers or deregisters after
 * the change does not balance here and is refused. The fold does not follow parameter updates.
 *
 * <p>Two further tests need no parameter at all. A transaction whose scripts failed gives up its
 * collateral and gets the collateral return: the return is at most the collateral ({@code
 * validateInsufficientCollateral}, {@code
 * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:348-361} with {@code collAdaBalance},
 * {@code eras/babbage/impl/src/Cardano/Ledger/Babbage/Collateral.hs:30-41}: {@code 100 *
 * (collateral - return) >= collateralPercentage * fee}, so the difference is never negative). A
 * Byron transaction's outputs are at most its inputs ({@code validateTxAux}, {@code
 * eras/byron/ledger/impl/src/Cardano/Chain/UTxO/Validation.hs:189-217}: the fee is {@code inputs -
 * outputs} and is at least the minimum fee). The collateral percentage is not judged: it is a
 * protocol parameter.
 *
 * <p>The Byron minimum fee is judged, beside this rule, by {@code ByronTxRules} (HC12 (c)), with
 * the size, attribute and network-magic checks of {@code validateTxAux} and {@code validateTx}:
 * {@code fee >= a + ceiling(b * size)} of the {@code txFeePolicy} in force, waived when every input
 * is a redeem (AVVM) address. Its parameters are the Byron genesis's {@code blockVersionData} and
 * every value an update proposal on the chain named; the fold does not follow which proposal was
 * adopted, so a check whose possible values disagree abstains (counted, accepted), and so does one
 * the fold lacks a fact for (no genesis parameters, a start from a checkpoint, an input whose
 * address it does not hold). A Shelley-era minimum fee is still not judged.
 */
final class FoldValueRule {

  private FoldValueRule() {}

  /**
   * Whether a valid transaction whose inputs all resolved conserves value.
   *
   * @param resolvedInputCoin the summed coin of its inputs
   * @param keyDeposit the stake-key deposit
   * @param poolDeposit the pool deposit, or a negative number when the caller does not know it: a
   *     transaction with a pool registration is then not judged (and counts as conserved)
   */
  static boolean conserved(
      long resolvedInputCoin, Transaction tx, long keyDeposit, long poolDeposit) {
    Certificates certs = tx.certificates();
    Set<ByteBuffer> registeredPools = null;
    for (Cert cert : certs.certs()) {
      switch (cert) {
        case Cert.RegStaking reg -> {
          if (reg.deposit().isPresent() && reg.deposit().getAsLong() != keyDeposit) {
            return false;
          }
        }
        case Cert.UnRegStaking unreg -> {
          if (unreg.refund().isPresent() && unreg.refund().getAsLong() != keyDeposit) {
            return false;
          }
        }
        case Cert.RegDeleg regDeleg -> {
          if (regDeleg.deposit() != keyDeposit) {
            return false;
          }
        }
        case Cert.PoolRegister pool -> {
          if (registeredPools == null) {
            registeredPools = new HashSet<>();
          }
          registeredPools.add(ByteBuffer.wrap(pool.poolId()));
        }
        default -> {}
      }
    }
    if (certs.poolRegistration() && poolDeposit < 0) {
      return true; // the caller cannot judge it
    }
    BigInteger gap =
        ValueConservation.consumedBig(BigInteger.valueOf(resolvedInputCoin), tx, keyDeposit)
            .subtract(ValueConservation.producedBig(tx, keyDeposit));
    if (!certs.poolRegistration()) {
      return gap.signum() == 0;
    }
    // consumed - (produced without the pool deposits) = k * poolDeposit, 0 <= k <= pools.
    if (gap.signum() == 0) {
      return true;
    }
    int pools = registeredPools == null ? 1 : registeredPools.size();
    if (gap.signum() < 0 || poolDeposit == 0) {
      return false;
    }
    BigInteger[] k = gap.divideAndRemainder(BigInteger.valueOf(poolDeposit));
    return k[1].signum() == 0 && k[0].compareTo(BigInteger.valueOf(pools)) <= 0;
  }
}
