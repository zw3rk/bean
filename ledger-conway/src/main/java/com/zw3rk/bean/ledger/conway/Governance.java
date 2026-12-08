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

import static com.zw3rk.bean.cbor.StrictCborReader.forEachMapEntry;
import static com.zw3rk.bean.ledger.conway.ConwayCbor.forEachSetItem;
import static com.zw3rk.bean.ledger.conway.ConwayCbor.readCredential;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.StrictCborReader;
import com.zw3rk.bean.cbor.StrictCborReader.DuplicateKeyPolicy;
import com.zw3rk.bean.cbor.TxPartGrammar;
import com.zw3rk.bean.crypto.BytesKey;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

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
 * = 0..2} (0 No, 1 Yes, 2 Abstain). All seven arms are decoded with their full payloads (B5b) — the
 * per-account treasury withdrawals, the committee removed/added/quorum, and the constitution
 * guardrail script hash — so the Plutus V3 {@code txInfoProposalProcedures} field can be built
 * byte-exact. Anchors (metadata) are consumed and discarded — they do not affect enactment or the
 * Plutus translation.
 */
public final class Governance {

  private Governance() {}

  /** {@code gov_action_id = [transaction_id, gov_action_index : uint .size 2]}. */
  public record GovActionId(byte[] txId, int index) {
    public GovActionId {
      txId = txId.clone();
    }

    /**
     * Unsigned-lexicographic comparison of the transaction ids, comparing the internal arrays
     * directly (no clone, no boxing).
     */
    public int compareTxIdUnsigned(GovActionId other) {
      return Arrays.compareUnsigned(this.txId, other.txId);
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
      if (v == 0) {
        return NO;
      }
      if (v == 1) {
        return YES;
      }
      if (v == 2) {
        return ABSTAIN;
      }
      throw new IllegalStateException("invalid vote " + v);
    }
  }

  /** A governance voter — {@code voter = [tag, hash]}. */
  public record Voter(Role role, byte[] hash) {
    public Voter {
      hash = hash.clone();
    }

    /**
     * Unsigned-lexicographic comparison of the voter hashes, comparing the internal arrays directly
     * (no clone, no boxing).
     */
    public int compareHashUnsigned(Voter other) {
      return Arrays.compareUnsigned(this.hash, other.hash);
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

    private static final Role[] VALUES = values();

    static Role of(long tag) {
      if (tag < 0 || tag >= VALUES.length) {
        throw new IllegalStateException("invalid voter tag " + tag);
      }
      return VALUES[(int) tag];
    }
  }

  /**
   * {@code protocol_version = [major, minor]}. The minor is held exactly as an unbounded {@link
   * BigInteger}: below decoder version 12 upstream's minor is a {@code Natural} ({@code
   * BaseTypes.hs:241}), so a {@code hard_fork_initiation} may carry one beyond {@code Word64}. The
   * long constructor reads its argument as unsigned, as {@code CborReader.readUInt} yields it.
   * {@link #minor()} is the unsigned {@code long} view and <em>throws</em> beyond {@code Word64};
   * it never saturates. Code that can see a proposed version uses {@link #exactMinor()}.
   */
  public record ProtocolVersion(long major, BigInteger exactMinor) {
    public ProtocolVersion {
      java.util.Objects.requireNonNull(exactMinor, "exactMinor");
      if (exactMinor.signum() < 0) {
        throw new IllegalArgumentException("protocol minor version must not be negative");
      }
    }

    /** A version whose minor is the unsigned value of {@code minor}. */
    public ProtocolVersion(long major, long minor) {
      this(major, unsignedMinor(minor));
    }

    /** The unsigned {@code long} value of {@code v}. */
    public static BigInteger unsignedMinor(long v) {
      BigInteger b = BigInteger.valueOf(v);
      return v < 0 ? b.add(BigInteger.ONE.shiftLeft(64)) : b;
    }

    /** The minor as the unsigned {@code long} bit pattern; throws beyond {@code Word64}. */
    public long minor() {
      if (exactMinor.bitLength() > 64) {
        throw new ArithmeticException(
            "protocol minor version " + exactMinor + " does not fit Word64; use exactMinor()");
      }
      return exactMinor.longValue();
    }
  }

  /**
   * A {@code unit_interval}/{@code nonnegative_interval} rational (wire: {@code #6.30([num,
   * den])}). {@code numerator}/{@code denominator} are {@link BigInteger}: the denominator is a
   * {@code positive_int} up to {@code max_word64}, which a signed {@code long} cannot hold.
   */
  public record UnitInterval(BigInteger numerator, BigInteger denominator) {}

