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
package com.zw3rk.bean.node.leios;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import com.zw3rk.bean.ledger.conway.LeiosKeyRegistrationCert;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * A block producer's <b>operator BLS signing key</b> — bean's equivalent of the {@code
 * cardano-node} {@code --shelley-bls-key} option introduced in {@code prototype-2026w32}.
 *
 * <p><b>Why this type exists.</b> Before w32 the prototype derived a pool's voting key from its
 * pool id ({@code sk = blake2b224(coldVKey) ‖ 0x00000000} read big-endian, mod r). That derivation
 * was deleted upstream ({@code ouroboros-consensus@49bb070ef}); the committee is now keyed by the
 * BLS verification key a pool <em>registered on-chain</em> in {@code pool_params.leios_key}, and a
 * node votes only if it was started with the matching signing key. Without one it is a non-voting
 * relay — upstream's {@code topLevelConfigVotingKey = Nothing}.
 *
 * <h2>Key material</h2>
 *
 * The payload is a <b>32-byte big-endian scalar</b>, not a seed. That is cardano-base's {@code
 * FixedSizeCodec (SignKeyDSIGN (BLS12381DSIGN curve))}: {@code rawEncodeFixedSized = scalarToBS}
 * and {@code rawDecodeFixedSized = scalarFromBS}, where {@code scalarFromBS} is {@code
 * blst_scalar_from_be_bytes} over exactly {@code CARDANO_BLST_SCALAR_SIZE = 32} bytes, and the zero
 * scalar is then rejected (cardano-base@9c6078d9c, {@code
 * Cardano/Crypto/DSIGN/BLS12381/Internal.hs:414-428}, {@code
 * Cardano/Crypto/EllipticCurve/BLS12_381/Internal.hs:1073-1083}).
 *
 * <p>So this loader accepts {@code 0 < sk < r} and nothing else. In particular it is <b>not</b>
 * {@link com.zw3rk.bean.consensus.leios.LeiosVotingKey}, whose {@code .skey} holds a 32-byte IETF
 * {@code KeyGen} <em>ikm</em> that still has to be hashed into a scalar — feeding one of those
 * files here would silently produce a different key and a vote nobody can verify.
 *
 * <h2>Where bean reads it from, and why</h2>
 *
 * bean runs many pools in one process (20 on magic-164), each from its own {@code --pool-keys}
 * directory, whereas upstream's {@code --shelley-bls-key} is a single file for a single producer
 * ("we vote with the first set of credentials that carries a BLS key"). A single global option
 * therefore cannot express bean's case: each pool registers its <em>own</em> {@code leios_key}
 * on-chain, so each needs its own signing key, and a shared one would seat at most one pool.
 *
 * <p><b>Choice: the key lives beside the pool it belongs to</b>, as {@code leios-bls.skey} inside
 * that pool's {@code --pool-keys} directory ({@link #FILE_NAME}). The pool→key mapping is then
 * structural — there is no side table to keep in sync with {@code --pool-keys}, no way to attach a
 * key to the wrong pool by editing one list and not the other, and adding a pool needs no CLI
 * change. It matches how {@code kes.skey} / {@code vrf.skey} / {@code opcert.cert} are already
 * carried. The file is <b>optional</b>: a pool without it is simply non-voting, which is exactly
 * upstream's behaviour for a producer started without {@code --shelley-bls-key}.
 *
 * @param secretKey the operator's BLS signing scalar, {@code 0 < sk < r}
 */
public record LeiosOperatorBlsKey(BigInteger secretKey) {

  /** The per-pool file name inside a {@code --pool-keys} directory. */
  public static final String FILE_NAME = "leios-bls.skey";

  /** The scalar is exactly {@code CARDANO_BLST_SCALAR_SIZE} bytes, big-endian. */
  public static final int SCALAR_LENGTH = 32;

