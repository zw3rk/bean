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
package com.zw3rk.bean.consensus;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.sodium.SodiumVrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Optional;

/**
 * Praos block-header validation — the verify side that pairs with {@link BlockForge}. Given a
 * header and the epoch context (nonce, the issuer's relative stake {@code σ}, the active-slot
 * coefficient {@code f}, and the slots-per-KES-period), it checks the full chain of trust a node
 * applies to a peer's header:
 *
 * <ol>
 *   <li>the operational cert: the issuer's cold key authorized the hot KES key, and the block's KES
 *       period is within the cert's evolution window;
 *   <li>the KES signature over the {@code header_body}, at the period {@code blockKesPeriod −
 *       ocertKesPeriod};
 *   <li>the VRF certificate: valid for the header's VRF key and slot input, with its output
 *       matching the carried output;
 *   <li>leadership: the leader value derived from the VRF output is below the stake threshold.
 * </ol>
 *
 * <p>This validates the header's internal cryptographic consistency and leadership. The external
 * bindings (the issuer is a registered pool, its registered VRF key equals the header's) are a
 * ledger-state lookup layered on top. (Placed with the Praos pieces; a consensus module is the
 * eventual home.)
 */
public final class HeaderValidator {

  private HeaderValidator() {}

  /**
   * #149 diagnostic: when {@code -Dcardano.bean.header.diag=true}, {@link #verify} names the exact
   * failing sub-check (ocert / KES-window / KES-sig / VRF / leadership) on a reject — the validator
   * is otherwise silent, so a multi-peer false-reject of a canonical block (which bans every peer
   * and wedges the follow) gives no reason. Off by default (zero hot-path cost); read once at load.
   */
  private static final boolean DIAG = Boolean.getBoolean("cardano.bean.header.diag");

  /**
   * Verify a Conway header ({@code [header_body, kes_signature]}). Returns {@code false} on any
   * failed check.
   */
  public static boolean verify(
      byte[] header,
      byte[] epochNonce,
      Ratio sigma,
      Ratio activeSlotCoeff,
      long slotsPerKesPeriod) {
    // No genesis maxKESEvolutions given: fall back to the KES scheme's structural capacity. The
    // overload below takes the genesis bound (62) the network enforces (CONS-7).
    return verify(header, epochNonce, sigma, activeSlotCoeff, slotsPerKesPeriod, Sum6Kes.PERIODS);
  }

  /**
   * As {@link #verify(byte[], byte[], Ratio, Ratio, long)}, but with the genesis {@code
   * maxKESEvolutions} (62 on Cardano mainnet/preview/preprod) bounding the operational-cert
   * evolution window, rather than the KES scheme's structural {@code Sum6Kes.PERIODS} (64). A
   * header at KES key-period ≥ this bound is rejected as the node does ({@code KESAfterEndOCERT}).
   */
  public static boolean verify(
      byte[] header,
      byte[] epochNonce,
      Ratio sigma,
      Ratio activeSlotCoeff,
      long slotsPerKesPeriod,
      int maxKesEvolutions) {
    return verify(
        header, epochNonce, sigma, activeSlotCoeff, slotsPerKesPeriod, maxKesEvolutions, true);
  }

