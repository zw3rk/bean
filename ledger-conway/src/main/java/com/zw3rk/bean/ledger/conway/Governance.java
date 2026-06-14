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

import com.zw3rk.bean.cbor.CborReader;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Conway on-chain governance — typed decoders for a transaction body's {@code proposal_procedures}
 * (key 20) and {@code voting_procedures} (key 19). This is increment 1 of the live-pparams
 * enactment milestone ({@code lode/plan/conway-governance-pparam-enactment.md}); later increments
 * track these into a gov-state, tally votes vs thresholds, ratify, and enact
 * pparam/protocol-version changes at the epoch boundary so bean's served pparams follow the chain
 * across a hard fork.
 *
 * <p>Grounded in the Conway CDDL (upstream {@code cardano-ledger} master): {@code gov_action} is an
 * array whose first element is a discriminant (0 ParameterChange, 1 HardForkInitiation, 2
 * TreasuryWithdrawals, 3 NoConfidence, 4 UpdateCommittee, 5 NewConstitution, 6 InfoAction); {@code
 * voter = [tag, hash]} (0/1 = CC hot key/script, 2/3 = DRep key/script, 4 = pool key); {@code vote
 * = 0..2} (0 No, 1 Yes, 2 Abstain). The two enactment-relevant arms (ParameterChange,
 * HardForkInitiation) are decoded richly; the rest are recognised + their {@code
 * prev_gov_action_id} linkage captured, with their remaining fields consumed (to advance the
 * reader) but not modelled yet. Anchors (metadata) are consumed and discarded — they do not affect
 * enactment.
 */
public final class Governance {

  private Governance() {}

  /** {@code gov_action_id = [transaction_id, gov_action_index : uint .size 2]}. */
  public record GovActionId(byte[] txId, int index) {
    public GovActionId {
      txId = txId.clone();
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof GovActionId g && index == g.index && Arrays.equals(txId, g.txId);
    }

    @Override
    public int hashCode() {
      return 31 * Arrays.hashCode(txId) + index;
    }
  }

  /** {@code vote = 0..2}. */
  public enum Vote {
    NO,
    YES,
    ABSTAIN;

    static Vote of(long v) {
      return switch ((int) v) {
        case 0 -> NO;
        case 1 -> YES;
        case 2 -> ABSTAIN;
        default -> throw new IllegalStateException("invalid vote " + v);
      };
    }
  }

  /** A governance voter — {@code voter = [tag, hash]}. */
  public record Voter(Role role, byte[] hash) {
    public Voter {
      hash = hash.clone();
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof Voter v && role == v.role && Arrays.equals(hash, v.hash);
    }

    @Override
    public int hashCode() {
      return 31 * role.hashCode() + Arrays.hashCode(hash);
    }
  }

  /** The voter roles, by their CBOR tag. */
  public enum Role {
    CC_HOT_KEY, // 0
    CC_HOT_SCRIPT, // 1
    DREP_KEY, // 2
    DREP_SCRIPT, // 3
    POOL_KEY; // 4

    static Role of(long tag) {
      Role[] vs = values();
      if (tag < 0 || tag >= vs.length) {
        throw new IllegalStateException("invalid voter tag " + tag);
      }
      return vs[(int) tag];
    }
  }

  /** {@code protocol_version = [major, minor]}. */
  public record ProtocolVersion(long major, long minor) {}

  /**
   * A governance action; only the enactment-relevant arms carry their full payload (increment 1).
   */
  public sealed interface GovAction {
    /**
     * The previous gov-action id this action chains onto (absent at the chain root / for some
     * arms).
     */
    Optional<GovActionId> prevActionId();

    /** {@code (0, gov_action_id/nil, protocol_param_update, guardrails_script_hash/nil)}. */
    record ParameterChange(
        Optional<GovActionId> prevActionId,
        byte[] protocolParamUpdate, // raw CBOR of the proposed pparam delta map
        Optional<byte[]> guardrailScriptHash)
        implements GovAction {
      public ParameterChange {
        protocolParamUpdate = protocolParamUpdate.clone();
        guardrailScriptHash = guardrailScriptHash.map(byte[]::clone);
      }
    }

    /** {@code (1, gov_action_id/nil, protocol_version)}. */
    record HardForkInitiation(Optional<GovActionId> prevActionId, ProtocolVersion protocolVersion)
        implements GovAction {}

