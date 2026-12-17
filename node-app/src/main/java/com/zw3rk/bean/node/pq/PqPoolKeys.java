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
package com.zw3rk.bean.node.pq;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.pq.PqAlgId;
import com.zw3rk.bean.crypto.pq.PqConfig;
import com.zw3rk.bean.crypto.pq.PqSum6Kes;
import com.zw3rk.bean.node.wallet.PqWalletKeys;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Set;

/**
 * A stake pool's post-quantum signing material, loaded from a directory of bursa/cardano-cli
 * TextEnvelope files — the PQ counterpart of {@code PoolKeys}, used only while {@link
 * PqConfig#active(PqConfig)}. File contract (the three secrets, as classical):
 *
 * <ul>
 *   <li>{@code kes.skey} — {@code [period, data]} Sum6KES envelope. Accepted types are {@code
 *       PqWalletKeys}' sum6kes type plus the bursa spellings {@code
 *       KesSigningKeyPQ_fndsa512_EXPERIMENTAL} and {@code
 *       KesSigningKeyPQ_fndsa512_hashed_compact_EXPERIMENTAL} (and the hashed-compact sum6kes
 *       spelling); the variant follows the data size and must match the network's {@code
 *       kesVariant()}.
 *   <li>{@code vrf.skey} — LaV signing seed envelope; {@code vrf.vkey} optional, cross-checked.
 *   <li>{@code opcert.cert} — {@code NodeOperationalCertificate} envelope {@code [[hotKesVk,
 *       counter, kesPeriod, coldSig], coldVkey]} signed by the cold PQ key; verified at load.
 *   <li>{@code leios-vote.skey} (or {@code vote.skey}) — optional FN-DSA-512 vote key.
 * </ul>
 *
 * <p>{@link #evolveKesTo(long)} advances the KES key and atomically persists it ({@link
 * PqKesStore}); {@link #reload()} re-reads the directory (the {@code SIGHUP} path), so an
 * externally advanced {@code kes.skey} is picked up cleanly.
 */
public final class PqPoolKeys {

  /** KES envelope types this loader accepts (the variant is still proven by data size). */
  public static final Set<String> KES_SIGNING_TYPES =
      Set.of(
          PqWalletKeys.KES_SIGNING_TYPE,
          "KesSigningKeyPQ_fndsa512_EXPERIMENTAL",
          "KesSigningKeyPQ_fndsa512_hashed_compact_EXPERIMENTAL",
          "KesSigningKeyPQ_hashed_compact_sum6kes_fndsa512_EXPERIMENTAL");

  public static final String KES_SKEY = "kes.skey";
  public static final String VRF_SKEY = "vrf.skey";
  public static final String VRF_VKEY = "vrf.vkey";
  public static final String KES_VKEY = "kes.vkey";
  public static final String COLD_VKEY = "cold.vkey";
  public static final String OPCERT = "opcert.cert";
  public static final String VOTE_SKEY = "leios-vote.skey";
  public static final String VOTE_SKEY_ALT = "vote.skey";

  private final Path dir;
  private final Path kesSkeyFile;
  private final String kesEnvelopeType;
  private final byte[] lavSigningSeed;
  private final byte[] lavVkeyObject;
  private final byte[] coldVkeyObject;
  private final byte[] ocertSignatureObject;
  private final long ocertCounter;
  private final long ocertKesPeriod;
  private final PqWalletKeys.SigSkey voteKey; // nullable
  private PqSum6Kes kes; // guarded by this; replaced (never mutated) on evolve/reload

  private PqPoolKeys(
      Path dir,
      Path kesSkeyFile,
      String kesEnvelopeType,
      PqSum6Kes kes,
      byte[] lavSigningSeed,
      byte[] lavVkeyObject,
      byte[] coldVkeyObject,
      byte[] ocertSignatureObject,
      long ocertCounter,
      long ocertKesPeriod,
      PqWalletKeys.SigSkey voteKey) {
    this.dir = dir;
    this.kesSkeyFile = kesSkeyFile;
    this.kesEnvelopeType = kesEnvelopeType;
    this.kes = kes;
    this.lavSigningSeed = lavSigningSeed.clone();
    this.lavVkeyObject = lavVkeyObject.clone();
    this.coldVkeyObject = coldVkeyObject.clone();
    this.ocertSignatureObject = ocertSignatureObject.clone();
    this.ocertCounter = ocertCounter;
    this.ocertKesPeriod = ocertKesPeriod;
    this.voteKey = voteKey;
  }