  /**
   * As above, but {@code checkLeadership=false} stops after the operational-cert, KES-signature and
   * VRF-certificate checks (steps 1–3) and skips the leader-stake threshold (step 4). The first
   * three need only the header's own keys and the epoch nonce; the leadership threshold
   * additionally needs the issuer's relative stake {@code σ}. A follower that has the evolved epoch
   * nonce but not the per-epoch stake distribution can thus still verify a header's cryptographic
   * forgery-resistance (the ocert/KES/VRF chain) without asserting leadership — used by the CONS-1
   * header monitor past the snapshot epoch. {@code sigma} is ignored when {@code checkLeadership}
   * is false.
   */
  public static boolean verify(
      byte[] header,
      byte[] epochNonce,
      Ratio sigma,
      Ratio activeSlotCoeff,
      long slotsPerKesPeriod,
      int maxKesEvolutions,
      boolean checkLeadership) {
    Optional<DecodedHeader> decoded = decodeHeader(header);
    if (decoded.isEmpty()) {
      if (DIAG) {
        System.err.println("[hdr-diag] REJECT MALFORMED (undecodable header)");
      }
      return false; // malformed header (e.g. a negative slot)
    }
    DecodedHeader d = decoded.get();

    // 1. The cold key authorized the hot KES key.
    OperationalCert ocert =
        new OperationalCert(d.hotKesVkey(), d.counter(), d.ocertKesPeriod(), d.ocertSigma());
    if (!ocert.verify(d.issuerVkey())) {
      if (DIAG) {
        System.err.printf(
            "[hdr-diag] REJECT slot %d OCERT (cold key did not authorize the hot KES key)%n",
            d.slot());
      }
      return false;
    }
    // 2. KES period window + signature over the header_body. floorDiv (not /) to match ForgeLoop's
    // period math — identical for slot >= 0, but consistent at the boundary if a slot were
    // negative.
    long blockKesPeriod = Math.floorDiv(d.slot(), slotsPerKesPeriod);
    if (!ocert.withinWindow(blockKesPeriod, Math.min(maxKesEvolutions, Sum6Kes.PERIODS))) {
      if (DIAG) {
        System.err.printf(
            "[hdr-diag] REJECT slot %d KES-WINDOW (blockKesPeriod %d outside the opcert window,"
                + " ocertKesPeriod %d, maxEvol %d)%n",
            d.slot(),
            blockKesPeriod,
            d.ocertKesPeriod(),
            Math.min(maxKesEvolutions, Sum6Kes.PERIODS));
      }
      return false;
    }
    int keyPeriod = Math.toIntExact(blockKesPeriod - d.ocertKesPeriod());
    if (!Sum6Kes.verify(d.hotKesVkey(), keyPeriod, d.headerBody(), d.kesSignature())) {
      if (DIAG) {
        System.err.printf(
            "[hdr-diag] REJECT slot %d KES-SIG (keyPeriod %d)%n", d.slot(), keyPeriod);
      }
      return false;
    }
    // 3. The VRF certificate is valid for this slot and yields the carried output.
    Optional<byte[]> output =
        SodiumVrf.verify(d.vrfVkey(), LeaderElection.vrfInput(d.slot(), epochNonce), d.vrfProof());
    if (output.isEmpty() || !Arrays.equals(output.get(), d.vrfOutput())) {
      if (DIAG) {
        System.err.printf(
            "[hdr-diag] REJECT slot %d VRF (proof-valid=%b output-matches=%b) — epochNonce %s…%n",
            d.slot(),
            output.isPresent(),
            output.isPresent() && Arrays.equals(output.get(), d.vrfOutput()),
            HexFormat.of().formatHex(epochNonce, 0, Math.min(8, epochNonce.length)));
      }
      return false;
    }
    // 4. The leader value clears the stake threshold (σ-dependent; skipped when not checking
    // leadership — e.g. past the snapshot epoch where the per-epoch stake distribution is not yet
    // maintained).
    if (!checkLeadership) {
      return true;
    }
    java.math.BigInteger leaderValue = LeaderElection.leaderValue(d.vrfOutput());
    boolean led = LeaderElection.isLeader(leaderValue, sigma, activeSlotCoeff);
    if (DIAG && !led) {
      // #158: print the exact leadership inputs so a marginal false-reject can be localised offline
      // —
      // the vrfOutput fully determines leaderValue (bytesToNatural(Blake2b256("L"‖vrfOutput))), and
      // (σ, f) the threshold 1−(1−f)^σ. Recomputing both at high precision separates a leader-value
      // bug from a NonIntegral/taylorExpCmp boundary-band precision flip.
      System.err.printf(
          "[hdr-diag] REJECT slot %d LEADERSHIP (leader value not below the σ threshold; σ=%s f=%s"
              + " leaderValue=%s vrfOutput=%s)%n",
          d.slot(),
          sigma,
          activeSlotCoeff,
          leaderValue.toString(16),
          HexFormat.of().formatHex(d.vrfOutput()));
    }
    return led;
  }

  /**
   * The fields of a Conway {@code [header_body, kes_signature]} the trust-chain checks consume,
   * decoded once. A private, single-use carrier that never escapes {@link #verify}; the byte[]
   * fields are intentionally <em>not</em> defensively copied (per-block hot path, no aliasing
   * risk).
   */
  private record DecodedHeader(
      long slot,
      byte[] issuerVkey,
      byte[] vrfVkey,
      byte[] vrfOutput,
      byte[] vrfProof,
      byte[] hotKesVkey,
      long counter,
      long ocertKesPeriod,
      byte[] ocertSigma,
      byte[] headerBody,
      byte[] kesSignature) {}

  /**
   * Decode {@code [header_body, kes_signature]} and the 10-field {@code header_body} into the
   * fields {@link #verify} needs. Empty when the header is structurally malformed (a negative slot)
   * — the one decode-boundary check, kept apart from the cryptographic trust-chain checks.
   */
  private static Optional<DecodedHeader> decodeHeader(byte[] header) {
    CborReader r = new CborReader(MemorySegment.ofArray(header));
    r.readArrayHeader(); // [header_body, kes_signature]
    byte[] headerBody = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    byte[] kesSignature = r.readByteString().toArray(ValueLayout.JAVA_BYTE);

    CborReader h = new CborReader(MemorySegment.ofArray(headerBody));
    h.readArrayHeader(); // 10-field header_body
    h.readUInt(); // 0 block_number
    long slot = h.readUInt(); // 1 slot
    if (slot < 0) {
      return Optional.empty(); // slot must be non-negative
    }
    if (h.peekMajorType() == 7) {
      h.readNull(); // 2 prev_hash = null (genesis)
    } else {
      h.readByteString(); // 2 prev_hash
    }
    byte[] issuerVkey = h.readByteString().toArray(ValueLayout.JAVA_BYTE); // 3 (cold vkey)
    byte[] vrfVkey = h.readByteString().toArray(ValueLayout.JAVA_BYTE); // 4
    h.readArrayHeader(); // 5 vrf_cert = [output, proof]
    byte[] vrfOutput = h.readByteString().toArray(ValueLayout.JAVA_BYTE);
    byte[] vrfProof = h.readByteString().toArray(ValueLayout.JAVA_BYTE);
    h.readUInt(); // 6 block_body_size
    h.readByteString(); // 7 block_body_hash
    h.readArrayHeader(); // 8 operational_cert
    byte[] hotKesVkey = h.readByteString().toArray(ValueLayout.JAVA_BYTE);
    long counter = h.readUInt();
    long ocertKesPeriod = h.readUInt();
    byte[] ocertSigma = h.readByteString().toArray(ValueLayout.JAVA_BYTE);
    // field 9 (protocol_version) is not needed here.
    return Optional.of(
        new DecodedHeader(
            slot,
            issuerVkey,
            vrfVkey,
            vrfOutput,
            vrfProof,
            hotKesVkey,
            counter,
            ocertKesPeriod,
            ocertSigma,
            headerBody,
            kesSignature));
  }
}