  /**
   * The BLS12-381 group order {@code r}. {@code blst_scalar_from_be_bytes} fails for anything not
   * below it, so a key at or above {@code r} is rejected rather than silently reduced — reducing
   * would accept a file that upstream refuses and make bean sign under a key the operator never
   * registered.
   */
  private static final BigInteger R =
      new BigInteger("73eda753299d7d483339d80809a1d80553bda402fffe5bfeffffffff00000001", 16);

  private static final int MAX_ENVELOPE_BYTES = 8_192;

  public LeiosOperatorBlsKey {
    if (secretKey == null || secretKey.signum() <= 0 || secretKey.compareTo(R) >= 0) {
      throw new IllegalArgumentException(
          "Leios operator BLS signing key must be a scalar in (0, r)");
    }
  }

  /** This key's Leios verification key: the 96-byte compressed G2 point registered on-chain. */
  public byte[] verificationKey() {
    return BlsVote.publicKey(secretKey);
  }

  /**
   * The proof of possession to register alongside {@link #verificationKey()} — cardano-base's
   * {@code createPossessionProofDSIGN}, 48 bytes. Registering this pair is what makes the pool's
   * committee seat <em>keyed</em>; a seat whose proof does not verify is admitted keyless and can
   * never vote.
   */
  public byte[] possessionProof() {
    return BlsVote.possessionProof(secretKey, popDst());
  }

  /**
   * The verbatim {@code pool_params.leios_key} slot to put on-chain for this key — the CBOR {@code
   * [bstr96, bstr48]} of {@link #verificationKey()} and {@link #possessionProof()}, ready for
   * {@link com.zw3rk.bean.ledger.conway.PoolRegistrationCert#withRawLeiosKey}.
   *
   * <p>This is the only path from an operator key to a registration, and it goes through {@link
   * #verifiedRegistrationSlot} — so neither the 96-byte CIP-0164 proof form nor a proof that simply
   * does not verify can reach the wire, even by mistake.
   */
  public byte[] leiosKeyRegistrationSlot() {
    return verifiedRegistrationSlot(verificationKey(), possessionProof());
  }

  /**
   * This key's W49 {@code bls_pubkey}: the 192-byte <b>uncompressed</b> G2 point (cardano-ledger <a
   * href="https://github.com/IntersectMBO/cardano-ledger/pull/6290">#6290</a>).
   */
  public byte[] verificationKeyW49() {
    return BlsVote.publicKeyW49(secretKey);
  }

  /**
   * The W49 proof of possession to register alongside {@link #verificationKeyW49()} — {@code sk ·
   * H_DST(compressedKey96)} in G1, 96 bytes <b>uncompressed</b> (#6290). Same message and DST as
   * {@link #possessionProof()}; only the signature encoding is uncompressed.
   */
  public byte[] possessionProofW49() {
    return BlsVote.possessionProofW49(secretKey, popDst());
  }

  /**
   * The verbatim W49 {@code pool_params.bls_key} slot for this key — the CBOR {@code [bstr192,
   * bstr96]} of {@link #verificationKeyW49()} and {@link #possessionProofW49()}, verified before
   * encoding in the same structural-then-cryptographic split as {@link #verifiedRegistrationSlot}.
   * A W49 pool re-registration attaches it with {@link
   * com.zw3rk.bean.ledger.conway.PoolRegistrationCert#withRawLeiosKey}.
   */
  public byte[] blsKeyRegistrationSlotW49() {
    return verifiedBlsSlotW49(verificationKeyW49(), possessionProofW49());
  }

  /**
   * Encode a W49 {@code bls_key} slot, refusing a proof of possession that does not <b>verify</b>
   * against the key — the W49 counterpart of {@link #verifiedRegistrationSlot}. The compressed
   * 96-byte key (or the compressed 48-byte proof) is refused outright: on a W49 network those are
   * not the wire shapes ({@code dijkstra.cddl:488}).
   *
   * @throws IllegalArgumentException if either component is the wrong length, or if the proof does
   *     not verify against the key
   */
  public static byte[] verifiedBlsSlotW49(byte[] blsPubKey, byte[] blsPossessionProof) {
    return verifiedBlsSlotW49(blsPubKey, blsPossessionProof, popDst());
  }

