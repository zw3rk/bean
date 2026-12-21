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
import com.zw3rk.bean.cbor.StrictCborReader;
import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.cbor.TxPartGrammar;
import com.zw3rk.bean.cbor.TxPartGrammar.Part;
import com.zw3rk.bean.ledger.conway.api.LedgerIndexingProjection;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * A Conway block's transactions, re-paired from the four parallel body segments ({@code
 * transaction_bodies}, {@code transaction_witness_sets}, {@code auxiliary_data_set}, {@code
 * invalid_transactions}). Each {@link BlockTransaction} keeps the raw component bytes so the
 * standalone transaction (and thus its fee size) can be reconstructed exactly.
 */
public record ConwayBlockBody(List<BlockTransaction> transactions) {

  /**
   * Heap-safe decoded-item ceiling from pinned pre-freeze upstream {@code maxTxsPerEb} at {@code
   * ouroboros-consensus@e013c2003613af1bf675350572fa0b6752ae56ea}.
   */
  static final int MAX_NON_SEGREGATED_TRANSACTIONS = 13_888;

  /**
   * One transaction within a block, with its raw parts and validity flag.
   *
   * <p>{@code decodeFailure} is {@code null} for every transaction the Conway decoder read. It is
   * non-null only for a transaction of a <b>Dijkstra</b> block that the Conway decoder refused and
   * the Dijkstra decoder reads ({@link TxLevelProjection#requireEraDecodes}): a shape this
   * Conway-shaped record cannot hold, kept as raw parts (see {@link #undecodable}). A transaction
   * no era decoder reads is never in this list: it refuses the whole block (see {@link #pair}).
   * Test it through {@link #decoded()}.
   */
  public record BlockTransaction(
      Transaction tx,
      byte[] bodyBytes,
      WitnessSet witnessSet,
      byte[] witnessBytes,
      byte[] auxBytes, // null when the transaction has no auxiliary data
      boolean valid,
      RuntimeException decodeFailure) // null ⇒ the transaction decoded
      implements LedgerIndexingProjection.ProjectableTransaction {

    /**
     * A transaction that decoded — the canonical six-component form every existing caller builds.
     * Delegates with no {@code decodeFailure}, so nothing outside the containment path has to know
     * this component exists.
     */
    public BlockTransaction(
        Transaction tx,
        byte[] bodyBytes,
        WitnessSet witnessSet,
        byte[] witnessBytes,
        byte[] auxBytes,
        boolean valid) {
      this(tx, bodyBytes, witnessSet, witnessBytes, auxBytes, valid, null);
    }

    /**
     * Whether {@link #tx()} and {@link #witnessSet()} are this transaction's real decoded content.
     * When {@code false} they are inert placeholders and only {@link #bodyBytes()}, {@link
     * #witnessBytes()}, {@link #auxBytes()}, {@link #valid()} and the transaction id are
     * trustworthy — see {@link ConwayBlockBody#undecodable}.
     */
    public boolean decoded() {
      return decodeFailure == null;
    }

    /** Adapt this provider-owned decoded value to the supported owner-neutral indexing boundary. */
    @Override
    public LedgerIndexingProjection.IndexingView indexingView() {
      return LedgerIndexingProjection.fromDecodedTransaction(this);
    }

    /**
     * The serialized size both min-fee and {@code maxTxSize} are charged against. The ledger
     * computes it via {@code toCBORForSizeComputation} (Alonzo {@code Tx.hs}):
     *
     * <pre>{@code encodeListLen 3 <> encCBOR body <> encCBOR wits
     *                         <> encodeNullStrictMaybe encCBOR auxData}</pre>
     *
     * — a <b>fixed 3-element</b> {@code [body, wits, aux/null]}. Note this <b>excludes {@code
     * is_valid}</b> (it is not part of the size encoding) and <b>always</b> carries the auxiliary
     * slot, as CBOR {@code null} ({@code 0xf6}) when the transaction has no auxiliary data.
     * Reconstructed byte-exactly from the original component bytes.
     *
     * <p>For a tx without aux the trailing {@code null} byte is exactly the byte we previously
     * (wrongly) spent on {@code is_valid}, so the two forms coincide; for a tx with aux the old
     * form was 1 byte too large (the stray {@code is_valid} byte), which over-charged min-fee by
     * {@code minFeeA} lovelace — a false-reject (regression {@code
     * Regression_min_fee_size_excludes_is_valid}).
     */
    public long size() {
      // O(1): 1-byte array header + verbatim bodies + verbatim witnesses + verbatim aux (or
      // 1-byte null). No CborWriter allocation or copy.
      final long auxLen = auxBytes != null ? auxBytes.length : 1L;
      final long total = 1L + (long) bodyBytes.length + (long) witnessBytes.length + auxLen;
      if (total > Integer.MAX_VALUE) {
        throw new IllegalStateException("CBOR output exceeds maximum array size");
      }
      return (int) total;
    }
  }

  private static final byte[] EMPTY_WITNESS_SET_BYTES =
      new CborWriter().writeMapHeader(0).toByteArray();

  /**
   * Adapt one historical, value-only transaction into the raw block shape used by retained
   * from-genesis indexing.
   *
   * <p>This is a transitional provider-owned bridge for Byron, whose transactions have only inputs
   * and ADA-only outputs. It is deliberately hosted on the existing raw block-body seam, not the
   * supported projection API. The original transaction id remains authoritative because there is no
   * equivalent Conway body encoding from which to recompute it.
   *
   * @throws IllegalArgumentException if an id is not 32 bytes, an input index or lovelace amount is
   *     negative, or an output carries native assets
   */
  public static BlockTransaction valueOnlyHistoricalTransaction(
      byte[] transactionId,
      List<LedgerTransactionProjection.Input> inputs,
      List<LedgerTransactionProjection.Output> outputs) {
    byte[] checkedTransactionId = requireHash32(transactionId, "transactionId");
    Objects.requireNonNull(inputs, "inputs");
    Objects.requireNonNull(outputs, "outputs");

    List<Transaction.Input> rawInputs = new ArrayList<>(inputs.size());
    for (int i = 0; i < inputs.size(); i++) {
      LedgerTransactionProjection.Input input =
          Objects.requireNonNull(inputs.get(i), "inputs[" + i + "]");
      byte[] inputTransactionId = requireHash32(input.txId(), "inputs[" + i + "].txId");
      if (input.index() < 0) {
        throw new IllegalArgumentException("inputs[" + i + "].index must be non-negative");
      }
      rawInputs.add(new Transaction.Input(inputTransactionId, input.index()));
    }

    List<Transaction.Output> rawOutputs = new ArrayList<>(outputs.size());
    for (int i = 0; i < outputs.size(); i++) {
      LedgerTransactionProjection.Output output =
          Objects.requireNonNull(outputs.get(i), "outputs[" + i + "]");
      byte[] address = Objects.requireNonNull(output.address(), "outputs[" + i + "].address");
      LedgerTransactionProjection.Value value =
          Objects.requireNonNull(output.value(), "outputs[" + i + "].value");
      if (value.lovelace() < 0) {
        throw new IllegalArgumentException("outputs[" + i + "].lovelace must be non-negative");
      }
      if (!value.assets().isEmpty()) {
        throw new IllegalArgumentException("outputs[" + i + "] must be ADA-only");
      }
      rawOutputs.add(new Transaction.Output(address, Transaction.Value.ada(value.lovelace())));
    }

    Transaction transaction =
        new Transaction(checkedTransactionId, List.copyOf(rawInputs), List.copyOf(rawOutputs), 0L);
    byte[] bodyBytes = new byte[0];
    byte[] witnessBytes = EMPTY_WITNESS_SET_BYTES.clone();
    WitnessSet witnessSet = ConwayTx.decodeWitnessSet(witnessBytes);
    return new BlockTransaction(transaction, bodyBytes, witnessSet, witnessBytes, null, true);
  }

