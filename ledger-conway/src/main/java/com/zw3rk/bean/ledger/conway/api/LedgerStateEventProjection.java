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
package com.zw3rk.bean.ledger.conway.api;

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Immutable, owner-neutral projection of the ledger state changes carried by certificates.
 *
 * <p>Raw certificate variants stay inside the ledger artifact. Downstream state trackers consume
 * the records below, so adding or changing a private certificate implementation does not widen the
 * supported cross-repository API.
 */
public final class LedgerStateEventProjection {

  private LedgerStateEventProjection() {}

  /**
   * Project one trusted decoded block transaction. A phase-2-invalid transaction has no ledger
   * state events because only its collateral effects apply.
   */
  public static Events fromBlockTransaction(BlockTransaction transaction) {
    Objects.requireNonNull(transaction, "transaction");
    return transaction.valid() ? fromTransaction(transaction.tx()) : Events.EMPTY;
  }

  /**
   * Project one exact standalone Conway transaction. The decoder rejects malformed or trailing
   * input before any state event is returned.
   */
  public static Events fromStandalone(byte[] standaloneCbor) {
    byte[] snapshot = Objects.requireNonNull(standaloneCbor, "standaloneCbor").clone();
    LedgerTransactionProjection.fromStandalone(snapshot);
    ConwayTx.DecodedTransaction transaction = ConwayTx.decodeTransaction(snapshot);
    return transaction.valid() ? fromTransaction(transaction.body()) : Events.EMPTY;
  }

  static Events fromTransaction(Transaction transaction) {
    Objects.requireNonNull(transaction, "transaction");
    List<StakeEvent> stake = new ArrayList<>();
    List<CommitteeEvent> committee = new ArrayList<>();
    for (Cert certificate : transaction.certificates().certs()) {
      switch (certificate) {
        case Cert.RegStaking registration ->
            stake.add(
                new StakeRegistered(credential(registration.stake()), registration.deposit()));
        case Cert.UnRegStaking deregistration ->
            stake.add(
                new StakeUnregistered(credential(deregistration.stake()), deregistration.refund()));
        case Cert.DelegStaking delegation ->
            stake.add(
                new StakeDelegated(credential(delegation.stake()), pool(delegation.delegatee())));
        case Cert.RegDeleg registrationAndDelegation -> {
          Credential projected = credential(registrationAndDelegation.stake());
          stake.add(
              new StakeRegistered(projected, OptionalLong.of(registrationAndDelegation.deposit())));
          stake.add(new StakeDelegated(projected, pool(registrationAndDelegation.delegatee())));
        }
        case Cert.AuthHotCommittee authorization ->
            committee.add(
                new CommitteeHotAuthorized(
                    credential(authorization.cold()), credential(authorization.hot())));
        case Cert.ResignColdCommittee resignation ->
            committee.add(new CommitteeColdResigned(credential(resignation.cold())));
        default -> {
          // Pool and DRep state events are added here as their downstream consumers migrate.
        }
      }
    }
    return new Events(stake, committee);
  }

  private static Credential credential(com.zw3rk.bean.ledger.conway.Credential credential) {
    return new Credential(credential.isScript(), credential.hash());
  }

  private static Optional<Pool> pool(Cert.Delegatee delegatee) {
    return switch (delegatee) {
      case Cert.Delegatee.Stake stake -> Optional.of(new Pool(stake.poolId()));
      case Cert.Delegatee.StakeVote stakeAndVote -> Optional.of(new Pool(stakeAndVote.poolId()));
      case Cert.Delegatee.Vote ignored -> Optional.empty();
    };
  }

  /** Ordered state events grouped by independently consumed state domains. */
  public record Events(List<StakeEvent> stake, List<CommitteeEvent> committee) {

    static final Events EMPTY = new Events(List.of(), List.of());

    public Events {
      stake = List.copyOf(Objects.requireNonNull(stake, "stake"));
      committee = List.copyOf(Objects.requireNonNull(committee, "committee"));
    }
  }

  /** A staking state change. */
  public sealed interface StakeEvent permits StakeRegistered, StakeUnregistered, StakeDelegated {}

  /** A stake credential registration and its optional explicit deposit. */
  public record StakeRegistered(Credential credential, OptionalLong deposit) implements StakeEvent {

    public StakeRegistered {
      Objects.requireNonNull(credential, "credential");
      deposit = deposit == null ? OptionalLong.empty() : deposit;
    }
  }

  /** A stake credential deregistration and its optional explicit refund. */
  public record StakeUnregistered(Credential credential, OptionalLong refund)
      implements StakeEvent {

    public StakeUnregistered {
      Objects.requireNonNull(credential, "credential");
      refund = refund == null ? OptionalLong.empty() : refund;
    }
  }

  /** A stake credential's pool delegation; vote-only delegation carries no pool. */
  public record StakeDelegated(Credential credential, Optional<Pool> pool) implements StakeEvent {

    public StakeDelegated {
      Objects.requireNonNull(credential, "credential");
      pool = pool == null ? Optional.empty() : pool;
    }
  }

  /** A constitutional-committee authorization or resignation. */
  public sealed interface CommitteeEvent permits CommitteeHotAuthorized, CommitteeColdResigned {}

  /** A cold committee credential authorizes or rotates to a hot credential. */
  public record CommitteeHotAuthorized(Credential cold, Credential hot) implements CommitteeEvent {

    public CommitteeHotAuthorized {
      Objects.requireNonNull(cold, "cold");
      Objects.requireNonNull(hot, "hot");
    }
  }

  /** A cold committee credential resigns. */
  public record CommitteeColdResigned(Credential cold) implements CommitteeEvent {

    public CommitteeColdResigned {
      Objects.requireNonNull(cold, "cold");
    }
  }

  /** An immutable key- or script-based staking credential. */
  public record Credential(boolean script, byte[] hash) {

    public Credential {
      hash = Objects.requireNonNull(hash, "hash").clone();
      if (hash.length != 28) {
        throw new IllegalArgumentException("credential hash must be 28 bytes, was " + hash.length);
      }
    }

    @Override
    public byte[] hash() {
      return hash.clone();
    }
  }

  /** An immutable stake-pool identifier. */
  public record Pool(byte[] id) {

    public Pool {
      id = Objects.requireNonNull(id, "id").clone();
      if (id.length != 28) {
        throw new IllegalArgumentException("pool id must be 28 bytes, was " + id.length);
      }
    }

    @Override
    public byte[] id() {
      return id.clone();
    }
  }
}
