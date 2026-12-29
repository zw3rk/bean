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
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Immutable, owner-neutral projection of the governance carried by a transaction body.
 *
 * <p>The ledger's validation and governance-state implementations remain private to the node owner.
 * This facade exposes the stable on-chain values needed by index and archive consumers, including
 * every governance-action arm and metadata anchor, without exporting those internal classes.
 */
public final class LedgerGovernanceProjection {

  private static final BigInteger MAX_WORD64 =
      BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);

  private LedgerGovernanceProjection() {}

  /**
   * Project one exact Conway transaction body and its phase-2 validity.
   *
   * <p>The body must contain exactly one complete CBOR item with no trailing bytes. It is decoded
   * even when {@code phase2Valid} is false, so malformed input never degrades to an apparently
   * valid empty projection. A well-formed phase-2-invalid body retains its exact transaction id but
   * produces no governance events because only collateral effects apply.
   */
  public static TransactionGovernance fromBody(byte[] bodyCbor, boolean phase2Valid) {
    return fromBody(bodyCbor, phase2Valid, LedgerStateEventProjection.BodyFormat.CONWAY);
  }

  /**
   * Project one exact transaction body under the selected owner-neutral wire format.
   *
   * <p>Governance exists only in Conway. A pre-Conway body is decoded with the historical
   * transaction semantics, but any governance keys fail closed instead of being reinterpreted as
   * valid historical state.
   */
  public static TransactionGovernance fromBody(
      byte[] bodyCbor, boolean phase2Valid, LedgerStateEventProjection.BodyFormat bodyFormat) {
    return fromBody(bodyCbor, phase2Valid, bodyFormat, TxEnvelope.CONWAY_DECODER_VERSION);
  }

  /**
   * As {@link #fromBody(byte[], boolean, LedgerStateEventProjection.BodyFormat)}, the body framed
   * at {@code decoderVersion} ({@link TxEnvelope#decoderVersionFor(int)} of the block's protocol
   * major), so a Dijkstra body is framed at 12. The typed decode stays the format's own.
   */
  public static TransactionGovernance fromBody(
      byte[] bodyCbor,
      boolean phase2Valid,
      LedgerStateEventProjection.BodyFormat bodyFormat,
      int decoderVersion) {
    byte[] snapshot = Objects.requireNonNull(bodyCbor, "bodyCbor").clone();
    Objects.requireNonNull(bodyFormat, "bodyFormat");
    requireSingleCborItem(snapshot, "bodyCbor", decoderVersion);
    boolean preConway = bodyFormat == LedgerStateEventProjection.BodyFormat.PRE_CONWAY;
    Transaction transaction = ConwayTx.decodeBody(snapshot, preConway);
    if (preConway && transaction.hasGovernanceActions()) {
      throw new IllegalArgumentException("pre-Conway transaction body carries governance keys");
    }
    TransactionGovernance projected = project(transaction);
    return phase2Valid
        ? projected
        : new TransactionGovernance(projected.txId(), List.of(), List.of(), List.of());
  }

  private static TransactionGovernance project(Transaction transaction) {
    byte[] txId = transaction.txId();
    List<Proposal> proposals = new ArrayList<>();
    List<AnchorEvent> anchorEvents = new ArrayList<>();
    List<Governance.ProposalProcedure> internalProposals = transaction.governance().proposals();
    for (int index = 0; index < internalProposals.size(); index++) {
      Governance.ProposalProcedure source = internalProposals.get(index);
      ActionId id = new ActionId(txId, index);
      Optional<LedgerStateEventProjection.Anchor> proposalAnchor = anchor(source.anchor());
      GovernanceAction action = action(source.action());
      Proposal proposal =
          new Proposal(id, source.deposit(), source.rewardAccount(), action, proposalAnchor);
      proposals.add(proposal);
      proposalAnchor.ifPresent(value -> anchorEvents.add(new ProposalAnchor(id, value)));
      if (action instanceof NewConstitution constitution) {
        constitution
            .anchor()
            .ifPresent(value -> anchorEvents.add(new ConstitutionAnchor(id, value)));
      }
    }

    List<VoteRecord> votes = new ArrayList<>();
    for (Map.Entry<Governance.Voter, Map<Governance.GovActionId, Governance.Vote>> voterEntry :
        transaction.governance().votes().entrySet()) {
      Voter voter = voter(voterEntry.getKey());
      Map<Governance.GovActionId, com.zw3rk.bean.ledger.conway.Cert.Anchor> voterAnchors =
          transaction.governance().voteAnchors().getOrDefault(voterEntry.getKey(), Map.of());
      for (Map.Entry<Governance.GovActionId, Governance.Vote> voteEntry :
          voterEntry.getValue().entrySet()) {
        ActionId id = actionId(voteEntry.getKey());
        Optional<LedgerStateEventProjection.Anchor> voteAnchor =
            anchor(Optional.ofNullable(voterAnchors.get(voteEntry.getKey())));
        VoteRecord vote = new VoteRecord(voter, id, vote(voteEntry.getValue()), voteAnchor);
        votes.add(vote);
        voteAnchor.ifPresent(value -> anchorEvents.add(new VoteAnchor(voter, id, value)));
      }
    }
    return new TransactionGovernance(txId, proposals, votes, anchorEvents);
  }

  private static GovernanceAction action(Governance.GovAction source) {
    return switch (source) {
      case Governance.GovAction.ParameterChange parameter ->
          new ParameterChange(
              actionId(parameter.prevActionId()),
              parameter.protocolParamUpdate(),
              copyOptionalBytes(parameter.guardrailScriptHash()));
      case Governance.GovAction.HardForkInitiation hardFork ->
          new HardForkInitiation(
              actionId(hardFork.prevActionId()),
              new ProtocolVersion(
                  hardFork.protocolVersion().major(), hardFork.protocolVersion().exactMinor()));
      case Governance.GovAction.TreasuryWithdrawals treasury ->
          new TreasuryWithdrawals(
              withdrawals(treasury.rewardAccounts(), treasury.coins()),
              copyOptionalBytes(treasury.guardrailScriptHash()));
      case Governance.GovAction.NoConfidence noConfidence ->
          new NoConfidence(actionId(noConfidence.prevActionId()));
      case Governance.GovAction.UpdateCommittee committee ->
          new UpdateCommittee(
              actionId(committee.prevActionId()),
              committee.removed().stream().map(LedgerGovernanceProjection::credential).toList(),
              committee.added().stream()
                  .map(
                      member ->
                          new CommitteeMember(credential(member.coldCredential()), member.epoch()))
                  .toList(),
              new Rational(committee.quorum().numerator(), committee.quorum().denominator()));
      case Governance.GovAction.NewConstitution constitution ->
          new NewConstitution(
              actionId(constitution.prevActionId()),
              copyOptionalBytes(constitution.scriptHash()),
              anchor(constitution.anchor()));
      case Governance.GovAction.InfoAction ignored -> new InfoAction();
    };
  }

  private static List<Withdrawal> withdrawals(List<byte[]> rewardAccounts, List<Long> coins) {
    if (rewardAccounts.size() != coins.size()) {
      throw new IllegalStateException(
          "treasury withdrawal accounts and coins have different cardinality");
    }
    List<Withdrawal> projected = new ArrayList<>(rewardAccounts.size());
    for (int index = 0; index < rewardAccounts.size(); index++) {
      projected.add(new Withdrawal(rewardAccounts.get(index), coins.get(index)));
    }
    return List.copyOf(projected);
  }

  private static Voter voter(Governance.Voter source) {
    return new Voter(
        switch (source.role()) {
          case CC_HOT_KEY -> Role.CC_HOT_KEY;
          case CC_HOT_SCRIPT -> Role.CC_HOT_SCRIPT;
          case DREP_KEY -> Role.DREP_KEY;
          case DREP_SCRIPT -> Role.DREP_SCRIPT;
          case POOL_KEY -> Role.POOL_KEY;
        },
        source.hash());
  }

  private static Vote vote(Governance.Vote source) {
    return switch (source) {
      case NO -> Vote.NO;
      case YES -> Vote.YES;
      case ABSTAIN -> Vote.ABSTAIN;
    };
  }

  private static Optional<ActionId> actionId(Optional<Governance.GovActionId> source) {
    return source.map(LedgerGovernanceProjection::actionId);
  }

  private static ActionId actionId(Governance.GovActionId source) {
    return new ActionId(source.txId(), source.index());
  }

  private static LedgerStateEventProjection.Credential credential(
      com.zw3rk.bean.ledger.conway.Credential source) {
    return new LedgerStateEventProjection.Credential(source.isScript(), source.hash());
  }

  private static Optional<LedgerStateEventProjection.Anchor> anchor(
      Optional<com.zw3rk.bean.ledger.conway.Cert.Anchor> source) {
    return source.map(value -> new LedgerStateEventProjection.Anchor(value.url(), value.hash()));
  }

  private static Optional<byte[]> copyOptionalBytes(Optional<byte[]> source) {
    return Objects.requireNonNull(source, "source").map(byte[]::clone);
  }

  private static void requireSingleCborItem(byte[] bytes, String label, int decoderVersion) {
    ConwayProjectionCbor.requireSingleCborItem(bytes, label, decoderVersion);
  }

  /** Governance from one transaction body, with every collection in original traversal order. */
  public record TransactionGovernance(
      byte[] txId,
      List<Proposal> proposals,
      List<VoteRecord> votes,
      List<AnchorEvent> anchorEvents) {

    public TransactionGovernance {
      txId = exactBytes(txId, 32, "txId");
      proposals = List.copyOf(Objects.requireNonNull(proposals, "proposals"));
      votes = List.copyOf(Objects.requireNonNull(votes, "votes"));
      anchorEvents = List.copyOf(Objects.requireNonNull(anchorEvents, "anchorEvents"));
    }

    @Override
    public byte[] txId() {
      return txId.clone();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof TransactionGovernance that
          && Arrays.equals(txId, that.txId)
          && proposals.equals(that.proposals)
          && votes.equals(that.votes)
          && anchorEvents.equals(that.anchorEvents);
    }

    @Override
    public int hashCode() {
      int result = Arrays.hashCode(txId);
      result = 31 * result + proposals.hashCode();
      result = 31 * result + votes.hashCode();
      return 31 * result + anchorEvents.hashCode();
    }
  }

  /** The action id tabled by a proposal or referenced by a vote. */
  public record ActionId(byte[] txId, int index) {

    public ActionId {
      txId = exactBytes(txId, 32, "txId");
      if (index < 0 || index > 0xffff) {
        throw new IllegalArgumentException(
            "governance action index must be an unsigned 16-bit value");
      }
    }

    @Override
    public byte[] txId() {
      return txId.clone();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof ActionId that
          && index == that.index
          && Arrays.equals(txId, that.txId);
    }

    @Override
    public int hashCode() {
      return 31 * Arrays.hashCode(txId) + index;
    }
  }

  /** One proposal procedure and the id it tables in this transaction. */
  public record Proposal(
      ActionId id,
      long deposit,
      byte[] rewardAccount,
      GovernanceAction action,
      Optional<LedgerStateEventProjection.Anchor> anchor) {

    public Proposal {
      Objects.requireNonNull(id, "id");
      requireNonnegative(deposit, "deposit");
      rewardAccount = exactBytes(rewardAccount, 29, "rewardAccount");
      Objects.requireNonNull(action, "action");
      anchor = Objects.requireNonNull(anchor, "anchor");
    }

    @Override
    public byte[] rewardAccount() {
      return rewardAccount.clone();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof Proposal that
          && deposit == that.deposit
          && id.equals(that.id)
          && Arrays.equals(rewardAccount, that.rewardAccount)
          && action.equals(that.action)
          && anchor.equals(that.anchor);
    }

    @Override
    public int hashCode() {
      int result = id.hashCode();
      result = 31 * result + Long.hashCode(deposit);
      result = 31 * result + Arrays.hashCode(rewardAccount);
      result = 31 * result + action.hashCode();
      return 31 * result + anchor.hashCode();
    }
  }

  /** One vote, flattened from the voter-to-action voting-procedure maps in wire order. */
  public record VoteRecord(
      Voter voter,
      ActionId actionId,
      Vote vote,
      Optional<LedgerStateEventProjection.Anchor> anchor) {

    public VoteRecord {
      Objects.requireNonNull(voter, "voter");
      Objects.requireNonNull(actionId, "actionId");
      Objects.requireNonNull(vote, "vote");
      anchor = Objects.requireNonNull(anchor, "anchor");
    }
  }

  /** A governance voter and its on-chain role. */
  public record Voter(Role role, byte[] hash) {

    public Voter {
      Objects.requireNonNull(role, "role");
      hash = exactBytes(hash, 28, "voter hash");
    }

    @Override
    public byte[] hash() {
      return hash.clone();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof Voter that && role == that.role && Arrays.equals(hash, that.hash);
    }

    @Override
    public int hashCode() {
      return 31 * role.hashCode() + Arrays.hashCode(hash);
    }
  }

  /** The five Conway voter roles, in wire-tag order. */
  public enum Role {
    CC_HOT_KEY,
    CC_HOT_SCRIPT,
    DREP_KEY,
    DREP_SCRIPT,
    POOL_KEY
  }

  /** The three Conway vote values, in wire-tag order. */
  public enum Vote {
    NO,
    YES,
    ABSTAIN
  }

  /** A governance action with its optional previous action in the relevant purpose chain. */
  public sealed interface GovernanceAction
      permits ParameterChange,
          HardForkInitiation,
          TreasuryWithdrawals,
          NoConfidence,
          UpdateCommittee,
          NewConstitution,
          InfoAction {

    Optional<ActionId> previousActionId();
  }

  /** Change one or more protocol parameters, optionally guarded by a Plutus script. */
  public record ParameterChange(
      Optional<ActionId> previousActionId,
      byte[] protocolParameterUpdate,
      Optional<byte[]> guardrailScriptHash)
      implements GovernanceAction {

    public ParameterChange {
      previousActionId = Objects.requireNonNull(previousActionId, "previousActionId");
      protocolParameterUpdate =
          Objects.requireNonNull(protocolParameterUpdate, "protocolParameterUpdate").clone();
      guardrailScriptHash = checkedOptionalHash(guardrailScriptHash, "guardrailScriptHash");
    }

    @Override
    public byte[] protocolParameterUpdate() {
      return protocolParameterUpdate.clone();
    }

    @Override
    public Optional<byte[]> guardrailScriptHash() {
      return copyOptionalBytes(guardrailScriptHash);
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof ParameterChange that
          && previousActionId.equals(that.previousActionId)
          && Arrays.equals(protocolParameterUpdate, that.protocolParameterUpdate)
          && optionalBytesEqual(guardrailScriptHash, that.guardrailScriptHash);
    }

    @Override
    public int hashCode() {
      int result = previousActionId.hashCode();
      result = 31 * result + Arrays.hashCode(protocolParameterUpdate);
      return 31 * result + optionalBytesHash(guardrailScriptHash);
    }
  }

  /** Initiate a protocol-version change. */
  public record HardForkInitiation(
      Optional<ActionId> previousActionId, ProtocolVersion protocolVersion)
      implements GovernanceAction {

    public HardForkInitiation {
      previousActionId = Objects.requireNonNull(previousActionId, "previousActionId");
      Objects.requireNonNull(protocolVersion, "protocolVersion");
    }
  }

  /** Withdraw treasury value to one or more reward accounts. */
  public record TreasuryWithdrawals(
      List<Withdrawal> withdrawals, Optional<byte[]> guardrailScriptHash)
      implements GovernanceAction {

    public TreasuryWithdrawals {
      withdrawals = List.copyOf(Objects.requireNonNull(withdrawals, "withdrawals"));
      guardrailScriptHash = checkedOptionalHash(guardrailScriptHash, "guardrailScriptHash");
    }

    @Override
    public Optional<ActionId> previousActionId() {
      return Optional.empty();
    }

    @Override
    public Optional<byte[]> guardrailScriptHash() {
      return copyOptionalBytes(guardrailScriptHash);
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof TreasuryWithdrawals that
          && withdrawals.equals(that.withdrawals)
          && optionalBytesEqual(guardrailScriptHash, that.guardrailScriptHash);
    }

    @Override
    public int hashCode() {
      return 31 * withdrawals.hashCode() + optionalBytesHash(guardrailScriptHash);
    }
  }

  /** One treasury-withdrawal target and coin amount. */
  public record Withdrawal(byte[] rewardAccount, long coin) {

    public Withdrawal {
      rewardAccount = exactBytes(rewardAccount, 29, "rewardAccount");
      requireNonnegative(coin, "coin");
    }

    @Override
    public byte[] rewardAccount() {
      return rewardAccount.clone();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof Withdrawal that
          && coin == that.coin
          && Arrays.equals(rewardAccount, that.rewardAccount);
    }

    @Override
    public int hashCode() {
      return 31 * Arrays.hashCode(rewardAccount) + Long.hashCode(coin);
    }
  }

  /** Declare no confidence in the constitutional committee. */
  public record NoConfidence(Optional<ActionId> previousActionId) implements GovernanceAction {

    public NoConfidence {
      previousActionId = Objects.requireNonNull(previousActionId, "previousActionId");
    }
  }

  /** Change constitutional-committee membership and its quorum. */
  public record UpdateCommittee(
      Optional<ActionId> previousActionId,
      List<LedgerStateEventProjection.Credential> removed,
      List<CommitteeMember> added,
      Rational quorum)
      implements GovernanceAction {

    public UpdateCommittee {
      previousActionId = Objects.requireNonNull(previousActionId, "previousActionId");
      removed = List.copyOf(Objects.requireNonNull(removed, "removed"));
      added = List.copyOf(Objects.requireNonNull(added, "added"));
      Objects.requireNonNull(quorum, "quorum");
    }
  }

  /** One constitutional-committee cold credential and its term-end epoch. */
  public record CommitteeMember(LedgerStateEventProjection.Credential coldCredential, long epoch) {

    public CommitteeMember {
      Objects.requireNonNull(coldCredential, "coldCredential");
      requireNonnegative(epoch, "epoch");
    }
  }

  /** Replace the constitution and its optional guardrail script. */
  public record NewConstitution(
      Optional<ActionId> previousActionId,
      Optional<byte[]> guardrailScriptHash,
      Optional<LedgerStateEventProjection.Anchor> anchor)
      implements GovernanceAction {

    public NewConstitution {
      previousActionId = Objects.requireNonNull(previousActionId, "previousActionId");
      guardrailScriptHash = checkedOptionalHash(guardrailScriptHash, "guardrailScriptHash");
      anchor = Objects.requireNonNull(anchor, "anchor");
    }

    @Override
    public Optional<byte[]> guardrailScriptHash() {
      return copyOptionalBytes(guardrailScriptHash);
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof NewConstitution that
          && previousActionId.equals(that.previousActionId)
          && optionalBytesEqual(guardrailScriptHash, that.guardrailScriptHash)
          && anchor.equals(that.anchor);
    }

    @Override
    public int hashCode() {
      int result = previousActionId.hashCode();
      result = 31 * result + optionalBytesHash(guardrailScriptHash);
      return 31 * result + anchor.hashCode();
    }
  }

  /** An informational action with no enactment payload. */
  public record InfoAction() implements GovernanceAction {

    @Override
    public Optional<ActionId> previousActionId() {
      return Optional.empty();
    }
  }

  /**
   * A protocol version pair. The minor is exact: a proposal read below decoder version 12 carries a
   * {@code Natural} that may exceed {@code Word64}.
   */
  public record ProtocolVersion(long major, BigInteger minor) {

    public ProtocolVersion {
      requireNonnegative(major, "major");
      Objects.requireNonNull(minor, "minor");
      if (minor.signum() < 0) {
        throw new IllegalArgumentException("minor must be nonnegative");
      }
    }

    /** A version whose minor is the (nonnegative) {@code long} {@code minor}. */
    public ProtocolVersion(long major, long minor) {
      this(major, nonnegativeBig(minor));
    }
  }

  /** An exact on-chain rational. */
  public record Rational(BigInteger numerator, BigInteger denominator) {

    public Rational {
      Objects.requireNonNull(numerator, "numerator");
      Objects.requireNonNull(denominator, "denominator");
      if (numerator.signum() < 0) {
        throw new IllegalArgumentException("numerator must be nonnegative");
      }
      if (denominator.signum() <= 0) {
        throw new IllegalArgumentException("denominator must be positive");
      }
      if (numerator.compareTo(MAX_WORD64) > 0 || denominator.compareTo(MAX_WORD64) > 0) {
        throw new IllegalArgumentException("unit-interval values must fit max_word64");
      }
      if (numerator.compareTo(denominator) > 0) {
        throw new IllegalArgumentException("unit-interval numerator must not exceed denominator");
      }
    }
  }

  /**
   * One metadata anchor in the existing archive traversal order: proposal then constitution for
   * each proposal, followed by votes.
   */
  public sealed interface AnchorEvent permits ProposalAnchor, ConstitutionAnchor, VoteAnchor {}

  /** A proposal rationale anchor. */
  public record ProposalAnchor(ActionId actionId, LedgerStateEventProjection.Anchor anchor)
      implements AnchorEvent {

    public ProposalAnchor {
      Objects.requireNonNull(actionId, "actionId");
      Objects.requireNonNull(anchor, "anchor");
    }
  }

  /** A new-constitution document anchor. */
  public record ConstitutionAnchor(ActionId actionId, LedgerStateEventProjection.Anchor anchor)
      implements AnchorEvent {

    public ConstitutionAnchor {
      Objects.requireNonNull(actionId, "actionId");
      Objects.requireNonNull(anchor, "anchor");
    }
  }

  /** A vote rationale anchor. */
  public record VoteAnchor(Voter voter, ActionId actionId, LedgerStateEventProjection.Anchor anchor)
      implements AnchorEvent {

    public VoteAnchor {
      Objects.requireNonNull(voter, "voter");
      Objects.requireNonNull(actionId, "actionId");
      Objects.requireNonNull(anchor, "anchor");
    }
  }

  private static Optional<byte[]> checkedOptionalHash(Optional<byte[]> source, String label) {
    Objects.requireNonNull(source, label);
    return source.map(value -> exactBytes(value, 28, label));
  }

  private static boolean optionalBytesEqual(Optional<byte[]> left, Optional<byte[]> right) {
    return left.isEmpty()
        ? right.isEmpty()
        : right.isPresent() && Arrays.equals(left.orElseThrow(), right.orElseThrow());
  }

  private static int optionalBytesHash(Optional<byte[]> value) {
    return value.isEmpty() ? 0 : Arrays.hashCode(value.orElseThrow());
  }

  private static byte[] exactBytes(byte[] value, int length, String label) {
    byte[] snapshot = Objects.requireNonNull(value, label).clone();
    if (snapshot.length != length) {
      throw new IllegalArgumentException(
          label + " must be " + length + " bytes, was " + snapshot.length);
    }
    return snapshot;
  }

  private static BigInteger nonnegativeBig(long value) {
    requireNonnegative(value, "minor");
    return BigInteger.valueOf(value);
  }

  private static void requireNonnegative(long value, String label) {
    if (value < 0) {
      throw new IllegalArgumentException(label + " must be nonnegative");
    }
  }
}