  private static byte[] requireHash32(byte[] value, String label) {
    byte[] snapshot = Objects.requireNonNull(value, label).clone();
    if (snapshot.length != 32) {
      throw new IllegalArgumentException(label + " must be 32 bytes, got " + snapshot.length);
    }
    return snapshot;
  }

  /**
   * Decode one transaction's body and witness set into a {@link BlockTransaction}. <b>A transaction
   * that fails to decode refuses the whole block</b>: the decoder's exception propagates, whatever
   * its type, exactly as a {@link TxFieldRefused} always did.
   *
   * <p><b>The rule.</b> The Haskell node decodes a block body whole, so one transaction body or
   * witness set its decoder fails fails the block (cardano-ledger {@code a8202cd7f3}, {@code
   * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/BlockBody/Internal.hs:221-230}: {@code (bodies,
   * bodiesAnn) <- withSlice decCBOR}, {@code (wits, witsAnn) <- withSlice decCBOR}; the same at
   * {@code cardano-ledger-conway-1.22.1.0}, {@code :218-227}). The owner ruled on 2026-10-13 that
   * bean does the same for every decode failure (full parity).
   *
   * <p><b>What this replaced.</b> From 2026-09-16 every refusal other than a {@link TxFieldRefused}
   * was <em>contained</em>: the transaction was kept as an inert placeholder, the block adopted and
   * forging vetoed until a refold. That posture answered a wedge on magic-164 (a ranking block at
   * slot 853600 carried a Dijkstra {@code sub_transactions} body the Conway decoder refuses, and
   * the follower retried the same block for ever). It also kept, on bean's chain, any block one of
   * whose transactions no node decodes, which the network refuses. The wedge is answered by the era
   * decoder now (next paragraph), not by keeping what cannot be read.
   *
   * <p><b>A Dijkstra block</b> ({@code dijkstra != null}). The Conway decoder is not that era's
   * decoder, so its refusal alone is not the verdict there: {@link
   * TxLevelProjection#requireEraDecodes} asks the Dijkstra decoder. If it reads the transaction,
   * the entry is kept as raw parts and marked {@code !decoded()} ({@link #undecodable}), carrying
   * the Conway refusal: a {@code sub_transactions} hierarchy the fold sites project level by level,
   * or another Dijkstra novelty they count (the σ census, which keeps forging vetoed). If the
   * Dijkstra decoder refuses it too, the block is refused. A {@link TxFieldRefused} is never
   * re-judged: the bounded field it names has the same bound in both eras.
   *
   * <p>A consequence to keep in mind: a gap in bean's own decoders now stops the follower at the
   * block that shows it, where it used to cost one transaction and the forge.
   *
   * @param decoderVersion the block's decoder version; for a pre-Conway block its era's own version
   *     when the caller knows it (Babbage 7), which the outputs' addresses are read at ({@code
   *     ConwayOutputCodec#outputAddressVersion}), else 9
   * @param dijkstra the era judge of a Dijkstra block, or {@code null} for a block of any earlier
   *     era, whose decoder is the Conway one at {@code preConway}
   */
  private static BlockTransaction pair(
      byte[] bodyBytes,
      byte[] witnessBytes,
      byte[] auxBytes,
      boolean valid,
      boolean preConway,
      int decoderVersion,
      TxLevelProjection dijkstra) {
    // Below PV 9 an empty redeemer list is legal. Conway (PV 9–11) requires a present container
    // to be non-empty and still accepts the list form. Only the segregated Conway/pre-Conway body
    // reaches here with a boolean era flag; the Dijkstra non-segregated body has its own major-
    // aware overload below (WS51 L1) since a fixed major, unlike this pre/post-Conway split, was
    // wrong there — a non-segregated body only ever exists on a Dijkstra tip.
    // A pre-Conway body is read at the block's own version (its rules change only at 12, and its
    // outputs' addresses follow the era); a Conway-shaped one at 9, as before.
    return pairAtMajor(
        bodyBytes,
        witnessBytes,
        auxBytes,
        valid,
        preConway ? 8 : 9,
        preConway ? decoderVersion : CONWAY_DECODER_VERSION,
        dijkstra);
  }

  /**
   * issue#1 (review N4): the block path's own decoder of a pre-Conway transaction — {@link #pair}
   * with {@code preConway} (protocol major 8: the union decoder bean folds every Shelley…Babbage
   * block with, which refuses Conway's certificates 7..18 and reads the pre-Conway value domain) —
   * over one transaction's body and witness set. Used by {@code Mempool.admitFromEra} as the
   * source-era decode upstream runs before {@code matchTx}.
   *
   * @param eraDecoderVersion the source era's decoder version ({@code eraProtVerLow}), which its
   *     outputs' addresses are read at as on the block path
   * @throws RuntimeException when the block path would refuse the transaction
   */
  static void requireHistoricalTxDecodes(
      byte[] bodyBytes, byte[] witnessBytes, int eraDecoderVersion) {
    try {
      pairAtMajor(bodyBytes, witnessBytes, null, true, 8, eraDecoderVersion, null);
    } catch (StackOverflowError deep) {
      throw decodeOverflowed(deep);
    }
  }

  /**
   * As {@link #pair(byte[], byte[], byte[], boolean, boolean, TxLevelProjection)}, but decoding the
   * witness set at an explicit {@code protocolMajor} rather than deriving it from a pre/post-Conway
   * split — for {@link #decodeNonSegregated(byte[], int)} (WS51 L1): a non-segregated {@code
   * block_body} only exists on a Dijkstra tip, which is enacted major 12 by era regardless of what
   * a caller might otherwise seed (upstream pins each era's range, {@code
   * Cardano/Ledger/Internal/Definition/Era.hs}: {@code ProtVerLow DijkstraEra = 12 = ProtVerHigh}),
   * so the PV 12 list-redeemer refusal must apply here too. {@link ConwayTx#decodeBody} is never
   * pre-Conway on this path.
   */
  private static BlockTransaction pairAtMajor(
      byte[] bodyBytes,
      byte[] witnessBytes,
      byte[] auxBytes,
      boolean valid,
      int protocolMajor,
      TxLevelProjection dijkstra) {
    return pairAtMajor(
        bodyBytes,
        witnessBytes,
        auxBytes,
        valid,
        protocolMajor,
        com.zw3rk.bean.cbor.TxEnvelope.decoderVersionFor(protocolMajor),
        dijkstra);
  }