  /** Load and cross-check the PQ pool keys in {@code dir} under {@code config}. */
  public static PqPoolKeys loadFrom(Path dir, PqConfig config) throws IOException {
    if (!PqConfig.active(config)) {
      throw new IOException("PQ pool keys require an enabled PqConfig");
    }
    // --- KES signing key ---
    Path kesFile = dir.resolve(KES_SKEY);
    PqWalletKeys.Envelope kesEnv = PqWalletKeys.readEnvelope(kesFile);
    if (!KES_SIGNING_TYPES.contains(kesEnv.type())) {
      throw new IOException(
          kesFile + " has type \"" + kesEnv.type() + "\", not a post-quantum KES signing key type");
    }
    long[] periodOut = {0};
    byte[][] dataOut = {null};
    PqKesStore.readKesPayload(kesFile, periodOut, dataOut);
    PqSum6Kes.Variant variant = variantForDataSize(dataOut[0], kesFile);
    if (variant != config.kesVariant()) {
      throw new IOException(
          kesFile
              + " is "
              + variant
              + " but this network's pqCrypto.kes selects "
              + config.kesVariant()
              + " — refusing to load mismatched KES keys");
    }
    PqSum6Kes kes;
    try {
      kes = PqSum6Kes.fromStoredBytes(variant, periodOut[0], dataOut[0]);
    } catch (RuntimeException malformed) {
      throw new IOException(
          kesFile + ": malformed KES secret: " + malformed.getMessage(), malformed);
    }
    Path kesVkeyFile = dir.resolve(KES_VKEY);
    if (Files.exists(kesVkeyFile)) {
      byte[] vk = PqWalletKeys.parseKesVkeyFile(kesVkeyFile);
      if (!Arrays.equals(vk, kes.publicKey())) {
        throw new IOException(
            KES_VKEY
                + " does not match the KES key derived from "
                + KES_SKEY
                + " ("
                + kesVkeyFile
                + ")");
      }
    }
    // --- LaV VRF key ---
    byte[] lavSeed = PqWalletKeys.parseLavSkeyFile(dir.resolve(VRF_SKEY));
    byte[] lavVkey = config.lavParams().publicKeyObject(lavSeed);
    Path lavVkeyFile = dir.resolve(VRF_VKEY);
    if (Files.exists(lavVkeyFile)) {
      byte[] loaded = PqWalletKeys.parseLavVkeyFile(lavVkeyFile);
      if (!Arrays.equals(loaded, lavVkey)) {
        throw new IOException(
            VRF_VKEY
                + " does not match the LaV key derived from "
                + VRF_SKEY
                + " ("
                + lavVkeyFile
                + ")");
      }
    }
    // --- OpCert ---
    OpcertFields opcert = readOpcert(dir.resolve(OPCERT));
    if (!Arrays.equals(opcert.hotVkey(), kes.publicKey())) {
      throw new IOException(
          OPCERT
              + " authorizes hot KES key "
              + HexFormat.of().formatHex(opcert.hotVkey())
              + " but "
              + KES_SKEY
              + " is "
              + HexFormat.of().formatHex(kes.publicKey())
              + " — every block forged with this pair would fail");
    }
    if (!PqWalletKeys.verifyOpCert(
        opcert.coldVkey(),
        opcert.hotVkey(),
        opcert.counter(),
        opcert.kesPeriod(),
        opcert.signature())) {
      throw new IOException(
          OPCERT + " in " + dir + ": the cold signature does not verify under the pool's cold key");
    }
    Path coldVkeyFile = dir.resolve(COLD_VKEY);
    if (Files.exists(coldVkeyFile)) {
      PqAlgId[] algOut = new PqAlgId[1];
      String[] kindOut = new String[1];
      byte[] loaded = PqWalletKeys.parseSigVkeyFile(coldVkeyFile, algOut, kindOut);
      if (!Arrays.equals(loaded, opcert.coldVkey())) {
        throw new IOException(
            COLD_VKEY + " does not match the cold key in " + OPCERT + " (" + coldVkeyFile + ")");
      }
    }
    // --- Optional FN-DSA-512 Leios vote key ---
    // A BLS vote key (the classical Leios credential pqnet writes beside the PQ keys on a
    // BLS-votes network) is not a PQ vote key: skip it rather than fail the whole pool load.
    // The PQ vote slot stays empty, exactly as when no vote file exists.
    PqWalletKeys.SigSkey voteKey = null;
    Path voteFile = dir.resolve(VOTE_SKEY);
    if (!Files.exists(voteFile)) {
      voteFile = dir.resolve(VOTE_SKEY_ALT);
    }
    if (Files.exists(voteFile)
        && !PqWalletKeys.readEnvelope(voteFile).type().equals("BLS12-381 Signing Key")) {
      voteKey = PqWalletKeys.parseSigSkeyFile(voteFile);
      if (voteKey.alg() != PqAlgId.FN_DSA_512) {
        throw new IOException(
            voteFile
                + " is a "
                + voteKey.alg().displayName()
                + " key; Leios vote keys are FN-DSA-512");
      }
    }
    return new PqPoolKeys(
        dir,
        kesFile,
        kesEnv.type(),
        kes,
        lavSeed,
        lavVkey,
        opcert.coldVkey(),
        opcert.signature(),
        opcert.counter(),
        opcert.kesPeriod(),
        voteKey);
  }

