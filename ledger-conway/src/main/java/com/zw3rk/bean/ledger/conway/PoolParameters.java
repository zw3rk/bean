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
import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.List;
import java.util.Optional;

/**
 * A stake pool's registration parameters: the operator's {@code pledge} and fixed {@code cost}, the
 * {@code margin} (operator's cut), the {@code rewardAccount} credential its leader reward is paid
 * to, the {@code owners} (key credentials whose stake counts toward the pledge), and the {@code
 * relays} where its node can be reached. The first five feed the reward calculation; {@code relays}
 * feeds P2P ledger-peer discovery.
 *
 * <p>From a live pool-registration cert ({@link StakeDelegationCerts}) all fields including relays
 * are populated. The bootstrap snapshot's reward-state row ({@link
 * SnapshotLoader#loadPoolParameters}) carries no relays — those pools get an empty relay list until
 * they re-register on-chain (or until a registered-pool-params snapshot decode is added); the 5-arg
 * constructor is used there.
 *
 * <p><b>Byte-exact re-emission ({@code rawRelays}/{@code rawMetadata}).</b> For the N2C {@code
 * GetStakePoolParams}/{@code GetPoolState} replies to be <em>byte-identical</em> to a stock
 * cardano-node, the {@code relays} and {@code metadata} fields must re-emit the exact CBOR bytes
 * the pool registered with — not a re-encoding of bean's normalised {@link Relay} model (which
 * splits a dual-stack {@code single_host_addr}, drops a nil-port relay, and carries no metadata at
 * all). So a pool-registration cert (and the bootstrap snapshot's {@code StakePoolState}) captures
 * the verbatim sub-CBOR of the {@code relays} array and the {@code metadata} field ({@code [url,
 * hash] / null}); the codec emits those bytes unchanged. The cardano-ledger {@code EncCBORGroup
 * StakePoolParams} shape ({@code … relays, encodeNullStrictMaybe metadata}) is identical to the
 * {@code pool_registration} cert's wire shape for these two fields, so the captured bytes drop in
 * verbatim. Both are {@link Optional}: a 5-/6-arg constructor (snapshot reward-state row, tests,
 * callers that do not need byte-exactness) leaves them absent and the codec falls back to
 * re-encoding {@link #relays} + a {@code null} metadata.
 *
 * <p>{@code rawLeiosKey} is captured the same way and for the same reason: the Leios {@code
 * prototype-2026w30} ledger added an optional {@code leios_key} to {@code pool_params} at protocol
 * version ≥ 12, and re-emitting the registration bytes keeps the reply byte-exact without bean
 * having to model the key or guess upstream's encoder shape.
 *
 * <p>The {@code rawRelays}/{@code rawMetadata}/{@code rawLeiosKey} accessors return the stored
 * array directly (a reference, not a copy) for the hot re-emit path; callers must not mutate it.
 * The compact constructor defensively copies on the way in.
 */
