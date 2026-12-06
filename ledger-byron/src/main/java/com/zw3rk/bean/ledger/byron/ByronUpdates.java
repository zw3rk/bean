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
package com.zw3rk.bean.ledger.byron;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.StrictCborReader;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Sha3;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * HC12 (c): the Byron update system as far as it decides the protocol parameters in force, so that
 * {@link ByronTxRules} judges each transaction under the parameters the node <em>adopted</em> at
 * its block. A port of cardano-ledger a8202cd7f3 (the same text at c3a0e07e89), {@code
 * eras/byron/ledger/impl/src/Cardano/Chain/}:
 *
 * <ul>
 *   <li>{@code Update/Validation/Interface.hs}: {@code registerUpdate} {@code :244-256} (proposal,
 *       then votes, then the block's endorsement), {@code registerProposal} {@code :261-311},
 *       {@code registerVotes}/{@code registerVote} {@code :316-404}, {@code registerEndorsement}
 *       {@code :409-480} (with the pruning of expired proposals by {@code ppUpdateProposalTTL}) and
 *       {@code registerEpoch} {@code :488-537};
 *   <li>{@code Update/Validation/Registration.hs}: a proposal registers a protocol update when its
 *       version or parameters change ({@code :370-399}), at the adopted parameters with its update
 *       applied ({@code registerProtocolUpdate :460-486}, {@code ProtocolParametersUpdate.apply});
 *   <li>{@code Update/Validation/Voting.hs}: a vote counts its voter's genesis key ({@code lookupR}
 *       of the delegation map), and a proposal is confirmed at the slot its votes reach {@code
 *       upAdptThd} ({@code :127-205}; {@code Update/ProtocolParameters.hs:217-221}: {@code floor
 *       (srMinThd * numGenKeys)});
 *   <li>{@code Update/Validation/Endorsement.hs:149-237}: a block endorses its header's protocol
 *       version for the genesis key its issuer is a delegate of; once a confirmed proposal is
 *       stable ({@code 2k} slots after its confirmation) and its version has {@code upAdptThd}
 *       endorsements, it becomes a candidate at that slot;
 *   <li>{@code Update/Validation/Interface/ProtocolVersionBump.hs:41-68}: at the first block of a
 *       new epoch, the newest candidate whose slot is at least {@code 4k} slots before the epoch's
 *       first slot is adopted ({@code kUpdateStabilityParam}, {@code ProtocolConstants.hs});
 *   <li>the delegation map these read: the genesis {@code heavyDelegation} at slot 0 ({@code
 *       Delegation/Validation/Interface.hs:94-138}), and every block's certificates, scheduled
 *       {@code 2k} slots ahead and activated by the tick at that slot ({@code :148-215}, {@code
 *       Scheduling.hs:177-238}, {@code Activation.hs:65-79}).
 * </ul>
 *
 * <p><b>Order.</b> As the node applies a block (ouroboros-consensus {@code Byron/Ledger/Ledger.hs}
 * {@code applyChainTickLedgerResult}, cardano-ledger {@code Byron/API/Validation.hs:107-182}): the
 * tick at the block's slot (the epoch transition, {@code Block/Validation.hs:483-506}, and the
 * delegation activations) comes first, then the transactions under the adopted parameters ({@code
 * Block/Validation.hs:427-432}), then the block's update payload and endorsement ({@code
 * :436-447}). {@link #tick} and {@link #applyBlock} split it so.
 *
 * <p><b>What is not modelled.</b> The node also refuses a block whose update or delegation payload
 * breaks a rule (a bad signature, a proposal from a non-delegate, a vote for an unknown proposal, a
 * duplicate version, an invalid software version or system tag, a parameter change {@code
 * canUpdate} forbids, a certificate of the wrong epoch, ...). This class neither checks signatures
 * nor refuses: where its state shows a rule the node would refuse the block for ({@link
 * #anomaly()}), the node's state after that block is not defined, and the parameters are <b>no
 * longer known</b> from then on (the caller abstains). A software update changes no protocol
 * parameter, so software versions are not followed. Of the fourteen parameters, the four that
 * decide a transaction's verdict or the adoption are followed ({@link Params}): a proposal whose
 * version equals the adopted one but that changes only an unfollowed parameter is treated as no
 * protocol update, which differs from the node only on a block the node refuses ({@code
 * pvCanFollow}).
 *
 * <p>Mutable; confined to the fold's thread. {@link #copy} snapshots it (a rollback restores one).
 */
public final class ByronUpdates {

  private static final HexFormat HEX = HexFormat.of();

  /** {@code LovelacePortion}'s denominator ({@code Common/LovelacePortion.hs}). */
  private static final long PORTION_DENOMINATOR = 1_000_000_000_000_000L;

  /** A Byron {@code ProtocolVersion}: {@code Word16.Word16.Word8}, ordered field by field. */
  public record ProtocolVersion(int major, int minor, int alt)
      implements Comparable<ProtocolVersion> {

    /** The genesis version ({@code initialState}, {@code Interface.hs:225-240}). */
    public static final ProtocolVersion INITIAL = new ProtocolVersion(0, 0, 0);

    @Override
    public int compareTo(ProtocolVersion o) {
      int c = Integer.compare(major, o.major);
      if (c == 0) {
        c = Integer.compare(minor, o.minor);
      }
      return c != 0 ? c : Integer.compare(alt, o.alt);
    }

    @Override
    public String toString() {
      return major + "." + minor + "." + alt;
    }
  }

  /**
   * The protocol parameters this class follows: {@code ppMaxTxSize} and {@code ppTxFeePolicy} (what
   * {@link ByronTxRules} judges a transaction by), {@code ppUpdateProposalTTL} (the pruning of
   * expired proposals) and {@code srMinThd} of {@code ppSoftforkRule} (the vote and endorsement
   * threshold).
   *
   * @param softforkMinThd {@code srMinThd} in {@code 10^-15} units ({@code LovelacePortion})
   */
  public record Params(
      long maxTxSize,
      ByronTxRules.FeePolicy txFeePolicy,
      long updateProposalTtl,
      long softforkMinThd) {

    /** {@code ProtocolParametersUpdate.apply} restricted to the followed fields. */
    Params apply(Update u) {
      return new Params(
          u.maxTxSize() != null ? u.maxTxSize() : maxTxSize,
          u.txFeePolicy() != null ? u.txFeePolicy() : txFeePolicy,
          u.updateProposalTtl() != null ? u.updateProposalTtl() : updateProposalTtl,
          u.softforkMinThd() != null ? u.softforkMinThd() : softforkMinThd);
    }

    /** {@code upAdptThd numGenKeys pp = floor (srMinThd * numGenKeys)}. */
    int adoptionThreshold(int numGenKeys) {
      return BigInteger.valueOf(softforkMinThd)
          .multiply(BigInteger.valueOf(numGenKeys))
          .divide(BigInteger.valueOf(PORTION_DENOMINATOR))
          .intValueExact();
    }

    @Override
    public String toString() {
      return "maxTxSize="
          + maxTxSize
          + " txFeePolicy="
          + txFeePolicy.summand()
          + "+"
          + new java.math.BigDecimal(txFeePolicy.multiplierNano(), 9).stripTrailingZeros()
          + "*s updateProposalTTL="
          + updateProposalTtl
          + " softforkMinThd="
          + softforkMinThd;
    }
  }

  /**
   * The followed fields a proposal's {@code ProtocolParametersUpdate} names ({@code null}: not).
   */
  record Update(
      Long maxTxSize,
      ByronTxRules.FeePolicy txFeePolicy,
      Long updateProposalTtl,
      Long softforkMinThd) {}

  /**
   * The genesis facts the update system starts from.
   *
   * @param k the security parameter ({@code protocolConsts.k}); an epoch is {@code 10k} slots
   * @param genesisKeys the genesis key hashes ({@code bootStakeholders}), hex
   * @param heavyDelegation the genesis delegation certificates, delegator (a genesis key hash) to
   *     delegate key hash, hex
   * @param params the genesis {@code blockVersionData}'s followed parameters
   */
  public record Genesis(
      long k, Set<String> genesisKeys, Map<String, String> heavyDelegation, Params params) {
    public Genesis {
      if (k <= 0) {
        throw new IllegalArgumentException("k must be positive, got " + k);
      }
      genesisKeys = Set.copyOf(genesisKeys);
      heavyDelegation = Map.copyOf(heavyDelegation);
    }

    /** Slots per epoch, {@code kEpochSlots k = 10k}. */
    public long epochSlots() {
      return 10 * k;
    }
  }

  /** One adoption: the epoch it took effect, the version and the parameters. */
  public record Adoption(long epoch, long slot, ProtocolVersion version, Params params) {
    @Override
    public String toString() {
      return "epoch " + epoch + " (slot " + slot + "): " + version + " " + params;
    }
  }

  // ------------------------------------------------------------------ the block signal

  /** A delegation certificate: its epoch, delegator and delegate key hashes. */
  record Certificate(long epoch, String delegator, String delegate) {}

  /** An update proposal: its id, version, followed parameters and issuer key hash. */
  record Proposal(String upId, ProtocolVersion version, Update update, String issuer) {}

  /** A vote: its voter's key hash and the proposal it is for. */
  record Vote(String voter, String upId) {}

  /**
   * What a main block brings to the update system: its header's protocol version and issuer (the
   * delegate key of its heavyweight signature, {@code headerIssuer}, {@code Block/Header.hs:274}),
   * its delegation certificates, and its update payload.
   */
  public record Signal(
      ProtocolVersion version,
      String issuer,
      List<Certificate> certificates,
      Proposal proposal,
      List<Vote> votes) {}

  /** A block's place: a boundary block or a main block, and its slot. */
  public record Place(boolean boundary, long epoch, long slot) {}

  /**
   * The slot of a Byron block ({@code [0, ebb]} or {@code [1, main]}): an epoch boundary block
   * stands at its epoch's first slot ({@code boundaryBlockSlot}), a main block at {@code epoch *
   * epochSlots + slot}.
   *
   * @throws IllegalArgumentException when the header does not read so
   */
  public static Place readPlace(byte[] rawBlock, long epochSlots) {
    try {
      CborReader h = header(rawBlock);
      boolean boundary = h == null;
      if (boundary) {
        h = boundaryHeader(rawBlock);
        require(h.readArrayHeader() == 2, "a boundary consensus data is [epoch, difficulty]");
        long epoch = h.readUInt();
        return new Place(true, epoch, Math.multiplyExact(epoch, epochSlots));
      }
      require(h.readArrayHeader() == 4, "a main consensus data is 4 fields");
      require(h.readArrayHeader() == 2, "a slot id is [epoch, slot]");
      long epoch = h.readUInt();
      long slot = h.readUInt();
      require(epoch >= 0 && slot >= 0 && slot < epochSlots, "a slot id outside the epoch");
      return new Place(false, epoch, Math.addExact(Math.multiplyExact(epoch, epochSlots), slot));
    } catch (RuntimeException e) {
      throw unreadable("the block's slot", e);
    }
  }

  /**
   * What a main block brings to the update system ({@link Signal}).
   *
   * @throws IllegalArgumentException when a part of it does not read as the node reads it
   */
  public static Signal readSignal(byte[] rawBlock) {
    try {
      // AD182: the shared [tag, block] envelope reader (arity, trailing bytes; gated).
      ByronEnvelope.Opened envelope = ByronEnvelope.open(rawBlock);
      require(envelope.tag() == 1, "not a main block");
      CborReader block = new CborReader(envelope.block());
      require(block.readArrayHeader() == 3, "a block is [header, body, extra]");
      CborReader h = new CborReader(block.readRawItem());
      require(h.readArrayHeader() == 5, "a header is 5 fields");
      h.skipValue(); // protocol magic
      h.skipValue(); // previous hash
      h.skipValue(); // body proof
      require(h.readArrayHeader() == 4, "a main consensus data is 4 fields");
      h.skipValue(); // slot id
      h.skipValue(); // the genesis key the header names
      h.skipValue(); // difficulty
      // blockSignature = [2, [certificate, signature]] (ABlockSignature, the only arm the node
      // reads)
      require(h.readArrayHeader() == 2, "a block signature is a 2-element array");
      require(h.readUInt() == 2, "a block signature is not a heavyweight delegation signature");
      require(h.readArrayHeader() == 2, "a heavyweight signature is [certificate, signature]");
      Certificate signer = readCertificate(h);
      h.skipValue(); // the signature
      // extraData = [protocolVersion, softwareVersion, attributes, extraProof]
      require(h.readArrayHeader() == 4, "a header's extra data is 4 fields");
      ProtocolVersion version = readVersion(h);
      CborReader body = new CborReader(block.readRawItem());
      require(body.readArrayHeader() == 4, "a body is 4 payloads");
      body.skipValue(); // transactions
      body.skipValue(); // ssc
      List<Certificate> certificates = new ArrayList<>();
      StrictCborReader.forEachItem(body, () -> certificates.add(readCertificate(body)));
      MemorySegment payload = body.readRawItem();
      List<Object> update = readUpdatePayload(payload);
      @SuppressWarnings("unchecked")
      List<Vote> votes = (List<Vote>) update.get(1);
      return new Signal(version, signer.delegate(), certificates, (Proposal) update.get(0), votes);
    } catch (RuntimeException e) {
      throw unreadable("the block's update signal", e);
    }
  }

  /** {@code [proposal?, [vote]]} ({@code Update/Payload.hs:93-98}): the proposal, then votes. */
  static List<Object> readUpdatePayload(MemorySegment payload) {
    CborReader r = new CborReader(payload);
    require(r.readArrayHeader() == 2, "Update.Payload is not a 2-element array");
    long maybe = r.readArrayHeader();
    require(maybe == 0 || maybe == 1, "the payload's proposal is not a Maybe");
    Proposal proposal = null;
    if (maybe == 1) {
      long start = r.position();
      r.skipValue();
      MemorySegment raw = payload.asSlice(start, r.position() - start);
      proposal = readProposal(raw);
    }
    List<Vote> votes = new ArrayList<>();
    StrictCborReader.forEachItem(
        r,
        () -> {
          // Vote = [voterVK, upId, decision, signature] (Update/Vote.hs:191-202)
          require(r.readArrayHeader() == 4, "a vote is 4 fields");
          String voter = keyHash(CborSegments.bytes(r.readByteString()));
          byte[] upId = CborSegments.bytes(r.readByteString());
          require(upId.length == 32, "an UpId is 32 bytes");
          r.readBool();
          r.skipValue(); // signature
          votes.add(new Vote(voter, HEX.formatHex(upId)));
        });
    require(!r.hasRemaining(), "trailing bytes after an update payload");
    List<Object> out = new ArrayList<>(2);
    out.add(proposal);
    out.add(votes);
    return out;
  }

  /**
   * {@code Proposal = [protocolVersion, ppu, softwareVersion, metadata, attributes, issuer,
   * signature]} ({@code Update/Proposal.hs:157-173}); its id is the Blake2b-256 of its bytes
   * ({@code recoverUpId = hashDecoded}, {@code :125-126}).
   */
  private static Proposal readProposal(MemorySegment raw) {
    CborReader r = new CborReader(raw);
    require(r.readArrayHeader() == 7, "a Proposal is not a 7-element array");
    ProtocolVersion version = readVersion(r);
    require(r.readArrayHeader() == 14, "a ProtocolParametersUpdate is not 14 fields");
    Long maxTxSize = null;
    ByronTxRules.FeePolicy fee = null;
    Long ttl = null;
    Long minThd = null;
    for (int field = 0; field < 14; field++) {
      long present = r.readArrayHeader();
      require(present == 0 || present == 1, "a parameter update field is not a Maybe");
      if (present == 0) {
        continue;
      }
      switch (field) {
        case 4 -> maxTxSize = natural(r.readBigInteger()); // ppuMaxTxSize :: Maybe Natural
        case 10 -> ttl = r.readUInt(); // ppuUpdateProposalTTL :: Maybe SlotNumber (Word64)
        case 11 -> { // ppuSoftforkRule: [initThd, minThd, thdDecrement] (SoftforkRule.hs:77-80)
          require(r.readArrayHeader() == 3, "a SoftforkRule is 3 portions");
          portion(r.readUInt());
          minThd = portion(r.readUInt());
          portion(r.readUInt());
        }
        case 12 -> fee = ByronTxRules.readFeePolicy(r); // ppuTxFeePolicy :: Maybe TxFeePolicy
        default -> r.skipValue();
      }
    }
    r.skipValue(); // software version
    r.skipValue(); // metadata
    r.skipValue(); // attributes
    String issuer = keyHash(CborSegments.bytes(r.readByteString()));
    r.skipValue(); // signature
    require(!r.hasRemaining(), "trailing bytes after a Proposal");
    String upId = HEX.formatHex(Blake2b.hash256(raw.toArray(ValueLayout.JAVA_BYTE)));
    return new Proposal(upId, version, new Update(maxTxSize, fee, ttl, minThd), issuer);
  }

  /** {@code Certificate = [epoch, issuerVK, delegateVK, signature]} ({@code Certificate.hs}). */
  private static Certificate readCertificate(CborReader r) {
    require(r.readArrayHeader() == 4, "a delegation certificate is 4 fields");
    long epoch = r.readUInt();
    String delegator = keyHash(CborSegments.bytes(r.readByteString()));
    String delegate = keyHash(CborSegments.bytes(r.readByteString()));
    r.skipValue(); // signature
    return new Certificate(epoch, delegator, delegate);
  }

  private static ProtocolVersion readVersion(CborReader r) {
    require(r.readArrayHeader() == 3, "a ProtocolVersion is 3 fields");
    long major = r.readUInt();
    long minor = r.readUInt();
    long alt = r.readUInt();
    require(
        major >= 0 && major <= 0xFFFF && minor >= 0 && minor <= 0xFFFF && alt >= 0 && alt <= 0xFF,
        "a ProtocolVersion field out of range");
    return new ProtocolVersion((int) major, (int) minor, (int) alt);
  }

  private static long natural(BigInteger v) {
    require(v.signum() >= 0, "a Natural is negative");
    return v.bitLength() < 63 ? v.longValueExact() : Long.MAX_VALUE;
  }

  private static long portion(long v) {
    require(v >= 0 && v <= PORTION_DENOMINATOR, "a LovelacePortion out of [0, 1e15]");
    return v;
  }

  /** {@code hashKey}: Blake2b-224 of SHA3-256 of the key's CBOR ({@code Common/KeyHash.hs:55}). */
  public static String keyHash(byte[] verificationKey) {
    require(verificationKey.length == 64, "a verification key is 64 bytes");
    return HEX.formatHex(
        Blake2b.hash224(Sha3.hash256(ByronWitness.cborByteString(verificationKey))));
  }

  /** The header of a main block, or {@code null} for a boundary block. */
  private static CborReader header(byte[] rawBlock) {
    ByronEnvelope.Opened envelope = ByronEnvelope.open(rawBlock);
    require(envelope.arity() == 2, "a block is [tag, block]");
    long tag = envelope.tag();
    if (tag == 0) {
      return null;
    }
    require(tag == 1, "not a Byron block");
    CborReader block = new CborReader(envelope.block());
    require(block.readArrayHeader() == 3, "a block is [header, body, extra]");
    CborReader h = new CborReader(block.readRawItem());
    require(h.readArrayHeader() == 5, "a header is 5 fields");
    h.skipValue(); // protocol magic
    h.skipValue(); // previous hash
    h.skipValue(); // body proof
    return h;
  }

  private static CborReader boundaryHeader(byte[] rawBlock) {
    CborReader r = new CborReader(MemorySegment.ofArray(rawBlock));
    r.readArrayHeader();
    r.readUInt();
    CborReader block = new CborReader(r.readRawItem());
    require(block.readArrayHeader() == 3, "a boundary block is [header, body, extra]");
    CborReader h = new CborReader(block.readRawItem());
    require(h.readArrayHeader() == 5, "a boundary header is 5 fields");
    h.skipValue(); // protocol magic
    h.skipValue(); // previous hash
    h.skipValue(); // body proof
    return h;
  }

  private static void require(boolean ok, String what) {
    if (!ok) {
      throw new IllegalArgumentException(what);
    }
  }

  private static IllegalArgumentException unreadable(String what, RuntimeException e) {
    return new IllegalArgumentException(what + " does not read (" + e.getMessage() + ")", e);
  }

  // ------------------------------------------------------------------ the state

  private record ProtocolUpdate(ProtocolVersion version, Params params) {}

  private record Candidate(long slot, ProtocolVersion version, Params params) {}

  private record Endorsement(ProtocolVersion version, String genesisKey) {}

  private record Scheduled(long slot, String delegator, String delegate) {}

  private record KeyEpoch(long epoch, String delegator) {}

  private final Genesis genesis;
  private final int numGenKeys;
  private ProtocolVersion adoptedVersion;
  private Params adopted;
  // Newest (highest version) first (Endorsement.updateCandidateProtocolUpdates).
  private ArrayList<Candidate> candidates = new ArrayList<>();
  private LinkedHashMap<String, ProtocolUpdate> protocolUpdates = new LinkedHashMap<>();
  private HashMap<String, Long> confirmed = new HashMap<>();
  private HashMap<String, Set<String>> votes = new HashMap<>();
  private HashSet<Endorsement> endorsements = new HashSet<>();
  private LinkedHashMap<String, Long> registrationSlot = new LinkedHashMap<>();
  // The delegation map, a bijection genesis key <-> delegate key (Delegation.Map is a Bimap).
  private HashMap<String, String> delegateOf = new HashMap<>();
  private HashMap<String, String> delegatorOf = new HashMap<>();
  private HashMap<String, Long> delegationSlots = new HashMap<>();
  private ArrayList<Scheduled> scheduled = new ArrayList<>();
  private HashSet<KeyEpoch> keyEpochs = new HashSet<>();
  private long lastSlot;
  private String anomaly;
  private ArrayList<Adoption> history = new ArrayList<>();
  private long proposalsSeen;
  private long votesSeen;
  private long confirmations;
  // The update events in order (registrations, confirmations, candidates, adoptions), for a report.
  private ArrayList<String> events = new ArrayList<>();
  private static final int MAX_EVENTS = 1000;

  /** The state at the chain's start ({@code initialState}, both update and delegation). */
  public ByronUpdates(Genesis genesis) {
    this.genesis = genesis;
    this.numGenKeys = genesis.genesisKeys().size();
    this.adoptedVersion = ProtocolVersion.INITIAL;
    this.adopted = genesis.params();
    // Delegation initialState (Interface.hs:94-138): every genesis key delegates to itself at slot
    // 0, then the genesis certificates are scheduled with k = 0 and activated at slot 0, in key
    // order (M.elems of the GenesisDelegation map).
    for (String key : genesis.genesisKeys()) {
      bind(key, key);
      delegationSlots.put(key, 0L);
    }
    new java.util.TreeMap<>(genesis.heavyDelegation())
        .forEach(
            (delegator, delegate) -> {
              if (!genesis.genesisKeys().contains(delegator)) {
                note("a genesis delegation certificate of a non-genesis key " + delegator);
              }
              scheduled.add(new Scheduled(0, delegator, delegate));
            });
    activateUpTo(0);
    scheduled.clear();
  }

  private ByronUpdates(ByronUpdates o) {
    this.genesis = o.genesis;
    this.numGenKeys = o.numGenKeys;
    this.adoptedVersion = o.adoptedVersion;
    this.adopted = o.adopted;
    this.candidates = new ArrayList<>(o.candidates);
    this.protocolUpdates = new LinkedHashMap<>(o.protocolUpdates);
    this.confirmed = new HashMap<>(o.confirmed);
    o.votes.forEach((id, keys) -> this.votes.put(id, new HashSet<>(keys)));
    this.endorsements = new HashSet<>(o.endorsements);
    this.registrationSlot = new LinkedHashMap<>(o.registrationSlot);
    this.delegateOf = new HashMap<>(o.delegateOf);
    this.delegatorOf = new HashMap<>(o.delegatorOf);
    this.delegationSlots = new HashMap<>(o.delegationSlots);
    this.scheduled = new ArrayList<>(o.scheduled);
    this.keyEpochs = new HashSet<>(o.keyEpochs);
    this.lastSlot = o.lastSlot;
    this.anomaly = o.anomaly;
    this.history = new ArrayList<>(o.history);
    this.proposalsSeen = o.proposalsSeen;
    this.votesSeen = o.votesSeen;
    this.confirmations = o.confirmations;
    this.events = new ArrayList<>(o.events);
  }

  /** An independent copy of this state (a rollback point). */
  public ByronUpdates copy() {
    return new ByronUpdates(this);
  }

  /** Slots per epoch of this chain ({@code 10k}). */
  public long epochSlots() {
    return genesis.epochSlots();
  }

  /** The adopted parameters. Meaningful while {@link #anomaly()} is {@code null}. */
  public Params adopted() {
    return adopted;
  }

  /** The adopted protocol version. */
  public ProtocolVersion adoptedVersion() {
    return adoptedVersion;
  }

  /**
   * The update events since genesis, in order, for a report: each protocol update registered (with
   * the followed parameters it names), each confirmation, each candidate, each adoption. At most
   * the first 1000.
   */
  public List<String> events() {
    return List.copyOf(events);
  }

  private void event(long slot, String what) {
    if (events.size() < MAX_EVENTS) {
      events.add("slot " + slot + " (epoch " + slot / genesis.epochSlots() + "): " + what);
    }
  }

  /** Every adoption since genesis, in order. */
  public List<Adoption> history() {
    return List.copyOf(history);
  }

  /**
   * The first rule this state shows the node would refuse a block for, or {@code null}. Once set,
   * the state stops changing and its parameters are not known to be the node's.
   */
  public String anomaly() {
    return anomaly;
  }

  /** Proposals, votes and confirmations seen, for a report line. */
  public String counts() {
    return "proposals="
        + proposalsSeen
        + " votes="
        + votesSeen
        + " confirmed="
        + confirmations
        + " adoptions="
        + history.size();
  }

  /**
   * The chain tick at {@code slot} ({@code applyChainTick}, {@code
   * Byron/API/Validation.hs:107-123}): the epoch transition when {@code slot} is in a later epoch
   * than the last block ({@code epochTransition}, {@code Block/Validation.hs:483-506}; {@code
   * registerEpoch}) and the activation of the delegations scheduled up to {@code slot} ({@code
   * tickDelegation}). Call it for every block, boundary or main, before its transactions are
   * judged; a boundary block then calls {@link #endBoundary}.
   */
  public void tick(long slot) {
    if (anomaly != null) {
      return;
    }
    long epochSlots = genesis.epochSlots();
    long epoch = slot / epochSlots;
    if (epoch > lastSlot / epochSlots) {
      registerEpoch(epoch, Math.multiplyExact(epoch, epochSlots));
    }
    tickDelegation(epoch, slot);
  }

  /** A boundary block's state change: its slot is the last applied ({@code validateBoundary}). */
  public void endBoundary(long slot) {
    if (anomaly == null) {
      lastSlot = slot;
    }
  }

  /**
   * A main block's delegation certificates, update payload and endorsement, after its transactions
   * ({@code updateBody}, {@code Block/Validation.hs:362-447}).
   */
  public void applyBlock(long slot, Signal signal) {
    if (anomaly != null) {
      return;
    }
    long epoch = slot / genesis.epochSlots();
    int threshold = adopted.adoptionThreshold(numGenKeys);
    // The update rules read the delegation map before this block's certificates: those activate
    // 2k slots later (Scheduling.hs activationSlot), so the order does not change the map.
    for (Certificate c : signal.certificates()) {
      scheduleCertificate(epoch, slot, c);
    }
    tickDelegation(epoch, slot);
    if (signal.proposal() != null) {
      registerProposal(slot, signal.proposal());
    }
    for (Vote v : signal.votes()) {
      registerVote(slot, threshold, v);
    }
    registerEndorsement(slot, threshold, signal.version(), signal.issuer());
    lastSlot = slot;
  }

  // ------------------------------------------------------------------ the update rules

  /** {@code registerProposal}, {@code Interface.hs:261-311}; {@code Registration.hs:331-486}. */
  private void registerProposal(long slot, Proposal p) {
    proposalsSeen++;
    if (!delegatorOf.containsKey(p.issuer())) {
      note("InvalidProposer " + p.issuer() + " (proposal " + p.upId() + ")");
      return;
    }
    Params proposed = adopted.apply(p.update());
    boolean protocolChange = !p.version().equals(adoptedVersion) || !proposed.equals(adopted);
    if (protocolChange) {
      for (ProtocolUpdate u : protocolUpdates.values()) {
        if (u.version().equals(p.version())) {
          note("DuplicateProtocolVersion " + p.version() + " (proposal " + p.upId() + ")");
          return;
        }
      }
      if (!canFollow(p.version(), adoptedVersion)) {
        note(
            "InvalidProtocolVersion "
                + p.version()
                + " after "
                + adoptedVersion
                + " (proposal "
                + p.upId()
                + ")");
        return;
      }
      protocolUpdates.put(p.upId(), new ProtocolUpdate(p.version(), proposed));
      event(
          slot,
          "proposal "
              + p.upId()
              + " registers protocol update "
              + p.version()
              + " naming "
              + p.update()
              + " -> "
              + proposed);
    } else {
      event(slot, "proposal " + p.upId() + " registers no protocol update (software only)");
    }
    registrationSlot.put(p.upId(), slot);
  }

  /** {@code pvCanFollow}, {@code Registration.hs:489-497} (the major difference is a Word16). */
  static boolean canFollow(ProtocolVersion next, ProtocolVersion adopted) {
    if (adopted.compareTo(next) >= 0) {
      return false;
    }
    int majorStep = (next.major() - adopted.major()) & 0xFFFF;
    return switch (majorStep) {
      case 0 -> next.minor() == ((adopted.minor() + 1) & 0xFFFF);
      case 1 -> next.minor() == 0;
      default -> false;
    };
  }

  /** {@code registerVoteWithConfirmation}, {@code Voting.hs:127-205}. */
  private void registerVote(long slot, int threshold, Vote v) {
    if (anomaly != null) {
      return;
    }
    votesSeen++;
    if (!registrationSlot.containsKey(v.upId())) {
      note("VotingProposalNotRegistered " + v.upId());
      return;
    }
    String delegator = delegatorOf.get(v.voter());
    if (delegator == null) {
      note("VotingVoterNotDelegate " + v.voter());
      return;
    }
    Set<String> keys = votes.computeIfAbsent(v.upId(), id -> new HashSet<>());
    if (!keys.add(delegator)) {
      note("VotingVoteAlreadyCast " + delegator + " (proposal " + v.upId() + ")");
      return;
    }
    if (keys.size() >= threshold && !confirmed.containsKey(v.upId())) {
      confirmed.put(v.upId(), slot);
      confirmations++;
      event(slot, "proposal " + v.upId() + " confirmed with " + keys.size() + " votes");
    }
  }

  /** {@code registerEndorsement}, {@code Interface.hs:409-480}; {@code Endorsement.hs:149-237}. */
  private void registerEndorsement(
      long slot, int threshold, ProtocolVersion version, String issuer) {
    if (anomaly != null) {
      return;
    }
    String upId = null;
    ProtocolUpdate update = null;
    for (Map.Entry<String, ProtocolUpdate> e : protocolUpdates.entrySet()) {
      if (e.getValue().version().equals(version)) {
        if (upId != null) {
          note("MultipleProposalsForProtocolVersion " + version);
          return;
        }
        upId = e.getKey();
        update = e.getValue();
      }
    }
    Long confirmedAt = upId == null ? null : confirmed.get(upId);
    if (confirmedAt != null && Math.addExact(confirmedAt, 2 * genesis.k()) <= slot) {
      String genesisKey = delegatorOf.get(issuer);
      if (genesisKey != null) {
        endorsements.add(new Endorsement(version, genesisKey));
      }
      long count = endorsements.stream().filter(e -> e.version().equals(version)).count();
      if (count >= threshold
          && (candidates.isEmpty() || candidates.get(0).version().compareTo(version) < 0)) {
        candidates.add(0, new Candidate(slot, version, update.params()));
        event(slot, "version " + version + " is a candidate with " + count + " endorsements");
      }
    }
    // Keep a proposal while its registration is within ppUpdateProposalTTL, or once confirmed.
    long ttl = adopted.updateProposalTtl();
    Set<String> keep = new HashSet<>(confirmed.keySet());
    registrationSlot.forEach(
        (id, at) -> {
          if (slot <= saturatingAdd(at, ttl)) {
            keep.add(id);
          }
        });
    protocolUpdates.keySet().retainAll(keep);
    votes.keySet().retainAll(keep);
    registrationSlot.keySet().retainAll(keep);
    Set<ProtocolVersion> versions = new HashSet<>();
    protocolUpdates.values().forEach(u -> versions.add(u.version()));
    endorsements.removeIf(e -> !versions.contains(e.version()));
  }

  /**
   * {@code registerEpoch}, {@code Interface.hs:488-537}, with {@code tryBumpVersion} ({@code
   * ProtocolVersionBump.hs:41-68}): adopt the newest candidate whose slot is {@code 4k} or more
   * before the epoch's first slot, and clear the proposal state.
   */
  private void registerEpoch(long epoch, long firstSlot) {
    for (Candidate c : candidates) {
      if (Math.addExact(c.slot(), 4 * genesis.k()) <= firstSlot) {
        if (!c.version().equals(adoptedVersion)) {
          adoptedVersion = c.version();
          adopted = c.params();
          history.add(new Adoption(epoch, firstSlot, c.version(), c.params()));
          event(firstSlot, "adopted " + c.version() + " " + c.params());
          candidates.clear();
          protocolUpdates.clear();
          confirmed.clear();
          votes.clear();
          endorsements.clear();
          registrationSlot.clear();
        }
        return;
      }
    }
  }

  // ------------------------------------------------------------------ the delegation rules

  /** {@code scheduleCertificate}, {@code Scheduling.hs:177-238} (signatures not checked). */
  private void scheduleCertificate(long epoch, long slot, Certificate c) {
    if (anomaly != null) {
      return;
    }
    if (!genesis.genesisKeys().contains(c.delegator())) {
      note("NonGenesisDelegator " + c.delegator());
      return;
    }
    if (c.epoch() < epoch || c.epoch() > epoch + 1) {
      note("WrongEpoch " + c.epoch() + " in epoch " + epoch);
      return;
    }
    if (!keyEpochs.add(new KeyEpoch(c.epoch(), c.delegator()))) {
      note("MultipleDelegationsForEpoch " + c.epoch() + " " + c.delegator());
      return;
    }
    long activation = Math.addExact(slot, 2 * genesis.k());
    for (Scheduled s : scheduled) {
      if (s.slot() == activation && s.delegator().equals(c.delegator())) {
        note("MultipleDelegationsForSlot " + slot + " " + c.delegator());
        return;
      }
    }
    scheduled.add(new Scheduled(activation, c.delegator(), c.delegate()));
  }

  /** {@code tickDelegation}, {@code Delegation/Validation/Interface.hs:181-215}. */
  private void tickDelegation(long epoch, long slot) {
    activateUpTo(slot);
    scheduled.removeIf(s -> s.slot() < slot + 1);
    keyEpochs.removeIf(ke -> ke.epoch() < epoch);
  }

  /** {@code activateDelegations} with {@code activateDelegation} ({@code Activation.hs:65-79}). */
  private void activateUpTo(long slot) {
    for (Scheduled s : scheduled) {
      if (s.slot() > slot) {
        continue;
      }
      long previous = delegationSlots.getOrDefault(s.delegator(), 0L);
      if (!delegatorOf.containsKey(s.delegate()) && (previous < s.slot() || s.slot() == 0)) {
        bind(s.delegator(), s.delegate());
        delegationSlots.put(s.delegator(), s.slot());
      }
    }
  }

  /** {@code Bimap.insert}: drop any pair with this delegator or this delegate, then add it. */
  private void bind(String delegator, String delegate) {
    String oldDelegate = delegateOf.remove(delegator);
    if (oldDelegate != null) {
      delegatorOf.remove(oldDelegate);
    }
    String oldDelegator = delegatorOf.remove(delegate);
    if (oldDelegator != null) {
      delegateOf.remove(oldDelegator);
    }
    delegateOf.put(delegator, delegate);
    delegatorOf.put(delegate, delegator);
  }

  /** The genesis key {@code delegate} is the delegate of, or {@code null} ({@code lookupR}). */
  public String delegatorOf(String delegate) {
    return delegatorOf.get(delegate);
  }

  private void note(String why) {
    if (anomaly == null) {
      anomaly = why;
    }
  }

  private static long saturatingAdd(long a, long b) {
    long s = a + b;
    return ((a ^ s) & (b ^ s)) < 0 ? Long.MAX_VALUE : s;
  }
}