  /** As above, the body read at an explicit {@code bodyDecoderVersion} (see {@link #pair}). */
  private static BlockTransaction pairAtMajor(
      byte[] bodyBytes,
      byte[] witnessBytes,
      byte[] auxBytes,
      boolean valid,
      int protocolMajor,
      int bodyDecoderVersion,
      TxLevelProjection dijkstra) {
    try {
      Transaction tx =
          ConwayTx.decodeBody(
              bodyBytes, protocolMajor < 9, ConwayTx.BodyLevel.TOP_LEVEL, bodyDecoderVersion);
      WitnessSet witnessSet = ConwayTx.decodeWitnessSet(witnessBytes, protocolMajor);
      if (dijkstra != null && dijkstra.claimsRawParts(bodyBytes, witnessBytes)) {
        // M2: the Conway reader decoded a body whose only Dijkstra novelty it silently drops (a
        // script guard in key 14). The Dijkstra judge owns it: same raw-parts form as a refusal.
        RuntimeException dropped =
            new IllegalStateException(
                "a Dijkstra block transaction the Conway reader decodes but drops a field of");
        dijkstra.requireEraDecodes(bodyBytes, witnessBytes, dropped);
        return undecodable(bodyBytes, witnessBytes, auxBytes, valid, dropped);
      }
      return new BlockTransaction(tx, bodyBytes, witnessSet, witnessBytes, auxBytes, valid);
    } catch (RuntimeException refused) {
      if (dijkstra == null || refused instanceof TxFieldRefused) {
        // The era's decoder refused the transaction, or a field outside the size or range its
        // Haskell type admits in every era (DecCBOR.hs:547-553): the block is refused.
        throw refused;
      }
      // A Dijkstra block: the Dijkstra decoder decides. It throws, and the block is refused, when
      // it cannot read the transaction either.
      dijkstra.requireEraDecodes(bodyBytes, witnessBytes, refused);
      return undecodable(bodyBytes, witnessBytes, auxBytes, valid, refused);
    }
  }

  /**
   * The raw-parts form of a Dijkstra-block transaction the Conway decoder refused and the Dijkstra
   * decoder reads (see {@link #pair}): every <b>raw</b> part verbatim (so {@link
   * BlockTransaction#size()} and any re-serialisation stay byte-exact, and the fold sites can
   * project the real bytes), the Conway refusal retained, and <b>inert placeholders</b> where the
   * decoded value would be.
   *
   * <p><b>Why a placeholder and not {@code null}.</b> {@code tx()} is dereferenced at ~25 call
   * sites across the fold, the validators and the sinks. A null there converts a wedge — bad but
   * recoverable — into a NullPointerException storm, which is worse. Every one of those consumers
   * is audited and skips a {@code !decoded()} entry explicitly; the placeholder is the second line
   * of defence, so a consumer added later that forgets the check contributes <em>nothing</em>
   * rather than crashing. It cannot be mistaken for a real transaction: {@link
   * BlockTransaction#decoded()} is the authoritative test, and this value spends nothing, creates
   * nothing, pays no fee and carries no certificates, withdrawals or governance.
   *
   * <p>The one field that <b>is</b> exact is the transaction id: it is Blake2b-256 of the verbatim
   * body bytes ({@link ConwayTx#txId}) and needs no decode, which is the same id Dijkstra computes.
   * That keeps identity-only consumers — mempool pruning, log lines — correct rather than degraded.
   */
  static BlockTransaction undecodable(
      byte[] bodyBytes,
      byte[] witnessBytes,
      byte[] auxBytes,
      boolean valid,
      RuntimeException refused) {
    Transaction placeholder = new Transaction(ConwayTx.txId(bodyBytes), List.of(), List.of(), 0L);
    return new BlockTransaction(
        placeholder,
        bodyBytes,
        ConwayTx.decodeWitnessSet(EMPTY_WITNESS_SET_BYTES),
        witnessBytes,
        auxBytes,
        valid,
        refused);
  }

  /** Decode the four body segments into paired, validity-tagged transactions. */
  public static ConwayBlockBody decode(List<byte[]> segments) {
    return decode(segments, false);
  }

  /**
   * Decode the segregated-witness body segments, {@code preConway} selecting the value domain (see
   * {@link ConwayTx#decodeBody(byte[], boolean)}). The earlier segwit eras differ from Conway in
   * two structural ways this handles: <b>Shelley/Allegra/Mary have only THREE segments</b> (no
   * {@code invalid_transactions} — no phase-2, every tx is valid), Alonzo/Babbage/Conway have four;
   * and pre-Conway tx bodies carry shapes Conway's strict decoder rejects (0-quantity assets,
   * duplicate set inputs, the {@code update} field), which {@code preConway=true} accepts. The
   * witness-set and auxiliary-data decoders are era-stable (proven across all six segwit eras), so
   * they are reused verbatim. This is the all-era block-body decode a from-genesis fold uses and
   * the node's replay shares — one decoder set.
   */
  public static ConwayBlockBody decode(List<byte[]> segments, boolean preConway) {
    return decode(segments, preConway, CONWAY_DECODER_VERSION);
  }

  /**
   * The decoder version a Conway block is decoded at ({@code eraProtVerLow @ConwayEra} = 9, {@code
   * Internal/Definition/Era.hs:132}). Every era before Dijkstra frames the {@code RecD} records the
   * same way ({@link TxPartGrammar}), so Shelley to Babbage bodies are split at this version too.
   */
  public static final int CONWAY_DECODER_VERSION = 9;

  /**
   * As {@link #decode(List, boolean)}, the transaction parts split where the node's decoder at
   * {@code decoderVersion} ends them (WS75, D-ENV-RECD-QUIRK): {@link #CONWAY_DECODER_VERSION} for
   * a Shelley-to-Conway block, 12 for a segregated Dijkstra ranking block. A structural split put a
   * part holding a header-first record ({@code 9f ff f1 … fk}, valid below 12) in the wrong place.
   * The parts stay verbatim (transaction id, sizes, hashes); each is decoded through {@link
   * TxPartGrammar#normalize}.
   *
   * <p>{@code decoderVersion} frames the parts. The typed field rules ({@code pair}) read at major
   * 8 or 9, so the hard-fork bound there is the Conway one (12). One rule reads it too: a
   * pre-Conway block passed at its era's own version (Babbage 7, {@code
   * TxPartGrammar.decoderVersionOfBlockArm}) has its outputs' addresses judged at that version
   * ({@code ConwayOutputCodec#outputAddressVersion}); at {@link #CONWAY_DECODER_VERSION} its era is
   * not known and they keep the lenient reading. That is not a divergence at the Leios pin: a
   * segregated Dijkstra ranking block is not a block shape the pin decodes ({@code block = [header,
   * block_body]}, {@code dijkstra.cddl:3, :109-113}); a Dijkstra block body goes through {@link
   * #decodeNonSegregated(byte[], int)}, which passes its major.
   */
  public static ConwayBlockBody decode(
      List<byte[]> segments, boolean preConway, int decoderVersion) {
    return decode(segments, preConway, decoderVersion, TxLevelProjection.active());
  }

