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

import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The live <b>certificate / stake / pool state</b> maintained from the followed chain — the part of
 * the ledger beyond the UTxO that Praos leader election and epoch transitions need (plan 1b/1c,
 * {@code lode/plan/block-producer-readiness.md}). Today only the UTxO is tracked live ({@link
 * LedgerDb}); this is the sibling subsystem that tracks who is registered, who delegates to which
 * pool, and which pools exist — so the per-epoch stake-pool distribution {@link PoolDistribution}
 * can be derived from the chain instead of frozen at the bootstrap snapshot.
 *
 * <p><b>Scope landed.</b> The certificate effects on the delegation map, the
 * registered-stake-credential set, and the registered-pool set ({@code poolId → VRF key hash}),
 * plus the live <b>incremental stake</b> ({@link IncrementalStake}) — each staking credential's
 * UTxO-controlled lovelace, maintained as outputs are produced/consumed (resolving each output's
 * staking part via {@link Addresses}). What is <em>not</em> yet here, and why {@link
 * #poolDistributionForEpoch} returns empty:
 *
 * <ul>
 *   <li><b>Snapshot rotation</b> — taking the {@code mark} snapshot at the epoch boundary and
 *       rotating {@code mark → set → go}, plus applying pending pool retirements. The distribution
 *       that governs epoch {@code e} is the ~2-epoch-delayed snapshot (exact wiring per {@code
 *       lode/research/ledger/snapshot-format.md}). (1b, next step.)
 *   <li><b>Pots &amp; rewards</b> — treasury/reserves and the epoch-boundary reward update +
 *       deposit refunds; the reward balance is the other half of a credential's active stake. (1c.)
 *   <li><b>is_valid=false collateral</b> — a phase-2-failed transaction consumes its collateral
 *       (not its inputs) and produces its collateral-return output; {@link #applyTransaction} folds
 *       only the valid-transaction input/output flow today. A small, documented stake gap until
 *       phase-2 (M5), caught by the live distribution cross-check.
 * </ul>
 *
 * <p><b>Mutable state behind a synchronization contract.</b> Unlike the small immutable governance
 * accumulators, the cert/stake maps are large (≈1M stake credentials on mainnet) so copy-on-write
 * per block is impractical; this mirrors {@link LedgerDb}'s in-place mutation. The single writer is
 * the follow loop; this class itself is <em>not</em> synchronized — confinement and locking are the
 * caller's responsibility (the {@code LedgerStateTracker} holds it under its monitor).
 *
 * <p><b>Rollback (open design decision).</b> A reorg within {@code k} can change which certificates
 * are in effect, which changes leadership — so unlike the forward-only governance accumulators, the
 * cert/stake state needs <em>precise</em> undo before it feeds leader-election validation. The
 * intended mechanism is a bounded per-block diff history (as {@link LedgerDb} keeps for the UTxO);
 * it is not built yet. Until then {@link #note} is a no-op placeholder and callers must treat a
 * rolled-back range as state they cannot yet trust.
 */
public final class LedgerState {

  private static final HexFormat HEX = HexFormat.of();

  /** staking credential → pool id it delegates to (28-byte cold-key hash). */
  private final Map<Credential, byte[]> delegations = new HashMap<>();

  /** the set of currently-registered staking credentials. */
  private final Set<Credential> registeredStake = new HashSet<>();

  /** registered pools: pool id (hex) → VRF key hash. */
  private final Map<String, byte[]> registeredPools = new HashMap<>();

  /**
   * each staking credential's UTxO-controlled lovelace, maintained per produced/consumed output.
   */
  private final IncrementalStake stake = new IncrementalStake();

  /** Start from empty state (a fresh chain). A snapshot-seeded constructor follows in 1b step 2. */
  public LedgerState() {}

  /**
   * Fold one transaction's stake-side certificates into the running state, in {@code register →
   * delegate → pool-register} order. For a chain-valid transaction this yields the same end state
   * as strict per-certificate ordering (you cannot delegate an unregistered credential), so the
   * split is safe here; strict ordering only matters once we <em>validate</em> certificate
   * preconditions (plan TX-5). Pool retirements are recorded by id but only take effect at the
   * epoch boundary, applied by the snapshot rotation (not yet built), so they are ignored here.
   */
  public void applyStakeCerts(StakeDelegationCerts.TxStakeCerts certs) {
    for (Credential c : certs.stakeRegistrations()) {
      registeredStake.add(c);
    }
    for (StakeDelegationCerts.PoolDelegation d : certs.poolDelegations()) {
      delegations.put(d.staker(), d.poolId());
    }
    for (StakeDelegationCerts.PoolRegistration p : certs.poolRegistrations()) {
      registeredPools.put(HEX.formatHex(p.poolId()), p.vrfKeyHash());
    }
    for (Credential c : certs.stakeDeregistrations()) {
      registeredStake.remove(c);
      delegations.remove(c); // a deregistered credential no longer delegates
    }
  }

  /**
   * Fold one <em>valid</em> transaction's input/output flow into the incremental stake: each spent
   * input leaves the UTxO (subtracting its staking credential's stake), each output enters it
   * (adding to the staking credential in its address). The produced output's ref is {@code (txId,
   * index)} where {@code txId} is the transaction-body hash ({@link Transaction#txId()}). A
   * transaction never spends its own outputs, so the within-transaction order of consume vs produce
   * is immaterial; across a block, transactions must be applied in block order so a later
   * transaction can spend an earlier one's output.
   */
  public void applyTransaction(Transaction tx) {
    for (Transaction.Input in : tx.inputs()) {
      stake.consume(in);
    }
    List<Transaction.Output> outs = tx.outputs();
    for (int i = 0; i < outs.size(); i++) {
      Transaction.Output o = outs.get(i);
      stake.produce(new Transaction.Input(tx.txId(), i), o.address(), o.value().coin());
    }
  }

  /**
   * Seed one snapshot UTxO output into the incremental stake (the bootstrap-resume path): replay
   * every entry of the loaded snapshot UTxO through this so a later {@link #applyTransaction} that
   * spends a pre-snapshot output can subtract its stake. A no-op for outputs without a staking
   * credential.
   */
  public void seedUtxo(Transaction.Input outRef, byte[] address, long coin) {
    stake.produce(outRef, address, coin);
  }

  /** The UTxO-controlled lovelace of {@code stakeCredential} (the reward half is added in 1c). */
  public long utxoStakeOf(Credential stakeCredential) {
    return stake.stakeOf(stakeCredential);
  }

  /** The number of distinct staking credentials currently controlling UTxO stake. */
  public int stakeCredentialCount() {
    return stake.credentialCount();
  }

  /** The number of staking credentials currently delegating to some pool. */
  public int delegationCount() {
    return delegations.size();
  }

  /** The pool {@code poolId} (hex) that {@code staker} delegates to, if any. */
  public Optional<String> delegatedPool(Credential staker) {
    byte[] pool = delegations.get(staker);
    return pool == null ? Optional.empty() : Optional.of(HEX.formatHex(pool));
  }

  /** Whether {@code staker} is currently a registered staking credential. */
  public boolean isRegistered(Credential staker) {
    return registeredStake.contains(staker);
  }

  /** The number of currently-registered pools. */
  public int registeredPoolCount() {
    return registeredPools.size();
  }

  /** Whether a pool with id {@code poolIdHex} is currently registered. */
  public boolean isPoolRegistered(String poolIdHex) {
    return registeredPools.containsKey(poolIdHex);
  }

  /**
   * The stake-pool distribution governing leader election in {@code epoch}, or empty until the
   * incremental-stake + snapshot-rotation increments land (see the class note). Always empty in
   * this increment — the seam exists so the header validator can wire to it without behaviour
   * change ({@link PoolDistributionSource}).
   */
  public Optional<PoolDistribution> poolDistributionForEpoch(long epoch) {
    return Optional.empty();
  }

  /**
   * Placeholder for the rollback diff history (see the class note): records a chain point a reorg
   * rewound to. A no-op until precise per-block undo is built.
   */
  public void note(LedgerPoint point) {
    // intentionally empty until the diff-history rollback mechanism is implemented
  }
}