  private record OpcertFields(
      byte[] hotVkey, long counter, long kesPeriod, byte[] signature, byte[] coldVkey) {}

  /**
   * The TextEnvelope types a PQ operational certificate may carry: the classical cardano-cli
   * spelling bean-wallet writes, and the bursa/dingo PQ spelling ({@code
   * NodeOperationalCertificatePQ_EXPERIMENTAL}) pqnet-generated pool keys carry. The payload is
   * identical either way, so a pool keyed for a Dingo producer must also load here.
   */
  static final Set<String> OPCERT_TYPES =
      Set.of("NodeOperationalCertificate", "NodeOperationalCertificatePQ_EXPERIMENTAL");

  private static OpcertFields readOpcert(Path file) throws IOException {
    PqWalletKeys.Envelope env = PqWalletKeys.readEnvelope(file);
    if (!OPCERT_TYPES.contains(env.type())) {
      throw new IOException(
          file + " has type \"" + env.type() + "\", not a recognised operational certificate type");
    }
    CborReader r = new CborReader(MemorySegment.ofArray(env.cbor()));
    try {
      if (r.readArrayHeader() != 2 || r.readArrayHeader() != 4) {
        throw new IOException(
            file + ": operational certificate must be [[hot, counter, period, sig], cold]");
      }
      byte[] hot = CborSegments.bytes(r.readByteString());
      long counter = r.readUInt();
      long period = r.readUInt();
      byte[] sig = CborSegments.bytes(r.readByteString());
      byte[] cold = CborSegments.bytes(r.readByteString());
      if (r.hasRemaining()) {
        throw new IOException(file + ": trailing bytes after operational certificate");
      }
      return new OpcertFields(hot, counter, period, sig, cold);
    } catch (IOException e) {
      throw e;
    } catch (RuntimeException malformed) {
      throw new IOException(
          file + ": malformed operational certificate: " + malformed.getMessage(), malformed);
    }
  }

  // The stored-size formulae from PqWalletKeys (the variant follows the size).
  private static int kesVkSize(PqSum6Kes.Variant variant, int depth) {
    return variant == PqSum6Kes.Variant.PLAIN && depth == 0 ? 897 : 32;
  }

  private static int kesSkSize(PqSum6Kes.Variant variant, int depth) {
    int size = 32;
    for (int d = 1; d <= depth; d++) {
      size += 32 + 2 * kesVkSize(variant, d - 1);
    }
    return size;
  }