public record PoolParameters(
    long pledge,
    long cost,
    Ratio margin,
    Credential rewardAccount,
    List<Credential> owners,
    List<Relay> relays,
    Optional<byte[]> rawRelays,
    Optional<byte[]> rawMetadata,
    Optional<byte[]> rawLeiosKey) {

  public PoolParameters {
    owners = List.copyOf(owners);
    relays = List.copyOf(relays);
    // Defensive copy of the verbatim sub-CBOR (a reference into the cert/snapshot buffer
    // otherwise).
    rawRelays = rawRelays == null ? Optional.empty() : rawRelays.map(byte[]::clone);
    rawMetadata = rawMetadata == null ? Optional.empty() : rawMetadata.map(byte[]::clone);
    rawLeiosKey = rawLeiosKey == null ? Optional.empty() : rawLeiosKey.map(byte[]::clone);
  }

  /**
   * The verbatim {@code relays} array CBOR captured at registration, if any. <b>The returned array
   * is the stored reference, not a copy</b> — do not mutate it (the byte-exact re-emit path reads
   * it directly).
   */
  @Override
  public Optional<byte[]> rawRelays() {
    return rawRelays;
  }

  /**
   * The verbatim {@code metadata} field CBOR ({@code [url, hash] / null}) captured at registration,
   * if any. <b>The returned array is the stored reference, not a copy</b> — do not mutate it.
   */
  @Override
  public Optional<byte[]> rawMetadata() {
    return rawMetadata;
  }

  /**
   * The verbatim {@code leios_key} slot CBOR ({@code [bstr96, bstr48]}) captured at registration,
   * if the pool registered one. Empty both when the slot was absent and when it was an explicit
   * {@code nil} — upstream models each as {@code SNothing} and its encoder emits neither. <b>The
   * returned array is the stored reference, not a copy</b> — do not mutate it.
   */
  @Override
  public Optional<byte[]> rawLeiosKey() {
    return rawLeiosKey;
  }

  /**
   * A registered {@code bls_key}: the verification key and the G1 proof of possession in the armed
   * generation's wire sizes — 96-byte compressed G2 + 48-byte proof before W49, 192-byte
   * uncompressed G2 + 96-byte proof on a W49 boot (dijkstra.cddl {@code bls_key}, cardano-ledger
   * #6290). Both accessors return copies.
   */
  public record BlsKey(byte[] publicKey, byte[] possessionProof) {
    public BlsKey {
      publicKey = publicKey.clone();
      possessionProof = possessionProof.clone();
    }

    @Override
    public byte[] publicKey() {
      return publicKey.clone();
    }

    @Override
    public byte[] possessionProof() {
      return possessionProof.clone();
    }
  }

  /**
   * The key of {@link #rawLeiosKey}, split into its two halves, or empty when the pool registered
   * none. The slot was validated in the active generation's shape when it was captured ({@link
   * #readOptionalLeiosKey}, {@link #encodeLeiosKey}, {@link #encodeBlsKeyW49}); this reads it again
   * with the same gate — {@code [bstr96, bstr48]} below W49, {@code [bstr192, bstr96]} at W49.
   */
  public Optional<BlsKey> blsKey() {
    return blsKey(LeiosPrototype.active());
  }

  /**
   * {@link #blsKey()} under an explicit generation — {@code [bstr96, bstr48]} below W49, {@code
   * [bstr192, bstr96]} at W49 — for callers that judge a body under a known generation while the
   * process armed another (or none). The ledger rule reads this so its size gate agrees with its
   * PoP arm.
   */
  public Optional<BlsKey> blsKey(LeiosPrototype generation) {
    if (rawLeiosKey.isEmpty()) {
      return Optional.empty();
    }
    byte[] raw = rawLeiosKey.get();
    requireWellFormedLeiosKey(generation, raw);
    CborReader r = new CborReader(MemorySegment.ofArray(raw));
    r.readArrayHeader();
    byte[] publicKey = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
    byte[] possessionProof = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
    return Optional.of(new BlsKey(publicKey, possessionProof));
  }

  /**
   * Full parameters including relays but <em>without</em> the byte-exact raw sub-CBOR (the codec
   * re-encodes {@link #relays} + a {@code null} metadata). Retained for callers/tests that do not
   * need byte-identical re-emission.
   */
  public PoolParameters(
      long pledge,
      long cost,
      Ratio margin,
      Credential rewardAccount,
      List<Credential> owners,
      List<Relay> relays) {
    this(
        pledge,
        cost,
        margin,
        rewardAccount,
        owners,
        relays,
        Optional.empty(),
        Optional.empty(),
        Optional.empty());
  }

  /** Parameters with no relays (snapshot reward-state rows + reward-only callers). */
  public PoolParameters(
      long pledge, long cost, Ratio margin, Credential rewardAccount, List<Credential> owners) {
    this(pledge, cost, margin, rewardAccount, owners, List.of());
  }

  /**
   * The same reward-relevant parameters with the verbatim {@code relays}/{@code metadata} sub-CBOR
   * attached for byte-exact re-emission — used when folding a pool-registration cert (or seeding a
   * bootstrap {@code StakePoolState}) once the raw bytes are captured.
   */
  public PoolParameters withRawWire(Optional<byte[]> rawRelays, Optional<byte[]> rawMetadata) {
    return new PoolParameters(
        pledge, cost, margin, rewardAccount, owners, relays, rawRelays, rawMetadata, rawLeiosKey);
  }

  /**
   * The same parameters carrying the verbatim {@code leios_key} slot captured at registration (the
   * Leios {@code prototype-2026w30} {@code pool_params} field, protocol version ≥ 12) — so the N2C
   * {@code GetStakePoolParams}/{@code GetPoolState} replies can re-emit it byte-exactly. Pass
   * {@link Optional#empty()} for a pool that registered no key.
   */
  public PoolParameters withLeiosKey(Optional<byte[]> rawLeiosKey) {
    return new PoolParameters(
        pledge, cost, margin, rewardAccount, owners, relays, rawRelays, rawMetadata, rawLeiosKey);
  }

  /**
   * The outcome of reading the optional {@code leios_key} slot: how many CBOR items it consumed (0
   * or 1) and — when the slot held a real key — its verbatim bytes, for byte-exact re-emission.
   *
   * @param consumed items the slot occupied in the enclosing {@code pool_params} array
   * @param rawKey the verbatim {@code [bstr96, bstr48]} CBOR, empty for an absent or {@code nil}
   *     slot (both are upstream's {@code SNothing}). The accessor returns the stored reference.
   */
  record LeiosKeySlot(int consumed, Optional<byte[]> rawKey) {}

  /**
   * Validate and consume the OPTIONAL {@code leios_key} slot of {@code pool_params} if present,
   * capturing its verbatim bytes.
   *
   * <p>The Leios {@code prototype-2026w30} ledger (cardano-ledger {@code fb8d6f8a8}) inserted
   * {@code ? leios_key : leios_key/ nil} between {@code vrf_keyhash} and {@code pledge}, gated on
   * protocol version ≥ 12 (Dijkstra). The flattened {@code pool_registration} cert is therefore 10
   * or 11 elements. Upstream's {@code decodeStakePoolParamsFlat} disambiguates by peeking the token
   * at this position; we do the same:
   *
   * <ul>
   *   <li><b>array</b> (major type 4) ⇒ require exactly {@code [bstr96, bstr48]}, then consume it;
   *   <li><b>null</b> (major type 7) ⇒ the slot is present but empty — consume it. Upstream's
   *       decoder accepts this even though its encoder never emits it;
   *   <li><b>anything else</b> (an unsigned integer ⇒ {@code pledge}) ⇒ the slot is absent; consume
   *       nothing.
   * </ul>
   *
   * <p><b>This reader has no version gate; the walk has it (Q2).</b> Upstream peeks only under
   * {@code ifDecoderVersionAtLeast (natVersion @12)}: below that the token after {@code
   * vrf_keyhash} is the pledge, and an array or a null there fails the certificate ({@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/State/StakePool.hs:694-719} at {@code a8202cd7f3};
   * {@code cardano-ledger-conway-1.22.1.0} has no slot at all, {@code :552-573}). That refusal is
   * made by {@code TxPartGrammar}'s certificate walk, which runs at the decoder version of every
   * wire and block boundary. This reader is reached with a part the walk has admitted (so a slot it
   * finds is a Dijkstra one), with stored data, or with a body no version is known for, and reads
   * the slot wherever it stands: the block-body decoder types a segregated Dijkstra block's
   * transactions at the Conway major, and those carry the key.
   *
   * <p>bean does not <em>use</em> the on-chain Leios key yet — upstream's committee still derives
   * each pool's voting key from its pool id, and no era rule validates the possession proof — but
   * the bytes are captured verbatim, like {@code relays}/{@code metadata}, so the N2C {@code
   * GetStakePoolParams}/{@code GetPoolState} replies stay byte-exact against a stock node for a
   * key-bearing pool. Re-emitting the captured bytes rather than a re-encoding also keeps bean out
   * of the business of guessing upstream's encoder shape. Wire reference: {@code
   * lode/research/leios/w30-delta.md}.
   */
  static LeiosKeySlot readOptionalLeiosKey(CborReader r) {
    int major = r.peekMajorType();
    if (major == 4) {
      // Capture first, then validate the captured bytes: one pass over the reader, and the stored
      // slot is exactly what the chain carried.
      byte[] raw = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
      requireWellFormedLeiosKeyForActiveGeneration(raw);
      return new LeiosKeySlot(1, Optional.of(raw));
    }
    if (major == 7) {
      r.readNull(); // exact 0xF6 only; booleans/undefined/other simple values are malformed here
      return new LeiosKeySlot(1, Optional.empty());
    }
    return new LeiosKeySlot(0, Optional.empty());
  }

  /**
   * {@code leios_pubkey} — a compressed BLS12-381 G2 point (min-sig verification key): the W42
   * {@code bls_pubkey} size.
   */
  public static final int LEIOS_PUBKEY_SIZE = 96;

  /**
   * W49 {@code bls_pubkey} — an <b>uncompressed</b> BLS12-381 G2 point (cardano-ledger <a
   * href="https://github.com/IntersectMBO/cardano-ledger/pull/6290">#6290</a>, {@code
   * dijkstra.cddl:488} {@code bls_key = [bls_pubkey : bytes .size 192, bls_possession_proof : bytes
   * .size 96]}).
   */
  public static final int W49_BLS_PUBKEY_SIZE = 192;

  /**
   * W49 {@code bls_possession_proof} — an <b>uncompressed</b> G1 point (#6290). The message is
   * still the compressed key under the same PoP DST; only the signature encoding is uncompressed.
   */
  public static final int W49_BLS_POSSESSION_PROOF_SIZE = 96;

  /**
   * The {@code bls_pubkey} width of the armed generation: {@link #W49_BLS_PUBKEY_SIZE} from {@link
   * LeiosPrototype#W49}, {@link #LEIOS_PUBKEY_SIZE} below it.
   */
  public static int leiosPubkeySize() {
    return LeiosPrototype.active().atLeast(LeiosPrototype.W49)
        ? W49_BLS_PUBKEY_SIZE
        : LEIOS_PUBKEY_SIZE;
  }

  /**
   * The {@code bls_possession_proof} width of the armed generation: {@link
   * #W49_BLS_POSSESSION_PROOF_SIZE} from {@link LeiosPrototype#W49}, {@link
   * #LEIOS_POSSESSION_PROOF_SIZE} below it.
   */
  public static int leiosPossessionProofSize() {
    return LeiosPrototype.active().atLeast(LeiosPrototype.W49)
        ? W49_BLS_POSSESSION_PROOF_SIZE
        : LEIOS_POSSESSION_PROOF_SIZE;
  }

  /**
   * {@code leios_possessionproof} — a <b>single</b> compressed G1 point: cardano-base's {@code
   * createPossessionProofDSIGN minSigPoPDST sk = signDSIGN minSigPoPDST (rawEncodeFixedSized vk)
   * sk}. This is <em>not</em> the 96-byte CIP-0164 {@code mu1 ‖ mu2} proof.
   */
  public static final int LEIOS_POSSESSION_PROOF_SIZE = 48;

  /**
   * Encode a {@code leios_key} slot — {@code [bstr96, bstr48]} — for a pool registration. The
   * inverse of {@link #readOptionalLeiosKey}, and the single encode boundary for the key: {@link
   * PoolRegistrationCert} routes every key it carries through here or through the shared validator
   * below.
   *
   * <p><b>The 48-byte proof is not a formality.</b> There are two incompatible proof-of-possession
   * forms in the Leios codebase: the CIP-0164 reference {@code make_pop} produces the 96-byte
   * {@code mu1 ‖ mu2} pair ({@code BlsVote.makeLeiosPop}), while what goes on-chain — and what
   * upstream's {@code mkLeiosCommittee} verifies before it will <em>key</em> a committee seat — is
   * cardano-base's single 48-byte {@code createPossessionProofDSIGN} ({@code
   * BlsVote.possessionProof}). Registering the 96-byte form is rejected here rather than written,
   * because on-chain it fails silently: the ledger's {@code bytes .size 48} would refuse the
   * transaction if it got that far, and any encoder lax enough to reshape it would leave the pool
   * looking registered while its seat is admitted <b>keyless</b> — seated, never able to cast a
   * verifiable vote, and with no error anywhere to explain why.
   *
   * <p><b>This gate is structural only, by design.</b> It checks that the proof is 48 bytes; it
   * does <em>not</em> check that those 48 bytes are a valid proof of possession for {@code
   * leiosPubKey}. It cannot: verification needs {@code BlsVote} from the {@code crypto-ffi-sodium}
   * module, and {@code ledger-conway} deliberately depends only on {@code :crypto}. A well-sized
   * wrong-scheme proof — {@code mu1} alone is exactly 48 bytes — therefore passes here and produces
   * a pool that is seated and permanently mute. <b>Callers assembling a real registration must go
   * through {@code LeiosOperatorBlsKey.verifiedRegistrationSlot} (node-app)</b>, which applies this
   * gate and then verifies the proof cryptographically.
   *
   * @throws IllegalArgumentException if either component is not its exact registered length
   */
  public static byte[] encodeLeiosKey(byte[] leiosPubKey, byte[] leiosPossessionProof) {
    java.util.Objects.requireNonNull(leiosPubKey, "leiosPubKey");
    java.util.Objects.requireNonNull(leiosPossessionProof, "leiosPossessionProof");
    if (LeiosPrototype.active().atLeast(LeiosPrototype.W49)) {
      // Fail closed: a W49 network refuses this form (dijkstra.cddl bls_key [192, 96]), so a W49
      // process must not emit it — the uncompressed slot is encodeBlsKeyW49's.
      throw new IllegalStateException(
          "encodeLeiosKey writes the W42 [bstr96, bstr48] form, which a W49 network refuses: the"
              + " W49 bls_key is the uncompressed [bstr192, bstr96] slot (encodeBlsKeyW49)");
    }
    if (leiosPubKey.length != LEIOS_PUBKEY_SIZE) {
      throw new IllegalArgumentException(
          "leios_pubkey must be "
              + LEIOS_PUBKEY_SIZE
              + " bytes (compressed G2) but found "
              + leiosPubKey.length);
    }
    if (leiosPossessionProof.length == 2 * LEIOS_POSSESSION_PROOF_SIZE) {
      throw new IllegalArgumentException(
          "leios_possessionproof must be the "
              + LEIOS_POSSESSION_PROOF_SIZE
              + "-byte cardano-base createPossessionProofDSIGN proof"
              + " (BlsVote.possessionProof), not the 96-byte CIP-0164 mu1||mu2 proof"
              + " (BlsVote.makeLeiosPop): registering that form leaves the pool's committee seat"
              + " KEYLESS — seated, silently unable to vote");
    }
    if (leiosPossessionProof.length != LEIOS_POSSESSION_PROOF_SIZE) {
      throw new IllegalArgumentException(
          "leios_possessionproof must be "
              + LEIOS_POSSESSION_PROOF_SIZE
              + " bytes (compressed G1) but found "
              + leiosPossessionProof.length);
    }
    byte[] slot =
        new CborWriter()
            .writeArrayHeader(2)
            .writeBytes(leiosPubKey)
            .writeBytes(leiosPossessionProof)
            .toByteArray();
    requireWellFormedLeiosKey(slot); // encoder and decoder share one structural gate
    return slot;
  }

  /**
   * Require the captured slot to be exactly upstream's {@code [bstr96, bstr48]} — <b>one</b>
   * complete CBOR item and nothing after it.
   *
   * <p>The trailing-byte check is not pedantry. {@link PoolRegistrationCert#writeTo} splices this
   * slot into the certificate with {@code writeEncoded} — verbatim — while the certificate's array
   * header counts it as a single element. So a slot carrying a well-formed {@code [bstr96, bstr48]}
   * followed by junk would produce a certificate whose header says 11 elements while the array
   * actually holds 12: malformed on the wire, and traceable to nothing. The decode path cannot
   * deliver such a slot ({@link #readOptionalLeiosKey} captures it with {@code readRawItem}, which
   * is exactly one item), so the reachable producer is {@link
   * PoolRegistrationCert#withRawLeiosKey}. Mirrors {@code LeiosOperatorBlsKey.loadFile}, which
   * already refuses trailing CBOR after the key's byte string.
   */
  static void requireWellFormedLeiosKey(byte[] raw) {
    CborReader r = new CborReader(MemorySegment.ofArray(raw));
    long fields = r.readArrayHeader();
    if (fields != 2 && fields != -1) {
      throw new CborException("leios_key must contain exactly 2 items but array has " + fields);
    }
    requireLeiosKeyBytes(r, LEIOS_PUBKEY_SIZE, "verification key");
    requireLeiosKeyBytes(r, LEIOS_POSSESSION_PROOF_SIZE, "possession proof");
    if (fields == -1 && !r.tryReadBreak()) {
      throw new CborException("indefinite leios_key must end after exactly 2 items");
    }
    if (r.hasRemaining()) {
      throw new CborException("leios_key must be exactly [bstr96, bstr48] with no trailing bytes");
    }
  }

  /**
   * Encode a genesis {@code blsKey} ({@code staking.pools[].blsKey}, upstream {@code FromJSON
   * BlsKey}: {@code rawDecodeFixedSized} of each half) as its on-chain slot. The raw size names the
   * form: a 192-byte key with a 96-byte proof is the rc-2026w49 uncompressed form (cardano-ledger
   * #6290) and goes through {@link #encodeBlsKeyW49}; anything else is held to the W42 {@link
   * #encodeLeiosKey} gate. Genesis is parsed before or after the generation is armed, so the bytes
   * decide here; the per-generation decode gate still refuses a slot of the other generation when
   * the ledger reads it back.
   */
  public static byte[] encodeGenesisBlsKey(byte[] blsPubKey, byte[] blsPossessionProof) {
    java.util.Objects.requireNonNull(blsPubKey, "blsPubKey");
    java.util.Objects.requireNonNull(blsPossessionProof, "blsPossessionProof");
    if (blsPubKey.length == W49_BLS_PUBKEY_SIZE
        && blsPossessionProof.length == W49_BLS_POSSESSION_PROOF_SIZE) {
      return encodeBlsKeyW49(blsPubKey, blsPossessionProof);
    }
    return encodeLeiosKey(blsPubKey, blsPossessionProof);
  }

  /**
   * Encode a W49 {@code bls_key} slot — {@code [bstr192, bstr96]} — for a pool registration under
   * {@link LeiosPrototype#W49}. The inverse of the W49 arm of {@link #readOptionalLeiosKey}, and
   * the single encode boundary for the W49 key.
   *
   * <p>The 96-byte compressed G2 key (or the 48-byte compressed proof) is refused outright: on a
   * W49 network those are not the wire shapes ({@code dijkstra.cddl:488}), and an encoder lax
   * enough to admit them would leave the pool keyless or the transaction invalid with no local
   * signal.
   *
   * @throws IllegalArgumentException if either component is not its exact W49 length
   */
  public static byte[] encodeBlsKeyW49(byte[] blsPubKey, byte[] blsPossessionProof) {
    java.util.Objects.requireNonNull(blsPubKey, "blsPubKey");
    java.util.Objects.requireNonNull(blsPossessionProof, "blsPossessionProof");
    if (blsPubKey.length != W49_BLS_PUBKEY_SIZE) {
      throw new IllegalArgumentException(
          "bls_pubkey must be "
              + W49_BLS_PUBKEY_SIZE
              + " bytes (uncompressed G2) but found "
              + blsPubKey.length);
    }
    if (blsPossessionProof.length != W49_BLS_POSSESSION_PROOF_SIZE) {
      throw new IllegalArgumentException(
          "bls_possession_proof must be "
              + W49_BLS_POSSESSION_PROOF_SIZE
              + " bytes (uncompressed G1) but found "
              + blsPossessionProof.length);
    }
    byte[] slot =
        new CborWriter()
            .writeArrayHeader(2)
            .writeBytes(blsPubKey)
            .writeBytes(blsPossessionProof)
            .toByteArray();
    requireWellFormedBlsKeyW49(slot); // encoder and decoder share one structural gate
    return slot;
  }

  /**
   * Require the captured slot to be exactly upstream's W49 {@code [bstr192, bstr96]} — <b>one</b>
   * complete CBOR item and nothing after it (same trailing-byte discipline as {@link
   * #requireWellFormedLeiosKey}, which guards {@code PoolRegistrationCert#writeTo}'s verbatim
   * splice).
   */
  static void requireWellFormedBlsKeyW49(byte[] raw) {
    CborReader r = new CborReader(MemorySegment.ofArray(raw));
    long fields = r.readArrayHeader();
    if (fields != 2 && fields != -1) {
      throw new CborException("bls_key must contain exactly 2 items but array has " + fields);
    }
    requireBlsKeyBytes(r, W49_BLS_PUBKEY_SIZE, "verification key");
    requireBlsKeyBytes(r, W49_BLS_POSSESSION_PROOF_SIZE, "possession proof");
    if (fields == -1 && !r.tryReadBreak()) {
      throw new CborException("indefinite bls_key must end after exactly 2 items");
    }
    if (r.hasRemaining()) {
      throw new CborException("bls_key must be exactly [bstr192, bstr96] with no trailing bytes");
    }
  }

  /**
   * The structural gate for the generation this process speaks: {@link #requireWellFormedBlsKeyW49}
   * at {@link LeiosPrototype#W49} or later, {@link #requireWellFormedLeiosKey} below it. One
   * process speaks one wire generation, so the gate is read from {@link LeiosPrototype#active()}
   * rather than threaded through every call site.
   */
  static void requireWellFormedLeiosKeyForActiveGeneration(byte[] raw) {
    requireWellFormedLeiosKey(LeiosPrototype.active(), raw);
  }

  /** {@link #requireWellFormedLeiosKeyForActiveGeneration} under an explicit generation. */
  static void requireWellFormedLeiosKey(LeiosPrototype generation, byte[] raw) {
    if (generation != null && generation.atLeast(LeiosPrototype.W49)) {
      requireWellFormedBlsKeyW49(raw);
    } else {
      requireWellFormedLeiosKey(raw);
    }
  }

  private static void requireLeiosKeyBytes(CborReader r, long expected, String component) {
    long actual = r.readByteString().byteSize();
    if (actual != expected) {
      throw new CborException(
          "leios_key " + component + " must be " + expected + " bytes but found " + actual);
    }
  }

  private static void requireBlsKeyBytes(CborReader r, long expected, String component) {
    long actual = r.readByteString().byteSize();
    if (actual != expected) {
      throw new CborException(
          "bls_key " + component + " must be " + expected + " bytes but found " + actual);
    }
  }
}
