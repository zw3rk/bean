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
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * The Conway certificate state — the delegation/pool/deposit/DRep state folded from the chain
 * (HE-B2 skeleton, {@code lode/plan/certstate.md}). This is the <b>B2.1 immutable skeleton</b>: the
 * core maps and a value-style fold. Wiring the full {@link Certificates} decode (all 17 cert tags),
 * committee/gov-action state, the snapshot rotation, and the cardano-node cross-check are the later
 * sub-plan steps (B2.2–B2.7).
 *
 * <p><b>Immutable value.</b> Every {@code applyX}/{@code with} returns a new {@code CertState}; the
 * maps are defensively copied. This is what lets a follower checkpoint it per block and roll it
 * back precisely on a reorg (the same discipline as {@code GovernanceTracker}/{@code
 * LedgerStateTracker}), and share it freely across virtual threads.
 *
 * <p><b>Deposits are recorded, not recomputed.</b> Conway refunds the deposit that was
 * <em>paid</em> (per registered credential/pool/DRep), not the current protocol parameter — so each
 * map stores the paid amount, which conservation (HE-B4) reads.
 *
 * <p>Pool ids are keyed by lowercase hex (a 28-byte hash is not a content-comparable map key as a
 * raw {@code byte[]}); stake/DRep credentials key directly on {@link Credential} (which
 * content-compares its hash).
 */