  /** {@link #verifiedBlsSlotW49(byte[], byte[])} under an explicit PoP tag. */
  public static byte[] verifiedBlsSlotW49(
      byte[] blsPubKey, byte[] blsPossessionProof, BlsVote.PopDst dst) {
    // Structural gate first, so a compressed-form component gets its specific diagnostic.
    byte[] slot =
        com.zw3rk.bean.ledger.conway.PoolParameters.encodeBlsKeyW49(blsPubKey, blsPossessionProof);
    if (!BlsVote.verifyPossessionProofW49(blsPubKey, blsPossessionProof, dst)) {
      throw new IllegalArgumentException(
          "bls_possession_proof does not verify against bls_pubkey: it must be the 96-byte"
              + " uncompressed cardano-base createPossessionProofDSIGN proof"
              + " (BlsVote.possessionProofW49) over the key's own COMPRESSED bytes."
              + " Registering an unverifiable proof makes the whole pool registration invalid"
              + " (BlsKeyInvalidProofOfPossession)");
    }
    return slot;
  }

  /**
   * A W49 pool re-registration of {@code base} carrying this key: the pool's existing parameters
   * with only the {@code bls_key} replaced — the W49 counterpart of the tag-19 {@link
   * #registrationCert(byte[])}, mirroring what {@code cardano-cli transaction
   * bls-registration-certificate} builds (cardano-cli #1478: it keeps the pool's parameters and
   * replaces only its BLS key). The slot is verified by construction ({@link
   * #blsKeyRegistrationSlotW49()}).
   */
  public com.zw3rk.bean.ledger.conway.PoolRegistrationCert poolReRegistrationW49(
      com.zw3rk.bean.ledger.conway.PoolRegistrationCert base) {
    return base.withRawLeiosKey(Optional.of(blsKeyRegistrationSlotW49()));
  }

