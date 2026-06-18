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

/**
 * The ADA value-preservation rule of the UTXO transition, as a pure function (genesis-sync goal
 * #3). Cardano's "preservation of value" requires {@code consumed == produced} for every (valid)
 * transaction; for ADA:
 *
 * <pre>
 *   consumed = Σ resolved-input coin  +  Σ withdrawals  +  key-deregistration refunds  +  explicit refunds
 *   produced = Σ output coin          +  fee            +  key-registration deposits     +  explicit deposits  +  treasury donation
 * </pre>
 *
 * <p>This is <b>era-independent</b> given the protocol's {@code keyDeposit}: pre-Conway eras charge
 * an implicit {@code keyDeposit} per stake registration (and refund it on deregistration), while
 * Conway's registration/unregistration certificates carry an <em>explicit</em> deposit/refund coin
 * (surfaced by {@link Certificates#explicitDeposits()}/{@link Certificates#explicitRefunds()}).
 * Both are summed here, so the same equation holds Shelley→Conway.
 *
 * <p><b>Pool registration is excluded.</b> A pool-registration deposit is only charged the first
 * time a pool is registered — a re-registration charges nothing — which depends on registered-pool
 * state this pure function does not see. Callers must skip the ADA check for a tx whose
 * certificates include a pool registration ({@link Certificates#poolRegistration()}); native-asset
 * conservation (handled elsewhere) still applies. MIR and genesis-delegation certificates move no
 * UTxO value and carry no deposit, so they do not enter this balance.
 *
 * <p>Verified against real mainnet: over a windowed value-carrying replay, every transaction whose
 * inputs fully resolve (and which is not a pool registration) conserves value exactly — 1,797,258
 * transactions across Shelley/Mary/Babbage/Conway, zero violations ({@code
 * MultiEraConservationIT}).
 */
public final class ValueConservation {

  private ValueConservation() {}

  /**
   * The consumed side: resolved input coin + reward withdrawals + deposits refunded by this tx's
   * certificates (implicit pre-Conway {@code keyDeposit} per deregistration, plus Conway explicit
   * refunds).
   *
   * @param resolvedInputCoin the summed coin of the tx's resolved (spent) UTxO inputs
   * @param tx the transaction
   * @param keyDeposit the protocol {@code keyDeposit} (mainnet 2_000_000)
   */
  public static long consumed(long resolvedInputCoin, Transaction tx, long keyDeposit) {
    Certificates c = tx.certificates();
    return resolvedInputCoin
        + tx.withdrawals()
        + (long) c.keyDeregistrations() * keyDeposit
        + c.explicitRefunds();
  }

  /**
   * The produced side: output coin + fee + deposits charged by this tx's certificates (implicit
   * pre-Conway {@code keyDeposit} per registration, plus Conway explicit deposits) + treasury
   * donation.
   */
  public static long produced(Transaction tx, long keyDeposit) {
    long outputCoin = 0;
    for (Transaction.Output o : tx.outputs()) {
      outputCoin += o.value().coin();
    }
    Certificates c = tx.certificates();
    return outputCoin
        + tx.fee()
        + (long) c.keyRegistrations() * keyDeposit
        + c.explicitDeposits()
        + tx.donation();
  }

  /**
   * True iff the transaction conserves ADA: {@link #consumed} equals {@link #produced}. The caller
   * must have resolved every input and must not call this for a pool-registration transaction (see
   * the class doc).
   */
  public static boolean isConserved(long resolvedInputCoin, Transaction tx, long keyDeposit) {
    return consumed(resolvedInputCoin, tx, keyDeposit) == produced(tx, keyDeposit);
  }
}