  /**
   * As {@link #decode(List, boolean, int)}, under an explicit Dijkstra era judge instead of the
   * process's armed one. {@code dijkstra} is consulted only for a Dijkstra block ({@code
   * decoderVersion} 12 or later), and only for a transaction the Conway decoder refused (see {@link
   * #pair}); a block of an earlier era is judged by the Conway decoder alone.
   */
  public static ConwayBlockBody decode(
      List<byte[]> segments, boolean preConway, int decoderVersion, TxLevelProjection dijkstra) {
    try {
      return decodeUnguarded(segments, preConway, decoderVersion, dijkstra);
    } catch (StackOverflowError deep) {
      throw decodeOverflowed(deep);
    }
  }

  /**
   * DEEP-STACK: blocks whose decode overflowed the thread stack. Read by {@link
   * #decodeStackOverflows()}.
   */
  private static final java.util.concurrent.atomic.AtomicLong DECODE_STACK_OVERFLOWS =
      new java.util.concurrent.atomic.AtomicLong();

  private static final System.Logger LOG = System.getLogger(ConwayBlockBody.class.getName());

  /** DEEP-STACK: how many block bodies were refused because their decode overflowed the stack. */
  public static long decodeStackOverflows() {
    return DECODE_STACK_OVERFLOWS.get();
  }

  /**
   * DEEP-STACK: a block body's decode overflowed the thread stack. The decode is a pure function of
   * the body's bytes, so the overflow is that block's: it is refused as undecodable, the way every
   * caller already refuses a body that fails to decode (the ledger gate's undecodable branch, the
   * reorg's rejected branch block), instead of the {@link StackOverflowError} reaching a node-wide
   * thread and halting the node. The decode walks are iterative (CBOR-DEPTH), so no upstream-valid
   * block should reach this: it is logged at ERROR, as a bean defect to report, on the first
   * overflow and then once per power of two.
   */
  private static RuntimeException decodeOverflowed(StackOverflowError deep) {
    long n = DECODE_STACK_OVERFLOWS.incrementAndGet();
    try {
      if ((n & (n - 1)) == 0) {
        StackTraceElement[] frames = deep.getStackTrace();
        LOG.log(
            System.Logger.Level.ERROR,
            "[block-decode] DEEP-STACK: a block body overflowed the thread stack while it was"
                + " decoded (at "
                + (frames.length > 0 ? frames[0] : "an unknown frame")
                + "); refused as undecodable, the node goes on. Total so far: "
                + n
                + ". This is a bean defect: report this line with the block.",
            n == 1 ? deep : null);
      }
    } catch (Throwable logFailed) {
      // The refusal below stands even when the log line cannot be written.
    }
    return new CborException(
        "block body nesting overflowed the decoder's stack (StackOverflowError)", deep);
  }

  private static ConwayBlockBody decodeUnguarded(
      List<byte[]> segments, boolean preConway, int decoderVersion, TxLevelProjection dijkstra) {
    Objects.requireNonNull(dijkstra, "dijkstra");
    TxLevelProjection eraJudge = decoderVersion >= DIJKSTRA_DECODER_VERSION ? dijkstra : null;
    // D-BVEC: the three cross-segment invariants, unconditionally. This used to run only behind the
    // default-off `cardano.bean.strict-wire.enforce` gate, so bean padded a short witness vector
    // with an EMPTY witness set, truncated a long one, and never looked at an auxiliary-data or
    // invalid-transaction index past the last body. A slot leader could therefore ship 1 body and 3
    // witness sets — block_body_hash matches, because he chose the segments — and bean would adopt
    // a block cardano-node fails at deserialization; in the other direction a transaction reached
    // the fold unwitnessed.
    //
    // It is not a posture question: no valid block can violate these. The node's own body decoder
    // fails all three (cardano-ledger a8202cd7f3,
    // eras/alonzo/impl/src/Cardano/Ledger/Alonzo/BlockBody/Internal.hs:220-244 — `unless
    // (bodiesLength == witsLength)`, `unless (all inRange isValIdxs)`, and auxDataSeqDecoder's
    // "Some Auxiliarydata index is not in the range"), and Shelley's carries the b == w guard and
    // the auxiliary-index range already (Shelley/BlockBody/Internal.hs:232-238, 259-271), so they
    // bind on every segwit era this decoder serves. StrictBlockVectorCheck IS that rule, quoted and
    // source-verified; it stays the single implementation and is simply no longer optional.
    StrictBlockVectorCheck.inspect(segments, decoderVersion);

    List<byte[]> bodies = TxPartGrammar.items(segments.get(0), Part.BODY, decoderVersion);
    List<byte[]> witnessBytes =
        TxPartGrammar.items(segments.get(1), Part.WITNESS_SET, decoderVersion);
    Map<Integer, byte[]> auxByIndex =
        segments.size() > 2
            ? TxPartGrammar.auxiliaryDataSet(segments.get(2), decoderVersion)
            : Map.of();
    Set<Integer> invalid =
        segments.size() > 3 ? ConwayTx.decodeInvalidTransactions(segments.get(3)) : Set.of();

    List<BlockTransaction> transactions = new ArrayList<>(bodies.size());
    for (int i = 0; i < bodies.size(); i++) {
      // The witness vector is indexed directly: b == w is now an invariant, so there is no missing
      // tail to substitute for. The old `i < witnessBytes.size() ? … : EMPTY_WITNESS_SET_BYTES`
      // fallback WAS the padding D-BVEC describes.
      byte[] rawWitness = witnessBytes.get(i);
      // A transaction no era decoder reads refuses the block here (see #pair). A Dijkstra shape
      // the Conway decoder cannot hold keeps its POSITION: invalid_transactions is a set of
      // block-relative indices, so an entry dropped from this list would slide every later
      // transaction's validity flag onto the wrong transaction.
      transactions.add(
          pair(
              bodies.get(i),
              rawWitness,
              auxByIndex.get(i),
              !invalid.contains(i),
              preConway,
              decoderVersion,
              eraJudge));
    }
    return new ConwayBlockBody(transactions);
  }

  /** The decoder version of a Dijkstra block ({@code eraProtVerLow @DijkstraEra} = 12). */
  private static final int DIJKSTRA_DECODER_VERSION = TxPartGrammar.RECORD_FIELDS_INSIDE_VERSION;

  /** CBOR {@code null} ({@code 0xf6}) — a {@code StrictMaybe} that is absent. */
  private static final byte CBOR_NULL = (byte) 0xF6;