  /**
   * Encode a {@code leios_key} slot for a pool registration, refusing a proof of possession that
   * does not <b>verify</b> against the key.
   *
   * <p><b>Why this is not in the ledger encoder.</b> {@link PoolParameters#encodeLeiosKey} is the
   * shared structural gate: it pins {@code [bstr96, bstr48]} and rejects the 96-byte CIP-0164
   * {@code mu1 ‖ mu2} form outright. What it cannot do is check that the proof is a proof at all —
   * {@code BlsVote} lives in {@code crypto-ffi-sodium} while {@code ledger-conway} depends on
   * {@code :crypto}, and that layering is deliberate ("ledger production remains independent of
   * network protocols"). So the cryptographic half of the boundary belongs at the call site that
   * assembles a registration, which has both modules on its classpath. This is that call site.
   *
   * <p><b>Why length is not enough.</b> {@code mu1} alone — the first half of the CIP-0164 proof —
   * is 48 bytes: the right length, the wrong scheme. It passes every structural check, registers
   * cleanly, and then upstream's {@code mkLeiosCommittee} refuses to key the seat, so the pool is
   * <em>seated and permanently mute</em> with no error anywhere to explain why. A pool registration
   * is an irreversible on-chain write, and this is the one cheap check that catches that.
   *
   * <p>The proof must be cardano-base's 48-byte {@code createPossessionProofDSIGN} ({@link
   * BlsVote#possessionProof}) over the key's own 96 compressed bytes — the exact predicate {@link
   * BlsVote#verifyPossessionProof} evaluates, and the one upstream's committee construction
   * applies.
   *
   * @param leiosPubKey the 96-byte compressed G2 verification key to register
   * @param leiosPossessionProof the 48-byte {@code createPossessionProofDSIGN} proof for it
   * @return the verbatim slot: {@code [bstr96, bstr48]} — or, on a W49 boot, {@code [bstr192,
   *     bstr96]} with the key and the proof serialized uncompressed, the form the rc-2026w49 ledger
   *     carries (dijkstra.cddl {@code bls_key}, cardano-ledger #6290)
   * @throws IllegalArgumentException if either component is the wrong length, or if the proof does
   *     not verify against the key
   */
  public static byte[] verifiedRegistrationSlot(byte[] leiosPubKey, byte[] leiosPossessionProof) {
    if (com.zw3rk.bean.ledger.conway.LeiosPrototype.active()
        .atLeast(com.zw3rk.bean.ledger.conway.LeiosPrototype.W49)) {
      // Structural gate first, so a wrong-sized half reports its size, not a failed proof.
      if (leiosPubKey == null
          || leiosPubKey.length != BlsVote.PUBLIC_KEY_SIZE
          || leiosPossessionProof == null
          || leiosPossessionProof.length != BlsVote.POSSESSION_PROOF_SIZE) {
        throw new IllegalArgumentException(
            "leios_key must be the 96-byte compressed key and the 48-byte compressed proof"
                + " before serialization for the W49 slot");
      }
      if (!BlsVote.verifyPossessionProof(leiosPubKey, leiosPossessionProof, popDst())) {
        throw new IllegalArgumentException(
            "leios_possessionproof does not verify against leios_pubkey: it must be the 48-byte"
                + " cardano-base createPossessionProofDSIGN proof (BlsVote.possessionProof) over"
                + " the key's own compressed bytes. Registering an unverifiable proof leaves the"
                + " pool's committee seat KEYLESS — seated, silently unable to vote");
      }
      // The proof verifies against the compressed key, whose serialization is exactly the
      // uncompressed form — so the checks above already prove this slot.
      return PoolParameters.encodeBlsKeyW49(
          BlsVote.serializeG2PublicKey(leiosPubKey),
          BlsVote.serializeG1Point(leiosPossessionProof));
    }
    // Structural gate first, so the specific "that is the CIP-0164 form" diagnostic survives.
    byte[] slot = PoolParameters.encodeLeiosKey(leiosPubKey, leiosPossessionProof);
    if (!BlsVote.verifyPossessionProof(leiosPubKey, leiosPossessionProof, popDst())) {
      throw new IllegalArgumentException(
          "leios_possessionproof does not verify against leios_pubkey: it must be the 48-byte"
              + " cardano-base createPossessionProofDSIGN proof (BlsVote.possessionProof) over the"
              + " key's own compressed bytes. Registering an unverifiable proof leaves the pool's"
              + " committee seat KEYLESS — seated, silently unable to vote");
    }
    return slot;
  }

  /**
   * The Dijkstra tag-19 {@code bls_key_registration_cert} for {@code poolId} under this key — the
   * post-#6048 replacement for {@link #leiosKeyRegistrationSlot()}, which put the key inside {@code
   * pool_params}.
   *
   * <p>Goes through {@link #verifiedRegistrationCert}, so a proof that does not verify cannot reach
   * the wire. Under #6048 that matters more than it used to: an invalid proof no longer produces a
   * keyless seat, it makes the whole transaction invalid.
   *
   * <p>The proof is created under the {@linkplain com.zw3rk.bean.crypto.BlsVote#activePopDst()
   * active} domain-separation tag. Before the cardano-base#695 flip that is the pre-#695 tag; at
   * the respin it must be the post-#695 one, or the ledger refuses the registration.
   */
  public LeiosKeyRegistrationCert registrationCert(byte[] poolId) {
    return registrationCert(poolId, popDst());
  }

  /**
   * {@link #registrationCert(byte[])} under an explicit proof-of-possession tag — for a caller that
   * resolved the network's generation itself (the registration tool reads it from the network's
   * {@code dijkstra-genesis.json}) rather than from this process's armed one.
   */
  public LeiosKeyRegistrationCert registrationCert(byte[] poolId, BlsVote.PopDst dst) {
    return verifiedRegistrationCert(
        poolId, verificationKey(), BlsVote.possessionProof(secretKey, dst), dst);
  }