public record CertState(
    Map<Credential, Long> stakeDeposits,
    Map<Credential, String> delegations,
    Map<String, Long> poolDeposits,
    Map<Credential, Long> drepDeposits) {

  /** The empty state (no registrations) — the bootstrap value before any cert is folded. */
  public static final CertState EMPTY = new CertState(Map.of(), Map.of(), Map.of(), Map.of());

  /** Defensive immutable copies (rejects null values, per {@link Map#copyOf}). */
  public CertState {
    stakeDeposits = Map.copyOf(stakeDeposits);
    delegations = Map.copyOf(delegations);
    poolDeposits = Map.copyOf(poolDeposits);
    drepDeposits = Map.copyOf(drepDeposits);
  }

  // ---- folds (each returns a new value) ------------------------------------------------------

  /** Register a stake credential, recording the key deposit it paid. */
  public CertState registerStakeKey(Credential cred, long deposit) {
    return new CertState(
        put(stakeDeposits, cred, deposit), delegations, poolDeposits, drepDeposits);
  }

  /** Unregister a stake credential — removes its deposit record and any pool delegation. */
  public CertState unregisterStakeKey(Credential cred) {
    return new CertState(
        remove(stakeDeposits, cred), remove(delegations, cred), poolDeposits, drepDeposits);
  }

  /** Delegate a (registered) stake credential to a pool (hex id). */
  public CertState delegate(Credential cred, String poolIdHex) {
    return new CertState(
        stakeDeposits, put(delegations, cred, poolIdHex), poolDeposits, drepDeposits);
  }

  /** Register (or re-register) a pool, recording the pool deposit it paid. */
  public CertState registerPool(String poolIdHex, long deposit) {
    return new CertState(
        stakeDeposits, delegations, put(poolDeposits, poolIdHex, deposit), drepDeposits);
  }

  /** Retire a pool — removes it from the registered set (the deposit refund is the caller's). */
  public CertState retirePool(String poolIdHex) {
    return new CertState(stakeDeposits, delegations, remove(poolDeposits, poolIdHex), drepDeposits);
  }

  /** Register a DRep, recording its deposit. */
  public CertState registerDRep(Credential cred, long deposit) {
    return new CertState(
        stakeDeposits, delegations, poolDeposits, put(drepDeposits, cred, deposit));
  }

  /** Unregister a DRep. */
  public CertState unregisterDRep(Credential cred) {
    return new CertState(stakeDeposits, delegations, poolDeposits, remove(drepDeposits, cred));
  }

  // ---- fold the decoded certificates (B2.2) --------------------------------------------------

  /**
   * Fold a transaction's {@link Certificates} (in order) into the state (HE-B2.2). Immediate-effect
   * certs — stake/DRep registration, delegation, pool registration — update the maps here;
   * scheduled or governance-VState certs (pool retirement, committee hot-key/resign, DRep anchor
   * update) are no-ops on these core maps and are applied by the later VState/epoch-boundary steps
   * (B2.7). {@code keyDeposit}/{@code poolDeposit}/{@code drepDeposit} are the protocol-parameter
   * defaults used when a cert does not carry its own deposit (Conway records the deposit that was
   * paid, which HE-B4 conservation reads).
   */
  public CertState applyCertificates(
      Certificates certs, long keyDeposit, long poolDeposit, long drepDeposit) {
    CertState s = this;
    for (Cert c : certs.certs()) {
      s = s.applyCert(c, keyDeposit, poolDeposit, drepDeposit);
    }
    return s;
  }

  /** Fold one certificate. Package-visible for unit testing the per-cert effect. */
  CertState applyCert(Cert c, long keyDeposit, long poolDeposit, long drepDeposit) {
    return switch (c) {
      case Cert.RegStaking r -> registerStakeKey(r.stake(), r.deposit().orElse(keyDeposit));
      case Cert.UnRegStaking u -> unregisterStakeKey(u.stake());
      case Cert.DelegStaking d -> delegateTo(d.stake(), d.delegatee());
      case Cert.RegDeleg r ->
          registerStakeKey(r.stake(), r.deposit()).delegateTo(r.stake(), r.delegatee());
      case Cert.RegDRep r -> registerDRep(r.drep(), r.deposit());
      case Cert.UnRegDRep u -> unregisterDRep(u.drep());
      case Cert.PoolRegister p -> registerPool(hex(p.poolId()), poolDeposit);
      // Scheduled / governance VState — no immediate effect on these core maps (applied in B2.7):
      case Cert.UpdateDRep ignored -> this;
      case Cert.PoolRetire ignored -> this; // retirement is applied at the scheduled epoch boundary
      case Cert.AuthHotCommittee ignored -> this;
      case Cert.ResignColdCommittee ignored -> this;
    };
  }

  private CertState delegateTo(Credential stake, Cert.Delegatee delegatee) {
    return switch (delegatee) {
      case Cert.Delegatee.Stake s -> delegate(stake, hex(s.poolId()));
      case Cert.Delegatee.StakeVote sv -> delegate(stake, hex(sv.poolId()));
      // Vote-only delegation sets a DRep, not a pool — VoteDelegationState tracks the DRep target.
      case Cert.Delegatee.Vote ignored -> this;
    };
  }

  private static String hex(byte[] bytes) {
    return HexFormat.of().formatHex(bytes);
  }

  // ---- queries (the consumers: HE-B3 gov-state checks, HE-B4 conservation) --------------------

  /** Whether a stake credential is registered (DState membership). */
  public boolean isStakeRegistered(Credential cred) {
    return stakeDeposits.containsKey(cred);
  }

  /** The pool (hex id) a credential is delegated to, if any. */
  public Optional<String> delegationOf(Credential cred) {
    return Optional.ofNullable(delegations.get(cred));
  }

  /** Whether a pool (hex id) is registered (PState membership). */
  public boolean isPoolRegistered(String poolIdHex) {
    return poolDeposits.containsKey(poolIdHex);
  }

  /** The deposit recorded for a registered pool — the amount conservation refunds (HE-B4). */
  public OptionalLong poolDeposit(String poolIdHex) {
    Long d = poolDeposits.get(poolIdHex);
    return d == null ? OptionalLong.empty() : OptionalLong.of(d);
  }

  /** The deposit recorded for a registered stake credential. */
  public OptionalLong stakeDeposit(Credential cred) {
    Long d = stakeDeposits.get(cred);
    return d == null ? OptionalLong.empty() : OptionalLong.of(d);
  }

  /** Whether a DRep is registered (VState membership) — for DisallowedVoters (HE-B3). */
  public boolean isDRepRegistered(Credential cred) {
    return drepDeposits.containsKey(cred);
  }

  // ---- helpers ------------------------------------------------------------------------------

  private static <K, V> Map<K, V> put(Map<K, V> base, K key, V value) {
    Map<K, V> next = new HashMap<>(base);
    next.put(key, value);
    return next;
  }

  private static <K, V> Map<K, V> remove(Map<K, V> base, K key) {
    if (!base.containsKey(key)) {
      return base;
    }
    Map<K, V> next = new HashMap<>(base);
    next.remove(key);
    return next;
  }
}