  /**
   * The {@code block_body} arity of {@code prototype-2026w35} — the generation deployed on
   * magic-164 today: {@code [invalid_transactions/nil, [* transaction], leios_certificate/nil,
   * peras_certificate/nil]}.
   */
  static final int W35_BODY_FIELDS = 4;

  /**
   * The {@code block_body} arity of {@code prototype-2026w36}: {@code [[* block_transaction],
   * leios_certificate/nil, peras_certificate/nil]} — {@code invalid_transactions} is gone, its
   * information having moved onto each transaction.
   */
  static final int W36_BODY_FIELDS = 3;

  /** w35 {@code transaction = [transaction_body, transaction_witness_set, auxiliary_data/nil]}. */
  static final int W35_TRANSACTION_FIELDS = 3;

  /**
   * w36 {@code block_transaction = [transaction_body, transaction_witness_set, auxiliary_data/nil,
   * bool]} — the trailing {@code bool} is the producer-set {@code is_valid}.
   */
  static final int W36_TRANSACTION_FIELDS = 4;

  /** CBOR tag 258, the ledger's set tag — optional around a {@code nonempty_set}. */
  private static final int SET_TAG = 258;

  /**
   * Decode a Dijkstra-era <b>non-segregated</b> {@code block_body} (CIP-176) into the same
   * validity-tagged transactions this record models. Unlike the Alonzo→Conway segregated form (four
   * parallel witness arrays), a non-segregated body keeps each transaction's parts together — and
   * the two Leios prototype generations spell that differently:
   *
   * <pre>
   *   w35  block_body  = [ invalid_transactions/nil, [* transaction], leios_certificate/nil,
   *                        peras_certificate/nil ]
   *        transaction = [ transaction_body, transaction_witness_set, auxiliary_data/nil ]
   *
   *   w36  block_body        = [ [* block_transaction], leios_certificate/nil,
   *                              peras_certificate/nil ]
   *        block_transaction = [ transaction_body, transaction_witness_set, auxiliary_data/nil,
   *                              bool ]
   * </pre>
   *
   * <p>(cardano-ledger {@code 1587f21a7d1306dc590c2749a5c66232ef66aad0}, {@code
   * eras/dijkstra/impl/cddl/data/dijkstra.cddl:3-9,109-113} for w36.)
   *
   * <p><b>The generation is read off the wire, not off a flag.</b> Body arity 4 is unambiguously
   * w35 and arity 3 unambiguously w36, so this decoder branches on the arity it actually reads and
   * on nothing else — which makes it correct on either network without configuration, and correct
   * across a respin even if the node's configured generation were wrong.
   *
   * <p><b>Every arity is asserted.</b> The two grammars overlap enough to be read into each other
   * by accident: an earlier revision consumed a w36 transaction's trailing {@code is_valid} as one
   * more anonymous item and threw it away, so with no {@code invalid_transactions} set left to
   * consult every transaction came out valid — and a phase-2-invalid transaction would have spent
   * its inputs where the network spent its collateral. That is a fork nothing announces. So a body
   * whose arity is neither 3 nor 4, a w35 body carrying 4-element transactions, and a w36 body
   * carrying 3-element ones are all refusals naming what was expected and what arrived.
   *
   * <p>The two trailing certificate slots carry no transactions, but they ARE decoded, as the
   * Haskell decoder decodes them: a malformed certificate refuses the body ({@link
   * DijkstraCertificateSlots}). Their content is bound by the header's {@code block_body_hash} and
   * is read by certificate observers from the raw body, not kept here.
   */
  public static ConwayBlockBody decodeNonSegregated(byte[] blockBody) {
    // Preserves this overload's historical behaviour byte-for-byte for every existing caller and
    // test. Production live-follow callers use the explicit-major overload below (WS51 L1).
    return decodeNonSegregated(blockBody, 9);
  }

  /**
   * As {@link #decodeNonSegregated(byte[])}, decoding each transaction's witness set at {@code
   * protocolMajor} instead of a fixed major 9 (WS51 L1). A non-segregated body only exists on a
   * Dijkstra tip — enacted major 12 by era — so the PV 12 list-redeemer refusal must apply on this
   * follow path too; {@code consensus.runtime.ConwayShapedBody} wires the pin.
   */
  public static ConwayBlockBody decodeNonSegregated(byte[] blockBody, int protocolMajor) {
    return decodeNonSegregated(blockBody, protocolMajor, TxLevelProjection.active());
  }

  /**
   * As {@link #decodeNonSegregated(byte[], int)}, under an explicit Dijkstra era judge instead of
   * the process's armed one. A non-segregated body is always a Dijkstra block, so {@code dijkstra}
   * judges every transaction the Conway decoder refuses (see {@link #pair}).
   */
  public static ConwayBlockBody decodeNonSegregated(
      byte[] blockBody, int protocolMajor, TxLevelProjection dijkstra) {
    return decodeNonSegregated(blockBody, protocolMajor, dijkstra, true);
  }

  /**
   * As {@link #decodeNonSegregated(byte[], int, TxLevelProjection)}, with {@code allowLegacyW35}
   * choosing whether bean's retired 4-field prototype-2026w35 {@code block_body} is read. The block
   * path passes {@code false}: upstream's Dijkstra body is exactly {@code [txs, leios_cert?,
   * peras_cert?]} (cardano-ledger {@code 9df9f98c}, {@code Dijkstra/BlockBody/Internal.hs:184-208}),
   * so a 4-field body is refused there. Offline tools and captures keep the legacy reader.
   */
  public static ConwayBlockBody decodeNonSegregated(
      byte[] blockBody, int protocolMajor, TxLevelProjection dijkstra, boolean allowLegacyW35) {
    try {
      return decodeNonSegregatedUnguarded(blockBody, protocolMajor, dijkstra, allowLegacyW35);
    } catch (StackOverflowError deep) {
      throw decodeOverflowed(deep); // DEEP-STACK, as decode(List, boolean, int, TxLevelProjection)
    }
  }

