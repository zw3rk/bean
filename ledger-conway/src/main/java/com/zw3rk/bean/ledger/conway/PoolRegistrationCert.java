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
import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * The <b>encoder</b> for a {@code pool_registration} certificate — the mirror of the {@code case 3}
 * decode in {@link StakeDelegationCerts#decodeCertificates}, including the optional Leios {@code
 * leios_key} that {@link PoolParameters#readOptionalLeiosKey} reads.
 *
 * <pre>
 *   pool_registration_cert = (3, pool_params)
 *   pool_params = (   operator       : pool_keyhash        ; 28 bytes
 *                 ,   vrf_keyhash    : vrf_keyhash         ; 32 bytes
 *                 , ? leios_key      : leios_key/ nil      ; OPTIONAL, pv ≥ 12
 *                 ,   pledge         : coin
 *                 ,   cost           : coin
 *                 ,   margin         : unit_interval       ; #6.30([num, den])
 *                 ,   reward_account : reward_account      ; 29 bytes
 *                 ,   pool_owners    : set&lt;addr_keyhash&gt;   ; #6.258([* bytes28])
 *                 ,   relays         : [* relay]
 *                 ,   pool_metadata  : pool_metadata/ nil
 *                 )
 *   leios_key = [leios_pubkey : bytes .size 96, leios_possessionproof : bytes .size 48]
 *   (W42; from W49 on, cardano-ledger #6290 widens both to bytes .size 192 and .size 96)
 * </pre>
 *
 * The flattened certificate array is therefore <b>10</b> elements, or <b>11</b> when a Leios key is
 * carried. Wire reference: {@code lode/research/leios/w30-delta.md}; upstream {@code
 * withStakePoolParamsFlatEncoding} in {@code cardano-ledger-core}'s {@code
 * Cardano.Ledger.State.StakePool}.
 *
 * <h2>The key is strictly opt-in</h2>
 *
 * The 10-argument constructor takes <em>no</em> Leios argument at all and emits the pre-w30
 * 10-element form byte-for-byte: no slot, no {@code nil} placeholder (upstream's encoder omits the
 * slot entirely — {@code nil} is accepted by its decoder but never emitted, so writing one would
 * make bean's registration differ from every other node's). A key is attached explicitly, and only
 * explicitly, with {@link #withLeiosKey} / {@link #withRawLeiosKey}.
 *
 * <h2>Verbatim sub-CBOR for the variable-shape fields</h2>
 *
 * {@code relays}, {@code pool_metadata} and {@code leios_key} are carried as the exact bytes that
 * go on the wire, for the same reason {@link PoolParameters} captures them on the way in: bean's
 * normalised {@link Relay} model is lossy, and re-encoding it would not reproduce a registration
 * read off-chain.
 *
 * <p><b>What {@link #from(StakeDelegationCerts.PoolRegistration, int)} guarantees, exactly.</b> It
 * re-encodes a decoded registration byte-identically <em>when that registration's {@code
 * pool_owners} is canonical</em> — {@code 258}-tagged, definite-length, in unsigned byte order, no
 * duplicates. That is what upstream's {@code encodeSet} emits at encoding version ≥ 9, so it is the
 * shape of every Conway-era registration.
 *
 * <p>{@code pool_owners} is deliberately <b>not</b> captured verbatim like the three fields above,
 * and the difference is not an oversight. Those three are captured because bean's <em>model</em> of
 * them is lossy. {@code pool_owners} is fully modelled by {@link Credential}, and this class
 * encodes a certificate bean is about to <b>submit</b>: {@link #writeOwnerSet} therefore emits the
 * canonical form every other node emits. bean's decoder is more tolerant on purpose — legacy
 * untagged arrays must still decode ({@code lode/research/cbor-cddl/cbor-notes.md}) — so a
 * pre-Conway registration with an untagged or unsorted owner set decodes fine and is re-emitted
 * <em>canonically</em>, which changes the bytes (the {@code 258} tag adds 3, an unsorted set is
 * reordered). Round-tripping such a set verbatim into a new transaction would make bean the only
 * node encoding a shape Conway's {@code encodeSet} does not. Both directions are pinned by {@code
 * PoolRegistrationCertEncodeTest.aCanonicalOwnerSetReEncodesByteIdentically} and {@code
 * …aNonCanonicalOwnerSetIsNormalisedNotPreserved}.
 *
 * <p><b>Encode boundary.</b> Every field a caller supplies is checked here against its CDDL type,
 * because a certificate is an irreversible on-chain write: hash widths, the reward-account network
 * nibble, {@code coin} non-negativity, {@code margin} as a real {@code unit_interval} ({@code 0 <=
 * num <= den} — {@link Ratio} alone permits a negative numerator, which {@code writeTo} would emit
 * as CBOR major type 1), and {@code pool_owners} as a real <em>set</em> (no duplicate key hash;
 * {@link #writeOwnerSet} sorts but cannot deduplicate).
 *
 * <p>Any {@code leios_key} this record carries has been validated against the generation's key form
 * by the same {@link PoolParameters} validator the decoder uses — so the 96-byte CIP-0164 {@code
 * mu1 ‖ mu2} proof ({@code BlsVote.makeLeiosPop}) can never be written into a registration.
 * Registering that form would leave the pool seated but <b>keyless</b> upstream: it would look
 * registered and never cast a verifiable vote, with no error anywhere.
 *
 * @param poolId {@code operator} — the 28-byte cold-key hash
 * @param vrfKeyHash the 32-byte VRF key hash
 * @param leiosKey the verbatim key slot, or empty for no key
 * @param pledge {@code pledge} in lovelace
 * @param cost the fixed {@code cost} in lovelace
 * @param margin the operator's cut, a unit interval
 * @param rewardAccount the credential the leader reward is paid to
 * @param networkId the reward account header's low nibble (0 testnet, 1 mainnet)
 * @param owners {@code pool_owners}; emitted as a {@code 258}-tagged set in unsigned byte order
 * @param relays the verbatim {@code [* relay]} CBOR
 * @param metadata the verbatim {@code [url, hash]} CBOR, or empty for {@code nil}
 */
public record PoolRegistrationCert(
    byte[] poolId,
    byte[] vrfKeyHash,
    Optional<byte[]> leiosKey,
    long pledge,
    long cost,
    Ratio margin,
    Credential rewardAccount,
    int networkId,
    List<Credential> owners,
    byte[] relays,
    Optional<byte[]> metadata) {

  /** The {@code pool_registration} certificate discriminant. */
  private static final int CERT_TAG = 3;

  /** {@code pool_keyhash} / {@code addr_keyhash} width. */
  private static final int KEY_HASH_SIZE = 28;

  /** {@code vrf_keyhash} width. */
  private static final int VRF_KEY_HASH_SIZE = 32;

  private static final Comparator<byte[]> UNSIGNED_BYTES = Arrays::compareUnsigned;

  public PoolRegistrationCert {
    Objects.requireNonNull(poolId, "poolId");
    Objects.requireNonNull(vrfKeyHash, "vrfKeyHash");
    Objects.requireNonNull(leiosKey, "leiosKey");
    Objects.requireNonNull(margin, "margin");
    Objects.requireNonNull(rewardAccount, "rewardAccount");
    Objects.requireNonNull(owners, "owners");
    Objects.requireNonNull(relays, "relays");
    Objects.requireNonNull(metadata, "metadata");
    if (poolId.length != KEY_HASH_SIZE) {
      throw new IllegalArgumentException(
          "operator must be " + KEY_HASH_SIZE + " bytes but found " + poolId.length);
    }
    if (vrfKeyHash.length != VRF_KEY_HASH_SIZE) {
      throw new IllegalArgumentException(
          "vrf_keyhash must be " + VRF_KEY_HASH_SIZE + " bytes but found " + vrfKeyHash.length);
    }
    if (pledge < 0 || cost < 0) {
      throw new IllegalArgumentException("pledge and cost are coin (non-negative)");
    }
    // margin is a unit_interval — #6.30([uint, uint]) with 0 <= num <= den. Ratio normalises the
    // denominator positive and reduces by gcd but permits a NEGATIVE numerator, and writeTo emits
    // both with writeInteger, which encodes a negative as CBOR major type 1. That is not a
    // unit_interval: the cert would be structurally wrong on the wire (upstream reads both terms
    // with a uint decoder). num > den is equally malformed — an operator cut above 100%.
    if (margin.numerator().signum() < 0) {
      throw new IllegalArgumentException(
          "margin is a unit_interval: the numerator must be non-negative but found "
              + margin.numerator());
    }
    if (margin.numerator().compareTo(margin.denominator()) > 0) {
      throw new IllegalArgumentException(
          "margin is a unit_interval: numerator must not exceed denominator but found "
              + margin.numerator()
              + "/"
              + margin.denominator());
    }
    if ((networkId & ~0x0f) != 0) {
      throw new IllegalArgumentException(
          "network id must fit the header's low nibble: " + networkId);
    }
    if (rewardAccount.hash().length != KEY_HASH_SIZE) {
      throw new IllegalArgumentException(
          "reward_account credential must be " + KEY_HASH_SIZE + " bytes");
    }
    // pool_owners is a SET. writeOwnerSet sorts but does not deduplicate, so a repeated owner would
    // be emitted as a 258-tagged "set" containing the same key hash twice — which upstream's
    // decodeSet rejects as a duplicate, and which silently misstates who pledges.
    java.util.SortedSet<byte[]> distinctOwners = new java.util.TreeSet<>(UNSIGNED_BYTES);
    for (Credential owner : owners) {
      if (owner.isScript()) {
        throw new IllegalArgumentException(
            "pool_owners is set<addr_keyhash>: script owners cannot register");
      }
      if (owner.hash().length != KEY_HASH_SIZE) {
        throw new IllegalArgumentException("pool owner must be " + KEY_HASH_SIZE + " bytes");
      }
      if (!distinctOwners.add(owner.hash())) {
        throw new IllegalArgumentException(
            "pool_owners is a set: duplicate owner key hash cannot be registered");
      }
    }
    if (relays.length == 0 || (relays[0] & 0xE0) != 0x80) {
      throw new IllegalArgumentException("relays must be a CBOR array (major type 4)");
    }
    // The encode boundary: one validator, shared with the decoder, so a registration can only ever
    // carry upstream's slot shape for the active generation ([bstr96, bstr48] below W49,
    // [bstr192, bstr96] at W49).
    leiosKey.ifPresent(PoolParameters::requireWellFormedLeiosKeyForActiveGeneration);
    poolId = poolId.clone();
    vrfKeyHash = vrfKeyHash.clone();
    leiosKey = leiosKey.map(byte[]::clone);
    owners = List.copyOf(owners);
    relays = relays.clone();
    metadata = metadata.map(byte[]::clone);
  }

  /**
   * A registration with <b>no</b> Leios key — the pre-w30 10-element form. There is deliberately no
   * BLS parameter here: a caller that does not ask for a key cannot accidentally emit one.
   */
  public PoolRegistrationCert(
      byte[] poolId,
      byte[] vrfKeyHash,
      long pledge,
      long cost,
      Ratio margin,
      Credential rewardAccount,
      int networkId,
      List<Credential> owners,
      byte[] relays,
      Optional<byte[]> metadata) {
    this(
        poolId,
        vrfKeyHash,
        Optional.empty(),
        pledge,
        cost,
        margin,
        rewardAccount,
        networkId,
        owners,
        relays,
        metadata);
  }

  /**
   * The same registration carrying the Leios key {@code (leiosPubKey, leiosPossessionProof)}.
   *
   * <p>{@code leiosPossessionProof} must be the <b>48-byte</b> cardano-base {@code
   * createPossessionProofDSIGN} proof ({@code BlsVote.possessionProof}); see {@link
   * PoolParameters#encodeLeiosKey}, which rejects the 96-byte CIP-0164 form outright.
   *
   * <p><b>The proof is not verified here</b> — this module cannot verify it (see {@link
   * PoolParameters#encodeLeiosKey}). A well-sized wrong-scheme proof registers cleanly and leaves
   * the pool seated and permanently mute. Assemble a real registration through {@code
   * LeiosOperatorBlsKey.verifiedRegistrationSlot} (node-app) and attach it with {@link
   * #withRawLeiosKey}; reach for this overload only with a pair already known good.
   */
  public PoolRegistrationCert withLeiosKey(byte[] leiosPubKey, byte[] leiosPossessionProof) {
    return withRawLeiosKey(
        Optional.of(PoolParameters.encodeLeiosKey(leiosPubKey, leiosPossessionProof)));
  }

  /**
   * The same registration carrying the W49 {@code bls_key} {@code (blsPubKey192,
   * blsPossessionProof96)} — the uncompressed key and proof (cardano-ledger <a
   * href="https://github.com/IntersectMBO/cardano-ledger/pull/6290">#6290</a>). Use on a W49
   * network; on a W42 one use {@link #withLeiosKey}.
   *
   * <p><b>The proof is not verified here</b> — same layering as {@link #withLeiosKey} (see {@link
   * PoolParameters#encodeBlsKeyW49}). Assemble a real W49 registration through {@code
   * LeiosOperatorBlsKey.verifiedBlsSlotW49} (node-app) and attach it with {@link #withRawLeiosKey}.
   */
  public PoolRegistrationCert withBlsKeyW49(byte[] blsPubKey, byte[] blsPossessionProof) {
    return withRawLeiosKey(
        Optional.of(PoolParameters.encodeBlsKeyW49(blsPubKey, blsPossessionProof)));
  }

  /**
   * The key of {@link #leiosKey}, split into its two halves, or empty when the registration carries
   * none. The slot was validated in the active generation's shape when it was captured or built
   * ({@link PoolParameters#requireWellFormedLeiosKeyForActiveGeneration}); this reads it again with
   * the same gate — {@code [bstr96, bstr48]} below W49, {@code [bstr192, bstr96]} at W49
   * (cardano-ledger <a href="https://github.com/IntersectMBO/cardano-ledger/pull/6290">#6290</a>).
   * The same split {@link PoolParameters#blsKey()} reads off the ledger state.
   */
  public Optional<PoolParameters.BlsKey> blsKey() {
    if (leiosKey.isEmpty()) {
      return Optional.empty();
    }
    byte[] raw = leiosKey.get();
    PoolParameters.requireWellFormedLeiosKeyForActiveGeneration(raw);
    CborReader r = new CborReader(MemorySegment.ofArray(raw));
    r.readArrayHeader();
    byte[] publicKey = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
    byte[] possessionProof = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
    return Optional.of(new PoolParameters.BlsKey(publicKey, possessionProof));
  }

  /**
   * The same registration carrying an already-encoded {@code leios_key} slot — the verbatim bytes
   * {@link PoolParameters#rawLeiosKey()} captured off-chain, so a registration read from the chain
   * re-encodes byte-identically. Empty removes the key.
   */
  public PoolRegistrationCert withRawLeiosKey(Optional<byte[]> rawLeiosKey) {
    return new PoolRegistrationCert(
        poolId,
        vrfKeyHash,
        rawLeiosKey,
        pledge,
        cost,
        margin,
        rewardAccount,
        networkId,
        owners,
        relays,
        metadata);
  }

  /**
   * Rebuild the certificate for a registration bean decoded off-chain, so it can be re-emitted
   * byte-identically (the verbatim {@code relays} / {@code pool_metadata} / {@code leios_key} the
   * decoder captured are carried straight through).
   *
   * @param networkId the reward-account header nibble, which the decoder discards when it narrows
   *     the 29-byte address to a {@link Credential}
   */
  public static PoolRegistrationCert from(
      StakeDelegationCerts.PoolRegistration registration, int networkId) {
    PoolParameters p = registration.params();
    return new PoolRegistrationCert(
        registration.poolId(),
        registration.vrfKeyHash(),
        p.rawLeiosKey(),
        p.pledge(),
        p.cost(),
        p.margin(),
        p.rewardAccount(),
        networkId,
        p.owners(),
        p.rawRelays()
            .orElseThrow(
                () ->
                    new IllegalArgumentException(
                        "cannot re-encode a registration with no captured relays CBOR")),
        // The decoder captures the metadata field verbatim, including an explicit `nil`; normalise
        // that back to "absent" so the record models one state per ledger state. Both re-emit 0xF6.
        p.rawMetadata().filter(m -> m.length != 1 || m[0] != (byte) 0xF6));
  }

  /** The certificate's CBOR, ready to drop into a transaction body's {@code certificates} array. */
  public byte[] encode() {
    CborWriter w = new CborWriter();
    writeTo(w);
    return w.toByteArray();
  }

  /** Append this certificate to {@code w} (for a caller assembling the whole array in one pass). */
  public void writeTo(CborWriter w) {
    w.writeArrayHeader(leiosKey.isPresent() ? 11 : 10);
    w.writeUInt(CERT_TAG);
    w.writeBytes(poolId).writeBytes(vrfKeyHash);
    // The optional slot sits between vrf_keyhash and pledge — the position the decoder peeks.
    leiosKey.ifPresent(w::writeEncoded);
    w.writeUInt(pledge).writeUInt(cost);
    w.writeTag(30)
        .writeArrayHeader(2)
        .writeInteger(margin.numerator())
        .writeInteger(margin.denominator());
    w.writeBytes(rewardAccountBytes());
    writeOwnerSet(w);
    w.writeEncoded(relays);
    if (metadata.isPresent()) {
      w.writeEncoded(metadata.get());
    } else {
      w.writeNull();
    }
  }

  /**
   * The 29-byte {@code reward_account}: a header byte {@code 0b111?_nnnn} — bits 7..5 fixed {@code
   * 111}, bit 4 the credential kind (0 key / 1 script), bits 3..0 the network id — followed by the
   * 28-byte staking credential hash. The inverse of {@code StakeDelegationCerts.readRewardAccount}.
   */
  private byte[] rewardAccountBytes() {
    byte[] hash = rewardAccount.hash();
    byte[] out = new byte[1 + hash.length];
    out[0] = (byte) (0xE0 | (rewardAccount.isScript() ? 0x10 : 0x00) | networkId);
    System.arraycopy(hash, 0, out, 1, hash.length);
    return out;
  }

  /**
   * {@code pool_owners = set<addr_keyhash>} as a {@code 258}-tagged array in unsigned lexicographic
   * order — upstream's {@code encodeSet}, and the order a {@code Set KeyHash} serialises in. The
   * array is definite up to 23 owners and indefinite above ({@code variableListLenEncoding},
   * cardano-ledger {@code a8202cd7f3} {@code Encoder.hs:479-490}; {@code encCBOR (sppOwners
   * poolParams)}, {@code State/StakePool.hs:686}) (HC84).
   *
   * <p>This <b>normalises</b>: it always writes the tag and always sorts, whatever shape the owners
   * arrived in. So it re-encodes a registration read off-chain byte-identically only when that
   * registration was itself canonical — true for every Conway-era one, not for a pre-Conway
   * untagged or unsorted set. See the class doc for why normalising is the right choice for a
   * certificate being submitted, and {@code
   * PoolRegistrationCertEncodeTest.aNonCanonicalOwnerSetIsNormalisedNotPreserved} for the pinned
   * boundary. Duplicates cannot reach here — the compact constructor refuses them.
   */
  private void writeOwnerSet(CborWriter w) {
    List<byte[]> hashes = new ArrayList<>(owners.size());
    for (Credential c : owners) {
      hashes.add(c.hash());
    }
    hashes.sort(UNSIGNED_BYTES);
    boolean indefinite = hashes.size() > 23;
    w.writeTag(258);
    if (indefinite) {
      w.beginIndefiniteArray();
    } else {
      w.writeArrayHeader(hashes.size());
    }
    for (byte[] h : hashes) {
      w.writeBytes(h);
    }
    if (indefinite) {
      w.writeBreak();
    }
  }

  /** WARNING: returns the internal array by reference; do not mutate. */
  @Override
  public byte[] poolId() {
    return poolId;
  }

  /** WARNING: returns the internal array by reference; do not mutate. */
  @Override
  public byte[] vrfKeyHash() {
    return vrfKeyHash;
  }

  /** WARNING: returns the internal array by reference; do not mutate. */
  @Override
  public byte[] relays() {
    return relays;
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof PoolRegistrationCert c
        && pledge == c.pledge
        && cost == c.cost
        && networkId == c.networkId
        && Arrays.equals(poolId, c.poolId)
        && Arrays.equals(vrfKeyHash, c.vrfKeyHash)
        && Arrays.equals(leiosKey.orElse(null), c.leiosKey.orElse(null))
        && margin.equals(c.margin)
        && rewardAccount.equals(c.rewardAccount)
        && owners.equals(c.owners)
        && Arrays.equals(relays, c.relays)
        && Arrays.equals(metadata.orElse(null), c.metadata.orElse(null));
  }

  @Override
  public int hashCode() {
    int h = Long.hashCode(pledge);
    h = 31 * h + Long.hashCode(cost);
    h = 31 * h + networkId;
    h = 31 * h + Arrays.hashCode(poolId);
    h = 31 * h + Arrays.hashCode(vrfKeyHash);
    h = 31 * h + Arrays.hashCode(leiosKey.orElse(null));
    h = 31 * h + margin.hashCode();
    h = 31 * h + rewardAccount.hashCode();
    h = 31 * h + owners.hashCode();
    h = 31 * h + Arrays.hashCode(relays);
    return 31 * h + Arrays.hashCode(metadata.orElse(null));
  }
}