  /**
   * Build a tag-19 registration certificate, refusing a proof of possession that does not
   * <b>verify</b> against the key — the same structural-then-cryptographic split as {@link
   * #verifiedRegistrationSlot}, for the certificate that replaces the {@code pool_params} slot.
   *
   * @throws IllegalArgumentException if any field is the wrong length, or the proof does not verify
   */
  public static LeiosKeyRegistrationCert verifiedRegistrationCert(
      byte[] poolId, byte[] leiosPubKey, byte[] leiosPossessionProof) {
    return verifiedRegistrationCert(poolId, leiosPubKey, leiosPossessionProof, popDst());
  }

  /** {@link #verifiedRegistrationCert(byte[], byte[], byte[])} under an explicit PoP tag. */
  public static LeiosKeyRegistrationCert verifiedRegistrationCert(
      byte[] poolId, byte[] leiosPubKey, byte[] leiosPossessionProof, BlsVote.PopDst dst) {
    // The tag itself does not exist on W49 (refused here, where the operator tool builds it, as
    // well as by the record constructor): register the key in pool_params instead.
    if (com.zw3rk.bean.ledger.conway.LeiosPrototype.active()
        .atLeast(com.zw3rk.bean.ledger.conway.LeiosPrototype.W49)) {
      throw new IllegalArgumentException(
          "bls_key_registration_cert (tag 19) does not exist on W49 networks: register the BLS"
              + " key in pool_params (pool_registration_cert with bls_key [bstr192, bstr96])");
    }
    // Structural gate first, so the specific "that is the CIP-0164 form" diagnostic survives.
    LeiosKeyRegistrationCert cert =
        new LeiosKeyRegistrationCert(poolId, leiosPubKey, leiosPossessionProof);
    if (!BlsVote.verifyPossessionProof(leiosPubKey, leiosPossessionProof, dst)) {
      throw new IllegalArgumentException(
          "bls_possession_proof does not verify against bls_pubkey under the PoP"
              + " domain-separation tag ("
              + dst
              + "): it must be the 48-byte cardano-base createPossessionProofDSIGN proof over the"
              + " key's own compressed bytes. The ledger rejects the whole transaction for an"
              + " invalid proof (BlsKeyPossessionProofInvalidPOOL)");
    }
    return cert;
  }

  /**
   * Load the operator BLS key for one pool directory, or empty when the pool has no {@code
   * leios-bls.skey} — a non-voting pool.
   *
   * <p>Absence is the only tolerated failure. A file that exists but is malformed, the wrong
   * length, or out of range is a hard {@link IOException}: silently downgrading a misconfigured
   * producer to non-voting would look exactly like the missing-key case an operator is trying to
   * fix.
   */
  public static Optional<LeiosOperatorBlsKey> loadFromPoolDir(Path poolKeysDir) throws IOException {
    List<LeiosOperatorBlsKey> all = loadAllFromPoolDir(poolKeysDir);
    return all.isEmpty() ? Optional.empty() : Optional.of(all.get(0));
  }

  /**
   * Every operator BLS key this pool holds, in file order — {@code prototype-2026w38}'s "a producer
   * can vote with more than one BLS key at once".
   *
   * <p>Upstream's {@code --shelley-bls-key} "also accepts a file holding a JSON array of key
   * envelopes, in addition to a single one", and this is the same shape: {@link #FILE_NAME} may
   * hold one envelope or an array of them. A single-envelope file yields exactly one key, so no
   * deployed key material has to move.
   *
   * <p><b>Why more than one.</b> A committee seat is keyed by the verification key the pool has
   * registered on-chain now, and since {@code prototype-2026w36} that key EXPIRES and must be
   * rotated like a KES key. Holding the rotation pair lets the pool keep voting across the boundary
   * where its key changes; with one key it goes dark there, keeping its committee weight but unable
   * to use it.
   *
   * <p>Absence is still the only tolerated failure — a missing file is an empty list, but a file
   * that exists and holds any unloadable envelope is a hard {@link IOException}. See the class doc
   * on {@link LeiosPoolCredentials} for why that must not degrade to a silent non-voting pool.
   */
  public static List<LeiosOperatorBlsKey> loadAllFromPoolDir(Path poolKeysDir) throws IOException {
    Path file = poolKeysDir.resolve(FILE_NAME);
    if (!Files.exists(file)) {
      return List.of();
    }
    return loadAllFile(file);
  }