  private static ConwayBlockBody decodeNonSegregatedUnguarded(
      byte[] blockBody, int protocolMajor, TxLevelProjection dijkstra, boolean allowLegacyW35) {
    Objects.requireNonNull(dijkstra, "dijkstra");
    CborReader r = new CborReader(MemorySegment.ofArray(blockBody));
    long fields = r.readArrayHeader();
    // CON3-1: an indefinite outer array (0x9F ... 0xFF) carries no arity, and the two grammars
    // differ ONLY in their arity — so the arity is recovered by counting, not guessed: split the
    // items, require 3 (w36) or 4 (w35) plus the closing break, and decode the definite
    // re-framing below (verbatim splices, never a re-encode of a part). Upstream's
    // decodeRecordNamed and FetchedBlockVerifier accept this form, and the header's
    // block_body_hash has already pinned these exact bytes.
    if (fields < 0) {
      r = new CborReader(MemorySegment.ofArray(definiteOuter(r)));
      fields = r.readArrayHeader();
    }
    if (fields != W35_BODY_FIELDS && fields != W36_BODY_FIELDS) {
      throw new IllegalStateException(
          "Dijkstra block_body must be a definite "
              + W36_BODY_FIELDS
              + "-element (prototype-2026w36) or "
              + W35_BODY_FIELDS
              + "-element (prototype-2026w35) array, got "
              + (fields < 0 ? "an indefinite-length array" : fields + " elements"));
    }
    boolean w36 = fields == W36_BODY_FIELDS;
    if (!w36 && !allowLegacyW35) {
      throw new IllegalStateException(
          "Dijkstra block_body must have exactly "
              + W36_BODY_FIELDS
              + " fields [txs, leios_cert?, peras_cert?]; the retired "
              + W35_BODY_FIELDS
              + "-field prototype-2026w35 body is refused on the block path");
    }
    int transactionFields = w36 ? W36_TRANSACTION_FIELDS : W35_TRANSACTION_FIELDS;

    // w35 carries validity out of band, in a leading set of block-relative transaction indices;
    // w36 carries it per transaction and has no such field.
    Set<Long> invalid = Set.of();
    if (!w36) {
      byte[] invalidRaw = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
      invalid = isNull(invalidRaw) ? Set.of() : decodeInvalidTransactionIndices(invalidRaw);
    }

    // The transactions element — and each transaction — may be a CBOR indefinite-length array
    // (0x9F … 0xFF), in which case readArrayHeader returns -1. The empty HF-boundary block (#184)
    // used a definite `[]` (fine), but a POPULATED live Dijkstra block uses the indefinite form,
    // which made `new ArrayList<>(-1)` throw `Illegal Capacity: -1` and the count-bounded loop skip
    // every tx — wedging the follow at slot 571184 / block 28356. Drive both loops off
    // tryReadBreak()
    // when the length is indefinite.
    long txCount = r.readArrayHeader(); // [*transaction]; -1 ⇒ indefinite-length
    boolean txIndefinite = txCount < 0;
    if (!txIndefinite && txCount > MAX_NON_SEGREGATED_TRANSACTIONS) {
      throw new IllegalStateException(
          "Dijkstra transaction count "
              + txCount
              + " exceeds the decoded-item limit "
              + MAX_NON_SEGREGATED_TRANSACTIONS);
    }
    if (!txIndefinite && txCount > blockBody.length / 3L) {
      // Even the smallest shape this loop can consume needs three bytes: a transaction array head,
      // one body item, and one witness item. Reject an impossible declared count before narrowing
      // it to int or using it as an ArrayList capacity.
      throw new IllegalStateException(
          "Dijkstra transaction count "
              + txCount
              + " exceeds the encoded block-body limit "
              + (blockBody.length / 3L));
    }
    List<BlockTransaction> transactions = new ArrayList<>(txIndefinite ? 8 : (int) txCount);
    for (int i = 0; txIndefinite ? !r.tryReadBreak() : i < txCount; i++) {
      if (i >= MAX_NON_SEGREGATED_TRANSACTIONS) {
        throw new IllegalStateException(
            "Dijkstra transaction count exceeds the decoded-item limit "
                + MAX_NON_SEGREGATED_TRANSACTIONS);
      }
      long parts = r.readArrayHeader(); // -1 ⇒ indefinite
      boolean partsIndefinite = parts < 0;
      if (!partsIndefinite && parts != transactionFields) {
        throw new IllegalStateException(
            "Dijkstra "
                + (w36 ? "block_transaction" : "transaction")
                + " at index "
                + i
                + " must have "
                + transactionFields
                + " elements under prototype-2026"
                + (w36 ? "w36" : "w35")
                + " (the "
                + fields
                + "-element block_body's grammar), got "
                + parts);
      }
      // WS75: each part ends where the Dijkstra decoder (version 12) ends it, which refuses a
      // record framed header-first (`9f ff f1 … fk`) — TxPartGrammar.
      byte[] bodyBytes = TxPartGrammar.readPart(r, Part.BODY, DIJKSTRA_DECODER_VERSION);
      byte[] witnessBytes = TxPartGrammar.readPart(r, Part.WITNESS_SET, DIJKSTRA_DECODER_VERSION);
      byte[] auxBytes = null;
      if (r.peekMajorType() == 7) {
        byte[] auxItem = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
        auxBytes = isNull(auxItem) ? null : auxItem;
      } else {
        auxBytes = TxPartGrammar.readPart(r, Part.AUXILIARY_DATA, DIJKSTRA_DECODER_VERSION);
      }
      boolean valid;
      if (w36) {
        // block_transaction's fourth element IS the validity. Never read it as an anonymous
        // trailing item: discarding it is the silent UTxO fork described in the method doc.
        valid = r.readBool();
      } else {
        valid = !invalid.contains((long) i);
      }
      if (partsIndefinite && !r.tryReadBreak()) {
        throw new IllegalStateException(
            "Dijkstra "
                + (w36 ? "block_transaction" : "transaction")
                + " at index "
                + i
                + " carries more than the "
                + transactionFields
                + " elements prototype-2026"
                + (w36 ? "w36" : "w35")
                + " defines");
      }
      // A transaction the Dijkstra decoder cannot read refuses the block here (see #pair). One it
      // reads and the Conway decoder does not keeps its POSITION, which w35 needs (its
      // invalid_transactions indices are block-relative) and w36 callers that index transactions by
      // block position need just as much.
      transactions.add(
          pairAtMajor(bodyBytes, witnessBytes, auxBytes, valid, protocolMajor, dijkstra));
    }
    requireInvalidIndicesInRange(invalid, transactions.size());
    // Both certificate slots are decoded, not skipped: a block the Haskell decoder cannot decode is
    // refused as a block, whatever it carries (see DijkstraCertificateSlots).
    DijkstraCertificateSlots.readLeios(r);
    DijkstraCertificateSlots.readPeras(r);
    return new ConwayBlockBody(transactions);
  }

  /**
   * One W42 closure entry, which is a {@code block_transaction}: {@code [transaction_body,
   * transaction_witness_set, auxiliary_data / nil, bool]}. A definite header must be 4. An
   * indefinite array must carry those four items and then the break. A bare body, a 3-element
   * mempool transaction, and a legacy 4-element mempool form (the flag before the auxiliary data)
   * are refused. The component bytes stay verbatim; {@link #pairAtMajor} types them at protocol
   * major 12.
   *
   * <p>ouroboros-consensus {@code 840e789b} {@code deserializeTxForLeios} / {@code
   * decodeDijkstraTopTxInBlock} ({@code LeiosDemoTypes.hs:1239-1246}). Below W42 the closure is
   * still a mempool envelope and is not read here.
   */
  public static BlockTransaction decodeBlockTransaction(
      byte[] encoded, TxLevelProjection dijkstra) {
    Objects.requireNonNull(dijkstra, "dijkstra");
    try {
      TxEnvelope.Parts parts = openBlockTransaction(encoded);
      return pairAtMajor(
          parts.body(), parts.witnessSet(), parts.auxiliaryData(), parts.valid(), 12, dijkstra);
    } catch (StackOverflowError deep) {
      throw decodeOverflowed(deep); // DEEP-STACK: an Endorser Block closure entry, as a body
    }
  }

