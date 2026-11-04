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
 *   produced = Σ output coin  +  fee  +  key-registration deposits  +  explicit deposits  +  governance proposal deposits  +  treasury donation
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
    // Overflow-checked: a coin/deposit sum that exceeds int64 is out of range for any conserving
    // tx (cardano-ledger's Coin is unbounded Integer and rejects it); throwing here, caught by
    // isConserved as "not conserved", avoids a silent long wrap fabricating a false balance.
    long consumed = Math.addExact(resolvedInputCoin, tx.withdrawals());
    consumed =
        Math.addExact(consumed, Math.multiplyExact((long) c.keyDeregistrations(), keyDeposit));
    return Math.addExact(consumed, c.explicitRefunds());
  }

  /**
   * The produced side: output coin + fee + deposits charged by this tx's certificates (implicit
   * pre-Conway {@code keyDeposit} per registration, plus Conway explicit cert deposits) + Conway
   * <b>governance proposal deposits</b> + treasury donation.
   *
   * <p>The governance proposal deposit (Conway {@code proposal_procedure}, body key 20) is part of
   * preservation of value just like a certificate deposit — each tabled proposal locks {@code
   * govActionDeposit} into the deposit pot (refunded later to its return account). It is
   * <em>not</em> a certificate, so it is summed here from {@link
   * Transaction#governanceProposals()}. (Found by the full from-genesis replay: Conway proposal txs
   * were the only conservation outliers — the windowed check missed them because those txs' inputs
   * did not resolve within a sample window.)
   */
  public static long produced(Transaction tx, long keyDeposit) {
    // Overflow-checked (see consumed): an int64-overflowing produced sum cannot conserve, so
    // Math.addExact throws rather than wrapping mod 2^64 into a false balance.
    if (tx.fee() < 0 || tx.donation() < 0) {
      throw new ArithmeticException("coin >= 2^63 overflows signed long");
    }
    Certificates c = tx.certificates();
    long produced = Math.addExact(tx.fee(), tx.donation());
    produced = Math.addExact(produced, c.explicitDeposits());
    produced = Math.addExact(produced, Math.multiplyExact((long) c.keyRegistrations(), keyDeposit));
    for (Transaction.Output o : tx.outputs()) {
      produced = Math.addExact(produced, o.value().coin());
    }
    for (Governance.ProposalProcedure p : tx.governanceProposals()) {
      produced = Math.addExact(produced, p.deposit());
    }
    return produced;
  }

  /**
   * True iff the transaction conserves ADA: {@link #consumed} equals {@link #produced}. The caller
   * must have resolved every input and must not call this for a pool-registration transaction (see
   * the class doc).
   */
  public static boolean isConserved(long resolvedInputCoin, Transaction tx, long keyDeposit) {
    try {
      return consumed(resolvedInputCoin, tx, keyDeposit) == produced(tx, keyDeposit);
    } catch (ArithmeticException overflow) {
      // A coin sum that overflows int64 is out of range for any conserving tx — the node's
      // unbounded-Integer Coin computes the true sum and rejects it. Report not-conserved rather
      // than letting a long wrap silently fabricate a balance.
      return false;
    }
  }

  private static final java.math.BigInteger TWO_POW_64 = java.math.BigInteger.ONE.shiftLeft(64);

  /**
   * A coin/deposit field as its exact <em>unsigned</em> 64-bit magnitude. Coins are uint64 on the
   * wire but held as a signed {@code long}, so a value ≥ 2^63 reads negative; reconstruct the true
   * magnitude so conservation sums match cardano-ledger's unbounded {@code Coin}. (The same {@code
   * u64} {@link LedgerValidator} uses; exposed here for the era-aggregate callers.)
   */
  public static java.math.BigInteger u64(long coin) {
    return coin >= 0
        ? java.math.BigInteger.valueOf(coin)
        : java.math.BigInteger.valueOf(coin).add(TWO_POW_64);
  }

  /**
   * The <em>consumed</em> ADA of a single transaction level as an overflow-safe unsigned-64
   * BigInteger: {@code Σ resolved-input coin + withdrawals + key-deregistration refunds (× the
   * protocol keyDeposit) + explicit refunds}. {@code keyDeposit < 0} skips the key-deposit term
   * (the relaxed/test path without protocol parameters), matching {@link LedgerValidator}'s
   * conservation. This is the per-level building block the Dijkstra era sums across the parent and
   * all its sub-transactions (cardano-ledger {@code getConsumedDijkstraValue}).
   */
  public static java.math.BigInteger consumedBig(
      java.math.BigInteger resolvedInputCoin, Transaction tx, long keyDeposit) {
    Certificates c = tx.certificates();
    java.math.BigInteger consumed =
        resolvedInputCoin.add(u64(tx.withdrawals())).add(u64(c.explicitRefunds()));
    if (keyDeposit >= 0 && c.keyDeregistrations() != 0) {
      consumed =
          consumed.add(
              u64(keyDeposit).multiply(java.math.BigInteger.valueOf(c.keyDeregistrations())));
    }
    return consumed;
  }

  /**
   * The <em>produced</em> ADA of a single transaction level as an overflow-safe unsigned-64
   * BigInteger: {@code fee + donation + Σ output coin + explicit cert deposits + key-registration
   * deposits (× keyDeposit) + governance proposal deposits}. {@code keyDeposit < 0} skips the
   * key-deposit term. Pool-registration deposits are <b>not</b> accounted here — they depend on the
   * registered-pool set the pure function does not see (see the class doc); the caller must apply
   * the pool-registration carve-out per level. A sub-transaction body carries no fee (key 2 absent
   * → {@code tx.fee() == 0}), so summing this across levels naturally charges the single parent fee
   * only (cardano-ledger {@code dijkstraSubTxProducedValue} has no fee term).
   */
  public static java.math.BigInteger producedBig(Transaction tx, long keyDeposit) {
    Certificates c = tx.certificates();
    java.math.BigInteger produced =
        u64(tx.fee()).add(u64(tx.donation())).add(u64(c.explicitDeposits()));
    if (keyDeposit >= 0 && c.keyRegistrations() != 0) {
      produced =
          produced.add(
              u64(keyDeposit).multiply(java.math.BigInteger.valueOf(c.keyRegistrations())));
    }
    for (Transaction.Output o : tx.outputs()) {
      produced = produced.add(u64(o.value().coin()));
    }
    for (Governance.ProposalProcedure p : tx.governanceProposals()) {
      produced = produced.add(u64(p.deposit()));
    }
    return produced;
  }
}