  /**
   * Load one operator BLS key file — the direct {@code --shelley-bls-key} analogue for callers that
   * name the file explicitly.
   *
   * <p>The file is a cardano-style TextEnvelope whose {@code cborHex} is a CBOR byte string of the
   * 32-byte big-endian scalar. The envelope's {@code type} string is <b>not</b> checked: bean's
   * pinned sources (ouroboros-consensus@6dc84b8fe, cardano-base@9c6078d9c) define the key's binary
   * form but not the envelope type {@code cardano-node} stamps on a {@code --shelley-bls-key} file,
   * and that string is not in any source this was verified against. Rather than guess a constant
   * and fail-closed on the real one, the payload is validated exactly and the type is ignored.
   */
  public static LeiosOperatorBlsKey loadFile(Path file) throws IOException {
    List<LeiosOperatorBlsKey> all = loadAllFile(file);
    if (all.isEmpty()) {
      throw new IOException("no cborHex in Leios BLS key envelope " + file);
    }
    return all.get(0);
  }

  /**
   * Load EVERY operator BLS key in one file — one envelope, or the JSON array of envelopes {@code
   * --shelley-bls-key} accepts since {@code prototype-2026w38}.
   *
   * <p>The file is parsed as JSON — one object, or an array of them — and each member's {@code
   * cborHex} is validated exactly as the single-key path always did; a file with one envelope
   * therefore yields one key and is byte-for-byte the shape already deployed. The envelope {@code
   * type} string is still not checked — see {@link #loadFile} for why.
   *
   * <p><b>Every member must load</b> (L-ENVREGEX). A file that holds one good key and one malformed
   * one is a hard failure rather than a silent partial load: a pool that quietly kept only half of
   * its rotation pair would go dark at exactly the boundary the pair exists to cover, and the
   * operator would see nothing but a seat that stopped voting. That is why this parses JSON rather
   * than scraping {@code "cborHex"\s*:\s*"([0-9a-fA-F]+)"} out of the text: a member whose payload
   * holds one non-hex character, whose payload is empty, or whose key is misspelled produces NO
   * regex match, so the loop over matches simply never saw it and the load succeeded short one key.
   */
  public static List<LeiosOperatorBlsKey> loadAllFile(Path file) throws IOException {
    final byte[] encoded;
    try (InputStream input = Files.newInputStream(file)) {
      encoded = input.readNBytes(MAX_ENVELOPE_BYTES + 1);
    }
    if (encoded.length == 0 || encoded.length > MAX_ENVELOPE_BYTES) {
      throw new IOException("invalid or oversized Leios BLS key envelope " + file);
    }
    final Object document;
    try {
      document = DiagnosticsJson.parse(new String(encoded, StandardCharsets.UTF_8));
    } catch (RuntimeException malformedJson) {
      throw new IOException("malformed JSON in Leios BLS key envelope " + file, malformedJson);
    }
    // Upstream's --shelley-bls-key "also accepts a file holding a JSON array of key envelopes, in
    // addition to a single one"; a bare object is that single one.
    List<?> members = document instanceof List<?> array ? array : List.of(document);
    if (members.isEmpty()) {
      throw new IOException("no cborHex in Leios BLS key envelope " + file);
    }
    List<LeiosOperatorBlsKey> keys = new ArrayList<>(members.size());
    for (Object member : members) {
      keys.add(decodeEnvelopePayload(cborHexOf(member, file), file));
    }
    return List.copyOf(keys);
  }