  /**
   * Split one W42 closure entry — a {@code block_transaction}: {@code [transaction_body,
   * transaction_witness_set, auxiliary_data / nil, is_valid]} — into its verbatim parts, without
   * typing them (see the {@link #decodeBlockTransaction(byte[], TxLevelProjection) decoder} for the
   * shape rules). A Dijkstra closure entry needs only the parts (it decodes the levels itself), so
   * opening them here skips the discarded Conway body/witness decode.
   */
  public static TxEnvelope.Parts openBlockTransaction(byte[] encoded) {
    Objects.requireNonNull(encoded, "encoded");
    if (encoded.length == 0 || (encoded[0] & 0xE0) != 0x80) {
      throw new IllegalStateException(
          "W42 block_transaction must be a 4-element array"
              + " [body, witness_set, auxiliary_data/nil, is_valid]");
    }
    CborReader r = new CborReader(MemorySegment.ofArray(encoded));
    long parts = r.readArrayHeader();
    boolean indefinite = parts < 0;
    if (!indefinite && parts != W36_TRANSACTION_FIELDS) {
      throw new IllegalStateException(
          "W42 block_transaction must have " + W36_TRANSACTION_FIELDS + " elements, got " + parts);
    }
    byte[] bodyBytes = TxPartGrammar.readPart(r, Part.BODY, DIJKSTRA_DECODER_VERSION);
    byte[] witnessBytes = TxPartGrammar.readPart(r, Part.WITNESS_SET, DIJKSTRA_DECODER_VERSION);
    byte[] auxBytes = null;
    if (r.peekMajorType() == 7) {
      int simple = encoded[(int) r.position()] & 0xFF;
      // CBOR_NULL is a signed byte (0xF6). Compare it unsigned, or nil never matches.
      if (simple != (CBOR_NULL & 0xFF)) {
        throw new IllegalStateException(
            "W42 block_transaction auxiliary_data must be auxiliary data or nil");
      }
      r.readNull();
    } else {
      auxBytes = TxPartGrammar.readPart(r, Part.AUXILIARY_DATA, DIJKSTRA_DECODER_VERSION);
    }
    if (!r.atBool()) {
      throw new IllegalStateException("W42 block_transaction must end with is_valid");
    }
    boolean valid = r.readBool();
    if (indefinite && !r.tryReadBreak()) {
      throw new IllegalStateException(
          "W42 block_transaction carries more than " + W36_TRANSACTION_FIELDS + " elements");
    }
    if (r.hasRemaining()) {
      throw new IllegalStateException("trailing bytes after W42 block_transaction");
    }
    return new TxEnvelope.Parts(
        bodyBytes, witnessBytes, auxBytes, true, valid, indefinite ? -1 : parts);
  }

  /**
   * Whether {@code encoded} is a well-formed {@code block_transaction} (or 3-element mempool
   * envelope) whose parts the Dijkstra decoder accepts — the same header and grammar checks as
   * {@link #openBlockTransaction(byte[])} but without allocating the body/witness/auxiliary slices.
   * Returns the {@code is_valid} flag (a flagless 3-element envelope reads as valid). Malformed
   * input throws exactly as opening it would; only the slice allocation is skipped.
   */
  public static boolean blockTransactionIsValid(byte[] encoded) {
    Objects.requireNonNull(encoded, "encoded");
    if (encoded.length == 0 || (encoded[0] & 0xE0) != 0x80) {
      throw new IllegalStateException(
          "W42 block_transaction must be a 4-element array"
              + " [body, witness_set, auxiliary_data/nil, is_valid]");
    }
    CborReader r = new CborReader(MemorySegment.ofArray(encoded));
    long parts = r.readArrayHeader();
    boolean indefinite = parts < 0;
    if (!indefinite && parts != 3 && parts != W36_TRANSACTION_FIELDS) {
      throw new IllegalStateException(
          "W42 block_transaction must have 3 or "
              + W36_TRANSACTION_FIELDS
              + " elements, got "
              + parts);
    }
    TxPartGrammar.read(r, Part.BODY, DIJKSTRA_DECODER_VERSION);
    TxPartGrammar.read(r, Part.WITNESS_SET, DIJKSTRA_DECODER_VERSION);
    if (r.peekMajorType() == 7) {
      int simple = encoded[(int) r.position()] & 0xFF;
      // CBOR_NULL is a signed byte (0xF6). Compare it unsigned, or nil never matches.
      if (simple != (CBOR_NULL & 0xFF)) {
        throw new IllegalStateException(
            "W42 block_transaction auxiliary_data must be auxiliary data or nil");
      }
      r.readNull();
    } else {
      TxPartGrammar.read(r, Part.AUXILIARY_DATA, DIJKSTRA_DECODER_VERSION);
    }
    // The flag position depends on the shape: a 3-element envelope has no flag (reads valid),
    // a 4-element one ends with the bool, and an indefinite one ends with whichever it carries.
    boolean valid = true;
    if (indefinite) {
      if (r.atBool()) {
        valid = r.readBool();
        if (!r.tryReadBreak()) {
          throw new IllegalStateException(
              "W42 block_transaction carries more than " + W36_TRANSACTION_FIELDS + " elements");
        }
      } else if (!r.tryReadBreak()) {
        // A fourth item that is neither the flag nor the break: malformed either way.
        throw new IllegalStateException("W42 block_transaction must end with is_valid");
      }
    } else if (parts == W36_TRANSACTION_FIELDS) {
      if (!r.atBool()) {
        throw new IllegalStateException("W42 block_transaction must end with is_valid");
      }
      valid = r.readBool();
    }
    if (r.hasRemaining()) {
      throw new IllegalStateException("trailing bytes after W42 block_transaction");
    }
    return valid;
  }

  /**
   * D-IDXRANGE: every w35 {@code invalid_transactions} index must name a transaction this body
   * actually carries. Without this the loop above asked only {@code invalid.contains((long) i)} for
   * {@code i ∈ [0, txCount)}, so an index past the last transaction named nothing and was silently
   * dropped — {@code {7}} on a three-transaction body left <b>all three valid</b>, and bean spends
   * the inputs where the network takes collateral, with nothing on the wire to announce the fork.
   *
   * <p>Upstream's w35 body decoder does exactly this, and in this order — the count is only known
   * once the transactions are decoded (cardano-ledger {@code d97c6dcaf0^}, the generation before
   * {@code is_valid} moved onto each transaction, {@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/BlockBody/Internal.hs:223-227}):
   *
   * <pre>{@code
   * let txsLength = Seq.length txs
   *     inRange x = 0 <= x && x < txsLength
   * forM_ (IntSet.toList invalidTxs) $ \i ->
   *   unless (inRange i) . fail $ "index is out of range: " <> show i
   * }</pre>
   *
   * It is not a w35 novelty either: the Alonzo segwit decoder's {@code unless (all inRange
   * isValIdxs)} is the same rule ({@code
   * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/BlockBody/Internal.hs:239-244}).
   *
   * <p><b>Width stays lenient, range does not.</b> Upstream reads each index as {@code
   * decCBOR @Word16}, narrower than the {@code uint .size 4} {@link
   * #decodeInvalidTransactionIndices} accepts; that leniency is L-W35's settled verdict and is left
   * alone. The range check is strictly the weaker refusal — no block holds 65 536 transactions — so
   * it can never turn away an index upstream would have admitted.
   */
  private static void requireInvalidIndicesInRange(Set<Long> invalid, int transactionCount) {
    for (long index : invalid) {
      if (index < 0 || index >= transactionCount) {
        throw new IllegalStateException(
            "invalid_transactions index "
                + index
                + " is out of range: 0 .. "
                + (transactionCount - 1));
      }
    }
  }

