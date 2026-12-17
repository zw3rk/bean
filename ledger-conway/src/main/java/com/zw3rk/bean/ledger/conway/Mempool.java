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
import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.pq.PqConfig;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.AbstractMap;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * A transaction mempool: the ordered set of transactions valid against the current chain tip
 * <em>plus</em> the transactions already in the mempool (so dependent transactions chain
 * correctly). It is the shared sink for transactions arriving over N2N {@code TxSubmission2}
 * (peers' mempools) and N2C {@code LocalTxSubmission} (a local client such as {@code cardano-cli}),
 * and the source the block forge and the TxSubmission2 provider draw from.
 *
 * <p>Admission depends on how much ledger state the node holds:
 *
 * <ul>
 *   <li><b>Full</b> (constructed with a tip UTxO): each candidate passes Conway phase-1 ({@link
 *       LedgerValidator#applyTransaction}) against the tip-plus-mempool working UTxO. Since {@code
 *       applyTransaction} runs all checks before mutating, a rejected candidate leaves the state
 *       untouched; on a tip change {@link #revalidate} rebuilds, dropping transactions that no
 *       longer apply.
 *   <li><b>Relaxed</b> ({@link #witnessesValid}): the transaction decodes and every present vkey
 *       witness is a valid signature over its id — the floor with no ledger loaded (a forge/devnet
 *       node), enough for a local client to get transactions accepted and diffused. Producer wiring
 *       must not use relaxed contents as forge input.
 * </ul>
 *
 * <p>Thread-safe: every operation is {@code synchronized} (the mux drives many protocol threads
 * into the mempool concurrently), except that {@link #admit(byte[], boolean)} runs phase-2 script
 * evaluation between two monitor sections (M-GOD2; see {@link Phase2Job}), and the full rebuild
 * ({@link #revalidate(Map)}, {@link #revalidate()}'s rebuild branch, {@link #setFullValidation})
 * and {@link #reAdmitDrainedAbove} do the same for their held Plutus transactions (M-GOD2-RESIDUE).
 * The working-UTxO copy is a first-cut simplification — a layered overlay over the tip avoids
 * copying the whole set and is the intended optimization.
 */
public final class Mempool {

  private static final System.Logger LOG = System.getLogger(Mempool.class.getName());

  private static final HexFormat HEX = HexFormat.of(); // reused on the admit/add/has hot path

  /**
   * Pre-decode size ceiling for an admitted transaction (POOL-6). Far above any valid Conway tx
   * (bounded by the {@code maxTxSize} protocol parameter, tens of KB) but well under the mux's 16
   * MiB message cap, so a hostile oversized submission is rejected before it is decoded/validated.
   */
  private static final int MAX_TX_BYTES = 1 << 20; // 1 MiB

  /**
   * Maximum vkey witnesses verified per transaction (POOL-2). Each costs an Ed25519 verification
   * under the mempool lock; a tx packed with throwaway-key witnesses would otherwise force
   * thousands of verifications (in relaxed mode, which has no maxTxSize gate). Far above any real
   * tx — a Conway tx is bounded by maxTxSize (~16 KB ⇒ ~170 witnesses) — so this never rejects a
   * legitimate transaction.
   */
  private static final int MAX_WITNESSES = 1024;

  /**
   * LF-7 (#186): mempool-lifecycle tracing — one concise {@code [mempool]} line per
   * <em>mutation</em> (admit/insert, drop-on-revalidate, remove, rebuild/clear), so a single
   * deployed run pins exactly where a submitted transaction is lost (never-inserted vs
   * inserted-then-dropped vs wiped by a restart — the last shows as an INSERT with no matching DROP
   * before the next boot banner). On by default (mutations are infrequent — bounded by tx
   * throughput, not a hot read path); silence with {@code -Dcardano.bean.mempool.trace=false}.
   * Reads (snapshot/txIds/size) are never traced.
   */
  private static final boolean TRACE =
      !"false".equalsIgnoreCase(System.getProperty("cardano.bean.mempool.trace", "true"));

  /**
   * LF-7 throttle for a <em>per-transaction</em> trace class: log the first occurrence, then once
   * per power of two, keeping a running total so the suppressed rate stays observable. This is the
   * {@code MempoolTxConsumer.droppedAtCap}/{@code rejectedByMempool} idiom, factored — {@link
   * Mempool} has ten such sites rather than two, and ten copies of the counter-plus-mask would be
   * pure noise.
   *
   * <p>Why the mutation lines need it: LF-7's "mutations are infrequent — bounded by tx throughput,
   * not a hot read path" holds below the cap and inverts at it. At the tx-count cap every admit
   * forces an evict, so a sustained flood emits <em>two</em> lines per transaction (the EVICT and
   * the INSERT). Measured on the 2026-08-29 magic-164 producer at ~600 tx/s: 9,953 of the last
   * 20,000 lines were the single {@code EVICT(at-cap-oldest)} line and {@code node.log} grew at 493
   * MB/h, which nearly filled the disk. Throttling is deliberately preferred to silencing the class
   * ({@code -Dcardano.bean.mempool.trace=false}), which would take the diagnostically valuable
   * INSERT/DROP lines with it.
   *
   * <p>Counts only occurrences at a site that would otherwise have traced — with tracing off
   * nothing is counted, since the operator has then opted out of the whole facility.
   */
  private static final class TraceThrottle {

    private final AtomicLong count = new AtomicLong();

    /** Record one occurrence; true when this one should be logged (first, then every 2^k). */
    boolean due() {
      long n = count.incrementAndGet();
      return (n & (n - 1)) == 0;
    }

    long count() {
      return count.get();
    }
  }

  /**
   * At-cap shed trace lines ({@code EVICT(at-cap-oldest)} / {@code EVICT(at-cap-leaf)}) — one per
   * admit once the pool is pinned at the tx-count cap, so this is the flood line. Already a summary
   * (it names no transaction), so it is throttled unconditionally.
   */
  private final TraceThrottle atCapEvictTraces = new TraceThrottle();

  /** Prompt expiry eviction summary lines ({@code EVICT(expired)}); one per pass that removed. */
  private final TraceThrottle expiryEvictTraces = new TraceThrottle();

  /**
   * Single-victim capacity eviction trace lines (tx-count cap, byte-budget pressure). One per
   * evicted transaction. A <em>local-origin</em> victim is never throttled — losing a submitted
   * transaction is exactly what LF-7 exists to explain.
   */
  private final TraceThrottle capacityEvictTraces = new TraceThrottle();

  /**
   * Relayed {@code INSERT} trace lines. Local-origin inserts are never throttled: LF-7's stated
   * purpose is to pin where a <em>submitted</em> transaction is lost, and N2C submissions are
   * operator-driven and rare, whereas the relayed side is the flood.
   */
  private final TraceThrottle relayedInsertTraces = new TraceThrottle();

  /**
   * Relayed {@code DROP-ON-REVALIDATE} trace lines. Local-origin drops are never throttled, for the
   * same reason as {@link #relayedInsertTraces}.
   */
  private final TraceThrottle relayedDropTraces = new TraceThrottle();

  /** Total {@code [mempool]} lines actually emitted — see {@link #tracedLineCount()}. */
  private final AtomicLong tracedLines = new AtomicLong();

  /** How many held entries the I6 shed-root walk has probed — see {@link #shedRootProbeCount()}. */
  private final AtomicLong shedRootProbes = new AtomicLong();

  /**
   * A mempool transaction: the decoded body + witnesses (for validation), the raw CBOR of each part
   * (so the forge can splice it into a block body byte-for-byte) and the standalone transaction
   * CBOR — as decoded, then, once admitted, the canonical envelope of the tip's era rebuilt from
   * those parts (WS71, {@link #asCanonicalShape}). {@code rawAuxiliaryData} is {@code null} when
   * there is none; {@code standalone} is {@code null} for a validation-only tx; the {@code valid}
   * flag is the transaction's phase-2 validity.
   *
   * <p>HC29: there is no constructor without the raw parts. Admission's fee and size rule (upstream
   * {@code feesOK}, unconditional), the auxiliary-data hash and the script-integrity check read
   * them, so a candidate built without them skipped all three.
   *
   * <p><b>Defensive copy:</b> the {@code byte[]} components are copied on construction (compact
   * constructor) and on access (the {@code rawBody()}/{@code rawWitnessSet()}/{@code
   * rawAuxiliaryData()} accessors return clones), so the record is effectively immutable and no
   * caller can mutate it through a shared array. The raw standalone bytes are exposed only via
   * {@link #standaloneCbor()}, which clones; the {@code standalone} component itself is not a
   * public accessor.
   */
  public record Tx(
      Transaction transaction,
      WitnessSet witnessSet,
      byte[] rawBody,
      byte[] rawWitnessSet,
      byte[] rawAuxiliaryData,
      byte[] standalone,
      boolean valid,
      int size,
      LedgerValidator.WithdrawalRule withdrawalRule,
      List<TxLevelProjection.TxLevel> levels,
      TxForgeFacts forgeFacts) {

    /**
     * The 10-component form: a fresh, empty {@link TxForgeFacts}. Every copy that changes the
     * bytes, size, validity or rule of a transaction goes through here, so a fact never outlives
     * the value it was computed from.
     */
    public Tx(
        Transaction transaction,
        WitnessSet witnessSet,
        byte[] rawBody,
        byte[] rawWitnessSet,
        byte[] rawAuxiliaryData,
        byte[] standalone,
        boolean valid,
        int size,
        LedgerValidator.WithdrawalRule withdrawalRule,
        List<TxLevelProjection.TxLevel> levels) {
      this(
          transaction,
          witnessSet,
          rawBody,
          rawWitnessSet,
          rawAuxiliaryData,
          standalone,
          valid,
          size,
          withdrawalRule,
          levels,
          null);
    }

    /** Defensively copy the {@code byte[]} components so the record is effectively immutable. */
    public Tx {
      // HC29: a Tx without its raw body would skip feesOK, the aux-hash and the script-integrity
      // check at admission. Refuse it at construction so no such value can reach admission.
      if (rawBody == null) {
        throw new IllegalArgumentException(
            "Mempool.Tx requires the raw transaction body bytes (HC29: feesOK always runs)");
      }
      forgeFacts = forgeFacts == null ? new TxForgeFacts() : forgeFacts;
      rawBody = rawBody.clone();
      rawWitnessSet = rawWitnessSet == null ? null : rawWitnessSet.clone();
      rawAuxiliaryData = rawAuxiliaryData == null ? null : rawAuxiliaryData.clone();
      standalone = standalone == null ? null : standalone.clone();
      withdrawalRule =
          withdrawalRule == null ? LedgerValidator.WithdrawalRule.EXACT_DRAIN : withdrawalRule;
      levels =
          levels == null || levels.isEmpty()
              ? (transaction == null
                  ? List.of()
                  : List.of(TxLevelProjection.TxLevel.of(transaction)))
              : List.copyOf(levels);
    }

    /**
     * The 9-component form — projects {@link #levels} via {@link TxLevelProjection#active()} when
     * {@code rawBody} is present, falling back to a single-level projection of {@code transaction}.
     */
    public Tx(
        Transaction transaction,
        WitnessSet witnessSet,
        byte[] rawBody,
        byte[] rawWitnessSet,
        byte[] rawAuxiliaryData,
        byte[] standalone,
        boolean valid,
        int size,
        LedgerValidator.WithdrawalRule withdrawalRule) {
      this(
          transaction,
          witnessSet,
          rawBody,
          rawWitnessSet,
          rawAuxiliaryData,
          standalone,
          valid,
          size,
          withdrawalRule,
          projectLevels(transaction, rawBody));
    }

    private static List<TxLevelProjection.TxLevel> projectLevels(
        Transaction transaction, byte[] rawBody) {
      if (rawBody != null && TxLevelProjection.active().isHierarchy(rawBody)) {
        try {
          List<TxLevelProjection.TxLevel> projected = TxLevelProjection.active().levelsOf(rawBody);
          if (projected != null && !projected.isEmpty()) {
            return projected;
          }
        } catch (RuntimeException ignored) {
          // Fall back to the single-level Conway projection when rawBody cannot be projected.
        }
      }
      return transaction == null
          ? List.of()
          : List.of(TxLevelProjection.TxLevel.of(transaction, rawBody));
    }

    /**
     * The 8-component form — defaults {@link #withdrawalRule} to {@link
     * LedgerValidator.WithdrawalRule#EXACT_DRAIN}, the Conway/{@code prototype-2026w35} rule and
     * today's unconditional behaviour.
     *
     * <p>The default is deliberately the STRICT one. A construction site that forgets to compute
     * the mode then refuses a withdrawal the network would accept — a liveness cost — rather than
     * admitting one the network rejects, which would self-orphan a block. {@link
     * Mempool#admitInternal} and {@link Mempool#add} are the two funnels that do compute it.
     */
    public Tx(
        Transaction transaction,
        WitnessSet witnessSet,
        byte[] rawBody,
        byte[] rawWitnessSet,
        byte[] rawAuxiliaryData,
        byte[] standalone,
        boolean valid,
        int size) {
      this(
          transaction,
          witnessSet,
          rawBody,
          rawWitnessSet,
          rawAuxiliaryData,
          standalone,
          valid,
          size,
          LedgerValidator.WithdrawalRule.EXACT_DRAIN);
    }

    /**
     * Decode a standalone transaction, keeping its raw parts for block inclusion and the original
     * standalone CBOR for byte-identical re-serving. Works for any era: Conway's 4-element form and
     * Dijkstra's 3-element form alike, since the original bytes are retained verbatim.
     */
    public static Tx decode(byte[] txCbor) {
      return decode(txCbor, 9);
    }

    /**
     * As {@link #decode(byte[])}, at {@code protocolMajor}. The redeemer-container rule for that
     * major is applied while the witness set is parsed. See {@link
     * ConwayTx#decodeTransaction(byte[], int)}.
     */
    public static Tx decode(byte[] txCbor, int protocolMajor) {
      return decode(txCbor, protocolMajor, TxAdmissionSeam.active());
    }

    /**
     * As {@link #decode(byte[], int)}, consulting {@code seam} first so a generation-gated
     * admission seam can claim hierarchy, guard, or PlutusV4 transactions.
     */
    public static Tx decode(byte[] txCbor, int protocolMajor, TxAdmissionSeam seam) {
      boolean seamChecked = seam != null && protocolMajor >= DIJKSTRA_PROTOCOL_MAJOR;
      if (seamChecked) {
        Optional<Tx> claimed = seam.decode(txCbor, protocolMajor);
        if (claimed.isPresent()) {
          return claimed.get();
        }
      }
      ConwayTx.DecodedTransaction d = ConwayTx.decodeTransaction(txCbor, protocolMajor);
      Tx tx =
          new Tx(
              d.body(),
              d.witnessSet(),
              d.rawBody(),
              d.rawWitnessSet(),
              d.rawAuxiliaryData(),
              txCbor,
              d.valid(),
              txCbor.length);
      if (seamChecked) {
        seam.noteUnclaimed(tx);
      }
      return tx;
    }

    /**
     * The raw transaction body bytes, or {@code null} for a validation-only tx. Defensively cloned
     * — the returned array is a copy.
     */
    @Override
    public byte[] rawBody() {
      return rawBody == null ? null : rawBody.clone();
    }

    /**
     * The raw witness-set bytes, or {@code null} for a validation-only tx. Defensively cloned — the
     * returned array is a copy.
     */
    @Override
    public byte[] rawWitnessSet() {
      return rawWitnessSet == null ? null : rawWitnessSet.clone();
    }

    /**
     * The raw auxiliary-data bytes, or {@code null} when the tx carries none. Defensively cloned —
     * the returned array is a copy.
     */
    @Override
    public byte[] rawAuxiliaryData() {
      return rawAuxiliaryData == null ? null : rawAuxiliaryData.clone();
    }

    /**
     * The original standalone CBOR bytes, or {@code null} for a validation-only tx. Defensively
     * cloned. Prefer {@link #standaloneCbor()} (the {@link Optional} view) on call sites.
     */
    @Override
    public byte[] standalone() {
      return standalone == null ? null : standalone.clone();
    }

    /**
     * This tx as a forge input, or empty when it is not forgeable — it carries no raw bytes
     * (validation-only).
     *
     * <p>B1: this is the single choke point through which every production forge path turns a held
     * transaction into a {@link RawTx} ({@code Mempool.bodyTxs}, {@code
     * ProducerWiring.packForForge}, {@code ForgeServeMain}), and {@code RawTx.valid} is the SOLE
     * source of the {@code invalid_transactions} index {@code BlockForge.body} / {@code ForgeLoop}
     * write. The mempool is the local phase-2 verdict seam: admission judges the submitted {@code
     * is_valid} flag against the scripts and stores a declared false only when they genuinely
     * fail, so a held {@code valid=false} transaction forges exactly the collateral-case entry
     * every stock node recomputes — while a mismatch never reaches the held set at all.
     */
    public Optional<RawTx> toRawTx() {
      // Pass the private fields directly: RawTx's compact constructor performs the single
      // defensive copy (the accessors would clone first, doubling the copy).
      return rawBody == null
          ? Optional.empty()
          : Optional.of(new RawTx(rawBody, rawWitnessSet, rawAuxiliaryData, valid));
    }

    /**
     * This transaction's wire-neutral id/size reference, or empty when it carries no raw body.
     *
     * <p>The id is Blake2b-256 over the byte-identical body used by the forge. Keeping this
     * derivation on the immutable mempool value lets consumers map the reference to their own wire
     * type without taking another mempool snapshot.
     */
    public Optional<TransactionRef> transactionRef() {
      return rawBody == null
          ? Optional.empty()
          : Optional.of(new TransactionRef(Blake2b.hash256(rawBody), size));
    }

    /**
     * The standalone transaction CBOR this value carries, defensively cloned, or empty for a
     * validation-only tx (no raw bytes). For {@link #decode} it is the decoded bytes verbatim. For
     * a <b>held</b> transaction it is the canonical envelope admission stored (see {@link
     * #asCanonicalShape}) — the bytes N2N TxSubmission2 serves, the N2C monitor reports and the
     * size accounting counts.
     *
     * <p>The era decides the shape: Conway is the 4-element {@code [body, witness_set, is_valid,
     * auxiliary_data/null]}, Dijkstra the 3-element {@code [body, witness_set,
     * auxiliary_data/null]} (its top-level {@code is_valid} moved to the block-level {@code
     * invalid_transactions}). A fixed 4-element re-encode for every era once emitted an
     * era-malformed Dijkstra tx — the txid (over the unchanged body) still matched so the relay
     * acked it, but producers rejected the shape at forge time (#120). Every part is kept
     * byte-for-byte, so only the envelope is ever rebuilt.
     */
    public Optional<byte[]> standaloneCbor() {
      return Optional.ofNullable(standalone());
    }

    /**
     * The byte length an EB closure serves for this transaction, without copying it: under the
     * block-inclusion form ({@code blockInclusion}, W42) the length of {@link
     * TxEnvelope#blockInclusionOf} of the standalone bytes, else the standalone length itself. A
     * definite 3-element envelope gains the one-byte {@code is_valid} flag; a definite 4-element
     * one only moves it. Any other head (an indefinite list) is spliced to measure it, and an
     * envelope the splice refuses is charged one byte more than its length (an upper bound: the
     * splice never grows a valid envelope by more). A validation-only tx (no standalone bytes) is
     * charged {@link #size()}; the EB never serves it.
     */
    public long closureSize(boolean blockInclusion) {
      if (standalone == null || standalone.length == 0) {
        return size;
      }
      if (!blockInclusion) {
        return standalone.length;
      }
      int head = standalone[0] & 0xFF;
      if (head == 0x83) {
        return standalone.length + 1L;
      }
      if (head == 0x84) {
        return standalone.length;
      }
      try {
        return TxEnvelope.blockInclusionOf(standalone).length;
      } catch (RuntimeException malformed) {
        return standalone.length + 1L;
      }
    }

    /**
     * The standalone tx in the native <b>Dijkstra</b> 3-element shape {@code [transaction_body,
     * transaction_witness_set, auxiliary_data/null]}, for diffusing past the Conway→Dijkstra hard
     * fork. A Conway 4-element submission ({@code [body, witness_set, is_valid,
     * auxiliary_data/null]} — what the vendored Conway cli's {@code build-raw} produces) is
     * <em>re-wrapped</em>: the top-level {@code is_valid} bool, which Dijkstra moved to the
     * block-level {@code invalid_transactions}, is dropped. A tx already submitted in the 3-element
     * form rebuilds byte-identically (the parts are the verbatim slices). Empty for a
     * validation-only tx (no raw bytes).
     *
     * <p><b>Why bean re-wraps rather than diffusing verbatim.</b> The body is the first element and
     * is left untouched, so the txid ({@code Blake2b256(body)}) and every witness (which signs the
     * body) stay valid — only the envelope arity changes. Diffusing a Conway-tagged 4-element tx to
     * a Dijkstra upstream gets value-transfers forward-translated and forged, but leaves cert /
     * pool-registration txs unforged; presenting the native Dijkstra shape, tagged with the
     * Dijkstra era arm, is what lets a cert tx land (issue #120). A 4-element array is rejected
     * outright by bean's own {@code DijkstraTx.decodeTransaction} (it requires exactly 3 elements).
     * (Re-wrapping drops the flag, so a Dijkstra tip refuses a submission that declares {@code
     * is_valid = false} at admission — there is no faithful held representation for it. Only a
     * locally judged {@code is_valid = true} transaction is ever re-wrapped.)
     */
    public Optional<byte[]> standaloneCborDijkstra() {
      if (rawBody == null) {
        return Optional.empty(); // validation-only tx — nothing to serve
      }
      return Optional.of(TxEnvelope.dijkstra(rawBody, rawWitnessSet, rawAuxiliaryData));
    }

    /**
     * The standalone tx in the canonical <b>Conway</b> shape upstream relays: the definite
     * 4-element {@code [transaction_body, transaction_witness_set, is_valid, auxiliary_data/null]},
     * rebuilt from the verbatim parts. cardano-ledger {@code a8202cd7f3} re-encodes every relayed
     * Conway tx this way ({@code encCBOR = toCBORForMempoolSubmission}, a {@code Rec} over four
     * fields, {@code Alonzo/Tx.hs:496-513}; {@code encodeListLen n}, {@code
     * Encoding/Coders.hs:199}), whatever envelope it was submitted in. Empty for a validation-only
     * tx (no raw bytes).
     */
    public Optional<byte[]> standaloneCborConway() {
      if (rawBody == null) {
        return Optional.empty(); // validation-only tx — nothing to serve
      }
      return Optional.of(TxEnvelope.conway(rawBody, rawWitnessSet, valid, rawAuxiliaryData));
    }

    /**
     * This tx with its stored standalone CBOR replaced by the canonical envelope of the tip's era —
     * {@link #asDijkstraShape()} on a Dijkstra tip, {@link #asConwayShape()} otherwise. The mempool
     * applies it at admission and again when a rebuild re-decodes a held tx, so bean stores, relays
     * and reports exactly the bytes upstream would: never an indefinite, a non-minimal or another
     * era's envelope (WS71 C3, reports/ENV-SECURITY.md V7/V14/V17). The body, the witness set and
     * the auxiliary data are the verbatim parts, so the txid, every witness and the aux hash are
     * unchanged; {@code size} becomes the canonical length, which is what upstream accounts ({@code
     * wireSizeTxF} over {@code encCBOR}, {@code Core.hs:670-682}).
     */
    public Tx asCanonicalShape(boolean dijkstraTip) {
      return dijkstraTip ? asDijkstraShape() : asConwayShape();
    }

    /**
     * This tx with its stored standalone CBOR normalized to {@link #standaloneCborConway()}, the
     * size updated to match. Returns {@code this} for a validation-only tx.
     */
    public Tx asConwayShape() {
      return standaloneCborConway().map(this::withStandalone).orElse(this);
    }

    private Tx withStandalone(byte[] envelope) {
      Objects.requireNonNull(envelope, "envelope");
      // R5-S1-009: the canonical shape usually re-encodes to the stored bytes — keep this
      // instance instead of cloning every part into an equal one.
      if (this.size == envelope.length && Arrays.equals(this.standalone, envelope)) {
        return this;
      }
      return new Tx(
          transaction,
          witnessSet,
          rawBody,
          rawWitnessSet,
          rawAuxiliaryData,
          envelope,
          valid,
          envelope.length,
          withdrawalRule,
          levels);
    }

    /**
     * This tx with its stored standalone CBOR normalized to the native Dijkstra 3-element shape
     * (see {@link #standaloneCborDijkstra()}) — the same transaction (body, witnesses, auxiliary
     * data, validity and txid unchanged), only the wire envelope re-wrapped. Returns {@code this}
     * unchanged for a validation-only tx (no raw bytes to re-wrap). The mempool applies this (via
     * {@link #asCanonicalShape}) at admission on a Dijkstra chain so the stored form is the
     * era-valid one every downstream path serves. The {@code size} is updated to the re-wrapped
     * length so the byte-budget accounting reflects what is actually stored.
     */
    public Tx asDijkstraShape() {
      return standaloneCborDijkstra().map(this::withStandalone).orElse(this);
    }

    /**
     * Store the validity admission derived rather than the submitted Conway flag: admission judges
     * the submitted flag against the local phase-2 verdict (a mismatch is refused), so by the time
     * a transaction is stored the two agree. An identity when they already do (the common case).
     */
    public Tx withDerivedValidity(boolean derived) {
      if (this.valid == derived) {
        return this;
      }
      return new Tx(
          transaction,
          witnessSet,
          rawBody,
          rawWitnessSet,
          rawAuxiliaryData,
          standalone,
          derived,
          size,
          withdrawalRule,
          levels);
    }

    /**
     * Carry the withdrawal amount test this transaction was ADMITTED under.
     *
     * <p>The mode is a pure function of the transaction and its resolved reference scripts (see
     * {@link LedgerValidator#withdrawalRule}), and the resolution half is perishable: by the time a
     * held transaction is re-checked — {@code incrementalDropReason}, {@code ForgeRetention} — its
     * inputs may be spent and its reference scripts gone. Recomputing there would drop a legacy
     * transaction onto the permissive branch, which is the consensus-unsafe direction. So it is
     * computed once, at admission, where both halves are in hand, and carried.
     */
    public Tx withWithdrawalRule(LedgerValidator.WithdrawalRule rule) {
      LedgerValidator.WithdrawalRule resolved =
          rule == null ? LedgerValidator.WithdrawalRule.EXACT_DRAIN : rule;
      if (this.withdrawalRule == resolved) {
        return this;
      }
      return new Tx(
          transaction,
          witnessSet,
          rawBody,
          rawWitnessSet,
          rawAuxiliaryData,
          standalone,
          valid,
          size,
          resolved,
          levels);
    }
  }

  /** The outcome of {@link #admit}. */
  public sealed interface Result permits Accepted, Rejected {}

  /**
   * issue#1: upstream's {@code MismatchEraInfo} of a transaction that does not match the ledger's
   * era ({@code matchTx}, {@code HardFork/Combinator/InjectTxs.hs:215-247} at ouroboros-consensus
   * {@code 0ce94ef21}): the transaction's HardFork era index and the ledger's. Its N2C wire form is
   * {@link HardForkApplyTxErrCodec#encodeWrongEra}.
   */
  public record EraMismatch(int txEra, int ledgerEra) {
    public EraMismatch {
      if (txEra < 0 || txEra > 7 || ledgerEra < 0 || ledgerEra > 7 || txEra == ledgerEra) {
        throw new IllegalArgumentException("not an era mismatch: " + txEra + " vs " + ledgerEra);
      }
    }

    /** The wire form: {@code [[txEra, name], [ledgerEra, name]]}. */
    public byte[] encode() {
      return HardForkApplyTxErrCodec.encodeWrongEra(txEra, ledgerEra);
    }

    String txEraName() {
      return HISTORICAL_ERA_NAMES.get(txEra);
    }

    String ledgerEraName() {
      return HISTORICAL_ERA_NAMES.get(ledgerEra);
    }
  }

  /**
   * The first protocol major ({@code eraProtVerLow}) of each era by HardFork index, Byron …
   * Babbage: the decoder version its transactions are read at.
   */
  private static final int[] HISTORICAL_PROTOCOL_MAJOR_LOW = {0, 2, 3, 4, 5, 7};

  private static final List<String> HISTORICAL_ERA_NAMES =
      List.of("Byron", "Shelley", "Allegra", "Mary", "Alonzo", "Babbage", "Conway", "Dijkstra");

  public record Accepted(byte[] txId) implements Result {}

  /**
   * A rejected submission. {@code reason} is the human-readable text (logging, diagnostics); {@code
   * structured} carries the modelled Conway {@link ConwayApplyTxErr} when one is available, so the
   * LocalTxSubmission server can emit a real {@code HardForkApplyTxErr} reject (#42(B)). Reject
   * sites without a structured form use the one-arg constructor ({@code structured} empty).
   */
  public record Rejected(
      String reason,
      Optional<ConwayApplyTxErr> structured,
      List<ConwayApplyTxErr> additionalStructuredErrors,
      Optional<EraMismatch> wrongEra)
      implements Result {
    public Rejected {
      structured = structured == null ? Optional.empty() : structured;
      additionalStructuredErrors =
          additionalStructuredErrors == null ? List.of() : List.copyOf(additionalStructuredErrors);
      wrongEra = wrongEra == null ? Optional.empty() : wrongEra;
    }

    public Rejected(String reason) {
      this(reason, Optional.empty(), List.of(), Optional.empty());
    }

    public Rejected(String reason, Optional<ConwayApplyTxErr> structured) {
      this(reason, structured, List.of(), Optional.empty());
    }

    public Rejected(
        String reason,
        Optional<ConwayApplyTxErr> structured,
        List<ConwayApplyTxErr> additionalStructuredErrors) {
      this(reason, structured, additionalStructuredErrors, Optional.empty());
    }

    /** issue#1: the {@code HardForkApplyTxErrWrongEra} reject of {@code mismatch}. */
    public static Rejected wrongEra(EraMismatch mismatch, String why) {
      return new Rejected(
          "era mismatch: a "
              + mismatch.txEraName()
              + " transaction does not match the "
              + mismatch.ledgerEraName()
              + " ledger ("
              + why
              + ")",
          Optional.empty(),
          List.of(),
          Optional.of(mismatch));
    }

    /**
     * NDC-11: every collected phase-1 structured error — the primary {@link #structured} first
     * (when modelled), then {@link #additionalStructuredErrors} in order, never duplicating the
     * exact primary instance. Collection sites attach only enforced-rule failures; count-only
     * monitored rules never appear here.
     */
    public List<ConwayApplyTxErr> allStructuredErrors() {
      List<ConwayApplyTxErr> all = new ArrayList<>();
      structured.ifPresent(all::add);
      for (ConwayApplyTxErr extra : additionalStructuredErrors) {
        if (extra != null && (all.isEmpty() || all.get(0) != extra)) {
          all.add(extra);
        }
      }
      return List.copyOf(all);
    }
  }

  private volatile ProtocolParams pparams; // null => skip fee/size/min-UTxO checks
  private int networkId;

  /**
   * Live reward-account state for the withdrawal drain rule (#204), handed to every validator this
   * mempool builds. Wired once by the node; when absent, {@link LedgerValidator} fails closed and
   * refuses withdrawal-bearing transactions rather than admitting them unchecked.
   */
  private volatile RewardAccountView rewardAccounts;

  /**
   * The reward-account overlay the currently-open validation pass judges against, or null outside a
   * pass. Set by {@link #beginAccountsPass}, cleared by {@link #endAccountsPass}, and applied to
   * every validator built while it is set — see {@link #newValidator}. Accumulates the account
   * effects of the transactions the pass keeps, so transaction N+1 is judged against what N did.
   */
  private RewardAccountView.Overlay accountsPass;

  /** Atomic live parent certificate state, wired by the node before fail-closed enforcement. */
  private CertStateSource certStateSource;

  private boolean certStateRequired;

  /**
   * Parent certificate snapshot plus earlier accepted transactions in the current pass. This is the
   * LIVE view of {@link #certAccumulatorPass}: it reads what the pass has folded so far and is not
   * a value to keep across {@link #applyDelta}.
   */
  private CertState certStatePass;

  /**
   * NDC-4 (PLAN 6.16): the pass's certificate state, folded in place. Set with {@link
   * #certStatePass} and cleared with it. A new immutable state per kept transaction copied every
   * map each time, which made an incremental revalidation of N held delegations O(N^2).
   */
  private CertState.Accumulator certAccumulatorPass;

  /**
   * The DRep registrations the currently-open pass judges against (the tip plus what the pass
   * accepted), or null outside a pass and when no candidate reads them. Opened and closed with
   * {@link #accountsPass}, and pinned on every validator built while it is set.
   */
  private CertState.DRepRegistrations drepPass;

  /**
   * Refusals by the registration rules ({@link LedgerValidator.RegistrationRule}), per rule, since
   * this mempool was built: at admission, on a rebuild, on the revalidation after a block, and at
   * the forge re-check.
   *
   * <p>These rules judge against bean's own record of who is registered, and they refuse where it
   * has a gap: after a restore from a checkpoint that predates the DRep record, every DRep reads as
   * not registered. A refusal keeps the transaction out of bean's block and nothing else, so the
   * gap costs fees, not a block. This count is where it shows.
   */
  public static final class RegistrationRefusals {

    private final java.util.concurrent.atomic.AtomicLongArray counts =
        new java.util.concurrent.atomic.AtomicLongArray(
            LedgerValidator.RegistrationRule.values().length);

    /** Count {@code refusal} if a registration rule raised it. Lock-free: the forge calls it. */
    void note(ValidationException refusal) {
      LedgerValidator.RegistrationRule.of(refusal)
          .ifPresent(rule -> counts.incrementAndGet(rule.ordinal()));
    }

    /** Transactions {@code rule} refused. */
    public long count(LedgerValidator.RegistrationRule rule) {
      return counts.get(rule.ordinal());
    }

    /** Transactions any registration rule refused. */
    public long total() {
      long total = 0;
      for (int i = 0; i < counts.length(); i++) {
        total += counts.get(i);
      }
      return total;
    }

    private final java.util.concurrent.atomic.AtomicLong boundaryEmptyBodies =
        new java.util.concurrent.atomic.AtomicLong();

    /**
     * NDC-B22: count one forge that signed an empty body because the ledger had not crossed into
     * the forging slot's epoch ({@link ForgeRetention#ledgerBoundaryAhead}). Lock-free: the forge
     * calls it. Returns the new total.
     */
    public long noteBoundaryEmptyBody() {
      return boundaryEmptyBodies.incrementAndGet();
    }

    /** Forges that signed an empty body at an epoch boundary the ledger had not crossed. */
    public long boundaryEmptyBodies() {
      return boundaryEmptyBodies.get();
    }

    private final java.util.concurrent.atomic.AtomicLong epochUnknownEmptyBodies =
        new java.util.concurrent.atomic.AtomicLong();

    /**
     * NDC-B22 fail-closed: count one forge that signed an empty body because an epoch the rule
     * needs was unknown on a state that wired its source ({@link
     * ForgeValidationState#EPOCH_UNKNOWN}). Lock-free: the forge calls it. Returns the new total.
     */
    public long noteEpochUnknownEmptyBody() {
      return epochUnknownEmptyBodies.incrementAndGet();
    }

    /** Forges that signed an empty body because a wired epoch source reported an unknown epoch. */
    public long epochUnknownEmptyBodies() {
      return epochUnknownEmptyBodies.get();
    }

    private final java.util.concurrent.atomic.AtomicLong boundaryWithheld =
        new java.util.concurrent.atomic.AtomicLong();

    /**
     * Count one governance transaction the forge left out because the RATIFY boundary work for the
     * forging slot's epoch was not known to be done (NDC-B20/B21). Lock-free: the forge calls it.
     */
    void noteBoundaryWithheld() {
      boundaryWithheld.incrementAndGet();
    }

    /**
     * Governance transactions the forge withheld for the boundary (a monotonic total; compute the
     * rate between two samples).
     */
    public long boundaryWithheld() {
      return boundaryWithheld.get();
    }

    /**
     * Add every counter of {@code other} to this one. A pre-built forge body counts into a scratch
     * instance, and a hit adds it here, at the slot, exactly once.
     */
    public void addAll(RegistrationRefusals other) {
      for (int i = 0; i < counts.length(); i++) {
        counts.addAndGet(i, other.counts.get(i));
      }
      boundaryEmptyBodies.addAndGet(other.boundaryEmptyBodies.get());
      epochUnknownEmptyBodies.addAndGet(other.epochUnknownEmptyBodies.get());
      boundaryWithheld.addAndGet(other.boundaryWithheld.get());
    }
  }

  private final RegistrationRefusals registrationRefusals = new RegistrationRefusals();

  /** The registration-rule refusal counters of this mempool. */
  public RegistrationRefusals registrationRefusals() {
    return registrationRefusals;
  }

  private Supplier<GovState> govStateSource;
  private GovState govStatePass;
  private boolean govStateRequired;

  /**
   * Q10: the enacted protocol version and hard-fork root a {@code HardForkInitiation} is judged
   * against (see {@link LedgerValidator.HardForkBase}). Null until wired, and a null answer is
   * "unknown": the successor test then refuses every {@code HardForkInitiation} it cannot judge
   * (G1: this mempool's validators are admission validators). Read with {@link #govStateSource},
   * once for a pass, so the two are of one instant.
   */
  private Supplier<LedgerValidator.HardForkBase> hardForkBaseSource;

  private LedgerValidator.HardForkBase hardForkBasePass;

  /**
   * NDC-3/NDC-4: the enacted roots and constitution guardrails the GOV prev-action and guardrails
   * rules are judged against (see {@link LedgerValidator.EnactedGovView}). Null until wired, and a
   * null answer is "unknown": those two rules then judge only what no root can change. Read with
   * {@link #govStateSource}, once for a pass, so the two are of one instant.
   */
  private Supplier<LedgerValidator.EnactedGovView> enactedGovViewSource;

  private LedgerValidator.EnactedGovView enactedGovViewPass;

  /**
   * One lock-free publication of every input needed to re-check mutable parent-state rules at forge
   * time. The suppliers themselves remain live: {@link #forgeValidationState()} resolves them after
   * reading this single volatile configuration, so the forge never takes the mempool monitor and
   * never combines sources from two committed configurations.
   */
  private volatile ForgeValidationSources forgeValidationSources;

  /**
   * {@code protocolMajor} is the major {@link #effectiveProtocolMajor()} reported at the instant
   * this configuration was published (WS43) — i.e. the major the currently-published held set
   * ({@link #cachedSnapshot}) was actually judged under, not whatever {@link
   * #effectiveProtocolMajor()} answers when a later reader happens to ask. {@link #setDijkstraTip}
   * installs a {@code BooleanSupplier} that tracks the followed chain tip's era; once installed,
   * its return value can move the instant the tip crosses the Conway→Dijkstra fork, with no further
   * call into this class at all. Without freezing the major here, {@link #forgeValidationState()}
   * would recompute it fresh on every lock-free call and could pair a NEW major with the OLD
   * (pre-crossing) held set for the entire gap until the next {@link #revalidate()} — see {@link
   * #majorDriftedSinceLastJudged()}, which closes that gap from the other side by forcing a rebuild
   * once this value and the live one disagree.
   */
  private record ForgeValidationSources(
      Map<Transaction.Input, UtxoEntry> base,
      ProtocolParams pparams,
      CertStateSource certState,
      boolean certStateRequired,
      Supplier<GovState> govState,
      boolean govStateRequired,
      int networkId,
      int protocolMajor,
      Supplier<LedgerValidator.HardForkBase> hardForkBase,
      Supplier<LedgerValidator.EnactedGovView> enactedGovView) {}

  /**
   * The two suppliers a forge re-reads AFTER it took the certificate snapshot (NDC-B21/R7): the
   * epoch the ledger has reached and the epoch the RATIFY monitor has entered. A rollback across a
   * boundary between the first read and the snapshot lowers either; the forge then withholds (the
   * first read decides only while it still holds). Either may be null (not wired).
   */
  public record BoundaryClock(
      java.util.function.LongSupplier ledgerEpoch,
      java.util.function.LongSupplier ratifyEnteredEpoch) {}

  /**
   * Parent state pinned for one final forge-subset validation pass. {@code networkId} is the
   * mempool's own expected network (L-NET), or {@code -1} in the no-network test mode. {@code
   * forgeEpoch} is the epoch of the forging slot ({@link #forgeValidationState(long)}), or {@code
   * -1} when it is not known; a declared {@code current_treasury_value} is then judged against the
   * current treasury, as before X45. {@code ledgerEpoch} is the epoch the ledger state the sources
   * describe has reached ({@code ledgerEpochSource}, NDC-B18 fix4), or {@code -1} when no such
   * source is wired. {@code ratifyEnteredEpoch} is the newest epoch whose RATIFY boundary work
   * (committee adoption, hot-key prune, proposal prune, roots) was done when the forge took this
   * state, read BEFORE the governance state, or {@code -1} when no such source is wired (NDC-B21).
   * {@code boundaryClock} re-reads both epochs after the forge's certificate snapshot (R7).
   *
   * <p>NDC-B22 never fails open: {@link #EPOCH_UNKNOWN} ({@code -2}) in either epoch component
   * means the source <em>is</em> wired but reports no epoch (the tracker was never seeded; the
   * slot-to-epoch map returned a negative epoch), which is not the same as {@code -1}, a source
   * that is not wired at all (tests; a production producer refuses to boot without them). See
   * {@link ForgeRetention#ledgerBoundaryAhead}.
   */
  public record ForgeValidationState(
      Map<Transaction.Input, UtxoEntry> base,
      ProtocolParams pparams,
      CertStateSource certState,
      boolean certStateRequired,
      GovState govState,
      boolean govStateRequired,
      int networkId,
      LedgerValidator.TreasuryView treasury,
      LedgerValidator.DRepDelegationView drepDelegations,
      int protocolMajor,
      LedgerValidator.PoolVrfKeyHashSource poolVrfKeyHashSource,
      LedgerValidator.PoolBlsKeyHashSource poolBlsKeyHashSource,
      RegistrationRefusals registrationRefusals,
      LedgerValidator.HardForkBase hardForkBase,
      long forgeEpoch,
      LedgerValidator.EnactedGovView enactedGovView,
      long ledgerEpoch,
      long ratifyEnteredEpoch,
      BoundaryClock boundaryClock,
      // NDC-L1: the live governance source the forge re-reads after its certificate snapshot, so
      // the proposal set and the committee view come from the same post-RATIFY state. Null on
      // paths that predate it (and in tests that build the state by hand): the captured {@code
      // govState} is then used as before.
      java.util.function.Supplier<GovState> governanceSource,
      // WB-11: the birth-era floor the forge-subset recheck judges era-indexed rules by (the
      // decoder/era major above the enacted ledger major on a born-ahead chain). Carried by
      // value like the enacted major: the retention recheck builds its own validator from this
      // state, and without the floor it would judge a major-8 Conway-born block as Babbage.
      int eraFloorMajor) {

    /**
     * An epoch component whose source is wired but reports no epoch (NDC-B22). Distinct from {@code
     * -1}, "no source wired", so an unseeded ledger tracker cannot read as "not applicable".
     */
    public static final long EPOCH_UNKNOWN = -2L;

    /**
     * Callers that predate the RATIFY entered epoch (NDC-B21): it is then not known ({@code -1})
     * and there is no boundary clock.
     */
    public ForgeValidationState(
        Map<Transaction.Input, UtxoEntry> base,
        ProtocolParams pparams,
        CertStateSource certState,
        boolean certStateRequired,
        GovState govState,
        boolean govStateRequired,
        int networkId,
        LedgerValidator.TreasuryView treasury,
        LedgerValidator.DRepDelegationView drepDelegations,
        int protocolMajor,
        LedgerValidator.PoolVrfKeyHashSource poolVrfKeyHashSource,
        LedgerValidator.PoolBlsKeyHashSource poolBlsKeyHashSource,
        RegistrationRefusals registrationRefusals,
        LedgerValidator.HardForkBase hardForkBase,
        long forgeEpoch,
        LedgerValidator.EnactedGovView enactedGovView,
        long ledgerEpoch) {
      this(
          base,
          pparams,
          certState,
          certStateRequired,
          govState,
          govStateRequired,
          networkId,
          treasury,
          drepDelegations,
          protocolMajor,
          poolVrfKeyHashSource,
          poolBlsKeyHashSource,
          registrationRefusals,
          hardForkBase,
          forgeEpoch,
          enactedGovView,
          ledgerEpoch,
          -1L,
          null,
          null,
          0);
    }

    /** Callers that predate the ledger epoch (NDC-B18 fix4): it is then not known. */
    public ForgeValidationState(
        Map<Transaction.Input, UtxoEntry> base,
        ProtocolParams pparams,
        CertStateSource certState,
        boolean certStateRequired,
        GovState govState,
        boolean govStateRequired,
        int networkId,
        LedgerValidator.TreasuryView treasury,
        LedgerValidator.DRepDelegationView drepDelegations,
        int protocolMajor,
        LedgerValidator.PoolVrfKeyHashSource poolVrfKeyHashSource,
        LedgerValidator.PoolBlsKeyHashSource poolBlsKeyHashSource,
        RegistrationRefusals registrationRefusals,
        LedgerValidator.HardForkBase hardForkBase,
        long forgeEpoch,
        LedgerValidator.EnactedGovView enactedGovView) {
      this(
          base,
          pparams,
          certState,
          certStateRequired,
          govState,
          govStateRequired,
          networkId,
          treasury,
          drepDelegations,
          protocolMajor,
          poolVrfKeyHashSource,
          poolBlsKeyHashSource,
          registrationRefusals,
          hardForkBase,
          forgeEpoch,
          enactedGovView,
          -1L);
    }

    /**
     * Callers that predate the enacted governance view (NDC-3/NDC-4), the RATIFY entered epoch
     * (NDC-B21) and the ledger epoch (NDC-B22): the prev-action and guardrails rules are then
     * judged without roots and constitution (which is to say less), the entered epoch is not known
     * ({@code -1}, and there is no boundary clock), and the empty-body rule at an epoch boundary is
     * inert for them.
     */
    public ForgeValidationState(
        Map<Transaction.Input, UtxoEntry> base,
        ProtocolParams pparams,
        CertStateSource certState,
        boolean certStateRequired,
        GovState govState,
        boolean govStateRequired,
        int networkId,
        LedgerValidator.TreasuryView treasury,
        LedgerValidator.DRepDelegationView drepDelegations,
        int protocolMajor,
        LedgerValidator.PoolVrfKeyHashSource poolVrfKeyHashSource,
        LedgerValidator.PoolBlsKeyHashSource poolBlsKeyHashSource,
        RegistrationRefusals registrationRefusals,
        LedgerValidator.HardForkBase hardForkBase,
        long forgeEpoch) {
      this(
          base,
          pparams,
          certState,
          certStateRequired,
          govState,
          govStateRequired,
          networkId,
          treasury,
          drepDelegations,
          protocolMajor,
          poolVrfKeyHashSource,
          poolBlsKeyHashSource,
          registrationRefusals,
          hardForkBase,
          forgeEpoch,
          null);
    }

    /**
     * Callers that predate the treasury, DRep, and major fields. A null view skips that re-check.
     * The major is the validator default: forge used to leave the validator's own major alone, and
     * {@code 0} would turn off the PV11 rules those callers still rely on. No hard-fork base either
     * (Q10): the successor test of a {@code HardForkInitiation} is then not re-checked.
     */
    public ForgeValidationState(
        Map<Transaction.Input, UtxoEntry> base,
        ProtocolParams pparams,
        CertStateSource certState,
        boolean certStateRequired,
        GovState govState,
        boolean govStateRequired,
        int networkId) {
      this(
          base,
          pparams,
          certState,
          certStateRequired,
          govState,
          govStateRequired,
          networkId,
          null,
          null,
          Phase2Validator.DEFAULT_PROTOCOL_MAJOR,
          null,
          null,
          null, // no mempool to count a registration refusal on
          null,
          -1L,
          null);
    }

    /**
     * WS76 F5: this parent state with the parameters and protocol major of the forging slot's epoch
     * (the ledger ticked to that slot), everything else unchanged.
     */
    public ForgeValidationState under(ProtocolParams pparams, int protocolMajor) {
      return new ForgeValidationState(
          base,
          pparams,
          certState,
          certStateRequired,
          govState,
          govStateRequired,
          networkId,
          treasury,
          drepDelegations,
          protocolMajor,
          poolVrfKeyHashSource,
          poolBlsKeyHashSource(),
          registrationRefusals,
          // Q10: the base stays the parent state's. Under a new major it no longer names the
          // version the validator judges under, and the successor test is silent.
          hardForkBase,
          forgeEpoch,
          // NDC-3/NDC-4: this is the state ticked across a boundary (ProducerWiring calls it only
          // when the forging slot's rules differ from the tip's). The boundary may have enacted a
          // root or a constitution the tip's view does not show, so the view is dropped.
          null,
          ledgerEpoch,
          ratifyEnteredEpoch,
          boundaryClock,
          // NDC-L1: the live source rides along, so the ticked state's forge still refreshes
          // the proposal set after its certificate snapshot.
          governanceSource,
          eraFloorMajor);
    }

    /**
     * P2-B: this parent state ticked across an epoch boundary via a {@link TickedLedgerView}.
     * Upstream ticks the ledger to the forging slot before packing (ouroboros-consensus {@code
     * NodeKernel.hs:672-701}: {@code applyChainTick}, then {@code getSnapshotFor}); the view is
     * that transition, run on the live state and undone, so the forge judges against it instead
     * of failing closed to an NDC-B22 empty body. The certificate state is the view's, the
     * treasury answers the view's epoch, VRF and BLS ownership are the view's, the ledger epoch
     * is the view's (so {@link ForgeRetention#ledgerBoundaryAhead} is false), and the enacted
     * governance view is dropped (a boundary may have enacted a new root or constitution, as in
     * {@link #under}). Every other field is preserved.
     */
    public ForgeValidationState atTickedBoundary(TickedLedgerView view) {
      java.util.Objects.requireNonNull(view, "view");
      CertStateSource tickedCerts = CertStateSource.fixed(view.certState());
      LedgerValidator.TreasuryView tickedTreasury =
          view.treasury().isPresent()
              ? asked -> asked == view.epoch() ? view.treasury() : java.util.OptionalLong.empty()
              : treasury;
      java.util.Map<TickedLedgerView.VrfQuery, java.util.Optional<String>> owners =
          view.vrfOwners();
      LedgerValidator.PoolVrfKeyHashSource tickedVrf =
          poolVrfKeyHashSource == null
              ? null
              : (vrfHex, poolIdHex) ->
                  owners.getOrDefault(
                      new TickedLedgerView.VrfQuery(vrfHex, poolIdHex),
                      java.util.Optional.empty());
      java.util.Map<TickedLedgerView.BlsQuery, java.util.Optional<String>> blsOwners =
          view.blsOwners();
      LedgerValidator.PoolBlsKeyHashSource tickedBls =
          poolBlsKeyHashSource == null
              ? null
              : (blsHex, poolIdHex) ->
                  blsOwners.getOrDefault(
                      new TickedLedgerView.BlsQuery(blsHex, poolIdHex),
                      java.util.Optional.empty());
      return new ForgeValidationState(
          base,
          pparams,
          tickedCerts,
          certStateRequired,
          govState,
          govStateRequired,
          networkId,
          tickedTreasury,
          drepDelegations,
          protocolMajor,
          tickedVrf,
          tickedBls,
          registrationRefusals,
          hardForkBase,
          forgeEpoch,
          null,
          view.epoch(),
          ratifyEnteredEpoch,
          boundaryClock,
          governanceSource,
          eraFloorMajor);
    }

    /** X45: this parent state for a forge in {@code epoch}, everything else unchanged. */
    /** This state counting its refusals into {@code refusals} instead (a pre-build's scratch). */
    public ForgeValidationState withRefusals(RegistrationRefusals refusals) {
      return new ForgeValidationState(
          base,
          pparams,
          certState,
          certStateRequired,
          govState,
          govStateRequired,
          networkId,
          treasury,
          drepDelegations,
          protocolMajor,
          poolVrfKeyHashSource,
          poolBlsKeyHashSource,
          refusals,
          hardForkBase,
          forgeEpoch,
          enactedGovView,
          ledgerEpoch,
          ratifyEnteredEpoch,
          boundaryClock,
          governanceSource,
          eraFloorMajor);
    }

    ForgeValidationState inForgeEpoch(long epoch) {
      return new ForgeValidationState(
          base,
          pparams,
          certState,
          certStateRequired,
          govState,
          govStateRequired,
          networkId,
          treasury,
          drepDelegations,
          protocolMajor,
          poolVrfKeyHashSource,
          poolBlsKeyHashSource,
          registrationRefusals,
          hardForkBase,
          epoch,
          enactedGovView,
          ledgerEpoch,
          ratifyEnteredEpoch,
          boundaryClock,
          governanceSource,
          eraFloorMajor);
    }
  }

  // Phase-2: the network's slot→POSIX SlotTime so validRange is built in POSIX (not raw slots),
  // matching the node — else a time-locked tx falsely fails phase-2 and is wrongly rejected. Null
  // when not wired (relaxed mode / tests). See setFullValidation.
  private SlotTime slotTime;
  private volatile long maxBytes;

  /**
   * w45a: the latest enacted parameters offered to {@link #setProtocolParams} / {@link
   * #setProtocolParamsAndMajor}, kept even while the pool is still relaxed (where {@code pparams}
   * is not updated), so a dynamic capacity can follow a relay's governance changes.
   */
  private volatile ProtocolParams latestEnactedParams;

  /** w45a: the dynamic capacity rule, or null when the byte budget is fixed (an override). */
  private volatile DynamicCapacity dynamicCapacity;

  /**
   * w45a: upstream's dynamic mempool capacity ({@code Mempool/Capacity.hs:54-93}). The node
   * supplies the rule; the pool re-asks it whenever the governing parameters change ({@link
   * #recomputeCapacity}). Absent for a fixed budget (an operator override).
   */
  @FunctionalInterface
  public interface DynamicCapacity {
    /** The byte budget now, given the latest enacted parameters (null before any enactment). */
    long capacityBytes(ProtocolParams enacted);
  }

  /** Install (or, with null, remove) the dynamic capacity rule and apply it once. */
  public void setDynamicCapacity(DynamicCapacity rule) {
    this.dynamicCapacity = rule;
    recomputeCapacity();
  }

  /** The dynamic capacity rule in force, or null for a fixed budget. */
  public DynamicCapacity dynamicCapacity() {
    return dynamicCapacity;
  }

  /**
   * Re-apply the dynamic capacity rule to the latest enacted parameters; a no-op for a fixed
   * budget. Transactions already held above a lowered budget are KEPT (as upstream, where capacity
   * only gates admission): while the pool is over the lowered budget, new admissions are refused
   * with the ordinary mempool-full rejection instead of evicting, and a rebuild ({@code readd})
   * keeps the survivors. Once the pool drains to the budget, ordinary behaviour resumes. The rule
   * is evaluated and the result written under a small dedicated lock, so two concurrent recomputes
   * cannot leave the older value in force.
   */
  public void recomputeCapacity() {
    DynamicCapacity rule = dynamicCapacity;
    if (rule == null) {
      return;
    }
    synchronized (capacityLock) {
      long bytes = rule.capacityBytes(latestEnactedParams);
      if (bytes > 0) {
        if (bytes < this.maxBytes) {
          this.loweredBudget = true;
        }
        this.maxBytes = bytes;
      }
    }
  }

  /** w45a: guards the compute-and-write in {@link #recomputeCapacity}. */
  private final Object capacityLock = new Object();

  /** w45a: set when a recompute lowered the budget; cleared once the pool is back within it. */
  private volatile boolean loweredBudget;

  private volatile boolean fullValidation; // false => relaxed (witnesses only, no tip UTxO)

  /**
   * T22: a lock-free mirror of {@code (fullValidation && pparams != null)} — the forge-safety
   * predicate {@link #isFullValidationEnabled()} returns. The forge's build-read gates on it
   * ({@code ProducerWiring.forgeableMempoolSnapshot}) right before taking the lock-free {@link
   * #forgeSnapshot()}, so it must not be a {@code synchronized} read that could block behind a
   * validating writer. Published under the monitor (via {@link #updateForgeSafe()}) wherever {@code
   * fullValidation} or {@code pparams} changes; a stale read is harmless (at worst the forge forges
   * one empty tick, or one diffuse round is gated as relaxed).
   */
  private volatile boolean forgeSafe;

  /**
   * The held transactions, keyed by tx-id hex (PERF-8). A {@link LinkedHashMap} gives O(1)
   * membership/removal — a confirmed tx is dropped by key when its block is adopted, without the
   * O(n) list scan+shift the former {@code List<Tx>} paid per id — while iterating in <b>arrival
   * order</b> ({@code values()}), the order block inclusion, TxSubmission2 announcement and forge
   * input all rely on. Replaces the former {@code List<Tx> accepted} + {@code LinkedHashSet<String>
   * acceptedIds} (dedup/hasTx) + {@code HashMap<String,Tx> acceptedById} triple with one structure
   * that serves all three roles. The key is {@code HEX.formatHex(txId)}.
   */
  private final LinkedHashMap<String, Tx> accepted = new LinkedHashMap<>();

  /**
   * NET-11: raw-payload SHA-256 hex to tx-id for payloads this mempool has decoded. A local client
   * resubmitting the same bytes paid full CBOR decode plus witness pre-verification on every
   * message before reaching the duplicate check; a hit here answers from the held set after one
   * hash. Bounded — entries are dropped wholesale at the cap — and purely an optimization: a miss,
   * a stale entry (tx since evicted), or a cleared cache takes the normal decode path, and the
   * tx-id mapping itself is era-independent (hash of the body).
   */
  private static final int MAX_DUPLICATE_CACHE = 8192;

  private final ConcurrentHashMap<String, byte[]> duplicateTxIds = new ConcurrentHashMap<>();

  /**
   * NET-11 test seam: how often {@link #admit} ran the expensive pre-decode (CBOR decode plus
   * witness pre-verification). A duplicate resubmission must not move this counter.
   */
  private final AtomicLong preDecodeAttempts = new AtomicLong();

  /** NET-11 test seam (package-private, for tests). */
  long preDecodeAttempts() {
    return preDecodeAttempts.get();
  }

  /**
   * DEEP-STACK: how many candidates overflowed the thread stack while they were DECODED (the
   * standalone decode, the strict-wire check and the witness pre-verification). Read by {@link
   * #decodeStackOverflows()}.
   */
  private final AtomicLong decodeStackOverflows = new AtomicLong();

  /** DEEP-STACK: candidates refused because their decode overflowed the thread stack. */
  public long decodeStackOverflows() {
    return decodeStackOverflows.get();
  }

  /**
   * DEEP-STACK: one candidate's decode overflowed the thread stack. Its decode is a pure function
   * of its bytes — it runs before the candidate touches any mempool structure, off the monitor or
   * under it before {@code admitInternal}'s first write — so the overflow is that transaction's,
   * not the node's: the candidate is refused as malformed (a TxSubmission2 peer takes the reject
   * penalty) and the node goes on. An {@link Error} in the stateful part of admission stays
   * node-wide ({@code MempoolTxConsumer.admitNodeWide}, WS81 item 4).
   *
   * <p>No upstream-valid transaction within {@link #MAX_TX_BYTES} should reach this: the decode
   * walks are iterative (CBOR-DEPTH). So it is logged loudly, as a bean defect to report, on the
   * first overflow and then once per power of two, so a peer repeating it cannot flood the log.
   */
  private RuntimeException decodeOverflowed(StackOverflowError deep, int txBytes) {
    long n = decodeStackOverflows.incrementAndGet();
    try {
      if ((n & (n - 1)) == 0) {
        StackTraceElement[] frames = deep.getStackTrace();
        LOG.log(
            System.Logger.Level.ERROR,
            "[mempool] DEEP-STACK: a "
                + txBytes
                + "-byte transaction overflowed the thread stack while it was decoded (at "
                + (frames.length > 0 ? frames[0] : "an unknown frame")
                + "); refused as malformed, the node goes on. Total so far: "
                + n
                + ". This is a bean defect: report this line with the transaction bytes.",
            n == 1 ? deep : null);
      }
    } catch (Throwable logFailed) {
      // The refusal below stands even when the log line cannot be written.
    }
    return new CborException(
        "transaction nesting overflowed the decoder's stack (StackOverflowError)", deep);
  }

  /**
   * M-HASTX: a lock-free mirror of {@link #accepted}'s key set, for {@link #hasTxLockFree}.
   *
   * <p>{@code TxSubmission2Server.unknownIds} asks "do I already hold this?" once per <b>announced
   * txid</b>, from every inbound peer's loop. Answering from {@code synchronized} {@link #hasTx}
   * put all of them behind the mempool monitor — the same convoy D2/PERF-11 took the depth probe
   * off ({@link #sizeLockFree()}), which an {@code O(mempool)} revalidate holds for seconds under a
   * flood. The sibling gate in the very same consumer was already lock-free, so this was the
   * unconverted half.
   *
   * <p>Maintained in the three {@code accepted} funnels ({@link #putAccepted}, {@link
   * #removeAccepted}, {@link #clearAccepted}) — O(1) per mutation — rather than copied in {@link
   * #refreshForgeSnapshot()}, where a {@code Set.copyOf} would reintroduce the per-mutation {@code
   * O(mempool)} copy PERF-10 removed. Only monitor-holders write it; the {@link ConcurrentHashMap}
   * key set makes each write safely visible to an off-monitor reader without one.
   *
   * <p>The answer is a <em>hint</em> — a stale "no" costs one redundant fetch the mempool dedupes —
   * so the updates are ordered conservatively: added after the store, removed before it.
   */
  private final java.util.Set<String> heldIds = java.util.concurrent.ConcurrentHashMap.newKeySet();

  /**
   * LF-7 (#186): tx-id hexes of transactions that entered the mempool by a <b>local</b> submission
   * (N2C {@code LocalTxSubmission} — the operator's own {@code cardano-cli transaction submit}), as
   * opposed to a transaction pulled from a peer over N2N {@code TxSubmission2}. A subset of {@code
   * accepted}'s keys, kept aligned with it (marked in {@link #store}, dropped in {@link
   * #remove}/{@link #evictToFit}, cleared/rebuilt with the mempool).
   *
   * <p>Relaxed (witness-only) mode is the steady state of the from-genesis leios producer (it never
   * loads a snapshot, so full validation is never wired). {@link com.zw3rk.bean.ledger.conway
   * package doc / Mempool doc} states relaxed mode is "enough for a <em>local client</em> to get
   * transactions accepted <em>and diffused</em>" — but the production TxSubmission2 provider
   * withholds the whole relaxed mempool (an anti-spam guard so we never re-diffuse a
   * merely-witness-checked <em>relayed</em> tx). That guard also silently withheld the operator's
   * own pool-registration tx, so it never diffused and never landed. This set lets the provider
   * diffuse <em>local-origin</em> txs even while relaxed (the documented purpose) while still
   * gating relayed txs on full validation.
   */
  private final VersionedIdSet localOriginIds = new VersionedIdSet();

  /**
   * PERF-10: a {@code LinkedHashSet} that counts its own structural mutations, so {@link
   * #refreshForgeSnapshot()} can skip re-copying the local-origin mirror when nothing changed. The
   * whole set was copied on EVERY publish, i.e. on every mempool mutation; under an all-local
   * transaction flood that is a second O(mempool) copy per admitted tx on top of the held-set copy.
   *
   * <p>Only {@code add}/{@code remove}/{@code clear} are used on this set (verified at every call
   * site); an iterator removal or a bulk {@code removeAll} would bypass the counter and must not be
   * introduced without overriding it here too.
   */
  private static final class VersionedIdSet extends LinkedHashSet<String> {
    private transient long version;

    @Override
    public boolean add(String id) {
      boolean changed = super.add(id);
      if (changed) {
        version++;
      }
      return changed;
    }

    @Override
    public boolean remove(Object id) {
      boolean changed = super.remove(id);
      if (changed) {
        version++;
      }
      return changed;
    }

    @Override
    public void clear() {
      if (!isEmpty()) {
        version++;
      }
      super.clear();
    }
  }

  private Map<Transaction.Input, UtxoEntry> working;
  private LedgerValidator validator;
  private long bytes;

  /**
   * PERF-8: true when the protocol parameters changed (governance enactment via {@link
   * #setProtocolParams}) since the last full rebuild. The incremental {@link #revalidate()} fast
   * path re-checks only the block-/slot-dependent rules (input availability + validity interval)
   * and re-uses the outcome of every parameter-dependent rule (fee, size, min-UTxO, exec-units,
   * governance deposit) — sound only while the pparams are stable. When they change, those rules
   * can flip a held tx, so the next revalidate falls back to a full rebuild (which re-runs the
   * whole check suite against the new pparams) and clears this flag.
   */
  private boolean pparamsChangedSinceRebuild;

  /**
   * PRUNE-NESTED-REBUILD: a full rebuild is owed, so the lock-free forge view must not be packed.
   * Armed under the monitor wherever {@link #pparamsChangedSinceRebuild} is set. Released only
   * after {@link #refreshForgeSnapshot()} publishes the rebuilt held set. Readers never wait and
   * never take this monitor — a forge that waited while holding the monitor the rebuild needs would
   * deadlock — so a mid-rebuild read gets an empty snapshot instead of a tx still validated under
   * the previous parameters.
   *
   * <p>{@link #forgeViewEpoch} is even while the published view is current and odd while a rebuild
   * is owed. It bumps on each arm and each release, so a caller that already copied {@link
   * #forgeSnapshot()} can see that the copy predates the rebuild.
   */
  private volatile boolean forgeRebuildPending;

  private volatile long forgeViewEpoch;

  /**
   * Safety cap on capacity-pressure evictions per admit — bounds worst-case work under the lock.
   */
  private static final int MAX_EVICTIONS = 4096;

  /**
   * Fix 2 (tx-count shed-cap; RCA {@code
   * lode/research/consensus/2026-07-22-leios-sustained-load-tip-wedge.md} §6 Fix 2): a hard cap on
   * the number of held transactions, independent of {@link #maxBytes}. Under a sustained flood the
   * mempool reached 90,325 tx / ~20 MiB <em>without ever tripping the 128 MiB byte cap</em>, so
   * every {@code O(mempool)} admit/prune/revalidate pass grew unbounded with tx <b>count</b>, not
   * bytes, saturating the single mempool monitor. When positive, {@link #admit} sheds the oldest
   * <b>non-local</b> (relayed) transactions — arrival order, the {@link #accepted} map's own
   * ordering, so no new ordering structure is introduced — to stay within this cap before storing a
   * new one. A <b>local-origin</b> transaction (the operator's own N2C {@code cardano-cli}
   * submission, {@link #localOriginIds}) is <b>never</b> shed to make room: if only local
   * transactions remain at the cap, a new non-local admit is rejected rather than evicting one —
   * unless the opt-in I1 total shed order is armed ({@link CapacityPolicy.ShedOrder}), which bounds
   * that protection to a reserve so an all-local pool cannot wedge admission for the whole node. 0
   * (the default, set via {@link #setMaxTxCount}) disables the cap — unbounded by count, the
   * unchanged legacy behaviour, bounded only by {@link #maxBytes}.
   */
  private long maxTxCount = 0;

  /**
   * The tx-count-cap <b>capacity policy</b>: the four coexisting generations (I1 total shed order,
   * I3 no-victim fast exit, I5 at-cap reject, I6 at-cap incremental shed — plus I6's I8 leaf
   * fallback and I9 root-probe budget) composed as one SUPERSEDES chain. Every at-cap question the
   * admit path asks — the action, the eligibility predicate, the local shed budget, the victim
   * order, the reject reason — resolves through that single order. See {@link CapacityPolicy}.
   *
   * <p>Held as the composed {@link CapacityPolicy.Chain} so the knobs a single generation owns stay
   * typed — I6's lock-free armed read ({@link #atCapShedOldestArmed()}), its leaf fallback and
   * root-probe budget, I5's arm bit, I1's reserve — without re-stating the order here. Built once
   * per mempool; only the armed flags inside it mutate, so consulting it allocates nothing.
   */
  private final CapacityPolicy.Chain capacityPolicy = CapacityPolicy.chain();

  /**
   * The held-set facts {@link #capacityPolicy} reads, bound to this mempool once so that no policy
   * consultation allocates. Every accessor is called with this monitor held.
   */
  private final CapacityPolicy.Pool poolView =
      new CapacityPolicy.Pool() {
        @Override
        public long maxTxCount() {
          return maxTxCount;
        }

        @Override
        public int heldCount() {
          return accepted.size();
        }

        @Override
        public int localHeldCount() {
          return localOriginIds.size();
        }

        @Override
        public boolean localOrigin(String idHex) {
          return localOriginIds.contains(idHex);
        }

        @Override
        public boolean diffused(String idHex) {
          return diffusedIds.contains(idHex);
        }
      };

  /**
   * I1 diffusion ledger: tx-id hexes served at least once to at least one peer over TxSubmission2 —
   * the tier-2 signal (a diffused local tx can be re-requested from the peer that pulled it, so
   * shedding it does not lose it to the network). A concurrent set because the provider marks
   * <b>lock-free</b> from the serve path ({@link #markDiffused}), which must never queue behind
   * this monitor (PERF-13); all other access is under the monitor. Kept aligned with {@code
   * accepted} at every removal/clear site (a full rebuild conservatively resets diffusion status —
   * that only moves a local tx from tier 2 to tier 3, never makes it unsheddable), and re-tightened
   * against stray marks by the retain in {@link #revalidateIncremental}.
   */
  private final Set<String> diffusedIds = java.util.concurrent.ConcurrentHashMap.newKeySet();

  // TTL/age backstop (0 => disabled, the default). Age is measured in slots from FIRST admission.
  private long maxAgeSlots = 0;
  // tx-id hex -> the effective slot at which the tx was first admitted (the TTL clock). Kept
  // aligned with `accepted`; cleared wherever the mempool is rebuilt, pruned in
  // remove()/evictToFit(). Mutated ONLY through stampAdmitted/unstampAdmitted/clearAdmittedStamps
  // so the R1 admitted-slot buckets can never drift from it.
  private final Map<String, Long> admittedAtSlot = new HashMap<>();

  // ---- R1: the reconciliation no-op detector's indices (lode/plan/mempool-flood-ingest-and-
  // diffusion.md §3 D3/R1). Measured live: 377,908 held txs re-validated across 40 incremental
  // passes for 30 drops — 0.01% useful work, p50 3.4 s / max 7.5 s per pass at 10 k depth, forge
  // readiness withdrawn ~17% of wall-clock. A block that touches nothing held flips no verdict:
  // the working overlay's base IS the live view, so its spends/produces are already visible with
  // no rebuild. These indices make "touches nothing held" O(block) to decide. All maintained under
  // the monitor, exclusively in the putAccepted/removeAccepted/clearAccepted funnels (plus the
  // admitted-stamp funnel above), so they can never drift from the held set. Cost per mutation:
  // O(#readInputs) hash ops + O(log n) bucket ops — noise against the Ed25519/phase-1 admission
  // work. Consulted only by pruneConfirmed(ids, spends, slot); default-off behaviour is unchanged.

  /**
   * Every input a held tx must still resolve ({@code spend ∪ collateral ∪ reference}, upstream
   * {@code allInputs}; {@link Transaction#readInputs()} omits collateral), mapped to the tx-id
   * hexes of its <b>readers</b> — a reference input may be shared by several held txs (a spend is
   * unique by the progressive-overlay admission, but the index deliberately does not rely on that).
   * A block spend hitting this map means some held tx's input-resolution verdict may flip (R1
   * consults only {@code containsKey}; the set size is the former refcount). The reader identities
   * exist for I6 ({@link CapacityPolicy.AtCapIncrementalShed}): the dependent closure of an
   * eviction victim is exactly the transitive readers of its produced outputs, found here in
   * O(closure) instead of an O(pool) scan.
   */
  private final Map<Transaction.Input, Set<String>> watchedInputRefs = new HashMap<>();

  /**
   * PERF-DS-1: sub-level tx-id hex → the held {@link Tx} owning that level. A hierarchical
   * transaction's sub levels carry their own tx ids, which are NOT keys of {@link #accepted} (that
   * map only keys top-level ids), so {@link #survivingHeldOutput} used to scan all held txs on
   * every base-UTxO input during incremental eviction and block pruning. This index answers in
   * O(1). Maintained under the monitor, exclusively in the putAccepted/removeAccepted/clearAccepted
   * funnels (via {@link #indexHeld}/{@link #unindexHeld} plus the clear path), so it can never
   * drift from the held set.
   */
  private final Map<String, Tx> subLevelOwnerById = new HashMap<>();

  /** Held finite {@code invalid_hereafter} bounds, bucketed (count per slot); min = firstKey. */
  private final java.util.TreeMap<Long, Integer> expiryBuckets = new java.util.TreeMap<>();

  /** Held declared {@code invalid_before} bounds, bucketed (count per slot); max = lastKey. */
  private final java.util.TreeMap<Long, Integer> startBuckets =
      new java.util.TreeMap<>(Long::compareUnsigned);

  /** First-admission slots, bucketed — the TTL twin of {@link #admittedAtSlot}; min = firstKey. */
  private final java.util.TreeMap<Long, Integer> admittedBuckets = new java.util.TreeMap<>();

  /**
   * How many held txs carry state the incremental pass judges beyond inputs + interval + TTL:
   * withdrawals (the #204 drain rule), a declared {@code current_treasury_value}, or what {@code
   * requireParentStateRules} re-checks (pool registrations, governance proposals, votes). Any such
   * tx disables the fast path — those verdicts depend on live state the input index cannot see.
   */
  private int accountRelevantHeld;

  /**
   * R1 gate: arm the no-op detector ({@code -Dcardano.bean.mempool.reval.noop}; {@link
   * #setRevalNoopDetector}). Default OFF — every reconciliation takes today's full pass,
   * byte-for-byte.
   */
  private boolean revalNoopDetector = Boolean.getBoolean("cardano.bean.mempool.reval.noop");

  /**
   * R1 shadow verify: every Nth no-op verdict runs the full pass anyway and counts any disagreement
   * ({@code -Dcardano.bean.mempool.reval.shadow=N}; {@link #setRevalShadowEvery}). 0 (default)
   * disables shadowing; ship soaks with a low N.
   */
  private long revalShadowEvery = Long.getLong("cardano.bean.mempool.reval.shadow", 0L);

  /** Monotone count of no-op verdicts (fast-pathed or shadow-verified). */
  private long revalNoopVerdicts;

  /**
   * R7 gate: reconcile by the CONFIRMED SET rather than the pool ({@code
   * -Dcardano.bean.mempool.reval.confirmedSet}; {@link #setReconcileConfirmedSet}). Default OFF —
   * every reconciliation takes today's path, byte-for-byte.
   *
   * <p><b>KNOWN UNSOUND — DO NOT ARM (2026-09-01T23:47Z).</b> Armed on the leios producer with
   * {@code reval.shadow=20}, this path produced {@code shadowDiv=1}: the full pass disagreed with a
   * bounded verdict on a shape the 40-round randomised matrix in {@code
   * Regression_reconcile_by_the_confirmed_set_not_the_pool} never generated. The divergence is
   * evidence, not damage (the shadow ends in the full pass's outcome), but the removal set was
   * wrong at least once and the counterexample is NOT yet characterised. It was disarmed at 23:49Z.
   * A green suite here does not mean correct.
   *
   * <p><b>It also did not help.</b> At matched depth 10 000 it measured 1.06 windows/block and p50
   * 4729 ms against a pre-R7 1.07 and p50 4484 — no benefit, marginally worse. The apparent
   * 30&nbsp;→&nbsp;8 window improvement in the first arm was STARTING DEPTH (empty pool vs ~9572),
   * not this path. So removing the confirmed set is not where the O(pool) cost lives; the remaining
   * overlay rebuild dominates, and the next attempt should target that instead.
   *
   * <p>Why it exists: R1's no-op detector requires a block that confirms <b>nothing held</b> — its
   * regression calls that "a foreign block". Measured on the 2026-09-01 leios producer, R1 was
   * armed and sound ({@code shadowDiv=0}) yet {@code noopVerdicts} froze at 8 across 31 consecutive
   * full passes: when this node is the network's transaction source, essentially every block
   * confirms held transactions, so the predicate is false by construction and the O(pool) rebuild
   * runs every block. At depth 10 000 that pass is 2.8–4.5 s — wider than the 4 s Leios vote window
   * it has to fit inside, which is the measured cause of the signing ceiling (design: {@code
   * lode/plan/mempool-reconcile-by-confirmed-set.md}).
   */
  private boolean reconcileConfirmedSet =
      Boolean.getBoolean("cardano.bean.mempool.reval.confirmedSet");

  /** Monotone count of bounded (confirmed-set) reconciliations. */
  private long revalBoundedVerdicts;

  /** Shadow-verify disagreements — MUST stay 0; each is logged at ERROR, never a crash. */
  private long revalShadowDivergences;

  /**
   * Shadow disagreements attributable to the WALL-CLOCK RACE rather than to unsound removal: the
   * fast path judged at one slot, the shadow's honest pass re-derived a later one, and a TTL or
   * validity bound tripped in between. {@code shadowVerifyNoOp} has always documented this case in
   * prose but could not count it, and {@code shadowVerifyBounded} did not even mention it — so a
   * single divergence could not be told apart from a genuine wrong-removal. That ambiguity is what
   * condemned R7 on one uncharacterised {@code shadowDiv=1}.
   *
   * <p>Classification is FAIL-SAFE: a divergence is called benign only when the decision predicates
   * demonstrably flip between the two slots. Anything else — including an unrecognised drop reason
   * — counts as a real divergence, because under-reporting unsoundness is the dangerous direction.
   */
  private long revalShadowClockDivergences;

  /**
   * When non-null, {@link #revalidateIncremental} appends {@code shortId:reason} for every tx it
   * drops. Set only around a shadow pass, under the monitor, and cleared in a finally — production
   * passes see null and allocate nothing. Without it a divergence says only HOW MANY txs the full
   * pass dropped, never which or why, which is what made shadowDiv unactionable.
   */
  private java.util.List<String> dropRecorder;

  /**
   * Plan item (b): why the R1 no-op fast path DECLINED, counted per reason.
   *
   * <p>Why this exists: the R7 javadoc asserted "essentially every block confirms held
   * transactions, so the predicate is false by construction", and the live trace contradicted it —
   * {@code REVALIDATE(incremental) kept=10000 dropped=0} means the removal loop removed nothing,
   * i.e. {@code ids ∩ held = ∅} on those very passes. At 600 tx/s with the I6 shed churning, pool
   * residence (~17 s) is SHORTER than mining latency (~25 s), so held txs are usually shed before
   * they are mined and the topology argument cuts the other way. The reason {@code noopVerdicts}
   * froze at 8 across 31 consecutive full passes is therefore unidentified, and every fix proposed
   * for it so far has been built on a story the logs do not support. Count the branches instead.
   */
  enum R1Decline {
    DETECTOR_OFF,
    SPENT_NULL,
    NO_BASE_OR_RELAXED,
    PPARAMS_CHANGED,
    // WS54/M2: the WS43 drift the no-op fast path must not certify a held set under — see
    // pruneConfirmedFast's arm-and-decline block.
    MAJOR_DRIFTED,
    // Unreachable since "align to tip+1" (OWNER 2026-11-02): Origin judges at slot 0, so the judged
    // slot is never negative. Kept as a guard, and so the counter partition keeps its labels.
    NEGATIVE_SLOT,
    ACCOUNT_RELEVANT,
    TTL_MIN_TRIPPED,
    EXPIRY_MIN_TRIPPED,
    START_MAX_TRIPPED,
    CONFIRMED_HELD,
    WATCHED_SPENT
  }

  private final java.util.EnumMap<R1Decline, Long> r1Declines =
      new java.util.EnumMap<>(R1Decline.class);

  /**
   * Held txs the last reconciliation actually drained — the number that settles the contradiction.
   */
  private long lastConfirmedHeld;

  private void declined(R1Decline reason) {
    r1Declines.merge(reason, 1L, Long::sum);
  }

  /** Per-reason R1 decline counts, most frequent first — for the status line and for tests. */
  public synchronized String r1DeclineSummary() {
    if (r1Declines.isEmpty()) {
      return "none";
    }
    return r1Declines.entrySet().stream()
        .sorted((a, b) -> Long.compare(b.getValue(), a.getValue()))
        .map(e -> e.getKey() + ":" + e.getValue())
        .reduce((a, b) -> a + "," + b)
        .orElse("none");
  }

  /** Count for one decline reason (tests). */
  public synchronized long r1DeclineCount(R1Decline reason) {
    return r1Declines.getOrDefault(reason, 0L);
  }

  /** Held txs drained by the last reconciliation — settles the ids-intersect-held question. */
  synchronized long lastConfirmedHeldForTest() {
    return lastConfirmedHeld;
  }

  /** How many held txs carry state the fast path cannot see — the clearAccepted regression. */
  synchronized int accountRelevantHeldForTest() {
    return accountRelevantHeld;
  }

  /** Whether no held invalid_before bound survives — the clearAccepted regression. */
  synchronized boolean startBucketsEmptyForTest() {
    return startBuckets.isEmpty();
  }

  /**
   * Defect B (leios empty-forge, 2026-07-16): a bounded buffer of transactions <b>drained at the
   * volatile tip</b> — removed as "confirmed" by a block that is not yet settled (bean's own forge,
   * or an adopted peer block). A drain is destructive ({@link #remove}), and a subsequent {@link
   * #revalidate} only re-checks <em>surviving</em> entries, so a tx confirmed by a block that is
   * later <b>rolled back / abandoned</b> (the #171 equal-height self-abandon, or any reorg) would
   * be permanently stranded — neither on-chain nor held. This buffer lets {@link
   * #reAdmitDrainedAbove} restore such a tx when its confirming block is reorged away.
   * Insertion-ordered so a chained batch re-admits in arrival order; keyed by tx-id hex. Bounded by
   * {@link #MAX_DRAINED} entries and by {@link #DRAINED_HORIZON_SLOTS} of age (past that a block is
   * treated as settled — it cannot roll back — so the entry is evicted). Under the synchronized
   * monitor, like all mutable state here.
   */
  private final LinkedHashMap<String, Drained> drainedAtTip = new LinkedHashMap<>();

  /** A transaction drained at the volatile tip, with the slot of the block that confirmed it. */
  private record Drained(Tx tx, long confirmingSlot, boolean localOrigin, Long admittedSlot) {}

  /**
   * Cap on the re-admit buffer size — enough for one supported 13,888-reference Leios EB while
   * remaining an explicit memory bound. Oldest settled drains are evicted first.
   */
  static final int MAX_DRAINED = 16_384;

  /**
   * How far back (in slots) a drained tx stays eligible for re-admit. A block older than this is
   * treated as settled (beyond any realistic reorg depth), so its drained txs are evicted from the
   * buffer permanently. Generous — the buffer is also count-bounded — but finite so a long-lived
   * node does not accumulate settled drains.
   */
  private static final long DRAINED_HORIZON_SLOTS = 129_600;

  // The accept-path change signal: a monotone version + waiter gate that deliberately never
  // touches this monitor. Extracted to MempoolChangeSignal (GOD-2) — the #197 vthread-pinning
  // rationale and the monitor -> changeLock lock-order note moved with it.
  private final MempoolChangeSignal changeSignal = new MempoolChangeSignal();

  /**
   * PERF-8: the cached immutable snapshot and the {@link #contentVersion} it reflects. {@link
   * #snapshot()} is called once per TxSubmission2 {@code RequestTxIds} round per peer; on an idle
   * mempool that was a full {@code List.copyOf} every round. {@code List.copyOf} is already an
   * unmodifiable list (safe to share across callers/threads under the monitor), so caching it and
   * returning the same instance while the contents and origin eligibility are unchanged collapses
   * those repeated rounds into one copy. Keyed on {@code contentVersion} — a dedicated counter
   * bumped on every structural mutation (add, remove, drop, evict, clear) and on a relayed-to-local
   * origin upgrade, NOT on {@link #changeVersion} (which is the waiter signal) — so both halves of
   * the published snapshot pair invalidate together.
   */
  // Monotone counter bumped on every structural mutation of `accepted` (via the putAccepted/
  // removeAccepted/clearAccepted funnels) and when an existing tx becomes local-origin. It keys
  // both the tx-list and origin snapshots below; always accessed under the monitor.
  private long contentVersion;

  /**
   * Observability / adopt-throughput instrumentation
   * (lode/plan/leios-adopt-throughput-under-load.md): a monotone count of full held-set
   * revalidation passes — each an {@code O(mempool)} overlay rebuild over the live base ({@link
   * #revalidateIncremental}, {@link #rebuildWorkingOverlay}, and the full rebuild {@link
   * #revalidate(Map)}). The adopt path re-scans the mempool on every adopted block, so this counter
   * lets a deterministic perf test assert the batched prune is {@code O(chunks)} not {@code
   * O(blocks)} (Fix A) and that Fix B collapsed the redundant double rebuild. Advanced only under
   * the monitor; read via {@link #revalidationPasses()}.
   */
  private long revalidationPasses;

  /**
   * T22 (lock-free forge snapshot): the published immutable snapshot the block forge reads
   * <em>without taking the monitor</em>, and the {@link #contentVersion} it reflects.
   *
   * <p>The forge's build-read ({@code ProducerWiring.forgeableMempoolSnapshot} → {@link
   * #forgeSnapshot()}) must never block on a writer — under a tx flood the ingest (N2C {@code
   * LocalTxSubmission}) and diffusion ({@code TxSubmission2}) writers hold this monitor while doing
   * per-tx Ed25519 / phase-2 validation, and a {@code synchronized} forge read would starve behind
   * them and fail to build blocks. So the writers <em>publish</em> a fresh {@code
   * List.copyOf(accepted.values())} into {@code cachedSnapshot} (copy-on-write, under the monitor)
   * at the end of every mutating operation ({@link #refreshForgeSnapshot()}), and the forge reads
   * the {@code volatile} reference lock-free. {@code List.copyOf} is immutable, so a lock-free
   * reader always observes a consistent point-in-time view (never a torn / half-mutated map); at
   * worst it is one committed operation behind, which is exactly the intended snapshot semantics.
   * This extends the #197 pattern (a {@code volatile} version signal off the object monitor) to the
   * forge's read path.
   *
   * <p>PERF-8 (unchanged): {@link #snapshot()} (the {@code synchronized} readers — TxSubmission2
   * {@code RequestTxIds}, N2C, relay) shares the same cache, so repeated rounds on an idle mempool
   * collapse into one copy. Keyed on {@code contentVersion} — a dedicated counter bumped on
   * <em>every</em> structural mutation (add, remove, drop, evict, clear), NOT on {@link
   * #changeVersion} (which bumps only on accept to wake {@link #awaitChange} on growth) — so the
   * cache also invalidates on removes/drops/evictions. {@code volatile} because the forge reads it
   * off-monitor; every <em>write</em> is under the monitor (only monitor-holders publish), so the
   * immutable reference is safely published to the lock-free reader.
   */
  private volatile List<Tx> cachedSnapshot = List.of(); // never null (empty until first publish)

  /**
   * PERF-10: the backing array the published views share. Indices below {@code
   * cachedSnapshot.size()} are FROZEN — a published {@link PrefixList} may be read off-monitor at
   * any time, so nothing may ever write there. Appends land at {@code pendingLen} (always ≥ {@code
   * cachedSnapshot.size()}), which no published view can see, and become visible only when {@link
   * #refreshForgeSnapshot()} publishes a longer view. Growing the array leaves older views on the
   * old array, still valid.
   */
  private Tx[] publishBuf = new Tx[0];

  /** Elements written into {@link #publishBuf}, published or not. Monitor-guarded. */
  private int pendingLen;

  /**
   * False once a removal or clear has made {@link #publishBuf} no longer a prefix of the held set —
   * the next publish rebuilds. Removals cannot share a prefix; they are also rare (a drain is one
   * per adopted block, ~3/min, against tens of admits per second under a flood).
   */
  private boolean publishAppendOnly = true;

  /**
   * PERF-12: bumped whenever {@link #publishBuf} is REBUILT — i.e. whenever the published snapshot
   * re-indexes, which only a drain or clear can cause. An append leaves it alone, because an append
   * cannot move an element that is already published.
   *
   * <p>This is what lets a TxSubmission2 peer resume its announce scan from where it stopped
   * instead of re-walking the whole backlog on every insert. Under a flood that rescan was the
   * reason ingest throughput fell as the pool grew (183 tx/s at 5 s → 55 tx/s at 30 min on the
   * 2026-08-28 run): every INSERT signals every peer loop, and each loop was O(depth).
   */
  private volatile long publishGeneration;

  /**
   * PERF-13: the served view as ONE immutable object — the transactions, the indexing generation
   * they are numbered by, the content version they reflect, and their total byte size.
   *
   * <p>Reading those separately is a correctness bug, not a style problem. {@code store()} bumps
   * the change version and signals every peer loop BEFORE {@code admit}'s {@code finally}
   * republishes, so a loop woken in that window could read the new version together with the old
   * snapshot, find nothing to announce, and record the new version as fully served. A drain never
   * bumps the version — only an accept does — so on a quiet node that peer would never be told
   * about the transaction at all. That is the LF-7 / #186 silent-diffusion drop, made permanent.
   *
   * <p>Publishing them atomically makes the pairing impossible to get wrong: whatever version a
   * reader records, it belongs to the very list it just scanned.
   *
   * <p>O-GAUGE: {@code bytes} is {@link #byteSize()} as of this publish — the running total the
   * held set already maintains per admit and per eviction, carried here so an observer does not
   * have to re-derive it. Summing {@link Tx#size()} over {@code transactions} is {@code
   * O(mempool)}, which on a 42k-transaction flood is a full pass per Prometheus scrape for a number
   * the mempool is already keeping; and read on its own it could be paired with a different
   * publish's list.
   */
  public record Served(List<Tx> transactions, long generation, long version, long bytes) {}

  private volatile Served served = new Served(List.of(), 0, -1, 0);

  /** {@link VersionedIdSet#version} the published local-origin mirror reflects. */
  private long cachedLocalOriginVersion = -1;

  /**
   * PERF-10: an immutable view of the first {@code n} elements of a shared array. Sharing is what
   * makes publishing an append O(1) instead of O(mempool): the pre-fix {@code
   * List.copyOf(accepted.values())} re-copied the entire pool on every mutation, 2.91 ms at n=44k,
   * under the monitor.
   */
  private static final class PrefixList extends java.util.AbstractList<Tx>
      implements java.util.RandomAccess {
    private final Tx[] frozen;
    private final int n;

    PrefixList(Tx[] frozen, int n) {
      this.frozen = frozen;
      this.n = n;
    }

    @Override
    public Tx get(int index) {
      if (index < 0 || index >= n) {
        throw new IndexOutOfBoundsException("index " + index + " of " + n);
      }
      return frozen[index];
    }

    @Override
    public int size() {
      return n;
    }
  }

  private volatile long cachedSnapshotVersion =
      -1; // contentVersion the cache reflects (-1 => none)

  /**
   * Piece C (lode/plan/leios-adopt-throughput-under-load.md §"serve N2N TxSubmission2 from the
   * lock-free snapshot"): a lock-free mirror of {@link #localOriginIds}, published copy-on-write in
   * lockstep with {@link #cachedSnapshot} by {@link #refreshForgeSnapshot()} — same guard, same
   * writers, so the two are always mutually consistent (both reflect the exact same committed
   * mutation). Read by {@link #isLocalOriginLockFree(byte[])}, the N2N serve path's anti-spam
   * origin check ({@code MempoolTxProvider.entriesFrom}'s {@code relaxedLocalOnly} gate), so
   * serving never blocks behind — and never contends with — the adopt-path revalidate ({@code
   * MempoolPruneBlockSink.endReorgBatch} → {@link #pruneConfirmed}) holding the monitor for an
   * {@code O(mempool)} rescan under a large mempool (RCA §1.2). At most one committed mutation
   * behind {@link #isLocalOrigin(byte[])}, exactly the {@link #forgeSnapshot()} staleness contract.
   */
  private volatile Set<String> cachedLocalOriginIds = Set.of();

  // LF-7 (#186): true only while a rebuild (revalidate/setFullValidation) re-adds survivors, so
  // store() suppresses its per-tx INSERT trace (a single summary line is emitted instead). Under
  // the
  // synchronized monitor; never observed outside a rebuild.
  private boolean rebuilding;

  // Admission policy (STRICT by default) and the optional observer the admit path notifies on every
  // submission. Orthogonal to full/relaxed validation: the forge/diffuse set holds only valid txs
  // in
  // every mode; the mode/observer only decide whether a rejected tx is recorded or dropped. See
  // AdmissionMode / TxObserver.
  private AdmissionMode admissionMode = AdmissionMode.STRICT;
  private TxObserver observer = TxObserver.NONE;

  /**
   * Count changes the admit observer does not publish on its own: removals — including capacity and
   * expiry evictions, which an admit observation may follow — and re-admits. {@link
   * MempoolCountTrace#NOOP} until installed, so a trace-off mempool allocates no id list on remove,
   * evict, or re-admit.
   */
  private MempoolCountTrace countTrace = MempoolCountTrace.NOOP;

  // H-06 owner-gated strict-wire posture. The live gate is deliberately default-off; the setter
  // is the explicit construction/test seam used before any future owner-authorised flip.
  private volatile boolean strictWireEnforce = StrictWireValidation.enforcementConfigured();

  // ADR-05/06/07 posture, mirrored on every validator this mempool constructs (admission AND
  // forge: the forge-subset re-check and phase-2 evaluation both thread this same field — see
  // evaluatePhase2/Phase2Job below). L-DISJ-ENABLE (WS65, 2026-10-01, owner decision): default-on
  // (a kill-switch, -Dcardano.bean.script-plan.enforce=false reverts to the pre-flip opt-in-off
  // shape) now that a count-mode replay over real preview (5,668 txs) and preprod (94,040 txs)
  // found zero divergences. E2 (owner ruling 2026-10-14): the same property is the kill-switch of
  // the node's enforcing block validator too (BlockValidator.scriptPlanEnforce, default-on), which
  // raises the plan on the LedgerValidator of each leg it judges. A LedgerValidator nobody raises
  // keeps its own field, ScriptPurposePlan.enforcementConfigured() (the dedicated un-raised opt-in
  // ScriptPurposePlan.ENFORCE_UNRAISED_PROPERTY, P1), and only counts — see ScriptPurposePlan's
  // class javadoc.
  private boolean scriptPlanEnforce = defaultScriptPlanEnforceAtAdmission();

  // Post-quantum gate (CIP-0206): forwarded to every validator this pool builds and consulted
  // directly on the relaxed (witness-only) admission branch, where the Ed25519-only check would
  // refuse every PQ-signed tx on a PQ network. Disabled by default — classical admission is
  // byte-identical until the composition root installs the genesis pqCrypto config.
  private volatile PqConfig pqConfig = PqConfig.disabled();

  /**
   * {@link #scriptPlanEnforce}'s default: the shared kill-switch {@link
   * ScriptPurposePlan#killSwitchEnabled()} — true unless explicitly set to {@code false} — so
   * admission/forge and the enforcing block validator can never drift apart again (P1).
   */
  private static boolean defaultScriptPlanEnforceAtAdmission() {
    return ScriptPurposePlan.killSwitchEnabled();
  }

  // ADR-04 owner-gated posture, mirrored on every validator this mempool constructs.
  private volatile boolean bootstrapWitnessEnforce = false;

  /**
   * The base UTxO the working overlay is layered over (POOL-1/POOL-4). In a full node this is the
   * <em>live</em> view kept current by followed blocks, so re-wrapping it on {@link #revalidate()}
   * both picks up on-chain changes and rebuilds the working overlay from scratch — bounding it to
   * the current mempool rather than letting it grow with every tx ever admitted.
   */
  private Map<Transaction.Input, UtxoEntry> validationBase;

  /**
   * The tip slot, advanced by the follow loop on each adopted block; -1 at Origin (the empty chain,
   * {@link #ORIGIN}) and before the boot seeds the tip. The slot every slot-judged rule uses is
   * derived from it by {@link #tickedSlot} (upstream: the successor of the tip).
   */
  private long currentSlot = -1;

  /**
   * TX-4 test seam, no production caller (OWNER 2026-11-02, "align to tip+1"). cardano-node's
   * mempool does NOT read the wall clock: it judges every transaction against its tip's ledger
   * state ticked to the successor slot ({@link #tickedSlot}). When a source is wired anyway the
   * effective slot is {@code max(tickedSlot, wallClock)}, and the E44 prompt expiry eviction
   * ({@link #evictExpiredLocked}) runs; with none wired (every boot) that eviction is inert and an
   * expired transaction leaves at the next adopted block, as upstream.
   */
  private java.util.function.LongSupplier wallClockSlot;

  /**
   * Whether the live chain tip is in the <b>Dijkstra</b> era — a predicate the admit path consults
   * to normalize a submitted Conway 4-element transaction ({@code [body, wits, is_valid, aux]},
   * what the vendored Conway {@code cardano-cli build-raw} emits) to the native Dijkstra 3-element
   * shape ({@code [body, wits, aux]}, the top-level {@code is_valid} dropped) before it is stored.
   * Storing the native shape is what makes every downstream path consistent — N2N diffusion ({@code
   * MempoolTxProvider}), the N2C tx-monitor, and the forge all serve/embed the one stored form the
   * network (and bean's own {@code DijkstraTx.decodeTransaction}, which rejects a 4-element array)
   * accepts. Wired once from the follow loop / chain store as a supplier so it tracks the tip
   * across the Conway→Dijkstra fork, exactly as the N2N diffusion era arm does ({@code () ->
   * currentEraIndex(chainDb)}). Defaults to a constant {@code false}: with no wiring (relaxed
   * tests, a Conway-only chain pre-fork) the admit path stores the submitted bytes verbatim — the
   * unchanged, byte-preserving behaviour.
   */
  private volatile java.util.function.BooleanSupplier dijkstraTip = () -> false;

  // M-03: a dirty σ fold must not authorize stateful admission. The follow is deliberately not
  // gated; a clean deterministic refold/restart supplies a fresh true predicate.
  private volatile java.util.function.BooleanSupplier sigmaDependentStateReady = () -> true;

  /** A full-validation mempool over the current tip UTxO. */
  public Mempool(
      Map<Transaction.Input, UtxoEntry> tipUtxo,
      ProtocolParams pparams,
      int networkId,
      long maxBytes) {
    this.pparams = pparams;
    this.networkId = networkId;
    this.maxBytes = maxBytes;
    this.fullValidation = true;
    setTip(tipUtxo);
    updateForgeSafe(); // T22: publish the lock-free forge-safety gate
  }

  private Mempool(long maxBytes) {
    this.pparams = null;
    this.networkId = -1;
    this.maxBytes = maxBytes;
    this.fullValidation = false;
    updateForgeSafe(); // T22: relaxed => not forge-safe
  }

  /**
   * A relaxed mempool that admits any transaction that decodes and whose vkey witnesses are valid
   * signatures — for a node with no ledger state loaded (e.g. a forge/devnet node), so a local
   * client can still get its transactions accepted and diffused. Producer forge paths must treat
   * this mode as not forge-safe.
   */
  public static Mempool witnessesValid(long maxBytes) {
    return new Mempool(maxBytes);
  }

  /**
   * Whether admission is backed by a live UTxO and protocol parameters, making contents forge-safe.
   *
   * <p>T22: a lock-free {@code volatile} read of {@link #forgeSafe}, not a {@code synchronized} one
   * — the forge's build-read consults this immediately before the lock-free {@link
   * #forgeSnapshot()} and must not block behind a validating writer holding the monitor. The value
   * is the same {@code (fullValidation && pparams != null)} predicate, republished under the
   * monitor on every change (see {@link #updateForgeSafe()}); a lock-free read is at worst one
   * committed transition stale, which only ever costs the forge a single empty tick.
   */
  public boolean isFullValidationEnabled() {
    return forgeSafe;
  }

  /**
   * T22: republish the lock-free {@link #forgeSafe} gate from the current {@code fullValidation} /
   * {@code pparams} state. Called under the monitor wherever either changes (construction, {@link
   * #setFullValidation}, {@link #setProtocolParams}), so the {@code volatile} the forge reads
   * always reflects the last committed validation posture.
   */
  private void updateForgeSafe() {
    this.forgeSafe = fullValidation && pparams != null;
  }

  /**
   * WS76 F5: the admission posture a forge-time re-judge ({@link #forgeSnapshotUnder}) copies onto
   * its scratch mempool. These fields are guarded by this monitor; the forge must not take it
   * (T22), so they are published here, under it, with the forge sources and by each setter.
   */
  private record ForgePosture(
      SlotTime slotTime,
      boolean phase2Enforce,
      boolean scriptPlanEnforce,
      boolean scriptIntegrityEnforce,
      boolean bootstrapWitnessEnforce) {}

  private volatile ForgePosture forgePosture;

  private void publishForgePosture() {
    this.forgePosture =
        new ForgePosture(
            slotTime,
            phase2Enforce,
            scriptPlanEnforce,
            scriptIntegrityEnforce,
            bootstrapWitnessEnforce);
  }

  /**
   * Publish one coherent lock-free configuration for the final forge-subset recheck. Called under
   * the monitor at every point the held set is (re)judged — so {@code effectiveProtocolMajor()}
   * read right here, right now, IS the major that judging just happened (or is about to happen)
   * under; see {@link #majorDriftedSinceLastJudged()} and the field doc on {@link
   * ForgeValidationSources}.
   */
  private void updateForgeValidationSources() {
    publishForgePosture();
    forgeSourcesGeneration++; // monitor-guarded writer; volatile for the lock-free forge reader
    this.forgeValidationSources =
        new ForgeValidationSources(
            validationBase,
            pparams,
            certStateSource,
            certStateRequired,
            govStateSource,
            govStateRequired,
            networkId,
            effectiveProtocolMajor(),
            hardForkBaseSource,
            enactedGovViewSource);
  }

  /**
   * Upgrade from relaxed (witness-only) to full Conway phase-1 validation against the given tip
   * UTxO and protocol parameters. Existing admitted transactions are re-validated; any that now
   * fail are dropped.
   */
  public void setFullValidation(
      Map<Transaction.Input, UtxoEntry> tipUtxo, ProtocolParams pparams, int networkId) {
    setFullValidation(tipUtxo, pparams, networkId, null);
  }

  /**
   * As above, with the network {@link SlotTime} so phase-2 builds {@code txInfoValidRange} in POSIX
   * time (the ledger's unit). Without it, time-checking validators see raw slots and falsely fail,
   * so the mempool would wrongly reject valid time-locked txs.
   */
  public void setFullValidation(
      Map<Transaction.Input, UtxoEntry> tipUtxo,
      ProtocolParams pparams,
      int networkId,
      SlotTime slotTime) {
    // M-GOD2-RESIDUE: evaluate the held Plutus transactions against the new posture off the
    // monitor; the upgrade below reuses each verdict whose capture still describes its state.
    List<Phase2Job> jobs;
    int ticket = 0;
    boolean started = false;
    boolean published = false;
    try {
      synchronized (this) {
        ticket = beginFullRebuildPass();
        started = true;
        jobs = capturePass(tipUtxo, pparams, slotTime, List.of(), List.copyOf(accepted.values()));
      }
      awaitOffMonitorPause();
      Map<String, Phase2Verdict> verdicts = evaluateOffMonitor(jobs);
      synchronized (this) {
        precomputedPhase2.putAll(verdicts);
        try {
          upgradeToFullValidation(tipUtxo, pparams, networkId, slotTime);
          published = true;
        } finally {
          precomputedPhase2.clear();
        }
      }
    } finally {
      if (started) {
        synchronized (this) {
          endFullRebuildPass(ticket, published);
        }
      }
    }
  }

  /** {@link #setFullValidation(Map, ProtocolParams, int, SlotTime)}'s body, under the monitor. */
  private void upgradeToFullValidation(
      Map<Transaction.Input, UtxoEntry> tipUtxo,
      ProtocolParams pparams,
      int networkId,
      SlotTime slotTime) {
    try {
      upgradeToFullValidationNow(tipUtxo, pparams, networkId, slotTime);
    } catch (RuntimeException failed) {
      if (forgeRebuildPending) {
        pparamsChangedSinceRebuild = true;
      }
      noteRebuildFailure(failed);
      throw failed;
    }
  }

  private void upgradeToFullValidationNow(
      Map<Transaction.Input, UtxoEntry> tipUtxo,
      ProtocolParams pparams,
      int networkId,
      SlotTime slotTime) {
    this.pparams = pparams;
    this.networkId = networkId;
    this.slotTime = slotTime;
    invalidateForgeFacts(); // a new base
    this.validationBase = tipUtxo;
    // Full rebuild (re-checks every rule below), so the PERF-8 incremental fast path is safe again.
    this.pparamsChangedSinceRebuild = false;
    // Layer a heap overlay over the tip UTxO instead of copying it (the validator mutates the
    // overlay; the base is never written). The base may be an off-heap, decode-on-demand view of
    // the snapshot UTxO, so the resident set does not scale with the UTxO size.
    this.working = new OverlayUtxoMap(tipUtxo);
    this.validator = newValidator(working, pparams);
    // Block-level diff recording is not needed — individual transactions are each
    // validated via applyTransaction (which doesn't use beginBlock/endBlock).
    this.fullValidation = true;
    updateForgeSafe(); // T22: republish the lock-free forge-safety gate under the new posture
    updateForgeValidationSources();
    List<Tx> previous = List.copyOf(accepted.values());
    Set<String> priorLocal = Set.copyOf(localOriginIds); // LF-7 (#186): survive the upgrade
    // ZD128: keep the first-admission slots across the upgrade, as revalidate(Map) does, so the
    // #135 TTL does not restart for every survivor.
    Map<String, Long> priorSlots = Map.copyOf(admittedAtSlot);
    clearAccepted();
    localOriginIds.clear();
    diffusedIds.clear(); // conservative: a rebuild resets diffusion status (tier 2 -> tier 3 only)
    clearAdmittedStamps();
    bytes = 0;
    rebuilding = true;
    int kept = 0;
    // #204: this upgrade re-validates every held tx, so it is a pass and needs the one-instant
    // overlay (see beginAccountsPass) exactly like the rebuild in revalidate(Map). Nothing to
    // replay: every survivor is re-validated below, so each one's effects are folded in as it is
    // accepted — and a survivor that drops contributes none, which cascades onto anything that
    // depended on its drain or registration.
    beginAccountsPass(List.of(), previous);
    boolean traceCounts = countTraceLive();
    ArrayList<byte[]> traced = null;
    try {
      for (Tx tx : previous) {
        String idHex = HEX.formatHex(tx.transaction().txId());
        if (readd(tx, priorLocal.contains(idHex))) {
          kept++;
        } else if (traceCounts && !accepted.containsKey(idHex)) {
          traced = noteCount(traced, tx);
        }
      }
    } finally {
      rebuilding = false;
      endAccountsPass();
    }
    // readd() -> store() re-stamped each survivor at `now`; restore the original first admission.
    for (Tx tx : previous) {
      String idHex = HEX.formatHex(tx.transaction().txId());
      Long orig = priorSlots.get(idHex);
      if (orig != null && admittedAtSlot.containsKey(idHex)) {
        stampAdmitted(idHex, orig);
      }
    }
    refreshForgeSnapshot(); // T22: publish the rebuilt held set to the lock-free forge reader
    // The forge gate is opened by endFullRebuildPass, and only by the last owed pass.
    if (TRACE && !previous.isEmpty()) {
      trace(
          "setFullValidation: re-validated "
              + previous.size()
              + " held tx(s) under full Conway phase-1 — kept="
              + kept
              + " dropped="
              + (previous.size() - kept)
              + " size→"
              + accepted.size());
    }
    // Net drops only. Survivors were cleared and stored again; store does not admit-observe, and
    // a zero intermediate would publish the wrong count.
    fireRemoved(traced);
  }

  /**
   * Refresh the protocol parameters when governance enacts a {@code ParameterChange} — so mempool
   * admission tracks the network's current pparams (e.g. {@code govActionDeposit}, min-fee, size
   * limits) rather than the snapshot's frozen values. Rebuilds the validator over the current
   * working view with the new pparams (the {@link LedgerValidator} holds pparams as a final field).
   * A no-op before full validation is wired (relaxed mode / tests).
   *
   * <p>The parameter change withholds the forge, then {@link #revalidate()} runs <em>before this
   * returns</em> and outside the monitor. Leaving the withhold armed until the next adopted block
   * made a producer forge empty for that whole gap.
   */
  public void setProtocolParams(ProtocolParams updated) {
    this.latestEnactedParams = updated;
    recomputeCapacity(); // w45a: the capacity follows the parameters, relaxed or not
    synchronized (this) {
      if (!fullValidation) {
        return;
      }
      // Arm before any lock-free-visible parameter write. Publishing the new sources first let a
      // forge read pair them with the pre-rebuild snapshot (WS23).
      this.pparamsChangedSinceRebuild = true;
      armForgeRebuildPending();
      awaitBeforeForgeSourcesPublish();
      // New parameters cost scripts differently: drop cached Phase-2 verdicts, but only when the
      // value actually changed (a re-enactment of identical parameters keeps the warm cache; the
      // key's value comparison would miss a drift anyway).
      if (!Objects.equals(this.pparams, updated)) {
        phase2Reuse.clear();
      }
      this.pparams = updated;
      updateForgeSafe(); // T22: pparams -> null would drop forge-safety; keep the gate in step
      // The validator is admission state, not the lock-free forge view. Sources stay on the
      // previous parameters until releaseForgeRebuildPending.
      this.validator = newValidator(working, updated);
    }
    revalidate();
  }

  /**
   * WS51 L5: atomically update the enacted protocol parameters and major together at a hard-fork
   * enact boundary — arm once, publish both under the SAME monitor section, rebuild once. {@link
   * #setProtocolParams} followed by {@link #setProtocolMajor} (what both {@code GovernanceBoot}
   * enact sinks did) each arm/rebuild/publish independently: the first call's rebuild re-opens the
   * forge with the NEW pparams paired with the OLD major before the second call even runs — a
   * window {@link #forgeValidationState()} can hand a concurrent forge read — and the boundary pays
   * two full O(pool) rebuilds instead of one. Before full validation is wired (relaxed mode /
   * tests), retain the enacted parameters and major without rebuilding.
   */
  public void setProtocolParamsAndMajor(ProtocolParams updated, int enactedMajor) {
    this.latestEnactedParams = updated;
    recomputeCapacity(); // w45a: the capacity follows the parameters, relaxed or not
    synchronized (this) {
      if (!fullValidation) {
        this.protocolMajor = enactedMajor;
        return;
      }
      // Item 4: semantic no-op guard. A re-enactment that changes neither the parameters
      // (record equality covers every field, cost model and presence flag — never reference
      // identity) nor the effective major must not arm a rebuild or revalidate, and must not
      // clear an already-owed one.
      int before = effectiveProtocolMajor();
      int after = dijkstraTip.getAsBoolean() ? DIJKSTRA_PROTOCOL_MAJOR : enactedMajor;
      boolean paramsPresenceEqual = (this.pparams == null) == (updated == null);
      if (paramsPresenceEqual && Objects.equals(this.pparams, updated) && after == before) {
        // Dijkstra pins the effective major, but must not discard the enacted value.
        this.protocolMajor = enactedMajor;
        return;
      }
      // Arm before any lock-free-visible parameter write — same reasoning as setProtocolParams
      // and setProtocolMajor individually, now covering both writes with one arm.
      this.pparamsChangedSinceRebuild = true;
      armForgeRebuildPending();
      awaitBeforeForgeSourcesPublish();
      // Past the semantic no-op guard above, the parameters and/or the major change: cached
      // Phase-2 verdicts belong to the old posture (the key's value comparison would miss them
      // anyway).
      phase2Reuse.clear();
      this.pparams = updated;
      // Set the major BEFORE building the validator: newValidator reads effectiveProtocolMajor(),
      // so the rebuilt validator — and the rebuild this triggers below — sees pparams and major
      // from the SAME instant, never the old-major/new-pparams pair the two-setter sequence could
      // publish for one whole rebuild's worth of time.
      this.protocolMajor = enactedMajor;
      updateForgeSafe(); // T22: pparams -> null would drop forge-safety; keep the gate in step
      this.validator = newValidator(working, updated);
    }
    revalidate(); // off the monitor; ONE rebuild publishes both values together
  }

  /**
   * Bumped on every arm. A pass snapshotted at an older value must not publish or open the forge.
   */
  private int forgeRebuildOwed;

  /** Full-rebuild passes that have left the monitor and not yet finished their commit. */
  private int forgeRebuildsInFlight;

  /** Highest owed value whose rebuild actually published. 0 before the first. */
  private int forgeRebuildCommitted;

  /** The published forge view is stale until the next full rebuild commits. Under the monitor. */
  private void armForgeRebuildPending() {
    forgeRebuildPending = true;
    forgeRebuildOwed++;
    if ((forgeViewEpoch & 1L) == 0L) {
      forgeViewEpoch++;
    }
  }

  /** Caller holds the monitor. Counts this pass until {@link #endFullRebuildPass}. */
  private int beginFullRebuildPass() {
    forgeRebuildsInFlight++;
    return forgeRebuildOwed;
  }

  /**
   * Caller holds the monitor. Opens the forge only when every in-flight pass has finished and the
   * newest owed rebuild is the one that published. An earlier finisher leaves the gate armed.
   */
  private void endFullRebuildPass(int ticket, boolean published) {
    if (forgeRebuildsInFlight > 0) {
      forgeRebuildsInFlight--;
    }
    if (published && ticket == forgeRebuildOwed) {
      forgeRebuildCommitted = ticket;
    }
    if (forgeRebuildsInFlight == 0 && forgeRebuildCommitted == forgeRebuildOwed) {
      pparamsChangedSinceRebuild = false;
      releaseForgeRebuildPending();
    } else if (forgeRebuildPending) {
      pparamsChangedSinceRebuild = true;
    }
  }

  /**
   * The rebuilt snapshot is already published. Release the forge. Under the monitor, and only after
   * {@link #refreshForgeSnapshot()}: the {@code forgeRebuildPending = false} write follows that
   * snapshot write, so a reader that observes a clear gate also observes the rebuilt view.
   */
  private void releaseForgeRebuildPending() {
    if (!forgeRebuildPending && (forgeViewEpoch & 1L) == 0L) {
      return;
    }
    // refreshForgeSnapshot has already published the rebuilt held set. Publish the parameters that
    // rebuild judged under before the withhold clears, so a reader that sees an open gate also
    // sees those sources and not the pre-rebuild pair.
    updateForgeValidationSources();
    if ((forgeViewEpoch & 1L) == 1L) {
      forgeViewEpoch++;
    }
    forgeRebuildPending = false;
  }

  /**
   * Epoch of the lock-free forge view. Even: {@link #forgeSnapshot()} was validated under the
   * current parameters. Odd: a full rebuild is owed and the snapshot is withheld. Bumps when a
   * rebuild is armed and again when it commits.
   */
  public long forgeViewEpoch() {
    return forgeViewEpoch;
  }

  /** Bumped whenever the forge validation sources are republished (pre-built bodies key on it). */
  private volatile long forgeSourcesGeneration;

  /** Generation of the forge validation sources; moves on any re-judgement of the held set. */
  public long forgeSourcesGeneration() {
    return forgeSourcesGeneration;
  }

  /** True while the lock-free forge view is withheld for a full rebuild. */
  public boolean forgeRebuildPending() {
    return forgeRebuildPending;
  }

  /** Failures of {@link #rebuild} / {@link #upgradeToFullValidation} that left the gate armed. */
  private long rebuildFailures;

  /**
   * Test seam: the next rebuild throws {@code fault} after it has cleared the incremental-path flag
   * and before it publishes. One shot. The forge stays withheld.
   */
  void failNextRebuild(RuntimeException fault) {
    synchronized (this) {
      this.rebuildFault = Objects.requireNonNull(fault, "fault");
    }
  }

  private RuntimeException rebuildFault;

  /**
   * Test seam (HC6): the next incremental revalidation throws {@code fault} once it has kept {@code
   * afterKept} held transactions. One shot.
   */
  void failNextIncrementalRevalidation(int afterKept, RuntimeException fault) {
    synchronized (this) {
      this.incrementalFaultAfterKept = afterKept;
      this.incrementalFault = Objects.requireNonNull(fault, "fault");
    }
  }

  private RuntimeException incrementalFault;
  private int incrementalFaultAfterKept;

  /** How many rebuilds have thrown since this mempool was constructed. */
  synchronized long rebuildFailureCount() {
    return rebuildFailures;
  }

  /**
   * Test seam: the next full-rebuild pass counts down {@code arrived} and waits for {@code go} off
   * the monitor, before phase-2. One shot. The caller must not hold this monitor.
   */
  void pauseNextOffMonitorPass(
      java.util.concurrent.CountDownLatch arrived, java.util.concurrent.CountDownLatch go) {
    synchronized (this) {
      this.offMonitorArrived = Objects.requireNonNull(arrived, "arrived");
      this.offMonitorGo = Objects.requireNonNull(go, "go");
    }
  }

  /**
   * Test seam: the next {@link #setProtocolParams} pauses after the withhold is armed and before
   * the new parameters are written. One shot. The caller must not take this monitor while the pause
   * is held; lock-free forge reads are the point.
   */
  void pauseBeforeForgeSourcesPublish(
      java.util.concurrent.CountDownLatch arrived, java.util.concurrent.CountDownLatch go) {
    synchronized (this) {
      this.sourcesPauseArrived = Objects.requireNonNull(arrived, "arrived");
      this.sourcesPauseGo = Objects.requireNonNull(go, "go");
    }
  }

  private java.util.concurrent.CountDownLatch sourcesPauseArrived;
  private java.util.concurrent.CountDownLatch sourcesPauseGo;

  /** Caller holds the monitor. One-shot. */
  private void awaitBeforeForgeSourcesPublish() {
    java.util.concurrent.CountDownLatch arrived = sourcesPauseArrived;
    java.util.concurrent.CountDownLatch go = sourcesPauseGo;
    sourcesPauseArrived = null;
    sourcesPauseGo = null;
    if (arrived == null) {
      return;
    }
    arrived.countDown();
    try {
      go.await();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("forge-sources pause interrupted", interrupted);
    }
  }

  private java.util.concurrent.CountDownLatch offMonitorArrived;
  private java.util.concurrent.CountDownLatch offMonitorGo;

  private void awaitOffMonitorPause() {
    java.util.concurrent.CountDownLatch arrived;
    java.util.concurrent.CountDownLatch go;
    synchronized (this) {
      arrived = offMonitorArrived;
      go = offMonitorGo;
      offMonitorArrived = null;
      offMonitorGo = null;
    }
    if (arrived == null) {
      return;
    }
    arrived.countDown();
    try {
      go.await();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("off-monitor rebuild pause interrupted", interrupted);
    }
  }

  /**
   * A rebuild threw before it published. The withhold stays (a stale tx must not be packed). The
   * full-rebuild flag stays set so the next adopt retries instead of taking the incremental path
   * and leaving the gate armed forever. Logged on powers-of-two counts so a stuck producer is loud
   * without a line per block.
   */
  private void noteRebuildFailure(RuntimeException failed) {
    rebuildFailures++;
    if (Long.bitCount(rebuildFailures) == 1) {
      LOG.log(
          System.Logger.Level.ERROR,
          "mempool rebuild failed ("
              + rebuildFailures
              + "); the forge stays withheld until a later rebuild commits",
          failed);
    }
  }

  /** The current admission mode ({@link AdmissionMode#STRICT} by default). */
  public synchronized AdmissionMode admissionMode() {
    return admissionMode;
  }

  /**
   * Set the admission mode. {@link AdmissionMode#STRICT} (the default) is the only stance a
   * forging/relaying node should run; {@link AdmissionMode#LENIENT} is the substrate for a passive
   * observer. Neither admits an invalid transaction to the forge/diffuse set.
   */
  public synchronized void setAdmissionMode(AdmissionMode mode) {
    this.admissionMode = Objects.requireNonNull(mode, "mode");
  }

  /** Enable or disable the owner-gated strict raw-wire admission checks (default: disabled). */
  public synchronized void setStrictWireEnforce(boolean enforce) {
    this.strictWireEnforce = enforce;
  }

  /** Install the network's post-quantum gate ({@code null} reads as disabled). */
  public synchronized void setPqConfig(PqConfig pqConfig) {
    this.pqConfig = pqConfig == null ? PqConfig.disabled() : pqConfig;
    if (validator != null) {
      validator.setPqConfig(this.pqConfig);
    }
  }

  /** Enable or disable authoritative script-purpose admission checks (default: disabled). */
  public synchronized void setScriptPlanEnforce(boolean enforce) {
    this.scriptPlanEnforce = enforce;
    if (validator != null) {
      validator.setScriptPlanEnforce(enforce);
    }
    publishForgePosture(); // WS76 F5
  }

  /** Enable or disable authoritative Byron/bootstrap witness checks (default: disabled). */
  public synchronized void setBootstrapWitnessEnforce(boolean enforce) {
    this.bootstrapWitnessEnforce = enforce;
    if (validator != null) {
      validator.setBootstrapWitnessEnforce(enforce);
    }
    publishForgePosture(); // WS76 F5
  }

  /**
   * Wire the live reward-account state (#204) used to enforce the withdrawal drain rule at
   * admission and on every revalidation pass. A node that admits withdrawal-bearing transactions
   * <b>must</b> call this: without it {@link LedgerValidator} fails closed and refuses them, so the
   * failure mode of forgetting is a refusal, never an unchecked admission.
   */
  public synchronized void setRewardAccounts(RewardAccountView rewardAccounts) {
    this.rewardAccounts = rewardAccounts;
    // Push it into the validator that already exists. The constructor builds one before the node
    // gets a chance to wire this, and only a later rebuild would route through newValidator() — so
    // without this, every withdrawal-bearing tx submitted between wiring and the first rebuild is
    // refused by the fail-closed guard, with a view actually available (#204).
    if (validator != null) {
      validator.setRewardAccounts(rewardAccounts);
    }
  }

  /** Wire the live certificate state used by pool-registration value conservation. */
  public synchronized void setCertStateSource(CertStateSource certStateSource) {
    this.certStateSource = certStateSource;
    updateForgeValidationSources();
  }

  /** Arm fail-closed certificate validation after wiring, then re-check every held transaction. */
  public void requireCertState() {
    boolean owed;
    synchronized (this) {
      owed = fullValidation;
      if (owed) {
        // Arm before the lock-free sources learn that certificate checks are required (WS23).
        pparamsChangedSinceRebuild = true;
        armForgeRebuildPending();
      }
      this.certStateRequired = true;
      if (validator != null) {
        validator.requireCertState();
      }
      if (!owed) {
        updateForgeValidationSources();
      }
    }
    if (owed) {
      revalidate(); // off the monitor, same shape as setProtocolParams
    }
  }

  /** Wire the immutable parent governance snapshot used by admission and rebuild passes. */
  public synchronized void setGovStateSource(Supplier<GovState> govStateSource) {
    this.govStateSource = govStateSource;
    updateForgeValidationSources();
  }

  /**
   * Q10: wire the enacted protocol version and hard-fork root that the GOV successor test of a
   * {@code HardForkInitiation} needs (see {@link LedgerValidator.HardForkBase}); the block path
   * reads the same source. The supplier is called under this monitor and must not block on a lock
   * whose holder calls into this mempool. Null, or a null answer, is "unknown": a {@code
   * HardForkInitiation} the test cannot judge without it is refused, not admitted (G1).
   */
  public synchronized void setHardForkBaseSource(
      Supplier<LedgerValidator.HardForkBase> hardForkBaseSource) {
    this.hardForkBaseSource = hardForkBaseSource;
    updateForgeValidationSources();
  }

  /**
   * NDC-3/NDC-4: wire the enacted roots and constitution guardrails the GOV prev-action and
   * guardrails rules are judged against (see {@link LedgerValidator.EnactedGovView}); the block
   * path reads the same source. The supplier is called under this monitor and must not block on a
   * lock whose holder calls into this mempool. Null, or a null answer, leaves those rules judging
   * only what no root can change.
   */
  public synchronized void setEnactedGovViewSource(
      Supplier<LedgerValidator.EnactedGovView> enactedGovViewSource) {
    this.enactedGovViewSource = enactedGovViewSource;
    updateForgeValidationSources();
  }

  /** Wire the live σ-fold quarantine predicate; null restores the standalone/test default. */
  public synchronized void setSigmaDependentStateReady(
      java.util.function.BooleanSupplier stateReady) {
    this.sigmaDependentStateReady = stateReady == null ? () -> true : stateReady;
  }

  /** Arm fail-closed governance validation after the production source has been wired. */
  public void requireGovState() {
    boolean owed;
    synchronized (this) {
      owed = fullValidation;
      if (owed) {
        // Arm before the lock-free sources learn that governance checks are required (WS23).
        pparamsChangedSinceRebuild = true;
        armForgeRebuildPending();
      }
      this.govStateRequired = true;
      if (validator != null) {
        validator.requireGovState();
      }
      if (!owed) {
        updateForgeValidationSources();
      }
    }
    if (owed) {
      revalidate(); // off the monitor, same shape as setProtocolParams
    }
  }

  /**
   * WS76 F5 — bean's {@code getSnapshotFor}: the held transactions, in held order, that this
   * mempool's own admission rules accept at {@code slot} under {@code params} and protocol {@code
   * major} — the ledger ticked to the forging slot — against the forge view's base. Upstream the
   * forge ticks the ledger to its slot ({@code applyChainTick}) and re-applies every held
   * transaction against it before packing, without changing the mempool (ouroboros-consensus {@code
   * release-ouroboros-consensus-4.2.0.0}, {@code Ouroboros/Consensus/NodeKernel.hs:675-707}, {@code
   * Mempool/API.hs:184-198}, {@code Mempool/Query.hs:29-50}, {@code
   * Mempool/Impl/Common.hs:470-478}). Here the same rebuild pass the mempool runs on a parameter
   * change ({@link #readd}) runs on a scratch mempool built from the published forge sources and
   * posture, so neither this mempool's state nor its monitor is touched (T22). Every transaction is
   * re-decoded at {@code major} and re-judged in full, phase-2 included.
   *
   * @return the re-judged transactions, or {@code null} when no full-validation forge view is
   *     published (a relaxed mempool, or a rebuild owed) — the caller must not sign a body then
   */
  public List<Tx> forgeSnapshotUnder(long slot, ProtocolParams params, int major) {
    if (!forgeSafe || forgeRebuildPending) {
      return null;
    }
    ForgeValidationSources sources = forgeValidationSources;
    ForgePosture posture = forgePosture;
    List<Tx> held = forgeSnapshot();
    if (sources == null || posture == null || sources.base() == null || params == null) {
      return null;
    }
    Mempool scratch = new Mempool(sources.base(), params, sources.networkId(), Long.MAX_VALUE);
    return scratch.rejudgeAt(this, sources, posture, slot, major, held);
  }

  /** {@link #forgeSnapshotUnder}'s pass, on the scratch mempool (its own, uncontended monitor). */
  private synchronized List<Tx> rejudgeAt(
      Mempool live,
      ForgeValidationSources sources,
      ForgePosture posture,
      long slot,
      int major,
      List<Tx> held) {
    slotTime = posture.slotTime();
    phase2Enforce = posture.phase2Enforce();
    scriptPlanEnforce = posture.scriptPlanEnforce();
    scriptIntegrityEnforce = posture.scriptIntegrityEnforce();
    bootstrapWitnessEnforce = posture.bootstrapWitnessEnforce();
    rewardAccounts = live.rewardAccounts;
    drepDelegations = live.drepDelegations;
    drepDelegatorIndex = live.drepDelegatorIndex;
    treasury = live.treasury;
    poolVrfKeyHashSource = live.poolVrfKeyHashSource;
    poolBlsKeyHashSource = live.poolBlsKeyHashSource;
    epochOfSlot = live.epochOfSlot;
    certStateSource = sources.certState();
    certStateRequired = sources.certStateRequired();
    govStateSource = sources.govState();
    govStateRequired = sources.govStateRequired();
    hardForkBaseSource = sources.hardForkBase(); // G1: of another major => HFI held, not packed
    enactedGovViewSource = sources.enactedGovView();
    protocolMajor = major;
    // WB-11 / Astra-B1: the scratch re-judges under the live birth-era floor, not 0. Without this
    // copy a Conway-born chain at major 8 re-decodes held Conway-shaped txs as Babbage (dropping
    // tag-258 sets and Conway certificates) and judges the era-indexed rules as Babbage — the
    // same floor miss as R2, on the forge-subset judge. A volatile read, lock-free like every
    // other live field read here (T22); the floor is armed once at boot.
    decodeFloorMajor = live.decodeFloorMajor;
    // The Dijkstra era is exactly protocol 12, and a Dijkstra block carries Dijkstra-shaped txs.
    dijkstraTip = major >= DIJKSTRA_PROTOCOL_MAJOR ? () -> true : () -> false;
    currentSlot = slot;
    forgeSlotKnown = true; // NDC-B6: expiry is judged at this very slot, not at its successor
    wallClockSlot = null; // judged at the forging slot, not the wall clock
    setTip(sources.base()); // rebuild the validator under the copied posture
    beginAccountsPass(List.of(), held);
    rebuilding = true;
    try {
      for (Tx tx : held) {
        readd(tx, false);
      }
    } finally {
      rebuilding = false;
      endAccountsPass();
    }
    return List.copyOf(accepted.values());
  }

  /**
   * The wired reward-account view, read <b>lock-free</b>. The forge's pre-signing drain recheck
   * ({@link #retainForgeable}) needs it, and the forge build-read must never take this monitor (T22
   * — see {@link #forgeSnapshot()}); the field is {@code volatile} and written once during wiring,
   * so this read is safe without it. Null until wired.
   */
  public RewardAccountView rewardAccountsView() {
    return rewardAccounts;
  }

  /**
   * Resolve one parent-state snapshot for the lock-free final forge-subset recheck. A null supplied
   * state is preserved so an armed validator fails closed for only the transactions that need it.
   *
   * <p>WS43: the reported major comes from {@code sources.protocolMajor()} — the major {@link
   * #updateForgeValidationSources()} froze at the last (re)judgement — never a fresh {@link
   * #effectiveProtocolMajor()} read. {@code effectiveProtocolMajor()} can move on its own, with no
   * call into this class at all, whenever a {@link #setDijkstraTip} supplier's return value changes
   * as the followed chain tip crosses the Conway→Dijkstra fork. Reading it live here would let a
   * reader pair the NEW major with a held set/forge snapshot still validated under the OLD one —
   * the same hazard {@link #setProtocolMajor} and {@link #setDijkstraTip} close for a setter-driven
   * change; {@link #majorDriftedSinceLastJudged()} closes it for this supplier-driven one by
   * forcing a rebuild (and a fresh publish here) once the two disagree.
   */
  public ForgeValidationState forgeValidationState() {
    // Withhold while a rebuild is owed: the sources already name the new parameters, and pairing
    // them with a snapshot validated under the old ones is how a stale tx gets signed.
    if (forgeRebuildPending) {
      return null;
    }
    long epoch = forgeViewEpoch;
    ForgeValidationSources sources = forgeValidationSources;
    if (sources == null || forgeRebuildPending || forgeViewEpoch != epoch) {
      return null;
    }
    // NDC-B21/R3: the RATIFY entered epoch is read FIRST, before the governance state. RATIFY
    // prunes
    // the proposal set and then publishes the epoch (RatifyMonitor.enterEpoch), so a governance
    // state read after the prune can only pair with an entered epoch at least as new, while one
    // read
    // before it pairs with an older value and the forge detects the window. The ledger epoch stays
    // read LAST (NDC-B18 fix4 m1): the snapshot it describes is at least that new.
    java.util.function.LongSupplier enteredSource = ratifyEnteredEpochSource; // volatile
    java.util.function.LongSupplier ledgerSource = ledgerEpochSource; // volatile
    long ratifyEntered = enteredSource == null ? -1L : enteredSource.getAsLong();
    return new ForgeValidationState(
        sources.base(),
        sources.pparams(),
        sources.certState(),
        sources.certStateRequired(),
        sources.govState() == null ? null : sources.govState().get(),
        sources.govStateRequired(),
        sources.networkId(),
        treasury,
        drepDelegations,
        sources.protocolMajor(),
        poolVrfKeyHashSource,
        poolBlsKeyHashSource,
        registrationRefusals,
        sources.hardForkBase() == null ? null : sources.hardForkBase().get(),
        -1L,
        sources.enactedGovView() == null ? null : sources.enactedGovView().get(),
        // NDC-B22: read LAST, after the sources. The snapshot the forge then takes is at least as
        // new as this epoch, so a crossing between the two reads can only make the empty-body
        // predicate more conservative, never less.
        ledgerEpochFromSource(),
        ratifyEntered,
        enteredSource == null && ledgerSource == null
            ? null
            : new BoundaryClock(ledgerSource, enteredSource),
        // NDC-L1: the live source itself, so the forge refreshes the proposal set after its
        // certificate snapshot (the committee view and the proposal set then come from the same
        // post-RATIFY state).
        sources.govState(),
        // WB-11: the birth-era decode floor armed at boot (a volatile read, lock-free like every
        // other field read here, T22). The retention recheck judges era-indexed rules by it.
        decodeFloorMajor);
  }

  /**
   * NDC-B22: the ledger epoch for the forge state. {@code -1} only when no source is wired; a wired
   * source that reports a negative epoch (an unseeded tracker) is {@link
   * ForgeValidationState#EPOCH_UNKNOWN}, which the forge treats as behind (fail closed).
   */
  private long ledgerEpochFromSource() {
    java.util.function.LongSupplier source = ledgerEpochSource; // volatile
    if (source == null) {
      return -1L;
    }
    long epoch = source.getAsLong();
    return epoch < 0 ? ForgeValidationState.EPOCH_UNKNOWN : epoch;
  }

  /**
   * The protocol parameters the published forge view was judged under, or {@code null} before full
   * validation. Lock-free (the forge must not take this monitor, T22). While a rebuild is owed this
   * is still the previous set, which is what the published (withheld) view was judged under. The
   * from-genesis forge sizes its block body from it, so packing and admission share one source.
   */
  public ProtocolParams publishedProtocolParams() {
    ForgeValidationSources sources = forgeValidationSources;
    return sources == null ? null : sources.pparams();
  }

  /**
   * X45: {@link #forgeValidationState()} for a block forged at {@code slot}, carrying that slot's
   * epoch, so the forge re-check judges a declared {@code current_treasury_value} against the
   * treasury in force in the block's own epoch ({@link ForgeRetention#retainForgeable}). Upstream
   * the forge ticks the ledger to its slot before it takes the mempool snapshot
   * (ouroboros-consensus {@code 0ce94ef21}, {@code NodeKernel.hs:674-701}: {@code applyChainTick},
   * then {@code getSnapshotFor}), and LEDGER compares the declared value with the ticked state's
   * {@code casTreasury} (cardano-ledger {@code a8202cd7f3}, {@code Conway/Rules/Ledger.hs:377-380,
   * 458-470}). Without an epoch map the epoch is not known, and the state is the no-argument one.
   */
  public ForgeValidationState forgeValidationState(long slot) {
    ForgeValidationState state = forgeValidationState();
    java.util.function.LongUnaryOperator epochs = epochOfSlot; // volatile, wired once
    if (state == null || epochs == null) {
      return state;
    }
    // NDC-B22: a wired map that has no epoch for the slot is EPOCH_UNKNOWN, not "no map" (-1). The
    // schedule the boot wires (EpochSchedule.epochOf) is non-negative for every non-negative slot,
    // so this is unreachable on a producer; a test map or a future schedule fails closed.
    long epoch = epochs.applyAsLong(slot);
    return state.inForgeEpoch(epoch < 0 ? ForgeValidationState.EPOCH_UNKNOWN : epoch);
  }

  /**
   * The chain point this mempool's held set and derived overlays have been fully reconciled with,
   * or {@code null} when they reflect no known point. Published lock-free for the forge's readiness
   * gate — see {@link #revalidatedAtMatches}.
   *
   * <p>{@code volatile}, and every publication happens <b>after</b> the corresponding {@code
   * refreshForgeSnapshot()} that republishes {@link #cachedSnapshot}. That ordering is the point:
   * the volatile write gives a forge thread that reads a matching point a happens-before edge onto
   * the snapshot it will actually pack, so it cannot observe a fresh readiness signal alongside a
   * stale tx list.
   */
  private volatile LedgerPoint revalidatedAtPoint;

  /**
   * The readiness point meaning "reconciled with the empty chain" — an explicit value, because
   * {@code null} already means <em>unknown</em>, which is fail-closed. A genesis producer whose
   * chain store holds no block has nothing to be stale against, so it is ready by definition;
   * conflating that with "we do not know" would stop such a node forging its first block forever.
   * Slot {@code -1} precedes every real slot and the empty hash matches no block.
   */
  public static final LedgerPoint ORIGIN = new LedgerPoint(-1L, new byte[0]);

  /**
   * True while a REORG bracket is open. Lives beside {@link #revalidatedAt()} because it qualifies
   * it: an unreconciled mempool means something different depending on whether the CHAIN is also
   * mid-change. Outside a reorg the chain is settled and only the mempool lags, so a led slot can
   * still be taken with an empty body; inside one the branch may be about to lose. Published by the
   * prune sink's reorg bracket, read off the forge thread.
   */
  private volatile boolean reorgInFlight;

  public void publishReorgInFlight(boolean inFlight) {
    if (inFlight) {
      invalidateForgeFacts(); // a reorg is not a forward step: no cached UTxO fact survives it
    }
    this.reorgInFlight = inFlight;
  }

  /**
   * Source of {@link #forgeFactsGeneration()} values. Process-wide and strictly increasing, so two
   * mempools (the node's and a forge re-judge's scratch copy) never hand out the same generation to
   * facts measured on different states.
   */
  private static final AtomicLong FACTS_GENERATIONS = new AtomicLong();

  private volatile long forgeFactsGeneration = FACTS_GENERATIONS.incrementAndGet();

  /**
   * The generation the per-transaction forge facts ({@link TxForgeFacts}) are valid in. It moves on
   * every event that is <b>not</b> a forward adoption of a block: a tip change or full rebuild, a
   * reorg in flight or a reconciled point withdrawn (a rollback), and the re-admit of drained
   * transactions. Forward adoption leaves it alone, because it only consumes outputs and the
   * incremental reconcile drops every held transaction whose input it consumed. Read it
   * <em>before</em> measuring, and treat a fact stamped with an older value as absent.
   */
  public long forgeFactsGeneration() {
    return forgeFactsGeneration;
  }

  private void invalidateForgeFacts() {
    forgeFactsGeneration = FACTS_GENERATIONS.incrementAndGet();
  }

  public boolean reorgInFlight() {
    return reorgInFlight;
  }

  /**
   * True while the open adoption bracket is known to be a pure forward extension: the chain store
   * has already switched to the branch, and the bracket's rollback was a no-op at exactly the point
   * this mempool was reconciled with, so no derived state is being rolled back. Qualifies {@link
   * #reorgInFlight()} for the forge's empty-body decision only: the chain is moving forward and
   * only the mempool lags, which is the case the empty body exists for. It does not mean readiness
   * will come back sooner, so the E27 wait still keys on {@link #reorgInFlight()}. Published by the
   * prune sink, cleared on any rollback of derived state, at the end of the batch and when the
   * scope closes.
   *
   * <p>"Forward" is judged against this mempool's reconciled point, not the chain store: when the
   * store displaces a block bean forged but had not yet self-adopted (the sinks still sit at its
   * parent), the switch rolls the store back yet counts as forward here. That is safe — the
   * selected branch is the store's, and the derived state only moves forward.
   */
  private volatile boolean forwardAdoptionInFlight;

  public void publishForwardAdoptionInFlight(boolean forward) {
    this.forwardAdoptionInFlight = forward;
  }

  public boolean forwardAdoptionInFlight() {
    return forwardAdoptionInFlight;
  }

  /**
   * Record that the held set and its overlays have been fully reconciled with {@code point}. Called
   * by the adopt path <b>after</b> its prune/revalidate completes, and with {@code null} the moment
   * reconciliation starts to lag (a reorg batch in flight, a mid-rewind rollback, a failed fold),
   * so the window is closed from both ends.
   */
  public void publishRevalidatedAt(LedgerPoint point) {
    if (point == null) {
      invalidateForgeFacts(); // reconciliation starts to lag: a rollback or a failed fold
    }
    // Copy on publication. LedgerPoint clones its hash at CONSTRUCTION, but its hash() accessor
    // hands back the internal array — so retaining the caller's instance would leave the forge's
    // readiness signal steerable through that array long after it was published.
    this.revalidatedAtPoint = point == null ? null : new LedgerPoint(point.slot(), point.hash());
    revalidatedLock.lock();
    try {
      revalidatedVersion++;
      revalidatedChanged.signalAll();
    } finally {
      revalidatedLock.unlock();
    }
  }

  // Dedicated change signal for the reconciled point, so a reader that needs readiness (the
  // forge's pending-block wait) can block instead of polling. Separate from the mempool monitor:
  // waiting here never contends with a validating writer.
  private final java.util.concurrent.locks.ReentrantLock revalidatedLock =
      new java.util.concurrent.locks.ReentrantLock();
  private final java.util.concurrent.locks.Condition revalidatedChanged =
      revalidatedLock.newCondition();
  private long revalidatedVersion; // guarded by revalidatedLock

  /**
   * Counter bumped by every {@link #publishRevalidatedAt}; pair with {@link
   * #awaitRevalidatedChange}.
   */
  public long revalidatedVersion() {
    revalidatedLock.lock();
    try {
      return revalidatedVersion;
    } finally {
      revalidatedLock.unlock();
    }
  }

  /**
   * Block until the reconciled point is republished after {@code lastSeenVersion} (read BEFORE the
   * readiness check, so no publication is missed), or the timeout elapses.
   */
  public void awaitRevalidatedChange(long lastSeenVersion, java.time.Duration timeout) {
    long nanos = timeout.toNanos();
    revalidatedLock.lock();
    try {
      while (revalidatedVersion == lastSeenVersion && nanos > 0) {
        nanos = revalidatedChanged.awaitNanos(nanos);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } finally {
      revalidatedLock.unlock();
    }
  }

  /**
   * The point this mempool was last fully reconciled with, or {@code null}. A defensive copy, for
   * the same reason: a diagnostic reader must not be able to retarget the readiness signal.
   */
  public LedgerPoint revalidatedAt() {
    LedgerPoint at = revalidatedAtPoint;
    return at == null ? null : new LedgerPoint(at.slot(), at.hash());
  }

  /**
   * Whether the held set has been reconciled with exactly {@code point} — the forge's pre-sign
   * readiness check.
   *
   * <p><b>The window this closes.</b> {@code NodeFollower.persistFollowedBlock} links a followed
   * block into the chain store <em>first</em> and applies the ledger sinks after, so there is an
   * interval in which the chain tip is the new block while the UTxO, reward-account and mempool
   * state all still describe its parent. A forge tick landing in that interval selects the new tip
   * as its parent and builds a body from a held set reconciled only against the parent: inputs the
   * new block spent are still believed unspent, and withdrawals it invalidated are still believed
   * to drain. The block is signed and appended onto the very tip that contradicts it — and the
   * append succeeds, because the chain store already holds that parent. A second, narrower window
   * sits between the UTxO sink and the mempool prune.
   *
   * <p>Both end at the same instant — when the prune sink, which runs last, finishes and publishes.
   * So one comparison covers both: build a body only when the held set was reconciled against the
   * exact block being extended. A mismatch <b>skips the led slot</b> rather than forging, because
   * the check sits in the forgeable gate — the only place that knows which tip was selected, and it
   * runs before the body is drawn. Skipping costs the slot; forging from stale state costs the slot
   * too <em>and</em> publishes an invalid block to every peer. For a <em>followed</em> block the
   * mismatch lasts only as long as the sink fan-out. After bean's own forge it can last until that
   * block reaches those same sinks, so a consecutive led slot may be skipped; closing that distinct
   * liveness cost requires local self-adoption, not publishing an unearned readiness point (see the
   * producer gate's documentation).
   *
   * <p>Slot <em>and</em> hash must match. Two blocks can occupy one slot on competing forks, and
   * reconciliation against the loser says nothing about the winner.
   *
   * <p>Lock-free: one {@code volatile} read, no monitor, so it cannot starve behind a validating
   * writer (T22 — see {@link #forgeSnapshot()}). A {@code null} on either side is never ready.
   */
  public boolean revalidatedAtMatches(LedgerPoint point) {
    LedgerPoint reconciledAt = revalidatedAtPoint; // single volatile read
    return reconciledAt != null && point != null && reconciledAt.equals(point);
  }

  /**
   * Build a validator over {@code utxoView} with the mempool's current posture, <b>always</b>
   * wiring the reward-account view. Every validator this class constructs goes through here so the
   * withdrawal drain rule cannot be skipped by a construction site that forgot to wire it (#204).
   */
  private LedgerValidator newValidator(
      Map<Transaction.Input, UtxoEntry> utxoView, ProtocolParams params) {
    LedgerValidator v =
        params == null
            ? new LedgerValidator(utxoView)
            : new LedgerValidator(utxoView, params, networkId, slotTime);
    v.setRewardAccounts(rewardAccounts);
    // Finding 2: the mempool validates a SUBMITTED standalone transaction and never holds the
    // decoded Dijkstra body, so it is one of the composition roots that falls back to the armed
    // generation rather than threading a per-transaction one (same fallback the decoders make in
    // decode(byte[])). Unarmed (a Conway network, or a test) this is W35 and nothing changes.
    v.setWithdrawalPrototype(activeAdmissionGeneration());
    v.setScriptPlanEnforce(scriptPlanEnforce);
    v.setBootstrapWitnessEnforce(bootstrapWitnessEnforce);
    v.setPqConfig(pqConfig);
    if (certStateRequired) {
      v.requireCertState();
    }
    if (govStateRequired) {
      v.requireGovState();
    }
    if (govStatePass != null) {
      v.setGovState(govStatePass);
    }
    v.setHardForkBase(hardForkBasePass); // Q10: the pass's; null outside one
    v.setEnactedGovView(enactedGovViewPass); // NDC-3/4: the pass's; null outside one
    // NDC-3: admission has no slot of its own; VotingOnExpiredGovAction is judged at the slot the
    // stock mempool ticks to (NDC-B6), not at the wall clock.
    v.setAdmissionSlotSource(this::admissionExpirySlot);
    if (certStatePass != null) {
      v.setCertState(certStatePass);
    }
    // L-PRET: the POOL retirement-epoch bound needs the network's slot → epoch map. Null until the
    // composition root wires it, which leaves the rule inert (never a false reject).
    v.setEpochOfSlot(epochOfSlot);
    v.setTreasury(treasury); // ISVALID-GAPS item 1; null leaves the treasury rule inert
    v.setPoolVrfKeyHashSource(poolVrfKeyHashSource); // WS47; null leaves the rule inert
    v.setPoolBlsKeyHashSource(poolBlsKeyHashSource); // W49; null leaves the rule inert
    v.setDRepDelegations(drepDelegations); // ISVALID-GAPS item 2; null leaves it inert
    v.setDRepDelegatorIndex(drepDelegatorIndex); // WS11: unreg_drep clears this set
    // ISVALID-GAPS item 2 is gated on the protocol major. A Dijkstra tip is 12 even when the
    // seeded field is still the Conway major (BEAN-AR2-26).
    v.setProtocolMajor(effectiveProtocolMajor());
    // WB-11: the validator judges the era-indexed rules (withdrawals-delegated, script-integrity
    // default, output addresses) at the birth-era floor, exactly like the decoder. Without this
    // a Conway-born chain at major 8 validates those rules as Babbage.
    v.setEraFloorMajor(decodeFloorMajor);
    // Inside a pass this carries the pass's single instant onto a validator built mid-pass, so a
    // rebuilt overlay cannot silently revert that pass to per-transaction resolution (#204).
    v.pinAccounts(accountsPass);
    // The registration rules bind on every validator the mempool builds: a held transaction is
    // judged at the tip by the rules it was admitted under.
    v.pinDRepRegistrations(drepPass);
    v.enforceRegistrationRules();
    return v;
  }

  /**
   * L-PRET: the network's absolute-slot → epoch map, forwarded to every validator this mempool
   * builds ({@link #newValidator}). Set once during node wiring, alongside the other network
   * anchors; {@code null} leaves the pool-retirement bound inert.
   */
  private volatile java.util.function.LongUnaryOperator epochOfSlot;

  /**
   * ISVALID-GAPS item 1: the ledger treasury a declared {@code current_treasury_value} must equal,
   * forwarded to every validator this mempool builds. Admission enforces the rule; {@code null}
   * leaves it inert.
   */
  private volatile LedgerValidator.TreasuryView treasury;

  /**
   * WS47: the live VRF-key-hash ownership source, forwarded to every validator this mempool builds
   * ({@link #newValidator}). Admission (and the forge-subset re-check, via {@link
   * ForgeValidationState}) enforces {@code VRFKeyHashAlreadyRegistered}; {@code null} leaves it
   * inert.
   */
  private volatile LedgerValidator.PoolVrfKeyHashSource poolVrfKeyHashSource;

  /**
   * W49: the live BLS-key ownership source, forwarded to every validator this mempool builds
   * ({@link #newValidator}). Admission (and the forge-subset re-check) enforces {@code
   * BlsKeyAlreadyRegistered}; {@code null} leaves it inert.
   */
  private volatile LedgerValidator.PoolBlsKeyHashSource poolBlsKeyHashSource;

  /**
   * ISVALID-GAPS item 2: the DRep delegations a key-hash withdrawal account must carry, forwarded
   * to every validator this mempool builds. Admission enforces the rule; {@code null} leaves it
   * inert.
   */
  private volatile LedgerValidator.DRepDelegationView drepDelegations;

  /**
   * Wire the DRep delegations (see {@link #drepDelegations}); rebuilds nothing, read per validator.
   */
  public synchronized void setDRepDelegations(LedgerValidator.DRepDelegationView drepDelegations) {
    this.drepDelegations = drepDelegations;
    if (validator != null) {
      validator.setDRepDelegations(drepDelegations);
    }
  }

  /**
   * WS11: the {@code drepDelegs} index, forwarded to every validator. Null leaves an {@code
   * unreg_drep} unable to name its delegators. An empty index is not "nobody delegates".
   */
  private volatile LedgerValidator.DRepDelegatorIndex drepDelegatorIndex;

  /** Wire {@link #drepDelegatorIndex}; read per validator. */
  public synchronized void setDRepDelegatorIndex(LedgerValidator.DRepDelegatorIndex index) {
    this.drepDelegatorIndex = index;
    if (validator != null) {
      validator.setDRepDelegatorIndex(index);
    }
  }

  /**
   * NDC-B18 fix4 (m1): the epoch the ledger state behind the forge's certificate state has reached
   * ({@code LedgerStateTracker#currentEpoch}). On this branch the readers are NDC-B22's empty-body
   * rule ({@link #ledgerBoundaryAhead}) and {@link ForgeRetention}, which withholds a
   * committee-reading transaction when it is behind the forging slot's epoch, whether or not the
   * treasury pots are seeded. Read on every non-empty forge ({@link #forgeValidationState()}, and
   * again after the certificate snapshot); the production supplier {@code
   * LedgerStateTracker::currentEpoch} is {@code synchronized}, a monitor the forge already takes
   * for the certificate snapshot, so this adds no new class of blocking. {@code null} = not wired.
   */
  private volatile java.util.function.LongSupplier ledgerEpochSource;

  /** Wire {@link #ledgerEpochSource}; rebuilds nothing. */
  public synchronized void setLedgerEpochSource(java.util.function.LongSupplier source) {
    this.ledgerEpochSource = source;
  }

  /**
   * NDC-B20/B21: the newest epoch whose RATIFY boundary work (committee adoption, hot-key prune,
   * proposal prune, roots) is done, as the committee seam publishes it ({@code
   * LiveCommittee#enteredEpoch}, a volatile read). {@link ForgeRetention} withholds a
   * boundary-sensitive governance transaction while it is behind the forging slot's epoch. {@code
   * null} = not wired, which is {@code -1} on the forge state and withholds nothing; a wired
   * source's value is taken literally, so an unseeded {@code Long.MIN_VALUE} fails safe.
   */
  private volatile java.util.function.LongSupplier ratifyEnteredEpochSource;

  /** Wire {@link #ratifyEnteredEpochSource}; rebuilds nothing. */
  public synchronized void setRatifyEnteredEpochSource(java.util.function.LongSupplier source) {
    this.ratifyEnteredEpochSource = source;
  }

  /** Wire the treasury (see {@link #treasury}); rebuilds nothing, read per validator. */
  public synchronized void setTreasury(LedgerValidator.TreasuryView treasury) {
    this.treasury = treasury;
    if (validator != null) {
      validator.setTreasury(treasury);
    }
  }

  /** Wire the VRF-ownership source (see {@link #poolVrfKeyHashSource}); read per validator. */
  public synchronized void setPoolVrfKeyHashSource(LedgerValidator.PoolVrfKeyHashSource source) {
    this.poolVrfKeyHashSource = source;
    if (validator != null) {
      validator.setPoolVrfKeyHashSource(source);
    }
  }

  /** Wire the BLS-ownership source (see {@link #poolBlsKeyHashSource}); read per validator. */
  public synchronized void setPoolBlsKeyHashSource(LedgerValidator.PoolBlsKeyHashSource source) {
    this.poolBlsKeyHashSource = source;
    if (validator != null) {
      validator.setPoolBlsKeyHashSource(source);
    }
  }

  /** Wire the slot → epoch map (see {@link #epochOfSlot}); rebuilds nothing, read per validator. */
  public synchronized void setEpochOfSlot(java.util.function.LongUnaryOperator epochOfSlot) {
    this.epochOfSlot = epochOfSlot;
    if (validator != null) {
      validator.setEpochOfSlot(epochOfSlot);
    }
  }

  /**
   * One {@link RewardAccountView.Accounts} snapshot covering the union of every reward account
   * named by {@code replay} (transactions whose effects the pass inherits) and {@code candidates}
   * (the ones it will judge), and every account a stake certificate of a candidate is judged
   * against, or {@code null} when no view is wired or the union is empty.
   *
   * <p>Pass-level rather than per-transaction by necessity: a pass that snapshotted per transaction
   * could straddle a followed block, judging early transactions against the old state and later
   * ones against the new. One snapshot for the pass makes every verdict in it describe a single
   * ledger instant. The union must also be complete: {@link RewardAccountView.Accounts#covers}
   * rejects a transaction naming an account the snapshot never resolved rather than silently
   * calling it unregistered (#204).
   */
  private RewardAccountView.Accounts snapshotWithdrawalAccounts(
      Collection<Tx> replay, Collection<Tx> candidates) {
    if (rewardAccounts == null) {
      return null;
    }
    Set<Credential> union = new LinkedHashSet<>();
    collectWithdrawalCredentials(replay, union);
    collectWithdrawalCredentials(candidates, union);
    // The accounts a candidate's stake certificates are judged against. A replayed transaction's
    // own certificates need no lookup: the overlay records what they did.
    for (Tx tx : candidates) {
      for (TxLevelProjection.TxLevel level : tx.levels()) {
        LedgerValidator.collectStakeCredentials(level.conway(), union);
      }
    }
    return union.isEmpty() ? null : rewardAccounts.lookup(union);
  }

  static void collectWithdrawalCredentials(Collection<Tx> txs, Set<Credential> into) {
    for (Tx tx : txs) {
      for (TxLevelProjection.TxLevel level : tx.levels()) {
        for (Transaction.Withdrawal w : level.conway().withdrawalEntries()) {
          Credential c = Addresses.rewardAccountCredential(w.rewardAccount());
          if (c != null) {
            into.add(c); // a malformed reward account is reported by the rule, not resolved here
          }
        }
        for (Transaction.DirectDeposit d : level.conway().directDeposits()) {
          Credential c = Addresses.rewardAccountCredential(d.rewardAccount());
          if (c != null) {
            into.add(c);
          }
        }
        // HC8: the accounts a Dijkstra account_balance_intervals binds (read, never changed).
        into.addAll(level.conway().accountReads());
      }
    }
  }

  /**
   * Enter a multi-transaction validation pass: snapshot the union of every account {@code replay}
   * and {@code candidates} withdraw from, wrap it in an overlay, fold {@code replay}'s account
   * effects in, and pin the result. Returns the overlay (null when nothing withdraws or no view is
   * wired). Callers <b>must</b> pair this with {@link #endAccountsPass} in a {@code finally}.
   *
   * <p>{@code replay} is the already-accepted set whose effects the pass must inherit but which it
   * does not re-validate — the held transactions a single admission or a rollback re-admit stacks
   * on top of. {@code candidates} is what the pass will actually judge, in order; each one's own
   * effects are folded in by {@link LedgerValidator} as it accepts them, not here.
   *
   * <p>The pin is held on the mempool rather than on one validator instance because a pass rebuilds
   * {@link #validator} as it resets its overlay; routing every construction through {@link
   * #newValidator} means a validator built mid-pass inherits the pin instead of quietly falling
   * back to per-transaction resolution (#204).
   */
  private RewardAccountView.Overlay beginAccountsPass(
      Collection<Tx> replay, Collection<Tx> candidates) {
    return beginAccountsPass(replay, candidates, true);
  }

  /**
   * As {@link #beginAccountsPass(Collection, Collection)}. With {@code parentStateViews} false the
   * pass opens only what the registration rules read, the reward accounts and the DRep
   * registrations, and leaves the validator's certificate and governance state as it found it.
   *
   * <p>That is the pass of a candidate nothing else makes stateful. Before the registration rules
   * such a transaction needed no pass at all; snapshotting the held set's certificate state and
   * replaying its governance for it would make a plain stake registration cost what a governance
   * transaction costs to admit, in a mempool that holds any.
   */
  private RewardAccountView.Overlay beginAccountsPass(
      Collection<Tx> replay, Collection<Tx> candidates, boolean parentStateViews) {
    RewardAccountView.Accounts base = snapshotWithdrawalAccounts(replay, candidates);
    RewardAccountView.Overlay overlay = base == null ? null : new RewardAccountView.Overlay(base);
    if (overlay != null) {
      overlay.setWithdrawalPrototype(activeAdmissionGeneration());
      // The held set was already validated; replay only its account effects, in arrival order, so a
      // candidate stacking on it is judged against the state it will really meet.
      for (Tx tx : replay) {
        for (TxLevelProjection.TxLevel level : tx.levels()) {
          overlay.applyValidated(level.conway());
        }
      }
    }
    accountsPass = overlay;
    List<Transaction> certificateTransactions = List.of();
    boolean needsCertState = false;
    if (parentStateViews) {
      certificateTransactions = transactions(replay, candidates);
      needsCertState =
          hasPoolRegistration(replay)
              || hasPoolRegistration(candidates)
              // NDC-4 DELEG/POOL: a delegation to a pool and a pool retirement are judged against
              // the registered pools. The replayed set needs no lookup of its own: a pool it
              // registers is already covered by hasPoolRegistration(replay), and the other
              // certificates leave the pool set unchanged.
              || readsPoolRegistrations(candidates)
              || hasGovernanceProposals(replay)
              || hasGovernanceProposals(candidates)
              // NDC-4 committee: the committee rides in the CertState snapshot
              || hasCommitteeState(replay)
              || hasCommitteeState(candidates)
              || hasPoolVoters(replay)
              || hasPoolVoters(candidates);
    }
    // The registration rules read the DRep set at the tip for the candidates only: what a replayed
    // transaction did to it is folded in below without a lookup. ONE snapshot serves both views,
    // so they describe the same instant.
    boolean needsDReps = false;
    outer:
    for (Tx candidate : candidates) {
      for (TxLevelProjection.TxLevel level : candidate.levels()) {
        if (LedgerValidator.readsDRepRegistrations(level.conway())) {
          needsDReps = true;
          break outer;
        }
      }
    }
    List<Transaction> judged = needsDReps ? transactions(List.of(), candidates) : List.of();
    CertState tipCertState = null;
    if (certStateSource != null && (needsCertState || needsDReps)) {
      // The source answers only for what it is asked about. A voting DRep is named by no
      // certificate, so the DRep credentials are requested on top of the certificate ones.
      Set<Credential> credentials = new LinkedHashSet<>(LedgerValidator.drepCredentials(judged));
      Set<String> poolIds = Set.of();
      if (needsCertState) {
        credentials.addAll(CertStateSource.credentialsFor(certificateTransactions));
        poolIds = CertStateSource.poolIdsFor(certificateTransactions);
      }
      tipCertState = certStateSource.snapshot(credentials, poolIds);
    }
    certStatePass = needsCertState ? tipCertState : null;
    certAccumulatorPass = null;
    if (certStatePass != null) {
      certAccumulatorPass = new CertState.Accumulator(certStatePass);
      applyReplayCertificates(certAccumulatorPass, replay);
      certStatePass = certAccumulatorPass.state();
    }
    drepPass =
        needsDReps && tipCertState != null ? new CertState.DRepRegistrations(tipCertState) : null;
    if (drepPass != null) {
      for (Tx tx : replay) {
        for (TxLevelProjection.TxLevel level : tx.levels()) {
          drepPass.applyValidated(level.conway());
        }
      }
    }
    // A committee certificate reads the tabled UpdateCommittee proposals (a potential future
    // member), so it needs the governance state although it carries no governance of its own.
    boolean needsGovState =
        parentStateViews
            && (hasGovernance(replay)
                || hasGovernance(candidates)
                || hasCommitteeState(candidates));
    govStatePass = needsGovState && govStateSource != null ? govStateSource.get() : null;
    // Q10: the version and the root a HardForkInitiation is judged against, read with the
    // governance state they belong to.
    hardForkBasePass =
        needsGovState && hardForkBaseSource != null ? hardForkBaseSource.get() : null;
    enactedGovViewPass =
        needsGovState && enactedGovViewSource != null ? enactedGovViewSource.get() : null;
    if (govStatePass != null) {
      for (Tx tx : replay) {
        for (TxLevelProjection.TxLevel level : tx.levels()) {
          govStatePass = govStatePass.applyTx(level.txId(), level.conway().governance());
        }
      }
    }
    if (validator != null) {
      validator.pinAccounts(overlay);
      validator.pinDRepRegistrations(drepPass);
      if (parentStateViews) {
        validator.setCertState(certStatePass);
        validator.setGovState(govStatePass);
        validator.setHardForkBase(hardForkBasePass);
        validator.setEnactedGovView(enactedGovViewPass);
      }
    }
    return overlay;
  }

  /**
   * Leave the pass opened by {@link #beginAccountsPass}, so admissions resolve fresh state again.
   */
  private void endAccountsPass() {
    accountsPass = null;
    certStatePass = null;
    certAccumulatorPass = null;
    govStatePass = null;
    hardForkBasePass = null;
    enactedGovViewPass = null;
    drepPass = null;
    if (validator != null) {
      validator.pinAccounts(null);
      validator.pinDRepRegistrations(null);
    }
  }

  private static boolean hasPoolRegistration(Collection<Tx> txs) {
    for (Tx tx : txs) {
      for (TxLevelProjection.TxLevel level : tx.levels()) {
        if (level.conway().certificates().poolRegistration()) {
          return true;
        }
      }
    }
    return false;
  }

  /**
   * NDC-4: whether any level of {@code txs} reads the registered pools ({@code DELEG}/{@code
   * POOL}).
   */
  private static boolean readsPoolRegistrations(Collection<Tx> txs) {
    for (Tx tx : txs) {
      for (TxLevelProjection.TxLevel level : tx.levels()) {
        if (LedgerValidator.readsPoolRegistrations(level.conway())) {
          return true;
        }
      }
    }
    return false;
  }

  /** Whether any level reads the committee state (a tag-14/15 certificate or a committee voter). */
  private static boolean hasCommitteeState(Collection<Tx> txs) {
    for (Tx tx : txs) {
      for (TxLevelProjection.TxLevel level : tx.levels()) {
        if (LedgerValidator.readsCommitteeState(level.conway())) {
          return true;
        }
      }
    }
    return false;
  }

  /** NDC-4: a stake-pool vote reads the pool set, which only a snapshot that names it holds. */
  private static boolean hasPoolVoters(Collection<Tx> txs) {
    for (Tx tx : txs) {
      for (TxLevelProjection.TxLevel level : tx.levels()) {
        if (!level.conway().governance().votes().isEmpty()
            && LedgerValidator.hasPoolVoters(level.conway())) {
          return true;
        }
      }
    }
    return false;
  }

  private static boolean hasGovernanceProposals(Collection<Tx> txs) {
    for (Tx tx : txs) {
      for (TxLevelProjection.TxLevel level : tx.levels()) {
        if (!level.conway().governanceProposals().isEmpty()) {
          return true;
        }
      }
    }
    return false;
  }

  static List<Transaction> transactions(Collection<Tx> first, Collection<Tx> second) {
    List<Transaction> transactions = new ArrayList<>(first.size() + second.size());
    for (Tx tx : first) {
      for (TxLevelProjection.TxLevel level : tx.levels()) {
        transactions.add(level.conway());
      }
    }
    for (Tx tx : second) {
      for (TxLevelProjection.TxLevel level : tx.levels()) {
        transactions.add(level.conway());
      }
    }
    return transactions;
  }

  private static boolean hasGovernance(Collection<Tx> txs) {
    for (Tx tx : txs) {
      for (TxLevelProjection.TxLevel level : tx.levels()) {
        if (!level.conway().governance().isEmpty()) {
          return true;
        }
      }
    }
    return false;
  }

  private CertState applyCertificates(CertState state, Transaction tx) {
    if (tx.certificates().isEmpty()) {
      return state;
    }
    if (pparams == null) {
      // No deposits to record, but the committee fold needs none (NDC-4 committee).
      return state.withCommittee(state.committee().applyCerts(tx.certificates().certs()));
    }
    return state.applyCertificates(
        tx.certificates(), pparams.keyDeposit(), pparams.poolDeposit(), 0L);
  }

  /**
   * Fold the certificates of every level of the already-held {@code replay} into the pass's
   * accumulator, in arrival order. That fold runs on every admission of a stateful transaction,
   * which since the NDC-4 DELEG rules includes every delegation, so its cost is the admission
   * burst's (PLAN 6.16; the numbers are in {@code MempoolRevalidationBench}'s Javadoc). The
   * accumulator copies each map once for the whole set, where a per-level fold copied the growing
   * maps once per level. Levels without certificates contribute nothing.
   */
  private void applyReplayCertificates(CertState.Accumulator accumulator, Collection<Tx> replay) {
    for (Tx tx : replay) {
      for (TxLevelProjection.TxLevel level : tx.levels()) {
        Certificates certs = level.conway().certificates();
        if (!certs.isEmpty()) {
          foldCertificates(accumulator, certs);
        }
      }
    }
  }

  /**
   * One transaction's certificates into {@code accumulator}. Without protocol parameters there are
   * no deposits to record, but the committee needs none: tags 14/15 still advance it, as the
   * pre-integration immutable fold did (NDC fix2, item 3).
   */
  private void foldCertificates(CertState.Accumulator accumulator, Certificates certs) {
    if (pparams == null) {
      accumulator.applyCommittee(certs);
    } else {
      accumulator.apply(certs, pparams.keyDeposit(), pparams.poolDeposit(), 0L);
    }
  }

  /**
   * A kept transaction's certificates, folded in place into the pass's accumulator (no copy: this
   * runs once per held transaction on every incremental revalidation).
   */
  private void foldIntoCertStatePass(Transaction tx) {
    if (certAccumulatorPass == null || tx.certificates().isEmpty()) {
      return;
    }
    foldCertificates(certAccumulatorPass, tx.certificates());
    // A committee certificate (tag 14/15) replaces the immutable committee value; the maps are
    // live.
    certStatePass = certAccumulatorPass.state();
  }

  /**
   * Register the observer notified on every {@link #admit} attempt with the mempool's verdict — the
   * seam a passive observer uses to record transactions (including invalid ones) without the node
   * admitting or forging them. Pass {@code null} to clear (back to {@link TxObserver#NONE}).
   */
  public synchronized void observe(TxObserver observer) {
    this.observer = observer == null ? TxObserver.NONE : observer;
  }

  /**
   * Register the listener notified after a held-set count change that the admit observer does not
   * already publish. Pass {@code null} to clear (back to {@link MempoolCountTrace#NOOP}). While the
   * listener is {@link MempoolCountTrace#NOOP}, removal and re-admit allocate no id list.
   *
   * <p>Every eviction is reported as one {@link MempoolCountTrace#removed} batch — the legacy
   * byte-cap commit, the relaxed count-shed and byte-cap evictions, both at-cap incremental sheds,
   * and the prompt expiry sweep (F5: evictions are locli-visible as {@code Mempool.RemoveTxs}). An
   * eviction followed by an admit still reports: the batch carries the post-eviction size and the
   * admit observer's {@link TxObserver.Verdict#ACCEPTED} then carries the post-admit size. A
   * rejection is not a removal. Re-admits are {@link MempoolCountTrace#readmitted}, not removals.
   * The listener runs on the caller's thread, under the monitor the mutation already holds; this
   * method adds no lock.
   */
  public synchronized void setCountTrace(MempoolCountTrace trace) {
    this.countTrace = trace == null ? MempoolCountTrace.NOOP : trace;
  }

  private boolean countTraceLive() {
    return countTrace != MempoolCountTrace.NOOP;
  }

  /** Caller has checked {@link #countTraceLive()}. */
  private static ArrayList<byte[]> noteCount(ArrayList<byte[]> traced, Tx tx) {
    if (traced == null) {
      traced = new ArrayList<>();
    }
    traced.add(tx.transaction().txId().clone());
    return traced;
  }

  /**
   * Post-change size. No-op when {@code traced} is null or empty, or the listener is {@link
   * MempoolCountTrace#NOOP}. A listener failure is swallowed so it cannot break the mempool.
   */
  private void fireCount(ArrayList<byte[]> traced, boolean removed) {
    if (traced == null || traced.isEmpty()) {
      return;
    }
    MempoolCountTrace listener = countTrace;
    if (listener == MempoolCountTrace.NOOP) {
      return;
    }
    try {
      List<byte[]> ids = List.copyOf(traced);
      long numTxs = accepted.size();
      long nbytes = bytes;
      if (removed) {
        listener.removed(ids, numTxs, nbytes);
      } else {
        listener.readmitted(ids, numTxs, nbytes);
      }
    } catch (RuntimeException ignored) {
      // A count listener must not break removal or re-admit.
    }
  }

  private void fireRemoved(ArrayList<byte[]> traced) {
    fireCount(traced, true);
  }

  private void fireReadmitted(ArrayList<byte[]> traced) {
    fireCount(traced, false);
  }

  /**
   * Admit a standalone transaction CBOR — Conway's 4-element {@code [body, wits, is_valid,
   * aux/null]} or Dijkstra's 3-element {@code [body, wits, aux/null]}. Returns {@link Accepted}
   * (also, idempotently, for a transaction already held) or {@link Rejected} with a human-readable
   * reason (malformed, failed validation, mempool full). Every outcome — in any {@link
   * AdmissionMode} — is reported to the registered {@link TxObserver} before it is returned, so a
   * passive listener records even rejected transactions instead of dropping them silently. A
   * rejected transaction is never stored, regardless of mode.
   *
   * <p>This overload marks the transaction as <b>relayed</b> (pulled from a peer) — the default,
   * used by the N2N {@code TxSubmission2} consumer. A local {@code cardano-cli} submission must use
   * {@link #admit(byte[], boolean)} with {@code localOrigin=true} so it diffuses even in relaxed
   * mode (LF-7 / #186; see {@link #localOriginIds}).
   */
  public Result admit(byte[] standaloneTxCbor) {
    return admit(standaloneTxCbor, false);
  }

  /**
   * issue#1: the HardFork index of the era this mempool admits into — Dijkstra (7) on a Dijkstra
   * tip ({@link #setDijkstraTip}), else Conway (6). Upstream's mempool holds every transaction in
   * its ledger's era ({@code applyHelper} injects the validated tx at the ledger's index, {@code
   * HardFork/Combinator/Mempool.hs:523} at {@code 0ce94ef21}), so this is the era arm every held
   * transaction is served and diffused under.
   */
  public int tipEraIndex() {
    return dijkstraTip.getAsBoolean()
        ? HardForkApplyTxErrCodec.DIJKSTRA_ERA_INDEX
        : HardForkApplyTxErrCodec.CONWAY_ERA_INDEX;
  }

  /**
   * issue#1: admit a transaction that arrived under the HardFork era arm {@code sourceEra} — the
   * {@code matchTx} step of upstream's mempool ({@code HardFork/Combinator/InjectTxs.hs:215-247},
   * reached from {@code applyHelper}, {@code Mempool.hs:445-525}, and checked first by {@code
   * txMeasurePhase1}, {@code Mempool/Update.hs:206}; all at ouroboros-consensus {@code 0ce94ef21},
   * unchanged at {@code 817363d62}).
   *
   * <ul>
   *   <li>Conway (6), Dijkstra (7) or unknown ({@code < 0}): {@link #admit(byte[], boolean)},
   *       unchanged. The Conway↔Dijkstra cases keep bean's existing admission (which already
   *       decodes either arm at the tip's version and stores the tip's shape).
   *   <li>Byron (0): never matches. {@code matchTx} re-serialises the source tx and decodes it as a
   *       tip-era {@code GenTx}, whose decoder begins with tag 24; a Byron {@code MempoolPayload}
   *       begins with an array. So it is {@link Rejected#wrongEra} at once.
   *   <li>Shelley … Babbage (1..5): {@code matchTx}'s re-serialisation is {@code #6.24(bstr(tx))}
   *       where {@code tx} is the source era's {@code encCBOR}: a definite {@code Rec} envelope
   *       around the body, witnesses and aux, which are memoised and so the received bytes
   *       (cardano-ledger {@code a8202cd7f3} {@code Shelley/Tx.hs:247-256}, {@code
   *       Alonzo/Tx.hs:489-513}). bean decodes the received envelope; {@code TxEnvelope.read}
   *       accepts every framing of it upstream's decoder accepts, and the parts are the same bytes,
   *       so the tip-era decode reaches the same verdict. That decode, with full consumption, is
   *       the one this mempool's admission runs (strict wire, then {@code Tx.decode} at the tip's
   *       major, {@code eraProtVerLow}: 9 for Conway, 12 for Dijkstra). If it fails, the result is
   *       {@link Rejected#wrongEra}; if it succeeds, the transaction is admitted under the tip-era
   *       rules ({@link #admit(byte[], boolean)}) — same txid, same witnesses — and stored, served
   *       and forged as a tip-era transaction in the tip era's envelope ({@link
   *       Tx#asCanonicalShape}), as upstream holds and re-encodes the matched tx.
   * </ul>
   *
   * The source-era decode that upstream's codec runs first is done twice: by the N2C and N2N codecs
   * ({@code GenTxWire.requireHistoricalShape}: the constructs the era's own decoder lacks), and
   * here by bean's block-path decoder of a historical transaction over the parts ({@link
   * ConwayBlockBody#requireHistoricalTxDecodes}, issue#1 review N4). A failure here is not a
   * mismatch: it is {@code "not a <era> transaction"}, a text reject on N2C and a mempool rejection
   * on N2N, where upstream's codec fails the connection (Q2, owner 2026-11-18).
   *
   * <p>Ordering (review N3). The tip-era match runs before {@link #admit}'s size, quarantine and
   * byte-budget gates, as upstream's {@code txMeasurePhase1} runs {@code matchTx} before anything
   * is measured ({@code Mempool/Update.hs:206}), so a historical tx that does not match is {@code
   * WrongEra} whatever else is wrong with it. Moving those gates first would change that reject, so
   * it is not done. The work is what upstream does too — its codec decodes the source era, then
   * {@code matchTx} decodes the tip era — and the input is bounded by the mini-protocol frame.
   *
   * <p>Strict wire (review N5). With the opt-in {@code cardano.bean.strict-wire.enforce}, {@code
   * StrictWireValidation.enforceStandalone} demands Conway's four-field record, so a matched
   * 3-element Shelley, Allegra or Mary tx is {@code WrongEra} although upstream's Conway mempool
   * decoder (3 or 4 elements, {@code Alonzo/Tx.hs:536-553} at cardano-ledger {@code a8202cd7f3})
   * admits it. Default off; the same check already refuses a 3-element Conway tx.
   *
   * @param sourceEra the HardFork era index the transaction arrived under ({@code -1} if unknown)
   * @param tx the inner standalone transaction (for Byron, its {@code MempoolPayload})
   * @param localOrigin as {@link #admit(byte[], boolean)}
   */
  public Result admitFromEra(int sourceEra, byte[] tx, boolean localOrigin) {
    int tipEra = tipEraIndex();
    if (sourceEra < 0 || sourceEra >= HardForkApplyTxErrCodec.CONWAY_ERA_INDEX) {
      return admit(tx, localOrigin);
    }
    EraMismatch mismatch = new EraMismatch(sourceEra, tipEra);
    if (sourceEra == 0) {
      return Rejected.wrongEra(mismatch, "a Byron transaction never decodes as a tip-era one");
    }
    // N4: the source era's decode first — the block path's decoder of a historical transaction.
    try {
      int sourceVersion = TxEnvelope.decoderVersionFor(HISTORICAL_PROTOCOL_MAJOR_LOW[sourceEra]);
      TxEnvelope.Parts parts = TxEnvelope.read(tx, sourceVersion);
      ConwayBlockBody.requireHistoricalTxDecodes(parts.body(), parts.witnessSet(), sourceVersion);
    } catch (RuntimeException notOfItsEra) {
      return new Rejected(
          "not a "
              + HISTORICAL_ERA_NAMES.get(sourceEra)
              + " transaction: "
              + (notOfItsEra.getMessage() != null ? notOfItsEra.getMessage() : notOfItsEra));
    }
    boolean dijkstra = tipEra == HardForkApplyTxErrCodec.DIJKSTRA_ERA_INDEX;
    try {
      StrictWireValidation.enforceStandalone(tx, strictWireEnforce && !dijkstra);
      Tx.decode(
          tx,
          dijkstra ? DIJKSTRA_PROTOCOL_MAJOR : Math.max(decodeFloorMajor, protocolMajor),
          activeTxAdmissionSeam());
    } catch (RuntimeException | StackOverflowError undecodable) {
      return Rejected.wrongEra(
          mismatch,
          "its bytes do not decode as a tip-era transaction: "
              + (undecodable.getMessage() != null ? undecodable.getMessage() : undecodable));
    } finally {
      activeTxAdmissionSeam().clearDecodeCache();
    }
    return admit(tx, localOrigin);
  }

  /**
   * As {@link #admit(byte[])}, tagging whether the transaction originated from a <b>local</b> N2C
   * submission ({@code localOrigin=true} — the operator's own {@code cardano-cli}) or was
   * <b>relayed</b> from a peer ({@code false}). The tag only affects diffusion of a relaxed
   * mempool: a local-origin tx is diffused even without full validation (relaxed mode's documented
   * purpose), whereas a relayed tx stays gated on full validation. Validation/admission is
   * otherwise identical. Re-submitting an already-held tx is refused as upstream's MEMPOOL rule
   * refuses it (CN78, {@link #isHeldDuplicate}); there is no origin upgrade.
   */
  /**
   * F4: when {@link #capacityBackpressureArmed} and the pool is full, a valid candidate parks
   * off-monitor (see {@link #parkForSpace}) instead of evicting or refusing, and is re-judged from
   * scratch on every wake (a removal signal, a spurious wake, or an already-moved {@link
   * #spaceGeneration}) — ending by success, ledger reject, the {@link #setBackpressureWaitMillis}
   * timeout, or {@link #shutdown}. Each attempt runs fully under the monitor and returns either a
   * final verdict or the internal {@link #NEEDS_SPACE} marker, which never escapes this method.
   */
  public Result admit(byte[] standaloneTxCbor, boolean localOrigin) {
    long deadlineNanos = backpressureDeadlineNanos();
    for (; ; ) {
      // Read BEFORE the attempt: any removal whose signalSpace() lands after this read (including
      // between the attempt's monitor release and the park) moves the generation, so
      // parkForSpace re-judges at once instead of missing the wake. See spaceGeneration.
      long observedGeneration = spaceGeneration;
      Result attempt = admitAttempt(standaloneTxCbor, localOrigin);
      if (attempt != NEEDS_SPACE) {
        return attempt;
      }
      Runnable hook = beforeParkHook;
      if (hook != null) {
        hook.run();
      }
      switch (parkForSpace(deadlineNanos, observedGeneration)) {
        case REJUDGE -> {
          // Re-judge the candidate from scratch under the monitor.
        }
        case TIMED_OUT -> {
          synchronized (this) {
            return observed(
                standaloneTxCbor,
                null,
                new Rejected(
                    "mempool full: timed out after "
                        + backpressureWaitMillis
                        + " ms waiting for space (capacity back-pressure)"),
                TxObserver.Verdict.RESOURCE);
          }
        }
        case SHUT_DOWN -> {
          synchronized (this) {
            boolean interrupted = Thread.currentThread().isInterrupted();
            return observed(
                standaloneTxCbor,
                null,
                new Rejected(
                    interrupted
                        ? "mempool admission wait interrupted while waiting for space"
                            + " (capacity back-pressure)"
                        : "mempool is shutting down: admission wait ended (capacity"
                            + " back-pressure)"),
                TxObserver.Verdict.RESOURCE);
          }
        }
      }
    }
  }

  /** Reason suffix marking the CN78 held-duplicate refusal; see {@link #isHeldDuplicate}. */
  private static final String HELD_DUPLICATE_SUFFIX = " (already held in the mempool)";

  /**
   * CN78: the refusal of a transaction whose txid the mempool already holds — the MEMPOOL rule's
   * {@code ConwayMempoolFailure "All inputs are spent. Transaction has probably already been
   * included"} (cardano-ledger {@code Conway/Rules/Mempool.hs:121-123}), which upstream reaches
   * because the held copy spent every input in the mempool's ledger view.
   */
  private static Rejected heldDuplicateRejection(String idHex) {
    return new Rejected(
        ConwayApplyTxErr.MempoolFailure.ALL_INPUTS_SPENT + " in tx " + idHex + HELD_DUPLICATE_SUFFIX,
        Optional.of(
            new ConwayApplyTxErr.MempoolFailure(ConwayApplyTxErr.MempoolFailure.ALL_INPUTS_SPENT)));
  }

  /**
   * Whether {@code r} is the CN78 refusal of a transaction already held. A TxSubmission2 consumer
   * treats it as upstream treats a body whose txid is already in the mempool (State.hs {@code
   * handleReceivedTxs}: dropped as late, never offered to the mempool as a rejection).
   */
  public static boolean isHeldDuplicate(Rejected r) {
    return r.reason().endsWith(HELD_DUPLICATE_SUFFIX)
        && r.structured().orElse(null) instanceof ConwayApplyTxErr.MempoolFailure;
  }

  private Result admitAttempt(byte[] standaloneTxCbor, boolean localOrigin) {
    try {
      // NET-11: one SHA-256 over the raw bytes per admission, shared by the duplicate fast path
      // and the post-validation recording below.
      String rawTxHashHex =
          standaloneTxCbor.length <= MAX_TX_BYTES ? HEX.formatHex(sha256(standaloneTxCbor)) : null;
      // NET-11: duplicate resubmissions of an already-held transaction skip decode entirely.
      // The tx-id is known from the raw-payload cache, so one hash replaces CBOR decode plus
      // witness pre-verification. The outcome is exactly the idempotent path below: the
      // quarantine and size gates still apply, membership is re-checked under the monitor
      // (the entry may have been evicted since), and a miss falls through to the normal path.
      if (!(fullValidation && !sigmaDependentStateReady.getAsBoolean())
          && standaloneTxCbor.length <= MAX_TX_BYTES) {
        byte[] duplicateTxId = duplicateTxIdOf(rawTxHashHex);
        if (duplicateTxId != null && hasTxLockFree(duplicateTxId)) {
          synchronized (this) {
            evictExpiredLocked(false); // an expired held copy is not a duplicate to re-accept
            String idHex = HEX.formatHex(duplicateTxId);
            if (accepted.containsKey(idHex)) {
              // CN78: upstream's MEMPOOL rule refuses a transaction whose inputs are all spent in
              // the mempool's own ledger view, which a held copy guarantees: ConwayMempoolFailure
              // "All inputs are spent...". No local-origin upgrade: upstream has no origin notion.
              return observed(
                  standaloneTxCbor,
                  duplicateTxId,
                  heldDuplicateRejection(idHex),
                  TxObserver.Verdict.INVALID);
            }
          }
        }
      }
      // T22: each monitor section runs the admission decision, then republishes the lock-free forge
      // snapshot exactly once (guarded so a rejection, which does not mutate `accepted`, is a
      // no-op).
      // The single choke point avoids an O(n) republish per eviction/rebuild step inside a
      // decision.
      //
      // Z-WITDOS: perform standalone CBOR decoding, canonical envelope normalization, and Ed25519 /
      // Byron witness verification outside `synchronized (this)` so malformed CBOR or expensive
      // signature verification cannot stall concurrent admissions, queries, or block adoption.
      boolean sampledDijkstra = false;
      boolean sampledStrictWire = false;
      int sampledMajor = 0;
      TxAdmissionSeam sampledSeam = null;
      Tx preDecoded = null;
      RuntimeException preDecodeError = null;
      Witnessing.Preverified preverified = null;
      if (!(fullValidation && !sigmaDependentStateReady.getAsBoolean())
          && standaloneTxCbor.length <= MAX_TX_BYTES) {
        preDecodeAttempts.incrementAndGet();
        sampledDijkstra = dijkstraTip.getAsBoolean();
        sampledStrictWire = strictWireEnforce;
        sampledMajor =
            sampledDijkstra ? DIJKSTRA_PROTOCOL_MAJOR : Math.max(decodeFloorMajor, protocolMajor);
        sampledSeam = activeTxAdmissionSeam();
        try {
          StrictWireValidation.enforceStandalone(
              standaloneTxCbor, sampledStrictWire && !sampledDijkstra);
          Tx decoded = Tx.decode(standaloneTxCbor, sampledMajor, sampledSeam);
          // B1: the submitted is_valid flag is preserved, never normalised here. Admission
          // judges it against the local phase-2 verdict (ValidationTagMismatch on a mismatch),
          // so by the time a transaction is stored the flag is confirmed, not trusted. The
          // vkey pre-verification below is flag-independent (every witness signs the body).
          decoded = sampledDijkstra ? decoded.asDijkstraShape() : decoded.asConwayShape();
          byte[] txId = decoded.transaction().txId();
          ProtocolParams sampledPParams = pparams;
          long maxPreverifyBytes =
              sampledPParams != null && sampledPParams.maxTxSize() > 0
                  ? Math.min(maxBytes, Math.min(MAX_TX_BYTES, sampledPParams.maxTxSize()))
                  : Math.min(maxBytes, MAX_TX_BYTES);
          if (standaloneTxCbor.length <= maxPreverifyBytes
              && decoded.size() <= maxPreverifyBytes
              && !hasTxLockFree(txId)
              && decoded.witnessSet().vkeyWitnesses().size() <= MAX_WITNESSES) {
            preverified =
                Witnessing.preverify(
                    txId, decoded.witnessSet(), MAX_WITNESSES, bootstrapWitnessEnforce);
          }
          preDecoded = decoded;
        } catch (RuntimeException e) {
          preDecodeError = e;
        } catch (StackOverflowError deep) {
          preDecodeError = decodeOverflowed(deep, standaloneTxCbor.length); // DEEP-STACK
        }
      }
      final boolean fSampledDijkstra = sampledDijkstra;
      final boolean fSampledStrictWire = sampledStrictWire;
      final int fSampledMajor = sampledMajor;
      final TxAdmissionSeam fSampledSeam = sampledSeam;
      final Tx fPreDecoded = preDecoded;
      final RuntimeException fPreDecodeError = preDecodeError;
      //
      // M-GOD2: a Plutus candidate that reaches phase-2 in the first section is not evaluated
      // there.
      // The section captures what the scripts can read, backs out through the ordinary state-
      // preserving rejection paths, and releases the monitor; the CEK then runs on this thread with
      // the monitor free, and the second section repeats the decision, committing the verdict only
      // if the capture still describes the state (validatePhase2). Before this, every other mempool
      // operation — the adopt path's pruneConfirmed above all — queued behind script execution:
      // under a 4-thread Plutus flood one pruneConfirmed waited p50 0.35-0.96 s, max 3.7 s.
      Phase2Job job;
      synchronized (this) {
        phase2DeferArmed = true;
        try {
          Result result =
              Witnessing.withPreverified(
                  preverified,
                  () ->
                      admitInternal(
                          standaloneTxCbor,
                          rawTxHashHex,
                          localOrigin,
                          fSampledDijkstra,
                          fSampledStrictWire,
                          fSampledMajor,
                          fSampledSeam,
                          fPreDecoded,
                          fPreDecodeError));
          job = deferredPhase2;
          if (job == null) {
            return result; // no phase-2 work was deferred: the decision above is final
          }
        } finally {
          phase2DeferArmed = false;
          deferredPhase2 = null;
          refreshForgeSnapshot();
        }
      }
      Phase2Verdict verdict = job.evaluate(); // the CEK, off the monitor
      synchronized (this) {
        if (verdict == null) {
          phase2Reevaluations++; // the evaluator read outside the capture: judge under the monitor
        }
        if (verdict != null) {
          precomputedPhase2.put(HEX.formatHex(verdict.txId()), verdict);
        }
        try {
          return Witnessing.withPreverified(
              preverified,
              () ->
                  admitInternal(
                      standaloneTxCbor,
                      rawTxHashHex,
                      localOrigin,
                      fSampledDijkstra,
                      fSampledStrictWire,
                      fSampledMajor,
                      fSampledSeam,
                      fPreDecoded,
                      fPreDecodeError));
        } finally {
          precomputedPhase2.clear();
          refreshForgeSnapshot();
        }
      }
    } finally {
      activeTxAdmissionSeam().clearDecodeCache();
    }
  }

  private Result admitInternal(
      byte[] standaloneTxCbor,
      String rawTxHashHex,
      boolean localOrigin,
      boolean sampledDijkstra,
      boolean sampledStrictWire,
      int sampledMajor,
      TxAdmissionSeam sampledSeam,
      Tx preDecoded,
      RuntimeException preDecodeError) {
    AdmissionCostProbe.enter(AdmissionCostProbe.Phase.PREAMBLE); // WS74-B: default-off probe
    // Prompt TTL eviction: judge the candidate against a held set with nothing expired in it. The
    // caller's finally republishes the forge snapshot.
    evictExpiredLocked(false);
    shadowLocalOrigin = localOrigin; // B4: read by validateForAdmission, nothing else
    if (fullValidation && !sigmaDependentStateReady.getAsBoolean()) {
      return observed(
          standaloneTxCbor,
          null,
          new Rejected("σ-dependent ledger state is quarantined pending deterministic refold"),
          TxObserver.Verdict.RESOURCE);
    }
    // POOL-6: reject an oversized blob before spending decode/validation effort on it. The mux caps
    // a single message at 16 MiB; a valid Conway tx is at most maxTxSize (tens of KB), so a 1 MiB
    // ceiling is far above any real tx yet bounds wasted work on a hostile submission.
    if (standaloneTxCbor.length > MAX_TX_BYTES) {
      return observed(
          standaloneTxCbor,
          null,
          new Rejected(
              "transaction too large ("
                  + standaloneTxCbor.length
                  + " > "
                  + MAX_TX_BYTES
                  + " bytes)"),
          TxObserver.Verdict.RESOURCE);
    }
    boolean dijkstra = dijkstraTip.getAsBoolean();
    int major = decodeMajor();
    TxAdmissionSeam seam = activeTxAdmissionSeam();
    boolean preDecodeMatches =
        (preDecoded != null || preDecodeError != null)
            && dijkstra == sampledDijkstra
            && strictWireEnforce == sampledStrictWire
            && major == sampledMajor
            && seam == sampledSeam;
    Tx tx;
    if (preDecodeMatches) {
      if (preDecodeError != null) {
        return observed(
            standaloneTxCbor,
            null,
            new Rejected("malformed transaction: " + preDecodeError.getMessage()),
            TxObserver.Verdict.MALFORMED);
      }
      tx = preDecoded;
    } else {
      try {
        // H-06: inspect the verbatim Conway envelope before the ordinary decoder normalises or
        // discards validity-relevant wire shapes. The owner gate is explicitly default-off. A
        // Dijkstra tip is excluded: its native codec remains a staged capability, not a Conway rule
        // enforcement target (M-06/M-07 deferral).
        StrictWireValidation.enforceStandalone(standaloneTxCbor, strictWireEnforce && !dijkstra);
        // The redeemer-container rule is part of this decode, at the decoder major (the
        // birth-era floor above the enacted major: upstream decodes by era). From decoder 9 a
        // present container must be non-empty; at 12 the list form is refused. Not a second walk.
        tx = Tx.decode(standaloneTxCbor, major, seam);
      } catch (RuntimeException e) {
        return observed(
            standaloneTxCbor,
            null,
            new Rejected("malformed transaction: " + e.getMessage()),
            TxObserver.Verdict.MALFORMED);
      } catch (StackOverflowError deep) {
        // DEEP-STACK: nothing is written before this decode but the TTL eviction, which is
        // complete, so the candidate is refused exactly as the pre-decode refuses it.
        return observed(
            standaloneTxCbor,
            null,
            new Rejected(
                "malformed transaction: "
                    + decodeOverflowed(deep, standaloneTxCbor.length).getMessage()),
            TxObserver.Verdict.MALFORMED);
      }
    }
    // B1: the submitted is_valid flag is kept as decoded and judged by validate() against the
    // local phase-2 verdict — upstream's mempool runs UTXOS with the submitted IsValid and answers
    // a mismatch with ValidationTagMismatch at admission (FailedUnexpectedly when the scripts fail
    // under is_valid=true, PassedUnexpectedly when they pass under is_valid=false). A declared
    // false whose scripts genuinely fail is the collateral case: it is admitted and held with
    // valid=false, diffused with the flag intact, and forged with its index in
    // invalid_transactions (BlockForge.body / ForgeLoop already write that index from
    // RawTx.valid). The M-ISVALID threat — a peer marking a VALID transaction invalid so the forge
    // self-orphans — stays closed because a mismatch is refused, never stored.
    //
    // A Dijkstra tip still refuses is_valid=false outright: the Dijkstra mempool envelope has no
    // top-level flag (the #120 reshape would drop it from the stored bytes), so there is no
    // faithful representation to hold, diffuse or forge. validate() enforces the same refusal, so
    // this is only the early, pre-capacity form of it.
    if (!tx.valid() && dijkstra) {
      return observed(
          standaloneTxCbor,
          tx.transaction().txId(),
          new Rejected(
              "standalone transaction declares is_valid=false, which a Dijkstra tip cannot hold"),
          TxObserver.Verdict.INVALID);
    }
    if (!preDecodeMatches) {
      // WS71 C3 (reports/ENV-SECURITY.md): store the canonical envelope of the tip's era, rebuilt
      // from the verbatim parts — Conway [body, wits, is_valid, aux] (Alonzo/Tx.hs:496-513),
      // Dijkstra [body, wits, aux] (Dijkstra/Tx.hs:391-398, the flag OmitC). The flag value is the
      // submitted one; validate() below confirms it matches the local phase-2 verdict before
      // anything is stored, so a mismatch never reaches the held set.
      if (dijkstra) {
        tx = tx.asDijkstraShape();
      } else {
        tx = tx.asConwayShape();
      }
    }
    // Finding 2: pin the withdrawal amount test NOW, while the reference scripts this transaction
    // draws on are still resolvable. See Tx.withWithdrawalRule for why it cannot be recomputed at
    // re-check time.
    tx = tx.withWithdrawalRule(withdrawalRuleFor(tx));
    byte[] txId = tx.transaction().txId();
    rememberDuplicate(rawTxHashHex, txId);
    if (accepted.containsKey(HEX.formatHex(txId))) {
      // CN78: already held — refuse as upstream's MEMPOOL rule does (see the fast path in
      // admitAttempt); on a Dijkstra tip the codec renders it as AllInputsAreSpent (Sum 3).
      return observed(
          standaloneTxCbor,
          txId,
          heldDuplicateRejection(HEX.formatHex(txId)),
          TxObserver.Verdict.INVALID);
    }
    // POOL-01: admission is a PURE decision over the current state — the candidate is validated
    // BEFORE any eviction, and a rejection leaves the mempool bit-for-bit unchanged (membership,
    // the
    // working overlay, the byte count, and origin/age metadata). Eviction (the #135 anti-wedge)
    // runs
    // only once the candidate has PASSED, and in full mode it rebuilds the working overlay so an
    // evicted transaction's outputs cannot linger and be spent by a later child. This closes the
    // two
    // POOL-01 hazards: (i) an unauthenticated eviction primitive (evict valid txs, then reject an
    // invalid one), and (ii) a stale overlay after eviction.
    //
    // Fix 2 (tx-count shed-cap): an O(1) check (accepted.size() is a LinkedHashMap size read) —
    // the common non-eviction path below stays O(1), no scan happens unless the cap is actually
    // exceeded. When it IS exceeded, the fast fits-without-eviction path is skipped so both
    // eviction
    // branches below (full-validation and relaxed) get a chance to shed a non-local tx for room.
    if (loweredBudget) {
      if (bytes <= maxBytes) {
        loweredBudget = false; // drained back within the lowered budget: ordinary rules resume
      } else {
        // w45a: held txs above a recompute-lowered budget stay; admission is refused, not evicting.
        if (!capacityBackpressure) {
          return observed(
              standaloneTxCbor,
              txId,
              new Rejected("mempool byte budget exceeded (" + maxBytes + ")"),
              TxObserver.Verdict.RESOURCE);
        }
        // F4 armed: fall through — a drain may restore room, and the probe below judges validity
        // before any wait, so an invalid candidate is still promptly ledger-rejected.
      }
    }
    boolean overCountCap = maxTxCount > 0 && accepted.size() >= maxTxCount;
    // CN19: the exUnits / reference-script dimensions (2x block maximum). Over-budget is a hard
    // reject (the stock node answers MempoolFull); with F4 armed it waits for space like bytes.
    boolean extraFits = fitsExtraDimensions(tx);
    if (!extraFits && !capacityBackpressure) {
      return observed(
          standaloneTxCbor,
          txId,
          new Rejected(EXTRA_BUDGET_REJECTION),
          TxObserver.Verdict.RESOURCE);
    }
    if (bytes + measure(tx) <= maxBytes && !overCountCap && extraFits) {
      // Fits without eviction. validate() runs every check before mutating the working overlay, so
      // a
      // rejection leaves the overlay — and all other state — untouched; on success it applies the
      // candidate's UTxO delta, which store() then records. No eviction is ever attempted here.
      Optional<Result> rejected = rejectionOf(tx, txId, standaloneTxCbor);
      if (rejected.isPresent()) {
        return rejected.get();
      }
      AdmissionCostProbe.enter(AdmissionCostProbe.Phase.COMMIT);
      store(tx, txId, localOrigin);
      return observed(standaloneTxCbor, txId, new Accepted(txId), TxObserver.Verdict.ACCEPTED);
    }
    // F4: when armed the pool never evicts and never refuses for space. A candidate that fits
    // was admitted above; a candidate that can never fit is still rejected; anything else is
    // validity-probed first — an invalid candidate is promptly ledger-rejected — and otherwise
    // reported as NEEDS_SPACE, so the caller parks off-monitor and re-judges from scratch on
    // each wake. The F5 removal batches below are untouched: while armed no admission evicts,
    // so they fire only for genuine drains.
    if (capacityBackpressure) {
      if (measure(tx) > maxBytes) {
        return observed(
            standaloneTxCbor,
            txId,
            new Rejected("mempool byte budget exceeded (" + maxBytes + ")"),
            TxObserver.Verdict.RESOURCE);
      }
      if (fullValidation && validationBase != null) {
        // Probe on a scratch overlay (no eviction, no commit): valid becomes NEEDS_SPACE, any
        // reject is final. See admitWithEviction.
        return admitWithEviction(tx, txId, localOrigin, standaloneTxCbor, true);
      }
      // Relaxed (witness-only) mode has no overlay to mutate, so the ordinary validation probe
      // already leaves the pool untouched: invalid is final, valid waits.
      Optional<Result> rejected = rejectionOf(tx, txId, standaloneTxCbor);
      if (rejected.isPresent()) {
        return rejected.get();
      }
      return NEEDS_SPACE;
    }
    // The "pure count-cap" case every CapacityPolicy generation governs: at the tx-count cap with
    // the byte budget still fitting. Byte-budget pressure is the #135 anti-wedge's business and
    // never reaches the policy.
    boolean pureCountCap = overCountCap && bytes + measure(tx) <= maxBytes;
    // Either the byte budget or the tx-count cap (or both) requires making room. Full-validation
    // mode must rebuild the working overlay from the surviving set, so it decides on a scratch
    // overlay and commits only once the candidate has passed (failure modes i and ii); the whole
    // decision — including the count-cap shed — is in admitWithEviction.
    if (fullValidation && validationBase != null) {
      // The pure count-cap case is decided by the CapacityPolicy chain (I6 → I5 → I3 → I1) BEFORE
      // admitWithEviction copies the pool, hex-scans every held txid, replays each held input
      // against the live base and rebuilds the commit — all under this monitor (~420 rejections/s
      // during the 2026-08-29 all-local flood, convoying against the revalidate holds). Only the
      // PURE count-cap case reaches the policy: a candidate that does not fit the BYTE budget
      // still takes the eviction path below (the #135 anti-wedge), whose origin-blind byte
      // eviction can change what survives the count shed. See CapacityPolicy for each
      // generation's rationale, its SUPERSEDES order, and why the I3 exit is byte-identical to
      // the slow path it shortcuts.
      if (pureCountCap) {
        switch (capacityPolicy.decide(poolView, CapacityPolicy.Path.FULL)) {
          case SHED_INCREMENTAL -> {
            // I6: evict the oldest shed-eligible tx plus its dependent closure in O(closure), or
            // degrade to the I5-style bounded reject — never to the O(pool) legacy shed.
            return admitAtCapShedOldest(tx, txId, localOrigin, standaloneTxCbor);
          }
          case REJECT -> {
            // I5 armed, or I3: nothing is shed-eligible, so the slow path would reject too.
            return observed(
                standaloneTxCbor, txId, countCapRejected(), TxObserver.Verdict.RESOURCE);
          }
          case EVICT_LEGACY -> {
            // No generation claims the case — fall through to the O(pool) shed below.
          }
        }
      }
      return admitWithEviction(tx, txId, localOrigin, standaloneTxCbor, false);
    }
    // Relaxed (witness-only) mode has no UTxO overlay, so a simple validate-then-evict is correct
    // and
    // state-preserving on reject: reject outright if the candidate alone can never fit (so eviction
    // is never attempted for a doomed submission), then validate first (a reject evicts nothing),
    // and
    // only then evict to make room. tx.size() <= maxBytes here, so the byte evictToFit below
    // succeeds.
    if (measure(tx) > maxBytes) {
      return observed(
          standaloneTxCbor,
          txId,
          new Rejected("mempool byte budget exceeded (" + maxBytes + ")"),
          TxObserver.Verdict.RESOURCE);
    }
    // The pure count-cap case, relaxed-mode twin of the full-mode decision above: the same
    // CapacityPolicy chain, asked on the RELAXED path. I3 deliberately defers there — relaxed mode
    // runs its no-victim test AFTER validation (in the legacy shed below), so an invalid candidate
    // is still rejected as INVALID rather than RESOURCE — leaving I6, then I5, to claim the case.
    if (pureCountCap) {
      switch (capacityPolicy.decide(poolView, CapacityPolicy.Path.RELAXED)) {
        case SHED_INCREMENTAL -> {
          return admitAtCapShedRelaxed(tx, txId, localOrigin, standaloneTxCbor);
        }
        case REJECT -> {
          return observed(standaloneTxCbor, txId, countCapRejected(), TxObserver.Verdict.RESOURCE);
        }
        case EVICT_LEGACY -> {
          // No generation claims the case — validate, then shed/evict below, exactly as before.
        }
      }
    }
    Optional<Result> rejected = rejectionOf(tx, txId, standaloneTxCbor);
    if (rejected.isPresent()) {
      return rejected.get();
    }
    // Fix 2: shed for the tx-count cap FIRST — a pure decide-then-commit step (selectVictims
    // only reads; the removal loop runs only once feasibility is confirmed), so an infeasible shed
    // (only local-origin txs held) rejects the candidate with nothing evicted yet. Runs before the
    // byte-cap evictToFit below so a partial count-shed never happens for a doomed candidate.
    if (overCountCap) {
      int needed = (int) Math.max(0, accepted.size() - (maxTxCount - 1));
      // PERF-15: no non-local entry exists ⇒ no victim can be found ⇒ reject WITHOUT copying and
      // scanning the whole pool. Under the all-local flood this cap exists for, that copy was pure
      // waste on the hot rejection path.
      if (!hasSheddableVictim()) {
        return observed(standaloneTxCbor, txId, countCapRejected(), TxObserver.Verdict.RESOURCE);
      }
      List<Tx> ordered = new ArrayList<>(accepted.values()); // oldest-first; O(mempool), shed-only
      List<String> victims = selectVictims(ordered, needed);
      if (victims.size() < needed) {
        return observed(standaloneTxCbor, txId, countCapRejected(), TxObserver.Verdict.RESOURCE);
      }
      // F5: the shed victims are also reported to the count listener as one removal batch
      // (locli-visible as Mempool.RemoveTxs), fired below at the post-shed size.
      boolean traceCounts = countTraceLive();
      ArrayList<byte[]> shedIds = null;
      for (String victimId : victims) {
        Tx evicted = removeAccepted(victimId);
        // I1: a beyond-reserve local victim clears its origin mark. The removal doubles as the
        // origin read for the trace throttle: a LOCAL victim always logs (LF-7's whole purpose).
        boolean wasLocal = localOriginIds.remove(victimId);
        diffusedIds.remove(victimId);
        unstampAdmitted(victimId);
        if (traceCounts && evicted != null) {
          shedIds = noteCount(shedIds, evicted);
        }
        bytes -= measure(evicted);
        if (TRACE && (wasLocal || capacityEvictTraces.due())) {
          trace("EVICT txid=" + shortId(victimId) + " (tx-count cap) size→" + accepted.size());
        }
      }
      // One removal batch for the shed set; the admit observer then reports the candidate's own
      // AddedTx. A no-op when nothing was shed or untraced.
      fireRemoved(shedIds);
    }
    // ZD129: the eviction cap can leave the pool over budget; storing then would commit the
    // overflow. Refuse, exactly as admitWithEviction does for the same condition.
    if (!evictToFit(measure(tx))) {
      return observed(
          standaloneTxCbor,
          txId,
          new Rejected("mempool byte budget exceeded (" + maxBytes + ")"),
          TxObserver.Verdict.RESOURCE);
    }
    store(tx, txId, localOrigin);
    return observed(standaloneTxCbor, txId, new Accepted(txId), TxObserver.Verdict.ACCEPTED);
  }

  // ----- B4 (count only): the parameter shadow seam -----

  /** Null unless a parameter shadow is attached. Read once per admission; never written there. */
  private volatile ParamShadow paramShadow;

  /** Origin of the admission in progress. Guarded by the monitor; read by the shadow hook only. */
  private boolean shadowLocalOrigin;

  /**
   * The reference-script total {@link #validate} last measured, -1 when it measured none. Guarded
   * by the monitor; written by two lines in the validate path, read by the shadow hook only.
   */
  private long shadowRefScriptsBytes = -1L;

  /**
   * Attach (or, with {@code null}, detach) the B4 observer. It sees the first-time admission
   * verdicts after they are made and cannot change them (see {@link ParamShadow}).
   */
  public void setParamShadow(ParamShadow shadow) {
    this.paramShadow = shadow;
  }

  /**
   * {@link #validate} for a NEW admission, plus one sample for the {@link ParamShadow}. The verdict
   * is {@code validate}'s, returned untouched. With no shadow attached (the default) this is a
   * volatile read and the call. The first pass of a Plutus transaction, which defers phase 2 and is
   * decided by the second pass, produces no sample; neither does a relaxed mempool.
   */
  private Optional<Reject> validateForAdmission(Tx tx) {
    ParamShadow shadow = paramShadow;
    if (shadow == null || !fullValidation || validator == null) {
      return validate(tx);
    }
    long t0 = System.nanoTime();
    Map<Transaction.Input, UtxoEntry> resolved = Map.of();
    try {
      // Taken BEFORE the verdict: on success the transaction's inputs are spent in `working`.
      // Only a transaction with redeemers, certificates or proposals needs them (collateral,
      // script integrity, deposit conservation).
      if (!tx.witnessSet().redeemers().isEmpty()
          || !tx.transaction().certificates().certs().isEmpty()
          || !tx.transaction().governanceProposals().isEmpty()) {
        Map<Transaction.Input, UtxoEntry> found = new HashMap<>();
        for (Transaction.Input in : tx.transaction().readInputs()) {
          UtxoEntry e = working.get(in);
          if (e != null) {
            found.put(in, e);
          }
        }
        for (Transaction.Input in : tx.transaction().collateral().inputs()) {
          UtxoEntry e = working.get(in);
          if (e != null) {
            found.put(in, e);
          }
        }
        resolved = Collections.unmodifiableMap(found);
      }
    } catch (RuntimeException capture) {
      resolved = Map.of(); // the shadow judges without them; the verdict is unaffected
    }
    shadowRefScriptsBytes = -1L;
    ProtocolParams real = pparams;
    long captureNanos = System.nanoTime() - t0;
    Optional<Reject> verdict = validate(tx);
    if (verdict.isPresent() && verdict.get() == PHASE2_DEFERRED) {
      return verdict; // decided by the second pass
    }
    try {
      shadow.offer(
          new ParamShadow.Sample(
              tx,
              real,
              effectiveSlot(),
              effectiveProtocolMajor(),
              networkId,
              verdict.isEmpty(),
              verdict.map(Reject::message).orElse(null),
              shadowLocalOrigin,
              shadowRefScriptsBytes,
              resolved,
              captureNanos));
    } catch (RuntimeException ignored) {
      // the observer cannot change the verdict
    }
    return verdict;
  }

  /**
   * POOL-01 helper: run {@link #validate} and, on a rejection, build the <em>observed</em> {@link
   * Rejected} result; {@link Optional#empty()} means the candidate is admissible. Shared by the
   * no-eviction and relaxed-eviction admit paths so both surface a rejection identically (observer
   * verdict + structured error). validate() runs all checks before mutating, so a rejection leaves
   * the working overlay and every other field untouched. Runs under the monitor.
   */
  private Optional<Result> rejectionOf(Tx tx, byte[] txId, byte[] rawTx) {
    try {
      Optional<Reject> reason = validateForAdmission(tx);
      if (reason.isPresent()) {
        return Optional.of(
            observed(
                rawTx,
                txId,
                new Rejected(
                    reason.get().message(), reason.get().structured(), reason.get().additional()),
                TxObserver.Verdict.INVALID));
      }
      return Optional.empty();
    } catch (RuntimeException e) {
      return Optional.of(
          observed(
              rawTx,
              txId,
              new Rejected("internal validation error: " + e.getMessage()),
              TxObserver.Verdict.INVALID));
    }
  }

  /**
   * POOL-01 full-validation admission under capacity pressure (#135), computed as a pure decision
   * and committed atomically. The candidate is validated against a SCRATCH overlay carrying only
   * the survivors of an oldest-first eviction; instance state (the held set, working overlay, byte
   * count, TTL/origin metadata) is not mutated until the candidate passes, so a rejection evicts
   * nothing and preserves the mempool bit-for-bit (failure mode i). On success the scratch overlay
   * — a fresh replay of the survivors plus the candidate over the live base — becomes the working
   * overlay, so an evicted transaction's outputs cannot linger (failure mode ii). It prefers a
   * hard-reject over displacing a transaction the candidate depends on: if room can only be freed
   * by evicting an ancestor of the candidate, the candidate fails validation against the survivor
   * overlay and is rejected, leaving the held set intact. Runs under the caller's monitor (invoked
   * only from {@link #admit}).
   *
   * <p>F4 probe ({@code probe=true}, only when capacity back-pressure is armed): the same decision
   * with no eviction and no commit. Survivors are everything held — the verdict must not depend on
   * an eviction this path will never commit — and step 4 restores the live state and reports {@link
   * #NEEDS_SPACE} instead of committing. Any reject (can-never-fit, or the candidate's own
   * invalidity) is final, exactly as the committing path judges it.
   */
  private Result admitWithEviction(
      Tx tx, byte[] txId, boolean localOrigin, byte[] rawTx, boolean probe) {
    AdmissionCostProbe.enter(AdmissionCostProbe.Phase.LEGACY_SHED); // WS74-B: default-off probe
    // 1. Choose the survivor suffix: evict the oldest held txs (arrival order) until the rest plus
    //    the candidate fit the byte budget. Computed over locals — nothing is mutated yet.
    List<Tx> held = new ArrayList<>(accepted.values()); // oldest first
    List<Tx> byteSurvivors;
    if (probe) {
      // F4 probe: nothing is evicted, so the candidate is judged against everything held. Only
      // a candidate that alone exceeds the budget can never fit, whatever drains.
      if (measure(tx) > maxBytes) {
        return observed(
            rawTx,
            txId,
            new Rejected("mempool byte budget exceeded (" + maxBytes + ")"),
            TxObserver.Verdict.RESOURCE);
      }
      byteSurvivors = held;
    } else {
      long survivorBytes = bytes;
      int firstSurvivor = 0;
      while (firstSurvivor < held.size() && survivorBytes + measure(tx) > maxBytes) {
        survivorBytes -= measure(held.get(firstSurvivor));
        firstSurvivor++;
      }
      if (survivorBytes + measure(tx) > maxBytes) {
        // Even evicting the whole mempool cannot fit the candidate (it alone exceeds the budget).
        return observed(
            rawTx,
            txId,
            new Rejected("mempool byte budget exceeded (" + maxBytes + ")"),
            TxObserver.Verdict.RESOURCE);
      }
      byteSurvivors = held.subList(firstSurvivor, held.size()); // oldest-first, byte-fit
    }

    // 1b. Fix 2 (tx-count shed-cap): if the byte-fit survivor count (plus the candidate) still
    //     exceeds maxTxCount, shed further — under the shed policy: non-local (relayed)
    //     transactions only by default; with the I1 local-shed reserve armed, also local
    //     transactions beyond the reserve, diffused-first then oldest-first (selectVictims).
    //     Computed over locals — nothing is mutated yet; the actual removal happens implicitly in
    //     step 2 below by excluding these ids from the replay, and commitEvictionAdmit (step 4)
    //     prunes their metadata alongside any byte-evicted / cascade-dropped survivor.
    Set<String> countVictimIds = Set.of();
    // F4 probe: no count shed either — the re-judge after a drain sees the smaller pool itself.
    if (!probe && maxTxCount > 0 && byteSurvivors.size() + 1 > maxTxCount) {
      int needed = (int) (byteSurvivors.size() + 1L - maxTxCount);
      List<String> victims = selectVictims(byteSurvivors, needed);
      if (victims.size() < needed) {
        // Not enough non-local survivors to shed — evicting a local tx is never allowed, so the
        // candidate is rejected outright. Nothing has been mutated: `held`/`byteSurvivors` are
        // local copies, so the mempool is left bit-for-bit unchanged (POOL-01 hazard i).
        return observed(rawTx, txId, countCapRejected(), TxObserver.Verdict.RESOURCE);
      }
      countVictimIds = Set.copyOf(victims);
    }

    // 2. Replay the byte+count survivors over the live base into a scratch overlay,
    // cascade-dropping
    //    any survivor orphaned by an evicted ancestor (its inputs no longer resolve). These txs
    //    already passed full validation, so only input-resolvability is re-checked here — no
    //    crypto/fee/etc.
    OverlayUtxoMap scratch = new OverlayUtxoMap(validationBase);
    List<Tx> kept = new ArrayList<>(byteSurvivors.size());
    for (Tx survivor : byteSurvivors) {
      if (countVictimIds.contains(HEX.formatHex(survivor.transaction().txId()))) {
        continue; // shed for the tx-count cap (a local one only beyond the I1 reserve — step 1b)
      }
      if (resolves(survivor, scratch)) {
        applyDeltaTo(scratch, survivor);
        kept.add(survivor);
      }
      // else: orphaned by an evicted ancestor — cascade-drop (do not replay its delta).
    }

    // 3. Validate the candidate against the survivor overlay. Point the instance validator/working
    // at
    //    the scratch so validate() (including phase-2) runs against exactly the survivor set; keep
    // it
    //    on acceptance (it becomes the committed overlay), restore it on rejection — which must be
    //    fully state-preserving, and nothing else has been touched.
    Map<Transaction.Input, UtxoEntry> savedWorking = this.working;
    LedgerValidator savedValidator = this.validator;
    this.working = scratch;
    this.validator = newValidator(scratch, pparams);
    Optional<Reject> reject;
    // Opening the pass resolves reward accounts, which can throw. It therefore belongs INSIDE the
    // guarded region: `working` and `validator` already point at the scratch, and this method's
    // contract is that a rejection — for any reason, including an internal failure — leaves the
    // mempool bit-for-bit unchanged. The flag is set before the call, not after, so an exception
    // raised part-way through still ends whatever it managed to open.
    boolean accountsPassOpened = false;
    try {
      // #204: judge the candidate against the survivors it will actually be committed alongside —
      // `kept`, which excludes the byte-evicted, count-shed and cascade-dropped transactions. Left
      // to validate()'s own admission pass, the replay would cover every currently-accepted tx, so
      // the candidate could be admitted on the strength of a drain or registration performed by a
      // transaction that step 4 then evicts — leaving a held set that no longer justifies it.
      accountsPassOpened = true;
      beginAccountsPass(kept, List.of(tx));
      reject = validateForAdmission(tx); // applies the candidate's delta to `scratch` on success
    } catch (RuntimeException e) {
      this.working = savedWorking;
      this.validator = savedValidator;
      return observed(
          rawTx,
          txId,
          new Rejected("internal validation error: " + e.getMessage()),
          TxObserver.Verdict.INVALID);
    } finally {
      if (accountsPassOpened) {
        endAccountsPass();
      }
    }
    if (reject.isPresent()) {
      this.working = savedWorking; // reject: discard the scratch overlay, restore — nothing changed
      this.validator = savedValidator;
      return observed(
          rawTx,
          txId,
          new Rejected(
              reject.get().message(), reject.get().structured(), reject.get().additional()),
          TxObserver.Verdict.INVALID);
    }

    if (probe) {
      // F4 probe: the candidate is valid against everything held — restore the live working
      // state untouched (the scratch carried its delta) and report NEEDS_SPACE. The caller
      // parks off-monitor and re-judges from scratch on each wake.
      this.working = savedWorking;
      this.validator = savedValidator;
      return NEEDS_SPACE;
    }
    // 4. Commit atomically: the survivors plus the candidate become the held set, the scratch
    // overlay
    //    (now carrying the candidate's delta) is the working overlay, and byte count + metadata are
    //    republished together.
    commitEvictionAdmit(kept, tx, txId, localOrigin);
    return observed(rawTx, txId, new Accepted(txId), TxObserver.Verdict.ACCEPTED);
  }

  /**
   * POOL-01 commit for {@link #admitWithEviction}: replace the held set with {@code kept} (the
   * surviving transactions, arrival order) followed by the newly-admitted {@code tx}, prune the
   * TTL/origin metadata of every evicted transaction, and recompute the byte count — together, so
   * the published state (held set, the working overlay already set by the caller, bytes, metadata)
   * is consistent. Survivors keep their original first-admission TTL slot and local-origin flag;
   * each evicted transaction is traced. Runs under the monitor.
   */
  private void commitEvictionAdmit(List<Tx> kept, Tx tx, byte[] txId, boolean localOrigin) {
    String cId = HEX.formatHex(txId);
    Set<String> keptIds = new HashSet<>((kept.size() * 2) + 1);
    for (Tx survivor : kept) {
      keptIds.add(HEX.formatHex(survivor.transaction().txId()));
    }
    // Prune metadata for every evicted (held-but-not-kept) transaction and trace it. The evicted
    // ids are also reported to the count listener as one removal batch (F5: evictions are
    // locli-visible as Mempool.RemoveTxs), fired after the commit below at the post-admit size.
    boolean traceCounts = countTraceLive();
    ArrayList<byte[]> evictedIds = null;
    for (String heldId : List.copyOf(accepted.keySet())) {
      if (!keptIds.contains(heldId)) {
        boolean wasLocal = localOriginIds.remove(heldId); // a local victim always logs
        diffusedIds.remove(heldId);
        unstampAdmitted(heldId);
        if (traceCounts) {
          Tx gone = accepted.get(heldId);
          if (gone != null) {
            evictedIds = noteCount(evictedIds, gone);
          }
        }
        if (TRACE && (wasLocal || capacityEvictTraces.due())) {
          trace("EVICT txid=" + shortId(heldId) + " (capacity pressure, post-validation)");
        }
      }
    }
    // Rebuild the held map in arrival order: survivors, then the new tx; recompute bytes from it.
    clearAccepted();
    long total = 0;
    for (Tx survivor : kept) {
      putAccepted(HEX.formatHex(survivor.transaction().txId()), survivor);
      total += measure(survivor);
    }
    putAccepted(cId, tx);
    total += measure(tx);
    this.bytes = total;
    // New-tx metadata (mirrors store()): TTL clock + optional local-origin, then wake diffusers.
    stampAdmitted(cId, effectiveSlot());
    if (localOrigin) {
      localOriginIds.add(cId);
    }
    bumpChangeVersion();
    if (TRACE && !rebuilding && (localOrigin || relayedInsertTraces.due())) {
      trace(
          "INSERT(evict) txid="
              + shortId(cId)
              + " origin="
              + (localOrigin ? "local" : "relayed")
              + " kept="
              + kept.size()
              + " size→"
              + accepted.size()
              + " bytes="
              + bytes);
    }
    // One removal batch for the evicted set, at the post-admit size; the admit observer then
    // reports the candidate's own AddedTx. A no-op when nothing was evicted or untraced.
    fireRemoved(evictedIds);
  }

  /**
   * I6 <b>relaxed-mode</b> admission at the pure tx-count cap ({@link CapacityPolicy
   * .AtCapIncrementalShed}) — the incremental shed's witness-only twin: pick the oldest
   * shed-eligible roots first (read-only; {@code null} means the bounded reject), validate the
   * candidate (a rejection sheds nothing — POOL-01 hazard i), then drop the roots through the
   * funnels and store.
   *
   * <p>No UTxO overlay and no dependent cascade exist in relaxed mode, so there is nothing to undo
   * and no closure to collect — this mirrors the legacy relaxed shed, which likewise removes
   * victims without cascading. Runs under the caller's monitor (invoked only from {@link #admit}).
   */
  private Result admitAtCapShedRelaxed(Tx tx, byte[] txId, boolean localOrigin, byte[] rawTx) {
    LinkedHashSet<String> roots = selectShedRoots(false);
    if (roots == null) {
      return observed(rawTx, txId, countCapRejected(), TxObserver.Verdict.RESOURCE);
    }
    Optional<Result> vetoed = rejectionOf(tx, txId, rawTx);
    if (vetoed.isPresent()) {
      return vetoed.get();
    }
    // F5: the shed roots are also reported to the count listener as one removal batch
    // (locli-visible as Mempool.RemoveTxs), fired below at the post-shed size.
    boolean traceCounts = countTraceLive();
    ArrayList<byte[]> evictedIds = null;
    for (String idHex : roots) {
      Tx evicted = removeAccepted(idHex);
      localOriginIds.remove(idHex);
      diffusedIds.remove(idHex);
      unstampAdmitted(idHex);
      if (traceCounts && evicted != null) {
        evictedIds = noteCount(evictedIds, evicted);
      }
      bytes -= measure(evicted);
    }
    // One removal batch for the shed set; the admit observer then reports the candidate's own
    // AddedTx. A no-op when untraced.
    fireRemoved(evictedIds);
    if (TRACE && atCapEvictTraces.due()) {
      trace("EVICT(at-cap-oldest) evicted=" + roots.size() + " size→" + accepted.size());
    }
    store(tx, txId, localOrigin);
    return observed(rawTx, txId, new Accepted(txId), TxObserver.Verdict.ACCEPTED);
  }

  /**
   * I6 full-validation admission at the pure tx-count cap ({@link
   * CapacityPolicy.AtCapIncrementalShed}): evict the oldest shed-eligible transaction(s) plus their
   * dependent closures and admit the candidate, in time bounded by the closure — never an O(pool)
   * replay or rebuild.
   *
   * <p><b>Soundness argument.</b> The working overlay layers exactly the held transactions'
   * tombstones (their spends) and entries (their outputs) over the live base, so removing a set S
   * of held transactions changes the correct overlay ({@code replay(held∖S over base)}) only at the
   * keys S itself touched: its produced outputs (which must revert to base visibility) and its
   * spent inputs (which must show the surviving producer's output again, or revert to base
   * visibility). Both are undone in place via {@link OverlayUtxoMap#erase}/{@code put}. Every other
   * held transaction's verdict is untouched <em>provided</em> (a) any held transaction reading an
   * output of S is itself in S — guaranteed by taking S as the transitive-reader closure over
   * {@link #watchedInputRefs}, the same {@code readInputs} predicate the legacy cascade uses — and
   * (b) no member of S contributes account/cert/gov pass state — guaranteed by {@link
   * #touchesPassState} (roots are skipped by the selection walk; a coupled closure aborts to the
   * bounded reject). (b) also makes the candidate's own pass sound: {@code validate()} replays
   * {@code accepted.values()} still including S, but S contributes nothing to pass state, so the
   * pass judges identically to a replay without it (#204).
   *
   * <p><b>Decide-then-commit (POOL-01).</b> Selection and closure are read-only; the overlay undo
   * journals each touched key's prior visible value (each key is touched exactly once — a spend
   * within the closure is skipped as its producer's erased output, and no two held transactions
   * spend the same key — so the restore is order-independent); a rejected candidate restores the
   * overlay bit-for-bit and nothing else was mutated. A candidate depending on the victim fails
   * input resolution against the reduced overlay and is hard-rejected with the pool intact — the
   * legacy shed's prefer-reject-over-displacing-a-dependency semantics. Runs under the caller's
   * monitor (invoked only from {@link #admit}).
   */
  private Result admitAtCapShedOldest(Tx tx, byte[] txId, boolean localOrigin, byte[] rawTx) {
    if (!(working instanceof OverlayUtxoMap overlay)) {
      // Cannot happen: every full-mode path installs an OverlayUtxoMap working view. If it ever
      // did, correctness beats the bound — take the legacy decide-then-commit path.
      return admitWithEviction(tx, txId, localOrigin, rawTx, false);
    }
    // 1. Decide the removal set — read-only; null means no shed within bounds => the I5-style
    //    O(1) reject with the pool bit-for-bit unchanged.
    AdmissionCostProbe.enter(AdmissionCostProbe.Phase.SHED_SELECT); // WS74-B: default-off probe
    LinkedHashSet<String> removal = selectShedRoots(true);
    boolean leafFallback = false;
    if (removal == null && capacityPolicy.atCapShed().leafFallbackArmed()) {
      // I8: the oldest root could not be shed within the I6 bounds (a woven pool: its closure
      // exceeds MAX_EVICTIONS, or is pass-state-coupled). Shed the newest shed-eligible LEAF
      // instead — a closure of exactly one, sound under the identical journal/undo below because a
      // leaf has no held readers (condition (a) trivially) and touchesPassState members are never
      // selected (condition (b)). See CapacityPolicy.AtCapIncrementalShed.
      removal = selectShedLeafVictim();
      leafFallback = removal != null;
    }
    if (removal == null) {
      return observed(rawTx, txId, countCapRejected(), TxObserver.Verdict.RESOURCE);
    }
    // 2. Undo exactly the removal set's overlay contributions, journaling each touched key's
    //    prior visible value. O(closure inputs + outputs).
    List<OverlayRestore> journal = new ArrayList<>();
    Optional<Result> rejected;
    AdmissionCostProbe.enter(AdmissionCostProbe.Phase.SHED_UNDO);
    try {
      undoOverlayContributions(overlay, removal, journal);
      // 3. Judge the candidate against the reduced overlay (validate() applies its delta on
      //    success, exactly like the fits path). rejectionOf already surfaces an internal
      //    validation error as a Rejected; the catch below covers the undo itself.
      rejected = rejectionOf(tx, txId, rawTx);
    } catch (RuntimeException e) {
      AdmissionCostProbe.enter(AdmissionCostProbe.Phase.SHED_RESTORE);
      restoreOverlay(overlay, journal);
      return observed(
          rawTx,
          txId,
          new Rejected("internal validation error: " + e.getMessage()),
          TxObserver.Verdict.INVALID);
    }
    if (rejected.isPresent()) {
      AdmissionCostProbe.enter(AdmissionCostProbe.Phase.SHED_RESTORE);
      restoreOverlay(overlay, journal); // nothing else was touched — bit-for-bit unchanged
      return rejected.get();
    }
    // 4. Commit: drop the removal set through the store funnels (which keep every index exact)
    //    and store the candidate. One summary trace line replaces the legacy per-victim spam.
    //    F5: the shed set is also reported to the count listener as one removal batch
    //    (locli-visible as Mempool.RemoveTxs), fired below at the post-shed size.
    AdmissionCostProbe.enter(AdmissionCostProbe.Phase.COMMIT);
    boolean traceCounts = countTraceLive();
    ArrayList<byte[]> evictedIds = null;
    for (String idHex : removal) {
      Tx evicted = removeAccepted(idHex);
      localOriginIds.remove(idHex);
      diffusedIds.remove(idHex);
      unstampAdmitted(idHex);
      if (traceCounts && evicted != null) {
        evictedIds = noteCount(evictedIds, evicted);
      }
      bytes -= measure(evicted);
    }
    // One removal batch for the shed set; the admit observer then reports the candidate's own
    // AddedTx. A no-op when untraced.
    fireRemoved(evictedIds);
    if (TRACE && atCapEvictTraces.due()) {
      trace(
          "EVICT("
              + (leafFallback ? "at-cap-leaf" : "at-cap-oldest")
              + ") evicted="
              + removal.size()
              + " size→"
              + accepted.size());
    }
    store(tx, txId, localOrigin);
    return observed(rawTx, txId, new Accepted(txId), TxObserver.Verdict.ACCEPTED);
  }

  /**
   * I6 step 2, shared with the prompt expiry eviction ({@link #evictExpiredLocked}): undo exactly
   * {@code removal}'s working-overlay contributions, journaling each touched key's prior visible
   * value into {@code journal}. {@code removal} must still be held and input-closed (every held
   * reader of a member's output is itself a member, as {@link #collectDependentClosure} builds it).
   * O(closure inputs + outputs).
   */
  private void undoOverlayContributions(
      OverlayUtxoMap overlay, Set<String> removal, List<OverlayRestore> journal) {
    // 2a. The members' produced outputs vanish: revert each to base visibility.
    Set<String> removedLevelIds = new HashSet<>(removal.size() * 2);
    for (String idHex : removal) {
      for (TxLevelProjection.TxLevel level : accepted.get(idHex).levels()) {
        byte[] memberId = level.txId();
        removedLevelIds.add(HEX.formatHex(memberId));
        int outs = level.outputs().size();
        for (int i = 0; i < outs; i++) {
          Transaction.Input out = new Transaction.Input(memberId, i);
          journal.add(new OverlayRestore(out, overlay.get(out)));
          overlay.erase(out);
        }
      }
    }
    // 2b. The members' spends are released: a key produced by a SURVIVING held tx is re-put from
    //     that producer's output (what a fresh replay would put — LedgerValidator.entryOf);
    //     anything else reverts to base visibility (the base entry shows again, or stays gone
    //     with the chain). A key produced within the removal set was already handled in 2a.
    for (String idHex : removal) {
      for (TxLevelProjection.TxLevel level : accepted.get(idHex).levels()) {
        for (Transaction.Input in : level.inputs()) {
          byte[] producerId = in.txIdReadOnly();
          String producerHex = HEX.formatHex(producerId);
          if (removedLevelIds.contains(producerHex)) {
            continue; // an intra-closure or intra-hierarchy spend — erased in 2a
          }
          journal.add(new OverlayRestore(in, overlay.get(in)));
          UtxoEntry surviving = survivingHeldOutput(producerHex, producerId, (int) in.index());
          if (surviving != null) {
            overlay.put(in, surviving);
          } else {
            overlay.erase(in);
          }
        }
      }
    }
  }

  /**
   * PERF-DS-1: the surviving held output for a producer id, or {@code null} when no held tx
   * produces it. The top-level fast path is unchanged; the former O(pool) scan over {@code
   * accepted.values()} for a sub-level producer is an O(1) lookup in {@link #subLevelOwnerById}.
   * Callers exclude removal-set producers before calling (intra-set spends are skipped via {@code
   * removedLevelIds}), so no evicted-entry check is needed here.
   */
  private UtxoEntry survivingHeldOutput(String producerHex, byte[] txId, int index) {
    Tx topProducer = accepted.get(producerHex);
    if (topProducer != null) {
      return LedgerValidator.entryOf(topProducer.transaction().outputs().get(index));
    }
    Tx subOwner = subLevelOwnerById.get(producerHex);
    if (subOwner != null) {
      for (TxLevelProjection.TxLevel level : subOwner.levels()) {
        if (Arrays.equals(level.txId(), txId)) {
          return LedgerValidator.entryOf(level.outputs().get(index));
        }
      }
    }
    return null;
  }

  /**
   * I8: how many newest-first entries {@link #selectShedLeafVictim} may probe before giving up to
   * the bounded reject. In practice the first probe hits (the most recently admitted transaction is
   * a leaf until something chains onto it); the budget only bounds the degenerate pool where every
   * recent transaction already has a held reader or is pass-state/reserve-protected.
   */
  private static final int LEAF_PROBE_BUDGET = 512;

  /**
   * I8 leaf victim selection — read-only. The newest held transaction that (i) has no held reader
   * of any of its outputs (so its removal set is exactly itself — the closure walk the I6 soundness
   * argument requires collapses to a singleton), (ii) does not touch pass state, and (iii) is not
   * reserve-protected local — as a singleton removal set for the caller's journal/undo, or {@code
   * null} (caller must reject, nothing mutated) when none is found within {@link
   * #LEAF_PROBE_BUDGET} probes, no victim exists at all, or more than one slot is missing (a
   * runtime cap decrease keeps the I6 closure-only decision).
   */
  private LinkedHashSet<String> selectShedLeafVictim() {
    if (accepted.size() + 1 - maxTxCount != 1) {
      return null; // not the steady-state single-slot admission
    }
    if (!hasSheddableVictim()) {
      return null; // provably nothing eligible — the O(1) reject stands
    }
    boolean localsEligible = capacityPolicy.localShedBudget(poolView) > 0;
    int probes = LEAF_PROBE_BUDGET;
    for (Map.Entry<String, Tx> entry : accepted.reversed().entrySet()) {
      if (probes-- <= 0) {
        return null;
      }
      String idHex = entry.getKey();
      if (localOriginIds.contains(idHex) && !localsEligible) {
        continue; // protected local (I1 reserve floor; or the reserve is disarmed)
      }
      Tx candidate = entry.getValue();
      if (touchesPassState(candidate)) {
        continue; // never a victim: its removal could flip verdicts the indices cannot see
      }
      if (hasHeldReader(candidate)) {
        continue; // not a leaf — evicting it would need its dependent closure
      }
      LinkedHashSet<String> removal = new LinkedHashSet<>(2);
      removal.add(idHex);
      return removal;
    }
    return null;
  }

  /** I8: whether any held transaction reads one of {@code tx}'s outputs (tx is then not a leaf). */
  private boolean hasHeldReader(Tx tx) {
    String selfIdHex = HEX.formatHex(tx.transaction().txId());
    for (TxLevelProjection.TxLevel level : tx.levels()) {
      byte[] id = level.txId();
      int outs = level.outputs().size();
      for (int i = 0; i < outs; i++) {
        Set<String> readers = watchedInputRefs.get(new Transaction.Input(id, i));
        if (readers != null) {
          for (String reader : readers) {
            if (!reader.equals(selfIdHex)) {
              return true;
            }
          }
        }
      }
    }
    return false;
  }

  /**
   * I6 victim selection — read-only. Walks the held set once in arrival order, choosing the oldest
   * shed-<em>eligible</em> roots (non-local always; local only within the I1 reserve headroom; with
   * {@code withDependentClosure}, never one that {@link #touchesPassState}) until the candidate
   * fits the count cap, sweeping each root's dependent closure in via {@link
   * #collectDependentClosure}. Returns the ids to remove, or {@code null} when no shed within
   * bounds exists — the caller must then reject with nothing mutated.
   *
   * <p>Cost: O(1) when the head is eligible (the steady-state churn case — one root, empty or small
   * closure); otherwise the walk skips the protected/coupled prefix with O(1) set lookups per
   * entry, stopping at the first eligible root. The O(1) {@link #hasSheddableVictim} pre-check
   * keeps the provably-hopeless case (nothing policy-eligible at all) from scanning.
   *
   * <p>That prefix is <em>permanently</em> ineligible, though — protected locals and pass-state
   * transactions are never shed by this policy, so they never leave the head on their own and the
   * skip is repeated on every at-cap admit. {@link CapacityPolicy.AtCapIncrementalShed}'s I9 budget
   * (default unbounded) bounds it; the probe tally is published for the regression that measures
   * the cost.
   */
  private LinkedHashSet<String> selectShedRoots(boolean withDependentClosure) {
    if (!hasSheddableVictim()) {
      return null;
    }
    LinkedHashSet<String> removal = new LinkedHashSet<>();
    int localRootBudget = capacityPolicy.localShedBudget(poolView);
    Iterator<Map.Entry<String, Tx>> arrival = accepted.entrySet().iterator();
    // I9: probes are tallied locally and published once, so the accounting costs one atomic add
    // per call rather than one per entry. `probeBudget == 0` (the default) is unbounded — the walk
    // then behaves exactly as it always has.
    int probeBudget = capacityPolicy.atCapShed().rootProbeBudget();
    int probes = 0;
    try {
      // One root per missing slot: steady-state (size == cap) needs exactly one; a runtime cap
      // decrease needs more, re-establishing the invariant in a single bounded decision.
      while (accepted.size() - removal.size() + 1 > maxTxCount) {
        String root = null;
        while (arrival.hasNext()) {
          if (probeBudget > 0 && probes >= probeBudget) {
            // I9: the prefix ahead is protected, and protected entries do not age out of the head
            // on their own — so scanning further would only repeat itself on the next admit. Give
            // up to the bounded outcome the caller already handles (I8 leaf shed, else the I5
            // reject) instead of paying O(prefix) per admit under the monitor.
            return null;
          }
          Map.Entry<String, Tx> entry = arrival.next();
          probes++;
          String idHex = entry.getKey();
          if (removal.contains(idHex)) {
            continue; // already swept in as a dependent of an earlier root
          }
          if (withDependentClosure && touchesPassState(entry.getValue())) {
            continue; // never a shed root: its removal could flip verdicts the indices cannot see
          }
          if (localOriginIds.contains(idHex)) {
            if (localRootBudget <= 0) {
              continue; // protected local (I1 reserve floor; or the reserve is disarmed)
            }
            localRootBudget--;
          }
          root = idHex;
          break;
        }
        if (root == null) {
          return null; // ran out of eligible roots — reject with nothing mutated
        }
        if (withDependentClosure) {
          if (!collectDependentClosure(root, removal)) {
            return null; // closure pass-state-coupled or unbounded — reject with nothing mutated
          }
        } else {
          removal.add(root); // relaxed mode: no overlay/cascade (mirrors the legacy relaxed shed)
        }
      }
      return removal;
    } finally {
      shedRootProbes.addAndGet(probes);
    }
  }

  /**
   * I6: sweep {@code root} plus every held transaction that transitively reads one of its outputs
   * into {@code into}, via the {@link #watchedInputRefs} reader sets — O(closure), not O(pool).
   * Returns {@code false} (caller must reject, nothing mutated) when a member {@link
   * #touchesPassState} — removing it could flip account/cert/gov verdicts of transactions OUTSIDE
   * the closure, which the input graph cannot see — or when the closure exceeds {@link
   * #MAX_EVICTIONS} (bounding the undo work under the lock, like the byte path's eviction cap).
   * Dependents are swept regardless of origin, exactly like the legacy cascade (a dependent of an
   * evicted ancestor can never resolve, so keeping it is not an option).
   */
  private boolean collectDependentClosure(String rootIdHex, LinkedHashSet<String> into) {
    ArrayDeque<String> frontier = new ArrayDeque<>();
    if (into.add(rootIdHex)) {
      frontier.add(rootIdHex);
    }
    while (!frontier.isEmpty()) {
      String idHex = frontier.poll();
      Tx member = accepted.get(idHex);
      if (member == null) {
        return false; // index drift (cannot happen) — never shed on a broken premise
      }
      if (touchesPassState(member)) {
        return false;
      }
      if (into.size() > MAX_EVICTIONS) {
        return false;
      }
      for (TxLevelProjection.TxLevel level : member.levels()) {
        byte[] memberId = level.txId();
        int outs = level.outputs().size();
        for (int i = 0; i < outs; i++) {
          Set<String> readers = watchedInputRefs.get(new Transaction.Input(memberId, i));
          if (readers == null) {
            continue;
          }
          for (String reader : readers) {
            if (into.add(reader)) {
              frontier.add(reader);
            }
          }
        }
      }
    }
    return true;
  }

  /**
   * Whether any level of {@code tx} contributes non-UTxO pass state (certificates, withdrawals,
   * direct deposits, proposals or votes): such transactions are only valid in the order the
   * admission pass folded them, so a forge that reorders an EB must keep their relative order.
   */
  public static boolean touchesPassState(Tx tx) {
    for (TxLevelProjection.TxLevel level : tx.levels()) {
      if (touchesPassState(level.conway()) || carriesAccountBalanceIntervals(level.rawBody())) {
        return true;
      }
    }
    return false;
  }

  /** Dijkstra body key 26 {@code account_balance_intervals}. */
  private static final long KEY_ACCOUNT_BALANCE_INTERVALS = 26;

  /** Dijkstra body key 27 {@code starting_account_balance_intervals}. */
  private static final long KEY_STARTING_ACCOUNT_BALANCE_INTERVALS = 27;

  /**
   * Whether {@code rawBody}'s top-level map has key 26 or 27. Those intervals are judged against
   * the reward-account overlay as of the transaction's place in the pass (it already includes the
   * earlier direct deposits and withdrawals), so such a transaction is order-sensitive pass state
   * though it has no certificate, withdrawal or deposit of its own. A key scan, never throws: a
   * missing or malformed body has no such key (the same contract as {@code
   * TxLevelProjection.foldsAsLevels}).
   */
  static boolean carriesAccountBalanceIntervals(byte[] rawBody) {
    if (rawBody == null) {
      return false;
    }
    try {
      com.zw3rk.bean.cbor.CborReader r =
          new com.zw3rk.bean.cbor.CborReader(
              java.lang.foreign.MemorySegment.ofArray(
                  com.zw3rk.bean.cbor.TxPartGrammar.normalize(
                      rawBody, com.zw3rk.bean.cbor.TxPartGrammar.Part.BODY)));
      long n = r.readMapHeader();
      boolean indefinite = n < 0;
      for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
        long key = r.readUInt();
        if (key == KEY_ACCOUNT_BALANCE_INTERVALS || key == KEY_STARTING_ACCOUNT_BALANCE_INTERVALS) {
          return true;
        }
        r.skipValue();
      }
      return false;
    } catch (RuntimeException notAWellFormedBody) {
      return false;
    }
  }

  /**
   * I6: whether removing {@code t} could change the state a multi-transaction validation pass
   * replays for OTHER transactions — a superset of {@link #isAccountRelevant} by design: {@link
   * RewardAccountView.Overlay#applyValidated} folds withdrawals AND registration certificates,
   * {@link #applyCertificates} folds every certificate, and the gov pass folds {@code
   * governance()}. A transaction where all four are empty contributes nothing to any pass, so its
   * removal can only invalidate its input-graph dependents — the closure.
   */
  private static boolean touchesPassState(Transaction t) {
    return !t.withdrawalEntries().isEmpty()
        || !t.directDeposits().isEmpty()
        || !t.certificates().isEmpty()
        || !t.governanceProposals().isEmpty()
        || !t.governance().isEmpty();
  }

  /**
   * I6 undo journal entry: {@code key}'s visible value before the shed touched it (null=absent).
   */
  private record OverlayRestore(Transaction.Input key, UtxoEntry prior) {}

  /**
   * I6: restore every journaled key's prior visible value — {@code put} re-establishes a visible
   * entry; {@code remove} re-hides one (a no-op where the key is already invisible). Each key was
   * journaled exactly once, so the order does not matter and the overlay ends bit-for-bit at its
   * pre-shed visibility.
   */
  private static void restoreOverlay(OverlayUtxoMap overlay, List<OverlayRestore> journal) {
    for (OverlayRestore restore : journal) {
      if (restore.prior() != null) {
        overlay.put(restore.key(), restore.prior());
      } else {
        overlay.remove(restore.key());
      }
    }
  }

  // ---- Prompt TTL eviction (owner decision 2026-11-02: "fix the gap generally") -----------------
  //
  // A held tx whose invalid_hereafter the wall clock has passed used to stay held until the next
  // revalidation (an adoption): it kept its inputs spent in the working overlay, so a valid new tx
  // spending the same input was refused BadInputs for up to a whole inter-block gap, and it kept
  // being diffused. E42 Fix 2 lengthened that window inside the adoption bracket (N3b). Now every
  // admission first removes what has expired, and a node-side tick (MempoolExpiryTicker) does the
  // same with no admission traffic. The removal is the one a revalidate at that slot makes for
  // those txs: each expired tx plus its transitive input-graph dependents, through the I6 overlay
  // undo and the store funnels.

  /** Kill switch, default ON: {@code -Dcardano.bean.mempool.evictExpiredPromptly=false}. */
  public static final String EVICT_EXPIRED_PROMPTLY_PROP =
      "cardano.bean.mempool.evictExpiredPromptly";

  /** The boot-time value of {@link #EVICT_EXPIRED_PROMPTLY_PROP}; the node logs it once. */
  public static final boolean EVICT_EXPIRED_PROMPTLY_DEFAULT =
      !"false".equalsIgnoreCase(System.getProperty(EVICT_EXPIRED_PROMPTLY_PROP, "true"));

  /** This mempool's switch; {@link #setEvictExpiredPromptly} is its test seam. */
  private boolean evictExpiredPromptly = EVICT_EXPIRED_PROMPTLY_DEFAULT;

  // Instrumentation (always counted, under the monitor; the node prints them only under
  // -Dcardano.bean.mempool.reconcileTimers). The clock is read only when something has expired,
  // so the nothing-expired check stays a TreeMap.firstKey compare.
  private long expiryEvictions; // eviction passes that removed at least one tx
  private long expiryEvictionsByTick; // ... of which the tick (not an admission) ran
  private long expiryEvictedTxs; // txs removed: expired roots plus their dependents
  private long expiryEvictNanos; // time spent in passes that found something expired
  private long expiryDeferredRoots; // expired roots left to the next revalidate (see below)
  private long expiryScans; // pool scans for expired roots (each one O(pool))

  /**
   * The deferral floor. An expired root whose closure cannot be removed in place (it touches pass
   * state, exceeds {@link #MAX_EVICTIONS}, or is already on chain) stays held for the next
   * revalidate, which drops it with the account cascade the input graph cannot see. Until that
   * revalidate runs ({@link #revalidationPasses} moves) a new scan is needed only once a bucket
   * past {@link #expiryDeferredThroughSlot} expires, so a deferred root does not turn every
   * admission into a pool scan. A scan that finds nothing to remove at all (the buckets say
   * something expired, the held set disagrees) sets the same floor, for the same reason. {@code
   * -1}: no floor.
   */
  private long expiryDeferredAtPasses = -1;

  private long expiryDeferredThroughSlot;

  /** Test seam for {@link #EVICT_EXPIRED_PROMPTLY_PROP}. */
  synchronized void setEvictExpiredPromptly(boolean enabled) {
    this.evictExpiredPromptly = enabled;
  }

  /**
   * Remove every held tx whose {@code invalid_hereafter} has passed at the effective slot, with its
   * dependents — the entry point of the node's slot tick. O(1) when nothing has expired. Returns
   * the number of txs removed.
   */
  public synchronized int evictExpired() {
    return evictExpiredLocked(true);
  }

  /**
   * The prompt expiry eviction, under the monitor. Called first by every admission ({@link
   * #addLocked}, {@link #admitInternal}, the duplicate fast path) and by {@link #evictExpired}.
   *
   * <p><b>What it removes, and why that is exactly the revalidate's removal.</b> A revalidate at
   * slot {@code now} drops a held tx whose interval check fails at {@code now} (the same {@link
   * LedgerValidator#expiredAt} comparison, per level, {@code invalid_hereafter} exclusive and
   * unsigned) and then, in arrival order, every tx that read one of a dropped tx's outputs (spend,
   * reference or collateral: {@code BadInputsUTxO}). That is the transitive reader closure over
   * {@link #watchedInputRefs}, built by {@link #collectDependentClosure}. The I6 soundness argument
   * (see {@link #admitAtCapShedOldest}) then says removing that closure in place leaves every other
   * verdict, and the overlay, as a fresh replay would have them, PROVIDED no member contributes
   * account/cert/gov pass state and no member is already on chain. A root whose closure fails
   * either premise is not touched here (counted in {@link #expiryDeferredRoots}); the next
   * revalidate drops it with the cascade only a full pass can see. Removing nothing is the old
   * behaviour, so the deferral is never wrong, only late.
   *
   * <p>The on-chain refusal covers the window in which a block has been folded into the live base
   * but the prune sink has not drained it yet (a reorg bracket, or the composite sink between the
   * UTxO fold and the prune): there a held tx's outputs are already base entries, its dependents
   * stay valid, and the drain, not this, must remove it.
   *
   * <p>Only with a wired wall clock ({@link #setWallClockSlot}), which since OWNER 2026-11-02
   * ("align to tip+1") is the test seam only: on every boot this is inert, because validity is
   * judged at the successor of the tip like upstream and no clock is read. The effective slot then
   * moves only with an adopted block, and the prune and revalidate that follow it remove the same
   * txs; evicting first, in the window between the slot advance and the prune, could take a tx the
   * folded block carried but has not yet been drained (all outputs spent, or none, so {@link
   * #anyOnChain} cannot see it) and leave it out of the re-admit buffer. With a wall clock that
   * loss is moot: a re-admit is judged at a slot at or past the wall clock, where the tx is expired
   * anyway.
   *
   * <p>Relaxed mode (no validator) judges no validity interval on revalidate either, so this is a
   * no-op there. The forge's scratch re-judge never calls it, so forge semantics are unchanged.
   * Inside a reorg bracket it runs as anywhere else: it only removes what the bracket's own
   * deferred revalidate (E42 Fix 2) would remove, and it does not count as that revalidate.
   */
  private int evictExpiredLocked(boolean tick) {
    if (!evictExpiredPromptly || wallClockSlot == null || expiryBuckets.isEmpty()) {
      return 0; // off, no wall clock (the next block's revalidate does it), or nothing bounded
    }
    long now = effectiveSlot();
    if (now < 0 || now < expiryBuckets.firstKey()) {
      return 0; // nothing held has expired: the O(1) admission path
    }
    if (expiryDeferredAtPasses == revalidationPasses) {
      Long next = expiryBuckets.higherKey(expiryDeferredThroughSlot);
      if (next == null || now < next) {
        return 0; // only deferred roots have expired since the last scan
      }
    }
    if (!fullValidation || validator == null || !(working instanceof OverlayUtxoMap overlay)) {
      return 0; // relaxed mode: the revalidate judges no validity interval
    }
    long started = System.nanoTime();
    expiryScans++;
    LinkedHashSet<String> removal = new LinkedHashSet<>();
    int deferred = 0;
    for (Map.Entry<String, Tx> entry : accepted.entrySet()) {
      String idHex = entry.getKey();
      if (removal.contains(idHex) || !expiredAt(entry.getValue(), now)) {
        continue;
      }
      LinkedHashSet<String> closure = new LinkedHashSet<>();
      if (collectDependentClosure(idHex, closure) && !anyOnChain(closure)) {
        removal.addAll(closure);
      } else {
        deferred++;
      }
    }
    expiryDeferredRoots += deferred;
    if (deferred > 0 || removal.isEmpty()) {
      // Something expired stays held (deferred), or the scan found nothing the buckets promised:
      // either way a rescan before a newer bucket expires (or a revalidate) would find the same.
      expiryDeferredAtPasses = revalidationPasses;
      expiryDeferredThroughSlot = now;
    } else {
      expiryDeferredAtPasses = -1;
    }
    if (removal.isEmpty()) {
      expiryEvictNanos += System.nanoTime() - started;
      return 0;
    }
    List<OverlayRestore> journal = new ArrayList<>();
    try {
      undoOverlayContributions(overlay, removal, journal);
    } catch (RuntimeException e) {
      // Never commit a half-undone overlay: restore it and leave the removal to the revalidate.
      restoreOverlay(overlay, journal);
      expiryDeferredAtPasses = revalidationPasses;
      expiryDeferredThroughSlot = now;
      expiryEvictNanos += System.nanoTime() - started;
      if (TRACE) {
        trace("EVICT(expired) undo failed, left to the next revalidate: " + e.getMessage());
      }
      return 0;
    }
    // F5: the expired set is also reported to the count listener as one removal batch
    // (locli-visible as Mempool.RemoveTxs). No admit observation follows an expiry sweep.
    boolean traceCounts = countTraceLive();
    ArrayList<byte[]> evictedIds = null;
    for (String idHex : removal) {
      Tx evicted = removeAccepted(idHex);
      boolean wasLocal = localOriginIds.remove(idHex);
      diffusedIds.remove(idHex);
      unstampAdmitted(idHex);
      if (traceCounts && evicted != null) {
        evictedIds = noteCount(evictedIds, evicted);
      }
      bytes -= measure(evicted);
      if (TRACE && (wasLocal || relayedDropTraces.due())) {
        trace("DROP-ON-EXPIRY txid=" + shortId(idHex) + " slot=" + now);
      }
    }
    // One removal batch for the expired set, at the post-sweep size. A no-op when untraced.
    fireRemoved(evictedIds);
    refreshForgeSnapshot(); // T22: publish the shrunk held set to the lock-free forge reader
    expiryEvictions++;
    if (tick) {
      expiryEvictionsByTick++;
    }
    expiryEvictedTxs += removal.size();
    expiryEvictNanos += System.nanoTime() - started;
    if (TRACE && expiryEvictTraces.due()) {
      trace(
          "EVICT(expired) evicted="
              + removal.size()
              + " deferredRoots="
              + deferred
              + " slot="
              + now
              + (tick ? " (tick)" : " (admission)")
              + " size→"
              + accepted.size());
    }
    return removal.size();
  }

  /** Whether any level of {@code tx} has expired at {@code now} — revalidate's interval check. */
  private static boolean expiredAt(Tx tx, long now) {
    for (TxLevelProjection.TxLevel level : tx.levels()) {
      if (LedgerValidator.expiredAt(level.conway().validityInterval(), now)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Whether a member of {@code closure} is already on chain: one of its outputs is a base entry. A
   * tx id names one body, so a base entry under it means a folded block carried the tx.
   */
  private boolean anyOnChain(Set<String> closure) {
    if (validationBase == null) {
      return false;
    }
    for (String idHex : closure) {
      for (TxLevelProjection.TxLevel level : accepted.get(idHex).levels()) {
        byte[] memberId = level.txId();
        int outs = level.outputs().size();
        for (int i = 0; i < outs; i++) {
          if (validationBase.containsKey(new Transaction.Input(memberId, i))) {
            return true;
          }
        }
      }
    }
    return false;
  }

  /**
   * The prompt expiry eviction's counters since boot, one line: {@code evictions} passes that
   * removed something ({@code tick} of them from the slot tick), {@code txs} removed, {@code ms}
   * spent in passes that found an expired tx, {@code scans} of the pool for expired roots, {@code
   * deferredRoots} left to a revalidate (counted once per scan that left them).
   */
  public synchronized String expiryEvictionSummary() {
    return String.format(
        "evictions=%d (tick=%d) txs=%d scans=%d ms=%.3f deferredRoots=%d on=%s",
        expiryEvictions,
        expiryEvictionsByTick,
        expiryEvictedTxs,
        expiryScans,
        expiryEvictNanos / 1e6,
        expiryDeferredRoots,
        evictExpiredPromptly);
  }

  /** Eviction passes that removed at least one tx (tests). */
  public synchronized long expiryEvictions() {
    return expiryEvictions;
  }

  /** Txs the prompt expiry eviction removed (tests). */
  public synchronized long expiryEvictedTxs() {
    return expiryEvictedTxs;
  }

  /** Expired roots left to the next revalidate (tests). */
  public synchronized long expiryDeferredRoots() {
    return expiryDeferredRoots;
  }

  /** Pool scans for expired roots (tests). */
  synchronized long expiryScansForTest() {
    return expiryScans;
  }

  /**
   * Test seam: bucket a bound no held tx carries, the drift the anti-rescan floor must absorb.
   * Never called by product code; the funnels are the only writers of the buckets otherwise.
   */
  synchronized void driftExpiryBucketForTest(long slot) {
    bump(expiryBuckets, slot);
  }

  /**
   * Notify the registered observer of an admission outcome, then return that outcome unchanged. A
   * no-op (and allocation-free) when no observer is registered. An observer that throws is ignored:
   * an observer sink must never break admission.
   */
  private Result observed(byte[] rawTx, byte[] txId, Result result, TxObserver.Verdict verdict) {
    if (deferredPhase2 != null) {
      return result; // M-GOD2: a deferred first pass is not a verdict; the second pass reports
    }
    if (observer != TxObserver.NONE) {
      String reason = "";
      Optional<ConwayApplyTxErr> structured = Optional.empty();
      if (result instanceof Rejected r) {
        reason = r.reason();
        structured = r.structured();
      }
      try {
        observer.observed(
            new TxObserver.Observation(
                rawTx, Optional.ofNullable(txId), verdict, admissionMode, reason, structured));
      } catch (RuntimeException ignored) {
        // An observer sink must never break admission. Swallow its failure.
      }
    }
    return result;
  }

  /**
   * The withdrawal amount test {@code tx} is admitted under — computed once, here, against the
   * working overlay, and carried on the held {@link Tx} for every later re-check.
   *
   * <p>{@code EXACT_DRAIN} for a transaction that withdraws nothing (the overwhelmingly common
   * case, and the rule never runs for it), and for a relaxed-mode mempool with no UTxO overlay to
   * resolve reference scripts against — failing to the strict side costs liveness, never consensus
   * safety.
   */
  private LedgerValidator.WithdrawalRule withdrawalRuleFor(Tx tx) {
    TxAdmissionSeam seam = activeTxAdmissionSeam();
    if (effectiveProtocolMajor() >= DIJKSTRA_PROTOCOL_MAJOR && seam.claims(tx)) {
      if (working == null) {
        return LedgerValidator.WithdrawalRule.EXACT_DRAIN;
      }
      return seam.withdrawalRuleFor(tx, working);
    }
    if (tx.transaction().withdrawalEntries().isEmpty() || working == null) {
      return LedgerValidator.WithdrawalRule.EXACT_DRAIN;
    }
    return LedgerValidator.withdrawalRule(
        activeAdmissionGeneration(), tx.transaction(), tx.witnessSet(), working);
  }

  /**
   * A validation rejection: the human-readable {@code message} plus the structured Conway error
   * when one is modelled (currently {@code BadInputsUTxO}). Internal to the mempool; surfaced to
   * callers via {@link Rejected}.
   */
  private record Reject(
      String message, Optional<ConwayApplyTxErr> structured, List<ConwayApplyTxErr> additional) {
    static Reject text(String message) {
      return new Reject(message, Optional.empty(), List.of());
    }

    Reject(String message, Optional<ConwayApplyTxErr> structured) {
      this(message, structured, List.of());
    }

    static Reject of(ValidationException e) {
      return new Reject(e.getMessage(), e.structuredError(), e.additionalStructuredErrors());
    }
  }

  /**
   * Try to add {@code tx}. Returns {@code false} (leaving the mempool unchanged) if it would exceed
   * the byte budget, duplicates a held transaction, declares {@code is_valid=false}, or fails
   * validation.
   */
  public boolean add(Tx tx) {
    byte[] txId = tx.transaction().txId();
    ProtocolParams sampledPParams = pparams;
    long maxPreverifyBytes =
        sampledPParams != null && sampledPParams.maxTxSize() > 0
            ? Math.min(maxBytes, Math.min(MAX_TX_BYTES, sampledPParams.maxTxSize()))
            : Math.min(maxBytes, MAX_TX_BYTES);
    Witnessing.Preverified preverified =
        !hasTxLockFree(txId)
                && tx.size() <= maxPreverifyBytes
                && tx.witnessSet().vkeyWitnesses().size() <= MAX_WITNESSES
            ? Witnessing.preverify(txId, tx.witnessSet(), MAX_WITNESSES, bootstrapWitnessEnforce)
            : null;
    synchronized (this) {
      Tx candidate = tx;
      return Witnessing.withPreverified(preverified, () -> addLocked(candidate, txId));
    }
  }

  private boolean addLocked(Tx tx, byte[] txId) {
    evictExpiredLocked(false); // prompt TTL eviction; it republishes the forge snapshot itself
    if (accepted.containsKey(HEX.formatHex(txId))
        || bytes + measure(tx) > maxBytes
        || (maxTxCount > 0 && accepted.size() >= maxTxCount) // AD85: the armed count cap
        || !fitsExtraDimensions(tx)) { // CN19: exUnits / reference-script budgets
      return false;
    }
    // B1: the second funnel into the held set owes the same invariant as admitInternal —
    // validate() judges the submitted is_valid flag against the local phase-2 verdict, so a
    // declared false is stored only when the scripts genuinely fail (the collateral case), and a
    // mismatch is refused here exactly as on the submission path.
    if (validate(tx).isPresent()) {
      return false;
    }
    tx = tx.withWithdrawalRule(withdrawalRuleFor(tx)); // finding 2 — see admitInternal
    // AD86: store the canonical envelope of the tip's era, as admitInternal does, so a direct add()
    // never holds or serves a shape the tip era's decoder rejects. The flag value is the judged
    // one — validate() above confirmed it matches the local phase-2 verdict.
    tx = tx.asCanonicalShape(dijkstraTip.getAsBoolean());
    store(tx, txId);
    refreshForgeSnapshot(); // T22: publish the grown held set to the lock-free forge reader
    return true;
  }

  /** Whether a transaction with this id (Blake2b-256 of the body) is already held. */
  public synchronized boolean hasTx(byte[] txId) {
    return accepted.containsKey(HEX.formatHex(txId));
  }

  /**
   * NET-11: the tx-id of a previously decoded raw payload, or null when this payload has not been
   * seen (or the cache dropped it). One SHA-256 over the raw bytes — far cheaper than CBOR decode
   * plus witness pre-verification, which is what every duplicate resubmission paid.
   */
  private byte[] duplicateTxIdOf(String rawTxHashHex) {
    if (rawTxHashHex == null) {
      return null;
    }
    byte[] found = duplicateTxIds.get(rawTxHashHex);
    return found == null ? null : found.clone();
  }

  /** NET-11: record a decoded raw-payload to tx-id mapping; drops the cache at the cap. */
  private void rememberDuplicate(String rawTxHashHex, byte[] txId) {
    if (rawTxHashHex == null) {
      return;
    }
    if (duplicateTxIds.size() >= MAX_DUPLICATE_CACHE) {
      duplicateTxIds.clear();
    }
    duplicateTxIds.put(rawTxHashHex, txId.clone());
  }

  /**
   * R5-S1-007: one SHA-256 per admitting thread. The digest holds its 64-word working state, so
   * sharing it would need synchronization; a fresh instance per call allocated it every time.
   */
  private static final ThreadLocal<MessageDigest> SHA256_DIGEST =
      ThreadLocal.withInitial(
          () -> {
            try {
              return MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException impossible) {
              throw new IllegalStateException("SHA-256 unavailable", impossible);
            }
          });

  private static byte[] sha256(byte[] value) {
    MessageDigest digest = SHA256_DIGEST.get();
    digest.reset();
    return digest.digest(value);
  }

  /**
   * M-HASTX: {@link #hasTx} <b>without taking the monitor</b> — the form the TxSubmission2 ingest
   * gate must use, because it asks once per announced txid from every inbound peer's loop while an
   * {@code O(mempool)} revalidate can hold the monitor for seconds (RCA 2026-08-28; the same convoy
   * {@link #sizeLockFree()} removed from the depth probe).
   *
   * <p>Reads the {@link #heldIds} mirror the funnels publish, so it is at most one in-flight
   * mutation behind {@link #hasTx} and never in the unsafe direction: it can say "no" for a
   * transaction that is being admitted right now (one redundant fetch, deduped on arrival), and
   * never "yes" for one that is being drained.
   */
  public boolean hasTxLockFree(byte[] txId) {
    return heldIds.contains(HEX.formatHex(txId)); // no lock — see the heldIds field doc
  }

  /**
   * POOL-01 test seam (package-private): whether {@code input} resolves against the working overlay
   * — the live base plus the UTxO deltas of the currently-held transactions. The mempool invariant
   * tests use it to assert the POOL-01 postcondition {@code working == replay(held)} and that an
   * evicted transaction's outputs do not linger in the overlay (so a later child cannot spend a
   * dropped parent's output). Returns {@code false} in relaxed mode (no UTxO overlay). Read-only.
   */
  synchronized boolean resolvesInWorking(Transaction.Input input) {
    return working != null && working.containsKey(input);
  }

  /**
   * Advance the slot used for validity-interval admission (TX-4) — called by the follow loop as the
   * chain tip moves. Until set, the interval check is skipped (no tip known).
   */
  public synchronized void setCurrentSlot(long slot) {
    this.currentSlot = slot;
    expiryDeferredAtPasses = -1; // the slot may have moved back: rescan rather than trust the floor
  }

  /**
   * Set the TTL/age backstop in slots (0 or negative disables it, the default). On each {@link
   * #revalidate()} a held tx older than this — measured from its first admission against the
   * effective slot — is dropped, so a stale tx cannot linger indefinitely and wedge capacity. Off
   * by default: no behaviour change until an operator wires it.
   */
  public synchronized void setMaxAgeSlots(long slots) {
    this.maxAgeSlots = Math.max(0, slots);
  }

  /**
   * Set the hard tx-count shed-cap (0 or negative disables it, the default — see {@link
   * #maxTxCount}). Takes effect on the next {@link #admit}; does not retroactively shed an
   * already-held set that exceeds a newly-lowered cap (mirrors {@link #setMaxAgeSlots}, which only
   * takes effect on the next {@link #revalidate()}).
   */
  public synchronized void setMaxTxCount(long count) {
    this.maxTxCount = Math.max(0, count);
  }

  /**
   * Arm (or, with 0, disarm) the I1 total shed order by setting the local reserve — see {@link
   * CapacityPolicy.ShedOrder}. 0 or negative (the default) keeps today's absolute never-shed-local
   * rule. Takes effect on the next {@link #admit} (mirrors {@link #setMaxTxCount}).
   */
  public synchronized void setLocalShedReserve(long reserve) {
    capacityPolicy.shedOrder().setReserve(reserve);
  }

  /**
   * Arm (or disarm) the I5 at-cap reject policy — see {@link CapacityPolicy.AtCapReject}. Armed, a
   * new transaction at the tx-count cap is rejected in O(candidate) instead of paying the O(pool)
   * shed; disarmed (the default) keeps today's shed-oldest behaviour byte-for-byte. Takes effect on
   * the next {@link #admit} (mirrors {@link #setMaxTxCount}).
   */
  public synchronized void setAtCapReject(boolean reject) {
    capacityPolicy.atCapReject().arm(reject);
  }

  /**
   * Arm (or disarm) the I6 at-cap incremental shed — see {@link
   * CapacityPolicy.AtCapIncrementalShed}. Armed, a new transaction at the tx-count cap is admitted
   * by evicting the oldest shed-eligible transaction plus its dependent closure in O(closure); it
   * supersedes {@link #setAtCapReject} when both are armed and degrades to that policy's bounded
   * reject wherever it cannot shed within its bounds. Armed is the default: the at-cap policy
   * defaults to SHED (see {@link CapacityPolicy.AtCapPolicy}); {@code setAtCapShedOldest(false)}
   * disarms it explicitly. Takes effect on the next {@link #admit} (mirrors {@link
   * #setMaxTxCount}).
   */
  public synchronized void setAtCapShedOldest(boolean shed) {
    capacityPolicy.atCapShed().arm(shed);
  }

  /**
   * Arm (or disarm) the I8 leaf fallback for the I6 at-cap shed — see {@link
   * CapacityPolicy.AtCapIncrementalShed}. Armed, an at-cap admission whose oldest-root closure is
   * out of bounds (past {@link #MAX_EVICTIONS}, or pass-state-coupled) evicts the newest
   * shed-eligible leaf instead of rejecting. Only meaningful together with {@link
   * #setAtCapShedOldest}. Disarmed (the default) keeps the I6 bounded reject byte-for-byte.
   */
  public synchronized void setAtCapShedLeafFallback(boolean enabled) {
    capacityPolicy.atCapShed().armLeafFallback(enabled);
  }

  /**
   * Bound (or unbound, with {@code 0}) the I6 shed-root walk — see {@link
   * CapacityPolicy.AtCapIncrementalShed}.
   */
  public synchronized void setShedRootProbeBudget(int budget) {
    capacityPolicy.atCapShed().setRootProbeBudget(budget);
  }

  /**
   * Whether the I6 at-cap incremental shed ({@link #setAtCapShedOldest}) is armed — a lock-free
   * {@code volatile} read, NOT a {@code synchronized} one, for the same reason as {@link
   * #sizeLockFree()}: the inbound ingest gate consults it per relayed tx while this monitor can be
   * held for seconds by the adopt-path reconciliation. The 2026-08-29 magic-164 flood measured why
   * the gate needs it: with the shed armed but the gate unaware, every fresh relayed tx at the cap
   * was binned <em>before decode</em>, so the policy built to keep the pool churning never saw a
   * single one (65,536+ pre-decode drops counted while INSERT-relayed ran at ~30/s against ~300/s
   * offered).
   */
  public boolean atCapShedOldestArmed() {
    return capacityPolicy.atCapShed().armed();
  }

  // ----- F4 (capacity back-pressure) --------------------------------------------------------

  /**
   * F4 opt-in admission back-pressure ({@code -Dcardano.bean.mempool.capacityBackpressure}, default
   * OFF): when armed a full mempool never evicts and never refuses for space — a valid candidate
   * that does not fit waits off-monitor until a removal frees room and is then re-judged from
   * scratch, so a transaction that turned invalid while parked is promptly ledger-rejected instead
   * of admitted. Default OFF is today's evict/refuse behaviour byte for byte.
   *
   * <p>Never blocks a forge, chain-sync or block-fetch thread: none of those paths calls {@link
   * #admit} (the forge reads the lock-free snapshot; chain-sync and block-fetch read the chain
   * store), so only N2N {@code TxSubmission2} ingest and N2C {@code LocalTxSubmission} submit
   * threads can park here. The N2N ingest gate ({@code
   * MempoolTxConsumer.configuredCapacityBackpressure}) stands down for the same flag, so a parked
   * ingest stalls its peer's V2 inbound loop at {@code submitReady}: unacked txids stop advancing,
   * so no more acks or requests go out while the pool is full — with the accept/reject scoring and
   * {@code hasTx} dedupe unchanged. N2C has no server-side reply timeout ({@code
   * LocalTxSubmissionServer} blocks in the handler), so a parked submit correctly delays {@code
   * MsgAcceptTx}/{@code MsgRejectTx}.
   *
   * <p>Virtual-thread-safe by the same argument as {@link MempoolChangeSignal} (#197): the wait
   * parks on this dedicated {@link ReentrantLock}/{@link Condition} via {@code LockSupport}, never
   * on the mempool monitor (which stays free while parked) and never via {@code Object.wait}. Lock
   * order is mempool monitor {@code ->} {@code spaceLock}; {@link #parkForSpace} takes {@code
   * spaceLock} only, so there is no inversion.
   */
  private final ReentrantLock spaceLock = new ReentrantLock();

  private final Condition spaceAvailable = spaceLock.newCondition();

  /**
   * F4: bumped by {@link #signalSpace} under {@link #spaceLock} before {@code signalAll}. {@link
   * #admit} reads it before each attempt and {@link #parkForSpace} re-checks it under {@code
   * spaceLock} before awaiting, which closes the lost-wakeup window between the monitor-held "no
   * space" verdict and the await: a removal in that window moves the generation, so the park
   * returns {@code REJUDGE} without waiting. Volatile so {@code admit} reads it without taking
   * {@code spaceLock} (and never the monitor again, keeping the order monitor {@code ->} {@code
   * spaceLock}); writes are serialised by {@code spaceLock}.
   */
  private volatile long spaceGeneration;

  /**
   * Test-only seam: runs after a {@code NEEDS_SPACE} verdict, before the park. Null in production.
   */
  volatile Runnable beforeParkHook;

  /** F4: whether a full pool waits instead of evicting/refusing. Default OFF. */
  private volatile boolean capacityBackpressure;

  /**
   * F4: how long one {@link #admit} waits for space in total, across wakes; {@code <= 0} (the
   * default) means no time limit: the park ends only on a wake (re-judge) or {@link #shutdown}. See
   * {@link #setBackpressureWaitMillis}.
   */
  private volatile long backpressureWaitMillis;

  /** F4: set by {@link #shutdown}; ends every parked wait with a shutdown reject. */
  private volatile boolean shut;

  /**
   * F4: not a verdict. The identity-compared marker a monitor-held attempt returns for a
   * <em>valid</em> candidate when the pool has no space and back-pressure is armed; {@link #admit}
   * parks off-monitor and re-judges on each wake. Never escapes {@link #admit} — and as a {@link
   * Rejected} instance a leak would still read as a refusal, never an accept.
   */
  private static final Result NEEDS_SPACE =
      new Rejected("F4 back-pressure: valid candidate, no space (never returned to a caller)");

  /** F4: how a parked wait ended. */
  private enum WaitEnd {
    /** A removal (or policy change) woke the waiter: re-judge the candidate from scratch. */
    REJUDGE,
    /** The {@link #backpressureWaitMillis} budget ran out: reject for space. */
    TIMED_OUT,
    /** {@link #shutdown} (or an interrupt): reject; the node is going away. */
    SHUT_DOWN
  }

  /**
   * Arm (or disarm) F4 capacity back-pressure: when armed, an admission that would exceed capacity
   * waits for a block drain instead of evicting held transactions or refusing for space; a
   * candidate that can never fit is still rejected. Takes effect on the next {@link #admit}
   * (mirrors {@link #setMaxTxCount}); disarmed (the default) is today's behaviour byte for byte.
   * Wakes parked waiters so a policy change applies without waiting for the next removal.
   */
  public synchronized void setCapacityBackpressure(boolean armed) {
    this.capacityBackpressure = armed;
    signalSpace();
  }

  /**
   * Whether F4 capacity back-pressure is armed — a lock-free {@code volatile} read, like {@link
   * #atCapShedOldestArmed}.
   */
  public boolean capacityBackpressureArmed() {
    return capacityBackpressure;
  }

  /**
   * Bound one {@link #admit}'s total wait for space, across wakes; {@code <= 0} (the default) waits
   * until space frees, the candidate fails re-validation, or {@link #shutdown}. The wait ends with
   * a {@code RESOURCE} reject naming the timeout, never an eviction. Production wires the budget
   * from {@code -Dcardano.bean.mempool.backpressureWaitMillis} (unset means no time limit, matching
   * upstream's blocking {@code addTxs}); see {@code MempoolBoot}.
   */
  public synchronized void setBackpressureWaitMillis(long millis) {
    this.backpressureWaitMillis = Math.max(0, millis);
  }

  /** This {@link #admit}'s total wait budget — see {@link #setBackpressureWaitMillis}. */
  public long backpressureWaitMillis() {
    return backpressureWaitMillis;
  }

  /**
   * F4: end every parked admission wait with a shutdown reject. Idempotent; also wakes waiters
   * parked while the flag was armed and since disarmed. Production calls this from the ServeStage
   * shutdown steps, so parked N2N/N2C submitters wake at once when the node goes away instead of
   * waiting for a drain that never comes.
   */
  public void shutdown() {
    shut = true;
    signalSpace();
  }

  /**
   * F4: wake every parked admit to re-judge. Called after every removal (from the
   * putAccepted/removeAccepted/clearAccepted funnels, so block-drain confirms, eviction commits,
   * expiry sweeps and revalidate drops are all covered), on a back-pressure policy change, and on
   * {@link #shutdown}. The funnels skip it while disarmed — no waiter can exist then — keeping the
   * default path exactly today's. Runs on the caller's thread; the firing removal batches (F5's
   * {@link MempoolCountTrace#removed}, locli-visible as {@code Mempool.RemoveTxs}) are unchanged.
   */
  private void signalSpace() {
    spaceLock.lock();
    try {
      spaceGeneration++;
      spaceAvailable.signalAll();
    } finally {
      spaceLock.unlock();
    }
  }

  /** F4: this {@link #admit}'s park deadline, or {@code 0} for none — see {@link #shutdown}. */
  private long backpressureDeadlineNanos() {
    long waitMillis = backpressureWaitMillis; // single volatile read per admit
    return waitMillis <= 0 ? 0 : System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMillis);
  }

  /**
   * F4: park the calling admit thread off-monitor until a removal frees room (or the policy
   * changed, or {@link #shutdown}). Never called holding the monitor — the whole point is the adopt
   * path's prune/revalidate keeps the monitor while this thread contributes no convoy. Every return
   * of {@link WaitEnd#REJUDGE} (signal, spurious wake, or a generation that already moved)
   * re-judges from scratch in {@link #admit}, so a transaction that turned invalid while parked is
   * promptly ledger-rejected. With {@code deadlineNanos == 0} there is no time limit, but one wake
   * still ends the park.
   *
   * @param deadlineNanos from {@link #backpressureDeadlineNanos}; {@code 0} has no time limit
   * @param observedGeneration {@link #spaceGeneration} read before the verdict being parked on
   * @return {@link WaitEnd#REJUDGE} when the waiter should re-judge, else why the wait ended
   */
  private WaitEnd parkForSpace(long deadlineNanos, long observedGeneration) {
    spaceLock.lock();
    try {
      if (shut) {
        return WaitEnd.SHUT_DOWN;
      }
      if (spaceGeneration != observedGeneration) {
        return WaitEnd.REJUDGE; // a removal signalled since the verdict: do not wait
      }
      if (deadlineNanos == 0) {
        try {
          spaceAvailable.await(); // signalled by signalSpace; one wake (even spurious) re-judges
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          return WaitEnd.SHUT_DOWN;
        }
        return shut ? WaitEnd.SHUT_DOWN : WaitEnd.REJUDGE;
      }
      for (; ; ) {
        if (shut) {
          return WaitEnd.SHUT_DOWN;
        }
        long remaining = deadlineNanos - System.nanoTime();
        if (remaining <= 0) {
          return WaitEnd.TIMED_OUT;
        }
        try {
          spaceAvailable.awaitNanos(remaining);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          return WaitEnd.SHUT_DOWN;
        }
        return WaitEnd.REJUDGE;
      }
    } finally {
      spaceLock.unlock();
    }
  }

  /**
   * How many at-cap shed evictions have happened ({@code EVICT(at-cap-oldest)} / {@code
   * EVICT(at-cap-leaf)}). The trace line for these is throttled to the first occurrence and then
   * one per power of two, so this accessor — not the log — is the rate. See {@link TraceThrottle}.
   */
  public long atCapEvictCount() {
    return atCapEvictTraces.count();
  }

  /**
   * How many single-victim capacity evictions have happened (tx-count cap, byte-budget pressure)
   * whose trace line went through the throttle. Local-origin victims are logged every time and are
   * NOT counted here.
   */
  public long capacityEvictCount() {
    return capacityEvictTraces.count();
  }

  /**
   * How many <em>relayed</em> transactions have been traced-or-throttled at an {@code INSERT}.
   * Local-origin inserts are logged every time and are NOT counted here — see {@link
   * #relayedInsertTraces}.
   */
  public long relayedInsertCount() {
    return relayedInsertTraces.count();
  }

  /**
   * Total {@code [mempool]} trace lines this mempool has actually emitted. The throttle's effect is
   * exactly the gap between this and the per-class counters above; visible so a regression can
   * assert that a sustained at-cap run costs O(log n) lines rather than O(n).
   */
  public long tracedLineCount() {
    return tracedLines.get();
  }

  /**
   * How many held entries the I6 shed-root walk ({@link #selectShedRoots}) has probed in total. The
   * walk skips entries that are permanently ineligible as roots, so this is the cost that grows
   * with a protected prefix rather than with the closure — see {@link
   * CapacityPolicy.AtCapIncrementalShed}.
   */
  public long shedRootProbeCount() {
    return shedRootProbes.get();
  }

  /**
   * I1 diffusion ledger: record that the transaction with this id has been served to at least one
   * peer over TxSubmission2, making it a tier-2 shed candidate (see {@link
   * CapacityPolicy.ShedOrder}). Called by the N2N provider on the first serve of a tx to a peer.
   * <b>Lock-free</b> — the serve path must never queue behind this monitor (PERF-13); a mark racing
   * a concurrent removal leaves at worst one stray entry, swept by {@link #revalidateIncremental}'s
   * retain. Marking an unheld id is harmless for the same reason.
   */
  public void markDiffused(byte[] txId) {
    diffusedIds.add(HEX.formatHex(txId));
  }

  /**
   * Test seam only: wire a wall-clock slot source, so slot-judged rules run at {@code
   * max(tickedSlot, wallClock)} and the E44 prompt expiry eviction is live. No boot calls it since
   * OWNER 2026-11-02 ("align to tip+1"): cardano-node's mempool judges at the successor of its tip
   * and never reads the clock (ouroboros-consensus {@code 2416493b}, {@code Mempool/Impl/Common.hs}
   * {@code tickLedgerState}). Pass {@code null} to clear.
   */
  public synchronized void setWallClockSlot(java.util.function.LongSupplier slotSource) {
    this.wallClockSlot = slotSource;
  }

  /** Whether a wall-clock slot source is wired; the prompt expiry eviction needs one. */
  public synchronized boolean wallClockWired() {
    return wallClockSlot != null;
  }

  /**
   * Wire the live-tip-is-Dijkstra predicate the admit path consults to normalize a submitted Conway
   * 4-element transaction to the native Dijkstra 3-element shape before storing it (see the {@link
   * #dijkstraTip} field). Pass a supplier that tracks the chain tip's era (e.g. {@code () ->
   * currentEraIndex(chainDb) == DIJKSTRA_ERA}), mirroring the N2N diffusion era arm so a tx
   * submitted over N2C on a chain past the Conway→Dijkstra fork is stored (and thus diffused,
   * monitored and forged) in the shape the network accepts. Pass {@code null} to clear (back to the
   * constant-{@code false}, byte-preserving default).
   *
   * <p>WS23c: a Dijkstra tip forces {@link #effectiveProtocolMajor()} to 12, so installing a
   * supplier whose current value differs from the previous one's is exactly as forge-visible as
   * {@link #setProtocolMajor} — see its javadoc. Arm the withhold before the new supplier is
   * installed when it actually flips the effective major under full validation; a call that leaves
   * the effective major unchanged stays a no-op rebuild.
   */
  public void setDijkstraTip(java.util.function.BooleanSupplier tipIsDijkstra) {
    java.util.function.BooleanSupplier resolved =
        tipIsDijkstra == null ? () -> false : tipIsDijkstra;
    boolean owed;
    synchronized (this) {
      int before = effectiveProtocolMajor();
      int after = resolved.getAsBoolean() ? DIJKSTRA_PROTOCOL_MAJOR : protocolMajor;
      owed = fullValidation && after != before;
      if (owed) {
        // Arm before dijkstraTip is replaced — see setProtocolMajor's javadoc for why the write
        // order matters to the lock-free forgeValidationState() reader.
        this.pparamsChangedSinceRebuild = true;
        armForgeRebuildPending();
      }
      this.dijkstraTip = resolved;
      // The validator may already exist. WdrlNotDelegatedToDRep reads its major, not phase-2's.
      if (validator != null) {
        validator.setProtocolMajor(effectiveProtocolMajor());
      }
    }
    if (owed) {
      revalidate(); // off the monitor, same shape as setProtocolParams
    }
  }

  /**
   * The slot the mempool judges at ({@link #effectiveSlot}): the successor of the tip, the forging
   * slot on a forge-time scratch mempool. Upstream's {@code snapshotSlotNo} (LocalTxMonitor) is the
   * same {@code isSlotNo}.
   */
  public synchronized long currentSlot() {
    return effectiveSlot();
  }

  /**
   * NDC-B6: whether {@link #currentSlot} is the slot a block is being forged in (the scratch
   * mempool of {@link #forgeSnapshotUnder}), as opposed to the chain tip.
   */
  private boolean forgeSlotKnown;

  /** The slot upstream's minimumPossibleSlotNo gives a Shelley-based (HFC) block at Origin. */
  static final long MINIMUM_POSSIBLE_SLOT = 0L;

  /**
   * The one rule every slot-judged admission and revalidation check uses (OWNER 2026-11-02, "align
   * to tip+1"), as upstream's {@code tickLedgerState} (ouroboros-consensus {@code 2416493b}, {@code
   * Mempool/Impl/Common.hs}):
   *
   * <pre>{@code
   * tickLedgerState _cfg (ForgeInKnownSlot slot st) = (slot, st)
   * tickLedgerState cfg (ForgeInUnknownSlot st) = (slot, applyChainTick ... slot st)
   *   where slot = case ledgerTipSlot st of
   *     Origin -> minimumPossibleSlotNo (Proxy @blk)
   *     NotOrigin s -> succ s
   * }</pre>
   *
   * The mempool syncs only when the tip changes ({@code implSyncWithLedger}, {@code
   * ForgeInUnknownSlot}) and reads no clock. The forge ticks to its own slot ({@code
   * ForgeInKnownSlot}): that is {@link #forgeSlotKnown}. {@code tip} is a block slot, or -1 at
   * Origin.
   */
  private long tickedSlot(long tip) {
    if (forgeSlotKnown) {
      return tip;
    }
    return tip < 0 ? MINIMUM_POSSIBLE_SLOT : tip + 1;
  }

  /**
   * The slot {@code VotingOnExpiredGovAction} is judged at: {@link #tickedSlot} of the tip. GOV
   * reads the epoch of that ticked state ({@code Rules/Ledger.hs:428-431}); the wall clock plays no
   * part, even where the test seam wires one.
   */
  private long admissionExpirySlot() {
    return tickedSlot(currentSlot); // read once, unlocked like effectiveSlot: one tip old at worst
  }

  /**
   * The validity-interval slot (TX-4), the TTL clock and every revalidation predicate: {@link
   * #tickedSlot} of the tip ({@code max} with the test seam's wall clock when one is wired).
   */
  private long effectiveSlot() {
    return effectiveNow(currentSlot);
  }

  /**
   * Rebuild the mempool against a new chain tip, keeping (in order) only the transactions that
   * still apply. A no-op for the working UTxO in relaxed mode (no tip state), but it still re-runs
   * witness validation.
   */
  public void revalidate(Map<Transaction.Input, UtxoEntry> newTipUtxo) {
    // M-GOD2-RESIDUE: evaluate the held Plutus transactions' scripts off the monitor first; the
    // rebuild below reuses each verdict whose capture still describes the state it validates in.
    List<Phase2Job> jobs;
    int ticket = 0;
    boolean started = false;
    boolean published = false;
    try {
      synchronized (this) {
        ticket = beginFullRebuildPass();
        started = true;
        jobs =
            capturePass(
                fullValidation ? newTipUtxo : null,
                pparams,
                slotTime,
                List.of(),
                List.copyOf(accepted.values()));
      }
      awaitOffMonitorPause();
      Map<String, Phase2Verdict> verdicts = evaluateOffMonitor(jobs);
      synchronized (this) {
        precomputedPhase2.putAll(verdicts);
        try {
          // Apply even if a newer arm is already owed: this pass re-evaluates under the
          // parameters it now sees. It must not be the pass that opens the forge.
          rebuild(newTipUtxo);
          published = true;
        } finally {
          precomputedPhase2.clear();
        }
      }
    } finally {
      if (started) {
        synchronized (this) {
          endFullRebuildPass(ticket, published);
        }
      }
    }
  }

  /** {@link #revalidate(Map)}'s full rebuild, under the monitor. */
  private void rebuild(Map<Transaction.Input, UtxoEntry> newTipUtxo) {
    revalidationPasses++; // instrumentation: the full O(mempool) rebuild pass
    try {
      rebuildNow(newTipUtxo);
    } catch (RuntimeException failed) {
      // Publish did not happen. Keep the withhold, and keep the full-rebuild flag so the next
      // adopt retries. Clearing the flag here would let the incremental path skip the retry and
      // leave the forge empty until something else rebuilt.
      if (forgeRebuildPending) {
        pparamsChangedSinceRebuild = true;
      }
      noteRebuildFailure(failed);
      throw failed;
    }
  }

  private void rebuildNow(Map<Transaction.Input, UtxoEntry> newTipUtxo) {
    invalidateForgeFacts(); // every survivor is re-judged on a possibly different base
    // This is the full rebuild (clear + re-run full Conway phase-1 on every survivor). It re-checks
    // every rule against the current pparams, so it clears the PERF-8 fallback flag: subsequent
    // no-arg revalidate()s may take the incremental fast path again.
    pparamsChangedSinceRebuild = false;
    RuntimeException fault = rebuildFault;
    rebuildFault = null;
    if (fault != null) {
      throw fault;
    }
    // TTL/age backstop (#135): carry forward only txs within maxAgeSlots of their FIRST admission,
    // so a stale tx cannot linger and wedge capacity. Snapshot the admission slots before the
    // rebuild clears them; disabled (keeps all) when maxAgeSlots <= 0 (the default).
    long now = effectiveSlot();
    Map<String, Long> priorSlots = Map.copyOf(admittedAtSlot);
    Set<String> priorLocal = Set.copyOf(localOriginIds); // LF-7 (#186): survive the rebuild
    List<Tx> previous = new ArrayList<>(accepted.size());
    int aged = 0;
    boolean traceCounts = countTraceLive();
    ArrayList<byte[]> traced = null;
    for (Tx tx : accepted.values()) {
      if (!isStale(tx, priorSlots, now)) {
        previous.add(tx);
      } else {
        aged++;
        if (traceCounts) {
          traced = noteCount(traced, tx);
        }
        if (TRACE) {
          // Nested so the hex-format stays inside the trace guard, as it was.
          String agedId = HEX.formatHex(tx.transaction().txId());
          if (priorLocal.contains(agedId) || relayedDropTraces.due()) {
            trace(
                "DROP-ON-REVALIDATE txid="
                    + shortId(agedId)
                    + " reason=stale (age > "
                    + maxAgeSlots
                    + " slots)");
          }
        }
      }
    }
    // #204: the rebuild re-runs the withdrawal drain rule on every survivor, so the whole pass must
    // judge against ONE reward-account instant plus the effects of the survivors it keeps. Opened
    // before setTip() — which builds a fresh validator — so that validator is pinned too. Note the
    // TTL sweep above has already removed aged-out txs from `previous`, so a survivor that only
    // drained because an aged-out ancestor registered its account is re-judged without it.
    beginAccountsPass(List.of(), previous);
    if (fullValidation) {
      setTip(newTipUtxo);
    } else {
      clearAccepted();
      localOriginIds.clear();
      diffusedIds.clear(); // conservative: a rebuild resets diffusion status (tier 2 -> tier 3)
      clearAdmittedStamps();
      bytes = 0;
    }
    rebuilding = true;
    int kept = 0;
    try {
      for (Tx tx : previous) {
        String idHex = HEX.formatHex(tx.transaction().txId());
        if (readd(tx, priorLocal.contains(idHex))) {
          kept++;
        } else if (traceCounts && !accepted.containsKey(idHex)) {
          traced = noteCount(traced, tx);
        }
      }
    } finally {
      rebuilding = false;
      endAccountsPass();
    }
    // readd() -> store() re-stamped each survivor's admission slot to `now`; restore the ORIGINAL
    // so
    // age accrues from first admission (a survivor still ages out on a LATER revalidate).
    for (Tx tx : previous) {
      String idHex = HEX.formatHex(tx.transaction().txId());
      Long orig = priorSlots.get(idHex);
      if (orig != null && admittedAtSlot.containsKey(idHex)) {
        stampAdmitted(idHex, orig);
      }
    }
    refreshForgeSnapshot(); // T22: publish the rebuilt held set to the lock-free forge reader
    // The forge gate is opened by endFullRebuildPass, and only by the last owed pass.
    if (TRACE && (kept > 0 || previous.size() + aged > 0)) {
      trace(
          "REVALIDATE kept="
              + kept
              + " dropped="
              + (previous.size() - kept + aged)
              + " (full="
              + (fullValidation && pparams != null)
              + ") size→"
              + accepted.size());
    }
    // One line for the net drop. The clear inside setTip is not a published count: survivors are
    // stored again before this returns, and store does not admit-observe.
    fireRemoved(traced);
  }

  /**
   * Re-add a survivor during a rebuild ({@link #revalidate}/{@link #setFullValidation}), preserving
   * its local-origin flag and — unlike {@link #add} — LOGGING (LF-7/#186) exactly why it is dropped
   * (duplicate, capacity, or the validation reject reason). Until this, an accepted tx that failed
   * re-validation on the next block/tick vanished with no log line, so an operator saw "accepted
   * then gone" with nothing to explain it. Returns true if re-stored. Runs under the monitor with
   * {@link #rebuilding} set (so {@link #store} emits no per-tx INSERT line).
   *
   * <p>WS54/M1: before re-validating, re-decode the transaction's raw bytes (if any) at the CURRENT
   * {@link #effectiveProtocolMajor()} — the era decoders enforce the redeemer-container rule at
   * decode (WS28), and {@link #validate} only re-checks the already-decoded model, which was built
   * under whatever major was in force when the tx was first admitted. Without this, a transaction
   * admitted with list-form redeemers under Conway (PV 9-11) stayed held — and forgeable — across
   * the Conway→Dijkstra fork, because the full rebuild never re-parsed its bytes at the new major.
   * Upstream re-decodes every held mempool transaction the same way at the hard fork
   * (cardano-ledger {@code a8202cd7f3}, {@code Dijkstra/Translation.hs:53-67}, {@code
   * translateEraThroughCBOR "TxWits"}) and drops one that no longer decodes ({@code
   * Alonzo/TxWits.hs:559-562}). A validation-only tx (no raw bytes) has nothing to re-decode and is
   * unaffected.
   */
  private boolean readd(Tx tx, boolean localOrigin) {
    byte[] txId = tx.transaction().txId();
    String idHex = HEX.formatHex(txId);
    if (accepted.containsKey(idHex)) {
      return false; // duplicate within the survivor set — not a loss, skip quietly
    }
    // WS71 C3: re-store the canonical envelope of the CURRENT tip's era, built from the verbatim
    // parts, before the size is charged. Upstream re-encodes held txs in the new era at the hard
    // fork (Dijkstra/Translation.hs:53-67, translateEraThroughCBOR), so a Conway-shaped tx held
    // across the fork must not keep reaching Dijkstra peers as four elements.
    tx = tx.asCanonicalShape(dijkstraTip.getAsBoolean());
    if (!loweredBudget && bytes + measure(tx) > maxBytes) { // w45a: a lowered budget keeps survivors
      if (TRACE && (localOrigin || relayedDropTraces.due())) {
        trace("DROP-ON-REVALIDATE txid=" + shortId(idHex) + " reason=mempool byte budget exceeded");
      }
      return false;
    }
    tx = redecodeAtCurrentMajor(tx, idHex, localOrigin);
    if (tx == null) {
      return false;
    }
    Optional<Reject> reject = validate(tx);
    if (reject.isPresent()) {
      if (TRACE && (localOrigin || relayedDropTraces.due())) {
        trace(
            "DROP-ON-REVALIDATE txid="
                + shortId(idHex)
                + " origin="
                + (localOrigin ? "local" : "relayed")
                + " reason="
                + reject.get().message());
      }
      return false;
    }
    store(tx, txId, localOrigin);
    return true;
  }

  /**
   * WS54/M1 (ZD3): re-decode a held transaction's raw bytes at the CURRENT {@link #decodeMajor()} —
   * the Dijkstra tip forces 12, else the birth-era floor above the enacted major — keeping its
   * derived validity and withdrawal rule; the form {@link #readd} and {@link
   * #reAdmitDrainedAboveLocked} both re-store. A transaction without raw bytes (validation-only) is
   * returned unchanged. Null, after a trace line, when the bytes no longer decode at this major, so
   * the caller drops it.
   */
  private Tx redecodeAtCurrentMajor(Tx tx, String idHex, boolean localOrigin) {
    // R5-S1-008: the field, not the defensive clone — decode only reads it.
    byte[] raw = tx.standalone;
    if (raw == null) {
      return tx;
    }
    try {
      Tx redecoded = Tx.decode(raw, decodeMajor(), activeTxAdmissionSeam());
      return redecoded
          .withDerivedValidity(tx.valid()) // the DERIVED verdict, never peer-controlled
          .withWithdrawalRule(tx.withdrawalRule());
    } catch (RuntimeException refused) {
      if (TRACE && (localOrigin || relayedDropTraces.due())) {
        trace(
            "DROP-ON-REVALIDATE txid="
                + shortId(idHex)
                + " origin="
                + (localOrigin ? "local" : "relayed")
                + " reason=no longer decodes at protocol major "
                + effectiveProtocolMajor()
                + ": "
                + refused.getMessage());
      }
      return null;
    }
  }

  /**
   * Re-validate the mempool against its current base (POOL-1/POOL-4) — called by the follow loop on
   * each adopted block. In full mode the base is the <em>live</em> UTxO view kept current by the
   * blocks we follow, so re-wrapping it (a) drops transactions whose inputs were spent on-chain
   * (otherwise admitted against a frozen snapshot and re-diffused forever), (b) lets a tx spending
   * a post-snapshot output validate, and (c) rebuilds the working overlay from scratch so it stays
   * bounded by the current mempool rather than growing with every tx ever admitted. A no-op in
   * relaxed mode beyond re-running witness checks.
   *
   * <p>In full-validation mode over a live base this takes the PERF-8 <b>incremental</b> fast path
   * ({@link #revalidateIncremental}) — re-checking only what an adopted block can change for an
   * already-admitted tx — instead of clearing the whole mempool and re-running full Conway phase-1
   * on every held tx. It falls back to the full rebuild when the pparams changed since the last
   * rebuild (see {@link #pparamsChangedSinceRebuild}) — or (WS43) when {@link
   * #effectiveProtocolMajor()} has drifted from the major the held set was last judged under, which
   * a {@link #setDijkstraTip} supplier can do with no setter call at all as the followed chain tip
   * crosses the Conway→Dijkstra fork. The incremental path never re-runs phase-2 script verdicts
   * (see {@link #revalidateIncremental}'s doc), so a major change — setter-driven or
   * supplier-driven — must always take the full rebuild.
   */
  public void revalidate() {
    List<Phase2Job> jobs;
    int ticket = 0;
    boolean started = false;
    boolean published = false;
    try {
      synchronized (this) {
        // WS43: catch a major that moved on its own since the held set was last judged — the one
        // change setProtocolMajor/setDijkstraTip cannot see coming, because nothing calls them.
        // Arm exactly as they do, before anything else, so a concurrent lock-free forge read cannot
        // observe an open gate paired with a stale judgement while this pass is still deciding.
        if (fullValidation && !pparamsChangedSinceRebuild && majorDriftedSinceLastJudged()) {
          pparamsChangedSinceRebuild = true;
          armForgeRebuildPending();
        }
        if (incrementalRevalidationSafe()) {
          revalidateIncremental();
          refreshForgeSnapshot(); // T22: the incremental branch drops in place, so publish here
          return;
        }
        // Relaxed mode (witness re-check), no base yet, pparams changed, or (WS43) the major
        // drifted: full rebuild. M-GOD2-RESIDUE: capture its held Plutus transactions here and
        // evaluate them off the monitor.
        ticket = beginFullRebuildPass();
        started = true;
        jobs =
            capturePass(
                fullValidation ? validationBase : null,
                pparams,
                slotTime,
                List.of(),
                List.copyOf(accepted.values()));
      }
      awaitOffMonitorPause();
      Map<String, Phase2Verdict> verdicts = evaluateOffMonitor(jobs);
      synchronized (this) {
        precomputedPhase2.putAll(verdicts);
        try {
          // Re-decided: the state may have moved while the monitor was free. A pass whose
          // ticket is no longer the newest still rebuilds (so it cannot commit a stale
          // phase-2 verdict) but endFullRebuildPass will not let it open the forge.
          if (incrementalRevalidationSafe()) {
            revalidateIncremental();
          } else {
            rebuild(fullValidation && validationBase != null ? validationBase : Map.of());
            published = true;
          }
        } finally {
          precomputedPhase2.clear();
        }
        // T22: publish to the lock-free forge reader. The incremental branch drops in place (no
        // refresh of its own); the rebuild branch already refreshed, so the guard makes this a
        // no-op.
        refreshForgeSnapshot();
      }
    } finally {
      if (started) {
        synchronized (this) {
          endFullRebuildPass(ticket, published);
        }
      }
    }
  }

  /** Whether {@link #revalidate()} may take the PERF-8 incremental path. */
  private boolean incrementalRevalidationSafe() {
    return fullValidation && validationBase != null && !pparamsChangedSinceRebuild;
  }

  /**
   * WS43: whether {@link #effectiveProtocolMajor()} has moved since the held set was last judged —
   * {@link #forgeValidationSources}' published {@code protocolMajor}. {@link #setProtocolMajor} and
   * {@link #setDijkstraTip} each catch every major change THEY cause by comparing before/after
   * under the monitor; this catches the one they cannot: the {@link #dijkstraTip} supplier they
   * installed returning a different value later, with no call into this class at all, as the
   * followed chain tip crosses the Conway→Dijkstra fork. {@code false} before anything has ever
   * been published ({@link #forgeValidationSources} null) — nothing has been judged yet, so there
   * is nothing to have drifted from.
   */
  private boolean majorDriftedSinceLastJudged() {
    ForgeValidationSources sources = forgeValidationSources;
    return sources != null && sources.protocolMajor() != effectiveProtocolMajor();
  }

  /**
   * PERF-8 incremental revalidation — the fast path for the no-arg {@link #revalidate()} in
   * full-validation mode after an adopted block. Instead of clearing the whole mempool and
   * re-running full Conway phase-1 on every held tx (Ed25519 witness verification, value
   * conservation, the whole UTXO/UTXOW suite), it re-checks only what an adopted block can actually
   * change for a tx that was <em>already admitted</em>:
   *
   * <ol>
   *   <li>whether each input still resolves against the (now block-updated) live base plus the
   *       outputs of still-held mempool ancestors — an input the block spent, or an ancestor that
   *       was itself dropped, means {@code BadInputsUTxO}; and
   *   <li>whether the advanced slot still falls inside the tx's validity interval (TX-4); and
   *   <li>for a tx carrying withdrawals, whether it still drains its reward accounts exactly —
   *       judged in arrival order against an overlay that carries the surviving transactions' own
   *       drains and registrations (#204).
   * </ol>
   *
   * <p><b>Why the other rules need not re-run — byte-identical to the full rebuild.</b> Every held
   * tx passed {@link #validate} when it was admitted (or on the previous rebuild). Of those checks,
   * the vkey/native witnessing, value conservation, min-UTxO, value/collateral size, exec-units,
   * network, and governance rules depend only on the transaction bytes, the protocol parameters,
   * and the <em>immutable</em> resolved-input entries. An adopted block never mutates an existing
   * UTxO entry in place — it only removes spent inputs and adds new outputs — so any input that
   * still resolves resolves to the identical entry, and every one of those rules yields the
   * identical verdict it did at admission.
   *
   * <p><b>The withdrawal rule is the exception, and used to be missed here.</b> This comment
   * previously claimed input-availability and the validity interval were the <em>only</em> things
   * an adopted block could flip. That was false: the withdrawal drain rule is a function of live
   * reward-account state, not of the transaction bytes, so a block (or an epoch boundary) that
   * credits, drains, or de-registers an account flips the verdict of a held withdrawal-bearing tx
   * without touching any of its inputs. Left un-rechecked, such a tx stayed in the mempool and was
   * eventually forged into a block every stock node rejects (#204). It is now re-checked above.
   *
   * <p><b>Why that re-check is not gated on the live accounts version.</b> The held set is itself
   * account state. Held tx A may register or drain an account that held tx B's withdrawal depends
   * on; if A then drops here for a reason that has nothing to do with reward state — it aged out,
   * an input was spent on-chain, the advanced slot left its validity interval — B's verdict flips
   * while the chain's accounts version never moved. A version gate would skip the re-check exactly
   * then and leave B, now invalid, to be forged. So the overlay is rebuilt on every incremental
   * pass and every withdrawal-bearing survivor is re-judged against it. That is close to free: the
   * union scan reads one already-decoded record component per held tx, and when nothing held
   * withdraws there is no snapshot to take and no account state to consult at all.
   *
   * <p>Thus a tx survives here iff it would survive the full rebuild, and the survivors keep their
   * arrival order (the overlay is replayed in that order, so a chained descendant resolves against
   * a kept ancestor and cascades out with a dropped one) — the accept/reject outcome is preserved
   * exactly. (A pparams change is the one thing that can flip a parameter-dependent rule; the
   * no-arg {@link #revalidate()} routes around this path in that case.)
   */
  private void revalidateIncremental() {
    revalidationPasses++; // instrumentation: one O(mempool) overlay rebuild + scan
    long now = effectiveSlot();
    // Fresh overlay over the live base (already carrying this block's spends/produces) and a
    // matching validator — exactly the reset setTip() performs, but WITHOUT clearing the held set.
    // HC6: the pass replaces the shared working overlay and validator before it has finished with
    // the held set. Upstream runs every mempool mutation under withTMVar and restores the original
    // state when it throws (ouroboros-consensus Util/STM.hs:229-266), and every sibling mutation
    // here journals and restores; a non-ValidationException fault mid-pass would otherwise leave
    // `working` holding only a prefix of the held txs' deltas, and the next admit would resolve
    // a held tx's input again (double-spend admitted and diffused). So keep the prior pair and put
    // it back on any throw; `accepted` is only edited after the pass, so it is untouched.
    final Map<Transaction.Input, UtxoEntry> priorWorking = this.working;
    final LedgerValidator priorValidator = this.validator;
    final int priorDropRecords = dropRecorder == null ? 0 : dropRecorder.size();
    boolean passComplete = false;
    // Single pass in arrival order. A LinkedHashMap.values() iterator can't structurally remove a
    // keyed entry, so collect the ids to drop and apply the removals after the pass.
    List<String> toDrop = new ArrayList<>();
    int kept = 0;
    // #204: ONE base snapshot for the whole pass, wrapped in the overlay that carries each
    // surviving
    // transaction's drains and registrations forward (see beginAccountsPass). Unconditional: a
    // survivor's verdict depends on which OTHER held txs survive, not only on the chain's accounts
    // version — see the class of failure described above this method.
    RewardAccountView.Overlay accountsForPass = null;
    try {
      // F2: build both into locals first, so a throw from newValidator (it reads the externally
      // installed tip supplier) cannot leave a fresh overlay paired with the prior validator.
      OverlayUtxoMap freshWorking = new OverlayUtxoMap(validationBase);
      LedgerValidator freshValidator = newValidator(freshWorking, pparams);
      this.working = freshWorking;
      this.validator = freshValidator;
      accountsForPass = beginAccountsPass(List.of(), accepted.values());
      for (Map.Entry<String, Tx> entry : accepted.entrySet()) {
        String idHex = entry.getKey();
        Tx tx = entry.getValue();
        if (incrementalFault != null && kept >= incrementalFaultAfterKept) {
          RuntimeException fault = incrementalFault;
          incrementalFault = null;
          throw fault;
        }
        String dropReason = incrementalDropReason(tx, now, accountsForPass);
        if (dropReason == null) {
          // Still valid: replay its UTXO delta onto the progressive overlay so a chained descendant
          // resolves against it (mirrors applyTransaction's spendAndProduce), and so the working
          // view is correct for subsequent admissions. applyDelta also folds the tx's account
          // effects into the pass overlay, so a later held tx sees this one's drain — and a tx
          // dropped here contributes nothing, which correctly cascades onto anything that was only
          // valid because this one drained an account first.
          applyDelta(tx);
          kept++;
        } else {
          toDrop.add(idHex);
          if (dropRecorder != null && dropRecorder.size() < SHADOW_DETAIL_MAX) {
            dropRecorder.add(shortId(idHex) + ":" + dropReason);
          }
          if (TRACE && (localOriginIds.contains(idHex) || relayedDropTraces.due())) {
            trace("DROP-ON-REVALIDATE txid=" + shortId(idHex) + " reason=" + dropReason);
          }
        }
      }
      passComplete = true;
    } finally {
      endAccountsPass();
      if (!passComplete) {
        this.working = priorWorking;
        this.validator = priorValidator;
        if (dropRecorder != null) {
          while (dropRecorder.size() > priorDropRecords) {
            dropRecorder.remove(dropRecorder.size() - 1);
          }
        }
      }
    }
    boolean traceCounts = countTraceLive();
    ArrayList<byte[]> traced = null;
    for (String idHex : toDrop) {
      Tx removed = removeAccepted(idHex);
      if (removed != null) {
        localOriginIds.remove(idHex);
        diffusedIds.remove(idHex);
        unstampAdmitted(idHex);
        bytes -= measure(removed);
        if (traceCounts) {
          traced = noteCount(traced, removed);
        }
      }
    }
    // I1: sweep any diffusion mark whose tx is no longer held (a lock-free markDiffused can race a
    // concurrent removal by one entry). Bounded by the ledger's own size; once per adopted block.
    diffusedIds.retainAll(accepted.keySet());
    if (TRACE && (kept > 0 || !toDrop.isEmpty())) {
      // R1 observability: this line is emitted only from the FULL pass, so pairing it with the
      // no-op counters shows the fast path's hit ratio at a glance. Without them an armed
      // -Dcardano.bean.mempool.reval.noop is indistinguishable from a disarmed one on a live node
      // — the 2026-09-01 leios investigation could not tell whether the mitigation ever engaged,
      // which left "reconciliation is the forge-blind cost" untestable in production.
      // shadowDiv MUST stay 0: a non-zero value means the fast path disagreed with the full pass.
      trace(
          "REVALIDATE(incremental) kept="
              + kept
              + " dropped="
              + toDrop.size()
              + " (full="
              + (fullValidation && pparams != null)
              + ") size→"
              + accepted.size()
              + " noopVerdicts="
              + revalNoopVerdicts
              + " boundedVerdicts="
              + revalBoundedVerdicts
              + " shadowDiv="
              + revalShadowDivergences
              + " shadowClockDiv="
              + revalShadowClockDivergences
              + " shadowSkipped="
              + revalShadowSkipped
              + " confirmedHeld="
              + lastConfirmedHeld
              + " r1Decline="
              + r1DeclineSummary());
    }
    fireRemoved(traced);
  }

  /**
   * PERF-8: why an already-admitted tx must drop on an incremental revalidate, or {@code null} if
   * it survives. Only the block-/slot-dependent reasons are possible for a previously-valid tx (see
   * {@link #revalidateIncremental}): it aged out (TTL), an input is no longer resolvable, or the
   * advanced slot left its validity interval. Consulted in arrival order against the progressive
   * {@link #working} overlay, so a descendant of a dropped ancestor sees the ancestor's output
   * missing and cascades out.
   */
  private String incrementalDropReason(Tx tx, long now, RewardAccountView.Overlay accountsForPass) {
    // TTL/age backstop (#135) — the same predicate the full rebuild applies.
    if (isStale(tx, admittedAtSlot, now)) {
      return "stale (age > " + maxAgeSlots + " slots)";
    }
    if (!tx.valid()) {
      // B1: a held invalid transaction executes nothing — no withdrawals, certificates, deposits,
      // treasury reads or governance — so none of the account/cert/gov re-checks below can drop
      // it. Only the UTxO/TTL predicates bind: every adopted input (spend ∪ reference ∪
      // collateral) must still resolve, and the validity interval must still contain the slot.
      // Phase-2 is not re-run on the incremental path (the same staleness contract as a held
      // valid tx); the full rebuild re-judges the flag match.
      for (Transaction.Input input : adoptionInputs(tx)) {
        if (!working.containsKey(input)) {
          return "input not in UTxO: " + input;
        }
      }
      if (validator != null) {
        for (TxLevelProjection.TxLevel level : tx.levels()) {
          try {
            validator.requireValidityInterval(level.conway(), now);
          } catch (ValidationException expired) {
            return expired.getMessage();
          }
        }
      }
      return null;
    }
    List<TxLevelProjection.TxLevel> levels = tx.levels();
    RewardAccountView.Overlay txAccounts =
        accountsForPass == null ? null : new RewardAccountView.Overlay(accountsForPass);
    if (txAccounts != null) {
      txAccounts.setWithdrawalPrototype(activeAdmissionGeneration());
    }
    for (int i = 0; i < levels.size(); i++) {
      Transaction levelTx = levels.get(i).conway();
      boolean subLevel = i < levels.size() - 1;
      // #204: the withdrawal drain rule is a function of live reward state, not of the tx bytes, so
      // a block or epoch boundary that credits/drains/de-registers an account flips a held tx's
      // verdict without touching any input — and so does a preceding held tx being dropped from
      // this very pass. Re-checked against the pass overlay; null means no view is wired or
      // nothing held withdraws, never "the state cannot have changed".
      if (!levelTx.withdrawalEntries().isEmpty()) {
        if (txAccounts == null) {
          return "withdrawal present but no reward-account state is wired, so the drain rule cannot"
              + " be enforced";
        }
        try {
          if (subLevel) {
            requireSubLevelWithdrawals(levelTx, accountsForPass, txAccounts);
          } else {
            LedgerValidator.requireWithdrawals(levelTx, txAccounts, tx.withdrawalRule());
          }
        } catch (ValidationException nolongerDrains) {
          return nolongerDrains.getMessage();
        }
      }
      // A held stake certificate is judged against the accounts as they are now, like a withdrawal:
      // another transaction may have landed first, or a held predecessor may have dropped.
      if (LedgerValidator.readsStakeRegistrations(levelTx)) {
        if (txAccounts == null) {
          if (certStateRequired) {
            return "stake certificate present but no reward-account state is wired, so its"
                + " registration rules cannot be enforced";
          }
        } else {
          try {
            LedgerValidator.requireStakeRegistrations(levelTx, txAccounts);
          } catch (ValidationException noLongerRegistered) {
            registrationRefusals.note(noLongerRegistered);
            return noLongerRegistered.getMessage();
          }
        }
      }
      if (txAccounts != null) {
        txAccounts.applyValidated(levelTx);
      }
      if (!levelTx.directDeposits().isEmpty() && txAccounts != null) {
        try {
          requireDirectDepositAccounts(levelTx, txAccounts);
        } catch (ValidationException missingDepositAccount) {
          return missingDepositAccount.getMessage();
        }
      }
      // WS11: treasury and DRep-delegation move without a pparams change, so the incremental path
      // must re-judge them. A dropped predecessor has not replayed its delegation, so a withdrawal
      // that needed it fails here and cascades.
      if (validator != null) {
        try {
          validator.recheckTreasuryValue(levelTx);
          validator.recheckWithdrawalsDelegated(levelTx);
        } catch (ValidationException stale) {
          return stale.getMessage();
        }
      }
    }
    if (levels.size() > 1 && accountsForPass != null) {
      try {
        requireHierarchyWithdrawalBounds(levels, accountsForPass, tx.withdrawalRule());
      } catch (ValidationException exceeded) {
        return exceeded.getMessage();
      }
    }
    // BadInputsUTxO: spend, reference, or collateral the block spent (or a dropped mempool
    // ancestor produced) is gone. Upstream allInputs is the union of those three.
    for (Transaction.Input input : adoptionInputs(tx)) {
      if (!working.containsKey(input)) {
        return "input not in UTxO: " + input;
      }
    }
    // TX-4: the advanced slot may now fall outside the validity interval. Reuse the ledger's own
    // check so the predicate is byte-identical to the full path's applyTransaction.
    if (levels.size() == 1) {
      Transaction levelTx = levels.get(0).conway();
      try {
        validator.requireValidityInterval(levelTx, now);
        validator.requirePoolRetirementEpoch(levelTx, now);
      } catch (ValidationException expired) {
        return expired.getMessage();
      }
      try {
        validator.requireParentStateRules(levelTx);
      } catch (ValidationException parentStateChanged) {
        registrationRefusals.note(parentStateChanged);
        return parentStateChanged.getMessage();
      }
    } else {
      RewardAccountView.Overlay levelAccounts =
          accountsForPass == null ? null : new RewardAccountView.Overlay(accountsForPass);
      if (levelAccounts != null) {
        levelAccounts.setWithdrawalPrototype(activeAdmissionGeneration());
      }
      CertState.DRepRegistrations levelDReps = scratchDRepRegistrations(drepPass, levels);
      CertState levelCerts = certStatePass;
      GovState levelGov = govStatePass;
      boolean anyPoolRegistration = false;
      try {
        for (int i = 0; i < levels.size(); i++) {
          Transaction levelTx = levels.get(i).conway();
          anyPoolRegistration |= levelTx.certificates().poolRegistration();
          if (levelAccounts != null) {
            levelAccounts.applyValidated(levelTx);
          }
          validator.pinAccounts(levelAccounts);
          validator.pinDRepRegistrations(levelDReps);
          validator.setCertState(levelCerts);
          validator.setGovState(levelGov);
          try {
            validator.requireValidityInterval(levelTx, now);
            validator.requirePoolRetirementEpoch(levelTx, now);
          } catch (ValidationException expired) {
            return expired.getMessage();
          }
          try {
            validator.requireLevelStateRules(levelTx);
          } catch (ValidationException parentStateChanged) {
            registrationRefusals.note(parentStateChanged);
            return parentStateChanged.getMessage();
          }
          if (levelDReps != null) {
            levelDReps.applyValidated(levelTx);
          }
          if (levelCerts != null) {
            levelCerts = applyCertificates(levelCerts, levelTx);
          }
          if (levelGov != null && !levelTx.governance().isEmpty()) {
            levelGov = levelGov.applyTx(levelTx.txId(), levelTx.governance());
          }
        }
        if (anyPoolRegistration) {
          try {
            requireHierarchyValueConservation(
                levels, working, pparams, certStatePass, certStateRequired);
          } catch (ValidationException notConserved) {
            return notConserved.getMessage();
          }
        }
      } finally {
        validator.pinAccounts(accountsPass);
        validator.pinDRepRegistrations(drepPass);
        validator.setCertState(certStatePass);
        validator.setGovState(govStatePass);
      }
    }
    return null;
  }

  static CertState.DRepRegistrations scratchDRepRegistrations(
      CertState.DRepRegistrations base, List<TxLevelProjection.TxLevel> levels) {
    if (base == null) {
      return null;
    }
    List<Transaction> txs = new ArrayList<>(levels.size());
    for (TxLevelProjection.TxLevel level : levels) {
      txs.add(level.conway());
    }
    CertState tip = CertState.EMPTY;
    for (Credential drep : LedgerValidator.drepCredentials(txs)) {
      if (base.isRegistered(drep)) {
        tip = tip.registerDRep(drep, 0L);
      }
    }
    for (Transaction t : txs) {
      for (Cert c : t.certificates().certs()) {
        Credential drep =
            switch (c) {
              case Cert.RegDRep r -> r.drep();
              case Cert.UnRegDRep u -> u.drep();
              case Cert.UpdateDRep u -> u.drep();
              default -> null;
            };
        if (drep != null && base.isRegistered(drep)) {
          tip = tip.registerDRep(drep, 0L);
        }
      }
    }
    return new CertState.DRepRegistrations(tip);
  }

  static void requireSubLevelWithdrawals(
      Transaction sub,
      RewardAccountView.AccountFacts original,
      RewardAccountView.AccountFacts current) {
    for (Transaction.Withdrawal w : sub.withdrawalEntries()) {
      Credential c = Addresses.rewardAccountCredential(w.rewardAccount());
      if (c != null && !original.covers(c)) {
        throw new IllegalStateException(
            "reward-account snapshot does not cover an account withdrawn from by a"
                + " sub-transaction of tx "
                + HEX.formatHex(sub.txId())
                + " — the caller's credential union is incomplete");
      }
      if (c == null || !original.isRegistered(c) || !current.isRegistered(c)) {
        throw new ValidationException(
            "sub-transaction withdrawal from an unregistered reward account"
                + " (SubWithdrawalAccountsMissingFromOriginal / SubWithdrawalAccountsMissing) in"
                + " tx "
                + HEX.formatHex(sub.txId()));
      }
    }
    LedgerValidator.requireWithdrawals(sub, current, LedgerValidator.WithdrawalRule.UP_TO_BALANCE);
  }

  static void requireDirectDepositAccounts(
      Transaction level, RewardAccountView.AccountFacts current) {
    for (Transaction.DirectDeposit deposit : level.directDeposits()) {
      Credential c = Addresses.rewardAccountCredential(deposit.rewardAccount());
      if (c != null && !current.covers(c)) {
        throw new IllegalStateException(
            "reward-account snapshot does not cover an account paid a direct deposit by tx "
                + HEX.formatHex(level.txId())
                + " — the caller's credential union is incomplete");
      }
      if (c == null || !current.isRegistered(c)) {
        throw new ValidationException(
            "direct deposit into an unregistered reward account (DirectDepositAccountsMissing /"
                + " MissingAccountsInDirectDeposits) in tx "
                + HEX.formatHex(level.txId()));
      }
    }
  }

  static void requireHierarchyWithdrawalBounds(
      List<TxLevelProjection.TxLevel> levels,
      RewardAccountView.AccountFacts original,
      LedgerValidator.WithdrawalRule topRule) {
    int limit =
        topRule == LedgerValidator.WithdrawalRule.EXACT_DRAIN
                || topRule == LedgerValidator.WithdrawalRule.ZERO_OR_EXACT_DRAIN
            ? levels.size() - 1
            : levels.size();
    Map<Credential, java.math.BigInteger> sums = new LinkedHashMap<>();
    for (int i = 0; i < limit; i++) {
      for (Transaction.Withdrawal w : levels.get(i).conway().withdrawalEntries()) {
        Credential c = Addresses.rewardAccountCredential(w.rewardAccount());
        if (c != null) {
          sums.merge(c, ValueConservation.u64(w.coin()), java.math.BigInteger::add);
        }
      }
    }
    for (Map.Entry<Credential, java.math.BigInteger> e : sums.entrySet()) {
      if (!original.isRegistered(e.getKey())) {
        throw new ValidationException(
            "withdrawal from an unregistered reward account (WithdrawalAccountsMissingFromOriginal)"
                + " in tx "
                + HEX.formatHex(levels.get(levels.size() - 1).txId()));
      }
      java.math.BigInteger balance = ValueConservation.u64(original.balanceOf(e.getKey()));
      if (e.getValue().compareTo(balance) > 0) {
        throw new ValidationException(
            "the withdrawals of the hierarchy from "
                + e.getKey()
                + " total "
                + e.getValue()
                + ", more than its balance "
                + balance
                + " before the transaction (WithdrawalAmountsExceedingOriginalBalance)");
      }
    }
  }

  static void requireHierarchyValueConservation(
      List<TxLevelProjection.TxLevel> levels,
      Map<Transaction.Input, UtxoEntry> baseUtxo,
      ProtocolParams pparams,
      CertState preTxCertState,
      boolean certStateRequired) {
    if (baseUtxo == null) {
      return;
    }
    Transaction parent = levels.get(levels.size() - 1).conway();
    long keyDeposit = pparams == null ? -1 : pparams.keyDeposit();
    boolean parentPoolRegistration = parent.certificates().poolRegistration();
    boolean subPoolRegistration = false;
    for (int i = 0; i < levels.size() - 1; i++) {
      subPoolRegistration |= levels.get(i).conway().certificates().poolRegistration();
    }
    if ((parentPoolRegistration || subPoolRegistration)
        && pparams != null
        && certStateRequired
        && preTxCertState == null) {
      throw new ValidationException(
          "pool registration present but no certificate state is wired; cannot determine the"
              + " required pool deposit in tx "
              + HEX.formatHex(parent.txId()));
    }
    java.math.BigInteger consumed = java.math.BigInteger.ZERO;
    java.math.BigInteger produced = java.math.BigInteger.ZERO;
    for (TxLevelProjection.TxLevel level : levels) {
      Transaction levelTx = level.conway();
      java.math.BigInteger resolvedInputCoin = java.math.BigInteger.ZERO;
      for (Transaction.Input input : levelTx.inputs()) {
        UtxoEntry entry = baseUtxo.get(input);
        if (entry != null) {
          resolvedInputCoin = resolvedInputCoin.add(ValueConservation.u64(entry.coin()));
        }
      }
      consumed =
          consumed.add(ValueConservation.consumedBig(resolvedInputCoin, levelTx, keyDeposit));
      produced = produced.add(ValueConservation.producedBig(levelTx, keyDeposit));
      for (Transaction.DirectDeposit deposit : levelTx.directDeposits()) {
        produced = produced.add(ValueConservation.u64(deposit.coin()));
      }
    }
    boolean poolDepositsPriced = !subPoolRegistration && preTxCertState != null && pparams != null;
    if ((parentPoolRegistration || subPoolRegistration) && !poolDepositsPriced) {
      if (consumed.compareTo(produced) < 0) {
        throw new ValidationException(
            "aggregate value created (consumed "
                + consumed
                + " < produced "
                + produced
                + ") in tx "
                + HEX.formatHex(parent.txId()));
      }
      return;
    }
    if (parentPoolRegistration) {
      Set<String> newPools = new HashSet<>();
      for (Cert cert : parent.certificates().certs()) {
        if (cert instanceof Cert.PoolRegister registration) {
          String poolId = HEX.formatHex(registration.poolId());
          if (!preTxCertState.isPoolRegistered(poolId)) {
            newPools.add(poolId);
          }
        }
      }
      produced =
          produced.add(
              ValueConservation.u64(pparams.poolDeposit())
                  .multiply(java.math.BigInteger.valueOf(newPools.size())));
    }
    if (!consumed.equals(produced)) {
      throw new ValidationException(
          "aggregate value not conserved (consumed "
              + consumed
              + " != produced "
              + produced
              + ") in tx "
              + HEX.formatHex(parent.txId()));
    }
  }

  private void applyDelta(Tx tx) {
    if (!tx.valid()) {
      // B1: an admitted invalid transaction executes nothing — replay only its collateral delta,
      // never its spends, drains or registrations, or the overlay would diverge from the chain
      // (which consumes only the collateral) and the forge would pack an invalid block.
      for (TxLevelProjection.TxLevel level : tx.levels()) {
        applyInvalidDeltaTo(working, level.conway());
      }
      return;
    }
    for (TxLevelProjection.TxLevel level : tx.levels()) {
      applyDelta(level.conway());
    }
  }

  /**
   * PERF-8: replay a kept tx's UTXO state transition onto the working overlay — spend its inputs,
   * produce its outputs — <b>without</b> re-running validation (it already passed). Identical to
   * {@link LedgerValidator}'s {@code spendAndProduce}; reuses {@link LedgerValidator#entryOf} so
   * the produced entries match the block path byte-for-byte.
   */
  private void applyDelta(Transaction tx) {
    applyDeltaTo(working, tx);
    // #204: the account delta is the same "this tx stays" decision as the UTxO delta, so it is
    // replayed with it — a kept withdrawal empties its account for every later tx in the pass. Only
    // inside a pass; outside one there is no sequence to maintain.
    if (accountsPass != null) {
      accountsPass.applyValidated(tx);
    }
    if (drepPass != null) {
      drepPass.applyValidated(tx); // the same "this tx stays" decision, for the DRep set
    }
    foldIntoCertStatePass(tx);
    if (validator != null) {
      if (certStatePass != null) {
        validator.replayCertificateEffects(
            tx, certStatePass); // includes the DRep-delegation overlay
      } else {
        validator.replayDRepDelegationEffects(tx);
      }
    }
    if (govStatePass != null && !tx.governance().isEmpty()) {
      govStatePass = govStatePass.applyTx(tx.txId(), tx.governance());
    }
    if (govStatePass != null && validator != null) {
      validator.replayGovernanceEffects(tx);
    }
  }

  static void applyDeltaTo(Map<Transaction.Input, UtxoEntry> overlay, Tx tx) {
    if (!tx.valid()) {
      // B1: every overlay replay (POOL-01 scratch/rebuild, phase-2 capture views, forge-subset
      // recheck) folds a held invalid transaction as collateral-only, like the chain does.
      for (TxLevelProjection.TxLevel level : tx.levels()) {
        applyInvalidDeltaTo(overlay, level.conway());
      }
      return;
    }
    for (TxLevelProjection.TxLevel level : tx.levels()) {
      applyDeltaTo(overlay, level.conway());
    }
  }

  /**
   * Replay a transaction's UTxO state transition onto {@code overlay} — spend its inputs, produce
   * its outputs — <b>without</b> re-running validation (POOL-1/POOL-01; the tx already passed).
   * Reuses {@link LedgerValidator#entryOf} so the produced entries match the block path
   * byte-for-byte. Used both for the live working overlay and for the POOL-01 scratch/rebuild
   * overlays.
   */
  static void applyDeltaTo(Map<Transaction.Input, UtxoEntry> overlay, Transaction tx) {
    for (Transaction.Input input : tx.inputs()) {
      overlay.remove(input);
    }
    List<Transaction.Output> outputs = tx.outputs();
    byte[] txId = tx.txId();
    for (int i = 0; i < outputs.size(); i++) {
      overlay.put(new Transaction.Input(txId, i), LedgerValidator.entryOf(outputs.get(i)));
    }
  }

  /**
   * POOL-01: whether every adopted input of {@code tx} resolves in {@code overlay} — the cheap
   * survivor replay check (a survivor whose ancestor was evicted no longer resolves and is
   * cascade-dropped). Adoption inputs are spend ∪ reference across all levels plus top-level
   * collateral: a survivor whose collateral spends an evicted ancestor's output must drop too, or
   * the held set keeps a transaction that can never resolve (MEM42-1).
   */
  private static boolean resolves(Tx tx, Map<Transaction.Input, UtxoEntry> overlay) {
    for (Transaction.Input input : adoptionInputs(tx)) {
      if (!overlay.containsKey(input)) {
        return false;
      }
    }
    return true;
  }

  /**
   * POOL-01: rebuild the working overlay (and its validator) as a fresh replay of the held set over
   * the live base, restoring the invariant {@code working == replay(accepted over validationBase)}.
   * Called after a structural change to the held set that does not itself replay deltas ({@link
   * #remove}), so a removed/evicted transaction's outputs cannot linger in the overlay and be spent
   * by a later child (failure mode ii). A no-op in relaxed mode (no overlay). Runs under the
   * monitor.
   */
  private void rebuildWorkingOverlay() {
    if (!fullValidation || validationBase == null) {
      return; // relaxed mode: no UTxO overlay to maintain
    }
    revalidationPasses++; // instrumentation: a second O(mempool) rebuild (Fix B collapses this)
    // HC6/F1: build into locals and publish only on success. A fault mid-replay (decode-on-demand
    // entryOf) then leaves the prior overlay in place, whose spends still cover every held input,
    // instead of a prefix that lets the next admit double-spend a later held tx's input.
    try {
      OverlayUtxoMap fresh = new OverlayUtxoMap(validationBase);
      LedgerValidator freshValidator = newValidator(fresh, pparams);
      int replayed = 0;
      for (Tx tx : accepted.values()) {
        throwInjectedReplayFault(replayed++);
        applyDeltaTo(fresh, tx);
      }
      this.working = fresh;
      this.validator = freshValidator;
    } catch (RuntimeException failed) {
      // Fail closed. Here `accepted` has already shrunk, so the prior overlay still holds the
      // removed txs' outputs: keeping it would admit a dependent against an output that no longer
      // exists and the forge could pack an invalid block. The overlay must never contain outputs
      // of txs that are not in the mempool, so drop the whole held set (as a tip reset does, and
      // as upstream's resync would) and say so loudly.
      overlayFaultResets++;
      LOG.log(
          System.Logger.Level.ERROR,
          "mempool overlay rebuild after remove() failed ("
              + overlayFaultResets
              + "); the held set was reset to empty to keep the overlay consistent",
          failed);
      resetHeldSetFailClosed();
    }
  }

  /** Fault-driven resets of the held set by {@link #rebuildWorkingOverlay}. */
  private long overlayFaultResets;

  /** How many times a failed {@code remove()} overlay rebuild reset the held set. */
  synchronized long overlayFaultResetCount() {
    return overlayFaultResets;
  }

  /** The held-set part of {@link #setTip}: empty overlay over the live base, nothing held. */
  private void resetHeldSetFailClosed() {
    invalidateForgeFacts();
    this.working = new OverlayUtxoMap(validationBase);
    this.validator = newValidator(working, pparams);
    clearAccepted();
    this.localOriginIds.clear();
    this.diffusedIds.clear();
    clearAdmittedStamps();
    this.bytes = 0;
  }

  /**
   * Test seam (HC6/F1): the next {@link #rebuildWorkingOverlay} or re-admit replay throws {@code
   * fault} once it has replayed {@code afterTxs} held transactions. One shot.
   */
  void failNextOverlayReplay(int afterTxs, RuntimeException fault) {
    synchronized (this) {
      this.replayFaultAfter = afterTxs;
      this.replayFault = Objects.requireNonNull(fault, "fault");
    }
  }

  private RuntimeException replayFault;
  private int replayFaultAfter;

  private void throwInjectedReplayFault(int replayed) {
    if (replayFault != null && replayed >= replayFaultAfter) {
      RuntimeException fault = replayFault;
      replayFault = null;
      throw fault;
    }
  }

  /**
   * Drop the given transactions once a block confirmed them, recording each into the volatile-tip
   * re-admit buffer under the current TIP slot (the block that confirmed them, not the slot the
   * mempool judges at, which is its successor). Prefer {@link #remove(Collection, long)} on the
   * block-adoption / forge paths, which pass the confirming block's exact slot so a later rollback
   * can tell whether the confirming block was reorged away (defect B).
   */
  public synchronized void remove(Collection<byte[]> ids) {
    remove(ids, currentSlot);
  }

  /**
   * Drop the given transactions, recording each into the {@link #drainedAtTip} re-admit buffer with
   * {@code confirmingSlot} — the slot of the block that confirmed them. On a subsequent rollback
   * {@link #reAdmitDrainedAbove} restores every drained tx whose confirming block sits above the
   * rolled-back-to point, so a self-forged block that loses an equal-height fork (or any orphaned
   * block) does not permanently strand its transactions (defect B, the cycling local pool txs).
   */
  public synchronized void remove(Collection<byte[]> ids, long confirmingSlot) {
    HexFormat hex = HEX;
    int removed = 0;
    boolean traceCounts = countTraceLive();
    ArrayList<byte[]> traced = null;
    for (byte[] id : ids) {
      String idHex = hex.formatHex(id);
      boolean local = localOriginIds.contains(idHex);
      Tx tx = removeAccepted(idHex);
      if (tx != null) {
        localOriginIds.remove(idHex);
        diffusedIds.remove(idHex);
        Long admittedSlot = unstampAdmitted(idHex); // AD87: carried to the re-admit buffer
        bytes -= measure(tx);
        removed++;
        if (traceCounts) {
          traced = noteCount(traced, tx);
        }
        // Buffer the drained tx so a rollback of its confirming block can bring it back. Re-insert
        // to keep it in most-recently-drained order (LinkedHashMap eviction is oldest-first).
        drainedAtTip.remove(idHex);
        drainedAtTip.put(idHex, new Drained(tx, confirmingSlot, local, admittedSlot));
      }
    }
    // drift (defect B): housekeep the drained-tx re-admit buffer (independent of
    // `working`/`accepted`).
    evictSettledDrained();
    if (removed > 0) {
      // POOL-01 (A2): keep working == replay(held), so a removed transaction's outputs cannot
      // linger
      // in the overlay and be spent by a later child (failure mode ii). A no-op in relaxed mode.
      rebuildWorkingOverlay();
      if (TRACE) {
        trace("REMOVE n=" + removed + " (drained/landed) size→" + accepted.size());
      }
    }
    refreshForgeSnapshot(); // T22: publish the shrunk held set to the lock-free forge reader
    fireRemoved(traced);
  }

  /**
   * Adopt-throughput Fix B (lode/plan/leios-adopt-throughput-under-load.md): the block-adoption
   * prune done in a <b>single</b> overlay rebuild instead of the redundant {@code remove}+{@code
   * revalidate} double. It advances the validity-interval clock to {@code confirmingSlot}, drops
   * the confirmed ids <em>and</em> their TTL/origin/drained bookkeeping — the body of {@link
   * #remove(Collection, long)} <em>minus</em> its {@link #rebuildWorkingOverlay} — then runs the
   * incremental {@link #revalidate()} <b>once</b> (which rebuilds the working overlay and re-scans
   * the survivors against the now block-updated live base). {@code remove}'s discarded overlay
   * rebuild (immediately replaced by {@code revalidateIncremental}'s fresh overlay at {@link
   * #revalidateIncremental}) is pure waste on the adopt path; skipping it halves the {@code
   * O(mempool)} passes.
   *
   * <p>Produces the <b>identical</b> held set as {@code setCurrentSlot}+{@code remove}+{@code
   * revalidate} — only the number of overlay rebuilds differs (proven by the adopt-throughput
   * regression's equivalence predicate). The drained-tx re-admit buffer ({@link #drainedAtTip}) is
   * recorded exactly as {@code remove} does, so a later rollback re-admits abandoned confirmations
   * (defect B).
   *
   * <p>This is also the single flush point Fix A's batched adopt calls once per adopted chunk, with
   * {@code ids} the union of the chunk's confirmed ids and {@code confirmingSlot} the chunk's last
   * slot — sound because a survivor's drop reason depends only on the final UTxO + slot, both
   * reflected here.
   *
   * <p>PRUNE-NESTED-REBUILD: the removal runs under the monitor, then {@link #revalidate()} runs
   * <em>after</em> that section. A pparams change makes {@code revalidate} take the full rebuild,
   * whose phase-2 pass evaluates off the monitor (M-GOD2-RESIDUE). Calling it from a {@code
   * synchronized} method kept the monitor held across that pass, because the lock is re-entrant.
   * When a rebuild is owed the forge view is withheld before the monitor is released, and released
   * only once the rebuild publishes — see {@link #forgeRebuildPending}.
   */
  public void pruneConfirmed(Collection<byte[]> ids, long confirmingSlot) {
    synchronized (this) {
      drainConfirmed(ids, confirmingSlot);
      if (pparamsChangedSinceRebuild) {
        armForgeRebuildPending();
      }
    }
    revalidate();
  }

  /** {@link #pruneConfirmed(Collection, long)}'s removal. Caller holds the monitor. */
  private void drainConfirmed(Collection<byte[]> ids, long confirmingSlot) {
    this.currentSlot =
        confirmingSlot; // advance the validity-interval clock (setCurrentSlot inlined)
    // Plan item (b): how many of this block's ids were actually HELD. `kept=10000 dropped=0` with
    // confirmedHeld=0 says ids INTERSECT held was empty, which refutes "every block confirms held
    // transactions"; a large value confirms it. One number, one settled argument.
    int held = 0;
    boolean traceCounts = countTraceLive();
    ArrayList<byte[]> traced = null;
    if (!ids.isEmpty()) {
      HexFormat hex = HEX;
      for (byte[] id : ids) {
        String idHex = hex.formatHex(id);
        boolean local = localOriginIds.contains(idHex);
        Tx tx = removeAccepted(idHex);
        if (tx != null) {
          held++;
          localOriginIds.remove(idHex);
          diffusedIds.remove(idHex);
          Long admittedSlot = unstampAdmitted(idHex); // AD87: carried to the re-admit buffer
          bytes -= measure(tx);
          if (traceCounts) {
            traced = noteCount(traced, tx);
          }
          // Buffer the drained tx so a rollback of its confirming block can bring it back; keep
          // most-recently-drained order (LinkedHashMap eviction is oldest-first). Mirrors remove().
          drainedAtTip.remove(idHex);
          drainedAtTip.put(idHex, new Drained(tx, confirmingSlot, local, admittedSlot));
        }
      }
      evictSettledDrained();
    }
    lastConfirmedHeld = held;
    fireRemoved(traced);
  }

  /**
   * R1 (the reconciliation no-op detector; {@code lode/plan/mempool-flood-ingest-and-diffusion.md}
   * §3 D3/R1): {@link #pruneConfirmed(Collection, long)} with the adopted block/chunk's <b>spent
   * inputs</b> alongside its confirmed ids, so a reconciliation that provably touches nothing held
   * can short-circuit to advancing the slot — no O(mempool) overlay rebuild, no per-tx re-checks,
   * no forge-readiness blackout. Measured live, 377,908 re-validations across 40 passes produced 30
   * drops (0.01% useful work) at p50 3.4 s / max 7.5 s per pass.
   *
   * <p><b>Caller contract.</b> {@code blockSpentInputs} must be the complete set of inputs the
   * adopted block/chunk spent from the ledger — the union over exactly the transactions whose ids
   * are in {@code ids} (including any certified-EB closure the UTxO fold applied). The base the
   * working overlay wraps must have been mutated ONLY by that block application since the last
   * reconciliation (the existing sink ordering). A caller that cannot guarantee either passes
   * {@code null}, which always takes the full pass — as does the two-arg overload, so every
   * existing call site is byte-for-byte unchanged.
   *
   * <p><b>Why the skipped pass is sound.</b> The overlay's base is the LIVE view ({@link
   * OverlayUtxoMap} reads fall through to it), so the block's spends and produces are already
   * visible with no rebuild. If nothing held was confirmed ({@code ids} ∩ held = ∅), no held
   * read-input was spent ({@code blockSpentInputs} ∩ {@link #watchedInputRefs} = ∅), no held
   * validity bound or TTL trips at the new slot (exact min/max bucket checks — the identical
   * predicates {@code incrementalDropReason} applies), and nothing held is account-relevant, then
   * every drop reason evaluates to "keep" and {@code working == replay(held over base')} holds
   * verbatim — the overlay layers only the held txs' tombstones and outputs, all untouched. The one
   * tombstone subtlety (a held child's overlay-resolved spend gains a base entry only when its held
   * parent lands on-chain) is covered by the confirmed-ids check: that parent is held, so the fast
   * path falls back. Housekeeping the full path does per call ({@code evictSettledDrained}) is
   * deferred — every consumer of the drained buffer re-checks the horizon itself.
   *
   * <p>Gated by {@link #revalNoopDetector} (default OFF). The shadow verify ({@link
   * #revalShadowEvery}) runs the full pass on every Nth no-op verdict and counts disagreements
   * ({@link #revalShadowDivergences()}) — log-and-count, never a crash; the shadowed call ends in
   * the full pass's (correct) state either way.
   */
  public void pruneConfirmed(
      Collection<byte[]> ids, Collection<Transaction.Input> blockSpentInputs, long confirmingSlot) {
    PendingShadow shadow = null;
    synchronized (this) {
      switch (pruneConfirmedFast(ids, blockSpentInputs, confirmingSlot)) {
        case DONE -> {
          return;
        }
        case DONE_SHADOW -> {
          shadow = pendingShadow;
          pendingShadow = null;
        }
        case FULL -> {
          drainConfirmed(ids, confirmingSlot);
          if (pparamsChangedSinceRebuild) {
            armForgeRebuildPending();
          }
        }
      }
    }
    // ZD130: the shadow's honest full pass runs here, off the monitor, like the full pass below —
    // run inside it, the re-entrant monitor would pin the off-monitor phase-2 evaluation of
    // revalidate() (M-GOD2) to the caller's section, on the ops posture that arms the shadow.
    if (shadow != null) {
      runShadowVerify(shadow);
      return;
    }
    // The full pass, off the caller's monitor section, so a pparams rebuild evaluates off it.
    revalidate();
  }

  /** What {@link #pruneConfirmedFast} decided. */
  private enum FastResult {
    /** The fast path finished the call; the caller must not revalidate. */
    DONE,
    /** The fast path judged the call; the shadow verify still owes its pass, off the monitor. */
    DONE_SHADOW,
    /** The fast path declined: drain and run the full pass. */
    FULL
  }

  /**
   * A shadow verify owed after the monitor is released: the held set and clock frontier as the fast
   * path left them, and what the honest full pass needs to re-run. {@code ids} is null for R7,
   * whose bounded removal already happened.
   */
  private record PendingShadow(
      String rule,
      Set<String> before,
      ClockFrontier frontier,
      long decisionNow,
      Collection<byte[]> ids,
      long confirmingSlot,
      long heldChanges) {}

  /** Set by {@link #pruneConfirmedFast} under the monitor; taken by {@link #pruneConfirmed}. */
  private PendingShadow pendingShadow;

  /**
   * ZD130: how many times the held set changed by a thread other than the shadow pass in flight.
   * The shadow runs off the monitor, so another thread may admit, evict or drop between the
   * before-set it captured and its comparison; such a change is not the fast path's doing and must
   * not read as a divergence. Bumped by the three store funnels; guarded by the monitor.
   */
  private long foreignHeldChanges;

  /**
   * The thread running a shadow pass (null otherwise): its own funnel calls are not foreign. One
   * field: shadow passes must not overlap. If pass A and pass B overlapped while this field names
   * B, A's own funnel calls would count as foreign, A would skip, and a real divergence would be
   * hidden. Overlap cannot happen today: the only production caller is {@code
   * MempoolPruneBlockSink} (:509/:832), which is serialized, and {@code Mempool} starts no threads.
   */
  private Thread shadowPassThread;

  /** Shadow verdicts discarded because the held set changed under them (ZD130). */
  private long revalShadowSkipped;

  /** Called by the store funnels, under the monitor, after any change to the held set. */
  private void noteHeldChange() {
    if (Thread.currentThread() != shadowPassThread) {
      foreignHeldChanges++;
    }
  }

  /**
   * ZD130: shadow comparisons dropped because another thread changed the held set while the shadow
   * pass ran off the monitor. Not a divergence; a count so the drop is visible.
   */
  public synchronized long revalShadowSkipped() {
    return revalShadowSkipped;
  }

  /**
   * The R1/R7 decisions of {@link #pruneConfirmed(Collection, Collection, long)}. Says whether the
   * fast path finished the call, owes a shadow verify, or declined. Caller holds the monitor.
   */
  private FastResult pruneConfirmedFast(
      Collection<byte[]> ids, Collection<Transaction.Input> blockSpentInputs, long confirmingSlot) {
    // WS54/M2: majorDriftedSinceLastJudged() is otherwise consulted only inside revalidate() — and
    // this fast path, when it fires, never calls revalidate() at all. Arm exactly as revalidate()
    // does (same WS43 reasoning: before anything else, so a concurrent lock-free forge read cannot
    // observe an open gate paired with a stale judgement), so a no-op verdict below can never
    // certify a held set judged under a major the followed chain has already left behind.
    boolean majorDrifted =
        fullValidation && !pparamsChangedSinceRebuild && majorDriftedSinceLastJudged();
    if (majorDrifted) {
      this.pparamsChangedSinceRebuild = true;
      armForgeRebuildPending();
    }
    long decisionSlot = effectiveNow(confirmingSlot);
    // Plan item (b): the pre-gate declines are attributed individually. As one &&-chain they were
    // indistinguishable, so a detector frozen by (say) a null spent-set looked identical to one
    // structurally inapplicable — and the wrong story was told for hours on that ambiguity.
    if (!revalNoopDetector) {
      declined(R1Decline.DETECTOR_OFF);
    } else if (blockSpentInputs == null) {
      declined(R1Decline.SPENT_NULL);
    } else if (!fullValidation || validationBase == null) {
      declined(R1Decline.NO_BASE_OR_RELAXED);
    } else if (majorDrifted) {
      declined(R1Decline.MAJOR_DRIFTED);
    } else if (pparamsChangedSinceRebuild) {
      declined(R1Decline.PPARAMS_CHANGED);
    }
    if (revalNoopDetector
        && blockSpentInputs != null
        && fullValidation
        && validationBase != null
        && !pparamsChangedSinceRebuild
        && reconciliationIsNoOp(ids, blockSpentInputs, confirmingSlot)) {
      revalNoopVerdicts++;
      if (revalShadowEvery > 0 && revalNoopVerdicts % revalShadowEvery == 0) {
        // decisionSlot is captured HERE, at the slot the fast path actually judged at. Deriving it
        // inside the shadow would re-read a clock that has already moved, which is exactly the
        // movement the classifier exists to detect — it would mask every benign race as unsound.
        pendingShadow =
            new PendingShadow(
                "R1",
                Set.copyOf(accepted.keySet()),
                clockFrontier(),
                decisionSlot,
                ids,
                confirmingSlot,
                foreignHeldChanges);
        return FastResult.DONE_SHADOW;
      }
      // The no-op fast path: the held set, its overlay and every verdict are already correct
      // against the block-updated live base; only the validity-interval clock moves.
      this.currentSlot = confirmingSlot;
      return FastResult.DONE;
    }
    // R7: the block DID confirm something held — the case R1 must decline and, on a network where
    // this node is the transaction source, the case that is always taken. Remove exactly the
    // confirmed set instead of rebuilding the overlay over the whole pool.
    if (reconcileConfirmedSet
        && blockSpentInputs != null
        && fullValidation
        && validationBase != null
        && !pparamsChangedSinceRebuild
        && pruneConfirmedBounded(ids, blockSpentInputs, confirmingSlot)) {
      revalBoundedVerdicts++;
      if (revalShadowEvery > 0 && revalBoundedVerdicts % revalShadowEvery == 0) {
        pendingShadow =
            new PendingShadow(
                "R7",
                Set.copyOf(accepted.keySet()),
                clockFrontier(),
                effectiveNow(confirmingSlot),
                null,
                confirmingSlot,
                foreignHeldChanges);
        return FastResult.DONE_SHADOW;
      }
      return FastResult.DONE;
    }
    return FastResult.FULL;
  }

  /**
   * R7: reconcile an adopted block by removing exactly the transactions it confirmed, in time
   * bounded by the confirmed set rather than the pool. Returns {@code false} — having mutated
   * nothing — whenever the bounded argument does not hold, and the caller takes the full pass.
   *
   * <p><b>Why the skipped rebuild is sound.</b> The working overlay's base is the LIVE view, and
   * the block has already been folded into it, so for a confirmed transaction the base now says
   * exactly what its overlay contribution said: each produced output is a base entry, and each
   * spent input is spent in the base. Erasing the overlay's now-redundant copy therefore leaves
   * precisely the visible state a fresh replay would build. Every surviving transaction's verdict
   * is untouched, provided the three refusals below hold.
   *
   * <p><b>Three refusals, each load-bearing.</b>
   *
   * <ul>
   *   <li><b>A held reader of a confirmed transaction's output.</b> This is where confirmation
   *       differs from I6 eviction and why {@code collectDependentClosure} must NOT be reused here:
   *       an evicted parent's dependents become unresolvable and are swept, but a
   *       <em>confirmed</em> parent's output is on chain, so its dependents stay VALID and sweeping
   *       them would drop good transactions. The overlay key is also contended — the child's spend
   *       tombstones the very output the parent produced — so erasing the parent's contribution
   *       could resurrect a spent output. Rather than carry two undo semantics in one journal,
   *       refuse and let the full pass re-base the child.
   *   <li><b>A block-spent input some held transaction reads.</b> That transaction is now {@code
   *       BadInputsUTxO} and must be dropped with I6's <em>eviction</em> semantics, not these.
   *       Mixing the two in one journal is the same hazard; refuse.
   *   <li><b>Pass state.</b> {@link #touchesPassState} — removing a withdrawal/certificate/gov
   *       transaction can flip verdicts for transactions outside the input graph, which no index
   *       here can see (#204).
   * </ul>
   *
   * <p>The remaining validity-clock refusals (TTL, {@code invalid_before}/{@code
   * invalid_hereafter}, a negative or regressing slot) are the exact predicates {@link
   * #reconciliationIsNoOp} applies, because a bounded removal still advances the clock for every
   * surviving transaction.
   */
  private boolean pruneConfirmedBounded(
      Collection<byte[]> ids, Collection<Transaction.Input> blockSpentInputs, long confirmingSlot) {
    if (!(working instanceof OverlayUtxoMap overlay)) {
      return false; // relaxed mode / no overlay installed — correctness beats the bound
    }
    long now = effectiveNow(confirmingSlot);
    if (now < 0 || accountRelevantHeld > 0) {
      return false;
    }
    if (maxAgeSlots > 0
        && !admittedBuckets.isEmpty()
        && now - admittedBuckets.firstKey() > maxAgeSlots) {
      return false; // some held tx ages out — the full pass owns TTL
    }
    if (!expiryBuckets.isEmpty() && now >= expiryBuckets.firstKey()) {
      return false;
    }
    if (!startBuckets.isEmpty() && Long.compareUnsigned(now, startBuckets.lastKey()) < 0) {
      return false;
    }
    LinkedHashSet<String> removal = new LinkedHashSet<>();
    for (byte[] id : ids) {
      String idHex = HEX.formatHex(id);
      Tx held = accepted.get(idHex);
      if (held == null) {
        continue; // confirmed but never held — nothing to do for it
      }
      if (touchesPassState(held)) {
        return false; // refusal 3
      }
      for (TxLevelProjection.TxLevel level : held.levels()) {
        byte[] memberId = level.txId();
        int outs = level.outputs().size();
        for (int i = 0; i < outs; i++) {
          if (watchedInputRefs.containsKey(new Transaction.Input(memberId, i))) {
            return false; // refusal 1
          }
        }
      }
      if (removal.size() >= MAX_EVICTIONS) {
        return false; // bound the undo work under the monitor, like every other bounded path
      }
      removal.add(idHex);
    }
    if (removal.isEmpty()) {
      return false; // nothing held was confirmed — not this path's case
    }
    // Refusal 2, applied only AFTER the removal set is known. blockSpentInputs necessarily contains
    // the spends of the confirmed transactions themselves, so the reader it finds for those is the
    // confirmed transaction — precisely the case being handled. Only a reader OUTSIDE the removal
    // set is a genuine BadInputsUTxO victim, and that one needs I6's eviction undo, not this one.
    for (Transaction.Input spent : blockSpentInputs) {
      Set<String> readers = watchedInputRefs.get(spent);
      if (readers == null) {
        continue;
      }
      for (String reader : readers) {
        if (!removal.contains(reader)) {
          return false;
        }
      }
    }
    // Undo exactly the removal set's overlay contributions, journaling each touched key so a
    // failure restores the overlay bit-for-bit. Each key is touched once: no two held transactions
    // spend the same key, and refusal 1 guarantees no survivor reads a member's output.
    Set<String> removedLevelIds = new HashSet<>();
    for (String idHex : removal) {
      for (TxLevelProjection.TxLevel level : accepted.get(idHex).levels()) {
        removedLevelIds.add(HEX.formatHex(level.txId()));
      }
    }
    List<OverlayRestore> journal = new ArrayList<>();
    try {
      for (String idHex : removal) {
        for (TxLevelProjection.TxLevel level : accepted.get(idHex).levels()) {
          byte[] memberId = level.txId();
          int outs = level.outputs().size();
          for (int i = 0; i < outs; i++) {
            Transaction.Input out = new Transaction.Input(memberId, i);
            journal.add(new OverlayRestore(out, overlay.get(out)));
            overlay.erase(out); // falls through to the base entry the block just produced
          }
          for (Transaction.Input in : level.inputs()) {
            byte[] producerId = in.txIdReadOnly();
            String producerHex = HEX.formatHex(producerId);
            if (removedLevelIds.contains(producerHex)) {
              continue; // intra-set spend — its producer's outputs were erased above
            }
            journal.add(new OverlayRestore(in, overlay.get(in)));
            UtxoEntry produced = survivingHeldOutput(producerHex, producerId, (int) in.index());
            if (produced != null) {
              // Defensive: a confirmed tx cannot really spend a still-held tx's output (it could
              // not
              // have been mined), but if the index ever said so, restore what a replay would put.
              overlay.put(in, produced);
            } else {
              overlay.erase(in); // falls through to the base, where the block spent it
            }
          }
        }
      }
    } catch (RuntimeException e) {
      restoreOverlay(overlay, journal);
      return false; // nothing mutated — the full pass runs
    }
    boolean traceCounts = countTraceLive();
    ArrayList<byte[]> traced = null;
    for (String idHex : removal) {
      boolean local = localOriginIds.contains(idHex);
      Tx removed = removeAccepted(idHex);
      if (removed != null) {
        localOriginIds.remove(idHex);
        diffusedIds.remove(idHex);
        Long admittedSlot = unstampAdmitted(idHex); // AD87: carried to the re-admit buffer
        bytes -= measure(removed);
        if (traceCounts) {
          traced = noteCount(traced, removed);
        }
        // Same rollback bookkeeping the full pass does: a reorg of the confirming block re-admits.
        drainedAtTip.remove(idHex);
        drainedAtTip.put(idHex, new Drained(removed, confirmingSlot, local, admittedSlot));
      }
    }
    evictSettledDrained();
    this.currentSlot = confirmingSlot;
    refreshForgeSnapshot(); // T22: the full pass publishes through revalidate(); this path must too
    fireRemoved(traced);
    return true;
  }

  /** Cap on {@code (shortId:reason)} pairs carried in one divergence log line. */
  private static final int SHADOW_DETAIL_MAX = 16;

  /**
   * The slot a tip at {@code tipSlot} judges at — {@link #tickedSlot}, with the test seam's wall
   * clock when wired. {@link #effectiveSlot} is this of the current tip, and the reconcile fast
   * paths (R1, R7) and their shadow classifier apply it to the confirming block's slot, which is
   * the tip the full pass then judges at.
   */
  private long effectiveNow(long tipSlot) {
    long ticked = tickedSlot(tipSlot);
    return wallClockSlot == null ? ticked : Math.max(ticked, wallClockSlot.getAsLong());
  }

  /**
   * The three clock frontiers, snapshotted BEFORE a shadow pass runs. Evaluating the gate after the
   * pass is useless: the pass has already dropped the very tx whose bound tripped, so its bucket is
   * gone and the flip that explains the divergence has become invisible. That mistake makes every
   * benign race look like unsoundness — the opposite of what this classifier is for.
   */
  private record ClockFrontier(Long oldestAdmitted, Long earliestExpiry, Long latestStart) {
    /**
     * Whether a CLOCK-driven predicate would refuse the fast path at {@code now} — the three bucket
     * branches of {@link #reconciliationIsNoOp}, and only those. Used to tell a wall-clock race
     * apart from an unsound removal: if this flips between the decision slot and the shadow's slot,
     * a bound tripped in between and the disagreement is benign.
     */
    boolean wouldRefuseAt(long now, long maxAgeSlots) {
      if (maxAgeSlots > 0 && oldestAdmitted != null && now - oldestAdmitted > maxAgeSlots) {
        return true;
      }
      if (earliestExpiry != null && now >= earliestExpiry) {
        return true;
      }
      return latestStart != null && now < latestStart;
    }
  }

  private ClockFrontier clockFrontier() {
    return new ClockFrontier(
        admittedBuckets.isEmpty() ? null : admittedBuckets.firstKey(),
        expiryBuckets.isEmpty() ? null : expiryBuckets.firstKey(),
        startBuckets.isEmpty() ? null : startBuckets.lastKey());
  }

  /**
   * Classify a shadow disagreement and log it. {@code decisionNow} is the slot the fast path judged
   * at. Benign only when the clock gate demonstrably flips between the two slots AND the drop set
   * is non-empty; everything else — including an unclassifiable reason — is a real divergence.
   */
  private void classifyShadowDivergence(
      String tag,
      long decisionNow,
      ClockFrontier frontier,
      int droppedCount,
      java.util.List<String> detail) {
    // Only the test seam's wall clock can move the judged slot between the decision and the shadow
    // pass: both judge the same tip. With no clock wired (every boot) nothing flips, so any
    // disagreement is a real one.
    long shadowNow =
        wallClockSlot == null ? decisionNow : Math.max(decisionNow, wallClockSlot.getAsLong());
    boolean clockFlipped =
        shadowNow != decisionNow
            && !frontier.wouldRefuseAt(decisionNow, maxAgeSlots)
            && frontier.wouldRefuseAt(shadowNow, maxAgeSlots);
    String pairs =
        detail == null || detail.isEmpty() ? "(none recorded)" : String.join(", ", detail);
    if (clockFlipped && droppedCount > 0) {
      revalShadowClockDivergences++;
      LOG.log(
          System.Logger.Level.WARNING,
          "[mempool] "
              + tag
              + " shadow-verify CLOCK divergence #"
              + revalShadowClockDivergences
              + ": a validity bound tripped between the decision at slot "
              + decisionNow
              + " and the shadow pass at slot "
              + shadowNow
              + " — BENIGN, not an unsound removal. Dropped: "
              + pairs);
      return;
    }
    revalShadowDivergences++;
    LOG.log(
        System.Logger.Level.ERROR,
        "[mempool] "
            + tag
            + " shadow-verify DIVERGENCE #"
            + revalShadowDivergences
            + ": the full pass dropped "
            + droppedCount
            + " transaction(s) the fast path kept, at slot "
            + decisionNow
            + ", with no clock flip to explain it. This is a SOUNDNESS alarm — disarm the path and"
            + " report it. Dropped: "
            + pairs);
  }

  /**
   * R1: whether this reconciliation can touch NOTHING held — every check is the exact index twin of
   * a drop reason in {@code incrementalDropReason}, evaluated at the slot the full pass would use.
   * Any hit (or an unknown, e.g. a negative slot where interval checks are skipped) returns false
   * and the caller takes the full pass. Read-only; O(|ids| + |spends| + log n).
   */
  private boolean reconciliationIsNoOp(
      Collection<byte[]> ids, Collection<Transaction.Input> blockSpentInputs, long confirmingSlot) {
    long now = effectiveNow(confirmingSlot);
    if (now < 0) {
      declined(R1Decline.NEGATIVE_SLOT);
      return false; // interval semantics change at negative slots — let the full pass decide
    }
    if (accountRelevantHeld > 0) {
      declined(R1Decline.ACCOUNT_RELEVANT);
      return false; // live account/cert/gov state the indices cannot see (#204)
    }
    if (maxAgeSlots > 0
        && !admittedBuckets.isEmpty()
        && now - admittedBuckets.firstKey() > maxAgeSlots) {
      declined(R1Decline.TTL_MIN_TRIPPED);
      return false; // some held tx ages out (isStale's exact predicate)
    }
    if (!expiryBuckets.isEmpty() && now >= expiryBuckets.firstKey()) {
      declined(R1Decline.EXPIRY_MIN_TRIPPED);
      return false; // some held invalid_hereafter trips (slot >= end)
    }
    if (!startBuckets.isEmpty() && Long.compareUnsigned(now, startBuckets.lastKey()) < 0) {
      declined(R1Decline.START_MAX_TRIPPED);
      return false; // some held invalid_before trips (slot < start — a slot regression)
    }
    for (byte[] id : ids) {
      if (accepted.containsKey(HEX.formatHex(id))) {
        declined(R1Decline.CONFIRMED_HELD);
        return false; // the block confirms something held — drain it (and re-base its children)
      }
    }
    for (Transaction.Input spent : blockSpentInputs) {
      if (watchedInputRefs.containsKey(spent)) {
        declined(R1Decline.WATCHED_SPENT);
        return false; // the block spent an input a held tx reads — BadInputsUTxO for it
      }
    }
    return true;
  }

  /**
   * R1/R7 shadow verify: run the honest full pass for a call the fast path judged and count a
   * divergence if it changed the held set. The state ends in the full pass's outcome — correct
   * either way — so a divergence is evidence, never damage. Called off the monitor (ZD130); the
   * before-set was captured under it, and the recorder, the pass and the comparison each take it.
   */
  private void runShadowVerify(PendingShadow shadow) {
    awaitOffMonitorPause(); // test seam: the shadow pass is itself an off-monitor point (ZD130)
    java.util.List<String> detail = new ArrayList<>();
    synchronized (this) {
      dropRecorder = detail;
      shadowPassThread = Thread.currentThread();
    }
    try {
      if (shadow.ids() != null) {
        pruneConfirmed(shadow.ids(), shadow.confirmingSlot());
      } else {
        revalidate();
      }
    } finally {
      synchronized (this) {
        dropRecorder = null;
        shadowPassThread = null;
      }
    }
    synchronized (this) {
      if (foreignHeldChanges != shadow.heldChanges()) {
        // ZD130: another thread changed the held set while the pass ran off the monitor, so the
        // before-set no longer describes what the pass started from; any difference may be theirs.
        revalShadowSkipped++;
        return;
      }
      if (!accepted.keySet().equals(shadow.before())) {
        classifyShadowDivergence(
            shadow.rule(),
            shadow.decisionNow(),
            shadow.frontier(),
            shadow.before().size() - accepted.size(),
            detail);
      }
    }
  }

  /** Arm/disarm the R1 no-op detector at runtime (tests/ops) — see {@link #revalNoopDetector}. */
  public synchronized void setRevalNoopDetector(boolean enabled) {
    this.revalNoopDetector = enabled;
  }

  /** Shadow-verify every Nth no-op verdict (0 disables) — see {@link #revalShadowEvery}. */
  public synchronized void setRevalShadowEvery(long every) {
    this.revalShadowEvery = Math.max(0, every);
  }

  /** Monotone count of R1 no-op verdicts (fast-pathed or shadow-verified). */
  public synchronized long revalNoopVerdicts() {
    return revalNoopVerdicts;
  }

  /** Arm/disarm R7 confirmed-set reconciliation at runtime (tests/ops). */
  public synchronized void setReconcileConfirmedSet(boolean enabled) {
    this.reconcileConfirmedSet = enabled;
  }

  /**
   * E42 Fix 2: whether a forward adoption's rollback may leave the held set's {@link #revalidate()}
   * to the batch flush. True only when that revalidate would be the incremental pass ({@link
   * #incrementalRevalidationSafe()}, no unseen major drift) <em>and</em> the flush's {@link
   * #pruneConfirmed(Collection, Collection, long)} is certain to run the full pass: R1 ({@link
   * #revalNoopDetector}) and R7 ({@link #reconcileConfirmedSet}) are both off, so neither can
   * short-circuit it. Anything else keeps the rollback-time revalidate.
   */
  public synchronized boolean rollbackRevalidateDeferrable() {
    return incrementalRevalidationSafe()
        && !majorDriftedSinceLastJudged()
        && !revalNoopDetector
        && !reconcileConfirmedSet;
  }

  /** Monotone count of R7 bounded (confirmed-set) reconciliations. */
  public synchronized long revalBoundedVerdicts() {
    return revalBoundedVerdicts;
  }

  /** R1 shadow-verify disagreements so far — MUST stay 0 in a sound deployment. */
  public synchronized long revalShadowDivergences() {
    return revalShadowDivergences;
  }

  /** Shadow disagreements explained by the wall-clock race — benign; see the field's javadoc. */
  public synchronized long revalShadowClockDivergences() {
    return revalShadowClockDivergences;
  }

  /**
   * Re-admit transactions drained as "confirmed" by blocks that a rollback has now abandoned —
   * every {@link #drainedAtTip} entry whose confirming block sits <b>strictly above</b> {@code
   * rolledBackToSlot}. Each is re-validated against the current (already rolled-back) live base;
   * one whose input the winning fork spent (it genuinely landed there) fails and is dropped from
   * the buffer, while a truly-abandoned tx returns to the mempool — re-diffusable and re-forgeable.
   *
   * <p>Called by the mempool-prune {@link com.zw3rk.bean.ledger.conway package}'s block sink on a
   * rollback, <em>after</em> the UTxO sink has restored the live base (so the re-check sees the
   * restored inputs). Returns the number re-admitted. Defect B fix — pairs with {@link
   * #remove(Collection, long)}.
   *
   * <p><b>Nothing above the slot (the forward-adoption case).</b> When no buffered entry's
   * confirming block sits above {@code rolledBackToSlot}, the pass returns 0 without the phase-2
   * capture, the overlay rebuild, the held-set replay or the accounts pass — each {@code
   * O(mempool)}, together p50 475 ms on a 10,000-tx live producer, and every one of them with
   * nothing to judge. A forward adoption's rollback names the tip the held set is reconciled with,
   * so this is every such adoption. See {@link #reAdmitDrainedAboveLocked} for which side effects
   * that return keeps and why dropping the rest changes nothing.
   */
  public int reAdmitDrainedAbove(long rolledBackToSlot) {
    // M-GOD2-RESIDUE: evaluate the candidates' scripts off the monitor, against the restored base
    // plus the held set plus the earlier candidates, in the order the pass below re-admits them.
    List<Phase2Job> jobs;
    synchronized (this) {
      List<Tx> candidates = new ArrayList<>();
      for (Map.Entry<String, Drained> e : drainedAtTip.entrySet()) {
        if (e.getValue().confirmingSlot() > rolledBackToSlot && !accepted.containsKey(e.getKey())) {
          candidates.add(e.getValue().tx());
        }
      }
      // capturePass captures jobs only for `candidates`, so with none it returns nothing — but
      // only after replaying every held tx onto a scratch overlay. Skip it. This is a hint, not a
      // decision: the locked pass below recomputes the candidates under its own monitor, and a
      // candidate that appeared in between is evaluated there, under the monitor, as today.
      if (candidates.isEmpty()) {
        jobs = List.of();
      } else {
        reAdmitCapturePasses++;
        jobs =
            capturePass(
                fullValidation ? validationBase : null,
                pparams,
                slotTime,
                accepted.values(),
                candidates);
      }
    }
    Map<String, Phase2Verdict> verdicts = evaluateOffMonitor(jobs);
    synchronized (this) {
      precomputedPhase2.putAll(verdicts);
      try {
        return reAdmitDrainedAboveLocked(rolledBackToSlot);
      } finally {
        precomputedPhase2.clear();
      }
    }
  }

  /**
   * {@link #reAdmitDrainedAbove}'s pass, under the monitor.
   *
   * <p><b>Nothing above the slot.</b> The candidate test is repeated here, under this monitor
   * section, so an entry drained between the two sections is never missed. When no entry sits above
   * {@code rolledBackToSlot} the pass keeps exactly the side effects that do not depend on there
   * being a candidate, and skips the rest:
   *
   * <ul>
   *   <li><b>Kept:</b> {@link #invalidateForgeFacts()} (a rollback restored outputs, whatever the
   *       buffer holds) and {@link #evictSettledDrained()} (buffer housekeeping), both before the
   *       test, exactly as before; and {@link #refreshForgeSnapshot()}, which the old no-candidate
   *       path also ran (guarded, so a no-op unless an earlier mutation left it owed).
   *   <li><b>Not needed:</b> the buffer cleanup of entries above the slot that are already held.
   *       There are none: such an entry sits above the slot, so it takes the full pass below.
   *   <li><b>Skipped:</b> replacing {@link #working} and {@link #validator} and replaying the held
   *       set, and the accounts pass. With no candidate the replay rebuilt {@code working ==
   *       replay(accepted over validationBase)}, the POOL-01 invariant every held-set mutation
   *       already maintains over the same live base, and the accounts pass judged nothing. That
   *       invariant is kept only in full validation over a live base ({@link
   *       #rebuildWorkingOverlay} is a no-op in relaxed mode), so the skip is confined to that
   *       mode; relaxed mode keeps the full pass and its incidental rebuild unchanged. The rebuild
   *       was also never a guarantee anyone could rely on: an empty buffer has always returned
   *       without it. The one production caller, {@code MempoolPruneBlockSink.rollbackToUntimed},
   *       usually calls {@link #revalidate()} next, and both of its branches replace {@code
   *       working} and {@code validator} before reading them ({@link #revalidateIncremental} and
   *       {@link #rebuild}). On a forward adoption that re-admitted nothing it may leave that pass
   *       to the batch flush (E42 Fix 2, {@link #rollbackRevalidateDeferrable()}); that needs full
   *       validation over a live base, where the kept overlay already satisfies POOL-01.
   * </ul>
   */
  private int reAdmitDrainedAboveLocked(long rolledBackToSlot) {
    // Prompt TTL eviction first: a candidate whose input an expired held tx still spends would be
    // refused below and dropped from the buffer for good.
    evictExpiredLocked(false);
    invalidateForgeFacts(); // a rollback restored outputs the held set may now produce itself
    evictSettledDrained();
    if (drainedAtTip.isEmpty()) {
      return 0;
    }
    if (reAdmitSkipWhenNothingAbove
        && fullValidation
        && validationBase != null
        && !anyDrainedAbove(rolledBackToSlot)) {
      refreshForgeSnapshot(); // as the full pass's tail; guarded, so normally a no-op
      return 0;
    }
    reAdmitPasses++; // instrumentation: one O(mempool) overlay rebuild + held-set replay
    // Rebuild the working overlay over the current (rolled-back) live base and replay the
    // still-held
    // txs, so a re-admitted (possibly chained) tx validates against the restored UTxO plus held
    // ancestors — the same overlay setup revalidateIncremental performs.
    //
    // ZD35: only in full-validation mode. A relaxed (witness-only) mempool owns neither a working
    // overlay nor a validator (the relaxed constructor leaves both null), and installing them here
    // over an empty base permanently upgraded its admission posture: validate() starts judging
    // validity interval, script well-formedness and ex-units once a validator exists.
    if (fullValidation) {
      // HC6/F1: restore the prior pair if the replay throws, so no prefix overlay survives.
      final Map<Transaction.Input, UtxoEntry> priorWorking = this.working;
      final LedgerValidator priorValidator = this.validator;
      boolean replayed = false;
      try {
        this.working = new OverlayUtxoMap(validationBase != null ? validationBase : Map.of());
        this.validator = newValidator(working, pparams);
        int n = 0;
        for (Tx held : accepted.values()) {
          throwInjectedReplayFault(n++);
          applyDelta(held);
        }
        replayed = true;
      } finally {
        if (!replayed) {
          this.working = priorWorking;
          this.validator = priorValidator;
        }
      }
    }
    int readmitted = 0;
    boolean traceCounts = countTraceLive();
    ArrayList<byte[]> traced = null;
    // #204: re-admission validates a whole batch, so it is a pass — every candidate is judged
    // against one reward-account instant taken AFTER the rollback restored the balances, plus the
    // account effects of the transactions still held. The held set is replayed (not re-validated),
    // exactly as its UTxO deltas were above; a candidate that withdraws from an account a held tx
    // already drains must see it empty, or re-admitting it would build an invalid block. This pass
    // re-checks the buffer, not the held set; the rollback sink's following revalidate() therefore
    // still re-examines every held withdrawal unconditionally before it publishes readiness.
    List<Tx> candidates = new ArrayList<>(drainedAtTip.size());
    for (Drained d : drainedAtTip.values()) {
      if (d.confirmingSlot() > rolledBackToSlot) {
        candidates.add(d.tx());
      }
    }
    try {
      // HC6/F1: inside the try, so a throw here does not strand accountsPass.
      beginAccountsPass(List.copyOf(accepted.values()), candidates);
      // Snapshot the entries so removals during the pass do not disturb iteration; oldest-first so
      // a
      // chained batch re-admits in arrival order (validate() applies each delta to `working`).
      for (Map.Entry<String, Drained> e : new ArrayList<>(drainedAtTip.entrySet())) {
        Drained d = e.getValue();
        if (d.confirmingSlot() <= rolledBackToSlot) {
          continue; // its confirming block is still on the kept chain — leave it drained
        }
        String idHex = e.getKey();
        if (accepted.containsKey(idHex)) {
          drainedAtTip.remove(idHex); // already back (e.g. re-submitted) — clear the buffer entry
          continue;
        }
        // ZD3: a drained transaction may predate a hard fork that happened while it sat in the
        // buffer, so it takes the same two steps the rebuild path (readd) gives a survivor: the
        // canonical envelope of the CURRENT tip's era, then a re-decode at the current major. The
        // redeemer-container rule is decode-time only (validate reads the decoded model), so
        // without this a pre-fork Conway transaction re-entered a Dijkstra mempool and was forged.
        Tx tx = d.tx().asCanonicalShape(dijkstraTip.getAsBoolean());
        if (bytes + measure(tx) > maxBytes || (maxTxCount > 0 && accepted.size() >= maxTxCount)) {
          continue; // no room right now (or the tx-count cap is reached); leave buffered for a
          // later attempt
        }
        // AD87: the TTL/age backstop counts from FIRST admission; a drain/rollback cycle must not
        // reset the clock, so an over-age drained tx does not return.
        if (d.admittedSlot() != null
            && isStale(tx, Map.of(idHex, d.admittedSlot()), effectiveSlot())) {
          drainedAtTip.remove(idHex);
          continue;
        }
        tx = redecodeAtCurrentMajor(tx, idHex, d.localOrigin());
        if (tx == null) {
          drainedAtTip.remove(idHex); // no longer decodes at this major — it will not return
          continue;
        }
        if (validate(tx).isPresent()) {
          // Its input was spent by the winning fork (it really landed) or it is otherwise no longer
          // applicable — drop it from the buffer; it will not return.
          drainedAtTip.remove(idHex);
          continue;
        }
        // validate() already applied the tx delta onto `working` on success; just record it as
        // held.
        store(tx, tx.transaction().txId(), d.localOrigin());
        if (d.admittedSlot() != null) {
          stampAdmitted(idHex, d.admittedSlot()); // AD87: keep the original first-admission slot
        }
        drainedAtTip.remove(idHex);
        readmitted++;
        if (traceCounts) {
          traced = noteCount(traced, tx);
        }
      }
    } finally {
      endAccountsPass();
    }
    if (readmitted > 0 && TRACE) {
      trace(
          "RE-ADMIT n="
              + readmitted
              + " (confirming block rolled back above slot "
              + rolledBackToSlot
              + ") size→"
              + accepted.size());
    }
    refreshForgeSnapshot(); // T22: publish any re-admitted txs to the lock-free forge reader
    // store does not admit-observe, so this is the AddedTx for the txs actually stored.
    fireReadmitted(traced);
    return readmitted;
  }

  /** Whether any {@link #drainedAtTip} entry's confirming block sits above {@code slot}. */
  private boolean anyDrainedAbove(long slot) {
    for (Drained d : drainedAtTip.values()) {
      if (d.confirmingSlot() > slot) {
        return true;
      }
    }
    return false;
  }

  /**
   * Off only for the differential test, which drives the full re-admit pass where the skip in
   * {@link #reAdmitDrainedAboveLocked} would apply, to show both leave the same state. Guarded by
   * the monitor.
   */
  private boolean reAdmitSkipWhenNothingAbove = true;

  synchronized void setReAdmitSkipWhenNothingAbove(boolean skip) {
    this.reAdmitSkipWhenNothingAbove = skip;
  }

  /**
   * Instrumentation: monotone counts of {@link #reAdmitDrainedAbove}'s two {@code O(mempool)}
   * replays — the off-monitor phase-2 capture and the locked overlay rebuild. Guarded by the
   * monitor.
   */
  private long reAdmitCapturePasses;

  private long reAdmitPasses;

  synchronized long reAdmitCapturePasses() {
    return reAdmitCapturePasses;
  }

  synchronized long reAdmitPasses() {
    return reAdmitPasses;
  }

  /** The re-admit buffer as {@code txid-hex@confirming-slot}, oldest first. For tests. */
  synchronized List<String> drainedBufferForTest() {
    List<String> out = new ArrayList<>(drainedAtTip.size());
    for (Map.Entry<String, Drained> e : drainedAtTip.entrySet()) {
      out.add(e.getKey() + "@" + e.getValue().confirmingSlot());
    }
    return out;
  }

  /**
   * Evict re-admit-buffer entries whose confirming block is settled (older than {@link
   * #DRAINED_HORIZON_SLOTS} — beyond any realistic reorg, so it can no longer roll back) and cap
   * the buffer to {@link #MAX_DRAINED} entries (oldest first). Keeps the buffer bounded on a
   * long-lived node.
   */
  private void evictSettledDrained() {
    if (drainedAtTip.isEmpty()) {
      return;
    }
    long now = effectiveSlot();
    drainedAtTip
        .entrySet()
        .removeIf(e -> now - e.getValue().confirmingSlot() > DRAINED_HORIZON_SLOTS);
    if (drainedAtTip.size() > MAX_DRAINED) {
      Iterator<Map.Entry<String, Drained>> it = drainedAtTip.entrySet().iterator();
      while (drainedAtTip.size() > MAX_DRAINED && it.hasNext()) {
        it.next();
        it.remove();
      }
    }
  }

  /**
   * The accepted transactions, in arrival order (for block inclusion / serving). PERF-8: returns
   * the cached immutable view while the held set is unchanged (keyed on {@link #contentVersion}),
   * so repeated TxSubmission2 {@code RequestTxIds} rounds on an idle mempool share one copy instead
   * of a fresh {@code List.copyOf} each. The returned list is unmodifiable; callers must not rely
   * on getting a distinct instance.
   */
  public synchronized List<Tx> snapshot() {
    refreshForgeSnapshot();
    return cachedSnapshot;
  }

  /**
   * NET5-2: the accepted transactions together with the running byte total, captured under a single
   * monitor hold. Pairing {@link #snapshot()} with a separate {@link #byteSize()} call let an
   * admission land between the two acquisitions, so a LocalTxMonitor snapshot could report a byte
   * size from a different mempool state than its transaction list.
   */
  public record SnapshotWithCapacity(List<Tx> txs, long usedBytes) {}

  /** One lock acquisition returning the transaction list and the byte total of the same state. */
  public synchronized SnapshotWithCapacity snapshotWithCapacity() {
    refreshForgeSnapshot();
    return new SnapshotWithCapacity(cachedSnapshot, bytes);
  }

  /**
   * One named WS87 LocalTxMonitor measure: the sum over the held transactions ({@code size}) and
   * the mempool's own budget for that dimension ({@code capacity}) — the node-neutral form {@code
   * LocalTxMonitorMessage.Measure} is built from. Era-neutral so {@code ledger-conway} need not
   * depend on {@code network-protocols}.
   */
  public record MeasureAggregate(String name, long size, long capacity) {}

  /**
   * WS87: the multi-dimensional LocalTxMonitor measures (ouroboros-network 1.2.0.0 {@code
   * LocalTxMonitor/Type.hs:178-180}, {@code MempoolMeasures}/{@code SizeAndCapacity}) over an
   * already-taken {@code txs} snapshot (so the caller controls the hold, exactly as {@link
   * #snapshot()}'s own caller does — this method takes no lock and reads only {@code txs} plus the
   * mempool's own already-volatile-safe {@link #pparams}/{@link #validator}).
   *
   * <p>Measure names from the stock node's own construction (ouroboros-consensus {@code 0ce94ef21
   * ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/LocalTxMonitor/
   * Server.hs:108-155}, {@code mkMeasuresMap}): {@code "transaction_bytes"} (this mempool's own
   * byte accounting, identical to {@code GetSizes}), {@code "ex_units_memory"}/{@code
   * "ex_units_steps"} (summed over every held transaction's redeemers, against {@link
   * ProtocolParams#maxBlockExUnitsMem()}/{@link ProtocolParams#maxBlockExUnitsSteps()}), and {@code
   * "reference_scripts_bytes"} (summed via the SAME {@link LedgerValidator#referenceScriptsSize}
   * admission already uses per transaction, against {@link LedgerValidator#refScriptSizeCapPerBlock
   * (int, ProtocolParams)}).
   *
   * <p><b>Capacity caveat.</b> A real cardano-node's mempool capacity for each non-byte dimension
   * is whatever {@code --mempool-capacity-override} configures (a multiple of the per-block maximum
   * by default); bean has no such per-dimension override, so these three capacities are the
   * per-BLOCK maximum directly — correct for an unconfigured stock node, but it will not byte-match
   * a node whose operator customised the override. {@code transaction_bytes} has no such gap:
   * {@link #capacityBytes()} already IS bean's own configured mempool byte budget (the same value
   * {@code GetSizes} reports), set at construction exactly as a real node's byte capacity is.
   */
  public synchronized List<MeasureAggregate> measures(List<Tx> txs) {
    return measures(txs, byteSize());
  }

  /**
   * NET5-2: the WS87 measures over an already-taken {@code txs} snapshot and the byte total
   * captured with it (see {@link #snapshotWithCapacity()}), so {@code transaction_bytes} describes
   * the same mempool state as the snapshot instead of re-reading {@link #byteSize()} under a second
   * lock acquisition.
   */
  public synchronized List<MeasureAggregate> measures(List<Tx> txs, long usedBytes) {
    long exMem = 0;
    long exSteps = 0;
    long refScriptBytes = 0;
    // MEM9-1: measure reference scripts against a progressive view rooted at the pre-mempool
    // base, not the live post-spend working set. Held transactions already spent their inputs out
    // of working, so resolving through the admission validator undercounts; each measured
    // transaction instead sees its own inputs pre-spend plus the outputs of the earlier
    // transactions in this snapshot (chained dependents resolve their producers).
    OverlayUtxoMap measureUtxo = null;
    LedgerValidator measureValidator = null;
    if (validator != null) {
      Map<Transaction.Input, UtxoEntry> rootBase =
          validationBase != null ? validationBase : Map.of();
      Map<Transaction.Input, UtxoEntry> fallthrough =
          new AbstractMap<>() {
            @Override
            public UtxoEntry get(Object key) {
              UtxoEntry e = rootBase.get(key);
              return e != null ? e : working.get(key);
            }

            @Override
            public boolean containsKey(Object key) {
              return get(key) != null;
            }

            @Override
            public Set<Entry<Transaction.Input, UtxoEntry>> entrySet() {
              throw new UnsupportedOperationException("measure view is not iterable");
            }
          };
      measureUtxo = new OverlayUtxoMap(fallthrough);
      measureValidator = newValidator(measureUtxo, pparams);
    }
    for (Tx tx : txs) {
      for (WitnessSet.Redeemer r : tx.witnessSet().redeemers()) {
        exMem += r.exUnitsMem();
        exSteps += r.exUnitsSteps();
      }
      // W42 getTotalExUnits adds every sub-transaction. A held body the seam cannot read fails
      // the measure; admission already refused that body.
      for (WitnessSet.Redeemer r : TxLevelProjection.active().subTransactionRedeemers(tx.rawBody)) {
        exMem += r.exUnitsMem();
        exSteps += r.exUnitsSteps();
      }
      if (measureValidator != null) {
        for (TxLevelProjection.TxLevel level : tx.levels()) {
          refScriptBytes += measureValidator.referenceScriptsSize(level.conway());
        }
        // B1: the measuring replay folds what the chain folds — an invalid transaction consumes
        // only its collateral — so a later transaction's reference/size measurement resolves
        // against the same view the working overlay carries.
        for (TxLevelProjection.TxLevel level : tx.levels()) {
          if (tx.valid()) {
            applyDeltaTo(measureUtxo, level.conway());
          } else {
            applyInvalidDeltaTo(measureUtxo, level.conway());
          }
        }
      }
    }
    long maxMem = pparams == null ? 0 : pparams.maxBlockExUnitsMem();
    long maxSteps = pparams == null ? 0 : pparams.maxBlockExUnitsSteps();
    long refCap =
        pparams == null
            ? 0
            : LedgerValidator.refScriptSizeCapPerBlock(
                // WB-11: the era-indexed cap binds on a Conway-born chain at any enacted major.
                Math.max(decodeFloorMajor, effectiveProtocolMajor()), pparams);
    return List.of(
        new MeasureAggregate("transaction_bytes", usedBytes, capacityBytes()),
        new MeasureAggregate("ex_units_memory", exMem, maxMem),
        new MeasureAggregate("ex_units_steps", exSteps, maxSteps),
        new MeasureAggregate("reference_scripts_bytes", refScriptBytes, refCap));
  }

  /**
   * T22: the accepted transactions, in arrival order, read <b>lock-free</b> — the block forge's
   * build-read ({@code ProducerWiring.forgeableMempoolSnapshot}). It returns the {@code volatile}
   * {@link #cachedSnapshot} the writers publish copy-on-write (see {@link #refreshForgeSnapshot()}
   * and the {@link #cachedSnapshot} field doc), so it <b>never takes the monitor</b> and can never
   * starve behind an ingest/diffusion writer doing per-tx Ed25519 / phase-2 validation under the
   * lock — the wedge this fixes (a ~50 tx/s flood froze the forge). The returned list is an
   * immutable {@code List.copyOf}, so it is a consistent point-in-time view (never torn); it is at
   * most one committed mutation behind {@link #snapshot()}, which is exactly the snapshot the forge
   * wants. Callers must not rely on getting a distinct instance and must not mutate it.
   */
  public List<Tx> forgeSnapshot() {
    // Empty while a rebuild is owed. Do not wait: the caller must not hold this monitor, and a
    // wait here would deadlock a rebuild that needs it. The second read drops a snapshot copied
    // across the arm.
    if (forgeRebuildPending) {
      return List.of();
    }
    long epoch = forgeViewEpoch;
    List<Tx> snap = cachedSnapshot; // volatile; immutable; no lock
    if (forgeRebuildPending || forgeViewEpoch != epoch) {
      return List.of();
    }
    return snap;
  }

  /**
   * @see ForgeRetention#retainForgeable(List, List, RewardAccountView, ForgeValidationState)
   */
  public static List<Tx> retainForgeable(
      List<Tx> heldSnapshot, List<Tx> packed, RewardAccountView accounts) {
    return retainForgeable(heldSnapshot, packed, accounts, null);
  }

  /**
   * @see ForgeRetention#retainForgeable(List, List, RewardAccountView, ForgeValidationState)
   */
  public static List<Tx> retainForgeable(
      List<Tx> heldSnapshot,
      List<Tx> packed,
      RewardAccountView accounts,
      ForgeValidationState parentState) {
    return ForgeRetention.retainForgeable(heldSnapshot, packed, accounts, parentState);
  }

  /**
   * @see ForgeRetention#ledgerBoundaryAhead(ForgeValidationState)
   */
  public static boolean ledgerBoundaryAhead(ForgeValidationState parentState) {
    return ForgeRetention.ledgerBoundaryAhead(parentState);
  }

  /**
   * @see ForgeRetention#epochUnknownOnWiredSource(ForgeValidationState)
   */
  public static boolean epochUnknownOnWiredSource(ForgeValidationState parentState) {
    return ForgeRetention.epochUnknownOnWiredSource(parentState);
  }

  /**
   * Piece C (lode/plan/leios-adopt-throughput-under-load.md): the N2N {@code TxSubmission2} serve
   * path's <b>lock-free</b> counterpart of {@link #snapshot()} ({@code
   * MempoolTxProvider.entriesFrom}). Identical contract to {@link #forgeSnapshot()} — same {@code
   * volatile} field, same "at most one committed mutation behind" staleness, same never-blocks-on-
   * a-writer guarantee — named distinctly for call-site clarity (serve vs. forge are different
   * readers of the same published view). Serving a one-mutation-stale tx list is harmless: a peer
   * simply re-pulls the freshly-admitted/dropped tx on its next round.
   */
  public List<Tx> serveSnapshot() {
    return cachedSnapshot; // single volatile read; immutable; no lock — see forgeSnapshot()
  }

  /**
   * T22: republish {@link #cachedSnapshot} for the lock-free {@link #forgeSnapshot()} reader, as a
   * fresh immutable copy of the held set. Called under the monitor at the end of every mutating
   * operation. Guarded on {@link #contentVersion}: a call after a no-op (a rejected admit, an empty
   * remove) does nothing, while a structural mutation or relayed-to-local origin upgrade
   * republishes both views. Since it runs once per top-level operation rather than per
   * eviction/rebuild step, the amortized cost is one {@code List.copyOf} per committed
   * snapshot-visible mutation, the same copy {@link #snapshot()} already paid lazily. Only
   * monitor-holders write {@code cachedSnapshot}, so the immutable reference is safely published to
   * the off-monitor reader.
   */
  private void refreshForgeSnapshot() {
    if (cachedSnapshotVersion == contentVersion) {
      return; // held set unchanged since the last publish — nothing to copy
    }
    if (!publishAppendOnly || pendingLen != accepted.size()) {
      // A removal or clear happened: the buffer is no longer a prefix of the held set, so rebuild
      // it. O(mempool), but only on the rounds that follow a drain.
      publishBuf = accepted.values().toArray(new Tx[0]);
      pendingLen = publishBuf.length;
      publishAppendOnly = true;
      publishGeneration++; // the snapshot re-indexed — every index cursor over it is now stale
    }
    // PERF-10: publishing an append is now one small object over the SHARED array, not a copy of
    // the whole pool. Indices below the previous cachedSnapshot.size() are frozen and never
    // rewritten, so an off-monitor reader holding an older view can never see a later write.
    cachedSnapshot = new PrefixList(publishBuf, pendingLen);
    // Piece C: republish the local-origin mirror in the SAME guarded call, so a lock-free reader
    // can never observe cachedSnapshot and cachedLocalOriginIds from two different mutations.
    // PERF-10: but only when it actually changed — most mutations do not touch it, and copying it
    // was a second O(mempool) pass per admit under an all-local flood.
    if (cachedLocalOriginVersion != localOriginIds.version) {
      cachedLocalOriginIds = Set.copyOf(localOriginIds);
      cachedLocalOriginVersion = localOriginIds.version;
    }
    cachedSnapshotVersion = contentVersion;
    // PERF-13: publish the triple LAST and as one object, so no reader can pair a version with a
    // view that predates it.
    served = new Served(cachedSnapshot, publishGeneration, contentVersion, bytes);
  }

  /**
   * The accepted transactions as block-forge inputs (those carrying raw bytes), in arrival order.
   * Validation-only transactions (no raw bytes) are skipped.
   */
  public synchronized List<RawTx> bodyTxs() {
    List<RawTx> out = new ArrayList<>(accepted.size());
    for (Tx tx : accepted.values()) {
      tx.toRawTx().ifPresent(out::add);
    }
    return out;
  }

  /**
   * Wire-neutral transaction references for the held transactions — an ordered {@code (tx_id,
   * size)} snapshot in arrival (mempool) order. Each id is {@code Blake2b-256(rawBody)} and each
   * size is the transaction's serialized byte size; validation-only transactions (no raw bytes to
   * forge/serve) are skipped, exactly as {@link #bodyTxs()} does.
   */
  public synchronized List<TransactionRef> transactionRefs() {
    List<TransactionRef> out = new ArrayList<>(accepted.size());
    for (Tx tx : accepted.values()) {
      tx.transactionRef().ifPresent(out::add);
    }
    return out;
  }

  /**
   * The held transactions' ids, in arrival order (for the TxSubmission2 provider's announcements).
   */
  public synchronized List<byte[]> txIds() {
    List<byte[]> out = new ArrayList<>(accepted.size());
    for (Tx tx : accepted.values()) {
      out.add(tx.transaction().txId());
    }
    return out;
  }

  public synchronized int size() {
    return accepted.size();
  }

  /**
   * The number of entries in the tip UTxO map admission and the forge validate against (upstream's
   * {@code ledgerTableSize} for the {@code LedgerMetrics} trace), or -1 when the mempool is not
   * full-validation backed and names no tip UTxO. Read under the monitor so the count belongs to
   * exactly one published tip.
   */
  public synchronized int validationBaseSize() {
    if (!fullValidation || validationBase == null) {
      return -1;
    }
    return validationBase.size();
  }

  /**
   * PERF-11: the held-set depth <b>without taking the monitor</b>.
   *
   * <p>Observed live on the magic-164 producer under a transaction flood (2026-08-28): every
   * BLOCKED thread in a 12-sample jstack was {@code MultiPeerFollower.selectAndMaybeSwitch → … →
   * Mempool.size}. The follower's depth probe was wired to {@link #size()}, which is {@code
   * synchronized}, so the CHAIN-SELECTION tick queued behind whatever held the mempool monitor — an
   * admit, or an {@code O(mempool)} revalidate over a 42k pool. Transaction ingest could hold the
   * tip back, and forging on a stale tip is the documented root cause of this producer's 100%
   * orphan episode (RCA 2026-07-04).
   *
   * <p>Reads the T22 published view ({@link #serveSnapshot()}), so it is at most one committed
   * mutation behind — the same contract the forge and the N2N serve path already rely on, and
   * exactly the right precision for a depth heuristic that decides how hard to work, never what is
   * valid.
   */
  public int sizeLockFree() {
    return cachedSnapshot.size(); // single volatile read; no lock — see forgeSnapshot()
  }

  /**
   * PERF-12: the generation of the published snapshot's INDEXING. Stable across appends, bumped
   * whenever a drain or clear re-indexes it. A reader that remembers a position in {@link
   * #serveSnapshot()} may reuse it only while this is unchanged.
   */
  public long publishGeneration() {
    return publishGeneration; // single volatile read; no lock
  }

  /**
   * PERF-13: the atomically published {@link Served} view — the only correct way for the N2N serve
   * path to read the snapshot together with its version, indexing generation and byte total.
   */
  public Served servedView() {
    return served; // single volatile read; no lock
  }

  /**
   * Instrumentation (lode/plan/leios-adopt-throughput-under-load.md): the number of full held-set
   * revalidation passes performed so far — each an {@code O(mempool)} overlay rebuild on the adopt
   * path. Monotone; used by the adopt-throughput perf test to assert the batched prune is {@code
   * O(chunks)} not {@code O(blocks)}. See {@link #revalidationPasses}.
   */
  public synchronized long revalidationPasses() {
    return revalidationPasses;
  }

  public synchronized long byteSize() {
    return bytes;
  }

  /** The mempool's byte budget (capacity) — reported by LocalTxMonitor's {@code GetSizes}. */
  public long capacityBytes() {
    return maxBytes;
  }

  // ----- internals -----

  /**
   * M5 phase-2 mempool enforcement (reversible). On by default; disable with {@code
   * -Dcardano.bean.phase2.enforce=false} (or {@link #setPhase2Enforce}) to fall back to refusing
   * all Plutus transactions. The block-follow path is unaffected (it stays monitor-only — a false
   * reject there would halt the chain, so it is gated on the zero-divergence soak).
   */
  private boolean phase2Enforce =
      !"false".equalsIgnoreCase(System.getProperty("cardano.bean.phase2.enforce", "true"));

  /**
   * Verified mempool Phase-2 verdicts, shared with peer block adoption: when a peer's block
   * contains a transaction this mempool already validated, the block path reuses the cached
   * verdict instead of re-running UPLC evaluation. The reuse is fail-closed (see {@link
   * Phase2ReuseCache}); any contract miss falls back to full evaluation. Never null; cleared
   * whenever the protocol parameters or major version change.
   */
  private final Phase2ReuseCache phase2Reuse = new Phase2ReuseCache();

  /**
   * The shared verified-verdict cache the block validator consults on peer block adoption (wired
   * once at boot; see {@code SnapshotBoot}).
   */
  public Phase2ReuseCache phase2ReuseCache() {
    return phase2Reuse;
  }

  /** Toggle M5 phase-2 mempool enforcement (the reversible flip; for ops / tests). */
  public synchronized void setPhase2Enforce(boolean enforce) {
    this.phase2Enforce = enforce;
    publishForgePosture(); // WS76 F5
  }

  /**
   * The ENACTED protocol major this mempool costs Plutus scripts under — the mempool-side half of
   * BEAN-AR-20260818-41, whose block-path half is {@link LedgerValidator#setProtocolMajor} (see its
   * javadoc for why the served pparams' index-12 version is the right source and the block header's
   * signalled version is not).
   *
   * <p><b>BEAN-AR2-26.</b> Until this existed, {@link #validatePhase2} passed the compiled-in
   * {@link Phase2Validator#DEFAULT_PROTOCOL_MAJOR} (PV11) while the block path used the enacted
   * value. On any network whose enacted major is not PV11 the two arms cost V1/V2 scripts under
   * different cost-model variants, so the mempool admits — or refuses — on different terms than the
   * block path then applies: a budget-marginal transaction bean admits and packs can be one its own
   * block-apply rejects, and vice versa.
   *
   * <p>Defaulting to the constant keeps every unwired path byte-identical to before.
   */
  private volatile int protocolMajor = Phase2Validator.DEFAULT_PROTOCOL_MAJOR;

  /**
   * The transaction-decoder floor: the era low of the chain's birth era (9 Conway, 12 Dijkstra),
   * set once by the from-genesis arm. Upstream decodes transactions by era, not by the enacted
   * ledger major (consensus {@code FromCBOR (GenTx (ShelleyBlock ... era))} uses {@code
   * eraDecoder @era}), so on a Conway-born chain at ledger major 8 the Conway decoder reads. 0
   * (every other path) preserves the legacy decode-at-enacted-major behaviour exactly.
   */
  private volatile int decodeFloorMajor = 0;

  /**
   * Set the transaction-decoder floor (see {@link #decodeFloorMajor}). Boot-time only: the
   * from-genesis arm calls it once, before any admission, so no rebuild is owed. The floor also
   * reaches the validator, whose era-indexed rules judge at it; a validator built later picks it up
   * in {@code newValidator}. Synchronized with the validator write: every other validator mutation
   * runs under this monitor, and the forge re-judge reads the floor lock-free.
   */
  public synchronized void setDecodeFloorMajor(int floor) {
    this.decodeFloorMajor = Math.max(0, floor);
    if (validator != null) {
      validator.setEraFloorMajor(decodeFloorMajor);
    }
  }

  /** The birth-era decode floor (see {@link #decodeFloorMajor}), 0 when none was armed. */
  public int decodeFloorMajor() {
    return decodeFloorMajor;
  }

  /**
   * The protocol major transactions decode at: the Dijkstra tip forces 12, else the birth-era floor
   * above the enacted major. This is also the judging era's major for the era-indexed validation
   * rules (the validator reads the same floor through {@link LedgerValidator#setEraFloorMajor}): on
   * a Conway-born chain at major 8 those rules judge as Conway. Rules upstream gates on the ledger
   * version itself (bootstrap phase, DRep thresholds, cost-model variants) keep reading {@link
   * #effectiveProtocolMajor} (the enacted major).
   */
  private int decodeMajor() {
    return dijkstraTip.getAsBoolean()
        ? DIJKSTRA_PROTOCOL_MAJOR
        : Math.max(decodeFloorMajor, protocolMajor);
  }

  /**
   * Supply the enacted protocol major (see {@link #protocolMajor}).
   *
   * <p>WS23c: {@link #effectiveProtocolMajor()} is read by phase-2 costing, {@code
   * WdrlNotDelegatedToDRep}, and the lock-free {@link #forgeValidationState()} — so a change here
   * is exactly as forge-visible as a {@link #setProtocolParams} update. When it actually flips the
   * EFFECTIVE major under full validation, arm the withhold <b>before</b> the new major is visible
   * to that lock-free view (same shape as {@link #setProtocolParams}: arm, mark {@link
   * #pparamsChangedSinceRebuild}, then {@link #revalidate()} off the monitor) so the held set is
   * re-judged under the new major before the forge can pack it, instead of staying admitted under
   * the stale major-9 verdict across a hard fork. A same-value call — including one that does not
   * change the effective major because a Dijkstra tip already pins it — stays a no-op rebuild.
   */
  public void setProtocolMajor(int enactedMajor) {
    boolean owed;
    synchronized (this) {
      int before = effectiveProtocolMajor();
      int after = dijkstraTip.getAsBoolean() ? DIJKSTRA_PROTOCOL_MAJOR : enactedMajor;
      owed = fullValidation && after != before;
      if (owed) {
        // Arm before the new major becomes visible to effectiveProtocolMajor() (WS23 addendum,
        // "the protocol MAJOR is a parameter too"): forgeValidationState() recomputes it fresh on
        // every lock-free call, so writing protocolMajor first would let a forge read pair the new
        // major with the pre-rebuild held set.
        this.pparamsChangedSinceRebuild = true;
        armForgeRebuildPending();
        // A new major costs scripts differently: drop cached Phase-2 verdicts (value comparison
        // in the key would miss them anyway; this frees the entries immediately).
        phase2Reuse.clear();
      }
      this.protocolMajor = enactedMajor;
      if (validator != null) {
        validator.setProtocolMajor(effectiveProtocolMajor()); // Dijkstra tip forces 12
      }
    }
    if (owed) {
      revalidate(); // off the monitor, same shape as setProtocolParams
    }
  }

  /**
   * The Dijkstra era's protocol major. Upstream pins each era's range ({@code
   * Cardano/Ledger/Internal/Definition/Era.hs}: {@code ProtVerLow DijkstraEra = 12 = ProtVerHigh}),
   * so a Dijkstra tip IS enacted major 12 whatever was seeded.
   */
  private static final int DIJKSTRA_PROTOCOL_MAJOR = 12;

  /**
   * The enacted protocol major currently in force for phase-2 costing: 12 on a Dijkstra tip, else
   * the seeded/enacted value ({@link #setProtocolMajor}). BEAN-AR2-26: the era rule is what reaches
   * a from-genesis magic-164 producer, which has no served pparams and no recurring-enact sink to
   * carry the ratified PV12 hard fork; within Conway (PV 9..11) the era cannot pin the version, so
   * the seeded/enacted value stands.
   */
  public synchronized int protocolMajor() {
    return effectiveProtocolMajor();
  }

  /**
   * The protocol major last written by {@link #setProtocolMajor}, before the Dijkstra-tip pin.
   * {@link #protocolMajor()} reports {@link #effectiveProtocolMajor()}, which is 12 whenever the
   * tip is Dijkstra, so a live Dijkstra producer never observes an intra-era bump through that
   * accessor. Vote-time closure reuse compares this field's parity.
   */
  public int enactedProtocolMajor() {
    return protocolMajor;
  }

  private volatile TxAdmissionSeam txAdmissionSeam;

  /**
   * Override the mempool admission seam on this instance (null falls back to {@link
   * TxAdmissionSeam#active()}).
   */
  public synchronized void setTxAdmissionSeam(TxAdmissionSeam seam) {
    this.txAdmissionSeam = seam;
  }

  /**
   * The Leios prototype generation the active admission seam judges under, or {@link
   * Optional#empty()} for the Conway default.
   */
  public synchronized Optional<LeiosPrototype> admissionGeneration() {
    if (effectiveProtocolMajor() < DIJKSTRA_PROTOCOL_MAJOR) {
      return Optional.empty();
    }
    return activeTxAdmissionSeam().generationOverride();
  }

  private LeiosPrototype activeAdmissionGeneration() {
    if (effectiveProtocolMajor() >= DIJKSTRA_PROTOCOL_MAJOR) {
      return activeTxAdmissionSeam().generationOverride().orElseGet(LeiosPrototype::active);
    }
    return LeiosPrototype.active();
  }

  private TxAdmissionSeam activeTxAdmissionSeam() {
    return txAdmissionSeam != null ? txAdmissionSeam : TxAdmissionSeam.active();
  }

  private boolean hasPlutus(Tx tx, Map<Transaction.Input, UtxoEntry> utxoView) {
    return tx.witnessSet().hasPlutus()
        || (effectiveProtocolMajor() >= DIJKSTRA_PROTOCOL_MAJOR
            && activeTxAdmissionSeam().hasPlutus(tx, utxoView));
  }

  private int effectiveProtocolMajor() {
    return dijkstraTip.getAsBoolean() ? DIJKSTRA_PROTOCOL_MAJOR : protocolMajor;
  }

  /**
   * Evaluate a Plutus transaction's phase-2 scripts; empty = passed (continue to phase-1), present
   * = the rejection. Requires full-validation mode (a resolved working UTxO to build the {@code
   * ScriptContext}); otherwise — or when enforcement is disabled — the transaction is unsupported.
   *
   * <p>The unsupported case is the one phase-2 rejection with <b>no</b> structured form (T20): a
   * stock node never answers "I could not determine the outcome", so there is no Conway predicate
   * failure to emit and the text reason stands. It is unreachable in the production posture
   * (enforcement on, full validation).
   */
  private Optional<Reject> validatePhase2(Tx tx) {
    if (!phase2Enforce || !fullValidation || working == null || pparams == null) {
      return Optional.of(
          Reject.text("Plutus scripts/redeemers are not yet supported (phase-2 deferred to M5)"));
    }
    TxAdmissionSeam seam = activeTxAdmissionSeam();
    // M-GOD2 (see admit): the second section commits the off-monitor verdict if its capture still
    // describes the state; the first section defers; every other caller evaluates here, as before.
    int major = effectiveProtocolMajor(); // the Dijkstra tip forces its major (captured too)
    SlotTime effectiveSt = effectivePhase2SlotTime(slotTime);
    Phase2Verdict pre =
        precomputedPhase2.isEmpty()
            ? null
            : precomputedPhase2.remove(HEX.formatHex(tx.transaction().txId())); // one use
    if (pre != null) {
      if (pre.capture()
          .describes(pparams, effectiveSt, major, decodeMajor(), scriptPlanEnforce, working)) {
        return pre.reject();
      }
      phase2Reevaluations++;
    } else if (phase2DeferArmed) {
      deferredPhase2 =
          Phase2Job.capture(
              tx,
              pparams,
              effectiveSt,
              major,
              decodeMajor(),
              scriptPlanEnforce,
              seam,
              working,
              phase2Reuse);
      return Optional.of(PHASE2_DEFERRED);
    }
    return evaluatePhase2(
        tx,
        pparams,
        working,
        effectiveSt,
        major,
        decodeMajor(),
        scriptPlanEnforce,
        seam,
        phase2Reuse);
  }

  private SlotTime effectivePhase2SlotTime(SlotTime st) {
    if (st != null && st.horizon() == null && st.eraParams() != null && currentSlot >= 0L) {
      return st.withHorizon(
          ForecastHorizon.forMempool(st.eraParams(), java.util.OptionalLong.of(currentSlot)));
    }
    return st;
  }

  // ----- M-GOD2: phase-2 evaluation off the monitor -----

  /**
   * The reason a first-pass admission backs out when it defers phase-2 (never reported: {@link
   * #observed} is silent while {@link #deferredPhase2} is set, and {@link #admit} discards it).
   */
  private static final Reject PHASE2_DEFERRED = Reject.text("phase-2 deferred off the monitor");

  /**
   * Set only during {@link #admit}'s first monitor section: defer phase-2 instead of running it.
   */
  private boolean phase2DeferArmed;

  /** The phase-2 work the first section deferred, or null. Guarded by the monitor. */
  private Phase2Job deferredPhase2;

  /**
   * Off-monitor verdicts offered to a second monitor section, keyed by txid hex; each is used at
   * most once. One entry for {@link #admit}, one per held Plutus transaction for a rebuild or
   * re-admit (M-GOD2-RESIDUE). Empty outside those sections. Guarded by the monitor.
   */
  private final Map<String, Phase2Verdict> precomputedPhase2 = new HashMap<>();

  /** Deferred verdicts discarded because the state moved, re-evaluated under the monitor. */
  private long phase2Reevaluations;

  /** How many off-monitor phase-2 verdicts were discarded and re-evaluated under the monitor. */
  synchronized long phase2Reevaluations() {
    return phase2Reevaluations;
  }

  /**
   * M-GOD2-RESIDUE: capture, under the monitor, the phase-2 reads of every Plutus transaction in
   * {@code sequence} as a pass over {@code base} will see them: {@code replayed} applied first,
   * then each earlier member of {@code sequence}, assuming all of them stay. When one does not, the
   * pass sees a different presence for some captured key and {@link Phase2Capture#describes} sends
   * that transaction back to evaluation under the monitor, so the assumption costs time, never
   * correctness. Returns nothing when phase-2 would not run (enforcement off, no base, no
   * parameters) or no transaction in {@code sequence} carries a Plutus script.
   */
  private List<Phase2Job> capturePass(
      Map<Transaction.Input, UtxoEntry> base,
      ProtocolParams pp,
      SlotTime st,
      Collection<Tx> replayed,
      List<Tx> sequence) {
    if (!phase2Enforce || base == null || pp == null) {
      return List.of();
    }
    TxAdmissionSeam seam = activeTxAdmissionSeam();
    int major = effectiveProtocolMajor();
    SlotTime effectiveSt = effectivePhase2SlotTime(st);
    OverlayUtxoMap view = new OverlayUtxoMap(base);
    for (Tx tx : replayed) {
      applyDeltaTo(view, tx);
    }
    List<Phase2Job> jobs = new ArrayList<>();
    for (Tx tx : sequence) {
      if (hasPlutus(tx, view)) {
        jobs.add(
            Phase2Job.capture(
                tx,
                pp,
                effectiveSt,
                major,
                decodeMajor(),
                scriptPlanEnforce,
                seam,
                view,
                phase2Reuse));
      }
      applyDeltaTo(view, tx);
    }
    return jobs;
  }

  /** Run captured jobs off the monitor; a job whose evaluator strayed yields no verdict. */
  private static Map<String, Phase2Verdict> evaluateOffMonitor(List<Phase2Job> jobs) {
    Map<String, Phase2Verdict> verdicts = new HashMap<>();
    for (Phase2Job job : jobs) {
      Phase2Verdict v = job.evaluate();
      if (v != null) {
        verdicts.put(HEX.formatHex(v.txId()), v);
      }
    }
    return verdicts;
  }

  /**
   * What a phase-2 evaluation of one transaction reads besides the transaction itself: the costing
   * parameters and the UTxO entries of its inputs, reference inputs and collateral inputs.
   *
   * <p><b>Why presence is enough.</b> A UTxO key names one output of one transaction, so while it
   * resolves at all it resolves to the same output; a block or a held transaction only removes keys
   * and adds new ones. The PERF-8 incremental revalidation rests on the same fact. Hence a capture
   * still describes the state when the parameters are the same and each captured key is present now
   * exactly when it was present then. Comparing entries by value instead would never match in
   * production: the live view decodes a fresh entry on every lookup.
   */
  private record Phase2Capture(
      ProtocolParams pparams,
      SlotTime slotTime,
      int protocolMajor,
      int eraMajor,
      boolean scriptPlanEnforce,
      Map<Transaction.Input, UtxoEntry> resolved) {

    boolean describes(
        ProtocolParams pparams,
        SlotTime slotTime,
        int protocolMajor,
        int eraMajor,
        boolean scriptPlanEnforce,
        Map<Transaction.Input, UtxoEntry> working) {
      if (pparams != this.pparams
          || !Objects.equals(slotTime, this.slotTime)
          || protocolMajor != this.protocolMajor
          || eraMajor != this.eraMajor
          || scriptPlanEnforce != this.scriptPlanEnforce) {
        return false;
      }
      for (Map.Entry<Transaction.Input, UtxoEntry> e : resolved.entrySet()) {
        if ((e.getValue() != null) != (working.get(e.getKey()) != null)) {
          return false;
        }
      }
      return true;
    }
  }

  /** A deferred phase-2 evaluation: the candidate plus its {@link Phase2Capture}. */
  private record Phase2Job(
      Tx tx, Phase2Capture capture, TxAdmissionSeam seam, Phase2ReuseCache reuse) {

    /** Capture under the monitor. O(inputs) lookups; no evaluation. */
    static Phase2Job capture(
        Tx tx,
        ProtocolParams pparams,
        SlotTime slotTime,
        int protocolMajor,
        int eraMajor,
        boolean scriptPlanEnforce,
        TxAdmissionSeam seam,
        Map<Transaction.Input, UtxoEntry> working,
        Phase2ReuseCache reuse) {
      Map<Transaction.Input, UtxoEntry> resolved = new HashMap<>();
      for (TxLevelProjection.TxLevel level : tx.levels()) {
        for (Transaction.Input in : level.inputs()) {
          resolved.put(in, working.get(in));
        }
        for (Transaction.Input in : level.referenceInputs()) {
          resolved.put(in, working.get(in));
        }
        for (int i = 0; i < level.outputs().size(); i++) {
          Transaction.Input produced = new Transaction.Input(level.txId(), i);
          resolved.put(produced, working.get(produced));
        }
      }
      Transaction t = tx.transaction();
      if (t.collateral() != null) {
        for (Transaction.Input in : t.collateral().inputs()) {
          resolved.put(in, working.get(in));
        }
      }
      return new Phase2Job(
          tx,
          new Phase2Capture(
              pparams, slotTime, protocolMajor, eraMajor, scriptPlanEnforce, resolved),
          seam,
          reuse);
    }

    /**
     * Run the scripts against the capture, off the monitor. Null when the evaluator read a key
     * outside the capture, so the verdict may not be the one the live state gives.
     */
    Phase2Verdict evaluate() {
      CapturedUtxo view = new CapturedUtxo(capture.resolved());
      Optional<Reject> reject =
          evaluatePhase2(
              tx,
              capture.pparams(),
              view,
              capture.slotTime(),
              capture.protocolMajor(),
              capture.eraMajor(),
              capture.scriptPlanEnforce(),
              seam,
              reuse);
      return view.stray ? null : new Phase2Verdict(tx.transaction().txId(), capture, reject);
    }
  }

  /**
   * An off-monitor phase-2 verdict for {@code txId}, valid while its capture describes the state.
   */
  private record Phase2Verdict(byte[] txId, Phase2Capture capture, Optional<Reject> reject) {}

  /**
   * The captured entries as the evaluator's UTxO. A lookup outside them sets {@link #stray}: it
   * answers "absent" to keep the evaluator going, and the caller discards the verdict.
   */
  private static final class CapturedUtxo
      extends java.util.AbstractMap<Transaction.Input, UtxoEntry> {
    private final Map<Transaction.Input, UtxoEntry> resolved;
    private boolean stray;

    CapturedUtxo(Map<Transaction.Input, UtxoEntry> resolved) {
      this.resolved = resolved;
    }

    @Override
    public UtxoEntry get(Object key) {
      if (!resolved.containsKey(key)) {
        stray = true;
        return null;
      }
      return resolved.get(key);
    }

    @Override
    public boolean containsKey(Object key) {
      return get(key) != null;
    }

    @Override
    public Set<Map.Entry<Transaction.Input, UtxoEntry>> entrySet() {
      stray = true; // enumeration is not a lookup of the transaction's own keys
      return resolved.entrySet();
    }
  }

  /**
   * Publish a mempool-verified Phase-2 verdict into the shared reuse cache for peer block
   * adoption. Only passing Conway evaluations are published — never seam-claimed or hierarchical
   * transactions, never {@code is_valid == false} — and every fail-closed gate of {@link
   * Phase2ReuseCache#snapshotFor} applies. Never throws: a snapshot failure only costs a future
   * re-evaluation, and admission must never break on a cache hook.
   */
  private static void publishPhase2Reuse(
      Phase2ReuseCache reuse,
      Tx tx,
      ProtocolParams pparams,
      Map<Transaction.Input, UtxoEntry> working,
      SlotTime slotTime,
      int protocolMajor,
      boolean scriptPlanEnforce,
      Phase2Validator.Result result) {
    if (reuse == null || result == null || !result.valid() || !result.planValid()) {
      return;
    }
    try {
      byte[] rawBody = tx.rawBody();
      boolean hierarchy = rawBody == null || TxLevelProjection.active().isHierarchy(rawBody);
      Phase2ReuseCache.Snapshot snapshot =
          Phase2ReuseCache.snapshotFor(
              tx.transaction(),
              tx.witnessSet(),
              tx.rawWitnessSet(),
              tx.valid(),
              working,
              pparams,
              protocolMajor,
              slotTime,
              scriptPlanEnforce,
              com.zw3rk.bean.plutus.uplc.CostModel.TextMeasureMode.ENFORCE,
              Set.of(),
              LeiosPrototype.active(),
              false,
              hierarchy);
      if (snapshot != null) {
        reuse.publish(snapshot, result);
      }
    } catch (RuntimeException e) {
      // Fail-closed: skip the publish; the verdict stands, the block path re-evaluates.
    }
  }

  /**
   * The pure phase-2 costing sub-step of {@link #validatePhase2} (GOD-2): evaluate the
   * transaction's Plutus scripts against the supplied state; empty = passed, present = the reject
   * reason. Static — it reads exactly its parameters, never Mempool fields — so {@link Phase2Job}
   * can call it off the monitor (M-GOD2); {@link #validatePhase2} still calls it under the monitor
   * on every other path. The field guard (enforcement, full-validation mode, wired state) stays in
   * {@link #validatePhase2}.
   */
  private static Optional<Reject> evaluatePhase2(
      Tx tx,
      ProtocolParams pparams,
      Map<Transaction.Input, UtxoEntry> working,
      SlotTime slotTime,
      int protocolMajor,
      int eraMajor,
      boolean scriptPlanEnforce,
      TxAdmissionSeam seam,
      Phase2ReuseCache reuse) {
    if (seam != null && protocolMajor >= DIJKSTRA_PROTOCOL_MAJOR && seam.claims(tx)) {
      try {
        TxAdmissionSeam.Phase2Outcome out =
            seam.evaluatePhase2(tx, pparams, working, slotTime, protocolMajor);
        if (out.valid()) {
          return Optional.empty();
        }
        return Optional.of(new Reject(out.reason(), Optional.ofNullable(out.structured())));
      } catch (ValidationException e) {
        return planRefusal(e);
      } catch (RuntimeException e) {
        return Optional.of(Reject.text("phase-2 evaluation error: " + e.getMessage()));
      }
    }
    // The plan is built apart from the evaluation, so that a phase-1 verdict evaluateScripts
    // raises (below) is known to be script collection's, not the plan's own. A refusal of the
    // plan that models a ledger failure (ExtraneousScripts, MissingScripts, FailingNativeScripts,
    // ExtraneousRedeemers, ...) keeps its structured error and its own message, so the submitter
    // gets the UTXOW failure a stock node answers (NDC-5 00259/00260); a refusal without one
    // keeps the text form, as before.
    ScriptPurposePlan.Plan plan;
    try {
      plan =
          scriptPlanEnforce
              ? ScriptPurposePlan.build(
                  tx.transaction(),
                  tx.witnessSet(),
                  working,
                  protocolMajor,
                  Set.of(),
                  Set.of(),
                  null,
                  List.of(),
                  null,
                  // Era-indexed plan rules (duplicate-certificate pointer index) judge at the
                  // decoder major, not the enacted major.
                  eraMajor)
              : null;
    } catch (ValidationException e) {
      return planRefusal(e);
    } catch (RuntimeException e) {
      return Optional.of(Reject.text("phase-2 evaluation error: " + e.getMessage()));
    }
    try {
      Phase2Validator.Result r =
          Phase2Validator.evaluateScripts(
              tx.transaction(),
              tx.witnessSet(),
              pparams,
              working,
              slotTime,
              protocolMajor, // BEAN-AR2-26: the ENACTED major, not the compiled-in constant
              eraMajor, // the judging era: V1/V2 validity and ref-input translation read this
              plan,
              // NDC-1: admission always costs a Text argument by the semantics variant's measure
              // (characters under A-C); only the block path counts before it enforces.
              com.zw3rk.bean.plutus.uplc.CostModel.TextMeasureMode.ENFORCE);
      if (r.valid()) {
        publishPhase2Reuse(reuse, tx, pparams, working, slotTime, protocolMajor, scriptPlanEnforce, r);
        return Optional.empty();
      }
      // T20 / #102: a failing script is NOT its own ledger failure — the UTXOS rule rejects the
      // `is_valid` CLAIM the submitter made about it. With `is_valid = true` on the wire and the
      // scripts failing, the node raises
      //   UTXOW(1) → UtxoFailure(0) → UtxosFailure(0) → ValidationTagMismatch (tx ^. isValidTxL)
      //                                                   (FailedUnexpectedly [PlutusFailure …])
      // (cardano-ledger a8202cd7, Alonzo Rules/Utxos.hs:210-215). Carry exactly that, one
      // FailureDescription per failing redeemer, so the N2C reject is a decodable
      // HardForkApplyTxErr instead of a text string (#42(B)).
      List<ConwayApplyTxErr.PlutusFailure> descriptions =
          (r.errors().isEmpty() ? List.of("phase-2 script validation failed") : r.errors())
              .stream()
                  .map(
                      error ->
                          new ConwayApplyTxErr.PlutusFailure(
                              error == null ? "" : error, EMPTY_RECONSTRUCTION_DETAIL))
                  .toList();
      return Optional.of(
          new Reject(
              "phase-2 script validation failed: " + String.join("; ", r.errors()),
              Optional.of(new ConwayApplyTxErr.ValidationTagMismatch(tx.valid(), descriptions))));
    } catch (ValidationException uncollectable) {
      // X61: with a plan built, the one phase-1 verdict evaluateScripts raises is script
      // collection's refusal of a context (e.g. a PlutusV1/V2 context in a transaction with a
      // Conway-only body field, or a Byron output in context). Upstream answers it CollectErrors
      // [BadTranslation <ConwayContextError>] on both is_valid arms (cardano-ledger a8202cd7f3
      // Babbage/Rules/Utxos.hs:143, :206; 1.22.1.0 :181-193, :251-267), so the submitter gets
      // those bytes. The verdict is unchanged.
      Optional<ConwayApplyTxErr> structured =
          uncollectable
              .structuredError()
              .or(
                  () ->
                      HardForkApplyTxErrCodec.conwayContextError(
                          uncollectable, tx.transaction(), tx.rawBody()));
      if (seam != null
          && protocolMajor >= DIJKSTRA_PROTOCOL_MAJOR
          && seam.generationOverride().map(g -> g.atLeast(LeiosPrototype.W42)).orElse(false)) {
        structured =
            structured.map(
                err ->
                    err instanceof ConwayApplyTxErr.BadTranslation bt
                        ? HardForkApplyTxErrCodec.wrapDijkstraContextError(bt)
                        : err);
      }
      return Optional.of(
          structured.isPresent()
              ? new Reject(uncollectable.getMessage(), structured)
              : Reject.text("phase-2 evaluation error: " + uncollectable.getMessage()));
    } catch (RuntimeException e) {
      // An internal failure of bean's evaluator, not a verdict on the scripts. Upstream's nearest
      // neighbour is CollectErrors, which names a specific script-input collection failure; bean
      // has established no such cause, so emitting one would assert something untrue (T20).
      return Optional.of(Reject.text("phase-2 evaluation error: " + e.getMessage()));
    }
  }

  /**
   * A phase-1 refusal raised while the script plan was built or by the seam's own plan: the
   * structured ledger failure when it models one (the reason is then the rule's own message),
   * otherwise the evaluation-error text form the mempool always gave it.
   */
  private static Optional<Reject> planRefusal(ValidationException e) {
    return Optional.of(
        e.structuredError().isPresent()
            ? Reject.of(e)
            : Reject.text("phase-2 evaluation error: " + e.getMessage()));
  }

  /**
   * The {@code reconstructionDetail} of a {@link ConwayApplyTxErr.PlutusFailure} bean emits.
   * Upstream puts the base64 of a serialised {@code PlutusWithContext} here — a Haskell-side replay
   * blob bean has no counterpart for — so bean emits the empty byte string rather than a fabricated
   * one. The field is diagnostic: the ledger's own {@code ToJSON} drops it.
   */
  private static final byte[] EMPTY_RECONSTRUCTION_DETAIL = new byte[0];

  /**
   * The serialized size both min-fee and {@code maxTxSize} are charged against, without building a
   * {@link ConwayBlockBody.BlockTransaction}: the fixed 3-element {@code [body, wits, aux/null]}
   * form — a 1-byte array header plus the verbatim bodies, witnesses, and auxiliary data (a 1-byte
   * null when absent). Mirrors {@code BlockTransaction.size} exactly.
   */
  private static long blockTransactionSize(
      byte[] rawBody, byte[] rawWitnessSet, byte[] rawAuxiliaryData) {
    long auxLen = rawAuxiliaryData != null ? rawAuxiliaryData.length : 1L;
    long total = 1L + (long) rawBody.length + (long) rawWitnessSet.length + auxLen;
    if (total > Integer.MAX_VALUE) {
      throw new IllegalStateException("CBOR output exceeds maximum array size");
    }
    return (int) total;
  }

  /**
   * Validate a candidate; empty = admissible, present = the reject reason.
   *
   * <p>A withdrawal-bearing candidate arriving outside a pass gets one of its own, covering the
   * currently-held set. Admitting it against live chain state alone would be wrong in exactly the
   * way that produces an invalid block: if a held transaction already drains the account this one
   * withdraws from, both look like complete drains against the chain, both are held, both are
   * packed, and the second is {@code IncompleteWithdrawals} once the first lands. The held set is
   * replayed, not re-validated — it passed already — which is the account-state analogue of the
   * {@link OverlayUtxoMap} the working view layers over the tip UTxO (#204).
   *
   * <p>Skipped entirely for the withdrawal-free majority: no snapshot, no account state consulted.
   */
  private Optional<Reject> validate(Tx tx) {
    // POOL-2 / W3-S300-1.2: bound the per-tx Ed25519 verification work at the top of validate,
    // ahead of phase-2 evaluation and any accounts/cert/gov pass.
    if (tx.witnessSet().vkeyWitnesses().size() > MAX_WITNESSES) {
      return Optional.of(Reject.text("too many vkey witnesses (> " + MAX_WITNESSES + ")"));
    }
    TxAdmissionSeam seam = activeTxAdmissionSeam();
    boolean seamClaimed = effectiveProtocolMajor() >= DIJKSTRA_PROTOCOL_MAJOR && seam.claims(tx);
    // B1: the submitted is_valid flag against the local phase-2 verdict. Upstream's mempool runs
    // UTXOS with the submitted IsValid and answers a mismatch with ValidationTagMismatch: a
    // declared false whose scripts genuinely fail is the collateral case (admitted, held invalid),
    // while a declared false whose scripts pass — or that runs no scripts at all — is
    // PassedUnexpectedly and refused. The Dijkstra tip has no mempool-invalid representation (the
    // envelope carries no flag), so it refuses a declared false outright.
    boolean declaredInvalid = !tx.valid();
    if (declaredInvalid) {
      if (dijkstraTip.getAsBoolean()) {
        return Optional.of(
            Reject.text(
                "standalone transaction declares is_valid=false, which a Dijkstra tip cannot"
                    + " hold"));
      }
      if (seamClaimed) {
        return Optional.of(
            Reject.text(
                "standalone transaction declares is_valid=false, which the Dijkstra seam cannot"
                    + " judge"));
      }
      if (!fullValidation) {
        // Without a resolved UTxO no ScriptContext can be built, so a declared false can never
        // be confirmed — it stays unsupported (refused), exactly like every other Plutus tx in
        // witness-only mode. Judged first, before any UTxO-touching rule.
        return Optional.of(
            Reject.text(
                "standalone transaction declares is_valid=false, whose phase-2 outcome cannot be"
                    + " determined without full validation"));
      }
    }
    // PLT-2: cheap phase-1 checks BEFORE any CEK evaluation. A submission with an expired
    // validity interval, an underpaying fee, inputs absent from the UTxO, or no usable
    // witnesses is rejected here, before its scripts can consume up to maxTxExUnits of CEK
    // CPU at zero fee or collateral cost to the sender. Every check below is a pure read
    // (no overlay mutation), so running it here and again on the apply path changes no
    // verdict, only its cost order.
    // R5-S1-005: the reference-script total, measured once per candidate and shared by the cap
    // and fee rules in this group and in the phase-1/accounts passes below. Negative until
    // measured; the passes measure it themselves on paths that skipped this group.
    long refScriptsBytes = -1L;
    if (!seamClaimed && validator != null) {
      try {
        // NDC-5 O1: the reference-script cap precedes the fee shortfall, so a fee-short
        // over-cap transaction reports RefScriptsSizeTooBig, not the fee. (The execution-units
        // cap instead follows the fee: NDC-12 below.) Pure reads like the checks below, so
        // they stay in the cheap pre-CEK group.
        refScriptsBytes = validator.referenceScriptsSize(tx.transaction());
        shadowRefScriptsBytes = refScriptsBytes; // B4: observed, not used
        if (!declaredInvalid) {
          // LEDGER-level rules upstream runs only on the Phase2Valid arm (RUL-03-ISVALID): the
          // reference-script cap (Conway/Rules/Ledger.hs:377-381), the pool-retirement epoch and
          // the BLS proof of possession (CERTS/POOL rules). An invalid transaction executes no
          // certificates, so none of them bind it — checking them would refuse a block entry
          // every stock node accepts.
          validator.requireRefScriptSizeCap(tx.transaction(), refScriptsBytes);
        }
        validator.requireValidityInterval(tx.transaction(), effectiveSlot());
        if (!declaredInvalid) {
          validator.requirePoolRetirementEpoch(tx.transaction(), effectiveSlot());
          validator.requirePoolBlsKeyPossession(tx.transaction(), tx.rawBody);
        }
        if (tx.rawBody != null) {
          long minFeeSize = blockTransactionSize(tx.rawBody, tx.rawWitnessSet, tx.rawAuxiliaryData);
          validator.requireFeeAndSize(
              tx.transaction(), tx.witnessSet(), minFeeSize, refScriptsBytes);
        }
        // NDC-12 (00285): UTXO's fee shortfall (Babbage Utxo.hs:375) precedes its execution-units
        // cap (:416), so a fee-short over-cap transaction reports FeeTooSmallUTxO, not
        // ExUnitsTooBigUTxO. The reference-script cap above stays first: LEDGER runs it (:381)
        // before every UTXO rule. A pure reorder of pure reads; verdicts do not move.
        validator.requireExUnits(tx.transaction(), tx.witnessSet());
        // The UTxO/witness reads below touch the working view: run them only when phase-2
        // could execute at all (a declared redeemer exists), so redeemer-free transactions keep
        // byte-for-byte the old admission cost (the at-cap shed bound pins this). The
        // validity/fee rules above are pure transaction reads and stay unconditional.
        if (!tx.witnessSet().redeemers().isEmpty()) {
          validator.requirePrePhase2Checks(tx.transaction(), tx.witnessSet());
        }
      } catch (ValidationException rejected) {
        registrationRefusals.note(rejected);
        return Optional.of(Reject.of(rejected));
      }
    }
    // NDC-2 (00151, 00256, 00283): UTXOW's script well-formedness is PHASE 1 and precedes UTXO and
    // UTXOS, so a malformed witness script surfaces as MalformedScriptWitnesses and not as the
    // phase-2 ValidationTagMismatch, and a redeemer-less tx (which never enters the Plutus block
    // below) with a malformed output scriptRef is refused too. Bounded work: one flat decode per
    // distinct Plutus script, each capped by MAX_TERM_DEPTH and the tx size.
    if (validator != null) {
      AdmissionCostProbe.enter(AdmissionCostProbe.Phase.WELL_FORMED); // default-off probe
      try {
        validator.requireScriptsWellFormed(tx.transaction(), tx.witnessSet());
      } catch (ValidationException malformed) {
        return Optional.of(Reject.of(malformed));
      }
      AdmissionCostProbe.enter(AdmissionCostProbe.Phase.PRECHECKS);
    }
    // TX-1 / M5: a Plutus (phase-2) transaction. When phase-2 enforcement is enabled and we have a
    // resolved UTxO to build the ScriptContext against (full-validation mode), evaluate the scripts
    // and admit only if they pass — so bean does not diffuse/forge a tx the network's phase-2 would
    // reject, and (the inverse) no longer blanket-rejects every valid Plutus tx. Without
    // enforcement
    // or a resolved UTxO (relaxed witness-only mode), bean cannot determine the outcome, so such
    // txs
    // remain unsupported (refused) as before. This is the mempool half of the M5 flip; the
    // block-follow path stays monitor-only until the zero-divergence soak (BlockValidator).
    // B1: under is_valid=false the verdict is inverted — the scripts must FAIL (the collateral
    // case); a declared false that passes, or that runs no scripts at all, is PassedUnexpectedly.
    // A redeemer-less declared false can never fail phase-2 (upstream's scrutinee is Passes on an
    // empty redeemer set), so it is refused before any CEK run, with no UTxO mutation.
    // NDC-5 O1 (00071), corrected by NDC-12 (00285): for a Plutus tx the UTXO phase-1 rules —
    // validity interval, pool-retirement epoch, BLS proof of possession, reference-script cap,
    // fee — run BEFORE phase 2, as in cardano-ledger (Babbage Utxo.hs: inInterval :374 and
    // feesOK :386 precede UTXOS :460, where the scripts run), so a fee-short or expired Plutus
    // tx is refused by the cheap rule with no CEK run. The ExUnits cap runs after the fee (UTXO
    // :416 follows feesOK :375: a fee-short over-cap tx is FeeTooSmallUTxO), still ahead of
    // phase 2 (L-EXU: the CEK stays bounded by the declared units). A pure reorder: the same
    // reads run, the same rules reject, only the first reported failure of a tx with several
    // defects moves. A tx without Plutus keeps its place for the block, after the
    // script-integrity, auxiliary-data and metadata checks (so its reports do not move at all).
    if (declaredInvalid && tx.witnessSet().redeemers().isEmpty()) {
      return Optional.of(passedUnexpectedly());
    }
    final boolean plutus = hasPlutus(tx, working);
    if (plutus) {
      AdmissionCostProbe.enter(AdmissionCostProbe.Phase.PHASE2); // WS74-B: default-off probe
      if (fullValidation) {
        seam = activeTxAdmissionSeam();
        seamClaimed = effectiveProtocolMajor() >= DIJKSTRA_PROTOCOL_MAJOR && seam.claims(tx);
      }
      Optional<Reject> phase1 = requireUtxoPhase1(tx, seamClaimed, refScriptsBytes, declaredInvalid);
      if (phase1.isPresent()) {
        return phase1;
      }
      if (validator != null) {
        // LED-1 / C2 / POOL-02 (mempool DoS): enforce the cheap declared exec-units cap BEFORE
        // phase-2 CEK evaluation (and, NDC-12, after the fee: the cap follows feesOK). The block
        // path already orders requireExUnits before evaluatePhase2
        // (LedgerValidator#applyBlockTransaction); mirror it here so a tx whose declared Σ
        // exUnits exceed maxTxExUnits is rejected (ExUnitsTooBigUTxO, what the node rejects)
        // with no CEK run. Guarded on the validator being present: in relaxed/witness-only
        // mode it is null and validatePhase2 returns "unsupported" with no CEK, so the cap is
        // moot and skipped (as today); requireExUnits itself no-ops without pparams or for a
        // tx with no redeemers.
        List<WitnessSet.Redeemer> redeemers = new ArrayList<>(tx.witnessSet().redeemers());
        try {
          redeemers.addAll(TxLevelProjection.active().subTransactionRedeemers(tx.rawBody));
        } catch (RuntimeException subTxUnits) {
          return Optional.of(
              Reject.text("sub-transaction execution units: " + subTxUnits.getMessage()));
        }
        try {
          validator.requireExUnits(tx.transaction(), redeemers);
        } catch (ValidationException tooBig) {
          return Optional.of(Reject.of(tooBig));
        }
        // NDC-12 (00327, the 00332-00379 malformed-proposal series): CERTS and GOV precede
        // UTXOS scripts (Conway/Rules/Ledger.hs :411, :426 before UTXOW :445), so a Plutus
        // transaction that is both phase-1-invalid there and phase-2-invalid is refused for
        // the phase-1 predicate, as the stock node reports. The withdrawals read judges the
        // same live view the accounts pass would pin under this monitor (no concurrent
        // mutation inside validate); the proposal check is a pure transaction read. A pure
        // reorder: verdicts do not move, only the first reported failure of a transaction
        // with several defects. Withdrawals first, then proposals: applyTransaction's order.
        // B1: an is_valid=false transaction executes nothing on chain (LEDGER skips CERTS, GOV
        // and withdrawals on the invalid arm), so none of these bind it — they are skipped, and
        // its phase-2 runs once, inverted, in validateInvalidRemainder below (UTXO order:
        // cheap rules, then conservation and collateral, then the scripts).
        if (!declaredInvalid) {
          try {
            validator.requireWithdrawals(
                tx.transaction(), validator.withdrawalRuleFor(tx.transaction(), tx.witnessSet()));
          } catch (ValidationException withdrawals) {
            return Optional.of(Reject.of(withdrawals));
          }
          try {
            // RV3: checkBootstrapProposal is processProposal's first test (Gov.hs:483-484).
            validator.requireBootstrapProposals(tx.transaction());
            validator.requireWellFormedProposals(tx.transaction());
          } catch (ValidationException malformed) {
            return Optional.of(Reject.of(malformed));
          }
        }
      }
      if (!declaredInvalid) {
        Optional<Reject> phase2 = validatePhase2(tx);
        if (phase2.isPresent()) {
          return phase2;
        }
      }
    }
    // L-SDH: the declared script_data_hash must equal the one computed from the witness set's
    // redeemers and datums and the cost models of the languages the tx runs. Checked for every tx,
    // not only Plutus ones: supplemental datums alone require the hash, and a hash with nothing to
    // bind is itself a failure.
    AdmissionCostProbe.enter(AdmissionCostProbe.Phase.SCRIPT_INTEGRITY); // WS74-B: default-off
    Optional<Reject> integrity = checkScriptIntegrityHash(tx);
    if (integrity.isPresent()) {
      return integrity;
    }
    AdmissionCostProbe.enter(AdmissionCostProbe.Phase.PRECHECKS);
    // TX-12: the auxiliary data must hash to the body's declared auxiliary_data_hash (and a body
    // with no declared hash must carry no auxiliary data) — a structural check, both modes.
    Optional<Reject> auxError = checkAuxiliaryDataHash(tx);
    if (auxError.isPresent()) {
      return auxError;
    }
    // TX-21: every transaction_metadatum text/byte-string leaf must be <= 64 bytes (the Conway
    // .size(0..64) rule); the node rejects oversized metadata, so we must not admit/diffuse it.
    try {
      ConwayTx.requireValidMetadata(tx.rawAuxiliaryData);
    } catch (RuntimeException badMetadata) {
      // AD77: UTXOW Sum 8 (InvalidMetadata), the structured form, not a text reason.
      return Optional.of(
          new Reject(badMetadata.getMessage(), Optional.of(new ConwayApplyTxErr.InvalidMetadata())));
    }
    if (!fullValidation) {
      // Relaxed admission mirrors the full path's witness gate: on a PQ network the witnesses
      // are CIP-0206 objects verified by PqWitnessValidator, never Ed25519 — the classical check
      // below would refuse every PQ-signed tx (seen live against Dingo: pool2 rejected all
      // pqload submissions as "invalid vkey witness" while pool1 accepted and forged them).
      if (PqConfig.active(pqConfig)) {
        try {
          PqWitnessValidator.validate(tx.transaction().txId(), tx.witnessSet(), pqConfig);
          return Optional.empty();
        } catch (ValidationException pqWitness) {
          return Optional.of(Reject.text(pqWitness.getMessage()));
        }
      }
      return Witnessing.vkeyWitnessesValid(tx.transaction(), tx.witnessSet())
          ? Optional.empty()
          : Optional.of(Reject.text("invalid vkey witness"));
    }
    // Full validation always runs the UTXO phase-1 rules here (after the script-integrity
    // and auxiliary-data checks): the same seam claim, the same inputs, the same verdict —
    // the plutus fast path above no longer skips this second pass.
    seam = activeTxAdmissionSeam();
    seamClaimed = effectiveProtocolMajor() >= DIJKSTRA_PROTOCOL_MAJOR && seam.claims(tx);
    if (declaredInvalid) {
      // B1: the invalid arm — UTXO-level phase-1, the inverted phase-2 verdict, and the
      // collateral-only state transition. CERTS/GOV/withdrawals never bind it (LEDGER runs them
      // only on the Phase2Valid arm), and conservation is judged read-only, as on the block
      // path's invalid branch.
      return validateInvalidRemainder(tx);
    }
    Optional<Reject> phase1 = requireUtxoPhase1(tx, seamClaimed, refScriptsBytes, false);
    if (phase1.isPresent()) {
      return phase1;
    }
    boolean stateful = false;
    boolean registrations = false;
    for (TxLevelProjection.TxLevel level : tx.levels()) {
      Transaction levelTx = level.conway();
      stateful =
          stateful
              || !levelTx.withdrawalEntries().isEmpty()
              || !levelTx.directDeposits().isEmpty()
              || levelTx.certificates().poolRegistration()
              // NDC-4: the pool-membership rules read the cert-state view, which only a stateful
              // pass wires.
              || LedgerValidator.readsPoolRegistrations(levelTx)
              || !levelTx.governance().isEmpty()
              // a tag-14/15 certificate alone carries no governance, yet needs the committee
              || LedgerValidator.readsCommitteeState(levelTx);
      registrations =
          registrations
              || LedgerValidator.readsDRepRegistrations(levelTx)
              || LedgerValidator.readsStakeRegistrations(levelTx);
    }
    if (accountsPass != null || !(stateful || registrations)) {
      return validateInAccountsPass(
          tx, seam, seamClaimed, refScriptsBytes); // already inside a pass, or stateless
    }
    AdmissionCostProbe.enter(AdmissionCostProbe.Phase.ACCOUNTS_PASS); // WS74-B: default-off probe
    beginAccountsPass(List.copyOf(accepted.values()), List.of(tx), stateful);
    try {
      return validateInAccountsPass(tx, seam, seamClaimed, refScriptsBytes);
    } finally {
      endAccountsPass();
    }
  }

  /**
   * The side-effect-free UTXO phase-1 rules {@link #validate} runs ahead of the accounts pass: the
   * validity interval (TX-4), the pool-retirement epoch (L-PRET), the BLS proof of possession
   * (LF4), the reference-script cap (RUL-03, NDC-5 O1) and the min fee and max size (L-FEE). Every
   * one is a read; none touches the working UTxO, so a rejection leaves the mempool untouched.
   * Applies only under full validation, with a validator and no Dijkstra seam claim (the seam runs
   * its own per-level phase 1); otherwise empty.
   */
  private Optional<Reject> requireUtxoPhase1(
      Tx tx, boolean seamClaimed, long refScriptsBytes, boolean declaredInvalid) {
    if (!fullValidation || seamClaimed || validator == null) {
      return Optional.empty();
    }
    AdmissionCostProbe.enter(AdmissionCostProbe.Phase.PRECHECKS);
    try {
      // NDC-5 O1 (00055-00057): LEDGER's validateRefScriptSize (Ledger.hs:381) precedes every UTXO
      // rule (interval :374, feesOK :386), so a reference-script total over the cap is reported as
      // RefScriptsSizeTooBig and not as the fee shortfall it also causes (the tiered ref-script
      // fee grows with the size). applyTransaction repeats it: one walk over the reference inputs.
      // R5-S1-005: reuse the candidate's measured total; measure it here on paths that skipped
      // the cheap pre-CEK group above.
      // B1: LEDGER runs the cap only on the Phase2Valid arm (RUL-03-ISVALID), so the invalid arm
      // skips it — like the pool-retirement epoch and the BLS possession below, which are
      // CERTS/POOL rules an invalid transaction never executes.
      long measured =
          refScriptsBytes < 0 ? validator.referenceScriptsSize(tx.transaction()) : refScriptsBytes;
      shadowRefScriptsBytes = measured; // B4: observed, not used
      if (!declaredInvalid) {
        validator.requireRefScriptSizeCap(tx.transaction(), measured);
      }
      // TX-4: the tx's validity interval must contain the current slot (the network's mempool
      // checks this against the wall-clock slot; otherwise we admit and diffuse
      // expired/not-yet-valid
      // txs). Side-effect-free, so run before applyTransaction mutates the working UTxO.
      validator.requireValidityInterval(tx.transaction(), effectiveSlot());
      // L-PRET: a pool_retirement certificate's epoch must lie in (cepoch, cepoch + eMax]. Bound
      // here as well as on the follow path, or bean admits, diffuses and packs a certificate the
      // network refuses — and reaps the pool locally at the next boundary, taking every
      // delegation
      // to it out of bean's own σ denominator. Side-effect-free, so it runs beside TX-4.
      if (!declaredInvalid) {
        validator.requirePoolRetirementEpoch(tx.transaction(), effectiveSlot());
        // LF4: rc-2026w41's POOL proof-of-possession rule reads the key from the certificate bytes,
        // which only this path holds. Inert before W41; stateless, so admission is the only check.
        validator.requirePoolBlsKeyPossession(tx.transaction(), tx.rawBody);
      }
      // The min-fee and max-size rules bind in the mempool too — otherwise we admit a transaction
      // the network will reject (and then never prune). applyTransaction omits them; enforce them
      // here, sized over the block-transaction (3-element min-fee) form, BEFORE applyTransaction
      // mutates the working UTxO (so a rejection leaves the mempool state untouched). Only when
      // the
      // raw bytes are present to compute that size (validation-only txs carry no fee context).
      if (tx.rawBody != null) {
        long minFeeSize = blockTransactionSize(tx.rawBody, tx.rawWitnessSet, tx.rawAuxiliaryData);
        // L-FEE: pass the witness set so the redeemers' execution units are priced into the
        // minimum (txscriptfee). Without it the mempool admits an underpriced script transaction
        // and diffuses it, and the producer packs it — the network charges the script fee.
        validator.requireFeeAndSize(tx.transaction(), tx.witnessSet(), minFeeSize, measured);
      }
    } catch (ValidationException rejected) {
      registrationRefusals.note(rejected);
      return Optional.of(Reject.of(rejected));
    }
    return Optional.empty();
  }

  /**
   * The {@code PassedUnexpectedly} refusal for a transaction that declares {@code is_valid=false}
   * while its scripts pass (or run no scripts at all): upstream's {@code ValidationTagMismatch}
   * with an empty {@code TagMismatchDescription} (cardano-ledger {@code a8202cd7f3} {@code
   * Alonzo/Rules/Utxos.hs:259-301}), which {@link HardForkApplyTxErrCodec} encodes as {@code
   * [0, false, [0]]} so the N2C client decodes a real {@code HardForkApplyTxErr} instead of a text
   * string (#42(B)). Carries {@code declaredValid=false}, the tag the submitter made.
   */
  private static Reject passedUnexpectedly() {
    return new Reject(
        "phase-2 scripts passed but the transaction declares is_valid=false"
            + " (ValidationTagMismatch PassedUnexpectedly)",
        Optional.of(new ConwayApplyTxErr.ValidationTagMismatch(false, List.of())));
  }

  /**
   * The inverted phase-2 verdict for a transaction that declares {@code is_valid=false}: empty
   * means the scripts failed as declared (the collateral case — admission proceeds), present means
   * the submission is refused. A {@code ValidationTagMismatch}-structured failure is the expected
   * script failure; anything else — a collection failure ({@code CollectErrors}, including {@code
   * BadTranslation}), an evaluation error, the relaxed-mode "unsupported", or the M-GOD2 deferred
   * marker — propagates unchanged, so only a proven script failure admits. In particular a script
   * failure is never mistaken for an evaluator fault in the other direction: internal errors
   * reject, they never admit.
   */
  private Optional<Reject> interpretInvalidPhase2(Tx tx, Optional<Reject> phase2) {
    if (phase2.isPresent()) {
      Reject reject = phase2.get();
      if (reject == PHASE2_DEFERRED) {
        return phase2; // M-GOD2: the second section re-judges with the off-monitor verdict
      }
      if (reject.structured().orElse(null) instanceof ConwayApplyTxErr.ValidationTagMismatch) {
        return Optional.empty(); // the scripts failed as declared — proceed to the invalid delta
      }
      return phase2;
    }
    return Optional.of(passedUnexpectedly());
  }

  /**
   * {@link #validate}'s invalid arm for a transaction that declares {@code is_valid=false} on a
   * Conway tip: the UTXO-level phase-1 every Plutus transaction owes (witnesses, inputs, sizes,
   * conservation and — the economic heart of the invalid case — the collateral rules), then the
   * inverted phase-2 verdict, then the collateral-only state transition. Empty = admissible (held
   * with {@code valid=false}); present = the reject reason.
   *
   * <p>Mirrors {@code LedgerValidator#applyBlockTransaction}'s chain-invalid branch and the
   * applyInvalid transition it ends in: CERTS, GOV, withdrawals, deposits, the treasury recheck,
   * the reference-script cap and value production never bind an invalid transaction (LEDGER runs
   * them only on the Phase2Valid arm), so none run here. Conservation and every UTXOW/UTXO rule
   * above the is_valid split do bind, in upstream order (witnesses, then sizes, then collateral
   * and conservation, then the scripts — the CEK stays behind every cheap rule, PLT-2).
   *
   * <p>On success only the collateral moves — the collateral inputs are consumed and the
   * collateral_return output (if any) is produced at {@code (txId, outputs.size())} — exactly as
   * {@code applyInvalid} folds it on the block path. No account, certificate, DRep or governance
   * effects are recorded: an invalid transaction executes nothing. Pure reads until the final
   * delta, so a rejection leaves the working overlay untouched (POOL-01).
   */
  private Optional<Reject> validateInvalidRemainder(Tx tx) {
    if (validator == null) {
      return Optional.of(
          Reject.text(
              "standalone transaction declares is_valid=false, whose phase-2 outcome cannot be"
                  + " determined without full validation"));
    }
    if (dijkstraTip.getAsBoolean()) {
      return Optional.of(
          Reject.text(
              "standalone transaction declares is_valid=false, which a Dijkstra tip cannot hold"));
    }
    try {
      // UTXOW, upstream order (requirePrePhase2Checks): inputs resolve, the network binds, then
      // failing native scripts, TX-10 (missing/extraneous), the script-purpose plan, then the
      // signatures — the same first failure applyTransaction would report.
      validator.requirePrePhase2Checks(tx.transaction(), tx.witnessSet());
      validator.requireOutputAddresses(tx.transaction(), false);
      validator.requireBodyNetworkId(tx.transaction());
      validator.requireMinUtxo(tx.transaction());
      validator.requireValueSize(tx.transaction());
      validator.requireCollateralInputs(tx.transaction()); // TooManyCollateralInputs
      // BEAN-AR2-02 / feesOK Part 2: binds for every redeemers-bearing tx, is_valid irrelevant.
      // The redeemer-less hole is closed by requireCollateralInputsResolve instead (L-COLW); a
      // redeemer-less declared false never reaches here (PassedUnexpectedly above).
      if (!tx.witnessSet().redeemers().isEmpty()) {
        validator.requireCollateralRules(tx.transaction());
      } else {
        validator.requireCollateralInputsResolve(tx.transaction());
      }
      // UTXO conservation binds on both arms (it sits above the UTXOS split); the LEDGER-level
      // value rules (deposits, withdrawals, treasury) do not, and are skipped.
      validator.requireValueConservation(tx.transaction());
    } catch (ValidationException refused) {
      registrationRefusals.note(refused);
      return Optional.of(Reject.of(refused));
    }
    Optional<Reject> mismatch = interpretInvalidPhase2(tx, validatePhase2(tx));
    if (mismatch.isPresent()) {
      return mismatch;
    }
    applyInvalidDelta(tx);
    return Optional.empty();
  }

  /**
   * The invalid-arm state transition onto the working overlay: consume the collateral inputs and
   * produce the collateral_return output (if any) at {@code (txId, outputs.size())} — the mempool
   * form of {@code LedgerValidator#applyInvalid}'s UTxO fold. No account, certificate, DRep or
   * governance effects: an invalid transaction executes nothing, so later transactions in the
   * pass see exactly this delta and nothing more.
   */
  private void applyInvalidDelta(Tx tx) {
    applyInvalidDeltaTo(working, tx.transaction());
  }

  /**
   * Replay an invalid transaction's UTxO state transition onto {@code overlay} — consume its
   * collateral, produce its collateral_return — without re-running validation (it already
   * passed). The counterpart of {@link #applyDeltaTo(Map, Transaction)} for the invalid arm;
   * every held-set replay (the live working overlay, POOL-01 scratch/rebuild overlays, the
   * phase-2 capture views, the forge-subset recheck) branches here on {@code !tx.valid()} so a
   * held invalid transaction never spends its regular inputs in the overlay while the chain
   * consumes only its collateral — a divergence that would forge an invalid block.
   */
  static void applyInvalidDeltaTo(Map<Transaction.Input, UtxoEntry> overlay, Transaction tx) {
    Transaction.Collateral collateral = tx.collateral();
    if (collateral == null) {
      return;
    }
    for (Transaction.Input input : collateral.inputs()) {
      overlay.remove(input);
    }
    if (collateral.returnOutput() != null) {
      overlay.put(
          new Transaction.Input(tx.txId(), tx.outputs().size()),
          LedgerValidator.entryOf(collateral.returnOutput()));
    }
  }

  /**
   * {@link #validate}'s phase-1 body, run with the pass overlay (if any) already open and pinned.
   *
   * <p>Valid arm only: {@link #validate} routes a transaction that declares {@code is_valid=false}
   * to {@link #validateInvalidRemainder} instead, which never calls this method.
   */
  private Optional<Reject> validateInAccountsPass(
      Tx tx, TxAdmissionSeam seam, boolean seamClaimed, long refScriptsBytes) {
    if (seamClaimed) {
      TxAdmissionSeam.Phase1Outcome p1 =
          seam.validatePhase1(
              tx,
              working,
              pparams,
              networkId,
              effectiveSlot(),
              rewardAccounts,
              accountsPass,
              certStatePass,
              certStateRequired,
              govStatePass,
              govStateRequired,
              poolVrfKeyHashSource,
              poolBlsKeyHashSource,
              true,
              new TxAdmissionSeam.Phase1Context(
                  epochOfSlot,
                  treasury,
                  drepDelegations,
                  drepDelegatorIndex,
                  drepPass,
                  hardForkBasePass,
                  true,
                  scriptIntegrityEnforce,
                  enactedGovViewPass,
                  admissionExpirySlot()));
      if (!p1.valid()) {
        if (p1.exception() != null) {
          registrationRefusals.note(p1.exception());
        }
        return Optional.of(new Reject(p1.reason(), Optional.ofNullable(p1.structured())));
      }
      applySeamValidatedDelta(tx);
      return Optional.empty();
    }
    try {
      // R5-S1-005: the measured total when validate or requireUtxoPhase1 walked the inputs (the
      // overload measures it itself otherwise, so this stays exact on every path).
      validator.applyTransaction(tx.transaction(), tx.witnessSet(), refScriptsBytes);
      return Optional.empty();
    } catch (ValidationException rejected) {
      registrationRefusals.note(rejected);
      // Carry the structured Conway error (e.g. BadInputsUTxO) when present, so the N2C reject can
      // be a real HardForkApplyTxErr rather than a text string (#42(B)).
      return Optional.of(Reject.of(rejected));
    }
  }

  private void applySeamValidatedDelta(Tx tx) {
    applyDeltaTo(working, tx);
    for (TxLevelProjection.TxLevel level : tx.levels()) {
      Transaction levelTx = level.conway();
      if (drepPass != null) {
        drepPass.applyValidated(levelTx);
      }
      foldIntoCertStatePass(levelTx);
      if (validator != null) {
        if (certStatePass != null) {
          validator.replayCertificateEffects(levelTx, certStatePass);
        } else {
          validator.replayDRepDelegationEffects(levelTx);
        }
      }
      if (govStatePass != null && !levelTx.governance().isEmpty()) {
        govStatePass = govStatePass.applyTx(levelTx.txId(), levelTx.governance());
      }
      if (govStatePass != null && validator != null) {
        validator.replayGovernanceEffects(levelTx);
      }
    }
  }

  /**
   * TX-12: validate the body's {@code auxiliary_data_hash} against the carried auxiliary data — the
   * data must hash to the declared value, and a body declaring no hash must carry no data. Skipped
   * for validation-only txs that have no raw body. Empty = OK, present = the rejection.
   *
   * <p>Mirrors Shelley {@code Rules/Utxow.hs:438-454}'s {@code validateMetadata} case split
   * (cardano-ledger a8202cd7), which is why the three outcomes are three <em>different</em> UTXOW
   * predicate failures rather than one (T20):
   *
   * <pre>
   *   (SJust mdh, SNothing) -> MissingTxMetadata mdh                    -- UTXOW Sum 6
   *   (SNothing, SJust md') -> MissingTxBodyMetadataHash (hash md')     -- UTXOW Sum 5
   *   (SJust mdh, SJust md') -> ConflictingMetadataHash
   *                               Mismatch{supplied = mdh, expected = hash md'}  -- UTXOW Sum 7
   * </pre>
   */
  private Optional<Reject> checkAuxiliaryDataHash(Tx tx) {
    if (tx.rawBody == null) {
      return Optional.empty();
    }
    byte[] declared = ConwayTx.auxDataHash(tx.rawBody);
    byte[] rawAux = tx.rawAuxiliaryData;
    if (rawAux != null) {
      byte[] computed = Blake2b.hash256(rawAux);
      if (declared == null) {
        return Optional.of(
            new Reject(
                "auxiliary data present but the tx body declares no auxiliary_data_hash",
                Optional.of(new ConwayApplyTxErr.MissingMetadataHash(computed))));
      }
      if (!Arrays.equals(computed, declared)) {
        return Optional.of(
            new Reject(
                "auxiliary_data_hash does not match the auxiliary data",
                Optional.of(new ConwayApplyTxErr.ConflictingMetadataHash(declared, computed))));
      }
    } else if (declared != null) {
      return Optional.of(
          new Reject(
              "auxiliary_data_hash present but the tx carries no auxiliary data",
              Optional.of(new ConwayApplyTxErr.MissingMetadata(declared))));
    }
    return Optional.empty();
  }

  /**
   * L-SDH mempool enforcement. On by default; {@code -Dcardano.bean.scriptIntegrity.enforce=false}
   * (or {@link #setScriptIntegrityEnforce}) turns it off. Admission cannot fork the chain, so the
   * mempool enforces from the start; the block path counts mismatches until a follow soak clears it
   * (see {@code LedgerValidator#scriptIntegrityEnforce}).
   */
  private boolean scriptIntegrityEnforce =
      !"false".equalsIgnoreCase(System.getProperty("cardano.bean.scriptIntegrity.enforce", "true"));

  /** Toggle L-SDH mempool enforcement (the reversible switch; for ops / tests). */
  public synchronized void setScriptIntegrityEnforce(boolean enforce) {
    this.scriptIntegrityEnforce = enforce;
    publishForgePosture(); // WS76 F5
  }

  /**
   * L-SDH: refuse a transaction whose {@code script_data_hash} (body key 11) differs from the one
   * upstream's UTXOW computes ({@link LedgerValidator#scriptIntegrityMismatch}). The languages come
   * from the same redeemer resolution phase-2 used, against the working UTxO; a tx without
   * redeemers runs no Plutus, so its language set is empty and needs no UTxO.
   */
  private Optional<Reject> checkScriptIntegrityHash(Tx tx) {
    if (!scriptIntegrityEnforce || tx.rawBody == null || tx.rawWitnessSet == null) {
      return Optional.empty();
    }
    if (effectiveProtocolMajor() >= DIJKSTRA_PROTOCOL_MAJOR && activeTxAdmissionSeam().claims(tx)) {
      return Optional.empty();
    }
    Set<WitnessSet.PlutusScript.Language> languages =
        tx.witnessSet().redeemers().isEmpty()
            ? Set.of()
            : Phase2Validator.plutusLanguagesUsed(tx.transaction(), tx.witnessSet(), working, null);
    return LedgerValidator.scriptIntegrityMismatch(
            tx.rawBody,
            tx.rawWitnessSet,
            languages,
            pparams == null ? null : pparams.costModels(),
            // The empty-redeemer default is era-indexed (Conway is the map form at every
            // protocol version): judge at the decoder major, not the enacted major.
            decodeMajor(),
            // CN104: the enacted major selects the Sum 13 / Sum 18 wire form of a mismatch.
            effectiveProtocolMajor())
        .map(
            mismatch ->
                new Reject(
                    LedgerValidator.scriptIntegrityMessage(mismatch), Optional.of(mismatch)));
  }

  /**
   * @see MempoolChangeSignal#version()
   */
  public long changeVersion() {
    return changeSignal.version();
  }

  /**
   * @see MempoolChangeSignal#bump()
   */
  private void bumpChangeVersion() {
    changeSignal.bump();
  }

  /**
   * @see MempoolChangeSignal#awaitChange(long, java.time.Duration)
   */
  public void awaitChange(long lastSeenVersion, java.time.Duration timeout) {
    changeSignal.awaitChange(lastSeenVersion, timeout);
  }

  /**
   * PERF-15: is ANY held transaction shed-eligible? The shed policy only evicts NON-local entries,
   * so when every held transaction arrived over N2C there is provably no victim and the whole
   * candidate copy-and-scan is wasted work.
   *
   * <p>That is not a corner case, it is the case the cap exists for. Under the all-local flood the
   * cap is meant to backpressure, each rejected admission was copying the entire pool and scanning
   * it — at a 10 000 cap and 200 submissions a second, two million pointer copies a second spent
   * re-deriving what the held set already knows. Backpressure should cost less than acceptance.
   */
  public synchronized boolean hasSheddableNonLocal() {
    return localOriginIds.size() < accepted.size();
  }

  /**
   * PERF-15: the cap decision on its own — true when a new transaction must be rejected because the
   * pool is full and nothing may be shed. Visible for the regression that measures its cost.
   */
  synchronized boolean rejectedForCountCap() {
    return maxTxCount > 0 && accepted.size() >= maxTxCount && !hasSheddableNonLocal();
  }

  /**
   * The count-cap infeasible-shed rejection — ONE construction site so every reject path (the
   * relaxed branch, {@link #admitWithEviction} step 1b, and the I3 O(1) full-path exit) emits the
   * byte-identical reason string. The text names whichever generation governed the refusal: the
   * {@link CapacityPolicy} chain resolves it in the same SUPERSEDES order as the decision itself
   * (I6's out-of-bounds shed, then I5's armed reject, then I1's reserve — "non-local" would be a
   * lie there, since locals beyond the reserve ARE sheddable — then the base non-local order).
   */
  private Rejected countCapRejected() {
    return new Rejected(capacityPolicy.countCapReason(poolView));
  }

  /**
   * I1: is ANY held transaction shed-eligible under the current policy? With the reserve disarmed
   * this is exactly {@link #hasSheddableNonLocal} (today's behaviour); armed, a local transaction
   * beyond the reserve is also a victim, so an all-local pool above the reserve always has one. As
   * O(1) as its PERF-15 ancestor — two size reads. Resolved by {@link CapacityPolicy}.
   */
  private boolean hasSheddableVictim() {
    return capacityPolicy.anySheddable(poolView);
  }

  /**
   * I1: select up to {@code needed} victim tx-id hexes from {@code candidates} (oldest-first,
   * arrival order) under the total shed order — tier 1 non-local (so the disarmed policy is
   * byte-identical to the pre-I1 one), then, only when the reserve is armed and relayed victims
   * alone do not suffice, tier 2 (diffused locals, oldest-first) and tier 3 (undiffused locals,
   * oldest-first), never selecting more locals than {@code localCount - reserve} — the reserve is a
   * floor, and inside it a local transaction is unsheddable regardless of diffusion. Returns fewer
   * than {@code needed} when infeasible; the caller must then reject the candidate with nothing
   * evicted (decide-then-commit, POOL-01). Purely a read — no mutation. Resolved by {@link
   * CapacityPolicy}.
   */
  private List<String> selectVictims(List<Tx> candidates, int needed) {
    return capacityPolicy.selectVictims(poolView, candidates, needed);
  }

  /**
   * Capacity-pressure anti-wedge backstop (#135): make room for an {@code incoming}-byte tx by
   * evicting the OLDEST held transactions (arrival order, the first {@code accepted} entry), so a
   * full mempool can never permanently reject new submits. Bounded by {@link #MAX_EVICTIONS} and by
   * the mempool emptying; returns true once there is room. A single tx larger than {@code maxBytes}
   * can never fit and returns false. Runs under the caller's monitor.
   *
   * <p>POOL-01: this is the <b>relaxed-mode</b> eviction path only (no UTxO overlay to maintain),
   * and the {@link #admit} caller now runs it strictly <em>after</em> the candidate has validated
   * and after checking the candidate is not larger than the whole budget — so it never evicts to
   * fit a transaction that is then rejected. Full-validation eviction goes through {@link
   * #admitWithEviction}, which decides on a scratch overlay and rebuilds the working overlay on
   * commit (so an evicted parent's outputs cannot linger).
   *
   * <p>This deliberately deviates from cardano-node (which hard-rejects when full): it is a
   * defensive safety net, secondary to the follow-path drain ({@code MempoolPruneBlockSink}, #133)
   * that keeps the mempool bounded in normal operation.
   */
  private boolean evictToFit(long incoming) {
    int evicted = 0;
    // F5: the byte-cap victims are also reported to the count listener as one removal batch
    // (locli-visible as Mempool.RemoveTxs), fired below at the post-eviction size — including on
    // the false return, where the victims are already gone and no admit observation follows.
    boolean traceCounts = countTraceLive();
    ArrayList<byte[]> evictedIds = null;
    while (bytes + incoming > maxBytes && !accepted.isEmpty() && evicted < MAX_EVICTIONS) {
      // The eldest held tx is the first entry in insertion (arrival) order; remove it by key
      // (O(1)).
      String idHex = accepted.keySet().iterator().next();
      Tx oldest = removeAccepted(idHex);
      boolean wasLocal = localOriginIds.remove(idHex); // a local victim always logs
      diffusedIds.remove(idHex);
      unstampAdmitted(idHex);
      if (traceCounts && oldest != null) {
        evictedIds = noteCount(evictedIds, oldest);
      }
      bytes -= measure(oldest);
      evicted++;
      if (TRACE && (wasLocal || capacityEvictTraces.due())) {
        trace("EVICT txid=" + shortId(idHex) + " (capacity pressure) size→" + accepted.size());
      }
    }
    // One removal batch for the evicted set; the admit observer then reports the candidate's own
    // AddedTx. A no-op when nothing was evicted or untraced.
    fireRemoved(evictedIds);
    return bytes + incoming <= maxBytes;
  }

  /**
   * TTL/age backstop predicate: whether {@code tx} is older than {@link #maxAgeSlots} (measured
   * from first admission against {@code now}). Disabled — always false — when {@code maxAgeSlots <=
   * 0} or no slot is known yet ({@code now < 0}), so the default build is unchanged.
   */
  private boolean isStale(Tx tx, Map<String, Long> slots, long now) {
    if (maxAgeSlots <= 0 || now < 0) {
      return false;
    }
    Long admitted = slots.get(HEX.formatHex(tx.transaction().txId()));
    return admitted != null && now - admitted > maxAgeSlots;
  }

  // ----- id-keyed store mutations (PERF-8) — the sole funnels that keep contentVersion (the
  // snapshot-cache key) in step with the held set. Every add/remove/clear of `accepted` goes
  // through one of these so the cached snapshot can never go stale.

  // ----- CN19: the reference's multi-dimensional admission measure ----------------------------------
  // ouroboros-consensus Shelley/Ledger/Mempool.hs (txMeasure, perTxOverhead): a transaction costs
  // its size PLUS a 4-byte per-tx overhead, and its summed redeemer ExUnits (sub-transactions
  // included) and reference-script bytes are budgeted too, each against 2x the per-block maximum
  // (Capacity.hs computeMempoolCapacity). The forge side was already capped by BlockPacker.

  /** The stock node's {@code perTxOverhead}: bytes added to every held transaction's size. */
  public static final long PER_TX_OVERHEAD = 4;

  /** The byte-dimension measure of {@code tx}: its size plus the stock node's per-tx overhead. */
  public static long measure(Tx tx) {
    return tx.size() + PER_TX_OVERHEAD;
  }

  /** The non-byte dimensions of one held transaction: exUnits memory, exUnits steps, ref-script bytes. */
  private record ExtraMeasure(long exMem, long exSteps, long refScriptBytes) {
    static final ExtraMeasure ZERO = new ExtraMeasure(0, 0, 0);
  }

  /** Per-held-tx extra measure, kept in step with {@link #accepted} by its three funnels. */
  private final HashMap<String, ExtraMeasure> heldExtra = new HashMap<>();

  /**
   * Whether the exUnits / reference-script budgets bind. On unless the node runs the Leios
   * prototype: there the stock node's capacity adds an endorser block's measure to the ranking
   * block's (Capacity.hs, {@code computeMempoolCapacity}), which bean models for bytes only, so
   * binding these two dimensions at the ranking block's 2x would refuse transactions the Leios
   * mempool must hold.
   */
  private volatile boolean extraBudgetsEnabled = true;

  /** Switch the exUnits / reference-script budgets (see {@link #extraBudgetsEnabled}). */
  public void setExtraDimensionBudgets(boolean enabled) {
    this.extraBudgetsEnabled = enabled;
  }

  private long heldExMem;
  private long heldExSteps;
  private long heldRefScriptBytes;

  private void addExtra(String idHex, Tx tx) {
    ExtraMeasure m = extraMeasureOf(tx);
    heldExtra.put(idHex, m);
    heldExMem += m.exMem();
    heldExSteps += m.exSteps();
    heldRefScriptBytes += m.refScriptBytes();
  }

  private void dropExtra(String idHex) {
    ExtraMeasure m = heldExtra.remove(idHex);
    if (m != null) {
      heldExMem -= m.exMem();
      heldExSteps -= m.exSteps();
      heldRefScriptBytes -= m.refScriptBytes();
    }
  }

  /**
   * The exUnits and reference-script measure of {@code tx} (the three dimensions {@link
   * #measures(List, long)} reports). Reference scripts resolve through the pre-mempool base first,
   * then the working set (MEM9-1), so a spent input still counts. Any failure to measure is zero:
   * the dimension then simply does not bind, as before CN19.
   */
  private ExtraMeasure extraMeasureOf(Tx tx) {
    long exMem = 0;
    long exSteps = 0;
    try {
      for (WitnessSet.Redeemer r : tx.witnessSet().redeemers()) {
        exMem += r.exUnitsMem();
        exSteps += r.exUnitsSteps();
      }
      for (WitnessSet.Redeemer r : TxLevelProjection.active().subTransactionRedeemers(tx.rawBody)) {
        exMem += r.exUnitsMem();
        exSteps += r.exUnitsSteps();
      }
    } catch (RuntimeException e) {
      exMem = 0;
      exSteps = 0;
    }
    long ref = 0;
    if (validator != null && pparams != null) {
      try {
        Map<Transaction.Input, UtxoEntry> rootBase =
            validationBase != null ? validationBase : Map.of();
        Map<Transaction.Input, UtxoEntry> view =
            new AbstractMap<>() {
              @Override
              public UtxoEntry get(Object key) {
                UtxoEntry e = rootBase.get(key);
                return e != null ? e : working.get(key);
              }

              @Override
              public boolean containsKey(Object key) {
                return get(key) != null;
              }

              @Override
              public Set<Entry<Transaction.Input, UtxoEntry>> entrySet() {
                throw new UnsupportedOperationException("measure view is not iterable");
              }
            };
        LedgerValidator v = newValidator(new OverlayUtxoMap(view), pparams);
        for (TxLevelProjection.TxLevel level : tx.levels()) {
          ref += v.referenceScriptsSize(level.conway());
        }
      } catch (RuntimeException e) {
        ref = 0;
      }
    }
    return new ExtraMeasure(exMem, exSteps, ref);
  }

  /**
   * Whether {@code tx} fits the exUnits and reference-script dimensions, each budgeted at twice the
   * per-block maximum like the stock node's default capacity. Does not bind without parameters.
   */
  private boolean fitsExtraDimensions(Tx tx) {
    ProtocolParams p = pparams;
    if (p == null || !extraBudgetsEnabled) {
      return true;
    }
    ExtraMeasure m = extraMeasureOf(tx);
    long refCap =
        LedgerValidator.refScriptSizeCapPerBlock(
            Math.max(decodeFloorMajor, effectiveProtocolMajor()), p);
    return fitsDim(heldExMem, m.exMem(), p.maxBlockExUnitsMem())
        && fitsDim(heldExSteps, m.exSteps(), p.maxBlockExUnitsSteps())
        && fitsDim(heldRefScriptBytes, m.refScriptBytes(), refCap);
  }

  /**
   * One dimension of the multi-dimensional budget: {@code held + incoming} within twice the
   * per-block maximum. A non-positive maximum means "no bound"; a maximum above half the long range
   * is an unbounded sentinel, so the doubling saturates rather than wrapping negative.
   */
  static boolean fitsDim(long held, long incoming, long perBlockMax) {
    if (perBlockMax <= 0 || perBlockMax > Long.MAX_VALUE / 2) {
      return true;
    }
    return held + incoming <= 2L * perBlockMax;
  }

  private static final String EXTRA_BUDGET_REJECTION =
      "mempool exUnits/reference-script budget exceeded (2x block maximum)";

  /**
   * Add a newly-accepted tx to the store (caller has dedup-checked {@code idHex}); bump version.
   */
  private void putAccepted(String idHex, Tx tx) {
    Tx replaced = accepted.put(idHex, tx); // id-keyed store; insertion order == arrival order
    dropExtra(idHex); // CN19: a replaced entry's extra measure goes before the new one is added
    addExtra(idHex, tx);
    heldIds.add(idHex); // M-HASTX: published AFTER the store — see the heldIds field doc
    contentVersion++;
    if (replaced != null) {
      // Callers dedup-check before storing, so this should not happen; if it ever does the buffer
      // is no longer a prefix of the held set and the next publish must rebuild rather than lie.
      unindexHeld(idHex, replaced); // keep the indices exact even on this defensive path
      indexHeld(idHex, tx);
      publishAppendOnly = false;
      return;
    }
    indexHeld(idHex, tx); // the funnels are the ONLY writers of the held-set indices
    if (publishAppendOnly) {
      appendToPublishBuf(tx);
    }
  }

  // ---- R1 index maintenance (see the field block by admittedAtSlot) ----------------------------

  /** R1/I6: register a newly-held tx with the detector/closure indices. Funnel-only caller. */
  private void indexHeld(String idHex, Tx tx) {
    for (Transaction.Input in : adoptionInputs(tx)) {
      watchedInputRefs.computeIfAbsent(in, k -> new HashSet<>(4)).add(idHex);
    }
    for (TxLevelProjection.TxLevel level : tx.levels()) {
      Transaction.ValidityInterval interval = level.conway().validityInterval();
      // PLT2-1: a declared invalid_hereafter in [2^63, 2^64-1] arrives as a negative long.
      // The signed TreeMap would order it before every real slot and evict a live tx at the
      // next sweep; such a bound never expires on any representable chain, so it is not bucketed.
      if (interval.end().isPresent() && interval.end().getAsLong() >= 0) {
        bump(expiryBuckets, interval.end().getAsLong());
      }
      if (interval.start().isPresent()) {
        bump(startBuckets, interval.start().getAsLong());
      }
    }
    if (isAccountRelevant(tx)) {
      accountRelevantHeld++;
    }
    // PERF-DS-1: index every level id (level 0 is the top-level id for a single-level tx, which
    // survivingHeldOutput resolves via `accepted` first — registering it too keeps put/remove
    // symmetric without changing any lookup outcome).
    for (TxLevelProjection.TxLevel level : tx.levels()) {
      subLevelOwnerById.put(HEX.formatHex(level.txId()), tx);
    }
  }

  /** R1/I6: unregister a dropped/removed tx from the indices. Funnel-only caller. */
  private void unindexHeld(String idHex, Tx tx) {
    for (Transaction.Input in : adoptionInputs(tx)) {
      Set<String> readers = watchedInputRefs.get(in);
      if (readers != null && readers.remove(idHex) && readers.isEmpty()) {
        watchedInputRefs.remove(in);
      }
    }
    for (TxLevelProjection.TxLevel level : tx.levels()) {
      Transaction.ValidityInterval interval = level.conway().validityInterval();
      // PLT2-1: mirrors indexHeld — a negative (unsigned-huge) bound was never bucketed.
      if (interval.end().isPresent() && interval.end().getAsLong() >= 0) {
        drop(expiryBuckets, interval.end().getAsLong());
      }
      if (interval.start().isPresent()) {
        drop(startBuckets, interval.start().getAsLong());
      }
    }
    if (isAccountRelevant(tx)) {
      accountRelevantHeld--;
    }
    // PERF-DS-1: remove only this tx's own registrations (value-guarded, mirroring the
    // putAccepted replaced-entry path, which unindexes the old tx before indexing the new one).
    for (TxLevelProjection.TxLevel level : tx.levels()) {
      subLevelOwnerById.remove(HEX.formatHex(level.txId()), tx);
    }
  }

  /**
   * Spend ∪ reference inputs across all levels of {@code tx}. No input is skipped for being
   * produced by an earlier level of {@code tx} itself: Dijkstra resolves the parent ({@code
   * Dijkstra/Rules/Utxo.hs:388-389}, {@code allInputs ⊆ dom utxo0}) and every sub-transaction
   * ({@code SubUtxo.hs:247}, inputs ∪ refInputs ⊆ {@code dom originalUtxo}) against the UTxO before
   * the whole hierarchy (cardano-ledger {@code a8202cd7f3}), so such an input is missing.
   */
  static Iterable<Transaction.Input> externalReadInputs(Tx tx) {
    List<TxLevelProjection.TxLevel> levels = tx.levels();
    if (levels.size() == 1) {
      return tx.transaction().readInputs();
    }
    LinkedHashSet<Transaction.Input> all = new LinkedHashSet<>();
    for (TxLevelProjection.TxLevel level : levels) {
      for (Transaction.Input in : level.readInputs()) {
        all.add(in);
      }
    }
    return all;
  }

  /**
   * Inputs whose disappearance is {@code BadInputsUTxO}: external (spend ∪ reference) across all
   * levels of {@code tx} ∪ top-level collateral.
   */
  private static Iterable<Transaction.Input> adoptionInputs(Tx tx) {
    Transaction top = tx.transaction();
    Transaction.Collateral collateral = top.collateral();
    if (tx.levels().size() == 1 && (collateral == null || collateral.inputs().isEmpty())) {
      // Fast path: no collateral and a single level, so the read set is the top level's own
      // inputs — and with no reference inputs it IS that list, not a re-deduplicated copy.
      // All callers only iterate (existence checks), so sharing the list is safe.
      return top.referenceInputs().isEmpty() ? top.inputs() : top.readInputs();
    }
    LinkedHashSet<Transaction.Input> all = new LinkedHashSet<>();
    for (Transaction.Input in : externalReadInputs(tx)) {
      all.add(in);
    }
    if (collateral != null) {
      all.addAll(collateral.inputs());
    }
    return all;
  }

  static boolean isAccountRelevant(Tx tx) {
    for (TxLevelProjection.TxLevel level : tx.levels()) {
      // L3: an account_balance_intervals level reads reward-account state a block can change
      // (a withdrawal, a deposit, a payout), so it cannot ride the no-op fast path either; the
      // key scan covers a level whose projection did not carry the read set.
      if (isAccountRelevant(level.conway()) || carriesAccountBalanceIntervals(level.rawBody())) {
        return true;
      }
    }
    return false;
  }

  /**
   * R1: whether {@code incrementalDropReason} judges this tx against live state that is not an
   * input and not a validity interval. That is the withdrawal drain, a declared {@code
   * current_treasury_value} (a presence flag: any 64-bit value, including 2^63 and above, counts),
   * the DRep-delegation check on a withdrawal, and everything {@link
   * LedgerValidator#requireParentStateRules} re-checks (pool registrations, governance proposals,
   * votes, and the certificates a registration rule judges). {@code governance()} over-approximates
   * votes, which only costs an extra full pass. TTL and the validity interval have their own
   * buckets.
   */
  private static boolean isAccountRelevant(Transaction t) {
    return !t.withdrawalEntries().isEmpty()
        || !t.directDeposits().isEmpty()
        || !t.accountReads().isEmpty() // L3: keys 26/27 read an account's balance
        || t.currentTreasuryValuePresent()
        || t.certificates().poolRegistration()
        || !t.governanceProposals().isEmpty()
        || !t.governance().isEmpty()
        || LedgerValidator.readsDRepRegistrations(t)
        || LedgerValidator.readsStakeRegistrations(t)
        || LedgerValidator.readsPoolRegistrations(t)
        || LedgerValidator.readsCommitteeState(t);
  }

  private static void bump(java.util.TreeMap<Long, Integer> buckets, long key) {
    buckets.merge(key, 1, Integer::sum);
  }

  private static void drop(java.util.TreeMap<Long, Integer> buckets, long key) {
    buckets.compute(key, (k, n) -> n == null || n <= 1 ? null : n - 1);
  }

  /**
   * R1: the sole mutators of {@link #admittedAtSlot}, keeping {@link #admittedBuckets} (the TTL min
   * index) exact — including the re-stamp+restore dance in {@link #revalidate(Map)}.
   */
  private void stampAdmitted(String idHex, long slot) {
    Long prior = admittedAtSlot.put(idHex, slot);
    if (prior != null) {
      drop(admittedBuckets, prior);
    }
    bump(admittedBuckets, slot);
  }

  /** Removes the stamp and returns the first-admission slot it held (null when none). */
  private Long unstampAdmitted(String idHex) {
    Long prior = admittedAtSlot.remove(idHex);
    if (prior != null) {
      drop(admittedBuckets, prior);
    }
    return prior;
  }

  private void clearAdmittedStamps() {
    admittedAtSlot.clear();
    admittedBuckets.clear();
  }

  /**
   * PERF-10: stage one appended tx. Never writes below {@code cachedSnapshot.size()}, so no
   * published view can observe it; growing reallocates, leaving older views on the array they were
   * published with.
   */
  private void appendToPublishBuf(Tx tx) {
    if (pendingLen == publishBuf.length) {
      publishBuf = java.util.Arrays.copyOf(publishBuf, Math.max(16, publishBuf.length * 2));
    }
    publishBuf[pendingLen++] = tx;
  }

  /**
   * Remove the tx with this id; bump the version when one was present. Returns the removed Tx.
   * Fires no {@link MempoolCountTrace} itself: the eviction site that called it collects the
   * dropped ids and fires one removal batch (an admit-path eviction reports at the post-eviction
   * size; the legacy commit and a rebuild report after survivors are stored again).
   */
  private Tx removeAccepted(String idHex) {
    heldIds.remove(idHex); // M-HASTX: withdrawn BEFORE the store — see the heldIds field doc
    Tx removed = accepted.remove(idHex); // O(1) keyed removal, was an O(n) list scan+shift
    if (removed != null) {
      dropExtra(idHex);
      unindexHeld(idHex, removed); // keep the closure/expiry indices in step with the set
      contentVersion++;
      publishAppendOnly = false; // the buffer is no longer a prefix — rebuild on the next publish
      if (capacityBackpressure) {
        signalSpace(); // F4: a parked admit may fit now — it re-judges on wake
      }
    }
    return removed;
  }

  /**
   * Clear the whole store; bump the version when it held anything. Fires no {@link
   * MempoolCountTrace} itself: the calling site reports the net change (a rebuild reports the net
   * drop after survivors are restored; the legacy eviction commit fires its evicted batch after the
   * commit).
   */
  private void clearAccepted() {
    if (!accepted.isEmpty()) {
      heldIds.clear(); // M-HASTX: withdrawn BEFORE the store — see the heldIds field doc
      accepted.clear();
      heldExtra.clear();
      heldExMem = 0;
      heldExSteps = 0;
      heldRefScriptBytes = 0;
      // An emptied held set has empty indices — by definition, not by n unindex calls. The
      // admitted stamps are NOT cleared here: they track admittedAtSlot, which survives this
      // (commitEvictionAdmit clears+re-puts the held map while survivors keep their TTL stamps).
      watchedInputRefs.clear();
      expiryBuckets.clear();
      startBuckets.clear();
      subLevelOwnerById.clear(); // PERF-DS-1: an emptied held set has an empty sub-level index
      accountRelevantHeld = 0;
      contentVersion++;
      publishAppendOnly = false;
      if (capacityBackpressure) {
        signalSpace(); // F4: wholesale clear (rebuild/setTip) — waiters re-judge once published
      }
    }
  }

  private void store(Tx tx, byte[] txId) {
    store(tx, txId, false);
  }

  private void store(Tx tx, byte[] txId, boolean localOrigin) {
    int before = accepted.size();
    String idHex = HEX.formatHex(txId);
    putAccepted(idHex, tx);
    drainedAtTip.remove(idHex); // now held again — clear any stale re-admit-buffer entry
    stampAdmitted(idHex, effectiveSlot()); // TTL clock: first-admission slot (#135)
    if (localOrigin) {
      localOriginIds.add(idHex); // LF-7 (#186): diffusible even while relaxed
    }
    bytes += measure(tx);
    bumpChangeVersion(); // release awaitChange() waiters — a new tx is available to diffuse
    // During a rebuild a single summary line replaces per-survivor spam; and under a sustained
    // relayed flood the per-tx line is throttled (a LOCAL submission always logs — LF-7 exists to
    // pin where a SUBMITTED tx went).
    if (TRACE && !rebuilding && (localOrigin || relayedInsertTraces.due())) {
      trace(
          "INSERT txid="
              + shortId(idHex)
              + " origin="
              + (localOrigin ? "local" : "relayed")
              + " shape="
              + shape(tx)
              + " full="
              + (fullValidation && pparams != null)
              + " size "
              + before
              + "→"
              + accepted.size()
              + " bytes="
              + bytes);
    }
  }

  /**
   * LF-7 (#186): whether the tx entered by a local N2C submission (diffusible even while relaxed).
   */
  public synchronized boolean isLocalOrigin(byte[] txId) {
    return localOriginIds.contains(HEX.formatHex(txId));
  }

  /**
   * Piece C: the N2N serve path's <b>lock-free</b> counterpart of {@link #isLocalOrigin(byte[])},
   * reading the {@link #cachedLocalOriginIds} mirror published alongside {@link #cachedSnapshot} —
   * see {@link #serveSnapshot()}. Never takes the monitor, so the anti-spam {@code
   * relaxedLocalOnly} gate ({@code MempoolTxProvider.entriesFrom}) can never queue behind the
   * adopt-path revalidate.
   */
  public boolean isLocalOriginLockFree(byte[] txId) {
    return cachedLocalOriginIds.contains(HEX.formatHex(txId));
  }

  private void trace(String message) {
    tracedLines.incrementAndGet();
    LOG.log(System.Logger.Level.WARNING, "[mempool] " + message);
  }

  /** First 8 hex chars of a tx-id, for concise trace lines. */
  static String shortId(String idHex) {
    return idHex.length() <= 8 ? idHex : idHex.substring(0, 8);
  }

  /**
   * The stored standalone tx's wire arity — {@code "4el"} (Conway {@code [body, wits, is_valid,
   * aux]}) or {@code "3el"} (Dijkstra {@code [body, wits, aux]}, reshaped at admission on a
   * Dijkstra tip) — read from the CBOR array header, so a trace shows whether the Conway→Dijkstra
   * re-wrap fired.
   */
  private static String shape(Tx tx) {
    // R5-S1-008: the field, not the defensive clone — only the header byte is read.
    byte[] s = tx.standalone;
    if (s == null || s.length == 0 || (s[0] & 0xe0) != 0x80) {
      return "n/a";
    }
    return (s[0] & 0x1f) + "el";
  }

  private void setTip(Map<Transaction.Input, UtxoEntry> tipUtxo) {
    invalidateForgeFacts();
    this.validationBase = tipUtxo;
    updateForgeValidationSources();
    // Overlay over the tip rather than copying it — the validator mutates the overlay, the base
    // (possibly an off-heap view) is never written. See setFullValidation.
    this.working = new OverlayUtxoMap(tipUtxo);
    this.validator = newValidator(working, pparams);
    // Individual transactions are validated via applyTransaction which does not use the
    // block-diff recorder, so beginBlock/endBlock are unnecessary for the setTip path.
    int before = this.accepted.size();
    clearAccepted();
    this.localOriginIds.clear();
    this.diffusedIds.clear(); // conservative reset with the held set (tier 2 -> tier 3 only)
    clearAdmittedStamps();
    this.bytes = 0;
    if (TRACE && before > 0) {
      trace("setTip: cleared " + before + " tx(s) for re-validation against the new tip UTxO");
    }
  }

  /**
   * Held-set count changes the admit {@link TxObserver} does not already publish. {@link #NOOP}
   * does nothing. {@code numTxs} and {@code bytes} are the totals after the batch.
   *
   * <p>{@link #removed} is one batch of txs that left the held set: an explicit remove, a
   * revalidate/prune drop, or a capacity or expiry eviction (F5: evictions are locli-visible as
   * {@code Mempool.RemoveTxs}). An eviction followed by an admit still reports — the batch carries
   * the post-eviction size, and the admit observer then reports the post-admit size. {@link
   * #readmitted} is the txs a rollback re-admit actually stored — an addition, not a removal. A
   * rejection is not a removal.
   */
  public interface MempoolCountTrace {
    MempoolCountTrace NOOP = new MempoolCountTrace() {};

    default void removed(List<byte[]> txIds, long numTxs, long bytes) {}

    default void readmitted(List<byte[]> txIds, long numTxs, long bytes) {}
  }
}