  private static PqSum6Kes.Variant variantForDataSize(byte[] data, Path file) throws IOException {
    for (PqSum6Kes.Variant variant : PqSum6Kes.Variant.values()) {
      if (data.length == kesSkSize(variant, PqSum6Kes.DEPTH)) {
        return variant;
      }
    }
    throw new IOException(
        file
            + ": KES secret data is "
            + data.length
            + " bytes, want "
            + kesSkSize(PqSum6Kes.Variant.PLAIN, PqSum6Kes.DEPTH)
            + " (plain) or "
            + kesSkSize(PqSum6Kes.Variant.HASHED_COMPACT, PqSum6Kes.DEPTH)
            + " (hashed compact)");
  }

  public Path dir() {
    return dir;
  }

  public Path kesSkeyFile() {
    return kesSkeyFile;
  }

  public String kesEnvelopeType() {
    return kesEnvelopeType;
  }

  /** The current KES key (at its current stored period). */
  public synchronized PqSum6Kes kes() {
    return kes;
  }

  /** The KES root verification key (raw 32 bytes, period-invariant) the OpCert authorizes. */
  public byte[] hotVkey() {
    return kes().publicKey();
  }

  public byte[] lavSigningSeed() {
    return lavSigningSeed.clone();
  }

  public byte[] lavVkeyObject() {
    return lavVkeyObject.clone();
  }

  public byte[] coldVkeyObject() {
    return coldVkeyObject.clone();
  }

  /** The pool id: Blake2b-224 of the cold verification key object. */
  public byte[] poolId() {
    return Blake2b.hash224(coldVkeyObject);
  }

  /**
   * The pool id of the pool keyed in {@code dir}, read WITHOUT loading (and cross-checking) the
   * full PQ signing material — the lightweight identity lookup {@code NodeBootstrap.ownPoolIds}
   * needs for ledger-peer self-exclusion, where the classical {@code PoolKeys.loadFrom} fails on a
   * PQ dir at its first file ({@code kes.skey} is a CBOR array, not the byte string the classical
   * loader reads: "expected major type 2 but found major type 4"). The cold key is taken from a
   * PQ-spelled {@code cold.vkey} when one is present ({@code
   * StakePoolVerificationKeyPQ_…_EXPERIMENTAL}), else from the operational certificate's trailing
   * cold-key element — the same bytes {@link #poolId()} hashes, so the two agree on a PQ dir (and
   * on a classical one, whose opcert cold element is the raw 32-byte key).
   */
  public static byte[] poolIdFromDir(Path dir) throws IOException {
    Path coldVkeyFile = dir.resolve(COLD_VKEY);
    if (Files.exists(coldVkeyFile)
        && PqWalletKeys.readEnvelope(coldVkeyFile).type().contains("VerificationKeyPQ_")) {
      byte[] object = PqWalletKeys.parseSigVkeyFile(coldVkeyFile, new PqAlgId[1], new String[1]);
      return Blake2b.hash224(object);
    }
    return Blake2b.hash224(readOpcert(dir.resolve(OPCERT)).coldVkey());
  }

  public long ocertCounter() {
    return ocertCounter;
  }

  /** The absolute KES period the OpCert starts at (genesis/opcert numbering). */
  public long ocertKesPeriod() {
    return ocertKesPeriod;
  }

  public byte[] ocertSignatureObject() {
    return ocertSignatureObject.clone();
  }

  /** The FN-DSA-512 Leios vote key, or {@code null} when the pool carries none. */
  public PqWalletKeys.SigSkey voteKey() {
    return voteKey;
  }

  /**
   * Evolve the KES key forward to {@code targetStoredPeriod} and atomically persist it; returns the
   * signing key at that period. Evolving erases each prior period.
   */
  public synchronized PqSum6Kes evolveKesTo(long targetStoredPeriod) throws IOException {
    kes = PqKesStore.evolveAndPersist(kesSkeyFile, kesEnvelopeType, kes, targetStoredPeriod);
    return kes;
  }

  /** Re-read the key directory (the SIGHUP reload path) under the same network config. */
  public PqPoolKeys reload(PqConfig config) throws IOException {
    return loadFrom(dir, config);
  }

  @Override
  public String toString() {
    return "PqPoolKeys[dir="
        + dir
        + ", kesPeriod="
        + kes().period()
        + ", ocertCounter="
        + ocertCounter
        + ", ocertKesPeriod="
        + ocertKesPeriod
        + ", hasVoteKey="
        + (voteKey != null)
        + "]";
  }
}