  /**
   * A committee member added by an {@code update_committee} action: a cold credential + its
   * term-end epoch.
   *
   * <p>N13: {@code epoch} is an {@code EpochNo}, a {@code Word64} (cardano-slotting {@code
   * Cardano/Slotting/Slot.hs:117}), and every value of it is legal on the wire: GOV refuses only a
   * term at or before the current epoch ({@code Conway/Rules/Gov.hs:555-556} at cardano-ledger
   * {@code a8202cd7f3}). The decoder keeps its 64 bits, so a term at or above 2<sup>63</sup> is a
   * <b>negative</b> {@code long} here, which {@code CborWriter.writeUInt} writes back as the same
   * uint. Never order it with a bare {@code <} or {@code >}: a negative value is past every bound a
   * {@code long} holds ({@link Long#compareUnsigned}), which is how {@code
   * RatifyLoop.validCommitteeTerm} reads it.
   */
  public record CommitteeMember(Credential coldCredential, long epoch) {}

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
     * Carries the withdrawal reward accounts (for the network check), their per-account {@code
     * coins} (parallel to {@code rewardAccounts}, in wire order — for the byte-exact Plutus {@code
     * Map Credential Lovelace} field, B5b), their total coin (for the zero-sum check, GOV {@code
     * ZeroTreasuryWithdrawals}), and the optional {@code guardrailScriptHash}. The two- and no-arg
     * forms are conveniences for callers that don't inspect the per-account withdrawals (e.g.
     * RATIFY threshold/rule lookups, which key only off the action type).
     *
     * <p><b>Why {@code totalWithdrawal} is a {@link BigInteger} (A-HIGH-13).</b> Each {@code coin}
     * is a full uint64 on the wire — at decoder version ≥ 9 (Conway) upstream's {@code DecCBOR
     * Coin} is {@code Coin . fromIntegral <$> decodeWord64} over an <em>unbounded</em> {@code
     * Integer}, so a coin ≥ 2^63 is legal to decode and the fold of two of them is 2^64, a
     * perfectly non-zero total the network accepts. Summed into a {@code long} the same map wraps
     * to exactly {@code 0}, which trips {@code LedgerValidator}'s {@code ZeroTreasuryWithdrawals}
     * gate on the <em>block-apply</em> path — bean rejects a block the network accepts and the live
     * producer forks off, for the price of one {@code govActionDeposit}. The {@code long}-total
     * convenience constructor is retained for callers that build an in-range total directly.
     */
    record TreasuryWithdrawals(
        List<byte[]> rewardAccounts,
        List<Long> coins,
        BigInteger totalWithdrawal,
        Optional<byte[]> guardrailScriptHash)
        implements GovAction {
      public TreasuryWithdrawals() {
        this(List.of(), List.of(), BigInteger.ZERO, Optional.empty());
      }

      public TreasuryWithdrawals(
          List<byte[]> rewardAccounts,
          List<Long> coins,
          long totalWithdrawal,
          Optional<byte[]> guardrailScriptHash) {
        this(rewardAccounts, coins, BigInteger.valueOf(totalWithdrawal), guardrailScriptHash);
      }

      public TreasuryWithdrawals(List<byte[]> rewardAccounts, long totalWithdrawal) {
        this(rewardAccounts, List.of(), totalWithdrawal, Optional.empty());
      }

      @Override
      public Optional<GovActionId> prevActionId() {
        return Optional.empty();
      }
    }

    /** {@code (3, gov_action_id/nil)}. */
    record NoConfidence(Optional<GovActionId> prevActionId) implements GovAction {}

    /**
     * {@code (4, gov_action_id/nil, set<committee_cold_credential>, {* committee_cold_credential =>
     * epoch}, unit_interval)} — the previous committee action, the cold credentials to {@code
     * removed}, the members to {@code added} (cold credential + term-end epoch), and the new {@code
     * quorum} threshold. {@code removed}/{@code added} are in wire order (the ledger {@code
     * Set}/{@code Map} order). The one-arg form is a convenience for type-only callers (RATIFY).
     */
    record UpdateCommittee(
        Optional<GovActionId> prevActionId,
        List<Credential> removed,
        List<CommitteeMember> added,
        UnitInterval quorum)
        implements GovAction {
      public UpdateCommittee(Optional<GovActionId> prevActionId) {
        this(prevActionId, List.of(), List.of(), new UnitInterval(BigInteger.ZERO, BigInteger.ONE));
      }
    }

    /**
     * {@code (5, gov_action_id/nil, constitution)} where {@code constitution = [anchor,
     * scripthash/nil]} — the anchor is dropped (Plutus keeps only the {@code Maybe ScriptHash}
     * guardrail). The one-arg form is a convenience for type-only callers (RATIFY).
     */
    record NewConstitution(
        Optional<GovActionId> prevActionId,
        Optional<byte[]> scriptHash,
        Optional<Cert.Anchor> anchor)
        implements GovAction {
      public NewConstitution {
        anchor = anchor == null ? Optional.empty() : anchor;
      }

      /** Without the constitution-document anchor (callers that don't archive it). */
      public NewConstitution(Optional<GovActionId> prevActionId, Optional<byte[]> scriptHash) {
        this(prevActionId, scriptHash, Optional.empty());
      }

      public NewConstitution(Optional<GovActionId> prevActionId) {
        this(prevActionId, Optional.empty(), Optional.empty());
      }
    }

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
  public record ProposalProcedure(
      long deposit, byte[] rewardAccount, GovAction action, Optional<Cert.Anchor> anchor) {
    public ProposalProcedure {
      rewardAccount = rewardAccount.clone();
      anchor = anchor == null ? Optional.empty() : anchor;
    }

    /** Without the metadata anchor (callers that don't archive the proposal's rationale). */
    public ProposalProcedure(long deposit, byte[] rewardAccount, GovAction action) {
      this(deposit, rewardAccount, action, Optional.empty());
    }
  }

  /**
   * The governance carried by one transaction body: the proposals it tables + the votes it casts.
   */
  public record TxGovernance(
      List<ProposalProcedure> proposals,
      Map<Voter, Map<GovActionId, Vote>> votes,
      Map<Voter, Map<GovActionId, Cert.Anchor>> voteAnchors) {
    public static final TxGovernance EMPTY = new TxGovernance(List.of(), Map.of(), Map.of());

    /** Without vote anchors (callers that don't archive vote rationales). */
    public TxGovernance(
        List<ProposalProcedure> proposals, Map<Voter, Map<GovActionId, Vote>> votes) {
      this(proposals, votes, Map.of());
    }

    public boolean isEmpty() {
      return proposals.isEmpty() && votes.isEmpty();
    }
  }

  // ---- decoders ------------------------------------------------------------------------------

  /**
   * How strictly a reader applies the rules of the Haskell types. {@link Rules#verdict(int)} is the
   * verdict of {@code ConwayTx.decodeBody}: wire transactions, mempool admission and block bodies.
   * It reads an anchor as {@link ConwayCbor.AnchorUrl#TEXT} (a {@code Url} is text of at most 128
   * bytes, a 32-byte data hash, an exact record), refuses a {@code nil} proposal or constitution
   * anchor ({@code Procedures.hs:559-571, :1036-1046} at {@code a8202cd7f3}), reads the guardrail
   * and constitution script hashes as 28-byte {@code ScriptHash}es ({@code :932-946}) and bounds
   * the hard-fork protocol version by the era's decoder version. It refuses a key written twice in
   * a map of {@code voting_procedures}, a voter or an action in one voter's map, or in the members
   * an {@code update_committee} adds ({@link #duplicateKeys}), a committee quorum above 1 ({@code
   * BaseTypes.hs:366-379, :559-561}), a treasury withdrawal to an address that is not an account
   * address ({@code Address.hs:930-932, :938-955}), a proposal procedure whose value is already in
   * {@code proposal_procedures} ({@code OSet/Strict.hs:109-110}) and a definite governance action
   * that is not the size of its variant ({@code Procedures.hs:927-976}). {@link Rules#LENIENT} is
   * every other reader (the sigma and governance folds, the metadata archive, the ledger snapshot):
   * it re-reads what the verdict has admitted, or stored data, so it takes the widest form of each
   * field and never throws on a value the verdict reader or a stock node could have stored.
   *
   * @param verdict true for the verdict reader
   * @param maxHardForkMajor the largest major version of a {@code hard_fork_initiation}: 13 in every decoder version
   *     ({@code BaseTypes.hs:212, :253-263}; {@code Binary/Version.hs:63, :111-115}); ignored when not {@code verdict}
   * @param word64RatioTerms whether the terms of a committee quorum are {@code Word64}, as from
   *     decoder version 12 ({@link #readUnitInterval}); the other readers take any integer
   */
  record Rules(boolean verdict, long maxHardForkMajor, boolean word64RatioTerms) {

    /** Archive, fold and snapshot readers. */
    static final Rules LENIENT = new Rules(false, 0, false);

    /**
     * The verdict reader of a transaction decoded at {@code decoderVersion} (9 Conway, 12
     * Dijkstra).
     */
    static Rules verdict(int decoderVersion) {
      return new Rules(true, 13, decoderVersion >= 12);
    }

    ConwayCbor.AnchorUrl urlEncoding() {
      return verdict ? ConwayCbor.AnchorUrl.TEXT : ConwayCbor.AnchorUrl.TEXT_OR_BYTES;
    }

    /**
     * A key written twice in a map of {@code voting_procedures} (a voter, or an action in one
     * voter's map) or in the map of members an {@code update_committee} adds (a cold credential).
     * The verdict reader refuses it: {@code decodeMapByKey} is {@code
     * decodeMapLikeEnforceNoDuplicates} from decoder version 9, which fails when the map is smaller
     * than the number of entries read ({@code Binary/Decoding/Decoder.hs:800-813, :824-846,
     * :1033-1053} at {@code a8202cd7f3}), and 9 is the lowest version a body with these fields is
     * decoded at. The other readers read every entry, as before: of two votes they keep the last,
     * of two terms of one cold credential both.
     */
    DuplicateKeyPolicy duplicateKeys() {
      return verdict ? DuplicateKeyPolicy.REJECT : DuplicateKeyPolicy.ALLOW;
    }
  }

  /**
   * Extract the governance (proposal_procedures key 20 + voting_procedures key 19) from a raw
   * Conway {@code transaction_body}, ignoring all other keys. The wire is preserved for hashing
   * elsewhere; this only reads the two governance keys.
   */
  public static TxGovernance fromTxBody(byte[] rawTxBody) {
    return fromTxBody(rawTxBody, Rules.LENIENT);
  }

  /** As {@link #fromTxBody(byte[])}, under {@code rules}. */
  static TxGovernance fromTxBody(byte[] rawTxBody, Rules rules) {
    CborReader r =
        new CborReader(
            MemorySegment.ofArray(TxPartGrammar.normalize(rawTxBody, TxPartGrammar.Part.BODY)));
    var acc =
        new Object() {
          List<ProposalProcedure> proposals = List.of();
          Map<Voter, Map<GovActionId, Vote>> votes = Map.of();
          Map<Voter, Map<GovActionId, Cert.Anchor>> voteAnchors = Map.of();
        };
    // T106: the int key comes from ConwayCbor's range-checked reader, so 2^32 + 19 can never
    // alias to key 19 (nor 2^32 + 20 to key 20).
    ConwayCbor.forEachMapEntry(
        r,
        key -> {
          switch (key) {
            case 19 -> {
              VotingProcedures vp = decodeVotingProceduresWithAnchors(r, rules);
              acc.votes = vp.votes();
              acc.voteAnchors = vp.anchors();
            }
            case 20 -> acc.proposals = decodeProposalProcedures(r, rules);
            default -> r.skipValue();
          }
        });
    return new TxGovernance(acc.proposals, acc.votes, acc.voteAnchors);
  }

  /**
   * As {@link #fromTxBody}, from the body's already-cut key-19/key-20 value items: {@code
   * rawVotingProcedures} (key 19) and {@code rawProposalProcedures} (key 20), each {@code null}
   * when the body does not carry it. The single-pass body decoder cuts both keys once per body
   * and decodes them through here, so governance is decoded exactly once. The items are the
   * body's own (normalized) bytes, decoded in place without re-scanning the body map, in exact
   * encounter order ({@code proposalsFirst} when key 20 precedes key 19) — the order {@link
   * #fromTxBody} meets them in, so a body whose both parts are malformed fails on the same part
   * either path reads.
   */
  public static TxGovernance fromBodyParts(
      byte[] rawVotingProcedures, byte[] rawProposalProcedures, boolean proposalsFirst) {
    return fromTxParts(rawVotingProcedures, rawProposalProcedures, proposalsFirst, Rules.LENIENT);
  }

  /** As {@link #fromBodyParts}, under {@code rules}. */
  static TxGovernance fromTxParts(
      byte[] rawVotingProcedures,
      byte[] rawProposalProcedures,
      boolean proposalsFirst,
      Rules rules) {
    List<ProposalProcedure> proposals = List.of();
    Map<Voter, Map<GovActionId, Vote>> votes = Map.of();
    Map<Voter, Map<GovActionId, Cert.Anchor>> voteAnchors = Map.of();
    if (proposalsFirst) {
      if (rawProposalProcedures != null) {
        proposals =
            decodeProposalProcedures(
                new CborReader(MemorySegment.ofArray(rawProposalProcedures)), rules);
      }
      if (rawVotingProcedures != null) {
        VotingProcedures vp =
            decodeVotingProceduresWithAnchors(
                new CborReader(MemorySegment.ofArray(rawVotingProcedures)), rules);
        votes = vp.votes();
        voteAnchors = vp.anchors();
      }
    } else {
      if (rawVotingProcedures != null) {
        VotingProcedures vp =
            decodeVotingProceduresWithAnchors(
                new CborReader(MemorySegment.ofArray(rawVotingProcedures)), rules);
        votes = vp.votes();
        voteAnchors = vp.anchors();
      }
      if (rawProposalProcedures != null) {
        proposals =
            decodeProposalProcedures(
                new CborReader(MemorySegment.ofArray(rawProposalProcedures)), rules);
      }
    }
    return new TxGovernance(proposals, votes, voteAnchors);
  }

  /** Decode {@code proposal_procedures = nonempty_oset<proposal_procedure>} (tx body key 20). */
  public static List<ProposalProcedure> decodeProposalProcedures(CborReader r) {
    return decodeProposalProcedures(r, Rules.LENIENT);
  }

  private static List<ProposalProcedure> decodeProposalProcedures(CborReader r, Rules rules) {
    List<ProposalProcedure> out = new ArrayList<>();
    // An OSet (ProposalProcedure era) (Conway/TxBody.hs:140, :248-253 at a8202cd7f3): decodeOSet
    // fails when an element is already in the set (OSet/Strict.hs:109-110, :170-174;
    // Decoder.hs:1073-1075, :1043-1052), from decoder version 9, the lowest this field is read at.
    // The duplicate-procedure set exists only under a strict verdict: lenient mode never fills
    // it (the check below short-circuits on rules.verdict() first), so no set is allocated.
    Set<BytesKey> seen = rules.verdict() ? new HashSet<>() : null;
    forEachSetItem(
        r,
        () -> {
          long start = r.position();
          out.add(decodeProposalProcedure(r, rules));
          if (rules.verdict()
              && !seen.add(BytesKey.of(valueBytes(r.copyBytes(start, r.position()))))) {
            throw new TxFieldRefused(
                "proposal_procedures holds a procedure twice, the second time at index "
                    + (out.size() - 1)
                    + " (an OSet enforces no duplicates)");
          }
        });
    return out;
  }

  /**
   * Bytes that are equal for two {@code proposal_procedure}s only when the Haskell decoder reads
   * them as one value. An {@code OSet} holds an element once by the {@code Ord} of the decoded
   * {@code ProposalProcedure} ({@code Procedures.hs:535-541} at {@code a8202cd7f3}), and one value
   * has many spellings: the width of an integer head, a definite or indefinite container, the order
   * of a map's entries, an unreduced ratio. The stock node's encoding of the value ({@link
   * StockShapes#proposalProcedure}, WS80, generation-aware so Leios tags 49-56 canonicalize on W42)
   * is one per value, so it stands for the value here.
   *
   * <p>A procedure the re-encoder cannot read stands for itself: equal bytes are equal values, so
   * the test never joins two procedures that differ, it can only miss a second spelling.
   */
  private static byte[] valueBytes(byte[] procedure) {
    try {
      return StockCbor.reencode(StockShapes.proposalProcedure(LeiosPrototype.active()), procedure);
    } catch (RuntimeException notReencodable) {
      return procedure;
    }
  }

  /**
   * The typed governance of a transaction body together with the CBOR of each {@code
   * proposal_procedure} it tables (parallel to {@link TxGovernance#proposals()}, in wire order; cut
   * from the normalized body, so a record framed header-first reads {@code 98 0k}, WS75). The raw
   * bytes keep what the typed {@link ProposalProcedure} drops (the anchor). They are not the bytes
   * a stock node serves: its {@code gasProposalProcedure} is the decoded procedure, re-encoded by
   * {@code EncCBOR} (cardano-ledger {@code a8202cd7f3} {@code Procedures.hs:574-581}), so the N2C
   * {@code GetProposals} reply re-encodes them ({@link StockShapes#PROPOSAL_PROCEDURE}, WS80).
   */
  public record TxGovernanceWithRaw(TxGovernance gov, List<byte[]> rawProcedures) {}

  /**
   * As {@link #fromTxBody}, additionally capturing the CBOR of each {@code proposal_procedure} (tx
   * body key 20) in wire order — the source the {@code GetProposals} reply re-encodes for a
   * proposal tabled by a followed block (see {@link TxGovernanceWithRaw}). The raw list is empty
   * when the tx tables no proposals.
   */
  public static TxGovernanceWithRaw fromTxBodyWithRaw(byte[] rawTxBody) {
    Rules rules = Rules.LENIENT;
    CborReader r =
        new CborReader(
            MemorySegment.ofArray(TxPartGrammar.normalize(rawTxBody, TxPartGrammar.Part.BODY)));
    var acc =
        new Object() {
          List<ProposalProcedure> proposals = List.of();
          List<byte[]> rawProcedures = List.of();
          Map<Voter, Map<GovActionId, Vote>> votes = Map.of();
          Map<Voter, Map<GovActionId, Cert.Anchor>> voteAnchors = Map.of();
        };
    // T106: the int key comes from ConwayCbor's range-checked reader, so 2^32 + 19 can never
    // alias to key 19 (nor 2^32 + 20 to key 20).
    ConwayCbor.forEachMapEntry(
        r,
        key -> {
          switch (key) {
            case 19 -> {
              VotingProcedures vp = decodeVotingProceduresWithAnchors(r, rules);
              acc.votes = vp.votes();
              acc.voteAnchors = vp.anchors();
            }
            case 20 -> {
              // Capture each proposal_procedure verbatim AND its typed form, in one pass.
              List<ProposalProcedure> typed = new ArrayList<>();
              List<byte[]> raw = new ArrayList<>();
              forEachSetItem(
                  r,
                  () -> {
                    MemorySegment item = r.readRawItem();
                    raw.add(CborSegments.bytes(item));
                    typed.add(
                        decodeProposalProcedure(
                            new CborReader(item), rules)); // re-read the captured bytes
                  });
              acc.proposals = typed;
              acc.rawProcedures = raw;
            }
            default -> r.skipValue();
          }
        });
    return new TxGovernanceWithRaw(
        new TxGovernance(acc.proposals, acc.votes, acc.voteAnchors), acc.rawProcedures);
  }

  /**
   * Decode a single {@code proposal_procedure = [deposit, reward_account, gov_action, anchor]} (the
   * anchor is discarded). Reused both for a tx body's procedures and for the {@code
   * gasProposalProcedure} field of a snapshot {@code GovActionState}.
   */
  public static ProposalProcedure decodeProposalProcedure(CborReader r) {
    return decodeProposalProcedure(r, Rules.LENIENT);
  }

  private static ProposalProcedure decodeProposalProcedure(CborReader r, Rules rules) {
    // decodeRecordNamed "ProposalProcedure" (const 4) (Procedures.hs:559-571, a8202cd7f3). Below
    // decoder version 12 upstream reads this record as RecD (header, break, then the fields), so
    // only the definite and the header-first form are valid there; TxPartGrammar refuses the
    // ordinary indefinite spelling and normalizes the header-first one. This reader, which sees
    // only parts the walk has admitted and stored data, reads both spellings.
    StrictCborReader sr = new StrictCborReader(r);
    boolean indef = sr.readRecordHeader(4); // [deposit, reward_account, gov_action, anchor]
    long deposit = r.readUInt();
    byte[] rewardAccount = CborSegments.bytes(r.readByteString());
    GovAction action = decodeGovAction(r, rules);
    // The proposal's rationale: [url, data_hash], not optional upstream (Procedures.hs:559-571)
    Cert.Anchor anchor = rules.verdict() ? readAnchor(r, rules) : readAnchorOrNil(r, rules);
    sr.readRecordEnd(indef);
    return new ProposalProcedure(deposit, rewardAccount, action, Optional.ofNullable(anchor));
  }

  /** A voter → action → vote map plus the parallel vote anchors captured for the archive. */
  public record VotingProcedures(
      Map<Voter, Map<GovActionId, Vote>> votes,
      Map<Voter, Map<GovActionId, Cert.Anchor>> anchors) {}

  /**
   * Decode {@code voting_procedures = {+ voter => {+ gov_action_id => voting_procedure}}} (key 19)
   * into voter → action → vote (the anchor on each voting_procedure is discarded).
   */
  public static Map<Voter, Map<GovActionId, Vote>> decodeVotingProcedures(CborReader r) {
    return decodeVotingProceduresWithAnchors(r).votes();
  }

  /** As {@link #decodeVotingProcedures}, also capturing each vote's optional metadata anchor. */
  public static VotingProcedures decodeVotingProceduresWithAnchors(CborReader r) {
    return decodeVotingProceduresWithAnchors(r, Rules.LENIENT);
  }

  private static VotingProcedures decodeVotingProceduresWithAnchors(CborReader r, Rules rules) {
    Map<Voter, Map<GovActionId, Vote>> out = new LinkedHashMap<>();
    Map<Voter, Map<GovActionId, Cert.Anchor>> anchors = new LinkedHashMap<>();
    StrictCborReader sr = new StrictCborReader(r);
    // Map Voter (Map GovActionId (VotingProcedure era)), read by decodeMapByKey
    // (Procedures.hs:439-446): a voter written twice fails the decode, it does not replace the
    // map read before (Rules#duplicateKeys).
    StrictCborReader.forEachKeyedEntry(
        r,
        () -> decodeVoter(r),
        rules.duplicateKeys(),
        voter ->
            new TxFieldRefused(
                "voting_procedures names the voter "
                    + voter.role()
                    + " "
                    + HexFormat.of().formatHex(voter.hash())
                    + " twice (a Conway map enforces no duplicate keys)"),
        voter -> {
          Map<GovActionId, Vote> votes = new LinkedHashMap<>();
          Map<GovActionId, Cert.Anchor> voterAnchors = new LinkedHashMap<>();
          // The voter's Map GovActionId (VotingProcedure era) is DecCBOR of a Map
          // (Procedures.hs:441-442; DecCBOR.hs:473-474, decodeMap), the same decodeMapByKey: an
          // action voted on twice fails the decode, the later vote does not replace the earlier.
          StrictCborReader.forEachKeyedEntry(
              r,
              () -> decodeGovActionId(r),
              rules.duplicateKeys(),
              id ->
                  new TxFieldRefused(
                      "voting_procedures holds two votes of the voter "
                          + voter.role()
                          + " "
                          + HexFormat.of().formatHex(voter.hash())
                          + " on the action "
                          + HexFormat.of().formatHex(id.txId())
                          + "#"
                          + id.index()
                          + " (a Conway map enforces no duplicate keys)"),
              id -> {
                // decodeRecordNamed "VotingProcedure" (const 2) (Procedures.hs:487-497): RecD below
                // decoder version 12, like the proposal procedure above (the walk gates it).
                boolean indef = sr.readRecordHeader(2); // voting_procedure = [vote, anchor/nil]
                Vote vote = Vote.of(r.readUInt());
                Cert.Anchor anchor =
                    readAnchorOrNil(r, rules); // anchor / nil (Procedures.hs:487-497)
                sr.readRecordEnd(indef);
                votes.put(id, vote);
                if (anchor != null) {
                  voterAnchors.put(id, anchor);
                }
              });
          out.put(voter, votes);
          if (!voterAnchors.isEmpty()) {
            anchors.put(voter, voterAnchors);
          }
        });
    return new VotingProcedures(out, anchors);
  }

  private static GovAction decodeGovAction(CborReader r, Rules rules) {
    long n = r.readArrayHeader(); // [discriminant, ...fields]
    long tag = r.readUInt();
    if (tag < 0 || tag > 6) {
      throw new IllegalStateException("unknown gov_action discriminant " + tag);
    }
    int read = 1; // the discriminant
    GovAction action;
    switch ((int) tag) {
      case 0 -> {
        Optional<GovActionId> prev = readOptGovActionId(r);
        // A PParamsUpdate is a map at every decoder version: both arms of its DecCBOR open with
        // decodeMapLenOrIndef (Core/PParams.hs:262-267; Decoding/Coders.hs:552-553, and
        // Decoding/Decoder.hs:1234-1237 from decoder version 12, at a8202cd7f3), and its EncCBOR
        // writes one (Core/PParams.hs:249-250). So no transaction a node admits and no action a
        // node stores holds another item here, and every reader refuses it, the lenient ones too:
        // they also read a bare body (a fold, a replay, an Endorser-Block closure entry) that the
        // grammar walk has not typed, and an update tabled from one is read as a map by the tally
        // (PParamGroups) and by enactment (Enact). The fields of the map stay raw here;
        // TxPartGrammar types them on every wire and block path (PParamUpdateGrammar).
        if (r.peekMajorType() != 5) {
          throw new TxFieldRefused(
              "protocol_param_update is not a map (major type " + r.peekMajorType() + ")");
        }
        byte[] ppUpdate = CborSegments.bytes(r.readRawItem());
        Optional<byte[]> guardrail = readOptScriptHash(r, rules);
        read += 3;
        action = new GovAction.ParameterChange(prev, ppUpdate, guardrail);
      }
      case 1 -> {
        Optional<GovActionId> prev = readOptGovActionId(r);
        // ProtVer is a CBORGroup: decodeRecordNamed "CBORGroup" (BaseTypes.hs:244-264,
        // Group.hs:33-35).
        StrictCborReader sr = new StrictCborReader(r);
        boolean indef = sr.readRecordHeader(2); // protocol_version = [major, minor]
        ProtocolVersion pv = readProtocolVersion(r, rules);
        sr.readRecordEnd(indef);
        read += 2;
        action = new GovAction.HardForkInitiation(prev, pv);
      }
      case 2 -> {
        action =
            decodeTreasuryWithdrawals(r, rules); // {* reward_account => coin}, then guardrail/nil
        read += 2;
      }
      case 3 -> {
        action = new GovAction.NoConfidence(readOptGovActionId(r));
        read += 1;
      }
      case 4 -> {
        Optional<GovActionId> prev = readOptGovActionId(r);
        List<Credential> removed = new ArrayList<>();
        Set<Credential> seenRemoved = new HashSet<>();
        // set<committee_cold_credential>. BEAN-AR2-23: upstream decodes it with `decodeSet`, which
        // at decoder version >= 9 is `decodeSetEnforceNoDuplicates` — a repeated member fails the
        // whole decode (`decodeListLikeEnforceNoDuplicates` compares the decoded count against the
        // resulting Set's size; Decoder.hs:921-945). bean's plain list accepted duplicates.
        forEachSetItem(
            r,
            () -> {
              Credential cold = readCredential(r);
              if (!seenRemoved.add(cold)) {
                throw new IllegalStateException(
                    "duplicate committee_cold_credential in UpdateCommittee removed set");
              }
              removed.add(cold);
            });
        List<CommitteeMember> added = new ArrayList<>();
        // Map (Credential ColdCommitteeRole) EpochNo (Procedures.hs:888-897), read by DecCBOR of a
        // Map (:943, and :965-970 from decoder version 12; DecCBOR.hs:473-474, decodeMap), the
        // same decodeMapByKey as the maps of voting_procedures: a cold credential written twice
        // fails the decode, its second term does not join the first (Rules#duplicateKeys). The key
        // is the decoded credential, the kind and the hash (Credential.hs:98-101).
        StrictCborReader.forEachKeyedEntry(
            r,
            () -> readCredential(r),
            rules.duplicateKeys(),
            cold ->
                new TxFieldRefused(
                    "update_committee adds the cold credential "
                        + cold
                        + " twice (a Conway map enforces no duplicate keys)"),
            // => epoch: a Word64, negative here when ≥ 2^63 (see CommitteeMember)
            cold -> added.add(new CommitteeMember(cold, r.readUInt())));
        UnitInterval quorum = readUnitInterval(r, rules);
        read += 4;
        action = new GovAction.UpdateCommittee(prev, removed, added, quorum);
      }
      case 5 -> {
        Optional<GovActionId> prev = readOptGovActionId(r);
        // decodeRecordNamed "Constitution" (const 2) (Procedures.hs:1036-1046): RecD below decoder
        // version 12 (the walk gates it), so this reader sees only admitted parts.
        StrictCborReader sr = new StrictCborReader(r);
        boolean indef = sr.readRecordHeader(2); // constitution = [anchor, scripthash/nil]
        // the constitution document (Plutus drops it); not optional upstream
        Cert.Anchor anchor = rules.verdict() ? readAnchor(r, rules) : readAnchorOrNil(r, rules);
        Optional<byte[]> scriptHash = readOptScriptHash(r, rules);
        sr.readRecordEnd(indef);
        read += 2;
        action = new GovAction.NewConstitution(prev, scriptHash, Optional.ofNullable(anchor));
      }
      case 6 -> action = new GovAction.InfoAction();
      default -> throw new AssertionError("checked governance action discriminant " + tag);
    }
    // decodeRecordSum "GovAction" / Summands "GovAction" (Procedures.hs:927-976, a8202cd7f3;
    // cardano-ledger-conway-1.22.1.0 :855-869): the break right after the fields of an indefinite
    // array, and a definite header equal to the variant's size (matchSize, Decoder.hs:660-665,
    // :1358-1365). The verdict reader refuses another definite length (A11): the walk closes the
    // actions too, and a body read without the walk gets the same verdict. The other readers skip
    // what a definite array holds beyond its fields, to stay positioned on stored data.
    if (rules.verdict() && n >= 0 && n != read) {
      throw new TxFieldRefused(
          "gov_action " + tag + " has " + n + " elements, expected " + read + " (matchSize)");
    }
    RecordFraming.end(r, n, read);
    return action;
  }

  /**
   * Whether {@code header}, the first byte of an address, is that of an account address: {@code
   * headerIsAccountAddress}, {@code header .&. 0b11101110 == 0b11100000} ({@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:930-932} at {@code a8202cd7f3}; {@code
   * :923-925} at {@code cardano-ledger-conway-1.22.1.0}). Bit 4 is the kind of the credential and
   * bit 0 the network, so the headers are {@code e0}, {@code e1}, {@code f0} and {@code f1}.
   */
  private static boolean isAccountAddressHeader(byte header) {
    return (header & 0b1110_1110) == 0b1110_0000;
  }

  /**
   * Decode a {@code treasury_withdrawals_action} body: its {@code {* reward_account => coin}} map
   * (keeping per-account coins for the B5b Plutus encoding) followed by the {@code
   * guardrails_script_hash/nil}.
   *
   * <p>A key is an {@code AccountAddress} ({@code Map AccountAddress Coin}, {@code
   * Procedures.hs:879-883, :941, :958-961} at {@code a8202cd7f3}), and its decoder, {@code
   * decodeAccountAddressT}, fails on any header but an account address's before it reads the
   * 28-byte credential ({@code Address.hs:387-388, :913-916, :938-955}). An enterprise address is
   * 29 bytes too, so the length alone does not tell them apart. The verdict reader refuses such a
   * key ({@link #isAccountAddressHeader}); the other readers take any 29 bytes, as before.
   */
  private static GovAction.TreasuryWithdrawals decodeTreasuryWithdrawals(
      CborReader r, Rules rules) {
    List<byte[]> accounts = new ArrayList<>();
    List<Long> coins = new ArrayList<>();
    // Unsigned, unbounded accumulation (A-HIGH-13): a coin is a uint64 and upstream's Coin is an
    // unbounded Integer, so two entries of 0x8000000000000000 fold to 2^64 — a chain-valid,
    // non-zero total that a `long` wraps to exactly 0, false-tripping ZeroTreasuryWithdrawals on
    // the block-apply path. Same u64() magnitude reconstruction requireValueConservation uses.
    BigInteger[] total = {BigInteger.ZERO};
    Set<BytesKey> seen = new HashSet<>();
    forEachMapEntry(
        r,
        () -> {
          byte[] acct =
              ConwayCbor.readHash(r, 29, "treasury withdrawal reward_account"); // reward_account
          if (rules.verdict() && !isAccountAddressHeader(acct[0])) {
            throw new TxFieldRefused(
                "treasury withdrawal reward_account must be an account address (header e0, e1, f0"
                    + " or f1), got header "
                    + HexFormat.of().toHexDigits(acct[0]));
          }
          if (!seen.add(BytesKey.of(acct))) {
            throw new IllegalStateException(
                "duplicate reward account in treasury withdrawals map (Conway maps enforce no"
                    + " duplicates)");
          }
          accounts.add(acct);
          long coin = r.readUInt(); // coin (value) — uint64, negative here when ≥ 2^63
          coins.add(coin);
          total[0] = total[0].add(ValueConservation.u64(coin));
        });
    Optional<byte[]> guardrail = readOptScriptHash(r, rules);
    return new GovAction.TreasuryWithdrawals(accounts, coins, total[0], guardrail);
  }

  private static Voter decodeVoter(CborReader r) {
    long n = r.readArrayHeader(); // [tag, hash]
    if (n >= 0 && n != 2) {
      throw new IllegalStateException("voter must be a 2-element array, got " + n);
    }
    Role role = Role.of(r.readUInt());
    byte[] hash = ConwayCbor.readHash(r, 28, "voter hash");
    if (n < 0 && !r.tryReadBreak()) {
      throw new IllegalStateException("voter array carries excess terms");
    }
    return new Voter(role, hash);
  }

  /**
   * {@code unit_interval = #6.30([num, den])}, the quorum of an {@code update_committee}: a {@code
   * UnitInterval} ({@code eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Procedures.hs:897,
   * :943, :969} at {@code a8202cd7f3}), a {@code BoundedRatio UnitInterval Word64} ({@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:544-561}).
   *
   * <p>Below decoder version 12 its decoder is {@code Plain.decodeRationalWithTag} then {@code
   * boundRational} ({@code BaseTypes.hs:387-403, :417-428}). The terms are {@code decodeInteger}'s,
   * any integer and a bignum included ({@link #readTerm}); a zero denominator fails, and the value
   * is {@code n % d}, reduced with the sign on the numerator ({@code
   * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Plain.hs:159-168}). {@code
   * fromRationalBoundedRatio} then refuses a <em>reduced</em> term below 0 or above {@code maxBound
   * :: Word64} ({@code BaseTypes.hs:349-361}), so {@code 30([-1, -2])} and {@code 30([big 2^64, big
   * 2^65])} are both {@code 1 % 2}. From version 12 the decoder is {@code
   * decodeIntegralRational @Word64}, each term a {@code Word64} ({@code
   * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:263-272}). At {@code
   * cardano-ledger-conway-1.22.1.0} the rule below version 12 is the same ({@code
   * BaseTypes.hs:371-393, :333-345}, the same {@code Plain.hs}). The lenient readers take the terms
   * of the versions below 12, the wider domain, so they never drop what a verdict accepted.
   *
   * <p>The verdict reader bounds the value by 1: {@code fromRatioBoundedRatio} gives {@code
   * Nothing} above {@code maxBound}, which is {@code 1 % 1} ({@code BaseTypes.hs:366-379,
   * :559-561}). The other readers keep a value above 1 as it is written.
   *
   * <p>A pair of {@code Word64} terms is held as written, as before: every reader of the quorum
   * reduces it ({@link ScriptContextBuilder#committeeQuorum} by the gcd, the threshold arithmetic
   * through {@link Ratio}). Any other spelling is held as its reduced pair, the {@code Word64}
   * terms of the Haskell value, which the readers that take the pair as it stands need (a gcd keeps
   * a negative sign; the governance checkpoint reads its terms back as {@code Word64}).
   *
   * <p>The verdict reader requires tag 30 at every decoder version: both decoders open with {@code
   * assertTag 30} ({@code Plain.hs:159-161}; {@code DecCBOR.hs:263-265}), which fails with {@code
   * "Expected tag"} when the next item is not a tag ({@code Plain.hs:180-188}); the same at {@code
   * cardano-ledger-conway-1.22.1.0}. The optional tag of {@code decodeRational} ({@code allowTag
   * 30}) belongs to the bare {@code Rational}, which is not this field's type. The other readers
   * read an untagged pair, as before. A <em>different</em> tag, an arity other than 2 and a zero
   * denominator ({@code fail "Denominator cannot be zero"}) fail for every reader.
   */
  private static UnitInterval readUnitInterval(CborReader r, Rules rules) {
    if (r.peekMajorType() == 6) {
      long tag = r.readTag();
      if (tag != 30) {
        throw new IllegalStateException("expected rational tag 30, got " + tag);
      }
    } else if (rules.verdict()) {
      throw new TxFieldRefused("unit interval must carry tag 30 (assertTag 30)");
    }
    long n = r.readArrayHeader(); // [num, den]
    BigInteger numerator = readTerm(r, rules, "numerator");
    BigInteger denominator = readTerm(r, rules, "denominator");
    if (n < 0) {
      if (!r.tryReadBreak()) {
        throw new IllegalStateException("rational array carries excess terms");
      }
    } else if (n != 2) {
      throw new IllegalStateException("rational must be a 2-element array, got " + n);
    }
    if (denominator.signum() == 0) {
      throw new IllegalStateException("rational denominator cannot be zero");
    }
    Ratio value = new Ratio(numerator, denominator); // n % d: reduced, the sign on the numerator
    if (!isWord64(value.numerator()) || !isWord64(value.denominator())) {
      throw new IllegalStateException(
          "unit interval "
              + numerator
              + "/"
              + denominator
              + " is below zero or does not fit Word64 after reduction");
    }
    if (rules.verdict() && value.compareTo(Ratio.ONE) > 0) {
      throw new TxFieldRefused(
          "unit interval must be at most 1 (got " + numerator + "/" + denominator + ")");
    }
    return isWord64(numerator) && isWord64(denominator)
        ? new UnitInterval(numerator, denominator)
        : new UnitInterval(value.numerator(), value.denominator());
  }

  /**
   * One term of a {@code UnitInterval}: a {@code Word64} when {@link Rules#word64RatioTerms}
   * ({@code decodeIntegralRational @Word64}), else {@code decodeInteger}'s, which is cborg's: major
   * type 0 or 1, or a bignum ({@link StockCbor#readInteger}).
   */
  private static BigInteger readTerm(CborReader r, Rules rules, String what) {
    if (!rules.word64RatioTerms()) {
      return StockCbor.readInteger(r);
    }
    BigInteger value = r.readBigInteger(); // major type 0 or 1; a bignum is the reader's error
    if (value.signum() < 0) {
      throw new IllegalStateException("rational " + what + " must be a uint, was " + value);
    }
    return value;
  }

  /** {@code maxBound :: Word64}, the largest term of a {@code BoundedRatio b Word64}. */
  private static final BigInteger WORD64_MAX =
      BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);

  private static boolean isWord64(BigInteger value) {
    return value.signum() >= 0 && value.compareTo(WORD64_MAX) <= 0;
  }

  private static GovActionId decodeGovActionId(CborReader r) {
    long n = r.readArrayHeader(); // [transaction_id, index]
    if (n >= 0 && n != 2) {
      throw new IllegalStateException("gov_action_id must be a 2-element array, got " + n);
    }
    byte[] txId = ConwayCbor.readHash(r, 32, "governance action transaction id");
    int index = ConwayCbor.readWord16(r, "governance action index"); // GovActionIx = Word16
    if (n < 0 && !r.tryReadBreak()) {
      throw new IllegalStateException("gov_action_id array carries excess terms");
    }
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

  /**
   * A {@code script_hash / nil} field (the guardrails script, the constitution script): a {@code
   * ScriptHash} is 28 bytes ({@code Procedures.hs:932-946, :1036-1046}; {@code DecCBOR.hs:547-553}
   * at {@code a8202cd7f3}). Read as it stands by the lenient readers.
   */
  private static Optional<byte[]> readOptScriptHash(CborReader r, Rules rules) {
    if (r.peekMajorType() == 7) {
      r.readNull();
      return Optional.empty();
    }
    return Optional.of(
        rules.verdict()
            ? ConwayCbor.readHash(r, 28, "guardrails/constitution script hash")
            : CborSegments.bytes(r.readByteString()));
  }

  /**
   * A {@code hard_fork_initiation} protocol version {@code [major, minor]}. The verdict reader
   * (OWNER-approved T1 union rule, pinned {@code cardano-ledger-conway-1.22.1.0}):
   *
   * <ul>
   *   <li>the major is at most {@link Rules#maxHardForkMajor()} (13 in every decoder version: the
   *       pinned {@code Binary/Version.hs:63} admits {@code MaxVersion} 13);
   *   <li>below decoder version 12 the minor is a {@code Natural} ({@code BaseTypes.hs:241}): any
   *       non-negative integer, a bignum beyond {@code Word64} included;
   *   <li>from decoder version 12 the minor is a {@code Word32}.
   * </ul>
   *
   * The minor is carried exactly ({@link ProtocolVersion#exactMinor()}), a bignum included. The
   * lenient readers take the widest form and never throw on a value the verdict admitted.
   */
  private static ProtocolVersion readProtocolVersion(CborReader r, Rules rules) {
    long major = r.readUInt();
    if (rules.verdict() && rules.word64RatioTerms()) {
      // decoder version 12 and later: Word32 minor
      long minor = r.readUInt();
      checkMajor(major, rules);
      if (Long.compareUnsigned(minor, 0xFFFF_FFFFL) > 0) {
        throw new TxFieldRefused(
            "hard fork minor version must be a Word32 (got " + Long.toUnsignedString(minor) + ")");
      }
      return new ProtocolVersion(major, minor);
    }
    // Natural minor (decodeInteger, a bignum included); negative is not a Natural
    java.math.BigInteger minor = ConwayCbor.readInteger(r);
    checkMajor(major, rules);
    if (minor.signum() < 0) {
      throw new TxFieldRefused("hard fork minor version must not be negative (got " + minor + ")");
    }
    return new ProtocolVersion(major, minor);
  }

  private static void checkMajor(long major, Rules rules) {
    if (rules.verdict() && Long.compareUnsigned(major, rules.maxHardForkMajor()) > 0) {
      throw new TxFieldRefused(
          "hard fork major version must be at most "
              + rules.maxHardForkMajor()
              + " (got "
              + Long.toUnsignedString(major)
              + ")");
    }
  }

  /** {@code anchor} that is not optional. @see ConwayCbor#readAnchor */
  private static Cert.Anchor readAnchor(CborReader r, Rules rules) {
    return ConwayCbor.readAnchor(r, rules.urlEncoding());
  }

  /**
   * {@code anchor / nil} — {@code null} when nil — captured for the metadata archive.
   *
   * <p>The archive reader takes {@link ConwayCbor.AnchorUrl#TEXT_OR_BYTES}: the url is a {@code
   * tstr} on-chain, but this decoder tolerates a byte-string encoding (decoded as UTF-8) rather
   * than crash the fold, because a governance anchor is archive metadata rather than consensus
   * state (bean's decode-leniency policy). The verdict reader is {@link ConwayCbor.AnchorUrl#TEXT}
   * — see {@link ConwayCbor#readAnchor} and {@link Rules}.
   */
  private static Cert.Anchor readAnchorOrNil(CborReader r, Rules rules) {
    return ConwayCbor.readAnchorOrNil(r, rules.urlEncoding());
  }
}