  /**
   * One member's {@code cborHex} string. Anything else — a member that is not an object, a missing
   * or misspelled key, a non-string value — is a hard failure, because the alternative is dropping
   * a key the operator believes is loaded.
   */
  private static String cborHexOf(Object member, Path file) throws IOException {
    if (!(member instanceof Map<?, ?> envelope)) {
      throw new IOException(
          "Leios BLS key envelope " + file + " holds a member that is not a JSON object");
    }
    Object payload = envelope.get("cborHex");
    if (payload == null) {
      throw new IOException("no cborHex in Leios BLS key envelope " + file);
    }
    if (!(payload instanceof String hex)) {
      throw new IOException("cborHex is not a string in Leios BLS key envelope " + file);
    }
    return hex;
  }

  /** One envelope's {@code cborHex} payload, validated to a scalar in {@code (0, r)}. */
  private static LeiosOperatorBlsKey decodeEnvelopePayload(String hex, Path file)
      throws IOException {
    final byte[] cbor;
    try {
      cbor = HexFormat.of().parseHex(hex);
    } catch (IllegalArgumentException malformedHex) {
      throw new IOException("invalid cborHex in Leios BLS key envelope " + file, malformedHex);
    }
    final byte[] scalar;
    try {
      CborReader reader = new CborReader(MemorySegment.ofArray(cbor));
      scalar = CborSegments.bytes(reader.readByteString());
      if (reader.hasRemaining()) {
        throw new IOException("trailing CBOR in Leios BLS key envelope " + file);
      }
    } catch (RuntimeException malformedCbor) {
      throw new IOException("invalid CBOR byte string in Leios BLS key " + file, malformedCbor);
    }
    if (scalar.length != SCALAR_LENGTH) {
      throw new IOException(
          "Leios BLS signing key in "
              + file
              + " must be "
              + SCALAR_LENGTH
              + " bytes, got "
              + scalar.length);
    }
    BigInteger sk = new BigInteger(1, scalar);
    if (sk.signum() == 0) {
      throw new IOException("Leios BLS signing key in " + file + " is the zero scalar");
    }
    if (sk.compareTo(R) >= 0) {
      throw new IOException(
          "Leios BLS signing key in " + file + " is not below the BLS12-381 group order");
    }
    return new LeiosOperatorBlsKey(sk);
  }

  /**
   * The TextEnvelope bytes for this key — the canonical file {@link #loadFile} reads back. Provided
   * so operators (and tests) can materialise a key without a second, divergent writer.
   */
  public byte[] toTextEnvelope() {
    byte[] scalar = new byte[SCALAR_LENGTH];
    byte[] be = secretKey.toByteArray();
    // BigInteger#toByteArray is signed two's-complement: it may carry a leading 0x00 sign byte, and
    // is short for small values. Right-align into the fixed 32-byte big-endian field either way.
    int from = Math.max(0, be.length - SCALAR_LENGTH);
    int len = be.length - from;
    System.arraycopy(be, from, scalar, SCALAR_LENGTH - len, len);
    String cborHex = HexFormat.of().formatHex(new CborWriter().writeBytes(scalar).toByteArray());
    Arrays.fill(scalar, (byte) 0);
    return ("{\n"
            + "    \"type\": \"LeiosBlsSigningKey_bls12381\",\n"
            + "    \"description\": \"Leios operator BLS signing key (32-byte big-endian"
            + " scalar)\",\n"
            + "    \"cborHex\": \""
            + cborHex
            + "\"\n}\n")
        .getBytes(StandardCharsets.UTF_8);
  }

  /**
   * Write {@link #toTextEnvelope()} to {@code file}, refusing to clobber an existing key.
   *
   * <p>The file is created <b>owner-only ({@code 0600})</b> rather than with the ambient umask,
   * which typically yields {@code 0644}. This file is a BLS signing scalar: anyone who can read it
   * can forge this pool's Leios votes for as long as the key is registered on-chain. The
   * permissions are requested at {@code CREATE_NEW} time so the key is never briefly world-readable
   * between creation and a chmod. On a filesystem with no POSIX view the request is dropped and the
   * umask applies — best effort, matching {@code MithrilSignerKeyStore}, which already does this
   * for a key its own comment calls low-value.
   */
  public void writeTo(Path file) throws IOException {
    writeTo(file, LeiosOperatorBlsKey::writeFully);
  }

