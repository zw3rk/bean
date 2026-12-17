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
import com.zw3rk.bean.consensus.leios.LeiosKeptLimitWatch;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.PqHeaderCodec;
import com.zw3rk.bean.network.protocols.chainsync.PraosHeaderCodec;
import com.zw3rk.bean.network.protocols.era.Era;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.LongFunction;
import java.util.function.LongUnaryOperator;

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
 * ledger-state lookup layered on top: the caller does the lookup and hands in what it found, the
 * issuer's {@code σ} and registered VRF key hash, or the fact that the issuer has no entry at all
 * ({@code issuerAbsent}, upstream's {@code VRFKeyUnknown}). A stake of zero is <em>not</em> a way
 * to say "no entry": a pool can be in the distribution with a stake of zero, and the leader value
 * is not what refuses an absent issuer. (Placed with the Praos pieces; a consensus module is the
 * eventual home.)
 *
 * <p>The rc-2026w41 Leios header checks ({@link #leiosHeaderChecks}) are a separate entry point:
 * they read the predecessor's state, which only a caller that applies headers in chain order keeps,
 * so the follow-path validators run them before calling {@link #verify}.
 */
public final class HeaderValidator {

  private static final System.Logger LOG = System.getLogger(HeaderValidator.class.getName());

  private HeaderValidator() {}

  /**
   * CN77: why a header was refused, named after upstream's {@code PraosValidationErr} constructors
   * ({@code Ouroboros/Consensus/Protocol/Praos.hs}); {@code MALFORMED} and {@code
   * BAD_KES_PARAMETERS} are bean's own decode / configuration refusals.
   */
  public enum Refusal {
    MALFORMED,
    BAD_KES_PARAMETERS,
    KES_BEFORE_START_OCERT,
    KES_AFTER_END_OCERT,
    INVALID_SIGNATURE_OCERT,
    INVALID_KES_SIGNATURE_OCERT,
    VRF_KEY_UNKNOWN,
    VRF_KEY_WRONG_VRF_KEY,
    VRF_KEY_BAD_PROOF,
    VRF_LEADER_VALUE_TOO_BIG
  }

  /** CN77: the first failing check of {@link #check} and its numbers, for logs and counters. */
  public record HeaderRefusal(Refusal reason, String detail) {}

  /** One header sub-check timed by {@link #verify} when a {@link Probe} is installed. */
  public enum HeaderPhase {
    /** The CBOR decode and structural accept. */
    DECODE,
    /** The VRF proof verification and output match (with the VRF-key binding hashes). */
    VRF,
    /** The hot-key KES signature. */
    KES,
    /** The KES-period window arithmetic and the cold-key opcert signature. */
    OPCERT,
    /** The leader-value and stake-threshold arithmetic. */
    LEADER
  }

  /**
   * The sink for one header's sub-check timings. Implemented by the validation-timers facility
   * (which owns the window accumulators); kept here, in {@code consensus}, so this static validator
   * needs no dependency on the node driver that owns the timers. Implementations must be
   * thread-safe: peer validators run one per peer thread.
   */
  public interface Probe {
    /** Attribute {@code nanos} of {@code phase} work. */
    void add(HeaderPhase phase, long nanos);
  }

  /**
   * The installed header probe, or {@code null}. A single process-wide slot (like {@link
   * com.zw3rk.bean.crypto.Vrf}'s backend): a measurement driver installs its probe around a run and
   * clears it after. While {@code null}, {@link #verify} pays one volatile read per header and no
   * clock.
   */
  private static volatile Probe probe;

  /** Install (or clear, with {@code null}) the header probe. Last writer wins. */
  public static void setProbe(Probe probe) {
    HeaderValidator.probe = probe;
  }

  /**
   * #149 diagnostic: when {@code -Dcardano.bean.header.diag=true}, {@link #verify} names the exact
   * failing sub-check (ocert / KES-window / KES-sig / VRF / leadership) on a reject — the validator
   * is otherwise silent, so a multi-peer false-reject of a canonical block (which bans every peer
   * and wedges the follow) gives no reason. Off by default (zero hot-path cost); read once at load.
   */
  private static final boolean DIAG = Boolean.getBoolean("cardano.bean.header.diag");

  /**
   * Escape hatch for {@link #kesSignatureValid}: {@code =false} accepts a KES signature over only
   * the non-canonical wire body again. Default (unset or any other value): refused, as upstream.
   */
  static final String KES_CANONICAL_ONLY_PROPERTY = "cardano.bean.kesCanonicalOnly";

  private static final java.util.concurrent.atomic.AtomicLong KES_WIRE_ONLY =
      new java.util.concurrent.atomic.AtomicLong();

  /**
   * Headers whose KES signature verified over a non-canonical wire body only (and not over the
   * canonical re-encoding), since start: refused by default, accepted only under the escape hatch.
   */
  public static long kesWireOnlyCount() {
    return KES_WIRE_ONLY.get();
  }

  /**
   * {@link #kesWireOnlyCount} in Prometheus text form, {@code bean_consensus_kes_wire_only_total}:
   * how many headers were refused (or, under {@code -Dcardano.bean.kesCanonicalOnly=false},
   * accepted) for a KES signature over the non-canonical wire body only.
   */
  public static String prometheus() {
    return "# HELP bean_consensus_kes_wire_only_total Headers whose KES signature verified over"
        + " the non-canonical wire body only, not the canonical re-encoding (cumulative; refused"
        + " as upstream does unless -Dcardano.bean.kesCanonicalOnly=false)\n"
        + "# TYPE bean_consensus_kes_wire_only_total counter\n"
        + "bean_consensus_kes_wire_only_total "
        + kesWireOnlyCount()
        + "\n";
  }

  /**
   * The {@code maxKESEvolutions} every published Cardano network's genesis sets (mainnet, preview,
   * preprod): 62, the bound upstream enforces as {@code praosMaxKESEvo} (KESAfterEndOCERT,
   * ouroboros-consensus 0ce94ef21 Protocol/Praos.hs:637). Not the KES scheme's structural capacity
   * {@code Sum6Kes.PERIODS} (64).
   */
  static final int PUBLISHED_MAX_KES_EVOLUTIONS = 62;

  /**
   * Verify a Conway header ({@code [header_body, kes_signature]}) under the published networks'
   * genesis KES bound {@link #PUBLISHED_MAX_KES_EVOLUTIONS}. Returns {@code false} on any failed
   * check. A caller with a genesis passes its {@code maxKESEvolutions} to the overload below.
   */
  public static boolean verify(
      byte[] header,
      byte[] epochNonce,
      Ratio sigma,
      Ratio activeSlotCoeff,
      long slotsPerKesPeriod) {
    // HC61: this used to default to Sum6Kes.PERIODS (64) and so admitted headers at KES periods
    // 62 and 63 that every upstream node refuses. Default to the genesis bound instead (CONS-7).
    return verify(
        header,
        epochNonce,
        sigma,
        activeSlotCoeff,
        slotsPerKesPeriod,
        PUBLISHED_MAX_KES_EVOLUTIONS);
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
   * it, as upstream's {@code doValidateVRFSignature} requires ({@code vrfHKStake ==
   * VRF.hashVerKeyVRF vrfK ?! VRFKeyWrongVRFKey}).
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
   * a rejection is upstream's separate {@code VRFKeyUnknown} check, which the caller asks for with
   * {@code issuerAbsent} (the widest overload below). Whether a path asserts it is that path's
   * rejection policy, gated by {@code lode/plan/leadership-enforcement-flip.md} (the #156 rollout,
   * which wedged mainnet for 9.5 days when related σ strictness was last enabled).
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
    return verify(
        header,
        epochNonce,
        sigma,
        activeSlotCoeff,
        slotsPerKesPeriod,
        maxKesEvolutions,
        checkLeadership,
        registeredVrfKeyHash,
        null);
  }

  /**
   * As above, with the operator's {@link VrfKeyBinding} posture for step 3a. {@code null} is {@link
   * VrfKeyBinding.Mode#ENFORCE}, which is exactly the 8-argument behaviour.
   */
  public static boolean verify(
      byte[] header,
      byte[] epochNonce,
      Ratio sigma,
      Ratio activeSlotCoeff,
      long slotsPerKesPeriod,
      int maxKesEvolutions,
      boolean checkLeadership,
      byte[] registeredVrfKeyHash,
      VrfKeyBinding binding) {
    return verify(
        header,
        epochNonce,
        sigma,
        activeSlotCoeff,
        slotsPerKesPeriod,
        maxKesEvolutions,
        checkLeadership,
        registeredVrfKeyHash,
        binding,
        false);
  }

  /**
   * As above, with the outcome of the caller's lookup of the issuer in the stake distribution in
   * force. {@code issuerAbsent} says the lookup found <b>no entry</b>; such a header is refused,
   * whatever {@code sigma}, {@code activeSlotCoeff} and {@code checkLeadership} are (defect C26).
   *
   * <p>The rule is upstream's {@code VRFKeyUnknown}, and it is not the leader threshold: {@code
   * case Map.lookup hk pd of Nothing -> throwError $ VRFKeyUnknown hk} comes first, and the
   * registered VRF key, the VRF proof and the leader value are looked at in the {@code Just} branch
   * only (cardano-ledger {@code a8202cd7f3}, {@code
   * libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Overlay.hs:203-214}, {@code
   * praosVrfChecks}; the Praos form is {@code doValidateVRFSignature}, ouroboros-consensus 3.0.1.0
   * {@code Protocol/Praos.hs:579-595}, run after the KES check).
   *
   * <p>It has to be a check of its own. Handing an absent issuer to step 4 as {@code σ = 0} is a
   * refusal only while the leader value refuses a stake of zero, and the ledger's does not at
   * {@code f = 1}: {@code checkLeaderNatValue} succeeds there without reading the stake ({@code
   * libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:381-388}). So {@code sigma} is
   * the stake of an issuer that <em>is</em> in the distribution, zero included, and a caller whose
   * lookup found nothing says so here.
   *
   * <p>The caller decides whether to assert it: one that has no distribution to judge against, or
   * whose posture is not to refuse on stake, passes {@code false} and gets the 9-argument
   * behaviour. Passed {@code true}, the refusal is unconditional.
   */
  public static boolean verify(
      byte[] header,
      byte[] epochNonce,
      Ratio sigma,
      Ratio activeSlotCoeff,
      long slotsPerKesPeriod,
      int maxKesEvolutions,
      boolean checkLeadership,
      byte[] registeredVrfKeyHash,
      VrfKeyBinding binding,
      boolean issuerAbsent) {
    Probe probe = HeaderValidator.probe;
    long decodeStart = probe != null ? System.nanoTime() : 0;
    Optional<PraosHeaderCodec.Header> decoded = decodeHeader(header);
    if (probe != null) {
      probe.add(HeaderPhase.DECODE, System.nanoTime() - decodeStart);
    }
    if (decoded.isEmpty()) {
      if (DIAG) {
        LOG.log(System.Logger.Level.WARNING, "[hdr-diag] REJECT MALFORMED (undecodable header)");
      }
      return false; // malformed header (a negative slot, a wrong-size ocert key, bad CBOR)
    }
    return check(
            decoded.get(),
            epochNonce,
            sigma,
            activeSlotCoeff,
            slotsPerKesPeriod,
            maxKesEvolutions,
            checkLeadership,
            registeredVrfKeyHash,
            binding,
            issuerAbsent)
        .isEmpty();
  }

  /** CN77: the typed-reason form of the byte-level {@code verify}; empty means accepted. */
  public static Optional<HeaderRefusal> check(
      byte[] header,
      byte[] epochNonce,
      Ratio sigma,
      Ratio activeSlotCoeff,
      long slotsPerKesPeriod,
      int maxKesEvolutions,
      boolean checkLeadership,
      byte[] registeredVrfKeyHash,
      VrfKeyBinding binding,
      boolean issuerAbsent) {
    Optional<PraosHeaderCodec.Header> decoded = decodeHeader(header);
    if (decoded.isEmpty()) {
      return refused(Refusal.MALFORMED, "undecodable header");
    }
    return check(
        decoded.get(),
        epochNonce,
        sigma,
        activeSlotCoeff,
        slotsPerKesPeriod,
        maxKesEvolutions,
        checkLeadership,
        registeredVrfKeyHash,
        binding,
        issuerAbsent);
  }

  /**
   * {@link #verify(byte[], byte[], Ratio, Ratio, long, int, boolean, byte[], VrfKeyBinding,
   * boolean)} over an already-decoded header: the structural decode is skipped and the
   * cryptographic chain (steps 1–4) runs directly on {@code decodedHeader}, which is still passed
   * through {@link #accept} exactly as the decoded bytes are.
   */
  public static boolean verify(
      PraosHeaderCodec.Header decodedHeader,
      byte[] epochNonce,
      Ratio sigma,
      Ratio activeSlotCoeff,
      long slotsPerKesPeriod,
      int maxKesEvolutions,
      boolean checkLeadership,
      byte[] registeredVrfKeyHash,
      VrfKeyBinding binding,
      boolean issuerAbsent) {
    return check(
            decodedHeader,
            epochNonce,
            sigma,
            activeSlotCoeff,
            slotsPerKesPeriod,
            maxKesEvolutions,
            checkLeadership,
            registeredVrfKeyHash,
            binding,
            issuerAbsent)
        .isEmpty();
  }

  /**
   * CN77: {@link #verify(PraosHeaderCodec.Header, byte[], Ratio, Ratio, long, int, boolean, byte[],
   * VrfKeyBinding, boolean)} with the typed reason. Empty means accepted; otherwise the first
   * failing check, named as upstream's {@code PraosValidationErr} constructor ({@code
   * ouroboros-consensus-protocol Ouroboros/Consensus/Protocol/Praos.hs}). The accept/reject set is
   * exactly {@code verify}'s, which is {@code check(...).isEmpty()}.
   */
  public static Optional<HeaderRefusal> check(
      PraosHeaderCodec.Header decodedHeader,
      byte[] epochNonce,
      Ratio sigma,
      Ratio activeSlotCoeff,
      long slotsPerKesPeriod,
      int maxKesEvolutions,
      boolean checkLeadership,
      byte[] registeredVrfKeyHash,
      VrfKeyBinding binding,
      boolean issuerAbsent) {
    Probe probe = HeaderValidator.probe;
    VrfKeyBinding.Mode bindingMode = binding == null ? VrfKeyBinding.Mode.ENFORCE : binding.mode();
    long acceptStart = probe != null ? System.nanoTime() : 0;
    Optional<PraosHeaderCodec.Header> accepted = accept(decodedHeader);
    if (probe != null) {
      probe.add(HeaderPhase.DECODE, System.nanoTime() - acceptStart);
    }
    if (accepted.isEmpty()) {
      if (DIAG) {
        LOG.log(System.Logger.Level.WARNING, "[hdr-diag] REJECT MALFORMED (undecodable header)");
      }
      return refused(Refusal.MALFORMED, "undecodable header");
    }
    PraosHeaderCodec.Header d = accepted.get();

    OperationalCert ocert =
        new OperationalCert(d.hotVkey(), d.counter(), d.kesPeriod(), d.ocertSigma());
    // 1. KES period window (CON-11: pure integer arithmetic on decoded fields, so it runs BEFORE
    // the Ed25519 cold-key verification below — a header already outside its opcert window is
    // refused without public-key work; verdicts unchanged, only the order moves). floorDiv (not
    // /) to match ForgeLoop's period math — identical for slot >= 0, but consistent at the
    // boundary if a slot were negative.
    if (slotsPerKesPeriod <= 0 || maxKesEvolutions <= 0) {
      return refused(
          Refusal.BAD_KES_PARAMETERS, "non-positive slotsPerKesPeriod or maxKesEvolutions");
    }
    long opcertStart = probe != null ? System.nanoTime() : 0;
    long blockKesPeriod = Math.floorDiv(d.slot(), slotsPerKesPeriod);
    boolean windowOk =
        ocert.withinWindow(blockKesPeriod, Math.min(maxKesEvolutions, Sum6Kes.PERIODS));
    // The cold-key opcert signature (timed together with the window check as OPCERT).
    boolean ocertOk = windowOk && ocert.verify(d.issuerVkey());
    if (probe != null) {
      probe.add(HeaderPhase.OPCERT, System.nanoTime() - opcertStart);
    }
    if (!windowOk) {
      if (DIAG) {
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "[hdr-diag] REJECT slot %d KES-WINDOW (blockKesPeriod %d outside the opcert"
                    + " window, ocertKesPeriod %d, maxEvol %d)",
                d.slot(),
                blockKesPeriod,
                d.kesPeriod(),
                Math.min(maxKesEvolutions, Sum6Kes.PERIODS)));
      }
      // KESBeforeStartOCERT c0 kp / KESAfterEndOCERT kp c0 maxEvol
      return blockKesPeriod < d.kesPeriod()
          ? refused(
              Refusal.KES_BEFORE_START_OCERT,
              "ocert start " + d.kesPeriod() + ", block period " + blockKesPeriod)
          : refused(
              Refusal.KES_AFTER_END_OCERT,
              "ocert start "
                  + d.kesPeriod()
                  + ", block period "
                  + blockKesPeriod
                  + ", maxEvolutions "
                  + Math.min(maxKesEvolutions, Sum6Kes.PERIODS));
    }
    // 2. The cold key authorized the hot KES key.
    if (!ocertOk) {
      if (DIAG) {
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "[hdr-diag] REJECT slot %d OCERT (cold key did not authorize the hot KES key)",
                d.slot()));
      }
      return refused(Refusal.INVALID_SIGNATURE_OCERT, "cold key did not authorize the hot key");
    }
    int keyPeriod = Math.toIntExact(blockKesPeriod - d.kesPeriod());
    long kesStart = probe != null ? System.nanoTime() : 0;
    boolean kesOk = kesSignatureValid(d, keyPeriod);
    if (probe != null) {
      probe.add(HeaderPhase.KES, System.nanoTime() - kesStart);
    }
    if (!kesOk) {
      if (DIAG) {
        LOG.log(
            System.Logger.Level.WARNING,
            String.format("[hdr-diag] REJECT slot %d KES-SIG (keyPeriod %d)", d.slot(), keyPeriod));
      }
      return refused(Refusal.INVALID_KES_SIGNATURE_OCERT, "KES period " + keyPeriod);
    }
    // 3-pre. VRFKeyUnknown (C26): the caller's lookup found no entry for the issuer in the stake
    // distribution in force. Upstream refuses here, before the registered VRF key, the proof and
    // the leader value (praosVrfChecks, TPraos/Rules/Overlay.hs:203-206 at a8202cd7f3;
    // doValidateVRFSignature after validateKESSignature in Praos), so the leader value is never
    // consulted for an absent issuer and its verdict at f = 1 cannot admit one.
    if (issuerAbsent) {
      if (DIAG) {
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "[hdr-diag] REJECT slot %d VRF-KEY-UNKNOWN (issuer %s… has no entry in the stake"
                    + " distribution in force) — VRFKeyUnknown",
                d.slot(), HexFormat.of().formatHex(Blake2b.hash224(d.issuerVkey()), 0, 8)));
      }
      return refused(Refusal.VRF_KEY_UNKNOWN, "issuer has no entry in the stake distribution");
    }
    // 3a. #202: the header's VRF verification key is the one the pool registered. Checked BEFORE
    // the proof so a ground-key header is refused on identity, not on arithmetic — and so the
    // diagnostic names the real reason. Skipped when the caller has no registered hash (it has no
    // distribution to judge against, or does not assert VRFKeyUnknown: see 3-pre and the javadoc).
    long vrfStart = probe != null ? System.nanoTime() : 0;
    if (bindingMode != VrfKeyBinding.Mode.OFF
        && registeredVrfKeyHash != null
        && !Arrays.equals(Blake2b.hash256(d.vrfVkey()), registeredVrfKeyHash)) {
      if (bindingMode == VrfKeyBinding.Mode.MONITOR) {
        // Monitor: same comparison, same line (marked), counted; validation goes on and the proof
        // below is still verified against the key in the header. Written regardless of DIAG: the
        // operator asked for this evidence.
        if (binding.recordMonitorMismatch()) {
          LOG.log(
              System.Logger.Level.WARNING,
              String.format(
                  "[hdr-diag] MONITOR-ONLY slot %d VRF-KEY-BINDING (header VRF key hashes to %s…,"
                      + " pool registered %s…) — VRFKeyWrongVRFKey would refuse; admitting"
                      + " (cardano.bean.peer.vrfKeyBinding=monitor)",
                  d.slot(),
                  HexFormat.of().formatHex(Blake2b.hash256(d.vrfVkey()), 0, 8),
                  HexFormat.of()
                      .formatHex(
                          registeredVrfKeyHash, 0, Math.min(8, registeredVrfKeyHash.length))));
        }
      } else {
        if (DIAG) {
          LOG.log(
              System.Logger.Level.WARNING,
              String.format(
                  "[hdr-diag] REJECT slot %d VRF-KEY-BINDING (header VRF key hashes to %s…, pool"
                      + " registered %s…) — VRFKeyWrongVRFKey",
                  d.slot(),
                  HexFormat.of().formatHex(Blake2b.hash256(d.vrfVkey()), 0, 8),
                  HexFormat.of()
                      .formatHex(
                          registeredVrfKeyHash, 0, Math.min(8, registeredVrfKeyHash.length))));
        }
        return refused(Refusal.VRF_KEY_WRONG_VRF_KEY, "header VRF key is not the registered one");
      }
    }
    // 3. The VRF certificate is valid for this slot and yields the carried output.
    Optional<byte[]> output =
        Vrf.verify(d.vrfVkey(), LeaderElection.vrfInput(d.slot(), epochNonce), d.vrfProof());
    boolean vrfOk = output.isPresent() && Arrays.equals(output.get(), d.vrfOutput());
    if (probe != null) {
      probe.add(HeaderPhase.VRF, System.nanoTime() - vrfStart);
    }
    if (!vrfOk) {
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
      return refused(
          Refusal.VRF_KEY_BAD_PROOF,
          output.isPresent() ? "VRF output does not match the header" : "VRF proof invalid");
    }
    // 4. The leader value clears the stake threshold (σ-dependent; skipped when not checking
    // leadership — e.g. past the snapshot epoch where the per-epoch stake distribution is not yet
    // maintained).
    if (!checkLeadership) {
      return Optional.empty();
    }
    long leaderStart = probe != null ? System.nanoTime() : 0;
    java.math.BigInteger leaderValue = LeaderElection.leaderValue(d.vrfOutput());
    boolean led = LeaderElection.isLeader(leaderValue, sigma, activeSlotCoeff);
    if (probe != null) {
      probe.add(HeaderPhase.LEADER, System.nanoTime() - leaderStart);
    }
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
    return led
        ? Optional.empty()
        : refused(Refusal.VRF_LEADER_VALUE_TOO_BIG, "leader value not below the stake threshold");
  }

  private static Optional<HeaderRefusal> refused(Refusal reason, String detail) {
    return Optional.of(new HeaderRefusal(reason, detail));
  }

  /**
   * The KES check over the header body. Upstream verifies the signature over the canonical
   * re-encoding of the decoded body and over nothing else: {@code hvSigned = headerBody}, the
   * decoded {@code HeaderBody} value (ouroboros-consensus {@code 0ce94ef21} {@code
   * Shelley/Protocol/Praos.hs:131}), is handed to {@code KES.verifySignedKES} ({@code
   * Protocol/Praos.hs:645}), which signs {@code getSignableRepresentation hb = serialize' (pvMajor
   * (hbProtVer hb)) hb} (cardano-ledger {@code a8202cd7f3} {@code
   * libs/cardano-protocol/src/Cardano/Protocol/Praos/BlockHeader.hs:115-119}). Only the whole
   * {@code Header} is memoized ({@code :141}, for the hash); the body is not, so its received bytes
   * never reach the verifier. The 12-field w36 consensus header signs the same way ({@code
   * Protocol/Praos/Header.hs:133-135} at {@code 7db3f7c0}). So a body that decodes but is not
   * canonical (a {@code slot} with a nine-byte head) verifies upstream exactly when it is signed
   * over the canonical form, and is refused when it is signed over its wire slice only. For a
   * canonical body the two forms are equal, and the signature is checked once.
   *
   * <p>M5: this gate used to accept a signature over the wire slice as well, which is wider than
   * upstream. It now refuses it, counted in {@link #kesWireOnlyCount}. {@code
   * -Dcardano.bean.kesCanonicalOnly=false} is the escape hatch that accepts it again (any other
   * value, or none, refuses it).
   *
   * <p>A Dijkstra header read under rc-2026w41 ({@link
   * PraosHeaderCodec.Header#signedOverReceivedBody}) is the ledger's {@code Leios.Header}, whose
   * body is memoized and signed over its original bytes ({@code getSignableRepresentation =
   * originalBytes}, cardano-ledger {@code 505fa722} {@code
   * libs/cardano-protocol/src/Cardano/Protocol/Leios/BlockHeader.hs:164-165}): the wire slice is
   * its only signable form, and the canonical re-encoding is not tried.
   */
  private static boolean kesSignatureValid(PraosHeaderCodec.Header d, int keyPeriod) {
    if (d.signedOverReceivedBody()) {
      return Sum6Kes.verify(d.hotVkey(), keyPeriod, d.bodyBytes(), d.kesSignature());
    }
    byte[] canonical = d.canonicalBody();
    if (Sum6Kes.verify(d.hotVkey(), keyPeriod, canonical, d.kesSignature())) {
      return true;
    }
    if (Arrays.equals(canonical, d.bodyBytes())
        || !Sum6Kes.verify(d.hotVkey(), keyPeriod, d.bodyBytes(), d.kesSignature())) {
      return false;
    }
    // Signed over a non-canonical wire slice only: a stock node refuses this header.
    long n = KES_WIRE_ONLY.incrementAndGet();
    boolean accept = !kesCanonicalOnly();
    LOG.log(
        System.Logger.Level.WARNING,
        "KES signature verifies over a non-canonical header body only (upstream refuses it;"
            + " {2}) slot {0} count={1}",
        d.slot(),
        n,
        accept ? "accepted under -D" + KES_CANONICAL_ONLY_PROPERTY + "=false" : "refused");
    return accept;
  }

  /**
   * Whether {@link #kesSignatureValid} refuses a signature over a non-canonical wire body only, as
   * upstream does: true unless {@code -Dcardano.bean.kesCanonicalOnly=false}. Read per call, so a
   * test can toggle it.
   */
  static boolean kesCanonicalOnly() {
    String v = System.getProperty(KES_CANONICAL_ONLY_PROPERTY);
    return v == null || !v.trim().equalsIgnoreCase("false");
  }

  /**
   * Whether {@code header} passes {@link #verify}'s structural decode — the wire-shape half of the
   * verdict, apart from every cryptographic check. For tests that pin real headers as well-formed
   * without holding the epoch nonce their VRF proof needs.
   */
  static boolean isWellFormed(byte[] header) {
    return decodeHeader(header).isPresent();
  }

  /** {@link #isWellFormed(byte[])} for a header of one era: the exact reader of that era. */
  static boolean isWellFormed(byte[] header, int eraIndex) {
    try {
      return accept(PraosHeaderCodec.read(reader(header), eraIndex)).isPresent();
    } catch (CborException refused) {
      return false;
    }
  }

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
   * <p>So the ocert key size is checked here (in {@code PraosHeaderCodec}), at the wire boundary,
   * exactly as the structural rule states it: {@code operational_cert = [hot_vkey : kes_vkey, …]}
   * with {@code kes_vkey = bytes .size 32} (golden {@code dijkstra.cddl:80-87}; {@code
   * Sum6Kes.VERIFICATION_KEY_SIZE} on bean's own encode side, and {@code Sum6Kes.verify} already
   * refuses any other size). Nothing broader is asserted: a 32-byte key is admitted whatever it
   * contains, and the verdict stays with the cryptographic checks. {@code OperationalCert}'s own
   * invariant is deliberately left throwing — it guards bean's <em>forge</em> side, where a
   * wrong-size key is a local configuration fault.
   *
   * <p>The {@link CborException} catch covers the same defect for any other field of the wire
   * header: {@code PraosHeaderCodec}, which {@code BlockHeader.readPraosFields} uses too, types
   * every field (no {@code skipValue()}), so a {@code uint} where the VRF key belongs is refused
   * there and here alike. It is caught here and nowhere else: the scope is this decode, never the
   * crypto chain, so a fault inside a cryptographic primitive still propagates. A header the
   * network decoder accepts cannot reach the catch; were the two ever to differ, the resulting
   * {@code false} is what the follow path's fail-open machinery is built to detect and alert on,
   * whereas an escaping throw is silent.
   */
  private static Optional<PraosHeaderCodec.Header> decodeHeader(byte[] header) {
    try {
      return readHeaderFields(header);
    } catch (CborException notAConwayHeader) {
      return Optional.empty();
    }
  }

  /**
   * {@link #decodeHeader}'s body; raises {@link CborException} on bytes that are not a header. It
   * is {@link PraosHeaderCodec#read}, the one typed header reader that {@code BlockHeader} and
   * {@code PraosHeader} use too: every field is typed and checked as the Haskell decoder checks it,
   * so a header this gate admits decodes the same everywhere. The era is the one the bytes decode
   * under: the Conway reader first, then the Dijkstra one (the validator is not told the era; the
   * two readers differ in the forms they take, and an era's header is refused by the other only
   * where they disagree). A process that does not run the Dijkstra era ({@code --leios} off, LF2)
   * has no Dijkstra reader: a header only that reader takes is not a header there.
   */
  private static Optional<PraosHeaderCodec.Header> readHeaderFields(byte[] header) {
    CborException conway;
    try {
      return accept(PraosHeaderCodec.read(reader(header), BlockHeader.CONWAY_ERA));
    } catch (CborException e) {
      conway = e;
    }
    if (!Era.dijkstraEnabled()) {
      throw conway;
    }
    try {
      return accept(PraosHeaderCodec.read(reader(header), BlockHeader.DIJKSTRA_ERA));
    } catch (CborException dijkstra) {
      throw conway; // the mainnet reader's reason is the one worth reporting
    }
  }

  private static CborReader reader(byte[] header) {
    return new CborReader(MemorySegment.ofArray(header));
  }

  /** A slot with the high bit set (a {@code Word64} above 2^63-1) is malformed here. */
  private static Optional<PraosHeaderCodec.Header> accept(PraosHeaderCodec.Header h) {
    return h.slot() < 0 ? Optional.empty() : Optional.of(h);
  }

  // ──────────── rc-2026w41: the Leios header checks of Praos2 (LF4, w41 step 6) ────────────

  /**
   * What upstream's {@code Praos2} chain-dependent state keeps of the last applied header for the
   * Leios header checks of the next one: that header's slot ({@code praosStateLastSlot}) and
   * whether it announced an endorser block ({@code praosStateLeiosAnnouncement}). Every applied
   * header replaces the announcement, and a header without one clears it (ouroboros-consensus
   * {@code 5cc95f4c} {@code
   * ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/PolyPraos.hs:657-660},
   * {@code reupdateChainDepStatePolyPraos}). A Conway header leaves no announcement: crossing into
   * Dijkstra starts the state with none ({@code Praos2.hs:189-200}, {@code translateChainDepState}
   * sets {@code praosStateLeiosAnnouncement = Praos2HasLeios SNothing}).
   *
   * @param known {@code false} for a validator that has applied no header since it was seeded:
   *     bean's seeds (a snapshot's {@code PraosState}, a nonce checkpoint) do not carry the
   *     announcement, so the predecessor of the first header after a seed is not known, and the two
   *     checks that read it are not judged for that one header (see {@link #leiosHeaderChecks})
   * @param slot the last applied header's slot
   * @param announced whether that header announced an endorser block
   */
  public record LeiosPredecessor(boolean known, long slot, boolean announced) {

    /** The state of a validator that has applied no header since it was seeded. */
    public static final LeiosPredecessor UNKNOWN = new LeiosPredecessor(false, -1L, false);

    /** The state a header at {@code slot} leaves once applied. */
    public static LeiosPredecessor after(long slot, boolean announced) {
      return new LeiosPredecessor(true, slot, announced);
    }
  }

  /** Why a header failed {@link #leiosHeaderChecks}: upstream's three, and two of bean's own. */
  public enum LeiosHeaderFailure {
    /** The header announces an endorser block larger than the protocol parameters allow. */
    EB_TOO_BIG("LeiosEbTooBig"),
    /** The header sets its cert bit, but its predecessor announced no endorser block. */
    CERT_WITHOUT_ANNOUNCEMENT("LeiosCertWithoutAnnouncement"),
    /** The header sets its cert bit too soon after its predecessor's announcement. */
    CERT_TOO_YOUNG("LeiosCertTooYoung"),
    /**
     * bean's own: the Leios parameters in force at the header's slot are not known to this
     * validator (no source wired), so the header cannot be judged. It is refused, never admitted
     * unjudged.
     */
    PARAMETERS_UNKNOWN("bean: no Leios parameters for the header's slot"),
    /** bean's own: the bytes are not an rc-2026w41 Dijkstra header. */
    MALFORMED("bean: not an rc-2026w41 Dijkstra header");

    private final String upstreamName;

    LeiosHeaderFailure(String upstreamName) {
      this.upstreamName = upstreamName;
    }

    /** The upstream constructor name of {@code PolyPraosValidationErr}, or bean's description. */
    public String upstreamName() {
      return upstreamName;
    }
  }

  /**
   * The verdict of {@link #leiosHeaderChecks} on one header.
   *
   * @param failure why the header is refused, or {@code null} when it passed (or was not judged)
   * @param detail the numbers behind a refusal, empty otherwise
   * @param next the state this header leaves for its successor once applied
   * @param crossEpochDetail the W42 epoch-clear text when a certificate's announcement is in an
   *     earlier epoch, or {@code null}. Set even when {@link #leiosBlockPathChecks} then falls
   *     through to the W41 verdict.
   */
  public record LeiosHeaderVerdict(
      LeiosHeaderFailure failure, String detail, LeiosPredecessor next, String crossEpochDetail) {

    /** A verdict with no cross-epoch observation. */
    public LeiosHeaderVerdict(LeiosHeaderFailure failure, String detail, LeiosPredecessor next) {
      this(failure, detail, next, null);
    }

    /** Whether the header is refused. */
    public boolean refused() {
      return failure != null;
    }
  }

  /**
   * The Leios header checks of {@code rc-2026w41}, which upstream runs in {@code
   * updateChainDepState} before the KES and VRF checks, for {@code Praos2} (Dijkstra) headers only
   * (ouroboros-consensus {@code 5cc95f4c} {@code
   * ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/PolyPraos.hs:608-615}).
   * A caller runs them before the cryptographic chain, as upstream does. In upstream's order:
   *
   * <ol>
   *   <li>{@code LeiosEbTooBig} ({@code leiosContextFreeHeaderChecks}, {@code :684-703}): the
   *       header announces an endorser block whose size is strictly above {@code
   *       maxEndorserBlockReferencesSize} of the ledger view forecast for the header's own slot
   *       ({@code Praos2.hs:153-154}); equal is allowed.
   *   <li>{@code LeiosCertWithoutAnnouncement} ({@code leiosHeaderChecks}, {@code :741-762}): the
   *       cert bit is set and the predecessor's state holds no announcement, or is at Origin. Under
   *       armed W42 the epoch tick has the same effect: ouroboros-consensus {@code 840e789b} {@code
   *       PolyPraos.hs:584-585} clears {@code praosStateLeiosAnnouncement} on the way into a new
   *       epoch, so an announcement from the previous epoch is not certifiable ({@code
   *       prop_crossingEpochMakesAnnouncementUncertifiable}, epoch size 5). W41 keeps the
   *       announcement across that boundary. The three-argument form has no epoch function, so it
   *       keeps the W41 verdict; the header monitors pass {@code epochs::epochOf}.
   *   <li>{@code LeiosCertTooYoung} ({@code :743-757}): the cert bit is set and the header's slot
   *       is below {@code minCertificationSlot} of the predecessor's slot, {@code announcingSlot +
   *       ceil((3·announcement + vote + diffusion) / slotLength)} in milliseconds ({@code
   *       ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Leios/Types.hs:292-310}),
   *       which is {@link LeiosParams#minCertificationGap()} after it; equal is allowed.
   * </ol>
   *
   * <p>So a block may certify only its direct parent's announcement, and only that many slots
   * later. The checks run for a Dijkstra header read under {@link PraosHeaderCodec.Rules#W41} (the
   * armed rc-2026w41 generation); every other header (Conway, which runs {@code Praos}, and every
   * header under the w35/w36 rules, whose consensus {@code cbd10033} has the checks only as a TODO,
   * {@code Protocol/Praos.hs:527-536}) passes unjudged and asks for no parameter. Conway leaves no
   * announcement in the state.
   *
   * <p>Two refusals are bean's own: parameters that are not known for the header's slot ({@code
   * paramsAtSlot} answers {@code null}) refuse the header rather than admit it unjudged, and bytes
   * that are not an rc-2026w41 Dijkstra header are refused. A predecessor that is not {@link
   * LeiosPredecessor#known() known} (the first header after a seed) leaves the cert bit unjudged:
   * bean's seeds do not carry the announcement.
   *
   * @param header the header to judge
   * @param predecessor the state the last applied header left ({@link LeiosPredecessor})
   * @param paramsAtSlot the Leios parameters in force at a slot, or {@code null} when unknown
   */
  public static LeiosHeaderVerdict leiosHeaderChecks(
      BlockHeader header, LeiosPredecessor predecessor, LongFunction<LeiosParams> paramsAtSlot) {
    return leiosHeaderChecks(header, predecessor, paramsAtSlot, null);
  }

  /**
   * The header the Leios checks judge, read once under the armed rc-2026w41 rules: empty when the
   * checks do not apply to {@code header} (not a Dijkstra header, or the w41 rules are not armed),
   * so a caller holding no header at all skips both the read and the checks. Otherwise the decoded
   * header, raising {@link CborException} on bytes that are not a header — the caller reports those
   * as {@link LeiosHeaderFailure#MALFORMED}, exactly as {@link #leiosHeaderChecks(BlockHeader,
   * LeiosPredecessor, LongFunction, LongUnaryOperator)} does.
   */
  public static Optional<PraosHeaderCodec.Header> decodeLeiosHeader(BlockHeader header) {
    if (!leiosHeaderChecksApply(header)) {
      return Optional.empty();
    }
    return Optional.of(
        PraosHeaderCodec.read(
            reader(header.rawHeader()), BlockHeader.DIJKSTRA_ERA, PraosHeaderCodec.Rules.W41));
  }

  /**
   * {@link #leiosHeaderChecks(BlockHeader, LeiosPredecessor, LongFunction)} with the slot-to-epoch
   * map. While {@link LeiosPrototype#active()} is at least {@link LeiosPrototype#W42}, an
   * announcement whose slot falls in an earlier epoch than the header has been cleared by the epoch
   * tick, and a certificate of it is {@link LeiosHeaderFailure#CERT_WITHOUT_ANNOUNCEMENT}. A null
   * map, or a process that has not armed W42, keeps the W41 verdict. This is the rule itself. The
   * block path applies D2 through {@link #leiosBlockPathChecks}: count by default, enforce only
   * when {@link MonitoredRule#LEIOS_CERT_CROSS_EPOCH} is configured.
   */
  public static LeiosHeaderVerdict leiosHeaderChecks(
      BlockHeader header,
      LeiosPredecessor predecessor,
      LongFunction<LeiosParams> paramsAtSlot,
      LongUnaryOperator epochOfSlot) {
    if (!leiosHeaderChecksApply(header)) {
      return new LeiosHeaderVerdict(null, "", leiosPredecessorAfter(header));
    }
    // On a PQ network the header is PQ-form: the classical reader refuses it at the field-count
    // check, so judge the same four fields off the PQ decode instead.
    if (PqHeaderCodec.pqHeaders()) {
      try {
        PqHeaderCodec.Header pq = PqHeaderCodec.read(reader(header.rawHeader()));
        return leiosHeaderChecks(
            pq.slot(),
            pq.announcedHash(),
            pq.announcedSize(),
            pq.leiosCertified(),
            predecessor,
            paramsAtSlot,
            epochOfSlot);
      } catch (RuntimeException e) {
        return new LeiosHeaderVerdict(
            LeiosHeaderFailure.MALFORMED,
            String.valueOf(e.getMessage()),
            LeiosPredecessor.after(header.slot(), false));
      }
    }
    PraosHeaderCodec.Header h;
    try {
      h =
          PraosHeaderCodec.read(
              reader(header.rawHeader()), BlockHeader.DIJKSTRA_ERA, PraosHeaderCodec.Rules.W41);
    } catch (CborException e) {
      return new LeiosHeaderVerdict(
          LeiosHeaderFailure.MALFORMED,
          String.valueOf(e.getMessage()),
          LeiosPredecessor.after(header.slot(), false));
    }
    return leiosHeaderChecks(h, predecessor, paramsAtSlot, epochOfSlot);
  }

  /**
   * {@link #leiosHeaderChecks(BlockHeader, LeiosPredecessor, LongFunction, LongUnaryOperator)} over
   * an already-decoded rc-2026w41 Dijkstra header, so a caller holding {@code h} does not decode it
   * again.
   */
  private static LeiosHeaderVerdict leiosHeaderChecks(
      PraosHeaderCodec.Header h,
      LeiosPredecessor predecessor,
      LongFunction<LeiosParams> paramsAtSlot,
      LongUnaryOperator epochOfSlot) {
    return leiosHeaderChecks(
        h.slot(),
        h.announcedHash(),
        h.announcedSize(),
        h.leiosCertified(),
        predecessor,
        paramsAtSlot,
        epochOfSlot);
  }

  /**
   * The Leios header checks over the four fields they judge — slot, announced EB hash/size and the
   * cert bit — so a caller holding either codec's decoded header (the classical {@link
   * PraosHeaderCodec.Header} or, on a PQ network, {@link PqHeaderCodec.Header}) runs the identical
   * verdict logic.
   */
  private static LeiosHeaderVerdict leiosHeaderChecks(
      long slot,
      byte[] announcedHash,
      long announcedSize,
      boolean certified,
      LeiosPredecessor predecessor,
      LongFunction<LeiosParams> paramsAtSlot,
      LongUnaryOperator epochOfSlot) {
    boolean announces = announcedHash != null;
    LeiosPredecessor next = LeiosPredecessor.after(slot, announces);
    LeiosParams params = paramsAtSlot == null ? null : paramsAtSlot.apply(slot);
    if (params == null) {
      return new LeiosHeaderVerdict(
          LeiosHeaderFailure.PARAMETERS_UNKNOWN,
          "no Leios parameters are known for slot " + slot,
          next);
    }
    // 1. LeiosEbTooBig: `when (announced > maxEbBodySize)`.
    // Upstream compares against the ENACTED pparam; the wire ceiling is a transport limit. When a
    // schedule keeps an enacted value above the ceiling out, sizeEb() is the kept (smaller) value
    // and enactedSizeEb() the network's, so the verdict reads the latter (owner rule: accept what
    // upstream accepts). Equal in every other case.
    if (announces && announcedSize > params.enactedSizeEb()) {
      return new LeiosHeaderVerdict(
          LeiosHeaderFailure.EB_TOO_BIG,
          "announced size "
              + announcedSize
              + " > maxEndorserBlockReferencesSize "
              + params.enactedSizeEb(),
          next);
    }
    if (announces && announcedSize > params.sizeEb()) {
      LeiosKeptLimitWatch.record(
          epochOfSlot == null ? -1 : epochOfSlot.applyAsLong(slot),
          announcedSize,
          params.sizeEb(),
          params.enactedSizeEb());
    }
    if (!certified || !predecessor.known()) {
      return new LeiosHeaderVerdict(null, "", next);
    }
    // 2. LeiosCertWithoutAnnouncement. Origin and a header that announced nothing are the W41
    // case. Armed W42 also clears an announcement that the epoch tick has passed
    // (PolyPraos.hs:584-585), before the age check, so a crossing is this failure.
    String cleared = announcementClearedByEpoch(epochOfSlot, predecessor.slot(), slot);
    // An announcement the predecessor did make, cleared only because the epoch ticked. The block
    // path counts this unless LEIOS_CERT_CROSS_EPOCH is enforced. A predecessor that announced
    // nothing is the W41 failure and is not this observation.
    String crossEpoch = cleared != null && predecessor.announced() ? cleared : null;
    if (!predecessor.announced() || cleared != null) {
      String detail =
          cleared != null
              ? cleared
              : "the predecessor at slot " + predecessor.slot() + " announced no endorser block";
      return new LeiosHeaderVerdict(
          LeiosHeaderFailure.CERT_WITHOUT_ANNOUNCEMENT, detail, next, crossEpoch);
    }
    // 3. LeiosCertTooYoung: `when (slot < earliestAllowed)`.
    long gap = params.minCertificationGap();
    long earliest =
        predecessor.slot() > Long.MAX_VALUE - gap ? Long.MAX_VALUE : predecessor.slot() + gap;
    if (slot < earliest) {
      return new LeiosHeaderVerdict(
          LeiosHeaderFailure.CERT_TOO_YOUNG,
          "announcing slot "
              + predecessor.slot()
              + ", header slot "
              + slot
              + ", earliest certifying slot "
              + earliest,
          next);
    }
    return new LeiosHeaderVerdict(null, "", next);
  }

  /**
   * The header block path's view of {@link #leiosHeaderChecks}. A cross-epoch certificate is {@link
   * MonitoredRule#LEIOS_CERT_CROSS_EPOCH}: counted, then re-judged with a null epoch map so the W41
   * age check still decides, unless {@code -Dcardano.bean.leiosCertCrossEpoch.blockEnforce=true},
   * which keeps today's refusal. {@code onCount} receives the observation text only in count mode.
   * The forge does not call this.
   */
  public static LeiosHeaderVerdict leiosBlockPathChecks(
      BlockHeader header,
      LeiosPredecessor predecessor,
      LongFunction<LeiosParams> paramsAtSlot,
      LongUnaryOperator epochOfSlot,
      Consumer<String> onCount) {
    return leiosBlockPathChecks(header, null, predecessor, paramsAtSlot, epochOfSlot, onCount);
  }

  /**
   * {@link #leiosBlockPathChecks(BlockHeader, LeiosPredecessor, LongFunction, LongUnaryOperator,
   * Consumer)} over an already-decoded rc-2026w41 Dijkstra header: the cross-epoch recount
   * re-judges {@code decoded} instead of decoding the header a second time. A {@code null} {@code
   * decoded} decodes the header here, exactly once.
   */
  public static LeiosHeaderVerdict leiosBlockPathChecks(
      BlockHeader header,
      PraosHeaderCodec.Header decoded,
      LeiosPredecessor predecessor,
      LongFunction<LeiosParams> paramsAtSlot,
      LongUnaryOperator epochOfSlot,
      Consumer<String> onCount) {
    if (!leiosHeaderChecksApply(header)) {
      return new LeiosHeaderVerdict(null, "", leiosPredecessorAfter(header));
    }
    // The four judged fields, from whichever decode this header arrived by: the caller's
    // already-decoded classical header, a PQ decode on a PQ network (the classical reader
    // refuses PQ-form bytes), or this method's own classical read.
    long slot;
    byte[] announcedHash;
    long announcedSize;
    boolean certified;
    try {
      if (decoded != null) {
        slot = decoded.slot();
        announcedHash = decoded.announcedHash();
        announcedSize = decoded.announcedSize();
        certified = decoded.leiosCertified();
      } else if (PqHeaderCodec.pqHeaders()) {
        PqHeaderCodec.Header pq = PqHeaderCodec.read(reader(header.rawHeader()));
        slot = pq.slot();
        announcedHash = pq.announcedHash();
        announcedSize = pq.announcedSize();
        certified = pq.leiosCertified();
      } else {
        PraosHeaderCodec.Header h =
            PraosHeaderCodec.read(
                reader(header.rawHeader()), BlockHeader.DIJKSTRA_ERA, PraosHeaderCodec.Rules.W41);
        slot = h.slot();
        announcedHash = h.announcedHash();
        announcedSize = h.announcedSize();
        certified = h.leiosCertified();
      }
    } catch (RuntimeException e) {
      return new LeiosHeaderVerdict(
          LeiosHeaderFailure.MALFORMED,
          String.valueOf(e.getMessage()),
          LeiosPredecessor.after(header.slot(), false));
    }
    LeiosHeaderVerdict verdict =
        leiosHeaderChecks(
            slot, announcedHash, announcedSize, certified, predecessor, paramsAtSlot, epochOfSlot);
    if (verdict.crossEpochDetail() == null
        || MonitoredRule.LEIOS_CERT_CROSS_EPOCH.enforcementConfigured()) {
      return verdict;
    }
    if (onCount != null) {
      onCount.accept(verdict.crossEpochDetail());
    }
    return leiosHeaderChecks(
        slot, announcedHash, announcedSize, certified, predecessor, paramsAtSlot, null);
  }

  /**
   * The state {@code header} leaves for its successor once applied, without judging it: for a
   * trusted header (a fast-forward over the stored chain). Outside the rc-2026w41 Dijkstra headers
   * the announcement is never read, and the state says none.
   */
  public static LeiosPredecessor leiosPredecessorAfter(BlockHeader header) {
    if (!leiosHeaderChecksApply(header)) {
      return LeiosPredecessor.after(header.slot(), false);
    }
    try {
      if (PqHeaderCodec.pqHeaders()) {
        PqHeaderCodec.Header pq = PqHeaderCodec.read(reader(header.rawHeader()));
        return LeiosPredecessor.after(pq.slot(), pq.announcedHash() != null);
      }
      PraosHeaderCodec.Header h =
          PraosHeaderCodec.read(
              reader(header.rawHeader()), BlockHeader.DIJKSTRA_ERA, PraosHeaderCodec.Rules.W41);
      return LeiosPredecessor.after(h.slot(), h.announcedHash() != null);
    } catch (RuntimeException e) {
      return LeiosPredecessor.after(header.slot(), false);
    }
  }

  /**
   * Armed W42 has ticked into a new epoch between the announcing slot and this header, which clears
   * the announcement. Returns the refusal detail, or {@code null} when the announcement still
   * stands. A missing epoch map does not invent a boundary.
   */
  private static String announcementClearedByEpoch(
      LongUnaryOperator epochOfSlot, long announcedSlot, long headerSlot) {
    if (epochOfSlot == null || !LeiosPrototype.active().atLeast(LeiosPrototype.W42)) {
      return null;
    }
    long announcedEpoch = epochOfSlot.applyAsLong(announcedSlot);
    long headerEpoch = epochOfSlot.applyAsLong(headerSlot);
    if (announcedEpoch == headerEpoch) {
      return null;
    }
    return "the announcement at slot "
        + announcedSlot
        + " is in epoch "
        + announcedEpoch
        + " and the header at slot "
        + headerSlot
        + " is in epoch "
        + headerEpoch;
  }

  /** Whether the Leios header checks judge {@code header}: Dijkstra, under w41/w49 rules. */
  private static boolean leiosHeaderChecksApply(BlockHeader header) {
    return header.isDijkstra() && PraosHeaderCodec.isLeiosRules(PraosHeaderCodec.rules());
  }
}
