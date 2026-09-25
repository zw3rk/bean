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

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.StrictCborReader;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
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

  private static final System.Logger LOG = System.getLogger(HeaderValidator.class.getName());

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
    // No registered VRF key hash supplied: the caller does not know the issuer's on-chain VRF key
    // (it was absent from the distribution in force, or this call site has no distribution at all).
    // Step 3's binding is then skipped — see the overload below.
    return verify(
        header,
        epochNonce,
        sigma,
        activeSlotCoeff,
        slotsPerKesPeriod,
        maxKesEvolutions,
        checkLeadership,
        null);
  }

  /**
   * As above, plus the Praos VRF <b>key binding</b> (#202 / K-VRFBIND): when {@code
   * registeredVrfKeyHash} is non-null, the VRF verification key carried in the header must hash to
   * it, as upstream's {@code doValidateVRFSignature} requires
   * ({@code vrfHKStake == VRF.hashVerKeyVRF vrfK ?! VRFKeyWrongVRFKey}).
   *
   * <p>Without this the remaining chain never ties the header's VRF keypair to the one the pool
   * registered, so a pool holding its own cold and KES keys could grind VRF keypairs offline and
   * sign with whichever one wins the slot — a chain every honest node rejects and bean followed.
   *
   * <p>The binding is deliberately <b>independent of {@code checkLeadership}</b>: a VRF key that is
   * not the registered one is a forgery whether or not σ is being asserted, and refusing it carries
   * none of the marginal-σ false-reject risk that gates the leadership flip.
   *
   * <p>{@code null} means "no registered hash known" and preserves the pre-#202 behaviour exactly.
   * That is <em>not</em> an oversight: turning an issuer's absence from the stake distribution into
   * a rejection is upstream's separate {@code VRFKeyUnknown} check, and that one is a follow-path
   * rejection policy change gated behind {@code lode/plan/leadership-enforcement-flip.md} (the #156
   * rollout, which wedged mainnet for 9.5 days when related σ strictness was last enabled).
   */
  public static boolean verify(
      byte[] header,
      byte[] epochNonce,
      Ratio sigma,
      Ratio activeSlotCoeff,
      long slotsPerKesPeriod,
      int maxKesEvolutions,
      boolean checkLeadership,
      byte[] registeredVrfKeyHash) {
    Optional<DecodedHeader> decoded = decodeHeader(header);
    if (decoded.isEmpty()) {
      if (DIAG) {
        LOG.log(System.Logger.Level.WARNING, "[hdr-diag] REJECT MALFORMED (undecodable header)");
      }
      return false; // malformed header (a negative slot, a wrong-size ocert key, bad CBOR)
    }
    DecodedHeader d = decoded.get();

    // 1. The cold key authorized the hot KES key.
    OperationalCert ocert =
        new OperationalCert(d.hotKesVkey(), d.counter(), d.ocertKesPeriod(), d.ocertSigma());
    if (!ocert.verify(d.issuerVkey())) {
      if (DIAG) {
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "[hdr-diag] REJECT slot %d OCERT (cold key did not authorize the hot KES key)",
                d.slot()));
      }
      return false;
    }
    // 2. KES period window + signature over the header_body. floorDiv (not /) to match ForgeLoop's
    // period math — identical for slot >= 0, but consistent at the boundary if a slot were
    // negative.
    long blockKesPeriod = Math.floorDiv(d.slot(), slotsPerKesPeriod);
    if (!ocert.withinWindow(blockKesPeriod, Math.min(maxKesEvolutions, Sum6Kes.PERIODS))) {
      if (DIAG) {
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "[hdr-diag] REJECT slot %d KES-WINDOW (blockKesPeriod %d outside the opcert"
                    + " window, ocertKesPeriod %d, maxEvol %d)",
                d.slot(),
                blockKesPeriod,
                d.ocertKesPeriod(),
                Math.min(maxKesEvolutions, Sum6Kes.PERIODS)));
      }
      return false;
    }
    int keyPeriod = Math.toIntExact(blockKesPeriod - d.ocertKesPeriod());
    if (!Sum6Kes.verify(d.hotKesVkey(), keyPeriod, d.headerBody(), d.kesSignature())) {
      if (DIAG) {
        LOG.log(
            System.Logger.Level.WARNING,
            String.format("[hdr-diag] REJECT slot %d KES-SIG (keyPeriod %d)", d.slot(), keyPeriod));
      }
      return false;
    }
    // 3a. #202: the header's VRF verification key is the one the pool registered. Checked BEFORE
    // the proof so a ground-key header is refused on identity, not on arithmetic — and so the
    // diagnostic names the real reason. Skipped when the caller has no registered hash (see the
    // javadoc: that is upstream's VRFKeyUnknown, gated separately).
    if (registeredVrfKeyHash != null
        && !Arrays.equals(Blake2b.hash256(d.vrfVkey()), registeredVrfKeyHash)) {
      if (DIAG) {
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "[hdr-diag] REJECT slot %d VRF-KEY-BINDING (header VRF key hashes to %s…, pool"
                    + " registered %s…) — VRFKeyWrongVRFKey",
                d.slot(),
                HexFormat.of().formatHex(Blake2b.hash256(d.vrfVkey()), 0, 8),
                HexFormat.of()
                    .formatHex(registeredVrfKeyHash, 0, Math.min(8, registeredVrfKeyHash.length))));
      }
      return false;
    }
    // 3. The VRF certificate is valid for this slot and yields the carried output.
    Optional<byte[]> output =
        Vrf.verify(d.vrfVkey(), LeaderElection.vrfInput(d.slot(), epochNonce), d.vrfProof());
    if (output.isEmpty() || !Arrays.equals(output.get(), d.vrfOutput())) {
      if (DIAG) {
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "[hdr-diag] REJECT slot %d VRF (proof-valid=%b output-matches=%b) — epochNonce"
                    + " %s…",
                d.slot(),
                output.isPresent(),
                output.isPresent() && Arrays.equals(output.get(), d.vrfOutput()),
                HexFormat.of().formatHex(epochNonce, 0, Math.min(8, epochNonce.length))));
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
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "[hdr-diag] REJECT slot %d LEADERSHIP (leader value not below the σ threshold;"
                  + " σ=%s f=%s leaderValue=%s vrfOutput=%s)",
              d.slot(),
              sigma,
              activeSlotCoeff,
              leaderValue.toString(16),
              HexFormat.of().formatHex(d.vrfOutput())));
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
   * Decode {@code [header_body, kes_signature]} and the 10- or 12-field {@code header_body} into
   * the fields {@link #verify} needs. Empty when the header is structurally malformed — the
   * decode-boundary checks, kept apart from the cryptographic trust-chain checks.
   *
   * <p><b>This method must be TOTAL over peer-supplied bytes</b> (BEAN-AR-20260818-09 / AR2-09).
   * Every other input {@link #verify} hands to a cryptographic primitive is already length-guarded
   * to a {@code false} verdict — {@code Ed25519.verify} (issuer cold key, ocert signature), {@code
   * Vrf.verify} (VRF key, proof) and {@code Sum6Kes.verify} (hot KES key, KES signature) all return
   * false rather than throw. The ocert hot KES key was the exception: {@code OperationalCert}'s
   * compact constructor throws {@link IllegalArgumentException} for anything other than 32 bytes,
   * and {@code verify} built one straight from the wire. An escaping exception is not a stricter
   * verdict, it is <em>no</em> verdict, and both callers are written around a boolean:
   *
   * <ul>
   *   <li>multi-peer — {@code CandidateFragment.extend} → {@code MultiPeerFollower}'s {@code
   *       failOpenOrBan}: a {@code false} bans a lone adversary (or trips the #77 quorum fail-open
   *       for a likely bean bug), while a throw unwinds past both, all the way to {@code runPeer}'s
   *       {@code catch (RuntimeException disconnect)} — no ban entry, no reject evidence, just a
   *       reconnect. One registered peer could replay the same header forever at backoff rate;
   *   <li>single-peer — {@code PeerHeaderValidator.verify} evolves its epoch nonce to the header's
   *       epoch <em>before</em> the crypto chain and restores it on a rejection ("a rejected header
   *       must not advance the nonce"); {@code HeaderMonitor.check} evolves the same way. A throw
   *       skips that restore, so a header that was never validated leaves the maintained η — and a
   *       monotone {@code currentEpoch} — advanced, and every later legitimate header is scored
   *       against the wrong epoch nonce.
   * </ul>
   *
   * <p>So the ocert key size is checked here, at the wire boundary, exactly as the structural rule
   * states it: {@code operational_cert = [hot_vkey : kes_vkey, …]} with {@code kes_vkey = bytes
   * .size 32} (golden {@code dijkstra.cddl:80-87}; {@code Sum6Kes.VERIFICATION_KEY_SIZE} on bean's
   * own encode side, and {@code Sum6Kes.verify} already refuses any other size). Nothing broader is
   * asserted: a 32-byte key is admitted whatever it contains, and the verdict stays with the
   * cryptographic checks. {@code OperationalCert}'s own invariant is deliberately left throwing —
   * it guards bean's <em>forge</em> side, where a wrong-size key is a local configuration fault.
   *
   * <p>The {@link CborException} catch covers the same defect for the fields the network decoder
   * skipped rather than typed. {@code BlockHeader.readPraosFields} — which runs first, and whose
   * success is why {@code verify} is reached at all — uses {@code skipValue()} for {@code
   * vrf_vkey}, the VRF proof, {@code hot_vkey}, {@code kes_period} and {@code sigma}, so a header
   * carrying, say, a {@code uint} where the VRF key belongs reaches this decode and raises out of
   * {@code readByteString}. That is the identical escape with the identical consequences. It is
   * caught here and nowhere else: the scope is this decode, never the crypto chain, so a fault
   * inside a cryptographic primitive still propagates. A header the network accepts is by
   * construction a well-formed Conway header and cannot reach the catch; were bean's own decoder
   * ever wrong about one, the resulting {@code false} is what the follow path's fail-open machinery
   * is built to detect and alert on, whereas today's escaping throw is silent.
   */
  /**
   * Whether {@code header} passes {@link #verify}'s structural decode — the wire-shape half of the
   * verdict, apart from every cryptographic check. For tests that pin real headers as well-formed
   * without holding the epoch nonce their VRF proof needs.
   */
  static boolean isWellFormed(byte[] header) {
    return decodeHeader(header).isPresent();
  }

  private static Optional<DecodedHeader> decodeHeader(byte[] header) {
    try {
      return readHeaderFields(header);
    } catch (CborException notAConwayHeader) {
      return Optional.empty();
    }
  }

  /**
   * {@link #decodeHeader}'s body; raises {@link CborException} on bytes that are not a header.
   *
   * <p>Every array arity is enforced (review finding D-HDRARITY), by the same rules as {@code
   * BlockHeader.readPraosFields}: the header, {@code vrf_cert}, {@code operational_cert} and {@code
   * protocol_version} are {@code decodeRecordNamed} records of 2 / 2 / 4 / 2, and {@code
   * header_body} has 10 or 12 fields ({@link BlockHeader#readHeaderBodyArity}). Otherwise a field
   * appended inside the KES-signed region passes every cryptographic check below and the header
   * verifies, although no upstream node can decode it.
   */
  private static Optional<DecodedHeader> readHeaderFields(byte[] header) {
    CborReader r = new CborReader(MemorySegment.ofArray(header));
    StrictCborReader sr = new StrictCborReader(r);
    boolean headerIndefinite = sr.readRecordHeader(2); // [header_body, kes_signature]
    byte[] headerBody = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    byte[] kesSignature = CborSegments.bytes(r.readByteString());
    sr.readRecordEnd(headerIndefinite);

    CborReader h = new CborReader(MemorySegment.ofArray(headerBody));
    StrictCborReader sh = new StrictCborReader(h);
    long bodyArity = BlockHeader.readHeaderBodyArity(h); // 10- or 12-field header_body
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
    byte[] issuerVkey = CborSegments.bytes(h.readByteString()); // 3 (cold vkey)
    byte[] vrfVkey = CborSegments.bytes(h.readByteString()); // 4
    boolean vrfIndefinite = sh.readRecordHeader(2); // 5 vrf_cert = [output, proof]
    byte[] vrfOutput = CborSegments.bytes(h.readByteString());
    byte[] vrfProof = CborSegments.bytes(h.readByteString());
    sh.readRecordEnd(vrfIndefinite);
    h.readUInt(); // 6 block_body_size
    h.readByteString(); // 7 block_body_hash
    boolean ocertIndefinite = sh.readRecordHeader(4); // 8 operational_cert
    byte[] hotKesVkey = CborSegments.bytes(h.readByteString());
    if (hotKesVkey.length != Sum6Kes.VERIFICATION_KEY_SIZE) {
      // `kes_vkey = bytes .size 32` — a structural rule, not a cryptographic judgement. Refused
      // here so the OperationalCert built below (which throws on any other size) never sees a size
      // the wire chose. See this method's contract.
      return Optional.empty();
    }
    long counter = h.readUInt();
    long ocertKesPeriod = h.readUInt();
    byte[] ocertSigma = CborSegments.bytes(h.readByteString());
    sh.readRecordEnd(ocertIndefinite);
    // field 9 (protocol_version) is not needed here, but its shape is part of the header's.
    boolean versionIndefinite = sh.readRecordHeader(2);
    h.readUInt(); // major
    h.readUInt(); // minor
    sh.readRecordEnd(versionIndefinite);
    BlockHeader.readHeaderBodyTail(h, bodyArity); // 10-11 the Leios extension, when present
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