  /** Drains a buffer into the freshly created key file; a test seam to fail after creation. */
  @FunctionalInterface
  interface KeyWriter {
    void write(java.nio.channels.WritableByteChannel channel, ByteBuffer buf) throws IOException;
  }

  void writeTo(Path file, KeyWriter writer) throws IOException {
    if (Files.exists(file)) {
      throw new java.nio.file.FileAlreadyExistsException(
          "refusing to clobber existing Leios BLS key " + file);
    }
    Path parent = file.getParent();
    if (parent != null) {
      Files.createDirectories(parent);
    }
    byte[] envelope = toTextEnvelope();
    Set<OpenOption> opts = Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
    // Set only once CREATE_NEW succeeded: a refusal (FileAlreadyExistsException: a dangling link, a
    // racing keygen's key) means the entry at the path is NOT ours and must never be deleted.
    boolean[] created = {false};
    try {
      if (file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
        FileAttribute<Set<PosixFilePermission>> ownerOnly =
            PosixFilePermissions.asFileAttribute(
                EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        try (SeekableByteChannel channel = Files.newByteChannel(file, opts, ownerOnly)) {
          created[0] = true;
          writer.write(channel, ByteBuffer.wrap(envelope));
        }
      } else {
        // No POSIX permissions to request (e.g. a plain Windows filesystem): the umask/ACL applies.
        try (SeekableByteChannel channel = Files.newByteChannel(file, opts)) {
          created[0] = true;
          writer.write(channel, ByteBuffer.wrap(envelope));
        }
      }
    } catch (NoSuchFileException missingParent) {
      throw new IOException("cannot write Leios BLS key " + file, missingParent);
    } catch (IOException | RuntimeException failed) {
      // A short or failed write must not leave a truncated key behind: CREATE_NEW would then
      // refuse the retry, and a reader could load a damaged envelope.
      if (created[0]) {
        try {
          Files.deleteIfExists(file);
        } catch (IOException cleanupFailed) {
          failed.addSuppressed(cleanupFailed);
        }
      }
      throw failed;
    }
  }

  /**
   * Drain {@code buf} completely (ZD184, the STO38-1 family): one {@code write} may transfer fewer
   * bytes than remain, or none. A zero/negative transfer is refused rather than looped on.
   */
  static void writeFully(java.nio.channels.WritableByteChannel channel, ByteBuffer buf)
      throws IOException {
    while (buf.hasRemaining()) {
      if (channel.write(buf) <= 0) {
        throw new IOException("short write to the Leios BLS key file");
      }
    }
  }

  /**
   * The permissions {@link #writeTo} creates a key file with, where the filesystem has POSIX
   * permissions: {@code 0600}. Exposed so a test asserts the contract rather than a literal.
   */
  static final Set<PosixFilePermission> KEY_FILE_PERMISSIONS =
      Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);

  /** Redacts the secret material; the verification key is safe to print. */
  @Override
  public String toString() {
    return "LeiosOperatorBlsKey[secret=redacted, vkey="
        + HexFormat.of().formatHex(verificationKey())
        + "]";
  }

  /**
   * The proof-of-possession domain-separation tag for the generation this node is running — the
   * network's own {@code dijkstra-genesis.json} decides it, with {@code
   * -Dcardano.bean.leios.pop.dst} as the operator override. Creating our registration proof under
   * the wrong tag leaves the pool seated and permanently mute with no error anywhere; see {@link
   * com.zw3rk.bean.consensus.leios.LeiosPopDst}.
   */
  private static BlsVote.PopDst popDst() {
    return com.zw3rk.bean.consensus.leios.LeiosPopDst.forPrototype(LeiosPrototype.active());
  }
}
