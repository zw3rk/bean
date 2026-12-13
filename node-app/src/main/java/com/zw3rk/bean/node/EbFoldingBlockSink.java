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
package com.zw3rk.bean.node;

import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.consensus.PraosHeader;
import com.zw3rk.bean.consensus.leios.DijkstraBlock;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.PreDecodedBlock;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.leios.LeiosCertEnforceGate;
import com.zw3rk.bean.node.leios.LeiosCertJournal;
import com.zw3rk.bean.node.leios.LeiosCertObservation;
import com.zw3rk.bean.node.leios.LeiosCertRbParkedException;
import com.zw3rk.bean.node.leios.LeiosCertValidationException;
import com.zw3rk.bean.node.leios.LeiosClosureNotHeldException;
import com.zw3rk.bean.node.leios.LeiosClosureDivergence;
import com.zw3rk.bean.node.leios.LeiosEbReuseSet;
import com.zw3rk.bean.node.leios.LeiosParkFallbackTracker;
import java.lang.foreign.MemorySegment;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * The <b>certification-gated EB fold</b> seam for Linear Leios (WP7, wedge-proofed by WP9).
 * Upstream applies an announced Endorser Block's transactions to the ledger <b>only when the
 * direct-child CertRB is applied</b>: the closure is resolved from the local store, applied WITHOUT
 * validation onto the parent state, and only then the (empty-bodied) cert block itself ({@code
 * Forker.hs:707-718} / Dijkstra {@code Leios.hs:84-168} at the pins). An EB that is never certified
 * NEVER reaches the ledger; a cert block must never be applied as if its closure were empty
 * (upstream bug #2114).
 *
 * <p>This decorator inspects every adopted Dijkstra block's 12-field header:
 *
 * <ul>
 *   <li><b>announcing</b> RB ({@code leios_announcement} present): its announcement (announce slot
 *       + announced EB hash) is registered, keyed by the RB's header hash; the block applies
 *       <b>body-only</b>.
 *   <li><b>certifying</b> RB ({@code leios_certified = true}): the PARENT's announcement is
 *       resolved (the registry, else the pluggable parent-header fallback over the ChainDb), the
 *       closure is resolved via the {@link ClosureResolver} keyed by (announce slot, EB hash) — and
 *       when it is not held, a <b>targeted on-demand fetch</b> ({@link ClosureFetcher}, WP9) pulls
 *       the announced EB + closure from a serving peer (upstream's CertRB semantics guarantee the
 *       cert block's server also serves that EB), retried a bounded number of times with a bounded
 *       wait each round. Once held, the delegate's 3-arg apply folds <b>closure THEN the cert
 *       block</b> — and it does so <b>whatever Gate B says</b>: a certified closure has been
 *       validated by a network quorum, upstream applies it WITHOUT re-validation, and a private
 *       local verdict at this seam is a different ledger protocol, not a stricter one (see {@link
 *       #foldOnCertificate}). Gate B's disagreement is COUNTED and made sticky ({@link
 *       LeiosClosureDivergence}), never acted on. When the closure genuinely cannot be OBTAINED — a
 *       different fault, with nothing to fold — the cert block is <b>held, not applied</b> (CN26,
 *       OWNER ruling 2026-12-06, fail-closed like upstream: {@code Forker.hs:507-555} never applies
 *       a certifying block without the closure it certifies): the apply throws {@link
 *       LeiosClosureNotHeldException}, the follow path rolls back to the parent and fetches the
 *       block again, and the repair queue keeps working on the closure, so the block folds normally
 *       once it has arrived. The gap is counted in its own class. This supersedes the 2026-10-14
 *       body-only ruling and the WP9 body-only fallback; WP9's wedge-freedom is traded for ledger
 *       exactness, so a closure no peer serves holds the follower at that block.
 *   <li>anything else (plain RB, Conway, undecodable): plain body-only apply.
 * </ul>
 *
 * <p>All other {@link BlockSink} operations pass straight through. The announcement registry is
 * concurrent + pruned by slot age; a rollback needs no registry surgery (entries are keyed by
 * header hash).
 */
public final class EbFoldingBlockSink implements BlockSink {

  /**
   * WP9 — the targeted on-demand closure fetch: pull the announced EB ({@code announceSlot} +
   * {@code ebHash}, the parent header's field-11 announcement) and its tx closure from a serving
   * peer, depositing at the standard populate point so the {@link ClosureResolver} resolves it.
   * Returns {@code true} iff the closure is held afterwards; must never throw. {@link #NONE} always
   * fails (registry-only test composition).
   */
  @FunctionalInterface
  public interface ClosureFetcher {
    boolean fetch(long announceSlot, byte[] ebHash);

    /**
     * As above, additionally naming the <b>certifying RB's point</b> — the block whose application
     * is asking. A fetcher that spends ONE budget across the two fold sinks needs this: {@code
     * CompositeBlockSink} hands the UTxO and σ sinks the SAME point, so the point IS the identity
     * of "one composite application of one certified EB". Scoping a shared verdict by it is an
     * explicit signal; an elapsed-time window is a guess, and the sinks are sequential but NOT
     * adjacent (governance, the enactors and the mempool prune run between them, unbounded).
     *
     * <p>Defaults to the point-less form, which is correct for every fetcher that shares nothing.
     */
    default boolean fetch(long announceSlot, byte[] ebHash, LedgerPoint certifyingPoint) {
      return fetch(announceSlot, ebHash);
    }

    /**
     * On-demand fetch for the stall-before-concede phase: dial every closure source without
     * spending the shared per-EB budget ({@link
     * com.zw3rk.bean.node.leios.LeiosSharedClosureBudget}). The ordinary {@link #fetch(long,
     * byte[], LedgerPoint)} rounds run first; once they are spent, only this path may dial again.
     * Defaults to {@code fetch(...)} so every fetcher that shares nothing stays byte-identical.
     */
    default boolean fetchUnbudgeted(long announceSlot, byte[] ebHash, LedgerPoint certifyingPoint) {
      return fetch(announceSlot, ebHash, certifyingPoint);
    }

    /**
     * Record that this certified EB was conceded BODY-ONLY, so a sibling fold sink asking later is
     * bound by the same decision.
     *
     * <p>Sharing the fetch budget is not enough to keep the two ledger halves in step. Both sinks
     * also read the EB store directly via {@link ClosureResolver}, and a store read is not
     * something a fetch decorator can intercept: once the UTxO half concedes, any deposit from the
     * repair sweep or the EB follower makes the σ half fold transactions the UTxO half never saw.
     * The FETCH verdict is shared; this shares the FOLD verdict.
     *
     * <p>Only the concession binds. The opposite direction needs no memo — a sink that folded WITH
     * the closure left it in the store, so the next sink finds it — and could not be honoured
     * anyway, since no memo can conjure a closure this node does not hold.
     */
    default void concedeBodyOnly(long announceSlot, byte[] ebHash, LedgerPoint certifyingPoint) {}

    /**
     * True when a sibling fold sink already conceded this exact certified EB body-only. Consistency
     * between bean's two ledger halves outranks folding one of them more completely: a closure that
     * arrives too late for BOTH halves is a bounded, repairable gap, whereas a split verdict is the
     * permanent divergence of 2026-08-25.
     */
    default boolean concededBodyOnly(
        long announceSlot, byte[] ebHash, LedgerPoint certifyingPoint) {
      return false;
    }

    /**
     * The applied chain rolled back to {@code slot}: discard any shared verdict, because a CertRB
     * re-presented after a rollback is a genuinely NEW opportunity to obtain its closure and must
     * dial again. Mirrors {@link ClosureValidator#rollbackTo}; a stateless fetcher has nothing to
     * discard.
     */
    default void rollbackTo(long slot) {}

    ClosureFetcher NONE = (announceSlot, ebHash) -> false;
  }

  /**
   * Reported once per closure the fold had to concede. The whole point of the 2026-08-26 work is
   * that a conceded closure is a REPAIRABLE fault, not a permanent one: something else re-fetches
   * it later and drives the refold. Must never throw — it is called from the fold path.
   */
  @FunctionalInterface
  public interface ClosureRepairQueue {
    void conceded(long announceSlot, byte[] ebHash, LedgerPoint certifyingPoint);

    /**
     * AD41: a rollback to {@code slot} unwound every fold certified above it, so a fault conceded
     * by one of them no longer taints the applied chain; drop it. Default: keep (terminal queues).
     */
    default void discardAbove(long slot) {}

    /** Discard the report — the pre-2026-08-26 behaviour, where a concession was terminal. */
    ClosureRepairQueue NONE = (announceSlot, ebHash, certifyingPoint) -> {};
  }

  /**
   * WS85 — <b>bounded parallel EB closure prefetch</b>. Told about an announced EB the instant its
   * announcing RB is registered (well before any direct child certifies it), so a background,
   * bounded-concurrency fetch can start during the announce→certify gap instead of waiting for the
   * certifying RB to force a synchronous, serial dial (WS72 measured 2.5–13 s per closure on a
   * from-genesis follow, collapsing throughput from ~100 blocks/s to 4–35 slots/s).
   *
   * <p>Purely additive: a prefetch only ever deposits bytes into the SAME store the ordinary {@link
   * ClosureResolver}/{@link ClosureFetcher} already read from and dial, via the production fetch
   * path — it never decides whether a closure is "held" and never participates in {@link
   * #obtainClosure}'s retry/budget/park bookkeeping. If a prefetch has not finished by the time the
   * certifying RB arrives, {@code obtainClosure} dials exactly as it always did: <b>ordering of
   * application is unchanged</b>, and a prefetch failure can only mean "no head start", never a
   * fold-path error. Must never throw — called from the hot announce path.
   */
  @FunctionalInterface
  public interface ClosurePrefetcher {
    void schedule(long announceSlot, byte[] ebHash);

    /**
     * As {@link #schedule}, for an EB a chain block already certifies (the forward judge's CN55
     * hold). A prefetcher whose dial waits for an offer must not wait here: an EB announced while
     * the node was down is never offered to it again. Defaults to {@link #schedule}.
     */
    default void scheduleCertified(long announceSlot, byte[] ebHash) {
      schedule(announceSlot, ebHash);
    }

    /** Off by default — the pre-WS85 behaviour, where nothing fetches ahead of need. */
    ClosurePrefetcher NONE = (announceSlot, ebHash) -> {};
  }

  /**
   * <b>P1 — closure identity</b> ({@code lode/plan/leios-fork-recovery.md}): resolve the
   * transaction closure of the Endorser Block <b>{@code ebHash} announced at {@code
   * announceSlot}</b> — the exact EB the CertRB certifies — in EB reference order, or empty when
   * that EB's closure is not held.
   *
   * <p>The announce slot alone is <b>not</b> an identity: two EBs can share it (a slot battle, an
   * equivocating announcer, two announcing RBs on competing branches). Resolving by slot returned
   * whichever EB happened to be stored first (live) or last (durable sidecar), so Gate B could
   * validate — and the fold apply — the wrong EB's transactions: divergent UTxO/σ state, or a
   * phase-1 false-reject that PARKs a good CertRB (the fork factory of {@code
   * lode/research/leios/eb-park-cascade.md}). Every backing store is keyed by the pair: {@code
   * LeiosRelayStore.txsFor}, {@code LeiosProducerService.ebTxsFor}, {@code EbTxStore.get}.
   */
  @FunctionalInterface
  public interface ClosureResolver {
    Optional<List<byte[]>> resolve(long announceSlot, byte[] ebHash);

    /** Resolves nothing — every cert block takes the loud body-only fallback. */
    ClosureResolver NONE = (announceSlot, ebHash) -> Optional.empty();
  }

  /**
   * The outcome of checking an on-chain Leios certificate against bean's own committee (L-CERT).
   * Three states, not two: <b>being unable to check</b> is not a verdict.
   *
   * <p><b>Enforced by default</b> (F5, owner 2026-11-14): the sink records the verdict in {@link
   * LeiosCertObservation} and refuses a freshly applied CertRB whose verdict is not VALID, as
   * upstream does. {@code -Dcardano.bean.leios.cert.enforce=false} restores observe-only, where the
   * certified closure folds whatever the verdict. INVALID means "does not verify against bean's
   * committee".
   */
  public enum CertVerdict {
    /** The certificate was checked and verifies against the committee and threshold. */
    VALID,
    /** The certificate was checked and does NOT verify against bean's committee. */
    INVALID,
    /** No check was possible: no verifier wired, or no committee for the parent's epoch. */
    UNVERIFIABLE
  }

  @FunctionalInterface
  public interface CertVerifier {
    /**
     * Explicit "this node cannot check certificates": every certificate is {@link
     * CertVerdict#UNVERIFIABLE}. Observed and counted; rejected under ENFORCE (the default).
     *
     * <p>For a wiring site that knows it has no committee. It is NOT the field default — see the
     * {@code certVerifier} field for why that hazard is guarded by a build-time check instead.
     */
    CertVerifier NOT_WIRED = (certBytes, parentAnnounceHash) -> CertVerdict.UNVERIFIABLE;

    /**
     * Accept-all verifier: for composition that does not exercise certificates, and for the
     * from-genesis replay, whose input is bean's own already-accepted chain rather than the
     * network. A production site choosing it must say why — the build check requires the call to be
     * present and reviewable, not that it be any particular value.
     */
    CertVerifier ACCEPT_ALL = (certBytes, parentAnnounceHash) -> CertVerdict.VALID;

    /**
     * Adapt a verifier that genuinely knows its answer — one holding a committee, such as {@link
     * com.zw3rk.bean.consensus.leios.LeiosCertVerifier} — so it yields VALID/INVALID and never
     * UNVERIFIABLE. Use this rather than a bare lambda, so that any {@code false} reaching this
     * sink provably means "checked and bad" rather than "could not check".
     */
    static CertVerifier ofChecked(java.util.function.BiPredicate<byte[], byte[]> checked) {
      return (certBytes, parentAnnounceHash) ->
          checked.test(certBytes, parentAnnounceHash) ? CertVerdict.VALID : CertVerdict.INVALID;
    }

    /**
     * Verify an on-chain Leios certificate.
     *
     * @param certBytes raw CBOR bytes of the certificate
     * @param parentAnnounceHash the header hash of the parent RB that announced the EB
     * @return the verdict, including {@link CertVerdict#UNVERIFIABLE} when no check was possible
     */
    CertVerdict verify(byte[] certBytes, byte[] parentAnnounceHash);

    /**
     * Verify with the announcing parent's slot, which fixes the committee's epoch (L-CERTFOLLOW:
     * upstream checks a CertRB against the committee of the parent's pre-tick ledger state). The
     * sink always calls this form. A verifier that holds a single committee ignores the slot.
     *
     * @param parentSlot the announcing parent RB's slot, or {@code -1} when the sink does not know
     *     the parent
     */
    default CertVerdict verify(byte[] certBytes, byte[] parentAnnounceHash, long parentSlot) {
      return verify(certBytes, parentAnnounceHash);
    }

    /**
     * Verify with the certifying block's slot too (WS93): a verifier that keeps network evidence
     * about its committee records when the certificate was adopted, so it can count it only once
     * the certifying block is immutable. The sink always calls this form.
     *
     * @param certifyingSlot the slot of the block carrying the certificate
     */
    default CertVerdict verify(
        byte[] certBytes, byte[] parentAnnounceHash, long parentSlot, long certifyingSlot) {
      return verify(certBytes, parentAnnounceHash, parentSlot);
    }

    /**
     * As above, also naming the certifying block by hash: a slot does not identify a block (two
     * forks can both have one at the slot), so an observer of which block carried a certificate
     * needs the hash. The sink calls this form.
     */
    default CertVerdict verify(
        byte[] certBytes,
        byte[] parentAnnounceHash,
        long parentSlot,
        long certifyingSlot,
        byte[] certifyingHash) {
      return verify(certBytes, parentAnnounceHash, parentSlot, certifyingSlot);
    }

    /**
     * The sink rolled back to {@code slot}: certificates in blocks after it are no longer on the
     * chain (WS93: they stop being network evidence). Stateless verifiers ignore it.
     */
    default void rollbackTo(long slot) {}

    /**
     * Fence ledger-backed committee reads and builds for the entire rollback, including re-derive
     * rollbacks that retain network evidence. Stateless verifiers just run the ledger operation.
     */
    default void withRollbackFence(long slot, Runnable rollback) {
      rollback.run();
    }
  }

  /**
   * <b>Gate B (M9.2 P2 §6.3)</b> — the authoritative phase-1 validation of a certified EB's tx
   * closure, consulted <b>after</b> the closure has been obtained (a missing/unobtainable closure
   * never reaches here — the cert block is held, CN26).
   *
   * <p>It <b>measures</b>; it does not route. Every obtained closure is folded — a rejection is
   * counted and made sticky, not acted on, because the closure is quorum-certified (see {@link
   * #foldOnCertificate}). The verdict is the divergence signal a future enforce flip needs, and the
   * PARK verdict is the one place it still halts, and only inside the fallback guard's window. The
   * concrete validator is {@link com.zw3rk.bean.node.leios.LeiosEbValidatingGate} (dual-state
   * apply over the live UTxO handle); {@link #ACCEPT_ALL} reports nothing at all, for the off-Leios
   * / no-multi-fork paths and every existing test.
   */
  @FunctionalInterface
  public interface ClosureValidator {

    /**
     * BEAN-AR-20260818-32 — the applied chain rolled back to {@code slot}; discard any verdict that
     * was computed against a UTxO base that no longer exists.
     *
     * <p>Default no-op, because a stateless validator ({@link #ACCEPT_ALL}, every lambda in tests)
     * has nothing to invalidate. A validator that MEMOISES must override it: a verdict keyed only
     * by EB hash outlives the base it was computed on, so a rollback-and-re-advance re-presenting
     * the same EB is otherwise served the pre-reorg answer.
     */
    default void rollbackTo(long slot) {}

    /**
     * The verdict for an obtained closure: agreement, disagreement, or park (see {@link Verdict}).
     */
    Verdict validate(long announceSlot, byte[] ebHash, List<byte[]> closure);

    /**
     * BEAN-AR-20260818-18 — as above, additionally naming the slot at which the verdict is being
     * computed: the <b>certifying</b> RB's slot, which is where this decision joins the applied
     * chain (announce + at least {@code MIN_CERTIFICATION_GAP} slots later).
     *
     * <p>A memoising validator must key its invalidation off THIS slot, not the announce slot. The
     * fold, the reuse marks and the UTxO base a verdict was computed against all belong to the
     * certifying block; a rollback landing inside the announce→certify window unwinds every one of
     * them while leaving an announce-keyed memo in place, so the next fork's certifying RB is
     * served the pre-reorg answer without re-validation.
     *
     * <p>Defaults to the announce-slot form, which is correct for a stateless validator ({@link
     * #ACCEPT_ALL}, every lambda in tests): with nothing memoised there is nothing to invalidate.
     */
    default Verdict validate(
        long announceSlot, long certifySlot, byte[] ebHash, List<byte[]> closure) {
      return validate(announceSlot, ebHash, closure);
    }

    /** Accept every closure — folds byte-identically to the pre-M9.2 (unvalidated) path. */
    ClosureValidator ACCEPT_ALL = (announceSlot, ebHash, closure) -> Verdict.FOLD;
  }

  /**
   * How a validated certified-EB closure routes at the fold point.
   *
   * <p>{@code detail} is a compact, machine-greppable <b>measurement</b> alongside the
   * human-readable {@code reason} — never a second reason, and never consulted by any routing
   * decision. Gate B fills it with the failing closure entry's index and, for a {@code
   * BadInputsUTxO}, the 3-state classification of the missing inputs ({@link
   * com.zw3rk.bean.node.leios.MissingInputStates}). Empty on {@link Decision#FOLD} and
   * whenever nothing was measured.
   */
  public record Verdict(Decision decision, String reason, String detail) {

    public enum Decision {
      /**
       * Every EB tx validated (or was best-effort skipped) — fold the closure (pre-M9.2 behaviour).
       */
      FOLD,
      /**
       * An EB tx failed phase-1. The closure is still FOLDED on the certificate's authority (the
       * quorum outranks bean's local verdict) and the disagreement is recorded — the name is
       * retained because it is the gate's own verdict vocabulary, which this fix deliberately does
       * not change: Gate B must keep computing and reporting the divergence signal a future enforce
       * flip needs. Only the ROUTING changed. See {@link EbFoldingBlockSink#foldOnCertificate}.
       */
      BODY_ONLY,
      /** An EB tx failed phase-1 in ENFORCE mode — park the CertRB (owner-gated, do not fold). */
      PARK,
      /**
       * Fold path only: an EB tx failed a rule that read account/certificate state, and that live
       * state had already folded a block at or after this certifying RB (a boot replay below a
       * re-folded σ tracker), so the failure is about another ledger instant. Neither agreement nor
       * disagreement: the closure FOLDS on the certificate's authority, in either mode, and the
       * event is counted as {@code LeiosClosureDivergence.Kind.UNJUDGED_ACCOUNT_STATE_AHEAD}.
       */
      UNJUDGED_ACCOUNT_STATE_AHEAD
    }

    /** All txs valid — fold the closure. */
    public static final Verdict FOLD = new Verdict(Decision.FOLD, "", "");

    /** MONITOR: an EB tx failed phase-1 — record the disagreement; the closure is folded. */
    public static Verdict bodyOnly(String reason) {
      return bodyOnly(reason, "");
    }

    /** As above, carrying the measurement {@code detail}. */
    public static Verdict bodyOnly(String reason, String detail) {
      return new Verdict(Decision.BODY_ONLY, reason, detail);
    }

    /** ENFORCE: an EB tx failed phase-1 — park the CertRB (do not fold divergent state). */
    public static Verdict park(String reason) {
      return park(reason, "");
    }

    /** As above, carrying the measurement {@code detail}. */
    public static Verdict park(String reason, String detail) {
      return new Verdict(Decision.PARK, reason, detail);
    }

    /** The failure read account state already past this CertRB — not judged; fold. */
    public static Verdict unjudgedAccountStateAhead(String reason, String detail) {
      return new Verdict(Decision.UNJUDGED_ACCOUNT_STATE_AHEAD, reason, detail);
    }
  }

  /** A registered announcement: the announcing RB's slot and the announced EB's hash. */
  public record Announced(long announceSlot, byte[] ebHash) {}

  /**
   * WS97 — decode an announcement straight from a Praos header's CBOR ({@code [header_body,
   * body_signature]}, the verbatim bytes {@code
   * com.zw3rk.bean.network.protocols.chainsync.BlockHeader#rawHeader()} captures off
   * ChainSync's {@code RollForward}), without needing the block body at all. The {@code
   * leios_announcement} field lives entirely inside the KES-signed header, so the announcement is
   * known the instant the header is validated — well before BlockFetch retrieves the body, let
   * alone before the block is folded. This is the <b>earliest safe point</b> to start a closure
   * prefetch ({@link ClosurePrefetcher#schedule}): on a fast catch-up the announcing and certifying
   * RBs can be adopted back to back (WS93), leaving the apply-time trigger in {@link
   * #applyBlock(LedgerPoint, byte[])} almost no head start — the whole point of spending the
   * announce→certify gap (WS85).
   *
   * <p>Returns {@code null} for a non-announcing header, a header this decoder cannot parse, or any
   * other decode failure — never throws, since a prefetch-trigger failure must never cost the
   * caller anything beyond "no head start" (exactly {@link ClosurePrefetcher}'s own contract).
   * Idempotent with the later registration in {@link #applyBlock(LedgerPoint, byte[])}: both paths
   * may fire for the same announcing RB (the prefetch pool dedupes per EB hash), and neither
   * replaces the announcer registry {@link #applyBlock(LedgerPoint, byte[])} still populates at
   * apply time — this method only ever feeds a prefetcher, never the fold.
   */
  public static Announced decodeHeaderAnnouncement(byte[] praosHeaderCbor) {
    try {
      PraosHeader header = PraosHeader.decode(praosHeaderCbor);
      if (header.leiosAnnouncement().isEmpty()) {
        return null; // a plain (non-announcing) RB, or a pre-Leios 10-field header
      }
      com.zw3rk.bean.cbor.CborReader ann =
          new com.zw3rk.bean.cbor.CborReader(
              MemorySegment.ofArray(header.leiosAnnouncement().get()));
      ann.readArrayHeader();
      return new Announced(header.slot(), CborSegments.bytes(ann.readByteString()));
    } catch (RuntimeException undecodable) {
      return null;
    }
  }

  private static final System.Logger LOG = System.getLogger(EbFoldingBlockSink.class.getName());

  /** How long a registered announcer is retained (slots) before pruning. */
  private static final long ANNOUNCER_RETENTION_SLOTS = 4_320;

  /** Poll interval while waiting for a cert block's closure to land. */
  private static final long CLOSURE_POLL_MILLIS = 200;

  /**
   * Initial poll/redial backoff while STALLING. Each round is a real multi-source dial ({@link
   * ClosureFetcher#fetchUnbudgeted}), so the interval doubles up to {@link
   * #CLOSURE_STALL_POLL_MAX_MILLIS} to avoid self-inflicted upstream rate-limit during a long hold.
   */
  private static final long CLOSURE_STALL_POLL_INITIAL_MILLIS = 500;

  /** Cap for stall poll backoff — long enough to spread dials, short enough to keep trying. */
  private static final long CLOSURE_STALL_POLL_MAX_MILLIS = 8_000;

  /**
   * Bounded targeted-fetch attempts before the loud body-only fallback (never a wedge).
   *
   * <p>Public because it is the size of the budget a shared coordinator spends on behalf of BOTH
   * fold sinks ({@link com.zw3rk.bean.node.leios.LeiosSharedClosureBudget}) — the number has
   * to be the same one, not a second copy that can drift away from this loop.
   */
  public static final int CLOSURE_FETCH_ATTEMPTS = 3;

  /**
   * A durable-settled-frontier supplier that never triggers the #131 skip (the pre-#131 / off-Leios
   * / no-multi-fork / registry-only test composition): {@code Long.MIN_VALUE} is below every real
   * slot, so {@code point.slot() <= frontier} is never true and Gate B always runs.
   */
  private static final LongSupplier NO_SETTLED_FRONTIER = () -> Long.MIN_VALUE;

  /**
   * The sink this folder folds into. Not final: the collateral recorder is interposed here at
   * wiring time, because a certified closure is applied to this delegate and a wrapper around the
   * folder never sees it. Volatile so the follow thread observes that one replacement. Boot does it
   * before the follow loop starts, and a second call leaves the recorder in place.
   */
  private volatile BlockSink delegate;

  private final ClosureResolver ebClosure;
  private final Function<byte[], Optional<Announced>> parentAnnouncementFallback;
  private final long closureWaitMillis;
  // Stall-before-concede (2026-08-26). Default 0 = the historical behaviour; the live folds set it.
  private volatile long closureStallMillis;

  /** The live stall held back until the boot replay ends ({@link #deferClosureStallUntilLive}). */
  private volatile long deferredClosureStallMillis;

  private volatile StallTimer stallTimer = StallTimer.SYSTEM;
  private volatile ClosureRepairQueue repairQueue = ClosureRepairQueue.NONE;
  private volatile ClosureAttemptSummary closureAttemptSummary = ClosureAttemptSummary.NONE;
  // WS85: off by default (NONE) — every existing composition and test keeps dialling only at
  // cert time, exactly as before, with no wiring.
  private volatile ClosurePrefetcher closurePrefetcher = ClosurePrefetcher.NONE;
  private final ClosureFetcher closureFetcher;
  private final ClosureValidator closureValidator; // Gate B (M9.2 P2) — ACCEPT_ALL ⇒ pre-M9.2 fold

  /**
   * #131 — the durable settled frontier: the highest slot durably folded into the UTxO sink's
   * settled LSM runs ({@code SnapshotUtxoLsm.highestFlushedSlot}). A certified EB whose CertRB is
   * at or below this frontier was ALREADY durably folded on THIS (same) chain — {@code
   * GenesisOverlayResume.REALIGN_TO_TIP} is same-chain-only — so re-validating it against the ahead
   * runs (which already contain its own spends) can only false-reject. Below the frontier Gate B is
   * SKIPPED and the closure folds unvalidated; above it Gate B runs unchanged (M9.2 monitor /
   * enforce preserved). {@link #NO_SETTLED_FRONTIER} disables the skip entirely.
   */
  private final LongSupplier durableSettledFrontier;

  /**
   * The park → MONITOR auto-fallback guard (M9.2 enforce-safety): when a certified EB's closure
   * PARKs under ENFORCE, this decides whether to keep parking (within the first window — the
   * enforce benefit) or converge once the SAME CertRB has persistently blocked the follow beyond
   * the window, so a genuinely-invalid certified EB can never wedge the node forever. Past the
   * window it folds on the certificate ({@link #foldOnCertificate}), not body-only: ending enforce
   * in the same silent divergence monitor had, two minutes later, is not a fallback. {@code null} ⇒
   * no guard wired: a PARK throws unconditionally, exactly the pre-guard behaviour (every
   * ACCEPT_ALL / monitor / registry-only / test composition). A single instance is shared across
   * the two fold sinks (UTxO + σ) AND reused across every reconnect, so its per-CertRB window state
   * survives the park → reconnect → re-fetch loop (the correctness crux — see {@link
   * LeiosParkFallbackTracker}).
   */
  private final LeiosParkFallbackTracker parkFallback;

  /** Announcing-RB header hash (hex) → its announcement, from adopted 12-field headers. */
  private final Map<String, Announced> announcers = new ConcurrentHashMap<>();

  /**
   * P2a — the CIP-0164 work-reuse set for the chain currently applied through this sink. Per-sink
   * (the UTxO and σ decorators each own one, and see the same blocks): sharing a single instance
   * would let the UTxO fold's marks starve the σ fold of the same block's transactions.
   */
  private final LeiosEbReuseSet reuse = new LeiosEbReuseSet();

  /**
   * The sticky, operator-visible record of every closure that did not take the clean path — a
   * Gate-B disagreement folded on the certificate, or a closure that could not be obtained at all.
   *
   * <p>Defaults to a private instance so every existing composition (and every test) keeps working
   * with no wiring. Production shares ONE instance across the two fold sinks (UTxO + σ) via {@link
   * #setClosureDivergence}, so a single certified RB — seen by both — counts once, and the periodic
   * Leios status line reports one number an operator can compare with chain data.
   */
  private volatile LeiosClosureDivergence divergence = new LeiosClosureDivergence();

  /**
   * F5: the L-CERT posture default, ENFORCE unless {@code -Dcardano.bean.leios.cert.enforce=false}
   * (owner 2026-11-14, "fix and flip"; that property only boots with {@code --leios}). Upstream
   * refuses a CertRB whose certificate does not verify, whose parent announced nothing, or for which
   * no committee exists (ouroboros-consensus {@code 1f2984cc} {@code
   * Ouroboros/Consensus/Storage/LedgerDB/Forker.hs:641-667}), and only then applies the closure,
   * without validating it, on the certificate's authority ({@code :676-683}, {@code :897-907}). The
   * old MONITOR default let a {@code leios_certified} header bit alone fold the closure. The live
   * evidence for the flip: every magic-164 certificate bean observed verified (WS98 15,507 of 15,507
   * over epochs 17 to tip on the old chain; the leios-cert status line on the rc-2026w42+ chain
   * {@code local-invalid=0 no-committee=0} through 2026-11-04; the 2026-10-29 oracle 21/21 against
   * the Haskell committee).
   */
  private static final boolean CERT_ENFORCE_DEFAULT = liveCertEnforce();

  /**
   * Consensus certificate verifier (L-CERT).
   *
   * <p>The default is permissive, and that is a deliberate, guarded choice rather than the original
   * oversight. Inverting it to {@link CertVerifier#NOT_WIRED} was tried first and is the wrong
   * tool: this sink is composed by ~20 closure-mechanics tests (fetch, stall, repair queue, Gate B)
   * that have nothing to say about certificates, and an unverifiable default silently turns their
   * certified folds into body-only applies — 48 failures whose message points at the closure
   * machinery rather than at the missing wiring. It taxes the wrong population: the hazard is a
   * PRODUCTION sink nobody wired, not a unit test composing a decorator.
   *
   * <p>So the hazard is guarded where it actually lives, by {@code
   * Regression_lcert_every_production_sink_declares_a_cert_posture}, which fails the build naming
   * the file and line of any production construction site that does not set a posture. That is a
   * better signal than a behaviour change: it names the omission instead of manifesting as a
   * mysterious fold that stopped happening.
   */
  private volatile CertVerifier certVerifier = CertVerifier.ACCEPT_ALL;

  /**
   * Whether a certificate verdict other than VALID rejects the block (ENFORCE, the default) or is
   * only recorded (MONITOR, via {@code -Dcardano.bean.leios.cert.enforce=false}). Per-sink rather
   * than a mutable static, so the posture is explicit at the wiring site and a test can pin both
   * arms without leaking global state between tests. The field default is {@link
   * #CERT_ENFORCE_DEFAULT} (ENFORCE); production always declares the live posture explicitly via
   * {@link #liveCertEnforce()} (P2).
   */
  private volatile boolean certEnforce = CERT_ENFORCE_DEFAULT;

  /**
   * F5: whether the posture above binds right now. Upstream checks the certificate on a fresh
   * application only, not on the reapplication of an adopted block ({@link LeiosCertEnforceGate}).
   * Defaults to a gate that is live from the start; production shares one gate, armed after the
   * boot replays, across its fold sinks ({@link #setCertEnforceGate}).
   */
  private volatile LeiosCertEnforceGate certEnforceGate = LeiosCertEnforceGate.live();

  /**
   * R3: header/body consistency enforcement, separate from the verdict switch above. ON unless
   * {@code -Dcardano.bean.leios.cert.structural.enforce=false}; MONITOR counts a mismatch as {@code
   * malformed} and applies the block as before. The field default is {@link
   * #liveStructuralEnforce()} (ENFORCE); production always declares the live posture explicitly
   * (P3).
   */
  private volatile boolean certStructuralEnforce = liveStructuralEnforce();

  /**
   * F5: the structural posture a PRODUCTION fold sink declares. ON unless {@code
   * -Dcardano.bean.leios.cert.structural.enforce=false} (LF1: that property only boots with
   * {@code --leios}). This is upstream's {@code blockMatchesHeader}: the body certificate's
   * presence must equal the header's {@code leios_certified} bit, and a certificate and
   * transactions never share a body ({@code Shelley/Ledger/Block.hs:224-236}, refused at BlockFetch
   * in {@code BlockFetch/ClientInterface.hs:179-181}). Leios-only: only Dijkstra headers produce
   * the facts it judges, so mainnet Conway blocks never reach it. Tests composing a sink for
   * closure mechanics declare the MONITOR arm explicitly via {@link #setCertStructuralEnforce},
   * as the field default is ENFORCE (P3).
   */
  public static boolean liveStructuralEnforce() {
    String v = System.getProperty("cardano.bean.leios.cert.structural.enforce");
    return v == null || !v.trim().equalsIgnoreCase("false");
  }

  /**
   * F5: the certificate-verdict posture, ON unless {@code -Dcardano.bean.leios.cert.enforce=false}
   * (LF1: that property only boots with {@code --leios}). See {@link #CERT_ENFORCE_DEFAULT}.
   */
  public static boolean liveCertEnforce() {
    String v = System.getProperty("cardano.bean.leios.cert.enforce");
    return v == null || !v.trim().equalsIgnoreCase("false");
  }

  /**
   * Where certificate verdicts are recorded. A private instance by default; production shares one
   * across its fold sinks ({@link #setCertObservation}) so a block is verified and counted once.
   */
  private volatile LeiosCertObservation certObservation = new LeiosCertObservation();

  /** WS72 diagnostic, default off: see {@link LeiosCertJournal}. */
  private final LeiosCertJournal certJournal = LeiosCertJournal.fromProperty();

  /** How often the #131 frontier skip is logged after the first (P3 — it used to be silent). */
  private static final long FRONTIER_SKIP_LOG_EVERY = 1_000;

  /**
   * How often a closure fault is logged after the first. The COUNT is never throttled — it rides
   * the status line — so exhausting this costs detail, never magnitude (the {@code
   * LeiosVoteTally.INVALID_LOG_BUDGET} lesson: a diagnostic that floods a multi-gigabyte log makes
   * the condition it reports less visible, not more).
   */
  private static final long DIVERGENCE_LOG_EVERY = 250;

  /** Count of certified EBs whose Gate B run was skipped by the #131 settled-frontier rule. */
  private final java.util.concurrent.atomic.AtomicLong frontierSkips =
      new java.util.concurrent.atomic.AtomicLong();

  /**
   * @param delegate the underlying sink (its 3-arg {@code applyBlock} folds closure + block)
   * @param ebClosure resolves an (announce slot, EB hash) to the retained EB tx closure, if held
   * @param parentAnnouncementFallback resolves a parent header hash to its announcement when the
   *     in-memory registry misses (e.g. a resume right at a cert block) — typically a ChainDb
   *     header lookup; {@code null} ⇒ registry-only
   * @param closureWaitMillis how long a cert block waits for its closure per fetch round
   * @param closureFetcher the targeted on-demand EB fetch (WP9); {@link ClosureFetcher#NONE} to
   *     rely on the resolver alone
   */
  public EbFoldingBlockSink(
      BlockSink delegate,
      ClosureResolver ebClosure,
      Function<byte[], Optional<Announced>> parentAnnouncementFallback,
      long closureWaitMillis,
      ClosureFetcher closureFetcher) {
    this(
        delegate,
        ebClosure,
        parentAnnouncementFallback,
        closureWaitMillis,
        closureFetcher,
        ClosureValidator.ACCEPT_ALL);
  }

  /**
   * As above, additionally <b>Gate B</b>-validating an obtained certified-EB closure before folding
   * (M9.2 P2 §6.3): {@code closureValidator} returns FOLD / BODY_ONLY / PARK. Pass {@link
   * ClosureValidator#ACCEPT_ALL} for the pre-M9.2 (fold-every-closure) behaviour. Gate B runs for
   * every certified EB (no realign skip).
   */
  public EbFoldingBlockSink(
      BlockSink delegate,
      ClosureResolver ebClosure,
      Function<byte[], Optional<Announced>> parentAnnouncementFallback,
      long closureWaitMillis,
      ClosureFetcher closureFetcher,
      ClosureValidator closureValidator) {
    this(
        delegate,
        ebClosure,
        parentAnnouncementFallback,
        closureWaitMillis,
        closureFetcher,
        closureValidator,
        NO_SETTLED_FRONTIER);
  }

  /**
   * As above, additionally <b>skipping Gate B for an already-settled certified EB</b> on a realign
   * resume (#131): {@code durableSettledFrontier} supplies the highest slot durably folded into the
   * UTxO sink's settled runs. A certified EB whose CertRB is at or below that frontier was already
   * durably folded on this (same) chain — {@code REALIGN_TO_TIP} is same-chain-only — so it folds
   * <b>unvalidated</b> (idempotent for the UTxO sink; first-time-correct-once for the σ sink via
   * its per-point idempotency guard) rather than being re-validated against the ahead runs (which
   * would read its own inputs as already-spent and false-reject). Above the frontier Gate B runs
   * exactly as in the 6-arg form. Pass {@link #NO_SETTLED_FRONTIER} (or use the 6-arg form) to
   * disable the skip.
   */
  public EbFoldingBlockSink(
      BlockSink delegate,
      ClosureResolver ebClosure,
      Function<byte[], Optional<Announced>> parentAnnouncementFallback,
      long closureWaitMillis,
      ClosureFetcher closureFetcher,
      ClosureValidator closureValidator,
      LongSupplier durableSettledFrontier) {
    this(
        delegate,
        ebClosure,
        parentAnnouncementFallback,
        closureWaitMillis,
        closureFetcher,
        closureValidator,
        durableSettledFrontier,
        null);
  }

  /**
   * As above, additionally wiring the <b>park → MONITOR auto-fallback guard</b> (M9.2 enforce
   * safety): a certified EB that PARKs under ENFORCE stays parked only for the guard's first
   * window, then — if the SAME CertRB keeps blocking the follow past it — folds on the
   * certificate's authority + a loud banner, so an invalid certified EB can never wedge the node
   * forever. {@code parkFallback == null} is exactly the 7-arg behaviour (a PARK throws
   * unconditionally). The <b>same</b> tracker instance must be passed to both fold sinks (UTxO + σ)
   * and reused across reconnects for its per-CertRB window state to survive the park → reconnect →
   * re-fetch loop.
   */
  public EbFoldingBlockSink(
      BlockSink delegate,
      ClosureResolver ebClosure,
      Function<byte[], Optional<Announced>> parentAnnouncementFallback,
      long closureWaitMillis,
      ClosureFetcher closureFetcher,
      ClosureValidator closureValidator,
      LongSupplier durableSettledFrontier,
      LeiosParkFallbackTracker parkFallback) {
    this(
        delegate,
        ebClosure,
        parentAnnouncementFallback,
        closureWaitMillis,
        closureFetcher,
        closureValidator,
        durableSettledFrontier,
        parkFallback,
        CertVerifier.ACCEPT_ALL);
  }

  /**
   * As above, additionally wiring a consensus {@link CertVerifier} for on-chain Leios certificates
   * (L-CERT).
   */
  public EbFoldingBlockSink(
      BlockSink delegate,
      ClosureResolver ebClosure,
      Function<byte[], Optional<Announced>> parentAnnouncementFallback,
      long closureWaitMillis,
      ClosureFetcher closureFetcher,
      ClosureValidator closureValidator,
      LongSupplier durableSettledFrontier,
      LeiosParkFallbackTracker parkFallback,
      CertVerifier certVerifier) {
    this.delegate = delegate;
    this.ebClosure = ebClosure == null ? ClosureResolver.NONE : ebClosure;
    this.parentAnnouncementFallback = parentAnnouncementFallback;
    this.closureWaitMillis = closureWaitMillis;
    this.closureFetcher = closureFetcher == null ? ClosureFetcher.NONE : closureFetcher;
    this.closureValidator =
        closureValidator == null ? ClosureValidator.ACCEPT_ALL : closureValidator;
    this.durableSettledFrontier =
        durableSettledFrontier == null ? NO_SETTLED_FRONTIER : durableSettledFrontier;
    this.parkFallback = parkFallback;
    this.certVerifier = certVerifier == null ? CertVerifier.ACCEPT_ALL : certVerifier;
  }

  /**
   * Registry-only, no-wait, no-fetch decorator with custom certificate verifier — test and mock
   * composition form.
   */
  public EbFoldingBlockSink(
      BlockSink delegate, ClosureResolver ebClosure, CertVerifier certVerifier) {
    this(
        delegate,
        ebClosure,
        null,
        0,
        ClosureFetcher.NONE,
        ClosureValidator.ACCEPT_ALL,
        NO_SETTLED_FRONTIER,
        null,
        certVerifier);
  }

  /** Registry-only, no-wait, no-fetch decorator — the unit-test / simple-composition form. */
  public EbFoldingBlockSink(BlockSink delegate, ClosureResolver ebClosure) {
    this(delegate, ebClosure, null, 0, ClosureFetcher.NONE);
  }

  /** The sink this decorator folds into (WS94: {@code PreFoldGovernanceSink} finds the tracker). */
  BlockSink delegate() {
    return delegate;
  }

  /**
   * Put {@code next} in front of the current delegate. Wiring only, before any block is applied.
   * The caller keeps this idempotent: a second collateral recorder must not nest.
   */
  void interposeDelegate(BlockSink next) {
    if (next == null) {
      throw new IllegalArgumentException("delegate");
    }
    this.delegate = next;
  }

  /**
   * Share ONE {@link LeiosClosureDivergence} across the two fold sinks (UTxO + σ), so a certified
   * RB both of them see counts once. Set at wiring time, before any block flows; {@code null} is
   * ignored (the sink keeps its own instance rather than losing the record).
   */
  public void setClosureDivergence(LeiosClosureDivergence shared) {
    if (shared != null) {
      this.divergence = shared;
    }
  }

  /**
   * How long the fold <b>stalls</b>, still dialing every closure source, before it gives up and
   * holds a CertRB (CN26; it used to apply it body-only). {@code 0} (the default) is the
   * pre-2026-08-26 behaviour.
   *
   * <p><b>Why stalling is the right trade.</b> On 2026-08-25 the closure for EB {@code
   * 9db9c96f625f} missed the ordinary ~30 s budget and the CertRB at slot 1581015 folded body-only.
   * The closure was not gone — the same upstream served it during the from-genesis rebuild — but
   * body-only had already diverged the local UTxO/σ from the chain, which cost 59 consecutive
   * orphaned forges and a terminal vote/certify suspension. A stall spends FOLLOWING LATENCY, which
   * the node recovers from in seconds; conceding spends LEDGER CORRECTNESS, which it never recovers
   * from without a rebuild. So the stall is set for live folds and left at 0 for the boot replay,
   * which walks millions of historical blocks and must never pause on any one of them.
   */
  public void setClosureStallMillis(long millis) {
    this.closureStallMillis = Math.max(0L, millis);
  }

  /**
   * Record the live stall without arming it. The boot replay drives this same sink before the
   * follow starts, and it must never pause on a historical CertRB whose closure is unobtainable
   * (ZD54); {@link #armDeferredClosureStall} switches the stall on once the replay has finished.
   */
  public void deferClosureStallUntilLive(long millis) {
    this.deferredClosureStallMillis = Math.max(0L, millis);
  }

  /** Arm the stall recorded by {@link #deferClosureStallUntilLive} (idempotent; 0 if none). */
  public void armDeferredClosureStall() {
    this.closureStallMillis = deferredClosureStallMillis;
  }

  /**
   * The monotonic clock and sleep the closure wait and the stall run on. Production uses {@link
   * System#nanoTime} and {@link Thread#sleep}; a test injects a fake so a deadline boundary is hit
   * exactly, not by chance.
   */
  interface StallTimer {
    long nanoTime();

    void sleepMillis(long millis) throws InterruptedException;

    StallTimer SYSTEM =
        new StallTimer() {
          @Override
          public long nanoTime() {
            return System.nanoTime();
          }

          @Override
          public void sleepMillis(long millis) throws InterruptedException {
            Thread.sleep(millis);
          }
        };
  }

  /** Test seam: replace the clock and sleep of the closure wait and stall. */
  void setStallTimer(StallTimer timer) {
    this.stallTimer = timer == null ? StallTimer.SYSTEM : timer;
  }

  /**
   * Where an unobtainable closure is reported so it keeps being fetched. Without one, the held
   * certifying block waits only on the fold's own bounded fetch rounds (CN26).
   */
  public void setClosureRepairQueue(ClosureRepairQueue queue) {
    if (queue != null) {
      this.repairQueue = queue;
    }
  }

  /**
   * WS85: where a newly-registered announcement is reported so it can be fetched ahead of its
   * certifying RB. {@code null} leaves prefetching off (the pre-WS85 behaviour).
   */
  public void setClosurePrefetcher(ClosurePrefetcher prefetcher) {
    if (prefetcher != null) {
      this.closurePrefetcher = prefetcher;
    }
  }

  /**
   * Renders the recorded fetch attempts for one EB — source, outcome, elapsed per dial — so the
   * concession banner can say WHAT happened instead of a bare attempt count (the 2026-08-30
   * forensic gap). {@link #NONE} returns {@code ""}, which keeps the historical wording. Must not
   * throw; a violation is contained and degrades to the bare count.
   */
  @FunctionalInterface
  public interface ClosureAttemptSummary {
    String summarize(long announceSlot, byte[] ebHash);

    ClosureAttemptSummary NONE = (announceSlot, ebHash) -> "";
  }

  /**
   * The live folds wire {@code LeiosClosureFetchJournal::summarize}; default keeps the bare count.
   */
  public void setClosureAttemptSummary(ClosureAttemptSummary summary) {
    if (summary != null) {
      this.closureAttemptSummary = summary;
    }
  }

  /** Consensus certificate verifier (L-CERT). See the field for why the default is permissive. */
  public void setCertVerifier(CertVerifier verifier) {
    this.certVerifier = verifier == null ? CertVerifier.ACCEPT_ALL : verifier;
  }

  public CertVerifier certVerifier() {
    return certVerifier;
  }

  /**
   * L-CERT posture: {@code true} (the default, F5) rejects a block whose certificate is not VALID;
   * {@code false} ({@code -Dcardano.bean.leios.cert.enforce=false}) records the verdict and applies
   * the block, certified closure included, exactly as without L-CERT. Header/body consistency has
   * its own switch, {@link #setCertStructuralEnforce}. The posture binds only while the {@link
   * #setCertEnforceGate gate} says the block is a fresh application.
   */
  public void setCertEnforce(boolean enforce) {
    this.certEnforce = enforce;
  }

  public boolean certEnforce() {
    return certEnforce;
  }

  /**
   * F5: share one {@link LeiosCertEnforceGate} across the node's fold sinks, so the boot replays
   * and the deep re-anchor re-derive reapply the adopted chain without re-judging its certificates,
   * as upstream's {@code ReapplyVal}. {@code null} keeps the current gate.
   */
  public void setCertEnforceGate(LeiosCertEnforceGate gate) {
    if (gate != null) {
      this.certEnforceGate = gate;
    }
  }

  public LeiosCertEnforceGate certEnforceGate() {
    return certEnforceGate;
  }

  /** R3 posture: {@code true} rejects a block whose header and body disagree about Leios. */
  public void setCertStructuralEnforce(boolean enforce) {
    this.certStructuralEnforce = enforce;
  }

  public boolean certStructuralEnforce() {
    return certStructuralEnforce;
  }

  /** Share one verdict record across the node's fold sinks. {@code null} keeps the current one. */
  public void setCertObservation(LeiosCertObservation observation) {
    if (observation != null) {
      this.certObservation = observation;
    }
  }

  public LeiosCertObservation certObservation() {
    return certObservation;
  }

  /** The sticky closure-fault record this sink writes (counters + latched first occurrence). */
  public LeiosClosureDivergence closureDivergence() {
    return divergence;
  }

  /**
   * L-CERT: check the block's Leios certificate, record the verdict, and refuse the block unless it
   * is VALID (F5, upstream {@code Forker.applyBlock}, ouroboros-consensus {@code 1f2984cc} {@code
   * Ouroboros/Consensus/Storage/LedgerDB/Forker.hs:641-667}). A CertRB whose announcing parent is
   * unknown has no committee epoch and is UNVERIFIABLE, as upstream refuses {@code
   * LeiosCertificateWithoutAnnouncement} ({@code :642-644}). Only a refused block stops here: the
   * caller folds the closure of an accepted one on the certificate's authority.
   *
   * <p>The structural rules of upstream's {@code blockMatchesHeader} — {@code leios_certified} must
   * match the body's certificate segment, and a body carries a certificate XOR transactions — have
   * their own switch, {@link #setCertStructuralEnforce}.
   *
   * <p>Both bind on a fresh application only ({@link LeiosCertEnforceGate}): a reapplication of the
   * adopted chain records the verdict and applies the block, as upstream's {@code ReapplyVal}
   * skips the check. {@code -Dcardano.bean.leios.cert.enforce=false} keeps the old observe-only
   * posture for the verdict.
   */
  private void observeCertificate(LedgerPoint point, LeiosHeaderFacts facts) {
    String blockHex = HexFormat.of().formatHex(point.hash());
    String malformed = null;
    if (facts.leiosCert().isPresent() && isEmptyArray(facts.leiosCert().get())) {
      // M7: upstream reads a non-nil leios_certificate with the LeiosCert decoder, a record of 2
      // (cardano-ledger 9df9f98c DecCBOR.hs:721-723), which refuses the empty array: the block
      // does not decode there, whatever leios_certified says.
      malformed =
          "carries leios_cert = [] (an empty array), which upstream's LeiosCert decoder refuses";
    } else if (!facts.certified() && facts.leiosCert().isPresent()) {
      malformed = "asserts leiosCertified=false but carries a leios_cert body segment";
    } else if (facts.certified() && facts.leiosCert().isEmpty()) {
      malformed = "asserts leiosCertified=true but carries no leios_cert body segment";
    } else if (facts.leiosCert().isPresent() && facts.bodyHasTxs()) {
      malformed = "carries both a leios_cert and transactions (a certificate XOR transactions)";
    } else if (facts.certified() && facts.prevHash() == null) {
      malformed = "is a certifying block with no parent hash to verify the certificate against";
    }
    if (malformed != null) {
      if (certObservation.malformed(blockHex, point.slot(), malformed) && certJournal != null) {
        certJournal.malformed(point.hash(), point.slot(), malformed);
      }
      if (certStructuralEnforce && certEnforceGate.enforcing()) {
        throw new LeiosCertValidationException(
            "block " + shortHex(point.hash()) + " (slot " + point.slot() + ") " + malformed);
      }
      // F5: the structural escape must not turn the header bit back into a fold authority. A block
      // that claims leios_certified folds its parent's closure (applyWithFacts), so under
      // certificate enforcement a malformed certifying block — no verified certificate — is refused
      // whatever the structural switch says. Upstream applies a block without a certificate as an
      // ordinary Praos block and folds no closure (Forker.hs:625-630).
      if (facts.certified() && certEnforce && certEnforceGate.enforcing()) {
        throw new LeiosCertValidationException(
            "block "
                + shortHex(point.hash())
                + " (slot "
                + point.slot()
                + ") claims leios_certified but "
                + malformed
                + ": no verified certificate, refused (set"
                + " -Dcardano.bean.leios.cert.enforce=false to observe only)");
      }
      return;
    }
    if (!facts.certified()) {
      return;
    }
    byte[] certBytes = facts.leiosCert().get();
    byte[] parentHash = facts.prevHash();
    // L-CERTFOLLOW: the committee is the announcing parent's epoch, so the verifier needs the
    // parent's slot, not this block's.
    Announced parent = resolveParentAnnouncement(parentHash);
    long parentSlot = parent == null ? -1 : parent.announceSlot();
    CertVerdict verdict =
        certObservation.observe(
            blockHex,
            point.slot(),
            () -> {
              if (certJournal != null) {
                certJournal.certBlock(point.hash(), point.slot(), parentHash);
              }
              return certVerifier.verify(
                  certBytes, parentHash, parentSlot, point.slot(), point.hash());
            });
    if (certEnforce && certEnforceGate.enforcing() && verdict != CertVerdict.VALID) {
      throw new LeiosCertValidationException(
          "cert block "
              + shortHex(point.hash())
              + " (slot "
              + point.slot()
              + ") carries a Leios certificate for announcing parent "
              + shortHex(parentHash)
              + (verdict == CertVerdict.INVALID
                  ? " that does not verify"
                  : " that could not be verified (no committee, or no known announcing parent)")
              + "; refused (set -Dcardano.bean.leios.cert.enforce=false to observe only)");
    }
  }

  /**
   * Told when this fold has finished a block (applied it, with its closure or conceded body-only)
   * and when it rolled back. Not told when an apply throws (a park): that block is not finished.
   * Must not throw. Used by the N2C LocalChainSync server, which must not judge a CertRB's closure
   * missing before the fold is done with it (rc-2026w44, {@link N2cCertRbClosures}).
   */
  public interface FoldObserver {
    void folded(LedgerPoint point);

    void rolledBack(LedgerPoint point);

    /** Observes nothing. */
    FoldObserver NONE =
        new FoldObserver() {
          @Override
          public void folded(LedgerPoint point) {}

          @Override
          public void rolledBack(LedgerPoint point) {}
        };
  }

  private volatile FoldObserver foldObserver = FoldObserver.NONE;

  /** Tell {@code observer} about every finished block and every rollback of this fold. */
  public void setFoldObserver(FoldObserver observer) {
    this.foldObserver = observer == null ? FoldObserver.NONE : observer;
  }

  @Override
  public void applyBlock(LedgerPoint point, byte[] rawBlock) {
    applyWithFacts(point, rawBlock, leiosHeaderFacts(rawBlock), null);
    foldObserver.folded(point);
  }

  private void applyWithFacts(
      LedgerPoint point, byte[] rawBlock, LeiosHeaderFacts facts, PreDecodedBlock pre) {
    if (facts != null && facts.announced() != null) {
      // Register the announcer — the ONLY thing an announcing RB contributes here. Its EB's txs
      // are applied later, iff a direct child certifies them (the upstream rule).
      announcers.put(HexFormat.of().formatHex(point.hash()), facts.announced());
      pruneAnnouncers(point.slot());
      // WS85: best-effort head start — give the announce→certify gap to a background, bounded
      // fetch instead of leaving it idle. NONE by default (off-Leios / no-multi-fork / every
      // existing test composition): never throws, never affects what obtainClosure does below.
      try {
        closurePrefetcher.schedule(facts.announced().announceSlot(), facts.announced().ebHash());
      } catch (RuntimeException prefetchBug) {
        LOG.log(
            System.Logger.Level.WARNING,
            "⚠️ Leios closure prefetch scheduling threw (ignored — cert time dials as usual): "
                + prefetchBug);
      }
    }
    if (facts != null) {
      observeCertificate(point, facts); // refuses a CertRB without a VALID certificate (F5)
    }
    if (facts != null && facts.certified()) {
      Announced parent = resolveParentAnnouncement(facts.prevHash());
      if (parent == null) {
        // UNOBTAINABLE, not a disagreement: the announced EB was never even identified, so there is
        // nothing to fold on the certificate's authority. Unchanged by CN26 (it names no closure to
        // hold for): body-only, counted in its OWN class, because conflating it with a Gate-B
        // disagreement is how the live defect stayed invisible.
        applyBodyOnlyUnidentified(
            point, rawBlock, "has no known announcing parent " + shortHex(facts.prevHash()));
        return;
      }
      List<byte[]> closure = obtainClosure(parent, point);
      if (closure == null) {
        // Also UNOBTAINABLE: a genuine data-availability failure. bean does not hold the
        // transactions, so it cannot apply them however authoritative the certificate is. CN26:
        // HELD (nothing applied), own counter class; the repair queue keeps fetching the closure so
        // the re-presented block folds normally (see the parent == null branch above).
        repairQueue.conceded(parent.announceSlot(), parent.ebHash(), point);
        holdUnobtainable(
            point,
            parent.ebHash(),
            "closure for EB "
                + shortHex(parent.ebHash())
                + " (announce slot "
                + parent.announceSlot()
                + ") could not be obtained"
                + describeFetchCampaign(parent));
        return;
      }
      // #131 — the realign settled-frontier skip. On a non-clean restart the durable UTxO overlay's
      // checkpoint can sit AHEAD of the chain-store tip (GenesisOverlayResume.REALIGN_TO_TIP); the
      // realign rewinds the applied POINT but LEAVES the durable settled runs at their ahead net
      // state (SnapshotUtxoLsm.realignTo is pointer-only — no value-undo). REALIGN_TO_TIP is
      // SAME-CHAIN-ONLY, so a certified EB whose CertRB is at or below that durable settled
      // frontier
      // was ALREADY durably folded on THIS chain — Gate B would fork the ahead runs (which already
      // contain this EB's own spends), read its inputs as already-spent, and false-reject ("input
      // not
      // found in UTxO" banner in monitor, a PARK in enforce). Fold it UNVALIDATED via the existing
      // closure fold: idempotent for the UTxO sink (a no-op diff over the ahead base) and
      // first-time-correct-once for the σ sink (LedgerStateTracker's per-point idempotency guard).
      // Above the frontier Gate B runs UNCHANGED — the M9.2 monitor banner / enforce park is fully
      // preserved there (it is the genuine-divergence detector for freshly-followed EBs).
      // P2a — CIP-0164 WORK REUSE. Linear Leios's announce→certify gap means consecutive EBs are
      // built from overlapping mempools, so EB k+1 CAN re-reference a transaction EB k already
      // folded. Applying it twice is wrong in both directions: validation reads its input as an
      // already-spent tombstone and false-rejects ("input not found in UTxO: …#0"), and the fold
      // writes Present over an older Tombstone, resurrecting an already-spent output. Reduce the
      // closure to the references this chain has NOT applied; the reduced list is what Gate B
      // validates AND what the delegate folds, so the gate and UtxoBlockDiff share one source of
      // truth. See LeiosEbReuseSet for the lifecycle AND for how rarely this actually fires on
      // magic-164 — which is why the reduction is now counted (below) and not only logged. Do NOT
      // read a live "input not found in UTxO: …#0" as this case without the spent/never
      // classification the refusal now carries; the observed ones are "never".
      LeiosEbReuseSet.Unseen unseen;
      synchronized (reuse) {
        unseen = reuse.unseen(closure);
      }
      List<byte[]> toApply = unseen.closure();
      if (toApply.size() != closure.size()) {
        // Counted as well as logged. A mitigation that never fires reads exactly like one that
        // works, and the only way to tell them apart was to grep a multi-gigabyte log for the
        // ABSENCE of the line below — which is not a check anyone runs until something is wrong.
        divergence.reuseReduced(point, closure.size() - toApply.size());
        LOG.log(
            System.Logger.Level.INFO,
            String.format(
                "🌿 Leios reuse: certified EB %s (announce slot %d) re-references %d of %d"
                    + " transaction(s) already applied — folding %d",
                shortHex(parent.ebHash()),
                parent.announceSlot(),
                closure.size() - toApply.size(),
                closure.size(),
                toApply.size()));
      }
      long frontier = durableSettledFrontier.getAsLong();
      if (point.slot() <= frontier) {
        // P3: this branch used to be SILENT, so during the park-cascade RCA there was no way to
        // tell whether Gate B had run for a given CertRB, nor what the frontier actually was. Log
        // the first skip of a run and then a periodic sample — always naming the frontier value.
        long n = frontierSkips.incrementAndGet();
        if (n == 1 || n % FRONTIER_SKIP_LOG_EVERY == 0) {
          LOG.log(
              System.Logger.Level.INFO,
              String.format(
                  "🧊 Leios Gate B SKIPPED for cert block %s (slot %d) — at/below the durable"
                      + " settled frontier %d (#131 realign: already folded on this chain); skip"
                      + " #%d",
                  shortHex(point.hash()), point.slot(), frontier, n));
        }
        // On the CERTIFICATE's authority, like every other route that folds a certified closure.
        // Skipping Gate B does not make the closure bean's own: it is still quorum-certified, and
        // the σ tracker's per-point idempotency makes this fold FIRST-TIME-CORRECT-ONCE — so this
        // really can be σ's first application of these transactions. Through the plain local apply
        // an entry σ could not decode rethrew under fold-failure ENFORCE and wedged the boot fold
        // on a historical CertRB: the very wedge #131 and WP9 both exist to remove.
        delegate.applyCertifiedBlock(point, rawBlock, toApply);
        markFolded(point, unseen);
        return;
      }
      // Gate B (M9.2 P2 §6.3): phase-1-validate the obtained closure before folding it into live
      // UTxO/σ. On FOLD (all txs valid, or ACCEPT_ALL) the fold is byte-identical to the pre-M9.2
      // path — closure THEN the (empty-bodied) cert block, one undo frame via the 3-arg apply. On
      // BODY_ONLY (a divergent EB) the closure is FOLDED ANYWAY, on the certificate's authority,
      // and the disagreement is recorded — the verdict is reported, never acted on
      // (#foldOnCertificate). On PARK (enforce: owner-gated) halt on the CertRB inside the guard's
      // window, then converge onto the same fold once the park cannot be permanent.
      // BEAN-AR-20260818-18: the verdict is computed HERE, at the certifying RB's slot — that is
      // the
      // slot a rollback must invalidate it by, not the (earlier) announce slot.
      Verdict verdict =
          closureValidator.validate(parent.announceSlot(), point.slot(), parent.ebHash(), toApply);
      switch (verdict.decision()) {
        case FOLD -> {
          // Also on the CERTIFICATE's authority. Gate B's agreement is not transferable: it says
          // its validator accepted the closure, never that the σ fold can apply it. They are
          // INDEPENDENT validators over the same bytes — Gate B's synthetic DEMO profile returns
          // FOLD while deliberately skipping entries the tracker then tries to decode as Conway
          // transactions — so a FOLD verdict left σ's own fail-closed switch free to refuse a block
          // the network certified, on the route the network takes most of the time.
          delegate.applyCertifiedBlock(point, rawBlock, toApply);
          // The fold committed, so these references are now applied on this chain. Every branch
          // that FOLDS must mark them — this one, and #foldOnCertificate for BODY_ONLY and for the
          // post-window PARK fallback, which fold the same transactions on the certificate's
          // authority. Only the routes that fold NOTHING (an unobtainable closure, a park inside
          // its window) leave the set untouched. Marking a fold that did not happen re-applies a
          // spend; NOT marking one that did resurrects an already-spent output.
          markFolded(point, unseen);
        }
        case BODY_ONLY ->
            foldOnCertificate(
                point,
                rawBlock,
                parent,
                toApply,
                unseen,
                verdict.reason(),
                verdict.detail(),
                "Gate B rejected it");
        case PARK ->
            parkOrFallback(
                point, rawBlock, parent, verdict.reason(), verdict.detail(), toApply, unseen);
        case UNJUDGED_ACCOUNT_STATE_AHEAD ->
            foldUnjudged(
                point, rawBlock, parent, toApply, unseen, verdict.reason(), verdict.detail());
      }
      return;
    }
    if (pre != null) {
      delegate.applyDecoded(pre);
    } else {
      delegate.applyBlock(point, rawBlock); // announcing/plain/non-Dijkstra: body-only, always
    }
  }

  @Override
  public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> endorserBlockTxBodies) {
    delegate.applyBlock(point, rawBlock, endorserBlockTxBodies); // pre-resolved — pass through
    foldObserver.folded(point);
  }

  /**
   * Pre-resolved certificate fold — pass it straight through, <b>keeping the authority</b>. The
   * inherited default would forward to the 3-arg apply above and silently downgrade a quorum's
   * certificate to a local fold at this wrapper, which is exactly the failure {@link
   * BlockSink#applyCertifiedBlock} exists to prevent.
   */
  @Override
  public void applyCertifiedBlock(
      LedgerPoint point, byte[] rawBlock, List<byte[]> certifiedClosure) {
    delegate.applyCertifiedBlock(point, rawBlock, certifiedClosure);
  }

  /**
   * The boot replay's pre-decoded entry point — routed so it gates exactly like {@link
   * #applyBlock(LedgerPoint, byte[])}.
   *
   * <p>{@link ParallelSettledReplay} decodes off-thread but CANNOT resolve a certified EB's closure
   * there: it constructs every {@link PreDecodedBlock} with an <b>empty</b> endorser-tx list, on
   * the assumption that a settled boot chain carries no EB txs. That assumption does not hold — a
   * CertRB's EB txs live in the {@code ebTxStore} sidecar keyed by announce slot and EB hash, not
   * in the block body, so they are exactly what {@link #obtainClosure} exists to fetch.
   *
   * <p>Without this override the default {@code applyDecoded} would hand that empty list to the
   * three-argument {@code applyBlock} above, whose contract is "already resolved — pass through".
   * Two things would then be silently lost on every parallel boot replay: a certified EB's txs
   * would never be resolved, validated by Gate B, or folded (the CertRB would fold body-only with
   * no banner), and an announcing RB would never be registered in {@code announcers}, so any later
   * CertRB could not find its parent either. The serial {@link SettledSinkReplay} — which calls the
   * two-argument {@code applyBlock} — does resolve and validate, so the two drivers would disagree
   * on the resulting UTxO/σ, contradicting the parity the parallel driver is documented to keep.
   *
   * <p>Leios-relevant blocks therefore take the gating path; everything else keeps the pre-decoded
   * fast path, which is the overwhelming majority and where the parallel decode's benefit lies. A
   * non-empty pre-decoded list is honoured as genuinely pre-resolved.
   */
  @Override
  public void applyDecoded(PreDecodedBlock pre) {
    LeiosHeaderFacts facts =
        pre.decoded() && pre.view() != null
            ? leiosHeaderFacts(pre.view())
            : leiosHeaderFacts(pre.rawBlock());
    if (pre.endorserBlockTxBodies().isEmpty()) {
      if (facts != null
          && (facts.certified() || facts.announced() != null || facts.leiosCert().isPresent())) {
        applyWithFacts(pre.point(), pre.rawBlock(), facts, pre);
        foldObserver.folded(pre.point());
        return;
      }
    } else {
      // CON-4: a non-empty pre-decoded list is honoured as genuinely pre-resolved — the closure
      // is NOT re-resolved or re-validated here — but the certificate still gets its verdict.
      // Without this, a cert block arriving with pre-resolved bodies folded with no certificate
      // verdict at all: not even counted under MONITOR, and not rejected under ENFORCE — the one
      // path where the enforce switch did not act. Under MONITOR this only counts (the fold is
      // unchanged); under ENFORCE an INVALID/UNVERIFIABLE certificate rejects the block, exactly
      // as on the gating path.
      if (facts != null
          && (facts.certified() || facts.announced() != null || facts.leiosCert().isPresent())) {
        observeCertificate(pre.point(), facts);
      }
    }
    delegate.applyDecoded(pre);
    foldObserver.folded(pre.point());
  }

  /**
   * Unwind for a deep re-anchor re-derive: as {@link #rollbackTo} but the shared certificate
   * verifier keeps its seat evidence, and this method does not invalidate the observation memo. The
   * re-derive resets the UTxO to the snapshot base, yet the certificates in blocks (base, ancestor]
   * stay on the canonical chain and the replay cannot re-record them (the observation memo answers
   * without calling the verifier); the reorg that triggered the re-derive already rolled the
   * verifier and the memo to the ancestor.
   */
  public void rollbackForRederive(LedgerPoint point) {
    certVerifier.withRollbackFence(
        point.slot(),
        () -> {
          unwind(point);
          delegate.rollbackTo(point);
        });
    foldObserver.rolledBack(point);
  }

  @Override
  public void rollbackTo(LedgerPoint point) {
    CertVerifier verifier = certVerifier;
    verifier.withRollbackFence(
        point.slot(),
        () -> {
          unwind(point);
          // WS93: a cached VALID skips the verifier, so discard orphaned evidence and its memo
          // together. Re-adopting the certificate must record it again.
          verifier.rollbackTo(point.slot());
          if (point.slot() <= 0) {
            certObservation.clear();
          } else {
            certObservation.rollbackAbove(point.slot());
          }
          delegate.rollbackTo(point);
        });
    foldObserver.rolledBack(point);
  }

  private void unwind(LedgerPoint point) {
    // AD41: faults conceded by the folds being unwound must not latch a refold when swept later.
    repairQueue.discardAbove(point.slot());
    // P2a: the reuse set is a property of the APPLIED chain, so it unwinds with it. Everything
    // folded above the rollback point is no longer applied and must be re-applied if a later
    // branch references it — a global set would poison the winning fork here.
    synchronized (reuse) {
      reuse.rollbackTo(point.slot());
    }
    // BEAN-AR-20260818-32: Gate B's memo is a property of the applied chain too — a FOLD verdict
    // was
    // computed against a UTxO base that this rollback has just discarded.
    closureValidator.rollbackTo(point.slot());
    // The same argument for the closure fetch: a shared "unobtainable" verdict is a property of the
    // applied chain too. A CertRB re-presented on the winning branch is a NEW opportunity — the
    // branch changed, and so may the peers holding the closure — so it must dial again rather than
    // inherit an answer computed on a chain that no longer exists.
    closureFetcher.rollbackTo(point.slot());
  }

  @Override
  public Optional<LedgerPoint> appliedPoint() {
    return delegate.appliedPoint();
  }

  @Override
  public boolean realignTo(LedgerPoint resumePoint) {
    boolean rewound = delegate.realignTo(resumePoint);
    if (rewound) {
      foldObserver.rolledBack(resumePoint); // the blocks above it will be folded again
    }
    return rewound;
  }

  // Fix A: forward the reorg-batch bracket to the wrapped sink (harmless — the mempool prune sits
  // beside, not under, the EB fold; forwarding keeps the bracket intact if the wiring ever nests).
  @Override
  public AdoptionScope adoptionScope() {
    return delegate.adoptionScope();
  }

  @Override
  public void beginReorgBatch() {
    delegate.beginReorgBatch();
  }

  @Override
  public void endReorgBatch() {
    delegate.endReorgBatch();
  }

  /**
   * Mark what the fold of the CertRB at {@code point} applied. Under the set's monitor: the branch
   * judge copies the set from another thread ({@link #reuseAsOf}).
   */
  private void markFolded(LedgerPoint point, LeiosEbReuseSet.Unseen unseen) {
    synchronized (reuse) {
      reuse.markFolded(point.slot(), unseen.referenceHashes());
    }
  }

  /**
   * The work-reuse set of the applied chain as it stood at {@code slot}: a copy holding the marks
   * of the CertRBs at or below it. The branch judge ({@link BranchClosures}) reduces a candidate
   * branch's closures by it, as this sink will reduce them when the branch is adopted (the rollback
   * to the common ancestor drops every mark above it, {@link #unwind}). Safe from any thread.
   */
  LeiosEbReuseSet reuseAsOf(long slot) {
    synchronized (reuse) {
      return reuse.copyAtOrBelow(slot);
    }
  }

  /**
   * What a block's header says about Endorser Blocks, for the branch judge: the Endorser Block it
   * announces (or null) and whether it certifies its parent's. The fields this sink folds by, read
   * by the same decoder ({@link #leiosHeaderFacts}). Empty when the block is not Dijkstra or its
   * header cannot be read.
   */
  static Optional<BranchClosures.Link> branchLink(byte[] rawBlock) {
    LeiosHeaderFacts facts = leiosHeaderFacts(rawBlock);
    return facts == null
        ? Optional.empty()
        : Optional.of(new BranchClosures.Link(facts.announced(), facts.certified(), true));
  }

  static Optional<BranchClosures.Link> branchLink(BlockView view) {
    LeiosHeaderFacts facts = leiosHeaderFacts(view);
    return facts == null
        ? Optional.empty()
        : Optional.of(new BranchClosures.Link(facts.announced(), facts.certified(), true));
  }

  /** The parent's announcement: the in-memory registry, else the ChainDb-header fallback. */
  private Announced resolveParentAnnouncement(byte[] prevHash) {
    if (prevHash == null) {
      return null; // a genesis-successor cert block cannot certify anything
    }
    Announced fromRegistry = announcers.get(HexFormat.of().formatHex(prevHash));
    if (fromRegistry != null) {
      return fromRegistry;
    }
    if (parentAnnouncementFallback != null) {
      return parentAnnouncementFallback.apply(prevHash).orElse(null);
    }
    return null;
  }

  /**
   * Obtain the closure: already held → done; else bounded rounds of (targeted fetch → bounded
   * wait). Returns {@code null} only when every attempt failed — the caller HOLDS the certifying
   * block (CN26: {@link LeiosClosureNotHeldException}); it is never applied body-only.
   */
  private List<byte[]> obtainClosure(Announced parent, LedgerPoint certifyingPoint) {
    if (closureFetcher.concededBodyOnly(parent.announceSlot(), parent.ebHash(), certifyingPoint)) {
      // A sibling fold sink already gave this EB up. Folding it here would split the verdict.
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "🌿 Leios closure CONCEDED BY SIBLING: EB %s (announce slot %d) — this fold applies"
                  + " body-only too, so both ledger halves stay in step.",
              shortHex(parent.ebHash()), parent.announceSlot()));
      return null;
    }
    List<byte[]> held = heldClosure(parent);
    if (held != null) {
      return held;
    }
    for (int attempt = 0; attempt < CLOSURE_FETCH_ATTEMPTS; attempt++) {
      try {
        if (closureFetcher.fetch(parent.announceSlot(), parent.ebHash(), certifyingPoint)) {
          held = heldClosure(parent);
          if (held != null) {
            return held;
          }
        }
      } catch (RuntimeException fetcherBug) {
        // The fetcher contract is never-throw; treat a violation as a failed attempt.
        LOG.log(
            System.Logger.Level.WARNING,
            "⚠️ Leios closure fetcher threw (treating as a miss): " + fetcherBug);
      }
      held = awaitClosure(parent);
      if (held != null) {
        return held;
      }
    }
    // CN26: no sibling concession is recorded. Nothing is applied on a miss (the caller holds the
    // block), so there is no half-folded verdict to keep in step, and a stale "conceded" memo would
    // make the retry of the same block hold even after its closure arrived.
    return stallForClosure(parent, certifyingPoint);
  }

  /**
   * The last chance before the certifying block is held: keep dialing every closure source for
   * {@link #setClosureStallMillis} before giving up. Returns the closure if it lands, else {@code
   * null}.
   *
   * <p>Bounded on purpose — the stall itself is not the hold. When it expires the caller holds the
   * block (CN26) and the follow path fetches it again.
   */
  private List<byte[]> stallForClosure(Announced parent, LedgerPoint certifyingPoint) {
    long stallMillis = closureStallMillis;
    StallTimer timer = stallTimer;
    if (stallMillis <= 0) {
      return null;
    }
    LOG.log(
        System.Logger.Level.WARNING,
        String.format(
            "🌿 Leios closure STALL: EB %s (announce slot %d) missed the fetch budget at cert block"
                + " %s — holding the fold for up to %d ms and still dialing every source rather"
                + " than folding body-only and diverging the ledger.",
            shortHex(parent.ebHash()),
            parent.announceSlot(),
            certifyingPoint == null ? "?" : shortHex(certifyingPoint.hash()),
            stallMillis));
    long start = timer.nanoTime();
    long deadline = start + stallMillis * 1_000_000L;
    int rounds = 0;
    long pollMillis = CLOSURE_STALL_POLL_INITIAL_MILLIS;
    while (timer.nanoTime() < deadline) {
      rounds++;
      try {
        if (closureFetcher.fetchUnbudgeted(
            parent.announceSlot(), parent.ebHash(), certifyingPoint)) {
          List<byte[]> held = heldClosure(parent);
          if (held != null) {
            LOG.log(
                System.Logger.Level.INFO,
                String.format(
                    "🌿 Leios closure STALL RESOLVED after %d ms / %d round(s): EB %s folded"
                        + " normally — no divergence.",
                    (timer.nanoTime() - start) / 1_000_000L, rounds, shortHex(parent.ebHash())));
            return held;
          }
        }
      } catch (RuntimeException fetcherBug) {
        LOG.log(
            System.Logger.Level.WARNING,
            "⚠️ Leios closure fetcher threw during the stall (treating as a miss): " + fetcherBug);
      }
      List<byte[]> held = heldClosure(parent);
      if (held != null) {
        return held; // landed via another path (the ladder, an on-offer pull)
      }
      try {
        // Clamped: sleeping past the deadline only widens the window below for no extra dial.
        // Round the time left UP to whole milliseconds: truncating it made a sub-millisecond
        // remainder read as 0 and ended the stall up to 1 ms before its deadline (T-STALLFLAKE).
        long remainingNanos = deadline - timer.nanoTime();
        if (remainingNanos <= 0) {
          break;
        }
        long remainingMillis = (remainingNanos + 999_999L) / 1_000_000L;
        timer.sleepMillis(Math.min(pollMillis, remainingMillis));
        pollMillis = Math.min(pollMillis * 2, CLOSURE_STALL_POLL_MAX_MILLIS);
      } catch (InterruptedException shuttingDown) {
        Thread.currentThread().interrupt();
        return null; // a shutdown must not be held up by a stall
      }
    }
    // The deadline expired, but the store is the authority on whether we HOLD the closure, and a
    // deposit during the final sleep is exactly the case worth catching: conceding a closure that
    // already arrived diverges the ledger for nothing. awaitClosure re-checks before reporting a
    // miss; so must the stall.
    List<byte[]> lateArrival = heldClosure(parent);
    if (lateArrival != null) {
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "🌿 Leios closure STALL RESOLVED at the deadline (%d ms / %d round(s)): EB %s landed"
                  + " during the final wait — folded normally, no divergence.",
              stallMillis, rounds, shortHex(parent.ebHash())));
      return lateArrival;
    }
    LOG.log(
        System.Logger.Level.WARNING,
        String.format(
            "🌿 Leios closure STALL EXPIRED after %d ms / %d round(s): EB %s is still unobtainable"
                + " — holding the certifying block (not applied) and queuing the closure for"
                + " repair.",
            stallMillis, rounds, shortHex(parent.ebHash())));
    return null;
  }

  /**
   * The per-attempt forensic trail for the concession banner: the wired {@link
   * ClosureAttemptSummary}'s campaign summary when it has one, else the historical bare count. The
   * summary is diagnostics on the FOLD PATH — a throwing or empty summary degrades to the count,
   * never out of the fold (the 2026-08-30 review's requirement was a self-diagnosing line, not a
   * new wedge).
   */
  private String describeFetchCampaign(Announced parent) {
    String summary;
    try {
      summary = closureAttemptSummary.summarize(parent.announceSlot(), parent.ebHash());
    } catch (RuntimeException summaryBug) {
      summary = null;
    }
    return summary == null || summary.isEmpty()
        ? " after " + CLOSURE_FETCH_ATTEMPTS + " targeted fetch attempts"
        : " — " + summary;
  }

  /**
   * P1: the closure of EXACTLY the announced EB — (announce slot, EB hash), never the slot alone.
   */
  private List<byte[]> heldClosure(Announced parent) {
    Optional<List<byte[]>> held = ebClosure.resolve(parent.announceSlot(), parent.ebHash());
    return held.isPresent() && !held.get().isEmpty() ? held.get() : null;
  }

  /** Wait (bounded) for the closure — e.g. the WP4 pull landing it on its own connection. */
  private List<byte[]> awaitClosure(Announced parent) {
    StallTimer timer = stallTimer;
    long deadline = timer.nanoTime() + closureWaitMillis * 1_000_000L;
    while (true) {
      List<byte[]> held = heldClosure(parent);
      if (held != null) {
        return held;
      }
      if (timer.nanoTime() >= deadline) {
        return null;
      }
      try {
        timer.sleepMillis(CLOSURE_POLL_MILLIS);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        return null;
      }
    }
  }

  /**
   * A certifying RB whose announcing parent is unknown, so the certified EB cannot even be named,
   * applies body-only (unchanged by CN26: there is no closure to hold the block for). Counted in
   * the {@link LeiosClosureDivergence.Kind#UNOBTAINABLE} class.
   */
  private void applyBodyOnlyUnidentified(LedgerPoint point, byte[] rawBlock, String what) {
    long n = divergence.record(LeiosClosureDivergence.Kind.UNOBTAINABLE, point, null, what);
    if (n == 1 || (n > 0 && n % DIVERGENCE_LOG_EVERY == 0)) {
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "⚠️ LEIOS CLOSURE UNOBTAINABLE (#%d): cert block %s (slot %d) %s — applying BODY-ONLY"
                  + " and CONTINUING the fold; the certified EB cannot be named.",
              n, shortHex(point.hash()), point.slot(), what));
    }
    delegate.applyBlock(point, rawBlock);
  }

  /**
   * CN26 / CN55 (OWNER ruling 2026-12-06, supersedes WP9's body-only fallback of 2026-10-14): a
   * certifying RB whose closure is <b>UNOBTAINABLE</b> is HELD — recorded, then refused with {@link
   * LeiosClosureNotHeldException} — and is NOT applied body-only. Upstream never applies a
   * certifying block without the Endorser Block it certifies ({@code Forker.hs:507-555}, {@code
   * applyEndorserBlockIfCertified}), and a body-only apply here leaves the UTxO/CertState without
   * that EB's transactions (every later spend of its outputs then fails). The gap is not a
   * disagreement; it is counted in its own class ({@link LeiosClosureDivergence.Kind#UNOBTAINABLE})
   * and the repair queue keeps fetching, so the follower re-presents the block (the failed apply
   * rolls the chain store and the sinks back to the parent) and folds it with its closure once it
   * has landed.
   *
   * <p><b>Liveness trade.</b> The WP9 body-only fallback existed because the previous park-by-throw
   * looped (throw, reorg, reconnect, the same block, throw) at a historical CertRB whose closure no
   * peer serves. The owner chose ledger exactness over that wedge-freedom.
   *
   * @param ebHash the certified EB's hash
   */
  private void holdUnobtainable(LedgerPoint point, byte[] ebHash, String what) {
    long n = divergence.record(LeiosClosureDivergence.Kind.UNOBTAINABLE, point, ebHash, what);
    String message =
        String.format(
            "cert block %s (slot %d) %s — HELD, not applied; a certifying block is never applied"
                + " without its closure (the repair queue keeps fetching it)",
            shortHex(point.hash()), point.slot(), what);
    if (n == 1 || (n > 0 && n % DIVERGENCE_LOG_EVERY == 0)) {
      LOG.log(
          System.Logger.Level.WARNING,
          String.format("⚠️ LEIOS CLOSURE UNOBTAINABLE (#%d): %s", n, message));
    }
    throw new LeiosClosureNotHeldException(message);
  }

  /**
   * <b>The certificate wins.</b> Gate B disagrees with the network quorum that certified this EB —
   * so fold the closure anyway, through exactly the apply the agreement path uses, and record the
   * disagreement instead of acting on it.
   *
   * <p><b>Why a quorum outranks bean's local verdict.</b> A certified EB has been validated by a
   * network quorum, and upstream applies a certified closure WITHOUT re-validation ({@code
   * Forker.hs:707-718}, pinned in this class's doc). Applying a stricter private rule at this seam
   * does not make bean a stricter validator — it makes it a DIFFERENT ledger protocol, and its
   * divergence is definitional. The old route dropped the closure and applied the cert block
   * body-only, which is not a refusal but a silent rewrite of a block's contents: bean kept
   * following the chain while its ledger no longer described it.
   *
   * <p><b>What that cost.</b> Measured on a live producer: 2,120 certified closures dropped across
   * epochs 25→57, of which 2,118 reported {@code input not found in UTxO} — a self-inflicted
   * cascade, because once one closure's outputs never enter bean's UTxO, every later transaction
   * spending them fails too. Two dropped closures carried stake deregistrations, leaving two pools
   * holding a ~1.01e12 delegator the network had removed; that shifts bean's Leios seat indices and
   * makes every vote it casts unusable to the network.
   *
   * <p><b>Consistency.</b> bean already trusts the chain's {@code is_valid} flag — signed by ONE
   * producer ({@code BlockValidator}) — over its own phase-2 verdict, and it required the whole
   * HE-C5 campaign before phase-2 was even allowed to REJECT (and a reject halts; it never
   * rewrites). A Leios certificate is quorum-signed, strictly stronger evidence, so overriding it
   * with a more dangerous action in the DEFAULT mode was backwards.
   *
   * <p><b>The gate stays.</b> Gate B's verdict COMPUTATION is untouched: its disagreement signal is
   * the soak evidence a future enforce flip needs, and it must keep reporting. Only the routing
   * changed — and with it the self-invalidation the old routing had, where a reject mutated the
   * very state that produced the next verdict, so after the first event the gate measured its own
   * damage rather than the network.
   *
   * <p>{@code reuse.markFolded} is called exactly as the FOLD case does: the transactions DID land,
   * so the CIP-0164 work-reuse set must say so, or the next EB that re-references one of them
   * applies it a second time.
   *
   * <p><b>The apply is {@link BlockSink#applyCertifiedBlock}, not the plain 3-arg fold</b>, and the
   * difference is the same principle one level down: no LOCAL verdict the delegate owns may refuse
   * a quorum-certified closure either. The σ tracker's opt-in fold-failure ENFORCE posture rethrows
   * a transaction it cannot apply, which rolls the frame back — so with that flag set, one
   * undecodable entry in a certified closure had the UTxO sink skip it while the σ sink refused the
   * block, the follower was re-presented the same CertRB, and it crash/reconnect looped for ever.
   * That is a wedged producer in place of a drifting one: strictly worse than the divergence this
   * method removes, and the exact inversion of its purpose.
   *
   * <p><b>The record is written AFTER the fold, never before.</b> The delegate can throw (the σ
   * frame rolls back, the composite unwinds); recording first reported {@code folded-on-cert=1} for
   * a closure that did not stay applied, and — because the record is deduplicated per {@code
   * (certifying RB hash, kind)} — silently swallowed the re-presented retry that DID land. A
   * counter that over-reports on the failure path is worse than no counter: it is wrong exactly
   * when it is being read.
   */
  private void foldOnCertificate(
      LedgerPoint point,
      byte[] rawBlock,
      Announced parent,
      List<byte[]> toApply,
      LeiosEbReuseSet.Unseen unseen,
      String reason,
      String detail,
      String what) {
    delegate.applyCertifiedBlock(point, rawBlock, toApply);
    markFolded(point, unseen);
    String reported = withDetail(reason, detail);
    long n =
        divergence.record(
            LeiosClosureDivergence.Kind.DISAGREEMENT, point, parent.ebHash(), reported);
    if (n == 1 || (n > 0 && n % DIVERGENCE_LOG_EVERY == 0)) {
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "⚠️ LEIOS GATE-B DISAGREEMENT (#%d): cert block %s (slot %d) / EB %s — %s [%s]. The"
                  + " closure is CERTIFIED by a network quorum, so it WAS FOLDED on the"
                  + " certificate's authority; bean's local verdict is recorded, not enforced."
                  + " Investigate bean's phase-1 — a real disagreement here is a bean bug or a"
                  + " hostile net.",
              n, shortHex(point.hash()), point.slot(), shortHex(parent.ebHash()), what, reported));
    }
  }

  /**
   * Gate B could not judge this closure: the rule a transaction failed read account/certificate
   * state that had already folded a block at or after this CertRB (Gate B's {@code
   * setAccountStateApplied}). Fold exactly as {@link #foldOnCertificate} does — the certificate is
   * the authority either way — but record the event under its own kind, never as a DISAGREEMENT,
   * and log every newly counted event with both points.
   *
   * <p>Like {@link #foldOnCertificate}, the record is written after the fold, so a delegate that
   * throws leaves the re-presented retry countable.
   */
  private void foldUnjudged(
      LedgerPoint point,
      byte[] rawBlock,
      Announced parent,
      List<byte[]> toApply,
      LeiosEbReuseSet.Unseen unseen,
      String reason,
      String detail) {
    delegate.applyCertifiedBlock(point, rawBlock, toApply);
    markFolded(point, unseen);
    String reported = withDetail(reason, detail);
    long n =
        divergence.record(
            LeiosClosureDivergence.Kind.UNJUDGED_ACCOUNT_STATE_AHEAD,
            point,
            parent.ebHash(),
            reported);
    if (n > 0) {
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "🌿 Leios Gate B UNJUDGED (#%d): cert block %s (slot %d) / EB %s — the failing rule"
                  + " read account/certificate state that is already at or past this block, so it"
                  + " is not a disagreement; FOLDED on the certificate's authority [%s]",
              n, shortHex(point.hash()), point.slot(), shortHex(parent.ebHash()), reported));
    }
  }

  /**
   * Join Gate B's human-readable {@code reason} with its machine-greppable {@code detail} — the
   * failing entry index and, for a {@code BadInputsUTxO}, the 3-state classification of the missing
   * inputs ({@code spent} / {@code never} / {@code live}, see {@link
   * com.zw3rk.bean.node.leios.MissingInputStates}).
   *
   * <p><b>Why this is not cosmetic.</b> The gate computes the classification on every refusal and
   * the fold path used to throw it away, so the only thing an operator ever saw was {@code input
   * not found in UTxO: <txid>#0} — a sentence that reads like "bean already spent it" and is
   * equally consistent with "bean never had it". Those two have opposite causes: the first is a
   * double-apply the work-reuse set exists to prevent, the second is a closure whose outputs never
   * entered bean's UTxO. On magic-164 the observed refusals are the SECOND, and the missing word
   * cost an RCA that chased the first.
   */
  private static String withDetail(String reason, String detail) {
    return detail == null || detail.isEmpty() ? reason : reason + " {" + detail + "}";
  }

  /**
   * The <b>ENFORCE PARK</b> route with the M9.2 park → fallback guard. Within the guard's first
   * window (or with no guard wired) a certified EB whose closure fails Gate B PARKs — we throw
   * {@link LeiosCertRbParkedException}, refusing to fold state bean believes is divergent (the
   * enforce benefit; the follow loop reconnects and re-anchors). That is a HALT: loud, reversible,
   * and it never rewrites a block's contents.
   *
   * <p>But a park cannot be permanent, so once the SAME CertRB has persistently blocked the follow
   * past the window (tracked across reconnects by the long-lived {@link LeiosParkFallbackTracker}),
   * the guard has to give. It must give <b>toward CONVERGENCE</b>: {@link #foldOnCertificate}, the
   * same fold the MONITOR route takes. It used to degrade to a body-only fold, which meant ENFORCE
   * ended in exactly the silent divergence MONITOR had — two minutes later. Staying live is worth a
   * bounded park; it is not worth silently rewriting a certified block.
   *
   * <p>The banner fires exactly once, on the transition, so a later re-present or the sibling σ
   * sink does not re-log it.
   */
  private void parkOrFallback(
      LedgerPoint point,
      byte[] rawBlock,
      Announced parent,
      String reason,
      String detail,
      List<byte[]> toApply,
      LeiosEbReuseSet.Unseen unseen) {
    String reported = withDetail(reason, detail);
    String parkMessage =
        "LEIOS ENFORCE PARK: cert block "
            + shortHex(point.hash())
            + " (slot "
            + point.slot()
            + ") — Gate B rejected the certified EB closure and enforce is ON ["
            + reported
            + "]";
    if (parkFallback == null) {
      // No guard wired (ACCEPT_ALL / monitor / registry-only / test compositions): park exactly as
      // before — throw unconditionally.
      throw new LeiosCertRbParkedException(parkMessage);
    }
    LeiosParkFallbackTracker.Decision decision =
        parkFallback.onPark(point, parent.ebHash(), reason);
    if (!decision.fallback()) {
      // Still within the first window — preserve the enforce benefit (refuse the divergent fold).
      throw new LeiosCertRbParkedException(parkMessage);
    }
    if (decision.firstTransition()) {
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "⚠️ LEIOS ENFORCE PARK → CONVERGE after %d ms / %d park attempt(s) (window %d ms) —"
                  + " cert block %s (slot %d) / EB %s persistently fails bean's phase-1 [%s]; the"
                  + " park cannot be permanent, so the CERTIFIED closure is now folded on the"
                  + " certificate's authority. Degrading to a body-only fold here would have ended"
                  + " enforce in the same silent divergence monitor had, two minutes later.",
              decision.elapsedMillis(),
              decision.attempts(),
              parkFallback.windowMillis(),
              shortHex(point.hash()),
              point.slot(),
              shortHex(parent.ebHash()),
              reported));
    }
    // Degrade toward CONVERGENCE for this CertRB: fold the certified closure and continue.
    foldOnCertificate(
        point,
        rawBlock,
        parent,
        toApply,
        unseen,
        reason,
        detail,
        "the ENFORCE park window elapsed");
  }

  /** The Leios-relevant header facts of an adopted block, or {@code null} when not applicable. */
  private record LeiosHeaderFacts(
      Announced announced,
      boolean certified,
      byte[] prevHash,
      Optional<byte[]> leiosCert,
      boolean bodyHasTxs) {}

  /**
   * Whether the block body carries transactions. Only asked when the block certifies or carries a
   * certificate (R3, upstream {@code blockMatchesHeader}: a certificate XOR transactions). An
   * undecodable body answers {@code false}: this feeds an observation, never the fold.
   */
  private static boolean bodyHasTxs(BlockView view) {
    try {
      if (view.isNonSegregatedDijkstra()) {
        return com.zw3rk.bean.consensus.NonSegregatedBlockBody.hasTransactions(
            view.bodySegments().get(0));
      }
      return !com.zw3rk.bean.ledger.conway.ConwayTx.rawItems(view.bodySegments().get(0))
          .isEmpty();
    } catch (RuntimeException undecodable) {
      return false;
    }
  }

  private static LeiosHeaderFacts leiosHeaderFacts(byte[] rawBlock) {
    try {
      return leiosHeaderFacts(BlockView.decode(rawBlock));
    } catch (RuntimeException undecodable) {
      return null; // never wedge the fold on a header we cannot parse — body-only apply
    }
  }

  /** Whether {@code item} is the one-byte CBOR empty array {@code []} ({@code 0x80}). */
  private static boolean isEmptyArray(byte[] item) {
    return item.length == 1 && (item[0] & 0xFF) == 0x80;
  }

  private static LeiosHeaderFacts leiosHeaderFacts(BlockView view) {
    try {
      if (view == null || !view.isDijkstra()) {
        return null; // only Dijkstra headers carry Leios fields
      }
      PraosHeader header = PraosHeader.decode(view.headerCbor());
      Announced announced = null;
      if (header.leiosAnnouncement().isPresent()) {
        // leios_announcement = [announced_eb(hash32), announced_eb_size(uint32)] — the announce
        // slot is the announcing header's own slot.
        com.zw3rk.bean.cbor.CborReader ann =
            new com.zw3rk.bean.cbor.CborReader(
                MemorySegment.ofArray(header.leiosAnnouncement().get()));
        ann.readArrayHeader();
        announced = new Announced(header.slot(), CborSegments.bytes(ann.readByteString()));
      }
      // The certificate is observed, never load-bearing for the fold: a segment that fails to
      // extract must not cost the announcement/certified facts the fold runs on.
      Optional<byte[]> leiosCert;
      try {
        leiosCert = DijkstraBlock.extractLeiosCert(view);
      } catch (RuntimeException undecodableCert) {
        leiosCert = Optional.empty();
      }
      boolean certifying = header.leiosCertified() || leiosCert.isPresent();
      return new LeiosHeaderFacts(
          announced,
          header.leiosCertified(),
          header.prevHash().orElse(null),
          leiosCert,
          certifying && bodyHasTxs(view));
    } catch (RuntimeException undecodable) {
      return null; // never wedge the fold on a header we cannot parse — body-only apply
    }
  }

  private void pruneAnnouncers(long nowSlot) {
    announcers.values().removeIf(a -> nowSlot - a.announceSlot() > ANNOUNCER_RETENTION_SLOTS);
  }

  private static String shortHex(byte[] b) {
    if (b == null) {
      return "null";
    }
    String h = HexFormat.of().formatHex(b);
    return h.substring(0, Math.min(12, h.length()));
  }
}