    /**
     * {@code (2, {* reward_account => coin}, guardrails_script_hash/nil)} — no prev linkage.
     * Carries the withdrawal reward accounts (for the network check) and their total coin (for the
     * zero-sum check, GOV {@code ZeroTreasuryWithdrawals}). The no-arg form is a convenience for
     * callers that don't inspect the withdrawals (e.g. RATIFY threshold/rule lookups, which key
     * only off the action type).
     */
    record TreasuryWithdrawals(List<byte[]> rewardAccounts, long totalWithdrawal)
        implements GovAction {
      public TreasuryWithdrawals() {
        this(List.of(), 0);
      }

      @Override
      public Optional<GovActionId> prevActionId() {
        return Optional.empty();
      }
    }

    /** {@code (3, gov_action_id/nil)}. */
    record NoConfidence(Optional<GovActionId> prevActionId) implements GovAction {}

    /** {@code (4, gov_action_id/nil, …)}. */
    record UpdateCommittee(Optional<GovActionId> prevActionId) implements GovAction {}

    /** {@code (5, gov_action_id/nil, constitution)}. */
    record NewConstitution(Optional<GovActionId> prevActionId) implements GovAction {}

    /** {@code 6} — carries nothing. */
    record InfoAction() implements GovAction {
      @Override
      public Optional<GovActionId> prevActionId() {
        return Optional.empty();
      }
    }
  }

  /**
   * {@code proposal_procedure = [deposit, reward_account, gov_action, anchor]} (anchor discarded).
   */
  public record ProposalProcedure(long deposit, byte[] rewardAccount, GovAction action) {
    public ProposalProcedure {
      rewardAccount = rewardAccount.clone();
    }
  }

  /**
   * The governance carried by one transaction body: the proposals it tables + the votes it casts.
   */
  public record TxGovernance(
      List<ProposalProcedure> proposals, Map<Voter, Map<GovActionId, Vote>> votes) {
    public static final TxGovernance EMPTY = new TxGovernance(List.of(), Map.of());

    public boolean isEmpty() {
      return proposals.isEmpty() && votes.isEmpty();
    }
  }

  // ---- decoders ------------------------------------------------------------------------------

  /**
   * Extract the governance (proposal_procedures key 20 + voting_procedures key 19) from a raw
   * Conway {@code transaction_body}, ignoring all other keys. The wire is preserved for hashing
   * elsewhere; this only reads the two governance keys.
   */
  public static TxGovernance fromTxBody(byte[] rawTxBody) {
    CborReader r = new CborReader(MemorySegment.ofArray(rawTxBody));
    var acc =
        new Object() {
          List<ProposalProcedure> proposals = List.of();
          Map<Voter, Map<GovActionId, Vote>> votes = Map.of();
        };
    forEachMapEntry(
        r,
        () -> {
          long key = r.readUInt();
          switch ((int) key) {
            case 19 -> acc.votes = decodeVotingProcedures(r);
            case 20 -> acc.proposals = decodeProposalProcedures(r);
            default -> r.skipValue();
          }
        });
    return new TxGovernance(acc.proposals, acc.votes);
  }

  /** Decode {@code proposal_procedures = nonempty_oset<proposal_procedure>} (tx body key 20). */
  public static List<ProposalProcedure> decodeProposalProcedures(CborReader r) {
    List<ProposalProcedure> out = new ArrayList<>();
    forEachItem(r, () -> out.add(decodeProposalProcedure(r)));
    return out;
  }

  /**
   * Decode a single {@code proposal_procedure = [deposit, reward_account, gov_action, anchor]} (the
   * anchor is discarded). Reused both for a tx body's procedures and for the {@code
   * gasProposalProcedure} field of a snapshot {@code GovActionState}.
   */
  public static ProposalProcedure decodeProposalProcedure(CborReader r) {
    r.readArrayHeader(); // [deposit, reward_account, gov_action, anchor]
    long deposit = r.readUInt();
    byte[] rewardAccount = bytes(r.readByteString());
    GovAction action = decodeGovAction(r);
    skipAnchor(r); // [url, data_hash] — metadata, not enactment-relevant
    return new ProposalProcedure(deposit, rewardAccount, action);
  }

  /**
   * Decode {@code voting_procedures = {+ voter => {+ gov_action_id => voting_procedure}}} (key 19)
   * into voter → action → vote (the anchor on each voting_procedure is discarded).
   */
  public static Map<Voter, Map<GovActionId, Vote>> decodeVotingProcedures(CborReader r) {
    Map<Voter, Map<GovActionId, Vote>> out = new LinkedHashMap<>();
    forEachMapEntry(
        r,
        () -> {
          Voter voter = decodeVoter(r);
          Map<GovActionId, Vote> votes = new LinkedHashMap<>();
          forEachMapEntry(
              r,
              () -> {
                GovActionId id = decodeGovActionId(r);
                r.readArrayHeader(); // voting_procedure = [vote, anchor/nil]
                Vote vote = Vote.of(r.readUInt());
                skipAnchorOrNil(r);
                votes.put(id, vote);
              });
          out.put(voter, votes);
        });
    return out;
  }

