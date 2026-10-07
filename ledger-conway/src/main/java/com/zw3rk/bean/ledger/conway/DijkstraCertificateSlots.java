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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The two trailing certificate slots of a Dijkstra {@code block_body}, decoded the way the Haskell
 * block-body decoder decodes them (decoder version 12, the Dijkstra era's {@code eraProtVerLow}).
 *
 * <p>Upstream reads both slots with {@code decodeNullStrictMaybe decCBOR}, so a body whose
 * certificate cannot be decoded is not a block at all, however few transactions it carries
 * (cardano-ledger {@code d93c654699c8f10c883a625168f65dd387abc695}, {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/BlockBody/Internal.hs:198-206}):
 *
 * <ul>
 *   <li><b>Leios slot</b> — {@code null} or a {@code LeiosCert}, {@code decodeRecordNamed
 *       "LeiosCert" (const 2)} of a signers bitfield and a signature ({@code
 *       libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:710-734}). The
 *       record is a definite 2-array, or an indefinite array closed after two items ({@code
 *       Decoder.hs:690-699}). The signers are a byte string, definite or indefinite with the chunks
 *       concatenated: the {@code BitField} decoder is {@code BitField <$> decCBOR} ({@code
 *       DecCBOR.hs:715-716}) over {@code DecCBOR Prim.ByteArray} ({@code DecCBOR.hs:437-438}),
 *       which is {@code decodeByteArray} ({@code Decoder.hs:1379-1385}); at most {@value
 *       #MAX_SIGNER_BYTES} bytes: {@code maxLeiosCertSignersBytes = (maxLeiosCommitteeSize + 7) /
 *       8} with {@code maxLeiosCommitteeSize = 2^16} (cardano-base {@code
 *       cardano-crypto-leios/src/Cardano/Crypto/Leios.hs:176-177} at {@code fbfb3f05d}). The
 *       signature is {@code SigDSIGN LeiosDSIGN}, {@code decodeFixedSized} ({@code
 *       Decoder.hs:365-366}) of a byte string, again definite or indefinite; {@code LeiosDSIGN =
 *       BLS12381MinSigDSIGN}, whose signature is a compressed G1 point of {@value #SIGNATURE_BYTES}
 *       bytes ({@code cardano-crypto-class/src/Cardano/Crypto/DSIGN/BLS12381/Internal.hs}, {@code
 *       FixedSizeCodec}, {@code FixedSize = CompressedPointSize (DualCurve curve)}).
 *   <li><b>Peras slot</b> — {@code null} or a {@code PerasCert}, a {@code newtype} over {@code
 *       ByteArray} with a derived {@code DecCBOR} ({@code Internal.hs:222-224}): a byte string,
 *       definite or indefinite at version 12 ({@code Decoder.hs:1379-1385}).
 * </ul>
 *
 * <p><b>The signature point check is injected.</b> Upstream's signature decoder also refuses a
 * 48-byte string that is not a compressed point of the prime-order subgroup G1, and it fails in the
 * decoder monad: {@code rawDecodeFixedSized} calls {@code blsUncompress} ({@code
 * cardano-crypto-class/src/Cardano/Crypto/DSIGN/BLS12381/Internal.hs:467-480}, {@code
 * cardano-crypto-class/src/Cardano/Crypto/EllipticCurve/BLS12_381/Internal.hs:949-963},
 * cardano-base {@code fbfb3f05d}, the revision consensus {@code 7db3f7c0} pins; the ledger pin's
 * own {@code 2b6a7721} was not readable offline). The identity point is admitted. The check needs
 * the BLS backend, which {@code ledger-conway} must not depend on ({@code
 * LedgerConwayDependencyBoundaryTest}), so {@code node-app} installs it once at boot ({@link
 * #install}), as it does the proof-of-possession verifier of {@link LeiosKeyRegistrationRule}
 * (D-POP).
 *
 * <p><b>With no check installed the point is not verified, and that is logged once</b> — fail-open,
 * deliberately and for the D-POP reason: a fail-closed default would turn one unwired process into
 * a refusal of every certificate on chain, which stops the follow. Only the size and the shape are
 * enforced there. Only {@code BootConfigStage} installs it: the replay and bench mains ({@code
 * MultiEraStakingReplay}, {@code ParallelSettledReplay}) and the dataset test JVM run without it,
 * as they read blocks the live path has already admitted or a corpus whose certificates are all
 * valid G1 points.
 *
 * <p>Both readers throw {@link IllegalStateException} naming the slot, the same refusal a bad
 * transaction-array shape gets in {@link ConwayBlockBody#decodeNonSegregated(byte[], int)}. The
 * decoded certificate is not kept: observers take the certificate from the raw body bytes.
 */
public final class DijkstraCertificateSlots {

  private static final System.Logger LOG =
      System.getLogger(DijkstraCertificateSlots.class.getName());

  /** Whether 48 bytes are a compressed BLS12-381 G1 point (encoding, curve and subgroup). */
  @FunctionalInterface
  public interface SignaturePointCheck {
    /** Whether {@code compressed48} decodes as a point of G1. */
    boolean isG1Point(byte[] compressed48);
  }

  /** The process-wide check {@code node-app} installs at boot, or {@code null}. */
  private static final AtomicReference<SignaturePointCheck> INSTALLED = new AtomicReference<>();

  /** One warning per process when a certificate meets no check. */
  private static final AtomicBoolean WARNED_UNWIRED = new AtomicBoolean();

  /** {@code (maxLeiosCommitteeSize + 7) / 8} with {@code maxLeiosCommitteeSize = 65536}. */
  static final int MAX_SIGNER_BYTES = (65_536 + 7) / 8;

  /** A compressed BLS12-381 G1 point, the {@code MinSig} signature size. */
  static final int SIGNATURE_BYTES = 48;

  private static final int NULL_MAJOR = 7;

  private DijkstraCertificateSlots() {}

  /** Install the process-wide signature point check. {@code node-app} calls this once at boot. */
  public static void install(SignaturePointCheck check) {
    INSTALLED.set(check);
  }

  /** The installed process-wide check, or {@code null} when none is installed. */
  public static SignaturePointCheck installed() {
    return INSTALLED.get();
  }

  /** Drop the installed check. <b>Tests only.</b> */
  public static void resetForTesting() {
    INSTALLED.set(null);
  }

  /**
   * Consume the {@code leios_certificate / nil} slot, refusing what the Haskell decoder refuses.
   */
  static void readLeios(CborReader r) {
    if (readNullIfPresent(r, "leios_certificate")) {
      return;
    }
    long fields = readArrayHeader(r, "leios_certificate");
    if (fields >= 0 && fields != 2) {
      throw new IllegalStateException(
          "Dijkstra leios_certificate must be a 2-element array, got " + fields + " elements");
    }
    long signers = byteSize(r, "leios_certificate signers");
    if (signers > MAX_SIGNER_BYTES) {
      throw new IllegalStateException(
          "Dijkstra leios_certificate signers of "
              + signers
              + " bytes exceeds the maximum of "
              + MAX_SIGNER_BYTES);
    }
    byte[] signature = byteString(r, "leios_certificate signature");
    if (signature.length != SIGNATURE_BYTES) {
      throw new IllegalStateException(
          "Dijkstra leios_certificate signature must be "
              + SIGNATURE_BYTES
              + " bytes, got "
              + signature.length);
    }
    requireG1Point(signature);
    if (fields < 0 && !r.tryReadBreak()) {
      throw new IllegalStateException("Dijkstra leios_certificate carries more than 2 elements");
    }
  }

  /** Refuse a signature the installed check says is not a G1 point; log once when none is. */
  private static void requireG1Point(byte[] signature) {
    SignaturePointCheck check = INSTALLED.get();
    if (check == null) {
      if (WARNED_UNWIRED.compareAndSet(false, true)) {
        LOG.log(
            System.Logger.Level.WARNING,
            "a Dijkstra leios_certificate was admitted WITHOUT checking that its signature is a"
                + " BLS12-381 G1 point: no check is wired. bean may therefore accept a block the"
                + " network refuses. node-app installs one at boot via"
                + " DijkstraCertificateSlots.install");
      }
      return;
    }
    if (!check.isG1Point(signature)) {
      throw new IllegalStateException(
          "Dijkstra leios_certificate signature is not a compressed BLS12-381 G1 point");
    }
  }

  /**
   * Consume the {@code peras_certificate / nil} slot, refusing what the Haskell decoder refuses.
   */
  static void readPeras(CborReader r) {
    if (!readNullIfPresent(r, "peras_certificate")) {
      byteSize(r, "peras_certificate");
    }
  }

  private static boolean readNullIfPresent(CborReader r, String slot) {
    try {
      if (r.peekMajorType() == NULL_MAJOR) {
        r.readNull(); // any other simple value is not null, and no certificate decoder takes one
        return true;
      }
      return false;
    } catch (RuntimeException e) {
      throw new IllegalStateException("Dijkstra " + slot + " is malformed: " + e.getMessage(), e);
    }
  }

  private static long readArrayHeader(CborReader r, String slot) {
    try {
      return r.readArrayHeader();
    } catch (RuntimeException e) {
      throw new IllegalStateException(
          "Dijkstra " + slot + " must be an array: " + e.getMessage(), e);
    }
  }

  private static long byteSize(CborReader r, String what) {
    try {
      return r.readByteString().byteSize();
    } catch (RuntimeException e) {
      throw new IllegalStateException(
          "Dijkstra " + what + " must be a byte string: " + e.getMessage(), e);
    }
  }

  private static byte[] byteString(CborReader r, String what) {
    try {
      return r.readByteString().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
    } catch (RuntimeException e) {
      throw new IllegalStateException(
          "Dijkstra " + what + " must be a byte string: " + e.getMessage(), e);
    }
  }
}
