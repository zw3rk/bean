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
package com.zw3rk.bean.ledger.conway.ndc;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.ConstitutionalCommitteeState;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepActivity;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.GovStateChecks;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.testkit.ledgerrules.LedgerFixture;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.LongUnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The fixture's {@code initial_state} as bean's ledger inputs, built only through the public seams
 * the production composition roots use ({@code Mempool.set*}, {@code LedgerValidator.set*}). One
 * instance per fixture; nothing is shared between fixtures.
 *
 * <p>Parts of the fixture state with no seam in bean are not wired, and {@link #unwired} says which
 * the fixture carried, so a result can be read knowing what bean was not told. Nothing here adds a
 * rule or approximates a missing one.
 */
final class InitialLedgerState {

  private static final HexFormat HEX = HexFormat.of();

  private static final Pattern HARD_FORK = Pattern.compile("HardFork\\((\\d+)\\.(\\d+)\\)");

  /** The reward account the reference harness gives a seeded proposal: header 0xE0, zero hash. */
  private static final byte[] STAND_IN_REWARD_ACCOUNT = standInRewardAccount();

  /** The id of the stand-in UpdateCommittee that tables the members holding no term. */
  private static final byte[] MEMBER_ELECT_TX = filled(32, 0xCE);

  private final Map<Transaction.Input, UtxoEntry> utxo;
  private final CertState certState;
  private final RewardAccountView rewardAccounts;
  private final LedgerValidator.DRepDelegationView drepDelegations;
  private final LedgerValidator.DRepDelegatorIndex drepDelegatorIndex;
  private final LedgerValidator.TreasuryView treasury;
  private final GovState govState;
  private final LedgerValidator.HardForkBase hardForkBase;
  private final LedgerValidator.EnactedGovView enactedGovView;
  private final List<String> unwired;

  private InitialLedgerState(
      Map<Transaction.Input, UtxoEntry> utxo,
      CertState certState,
      RewardAccountView rewardAccounts,
      LedgerValidator.DRepDelegationView drepDelegations,
      LedgerValidator.DRepDelegatorIndex drepDelegatorIndex,
      LedgerValidator.TreasuryView treasury,
      GovState govState,
      LedgerValidator.HardForkBase hardForkBase,
      LedgerValidator.EnactedGovView enactedGovView,
      List<String> unwired) {
    this.utxo = utxo;
    this.certState = certState;
    this.rewardAccounts = rewardAccounts;
    this.drepDelegations = drepDelegations;
    this.drepDelegatorIndex = drepDelegatorIndex;
    this.treasury = treasury;
    this.govState = govState;
    this.hardForkBase = hardForkBase;
    this.enactedGovView = enactedGovView;
    this.unwired = unwired;
  }

  /**
   * Build the state of {@code fx}.
   *
   * @param pparamsDeposit the {@code stake_pool_deposit} recorded for each registered pool
   * @param epochOfSlot the fixture's slot to epoch map, for the proposals' tabling epoch
   */
  static InitialLedgerState build(
      LedgerFixture fx, long pparamsDeposit, LongUnaryOperator epochOfSlot) {
    LedgerFixture.InitialState st = fx.initialState();

    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    for (LedgerFixture.Utxo u : st.utxo()) {
      utxo.put(input(u.inputCbor()), ConwayTx.decodeTxOutEntry(u.outputCbor()));
    }

    Map<Credential, LedgerFixture.Account> accounts = new LinkedHashMap<>();
    Map<Credential, Long> stakeDeposits = new LinkedHashMap<>();
    Map<Credential, String> delegations = new LinkedHashMap<>();
    Map<Credential, Cert.DRep> voteDelegations = new LinkedHashMap<>();
    for (LedgerFixture.Account a : st.accounts()) {
      Credential c = credential(a.credentialCbor());
      accounts.put(c, a);
      stakeDeposits.put(c, a.deposit());
      if (a.poolId() != null) {
        delegations.put(c, HEX.formatHex(a.poolId()));
      }
      if (a.drepCbor() != null) {
        voteDelegations.put(c, drep(a.drepCbor()));
      }
    }
    Map<String, Long> poolDeposits = new LinkedHashMap<>();
    for (byte[] pool : st.pools()) {
      poolDeposits.put(HEX.formatHex(pool), pparamsDeposit);
    }
    Map<Credential, Long> drepDeposits = new LinkedHashMap<>();
    for (LedgerFixture.DRep d : st.dreps()) {
      drepDeposits.put(credential(d.credentialCbor()), d.deposit());
    }
    CertState certState =
        new CertState(
            stakeDeposits,
            delegations,
            poolDeposits,
            drepDeposits,
            voteDelegations,
            Map.of(),
            Map.of(),
            Map.of(),
            Map.of(),
            committee(st.committee()));

    Map<Credential, Set<Credential>> delegatorsByDrep = new HashMap<>();
    for (Map.Entry<Credential, Cert.DRep> e : voteDelegations.entrySet()) {
      if (e.getValue() instanceof Cert.DRep.Cred cred) {
        delegatorsByDrep.computeIfAbsent(cred.credential(), k -> new HashSet<>()).add(e.getKey());
      }
    }

    long treasury = st.treasury();
    LedgerValidator.TreasuryView treasuryView = epoch -> OptionalLong.of(treasury);

    GovState gov = govState(fx, epochOfSlot, drepActivity(st));

    Optional<Governance.GovActionId> hardForkRoot =
        Optional.ofNullable(st.roots().get("hard_fork"))
            .map(r -> new Governance.GovActionId(r.txId(), r.index()));
    LedgerValidator.HardForkBase base =
        new LedgerValidator.HardForkBase(
            new Governance.ProtocolVersion(
                fx.params().version().major(), fx.params().version().minor()),
            hardForkRoot,
            false);

    // The fixture states every root it enacted; one it does not state is genesis. The guardrails
    // script is likewise stated or the constitution has none: both are the fixture's truth.
    LedgerValidator.EnactedGovView enacted =
        new LedgerValidator.EnactedGovView(
            new GovStateChecks.PrevRoots(
                root(st, "protocol_parameters"),
                hardForkRoot,
                root(st, "constitutional_committee"),
                root(st, "constitution")),
            Optional.ofNullable(st.guardrail()));

    return new InitialLedgerState(
        utxo,
        certState,
        new FixtureRewardAccounts(accounts),
        staker -> voteDelegations.containsKey(staker),
        new LedgerValidator.DRepDelegatorIndex() {
          @Override
          public Set<Credential> delegatorsOf(Credential drep) {
            return Set.copyOf(delegatorsByDrep.getOrDefault(drep, Set.of()));
          }

          @Override
          public boolean cleared(Credential staker) {
            return false;
          }
        },
        treasuryView,
        gov,
        base,
        enacted,
        unwired(st));
  }

  /**
   * The committee seam (NDC-4 committee) from the fixture's {@code committee} field, which is
   * authoritative: an absent or empty field is a known state with no committee and no authorisation
   * (upstream {@code SNothing}), never "not wired".
   *
   * <p>Per entry: {@code status} a hex credential is that member's authorised hot credential,
   * {@code "resigned"} is {@code CommitteeMemberResigned}, absent is no entry (never authorised);
   * {@code valid_until} present makes the cold credential a member of the enacted committee (the
   * term itself is read by no rule here), null or absent leaves it out of the committee, which
   * keeps an authorised hot credential of a non-member ({@code CommitteeState} is keyed by any cold
   * credential GOVCERT accepted) without electing it. Such a member is a potential future member
   * for GOVCERT: {@link #govState} tables the stand-in {@code UpdateCommittee} that adds it.
   */
  static ConstitutionalCommitteeState committee(List<LedgerFixture.Committee> entries) {
    Map<Credential, Optional<Credential>> authorizations = new LinkedHashMap<>();
    Map<Credential, Long> members = new LinkedHashMap<>();
    for (LedgerFixture.Committee entry : entries) {
      Credential cold = credential(entry.coldCbor());
      if (entry.resigned()) {
        authorizations.put(cold, Optional.empty());
      } else if (entry.hotCbor() != null) {
        authorizations.put(cold, Optional.of(credential(entry.hotCbor())));
      }
      if (entry.validUntil().isPresent()) {
        members.put(cold, entry.validUntil().getAsLong());
      }
    }
    return ConstitutionalCommitteeState.of(authorizations, members);
  }

  private static Optional<Governance.GovActionId> root(
      LedgerFixture.InitialState st, String purpose) {
    return Optional.ofNullable(st.roots().get(purpose))
        .map(r -> new Governance.GovActionId(r.txId(), r.index()));
  }

  /**
   * The DRep expiries and the dormant-epoch counter of the fixture, as the one value the ledger
   * keeps them in. Untracked when the fixture states neither: bean is then told nothing, and says
   * so.
   */
  private static DRepActivity drepActivity(LedgerFixture.InitialState st) {
    if (st.dreps().isEmpty() && st.dormantEpochs().isEmpty()) {
      return DRepActivity.UNTRACKED;
    }
    Map<Credential, Long> expiry = new LinkedHashMap<>();
    for (LedgerFixture.DRep d : st.dreps()) {
      expiry.put(credential(d.credentialCbor()), d.validUntil());
    }
    return DRepActivity.of(expiry, st.dormantEpochs().orElse(0L));
  }

  /** The fixture parts bean has no seam for (design section 5); recorded, never approximated. */
  private static List<String> unwired(LedgerFixture.InitialState st) {
    List<String> out = new ArrayList<>();
    if (st.reserves() > 0) {
      out.add("pots.reserves");
    }
    return List.copyOf(out);
  }

  // ---- accessors ------------------------------------------------------------------------------

  /** A fresh, mutable copy of the UTxO: every validator mutates the map it is given. */
  Map<Transaction.Input, UtxoEntry> freshUtxo() {
    return new HashMap<>(utxo);
  }

  CertState certState() {
    return certState;
  }

  RewardAccountView rewardAccounts() {
    return rewardAccounts;
  }

  LedgerValidator.DRepDelegationView drepDelegations() {
    return drepDelegations;
  }

  LedgerValidator.DRepDelegatorIndex drepDelegatorIndex() {
    return drepDelegatorIndex;
  }

  LedgerValidator.TreasuryView treasury() {
    return treasury;
  }

  GovState govState() {
    return govState;
  }

  LedgerValidator.HardForkBase hardForkBase() {
    return hardForkBase;
  }

  /** The enacted roots and the constitution's guardrails script the fixture states. */
  LedgerValidator.EnactedGovView enactedGovView() {
    return enactedGovView;
  }

  /** The seeded-state parts that were carried by the fixture but not wired into bean. */
  List<String> unwired() {
    return unwired;
  }

  // ---- reward accounts ------------------------------------------------------------------------

  /** The seeded reward accounts: registered credential to balance, one instant (version 1). */
  private static final class FixtureRewardAccounts implements RewardAccountView {
    private final Map<Credential, LedgerFixture.Account> accounts;

    FixtureRewardAccounts(Map<Credential, LedgerFixture.Account> accounts) {
      this.accounts = accounts;
    }

    @Override
    public Accounts lookup(Collection<Credential> credentials) {
      Map<Credential, Long> registered = new HashMap<>();
      for (Credential c : credentials) {
        LedgerFixture.Account a = accounts.get(c);
        if (a != null) {
          registered.put(c, a.rewards());
        }
      }
      return new Accounts(new HashSet<>(credentials), registered, 1L);
    }

    @Override
    public long accountsVersion() {
      return 1L;
    }
  }

  // ---- governance -----------------------------------------------------------------------------

  /**
   * The seeded proposals as a {@link GovState}. Only the lineage purpose of each proposal matters
   * to bean's rules, so each is the minimal action of its kind, as the reference harness seeds it:
   * an empty parent, an empty parameter update, a zero reward account.
   */
  private static GovState govState(
      LedgerFixture fx, LongUnaryOperator epochOfSlot, DRepActivity drepActivity) {
    LedgerFixture.InitialState st = fx.initialState();
    long deposit = fx.params().governanceActionDeposit();
    long epoch = epochOfSlot.applyAsLong(fx.point().slot());
    Map<Governance.GovActionId, Governance.ProposalProcedure> tabled = new LinkedHashMap<>();
    Map<Governance.GovActionId, GovState.ProposalMeta> meta = new LinkedHashMap<>();
    for (LedgerFixture.Proposal p : st.proposals()) {
      Governance.GovActionId id = new Governance.GovActionId(p.id().txId(), p.id().index());
      tabled.put(
          id, new Governance.ProposalProcedure(deposit, STAND_IN_REWARD_ACCOUNT, action(p.kind())));
      meta.put(id, new GovState.ProposalMeta(epoch, p.expiresAfter(), new byte[0]));
    }
    // A committee member holding no term (valid_until absent) is "still a state a member can
    // authorize a hot credential from" (the fixture schema): it is not in the enacted committee
    // (00171: its hot credential is unelected) yet GOVCERT accepts its hot-key authorisation and
    // resignation (00211, 00212). Upstream knows exactly one such class of cold credential, the
    // potential future member that a TABLED UpdateCommittee adds (GovCert.hs:188-207), so the
    // adapter tables that one stand-in action, naming every such member.
    List<Governance.CommitteeMember> elect = new ArrayList<>();
    for (LedgerFixture.Committee c : st.committee()) {
      if (c.validUntil().isEmpty()) {
        elect.add(new Governance.CommitteeMember(credential(c.coldCbor()), epoch + 1));
      }
    }
    if (!elect.isEmpty()) {
      Governance.GovActionId id = new Governance.GovActionId(MEMBER_ELECT_TX, 0);
      tabled.put(
          id,
          new Governance.ProposalProcedure(
              deposit,
              STAND_IN_REWARD_ACCOUNT,
              new Governance.GovAction.UpdateCommittee(
                  Optional.empty(),
                  List.of(),
                  elect,
                  new Governance.UnitInterval(BigInteger.ONE, BigInteger.TWO))));
      meta.put(id, new GovState.ProposalMeta(epoch, epoch + 6, new byte[0]));
    }
    return GovState.restore(tabled, Map.of(), meta).withDRepActivity(drepActivity);
  }

  /** The stand-in action of a lineage kind. Unknown kinds are an error, not a guess. */
  static Governance.GovAction action(String kind) {
    Optional<Governance.GovActionId> noParent = Optional.empty();
    switch (kind) {
      case "ProtocolParameters":
        return new Governance.GovAction.ParameterChange(
            noParent, new byte[] {(byte) 0xa0}, Optional.empty());
      case "ProtocolParameters(security-group)":
        // {2: 1}: max_block_body_size, a security-group parameter.
        return new Governance.GovAction.ParameterChange(
            noParent, new byte[] {(byte) 0xa1, 0x02, 0x01}, Optional.empty());
      case "ConstitutionalCommittee":
        return new Governance.GovAction.NoConfidence(noParent);
      case "Constitution":
        return new Governance.GovAction.NewConstitution(noParent);
      case "TreasuryWithdrawals":
        return new Governance.GovAction.TreasuryWithdrawals(
            List.of(STAND_IN_REWARD_ACCOUNT), List.of(1L), BigInteger.ONE, Optional.empty());
      case "Information":
      case "Orphan":
        return new Governance.GovAction.InfoAction();
      default:
        Matcher m = HARD_FORK.matcher(kind);
        if (m.matches()) {
          return new Governance.GovAction.HardForkInitiation(
              noParent,
              new Governance.ProtocolVersion(
                  Long.parseLong(m.group(1)), Long.parseLong(m.group(2))));
        }
        throw new IllegalArgumentException("unknown proposal kind " + kind);
    }
  }

  private static byte[] filled(int n, int value) {
    byte[] out = new byte[n];
    java.util.Arrays.fill(out, (byte) value);
    return out;
  }

  private static byte[] standInRewardAccount() {
    byte[] b = new byte[29];
    b[0] = (byte) 0xE0;
    return b;
  }

  // ---- small CBOR shapes ----------------------------------------------------------------------

  private static CborReader reader(byte[] cbor) {
    return new CborReader(MemorySegment.ofArray(cbor));
  }

  private static byte[] bytes(MemorySegment s) {
    return s.toArray(ValueLayout.JAVA_BYTE);
  }

  /** A transaction input {@code [h'txid', ix]}. */
  static Transaction.Input input(byte[] cbor) {
    CborReader r = reader(cbor);
    r.readArrayHeader();
    byte[] txId = bytes(r.readByteString());
    long ix = r.readUInt();
    return new Transaction.Input(txId, ix);
  }

  /** A stake or DRep credential {@code [0, h'key'] | [1, h'script']}. */
  static Credential credential(byte[] cbor) {
    CborReader r = reader(cbor);
    r.readArrayHeader();
    long tag = r.readUInt();
    byte[] hash = bytes(r.readByteString());
    return switch ((int) tag) {
      case 0 -> Credential.keyHash(hash);
      case 1 -> Credential.scriptHash(hash);
      default -> throw new IllegalArgumentException("credential tag " + tag);
    };
  }

  /** A DRep {@code [0, h'key'] | [1, h'script'] | [2] | [3]}. */
  static Cert.DRep drep(byte[] cbor) {
    CborReader r = reader(cbor);
    r.readArrayHeader();
    long tag = r.readUInt();
    return switch ((int) tag) {
      case 0 -> new Cert.DRep.Cred(Credential.keyHash(bytes(r.readByteString())));
      case 1 -> new Cert.DRep.Cred(Credential.scriptHash(bytes(r.readByteString())));
      case 2 -> new Cert.DRep.AlwaysAbstain();
      case 3 -> new Cert.DRep.AlwaysNoConfidence();
      default -> throw new IllegalArgumentException("drep tag " + tag);
    };
  }
}