  private static GovAction decodeGovAction(CborReader r) {
    long n = r.readArrayHeader(); // [discriminant, ...fields]
    long tag = r.readUInt();
    int read = 1; // the discriminant
    GovAction action;
    switch ((int) tag) {
      case 0 -> {
        Optional<GovActionId> prev = readOptGovActionId(r);
        byte[] ppUpdate = bytes(r.readRawItem()); // protocol_param_update (raw map)
        Optional<byte[]> guardrail = readOptBytes(r);
        read += 3;
        action = new GovAction.ParameterChange(prev, ppUpdate, guardrail);
      }
      case 1 -> {
        Optional<GovActionId> prev = readOptGovActionId(r);
        r.readArrayHeader(); // protocol_version = [major, minor]
        ProtocolVersion pv = new ProtocolVersion(r.readUInt(), r.readUInt());
        read += 2;
        action = new GovAction.HardForkInitiation(prev, pv);
      }
      case 2 -> {
        action = decodeTreasuryWithdrawals(r); // {* reward_account => coin}
        read += 1;
      }
      case 3 -> {
        action = new GovAction.NoConfidence(readOptGovActionId(r));
        read += 1;
      }
      case 4 -> {
        action = new GovAction.UpdateCommittee(readOptGovActionId(r));
        read += 1;
      }
      case 5 -> {
        action = new GovAction.NewConstitution(readOptGovActionId(r));
        read += 1;
      }
      case 6 -> action = new GovAction.InfoAction();
      default -> throw new IllegalStateException("unknown gov_action discriminant " + tag);
    }
    // Consume any fields of this variant we didn't model, to leave the reader correctly positioned.
    for (long i = read; i < n; i++) {
      r.skipValue();
    }
    return action;
  }

  /** Decode a {@code treasury_withdrawals_action} body's {@code {* reward_account => coin}} map. */
  private static GovAction.TreasuryWithdrawals decodeTreasuryWithdrawals(CborReader r) {
    List<byte[]> accounts = new ArrayList<>();
    long[] total = {0};
    forEachMapEntry(
        r,
        () -> {
          accounts.add(bytes(r.readByteString())); // reward_account (key)
          total[0] += r.readUInt(); // coin (value)
        });
    return new GovAction.TreasuryWithdrawals(accounts, total[0]);
  }

  private static Voter decodeVoter(CborReader r) {
    r.readArrayHeader(); // [tag, hash]
    Role role = Role.of(r.readUInt());
    return new Voter(role, bytes(r.readByteString()));
  }

  private static GovActionId decodeGovActionId(CborReader r) {
    r.readArrayHeader(); // [transaction_id, index]
    byte[] txId = bytes(r.readByteString());
    int index = (int) r.readUInt();
    return new GovActionId(txId, index);
  }

  /** {@code gov_action_id / nil}. */
  private static Optional<GovActionId> readOptGovActionId(CborReader r) {
    if (r.peekMajorType() == 7) {
      r.readNull();
      return Optional.empty();
    }
    return Optional.of(decodeGovActionId(r));
  }

  /** A {@code bytes / nil} field (e.g. guardrails_script_hash). */
  private static Optional<byte[]> readOptBytes(CborReader r) {
    if (r.peekMajorType() == 7) {
      r.readNull();
      return Optional.empty();
    }
    return Optional.of(bytes(r.readByteString()));
  }

  private static void skipAnchor(CborReader r) {
    r.skipValue(); // anchor = [url, data_hash]
  }

  private static void skipAnchorOrNil(CborReader r) {
    r.skipValue(); // anchor / nil
  }

  // ---- small CBOR helpers (mirroring ConwayTx's private conventions) --------------------------

  /** Iterate a CBOR array (definite or indefinite), tolerating an optional set tag (258). */
  private static void forEachItem(CborReader r, Runnable item) {
    if (r.peekMajorType() == 6) {
      r.readTag(); // optional set tag (258)
    }
    long n = r.readArrayHeader();
    if (n < 0) {
      while (!r.tryReadBreak()) {
        item.run();
      }
    } else {
      for (long i = 0; i < n; i++) {
        item.run();
      }
    }
  }

  /** Iterate a CBOR map's entries (definite or indefinite); {@code entry} reads key then value. */
  private static void forEachMapEntry(CborReader r, Runnable entry) {
    long n = r.readMapHeader();
    if (n < 0) {
      while (!r.tryReadBreak()) {
        entry.run();
      }
    } else {
      for (long i = 0; i < n; i++) {
        entry.run();
      }
    }
  }

  private static byte[] bytes(MemorySegment seg) {
    return seg.toArray(ValueLayout.JAVA_BYTE);
  }
}
