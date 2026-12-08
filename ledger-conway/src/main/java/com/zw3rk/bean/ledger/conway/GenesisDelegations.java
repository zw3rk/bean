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

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.StrictCborReader;
import com.zw3rk.bean.cbor.TxPartGrammar;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * The <b>pre-Conway</b> genesis delegation state: which key signs for each genesis key, and the
 * re-delegations that are waiting to take effect. It is the authority a protocol-parameter update
 * (tx-body key 6, {@link UpdateProposals}) is judged against: a proposal counts only when it is
 * made under a genesis key and the transaction is signed by that key's current delegate.
 *
 * <p><b>Pure and immutable</b>: every rule returns a fresh state or throws, so a journal rolls it
 * back by keeping the old reference, as it does {@link PreConwayUpdateState}, which holds one.
 *
 * <p><b>The Haskell rules</b>, cardano-ledger {@code a8202cd7f3}, and the same lines of {@code
 * cardano-ledger-conway-1.22.1.0} where a second number is given:
 *
 * <ul>
 *   <li><b>State.</b> {@code dsGenDelegs :: Map (KeyHash GenesisRole) GenDelegPair} and {@code
 *       dsFutureGenDelegs :: Map FutureGenDeleg GenDelegPair}; a {@code GenDelegPair} is the
 *       delegate's key hash and its VRF key hash ({@code
 *       libs/cardano-ledger-core/src/Cardano/Ledger/Hashes.hs:232-235, :268-270}; {@code :265-268,
 *       :301-303}), a {@code FutureGenDeleg} the slot it takes effect at and the genesis key
 *       ({@code libs/cardano-ledger-core/src/Cardano/Ledger/State/CertState.hs:100-104}, both). The
 *       first state is the {@code genDelegs} of the Shelley genesis with nothing pending ({@code
 *       eras/shelley/impl/src/Cardano/Ledger/Shelley/API/ByronTranslation.hs:134-135, :178-179},
 *       both; {@code Shelley/Transition.hs:444}, {@code :356}).
 *   <li><b>Who may propose</b> ({@link #requireProposers}). Every key of the proposals is a genesis
 *       key: {@code Map.isSubmapOfBy (\_ _ -> True) pup genDelegs ?! NonGenesisUpdatePPUP} ({@code
 *       eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ppup.hs:163-168}; {@code :166-171}). The
 *       delegate of every proposing genesis key is a required witness: {@code
 *       witsVKeyNeededGenDelegs} is {@code genDelegKeyHash} of {@code Map.intersection genDelegs
 *       pup} ({@code eras/shelley/impl/src/Cardano/Ledger/Shelley/UTxO.hs:188-201}; {@code
 *       :200-213}), and {@code validateNeededWitnesses} wants it among the hashes of the keys that
 *       witness the transaction ({@code Shelley/Rules/Utxow.hs:323, :423-434}; {@code :321,
 *       :421-432}), each witness a signature of the transaction-body hash ({@code
 *       validateVerifiedWits}, {@code :402-418}; {@code :400-416}; {@code verifyWitVKey}, {@code
 *       libs/cardano-ledger-core/src/Cardano/Ledger/State/UTxO.hs:177-181}; {@code :170-174}). The
 *       genesis delegations both rules read are those before the transaction's own certificates
 *       ({@code UtxoEnv slot pp certState}, {@code Shelley/Rules/Ledger.hs:339-352}; {@code
 *       :334-347}). Allegra and Mary use the Shelley rule; Alonzo and Babbage call the same two
 *       checks ({@code eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxow.hs:360-363}; {@code
 *       :363-366}; {@code eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxow.hs:381-384};
 *       {@code :365-368}), and fold the certificates and the update of a transaction only when its
 *       scripts validate ({@code Alonzo/Rules/Ledger.hs:122-132}; {@code :141-151}).
 *   <li><b>Re-delegation</b> ({@link #delegate}). {@code genesis_key_delegation = (5, genesis key,
 *       delegate, vrf)} ({@code Shelley/TxCert.hs:479-483}; {@code :476-480}) is {@code
 *       GenesisDelegTxCert} of {@code DELEG} ({@code Shelley/Rules/Deleg.hs:343-369}; {@code
 *       :308-334}): the genesis key must be one ({@code GenesisKeyNotInMappingDELEG}), no other
 *       genesis key may hold or await that delegate or that VRF key ({@code
 *       DuplicateGenesisDelegateDELEG}, {@code DuplicateGenesisVRFDELEG}), and the pair is stored
 *       under {@code FutureGenDeleg (slot +* stabilityWindow) gkh}. The certificate's required
 *       witness is the genesis key itself ({@code genesisKeyHashWitness}, {@code
 *       Shelley/TxCert.hs:310-311, :597}; {@code :309-310, :593}).
 *   <li><b>Adoption</b> ({@link #adopt}). {@code adoptGenesisDelegs es slot} runs at every tick
 *       ({@code Shelley/Rules/Tick.hs:111-139, :179}; {@code :112-140, :180}): every pending pair
 *       whose slot is at most the slot ticked to leaves the pending set, the one with the greatest
 *       slot of a genesis key replaces that key's delegate.
 * </ul>
 *
 * <p><b>Not modelled.</b> A bootstrap witness is not counted as a signer. Upstream it is, by its
 * address root ({@code keyHashWitnessesTxWits}, {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Core.hs:542-548}; {@code :506-512}); a delegate is
 * named by the hash of its key, which an address root equals only by a hash collision. A witness
 * that does not verify is not a signer here; upstream it fails the whole transaction ({@code
 * InvalidWitnessesUTXOW}), whatever key it is for.
 */
public final class GenesisDelegations {

  private static final HexFormat HEX = HexFormat.of();

  /** Transaction-body map key of the certificates. */
  private static final int CERTIFICATES_KEY = 4;

  /** The certificate tag of {@code genesis_key_delegation}. */
  private static final int GENESIS_DELEGATION_TAG = 5;

  /** The size of a {@code KeyHash}: Blake2b-224. */
  private static final int KEY_HASH_BYTES = 28;

  /** The size of a {@code VRFVerKeyHash}: Blake2b-256. */
  private static final int VRF_HASH_BYTES = 32;

  /** As {@code UpdateProposals}: below decoder version 12 a typed byte string is a definite one. */
  private static final int PRE_CONWAY_DECODER_VERSION = 7;

  /** No genesis key: nothing can propose an update and nothing can be re-delegated. */
  public static final GenesisDelegations NONE = new GenesisDelegations(new TreeMap<>(), List.of());

  /** {@code dsGenDelegs}, by the lowercase hex of the genesis-key hash. */
  private final SortedMap<String, Delegate> current;

  /** {@code dsFutureGenDelegs}, in the order of its key: the slot, then the genesis key. */
  private final List<Pending> pending;

  private GenesisDelegations(SortedMap<String, Delegate> current, List<Pending> pending) {
    this.current = Collections.unmodifiableSortedMap(current);
    this.pending = List.copyOf(pending);
  }

  // ---- model ---------------------------------------------------------------------------------

  /**
   * A {@code GenDelegPair}: the hash of the key that signs for a genesis key and the hash of its
   * VRF key, each as lowercase hex.
   */
  public record Delegate(String keyHash, String vrfHash) {
    public Delegate {
      keyHash = hashHex(keyHash, KEY_HASH_BYTES, "genesis delegate key hash");
      vrfHash = hashHex(vrfHash, VRF_HASH_BYTES, "genesis delegate VRF key hash");
    }
  }

  /**
   * One entry of {@code dsFutureGenDelegs}: from {@code slot} on, {@code delegate} signs for {@code
   * genesisKey}. Ordered as upstream's {@code FutureGenDeleg}: by slot, then by genesis key.
   */
  public record Pending(long slot, String genesisKey, Delegate delegate)
      implements Comparable<Pending> {
    public Pending {
      if (slot < 0) {
        throw new IllegalArgumentException("pending genesis delegation slot is negative: " + slot);
      }
      genesisKey = hashHex(genesisKey, KEY_HASH_BYTES, "genesis key hash");
      Objects.requireNonNull(delegate, "delegate");
    }

    @Override
    public int compareTo(Pending other) {
      int bySlot = Long.compare(slot, other.slot);
      return bySlot != 0 ? bySlot : genesisKey.compareTo(other.genesisKey);
    }
  }

  /** A {@code genesis_key_delegation} certificate: {@code genesisKey} names a new delegate. */
  public record Certificate(String genesisKey, Delegate delegate) {
    public Certificate {
      genesisKey = hashHex(genesisKey, KEY_HASH_BYTES, "genesis key hash");
      Objects.requireNonNull(delegate, "delegate");
    }
  }

  // ---- construction --------------------------------------------------------------------------

  /** The first state: the {@code genDelegs} of a Shelley genesis, nothing pending. */
  public static GenesisDelegations of(Map<String, Delegate> genesis) {
    return restore(genesis, List.of());
  }

  /**
   * An exact state, as a checkpoint holds it.
   *
   * @throws IllegalArgumentException for a genesis key that is no 28-byte hash, and for two pending
   *     entries of one slot and one genesis key
   */
  public static GenesisDelegations restore(Map<String, Delegate> current, List<Pending> pending) {
    Objects.requireNonNull(current, "current");
    Objects.requireNonNull(pending, "pending");
    SortedMap<String, Delegate> delegates = new TreeMap<>();
    current.forEach(
        (genesisKey, delegate) -> {
          String key = hashHex(genesisKey, KEY_HASH_BYTES, "genesis key hash");
          if (delegates.put(key, Objects.requireNonNull(delegate, "delegate")) != null) {
            throw new IllegalArgumentException("genesis key " + key + " is named twice");
          }
        });
    List<Pending> ordered = new ArrayList<>(pending);
    Collections.sort(ordered);
    for (int index = 1; index < ordered.size(); index++) {
      if (ordered.get(index - 1).compareTo(ordered.get(index)) == 0) {
        throw new IllegalArgumentException(
            "two pending genesis delegations of one slot and one genesis key");
      }
    }
    return new GenesisDelegations(delegates, ordered);
  }

  // ---- rules ---------------------------------------------------------------------------------

  /**
   * {@code adoptGenesisDelegs}: the state once the chain has ticked to {@code slot}. Every pending
   * delegation whose slot is at most {@code slot} is adopted; of two for one genesis key the later
   * one stands.
   */
  public GenesisDelegations adopt(long slot) {
    if (pending.isEmpty() || pending.getFirst().slot() > slot) {
      return this;
    }
    SortedMap<String, Delegate> adopted = new TreeMap<>(current);
    List<Pending> later = new ArrayList<>();
    for (Pending entry : pending) { // ascending slot: the last one of a genesis key stands
      if (entry.slot() <= slot) {
        adopted.put(entry.genesisKey(), entry.delegate());
      } else {
        later.add(entry);
      }
    }
    return new GenesisDelegations(adopted, later);
  }

  /**
   * Fold one {@code genesis_key_delegation} certificate of a transaction in a block at {@code
   * slot}: the {@code GenesisDelegTxCert} arm of {@code DELEG} and the witness {@code UTXOW} wants
   * for it. The new delegate takes effect at {@code slot + stabilityWindow}, by {@link #adopt}.
   *
   * @throws IllegalArgumentException if the certificate's key is no genesis key, if another genesis
   *     key holds or awaits its delegate or its VRF key, or if the genesis key did not sign the
   *     transaction. Upstream each fails the transaction, and with it the block.
   */
  public GenesisDelegations delegate(
      Certificate certificate, Witnesses witnesses, long slot, long stabilityWindow) {
    String genesisKey = certificate.genesisKey();
    Delegate delegate = certificate.delegate();
    if (!current.containsKey(genesisKey)) {
      throw new IllegalArgumentException(
          "genesis delegation certificate names " + genesisKey + ", which is no genesis key");
    }
    current.forEach(
        (otherKey, held) -> {
          if (!otherKey.equals(genesisKey)) {
            requireDistinct(delegate, held, genesisKey, otherKey, "holds");
          }
        });
    for (Pending entry : pending) {
      if (!entry.genesisKey().equals(genesisKey)) {
        requireDistinct(delegate, entry.delegate(), genesisKey, entry.genesisKey(), "awaits");
      }
    }
    witnesses.require(genesisKey, "the genesis key of a genesis delegation certificate");

    Pending added = new Pending(Math.addExact(slot, stabilityWindow), genesisKey, delegate);
    List<Pending> next = new ArrayList<>();
    for (Pending entry : pending) {
      if (entry.compareTo(added) != 0) { // Map.insert: a later certificate of the slot replaces
        next.add(entry);
      }
    }
    next.add(added);
    Collections.sort(next);
    return new GenesisDelegations(new TreeMap<>(current), next);
  }

  private static void requireDistinct(
      Delegate proposed, Delegate other, String genesisKey, String otherKey, String how) {
    if (proposed.keyHash().equals(other.keyHash())) {
      throw new IllegalArgumentException(
          "genesis key "
              + genesisKey
              + " delegates to "
              + proposed.keyHash()
              + ", the delegate genesis key "
              + otherKey
              + " "
              + how);
    }
    if (proposed.vrfHash().equals(other.vrfHash())) {
      throw new IllegalArgumentException(
          "genesis key "
              + genesisKey
              + " delegates with the VRF key "
              + proposed.vrfHash()
              + ", which genesis key "
              + otherKey
              + " "
              + how);
    }
  }

  /**
   * The authority of a protocol-parameter update: every proposer is a genesis key and the delegate
   * of every proposer signed the transaction.
   *
   * @param proposers the keys of the update's proposals, as lowercase hex
   * @throws IllegalArgumentException if a proposer is no genesis key, if no witness set was
   *     supplied for the transaction, or if a proposer's delegate did not sign it. Upstream each
   *     fails the transaction, and with it the block.
   */
  public void requireProposers(Set<String> proposers, Witnesses witnesses) {
    for (String proposer : proposers) {
      if (!current.containsKey(proposer)) {
        throw new IllegalArgumentException(
            "pre-Conway update is proposed by "
                + proposer
                + ", which is no genesis key (the genesis keys are "
                + current.keySet()
                + ")");
      }
    }
    for (String proposer : proposers) {
      witnesses.require(
          current.get(proposer).keyHash(), "the delegate of proposing genesis key " + proposer);
    }
  }

  // ---- witnesses -----------------------------------------------------------------------------

  /**
   * The keys that signed one transaction: its vkey witnesses, each judged by its signature over the
   * transaction id. A witness is verified when a rule asks for its key, with the repository's
   * Ed25519 verifier.
   */
  public static final class Witnesses {

    private static final Witnesses NOT_SUPPLIED = new Witnesses(null, Map.of());

    /** The transaction id the witnesses sign; {@code null} when no witness set was supplied. */
    private final byte[] transactionId;

    /** The vkey witnesses by the lowercase hex of the Blake2b-224 hash of their key. */
    private final Map<String, List<WitnessSet.VkeyWitness>> byKeyHash;

    private Witnesses(byte[] transactionId, Map<String, List<WitnessSet.VkeyWitness>> byKeyHash) {
      this.transactionId = transactionId;
      this.byKeyHash = byKeyHash;
    }

    /**
     * The witnesses of a transaction whose witness set the caller did not supply. Nothing is signed
     * by them: a rule that needs a signature refuses the transaction and says why.
     */
    public static Witnesses notSupplied() {
      return NOT_SUPPLIED;
    }

    /**
     * The vkey witnesses of {@code witnessSetCbor}, the {@code transaction_witness_set} of the
     * transaction whose id (the Blake2b-256 of its body) is {@code transactionId}.
     *
     * @param protocolMajor the protocol major of the block, for the witness-set decoder
     * @throws RuntimeException if the witness set does not decode
     */
    public static Witnesses of(byte[] transactionId, byte[] witnessSetCbor, int protocolMajor) {
      Objects.requireNonNull(transactionId, "transactionId");
      Objects.requireNonNull(witnessSetCbor, "witnessSetCbor");
      if (transactionId.length != 32) {
        throw new IllegalArgumentException("transaction id must be 32 bytes");
      }
      Map<String, List<WitnessSet.VkeyWitness>> byKeyHash = new HashMap<>();
      for (WitnessSet.VkeyWitness witness :
          ConwayTx.decodeWitnessSet(witnessSetCbor, protocolMajor).vkeyWitnesses()) {
        byKeyHash
            .computeIfAbsent(
                HEX.formatHex(Blake2b.hash224(witness.vkey())), key -> new ArrayList<>())
            .add(witness);
      }
      return new Witnesses(transactionId.clone(), byKeyHash);
    }

    /** Whether a witness set was supplied for the transaction. */
    public boolean supplied() {
      return transactionId != null;
    }

    /** Whether a witness of the key with this hash holds a signature that verifies. */
    public boolean signedBy(String keyHash) {
      for (WitnessSet.VkeyWitness witness : byKeyHash.getOrDefault(keyHash, List.of())) {
        if (Ed25519.verify(witness.vkey(), transactionId, witness.signature())) {
          return true;
        }
      }
      return false;
    }

    /** Refuse the transaction unless the key with this hash signed it. */
    private void require(String keyHash, String who) {
      if (!supplied()) {
        throw new IllegalArgumentException(
            "no witness set was supplied for a pre-Conway transaction that needs the signature of "
                + who
                + " ("
                + keyHash
                + "); supply the transaction witness sets of the block");
      }
      if (!signedBy(keyHash)) {
        throw new IllegalArgumentException(
            "the transaction is not signed by "
                + who
                + " ("
                + keyHash
                + "): "
                + (byKeyHash.containsKey(keyHash)
                    ? "its witness does not verify over the transaction id"
                    : "the witness set holds no witness of that key"));
      }
    }
  }

  // ---- decoder -------------------------------------------------------------------------------

  /**
   * The {@code genesis_key_delegation} certificates of a raw pre-Conway {@code transaction_body},
   * in body order; every other certificate and every other body key is skipped. A focused read, as
   * {@link UpdateProposals#fromTxBody}: the body wire is not modified.
   *
   * <p>The certificate is {@code decodeRecordSum "ShelleyTxCert"} with {@code 5 -> … pure (4, …)}:
   * a list of four in either length form, whose three fields are a 28-byte genesis-key hash, a
   * 28-byte delegate-key hash and a 32-byte VRF-key hash, each a definite byte string of its size.
   * Anything else fails the decode of the transaction, so it is refused here.
   */
  public static List<Certificate> certificatesOf(byte[] rawTxBody) {
    CborReader r =
        new CborReader(
            MemorySegment.ofArray(TxPartGrammar.normalize(rawTxBody, TxPartGrammar.Part.BODY)));
    List<Certificate> certificates = new ArrayList<>();
    long n = r.readMapHeader();
    boolean indefinite = n < 0;
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
      long key = r.readUInt();
      if (key != CERTIFICATES_KEY) {
        r.skipValue();
        continue;
      }
      if (r.peekMajorType() == 6) {
        r.readTag(); // the optional set tag, as StakeDelegationCerts tolerates it
      }
      StrictCborReader.forEachItem(r, () -> readCertificate(r, certificates));
    }
    return List.copyOf(certificates);
  }

  /**
   * Decode the {@code certificates} value (tx body key 4) from its already-cut raw value bytes —
   * the same value {@link #certificatesOf} hands to the certificate loop, read the same way. The
   * single-pass body decoder cuts key 4 once per body and decodes the genesis delegations through
   * here, so they are decoded exactly once and exactly as {@link #certificatesOf} decodes them.
   *
   * @param rawCertificatesValue the body's exact key-4 value bytes
   */
  public static List<Certificate> certificatesFromValue(byte[] rawCertificatesValue) {
    CborReader r =
        new CborReader(
            MemorySegment.ofArray(Objects.requireNonNull(rawCertificatesValue, "rawValue")));
    List<Certificate> certificates = new ArrayList<>();
    if (r.peekMajorType() == 6) {
      r.readTag(); // the optional set tag, as StakeDelegationCerts tolerates it
    }
    StrictCborReader.forEachItem(r, () -> readCertificate(r, certificates));
    return List.copyOf(certificates);
  }

  private static void readCertificate(CborReader r, List<Certificate> certificates) {
    long length = r.readArrayHeader(); // [tag, ...fields]
    long tag = r.readUInt();
    if (tag != GENESIS_DELEGATION_TAG) {
      RecordFraming.skipRest(r, length, 1);
      return;
    }
    if (length >= 0 && length != 4) {
      throw new CborException(
          "genesis_key_delegation is a list of " + length + "; expected 4 elements");
    }
    StrictCborReader strict = new StrictCborReader(r);
    String genesisKey =
        HEX.formatHex(
            strict.readFixedBytes(KEY_HASH_BYTES, PRE_CONWAY_DECODER_VERSION, "genesis key hash"));
    String delegate =
        HEX.formatHex(
            strict.readFixedBytes(
                KEY_HASH_BYTES, PRE_CONWAY_DECODER_VERSION, "genesis delegate key hash"));
    String vrf =
        HEX.formatHex(
            strict.readFixedBytes(
                VRF_HASH_BYTES, PRE_CONWAY_DECODER_VERSION, "genesis delegate VRF key hash"));
    if (length < 0 && !r.tryReadBreak()) {
      throw new CborException("genesis_key_delegation carries excess terms");
    }
    certificates.add(new Certificate(genesisKey, new Delegate(delegate, vrf)));
  }

  // ---- accessors -----------------------------------------------------------------------------

  /** {@code dsGenDelegs}: each genesis key's delegate, by lowercase-hex key hash (unmodifiable). */
  public SortedMap<String, Delegate> current() {
    return current;
  }

  /** {@code dsFutureGenDelegs}, ordered by slot and then by genesis key (unmodifiable). */
  public List<Pending> pending() {
    return pending;
  }

  /** A hash as lowercase hex, of exactly {@code bytes} bytes. */
  private static String hashHex(String value, int bytes, String what) {
    Objects.requireNonNull(value, what);
    byte[] decoded;
    try {
      decoded = HEX.parseHex(value);
    } catch (IllegalArgumentException notHex) {
      throw new IllegalArgumentException(what + " is not hexadecimal: " + value, notHex);
    }
    if (decoded.length != bytes) {
      throw new IllegalArgumentException(
          what + " must be " + bytes + " bytes, got " + decoded.length + ": " + value);
    }
    return HEX.formatHex(decoded);
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof GenesisDelegations other
        && current.equals(other.current)
        && pending.equals(other.pending);
  }

  @Override
  public int hashCode() {
    return Objects.hash(current, pending);
  }

  @Override
  public String toString() {
    return "GenesisDelegations{current=" + current + ", pending=" + pending + '}';
  }
}
