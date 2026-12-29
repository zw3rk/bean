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

import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.ArrayList;
import java.util.Arrays;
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
  static Events fromBlockTransaction(BlockTransaction transaction) {
    Objects.requireNonNull(transaction, "transaction");
    if (!transaction.decoded()) {
      // "Trusted decoded" is this method's contract. A transaction the block-body decoder CONTAINED
      // (ConwayBlockBody#pair) has no decoded content, and an empty event set is not the truth
      // about
      // it — it would read as "this transaction changed no ledger state". Fail closed, as the
      // sister
      // projections do; the follow path's containment is a follow-path posture, not a projection
      // one.
      throw transaction.decodeFailure();
    }
    return transaction.valid() ? fromTransaction(transaction.tx()) : Events.EMPTY;
  }

  /**
   * Project one exact Conway transaction body and its phase-2 validity.
   *
   * <p>The body must contain exactly one complete CBOR item with no trailing bytes. It is decoded
   * even when {@code phase2Valid} is false, so malformed input never degrades to an apparently
   * valid empty event set. A well-formed phase-2-invalid body produces no state events because only
   * its collateral effects apply.
   */
  public static Events fromBody(byte[] bodyCbor, boolean phase2Valid) {
    return fromBody(bodyCbor, phase2Valid, BodyFormat.CONWAY);
  }

  /**
   * Project one exact transaction body under the selected owner-neutral wire format.
   *
   * <p>{@link BodyFormat#PRE_CONWAY} preserves the Shelley-through-Babbage decoder semantics used
   * by historical replay: legacy update fields are skipped, legacy sets collapse duplicates, and
   * legacy value-domain differences remain accepted. {@link BodyFormat#CONWAY} retains the strict
   * behavior of {@link #fromBody(byte[], boolean)}.
   *
   * <p>The body is decoded even when {@code phase2Valid} is false, so malformed input never
   * degrades to an apparently valid empty event set.
   */
  public static Events fromBody(byte[] bodyCbor, boolean phase2Valid, BodyFormat bodyFormat) {
    return fromBody(bodyCbor, phase2Valid, bodyFormat, TxEnvelope.CONWAY_DECODER_VERSION);
  }

  /**
   * As {@link #fromBody(byte[], boolean, BodyFormat)}, the body framed at {@code decoderVersion}
   * ({@link TxEnvelope#decoderVersionFor(int)} of the block's protocol major), so a Dijkstra body
   * is framed at 12. The typed decode stays the format's own, exactly as the 3-arg entry reads it.
   */
  public static Events fromBody(
      byte[] bodyCbor, boolean phase2Valid, BodyFormat bodyFormat, int decoderVersion) {
    byte[] snapshot = Objects.requireNonNull(bodyCbor, "bodyCbor").clone();
    Objects.requireNonNull(bodyFormat, "bodyFormat");
    requireSingleCborItem(snapshot, "bodyCbor", decoderVersion);
    Transaction transaction = ConwayTx.decodeBody(snapshot, bodyFormat == BodyFormat.PRE_CONWAY);
    return phase2Valid ? fromTransaction(transaction) : Events.EMPTY;
  }

  /**
   * Project one exact standalone Conway transaction. The decoder rejects malformed or trailing
   * input before any state event is returned.
   */
  public static Events fromStandalone(byte[] standaloneCbor) {
    byte[] snapshot = Objects.requireNonNull(standaloneCbor, "standaloneCbor").clone();
    LedgerTransactionProjection.fromStandalone(snapshot);
    ConwayTx.DecodedTransaction transaction = ConwayTx.decodeConwayTransaction(snapshot);
    return transaction.valid() ? fromTransaction(transaction.body()) : Events.EMPTY;
  }

  static Events fromTransaction(Transaction transaction) {
    Objects.requireNonNull(transaction, "transaction");
    List<StakeEvent> stake = new ArrayList<>();
    List<CommitteeEvent> committee = new ArrayList<>();
    List<VoteEvent> vote = new ArrayList<>();
    List<PoolEvent> pool = new ArrayList<>();
    List<DRepEvent> drep = new ArrayList<>();
    List<RegistrationAnchorEvent> registrationAnchors = new ArrayList<>();
    for (Cert certificate : transaction.certificates().certs()) {
      switch (certificate) {
        case Cert.RegStaking registration ->
            stake.add(
                new StakeRegistered(credential(registration.stake()), registration.deposit()));
        case Cert.UnRegStaking deregistration -> {
          Credential projected = credential(deregistration.stake());
          stake.add(new StakeUnregistered(projected, deregistration.refund()));
          vote.add(new VoteDelegationCleared(projected));
        }
        case Cert.DelegStaking delegation -> {
          Credential projected = credential(delegation.stake());
          stake.add(new StakeDelegated(projected, pool(delegation.delegatee())));
          voteTarget(delegation.delegatee())
              .ifPresent(target -> vote.add(new VoteDelegated(projected, target)));
        }
        case Cert.RegDeleg registrationAndDelegation -> {
          Credential projected = credential(registrationAndDelegation.stake());
          stake.add(
              new StakeRegistered(projected, OptionalLong.of(registrationAndDelegation.deposit())));
          stake.add(new StakeDelegated(projected, pool(registrationAndDelegation.delegatee())));
          voteTarget(registrationAndDelegation.delegatee())
              .ifPresent(target -> vote.add(new VoteDelegated(projected, target)));
        }
        case Cert.AuthHotCommittee authorization ->
            committee.add(
                new CommitteeHotAuthorized(
                    credential(authorization.cold()), credential(authorization.hot())));
        case Cert.ResignColdCommittee resignation ->
            // DEBUG-EPOCHSTATE gate 2: re-encode the typed anchor canonically (Cert.Anchor#toCbor;
            // the DebugEpochState encoder re-emits these bytes verbatim).
            committee.add(
                new CommitteeColdResigned(
                    credential(resignation.cold()),
                    resignation.anchor().map(com.zw3rk.bean.ledger.conway.Cert.Anchor::toCbor)));
        case Cert.PoolRegister registration -> {
          var projected =
              new PoolRegistered(
                  new Pool(registration.poolId()),
                  registration.vrfKeyHash(),
                  Optional.ofNullable(registration.metadata())
                      .map(metadata -> anchor(metadata.url(), metadata.hash())),
                  registration.pledge(),
                  registration.cost(),
                  registration.margin(),
                  registration.rewardAccount(),
                  registration.owners(),
                  registration.relays());
          pool.add(projected);
          registrationAnchors.add(projected);
        }
        case Cert.PoolRetire retirement ->
            pool.add(new PoolRetired(new Pool(retirement.poolId()), retirement.epoch()));
        case Cert.RegDRep registration -> {
          var projected =
              new DRepRegistered(
                  credential(registration.drep()),
                  registration.deposit(),
                  registration.anchor().map(a -> anchor(a.url(), a.hash())));
          drep.add(projected);
          registrationAnchors.add(projected);
        }
        case Cert.UnRegDRep unregistration ->
            drep.add(
                new DRepUnregistered(credential(unregistration.drep()), unregistration.refund()));
        default -> {
          // Certificate variants with no projected state remain internal to the ledger artifact.
        }
      }
    }
    return new Events(stake, committee, vote, pool, drep, registrationAnchors);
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

  private static Optional<DRep> voteTarget(Cert.Delegatee delegatee) {
    return switch (delegatee) {
      case Cert.Delegatee.Stake ignored -> Optional.empty();
      case Cert.Delegatee.Vote vote -> Optional.of(drep(vote.drep()));
      case Cert.Delegatee.StakeVote stakeAndVote -> Optional.of(drep(stakeAndVote.drep()));
    };
  }

  private static DRep drep(Cert.DRep drep) {
    return switch (drep) {
      case Cert.DRep.Cred credentialed -> new CredentialDRep(credential(credentialed.credential()));
      case Cert.DRep.AlwaysAbstain ignored -> new AlwaysAbstain();
      case Cert.DRep.AlwaysNoConfidence ignored -> new AlwaysNoConfidence();
    };
  }

  private static Anchor anchor(String url, byte[] hash) {
    return new Anchor(url, hash);
  }

  private static void requireSingleCborItem(byte[] bytes, String label, int decoderVersion) {
    ConwayProjectionCbor.requireSingleCborItem(bytes, label, decoderVersion);
  }

  /**
   * The transaction-body decoder semantics to apply without exposing an internal ledger era type.
   */
  public enum BodyFormat {
    /** Strict Conway transaction-body decoding. */
    CONWAY,
    /** Shelley-through-Babbage historical transaction-body decoding. */
    PRE_CONWAY
  }

  /** Ordered state events grouped by independently consumed state domains. */
  public record Events(
      List<StakeEvent> stake,
      List<CommitteeEvent> committee,
      List<VoteEvent> vote,
      List<PoolEvent> pool,
      List<DRepEvent> drep,
      List<RegistrationAnchorEvent> registrationAnchors) {

    static final Events EMPTY =
        new Events(List.of(), List.of(), List.of(), List.of(), List.of(), List.of());

    public Events {
      stake = List.copyOf(Objects.requireNonNull(stake, "stake"));
      committee = List.copyOf(Objects.requireNonNull(committee, "committee"));
      vote = List.copyOf(Objects.requireNonNull(vote, "vote"));
      pool = List.copyOf(Objects.requireNonNull(pool, "pool"));
      drep = List.copyOf(Objects.requireNonNull(drep, "drep"));
      registrationAnchors =
          List.copyOf(Objects.requireNonNull(registrationAnchors, "registrationAnchors"));
    }
  }

  /**
   * A pool or DRep registration that can carry an off-chain metadata anchor, in original
   * certificate order.
   */
  public sealed interface RegistrationAnchorEvent permits PoolRegistered, DRepRegistered {}

  /** A stake-pool registry change, in certificate order. */
  public sealed interface PoolEvent permits PoolRegistered, PoolRetired {}

  /**
   * A stake-pool registration or re-registration with its complete on-chain registry values.
   *
   * <p>Every byte array is owned by this value and every returned array is a copy. Equality and
   * hashing compare byte-array contents, including every pool owner, rather than array identity.
   */
  public record PoolRegistered(
      Pool pool,
      byte[] vrfKeyHash,
      Optional<Anchor> metadata,
      long pledge,
      long cost,
      double margin,
      byte[] rewardAccount,
      List<byte[]> owners,
      List<String> relays)
      implements PoolEvent, RegistrationAnchorEvent {

    public PoolRegistered {
      Objects.requireNonNull(pool, "pool");
      vrfKeyHash = Objects.requireNonNull(vrfKeyHash, "vrfKeyHash").clone();
      metadata = metadata == null ? Optional.empty() : metadata;
      rewardAccount = Objects.requireNonNull(rewardAccount, "rewardAccount").clone();
      owners =
          Objects.requireNonNull(owners, "owners").stream()
              .map(owner -> Objects.requireNonNull(owner, "owner").clone())
              .toList();
      relays = List.copyOf(Objects.requireNonNull(relays, "relays"));
    }

    /** The pool's VRF key hash. <b>Returns a copy.</b> */
    @Override
    public byte[] vrfKeyHash() {
      return vrfKeyHash.clone();
    }

    /** The reward account. <b>Returns a copy.</b> */
    @Override
    public byte[] rewardAccount() {
      return rewardAccount.clone();
    }

    /** The pool owner key hashes. <b>Returns cloned byte arrays.</b> */
    @Override
    public List<byte[]> owners() {
      return owners.stream().map(byte[]::clone).toList();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof PoolRegistered that
          && pledge == that.pledge
          && cost == that.cost
          && Double.compare(margin, that.margin) == 0
          && pool.equals(that.pool)
          && Arrays.equals(vrfKeyHash, that.vrfKeyHash)
          && metadata.equals(that.metadata)
          && Arrays.equals(rewardAccount, that.rewardAccount)
          && ownerListsEqual(owners, that.owners)
          && relays.equals(that.relays);
    }

    @Override
    public int hashCode() {
      int result = pool.hashCode();
      result = 31 * result + Arrays.hashCode(vrfKeyHash);
      result = 31 * result + metadata.hashCode();
      result = 31 * result + Long.hashCode(pledge);
      result = 31 * result + Long.hashCode(cost);
      result = 31 * result + Double.hashCode(margin);
      result = 31 * result + Arrays.hashCode(rewardAccount);
      result = 31 * result + ownerListHash(owners);
      return 31 * result + relays.hashCode();
    }
  }

  /** A stake pool schedules retirement at an epoch. */
  public record PoolRetired(Pool pool, long epoch) implements PoolEvent {

    public PoolRetired {
      Objects.requireNonNull(pool, "pool");
    }
  }

  /** A DRep registry change, in certificate order. */
  public sealed interface DRepEvent permits DRepRegistered, DRepUnregistered {}

  /** A DRep registration or re-registration and its optional metadata anchor. */
  public record DRepRegistered(Credential credential, long deposit, Optional<Anchor> anchor)
      implements DRepEvent, RegistrationAnchorEvent {

    public DRepRegistered {
      Objects.requireNonNull(credential, "credential");
      anchor = anchor == null ? Optional.empty() : anchor;
    }
  }

  /** A DRep unregistration and its returned deposit. */
  public record DRepUnregistered(Credential credential, long refund) implements DRepEvent {

    public DRepUnregistered {
      Objects.requireNonNull(credential, "credential");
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

  /** A vote-delegation graph change, in certificate order. */
  public sealed interface VoteEvent permits VoteDelegated, VoteDelegationCleared {}

  /** A stake credential delegates its voting power to a DRep target. */
  public record VoteDelegated(Credential credential, DRep drep) implements VoteEvent {

    public VoteDelegated {
      Objects.requireNonNull(credential, "credential");
      Objects.requireNonNull(drep, "drep");
    }
  }

  /** A stake credential deregisters, clearing any existing vote delegation. */
  public record VoteDelegationCleared(Credential credential) implements VoteEvent {

    public VoteDelegationCleared {
      Objects.requireNonNull(credential, "credential");
    }
  }

  /** An owner-neutral DRep delegation target. */
  public sealed interface DRep permits CredentialDRep, AlwaysAbstain, AlwaysNoConfidence {}

  /** A registered DRep identified by a key- or script-based credential. */
  public record CredentialDRep(Credential credential) implements DRep {

    public CredentialDRep {
      Objects.requireNonNull(credential, "credential");
    }
  }

  /** The predefined DRep that always abstains. */
  public record AlwaysAbstain() implements DRep {}

  /** The predefined DRep that always votes no-confidence. */
  public record AlwaysNoConfidence() implements DRep {}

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
  /**
   * DEBUG-EPOCHSTATE gate 2: a committee cold-key resignation also carries the resignation's
   * {@code StrictMaybe Anchor} as verbatim item bytes ({@code [url, hash]}), or empty for an
   * explicit {@code null} ({@code SNothing}, which clears a previously stored anchor). The
   * single-arg form carries no anchor information (callers that never read it).
   */
  public record CommitteeColdResigned(Credential cold, Optional<byte[]> anchorCbor)
      implements CommitteeEvent {
    public CommitteeColdResigned {
      Objects.requireNonNull(cold, "cold");
      Objects.requireNonNull(anchorCbor, "anchorCbor");
      anchorCbor = anchorCbor.map(b -> b.clone());
    }

    public CommitteeColdResigned(Credential cold) {
      this(cold, Optional.empty());
    }

    @Override
    public Optional<byte[]> anchorCbor() {
      return anchorCbor.map(b -> b.clone());
    }
  }

  /** An immutable off-chain metadata anchor. */
  public record Anchor(String url, byte[] hash) {

    public Anchor {
      Objects.requireNonNull(url, "url");
      hash = Objects.requireNonNull(hash, "hash").clone();
    }

    @Override
    public byte[] hash() {
      return hash.clone();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof Anchor that && url.equals(that.url) && Arrays.equals(hash, that.hash);
    }

    @Override
    public int hashCode() {
      return 31 * url.hashCode() + Arrays.hashCode(hash);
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

    @Override
    public boolean equals(Object other) {
      return other instanceof Credential that
          && script == that.script
          && Arrays.equals(hash, that.hash);
    }

    @Override
    public int hashCode() {
      return 31 * Boolean.hashCode(script) + Arrays.hashCode(hash);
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

    @Override
    public boolean equals(Object other) {
      return other instanceof Pool that && Arrays.equals(id, that.id);
    }

    @Override
    public int hashCode() {
      return Arrays.hashCode(id);
    }
  }

  private static boolean ownerListsEqual(List<byte[]> left, List<byte[]> right) {
    if (left.size() != right.size()) {
      return false;
    }
    for (int i = 0; i < left.size(); i++) {
      if (!Arrays.equals(left.get(i), right.get(i))) {
        return false;
      }
    }
    return true;
  }

  private static int ownerListHash(List<byte[]> owners) {
    int result = 1;
    for (byte[] owner : owners) {
      result = 31 * result + Arrays.hashCode(owner);
    }
    return result;
  }
}