  /**
   * The w35 {@code invalid_transactions = nonempty_set<transaction_index>} — the ledger's set
   * encoding, so the CBOR tag 258 is optional around the array (unlike the Conway segwit segment of
   * the same name, which is a bare array; {@link ConwayTx#decodeInvalidTransactions} reads that
   * one). Strip the tag if present and read the block-relative indices.
   *
   * <p><b>Each index is read as a checked {@code uint .size 4}, never a narrowing cast</b> (review
   * finding L-W35). A {@code transaction_index} is a block-relative position, so the node bounds it
   * twice: the CDDL rule is {@code uint .size 2}, and the block decoder additionally fails the
   * whole block unless every index lies in {@code 0 .. numTxs-1} (the {@code alignedValidFlags} /
   * {@code inRange} check the Alonzo block-body decoder has carried since is_valid segregation).
   * {@code 0x1_0000_0000} is therefore malformed to the network on both counts — but a bare {@code
   * (int) readUInt()} kept only its low 32 bits and reported it as <b>index 0</b>, so a
   * phase-2-invalid transaction 0 would be applied as valid, or a valid transaction 0 charged its
   * collateral. That is a ledger fork with nothing on the wire to announce it. Validate the full
   * 64-bit argument and keep the value as a {@code long}: the 32-bit domain does not fit a
   * non-negative {@code int}, so even {@link com.zw3rk.bean.cbor.StrictCborReader#readWord32}
   * would alias {@code 2^32-1} onto {@code -1} here. The same class is fixed on the Conway
   * segregated segment ({@link ConwayTx#decodeInvalidTransactions}) and on the redeemer indices.
   */
  private static Set<Long> decodeInvalidTransactionIndices(byte[] rawSet) {
    CborReader r = new CborReader(MemorySegment.ofArray(rawSet));
    if (r.peekMajorType() == 6) {
      long tag = r.readTag();
      if (tag != SET_TAG) {
        throw new IllegalStateException(
            "invalid_transactions may only carry the set tag " + SET_TAG + ", got " + tag);
      }
    }
    Set<Long> invalid = new HashSet<>();
    StrictCborReader sr = new StrictCborReader(r);
    long n = r.readArrayHeader();
    if (n < 0) {
      while (!r.tryReadBreak()) {
        invalid.add(sr.readUInt32Exact());
      }
    } else {
      for (long i = 0; i < n; i++) {
        invalid.add(sr.readUInt32Exact());
      }
    }
    return invalid;
  }

  private static boolean isNull(byte[] rawItem) {
    return rawItem.length == 1 && rawItem[0] == CBOR_NULL;
  }

  /**
   * Extract the {@code peras_certificate} slot of a Dijkstra non-segregated {@code block_body}
   * without decoding the transactions: the verbatim encoded slot item (the ledger's byte-string
   * form), or empty when the slot is {@code nil}. The framing mirrors {@link
   * #decodeNonSegregated(byte[])} exactly — definite or indefinite outer array, w35 (4-field,
   * leading invalid-transactions) or w36 (3-field) — and a body of any other arity is refused
   * rather than guessed at. This is a raw observer: it does not validate the certificate (the
   * consensus layer's {@code PerasCertValidationFailed} check and the P1 cert verifier judge it).
   */
  public static java.util.Optional<byte[]> extractPerasCert(byte[] blockBody) {
    Objects.requireNonNull(blockBody, "blockBody");
    CborReader r = new CborReader(MemorySegment.ofArray(blockBody));
    long fields = r.readArrayHeader();
    if (fields < 0) {
      byte[] definite = definiteOuter(r);
      if (r.hasRemaining()) {
        throw new IllegalStateException(
            "extractPerasCert: trailing bytes after the block_body indefinite-length array");
      }
      r = new CborReader(MemorySegment.ofArray(definite));
      fields = r.readArrayHeader();
    }
    if (fields != W35_BODY_FIELDS && fields != W36_BODY_FIELDS) {
      throw new IllegalStateException(
          "Dijkstra block_body must be a "
              + W36_BODY_FIELDS
              + "-element (prototype-2026w36) or "
              + W35_BODY_FIELDS
              + "-element (prototype-2026w35) array, got "
              + fields
              + " elements");
    }
    if (fields == W35_BODY_FIELDS) {
      r.skipValue(); // invalid_transactions (prototype-2026w35 only)
    }
    r.skipValue(); // transactions: skipped whole, never materialised
    r.skipValue(); // leios_certificate
    byte[] slot = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    if (r.hasRemaining()) {
      throw new IllegalStateException(
          "extractPerasCert: trailing bytes after the block_body peras_certificate slot");
    }
    return isNull(slot) ? java.util.Optional.empty() : java.util.Optional.of(slot);
  }

  /**
   * Re-frame an indefinite-length outer {@code block_body} (the {@code 0x9F ... 0xFF} form) as a
   * definite-length array of the same items, so the arity-branched decoder above reads it exactly
   * as it reads the definite form. Requires 3 (w36) or 4 (w35) items and a closing break — any
   * other count, a missing break, or a fifth item is refused, never silently truncated.
   */
  private static byte[] definiteOuter(CborReader r) {
    List<byte[]> items = new ArrayList<>(W35_BODY_FIELDS);
    while (!r.tryReadBreak()) {
      if (items.size() >= W35_BODY_FIELDS) {
        throw new IllegalStateException(
            "Dijkstra block_body indefinite-length array carries more than "
                + W35_BODY_FIELDS
                + " elements");
      }
      items.add(r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
    }
    if (items.size() != W35_BODY_FIELDS && items.size() != W36_BODY_FIELDS) {
      throw new IllegalStateException(
          "Dijkstra block_body indefinite-length array must carry "
              + W36_BODY_FIELDS
              + "-element (prototype-2026w36) or "
              + W35_BODY_FIELDS
              + "-element (prototype-2026w35) elements, got "
              + items.size());
    }
    CborWriter w = new CborWriter().writeArrayHeader(items.size());
    for (byte[] item : items) {
      w.writeEncoded(item);
    }
    return w.toByteArray();
  }
}
