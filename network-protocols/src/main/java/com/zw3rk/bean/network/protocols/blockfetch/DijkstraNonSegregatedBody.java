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
package com.zw3rk.bean.network.protocols.blockfetch;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The one canonical serializer + {@code block_body_hash} for a CIP-176 <b>non-segregated</b>
 * Dijkstra ranking-block body — shared by the <b>produce</b> path (the forge assembles it) and the
 * <b>verify</b> path ({@link BlockView} recomputes it), so the two <em>always agree</em>.
 *
 * <pre>
 *   block_body = [ invalid_transactions : invalid_transactions / nil
 *                , transactions         : [* transaction]
 *                , leios_certificate    : leios_certificate / nil
 *                , peras_certificate    : peras_certificate / nil ]
 * </pre>
 *
 * <h2>Two conventions for the {@code transactions} array framing — and why this is a switch</h2>
 *
 * <p>The block body's {@code transactions} field can be CBOR-encoded two ways, and they hash
 * differently:
 *
 * <ul>
 *   <li><b>{@link Framing#DEFINITE}</b> — a definite-length array ({@code 0x99 <hi> <lo>} for 330
 *       txs). For magic-164 (Musashi) block 67555 (330 transactions) this yields a
 *       <b>66007</b>-byte preimage hashing to {@code 18246303…c47} — the value that block's header
 *       actually commits, and the framing the <b>progressing</b> chain (top block 67776, built on
 *       67555) accepts.
 *   <li><b>{@link Framing#ENCODE_SEQ}</b> — cardano-ledger's {@code encodeSeq} ({@code
 *       variableListLenEncoding}, {@code lengthThreshold = 23}): a <em>definite</em> array for ≤ 23
 *       transactions, else an <em>indefinite</em> array ({@code 0x9f … 0xff}). For 330 txs this is
 *       indefinite — a <b>66006</b>-byte preimage hashing to {@code 510373…f5}.
 * </ul>
 *
 * <p>The two differ by exactly <b>one byte</b>: definite {@code 0x99 01 4a} (3 bytes) vs indefinite
 * {@code 0x9f} + break {@code 0xff} (2 bytes), for a &gt;23-tx block.
 *
 * <p><b>The convention is unsettled across implementations.</b> The current Haskell reference
 * (cardano-ledger {@code leios-prototype}: {@code Dijkstra/BlockBody/Internal.hs} hashes the
 * <em>verbatim</em> {@code MemoBytes}, whose {@code encCBOR txs} uses {@code encodeSeq}) computes
 * the {@code ENCODE_SEQ} value ({@code 510373}) and thus disagrees with block 67555's {@code
 * 18246303} header — this is an active <b>cross-implementation</b> discrepancy that cardano-ledger
 * / ouroboros-consensus / cardano-node are reportedly being patched for. We therefore do <b>not</b>
 * bake one convention in: {@link #FRAMING} is a single switch, routed through by <em>both</em>
 * produce and verify, so a one-line change aligns bean when the coordinated resolution lands.
 *
 * <p><b>Default: {@link Framing#DEFINITE}</b> — <em>current-network-empirical</em>, not
 * "spec-correct": it matches bean's forge and is the framing the live magic-164 chain accepts, so a
 * bean producer following that chain adopts block 67555 and rejoins instead of stranding. When the
 * cross-impl patch pins the convention, flip {@link #FRAMING} (and re-baseline the goldens).
 *
 * <p>{@link #canonicalize(byte[])} re-serialises an on-wire body's {@code transactions} array to
 * {@link #FRAMING}, splicing every other field and each transaction in <b>verbatim</b> (a phase-2
 * transaction may carry non-canonical interior CBOR that must hash exactly). Because produce
 * ({@link #serialize}) and verify ({@link #bodyHash}) both emit the {@link #FRAMING} framing, they
 * cannot diverge regardless of how a peer framed the wire body.
 *
 * <p>Contrast the Alonzo→Conway and segregated Leios ranking block, which commit {@code Blake2b256(
 * ‖ Blake2b256(segmentᵢ) )} over separate witness segments — a different construction ({@link
 * BlockView#computedBodyHash()} branches on the shape).
 *
 * <p>Reference: {@code lode/research/dijkstra/nonsegregated-bodyhash.md}.
 */
public final class DijkstraNonSegregatedBody {

  private DijkstraNonSegregatedBody() {}

  /** The number of top-level fields in a Dijkstra non-segregated {@code block_body} array. */
  public static final int BODY_FIELDS = 4;

  /** CBOR null (0xF6) — a {@code StrictMaybe} that is {@code Nothing} / an absent field. */
  private static final byte CBOR_NULL = (byte) 0xF6;

  /** How the {@code transactions} array is framed in the {@code block_body_hash} preimage. */
  public enum Framing {
    /**
     * Always a definite-length array. bean's forge; the framing the live magic-164 chain accepts.
     */
    DEFINITE,
    /**
     * cardano-ledger {@code encodeSeq} / {@code variableListLenEncoding}: definite for ≤ {@link
     * #ENCODE_SEQ_DEFINITE_MAX} transactions, else indefinite ({@code 0x9f … 0xff}).
     */
    ENCODE_SEQ
  }

  /** {@code encodeSeq}'s definite/indefinite threshold ({@code lengthThreshold = 23} upstream). */
  public static final int ENCODE_SEQ_DEFINITE_MAX = 23;

  /**
   * THE convention switch — both produce and verify route through it, so they can never disagree.
   *
   * <p><b>Default {@link Framing#DEFINITE}</b>: current-network-empirical (unsticks a bean producer
   * on the live magic-164 chain — block 67555's {@code 18246303} header). This is NOT asserted
   * spec-correct; the non-segregated Dijkstra body-hash is under active cross-implementation
   * resolution. Flip this ONE constant (and re-baseline goldens) to align bean when the coordinated
   * convention lands.
   */
  public static final Framing FRAMING = Framing.DEFINITE;

  /** Whether the {@code transactions} array of {@code txCount} elements is encoded indefinite. */
  private static boolean useIndefiniteTxArray(int txCount) {
    return usesIndefiniteTxArray(FRAMING, txCount);
  }

  /**
   * The pure framing decision (package-visible for testing both switch positions without mutating
   * the global {@link #FRAMING}): {@link Framing#DEFINITE} is never indefinite; {@link
   * Framing#ENCODE_SEQ} is indefinite exactly when {@code txCount} exceeds {@link
   * #ENCODE_SEQ_DEFINITE_MAX}.
   */
  static boolean usesIndefiniteTxArray(Framing framing, int txCount) {
    return switch (framing) {
      case DEFINITE -> false;
      case ENCODE_SEQ -> txCount > ENCODE_SEQ_DEFINITE_MAX;
    };
  }

  /**
   * Serialise the canonical (hash-committed) {@code block_body} from its parts — a 4-field array
   * whose {@code transactions} field is framed per {@link #FRAMING}. Each part is spliced in
   * verbatim (no re-encode). An empty {@link Optional} encodes the field as CBOR {@code null}. This
   * is THE produce path's body serializer and the byte layout the {@code block_body_hash} is
   * committed over.
   */
  public static byte[] serialize(
      Optional<byte[]> invalidTransactions,
      List<byte[]> transactions,
      Optional<byte[]> leiosCertificate,
      Optional<byte[]> perasCertificate) {
    CborWriter w = new CborWriter().writeArrayHeader(BODY_FIELDS);
    writeStrictMaybe(w, invalidTransactions);
    writeTransactions(w, transactions);
    writeStrictMaybe(w, leiosCertificate);
    writeStrictMaybe(w, perasCertificate);
    return w.toByteArray();
  }

  /** Write the {@code transactions} array with the {@link #FRAMING}-selected length framing. */
  private static void writeTransactions(CborWriter w, List<byte[]> transactions) {
    if (useIndefiniteTxArray(transactions.size())) {
      w.beginIndefiniteArray();
      for (byte[] tx : transactions) {
        w.writeEncoded(tx);
      }
      w.writeBreak();
    } else {
      w.writeArrayHeader(transactions.size());
      for (byte[] tx : transactions) {
        w.writeEncoded(tx);
      }
    }
  }

  /**
   * Re-serialise an on-wire {@code block_body} into the canonical hash preimage: the {@code
   * transactions} array is re-framed to {@link #FRAMING} (whatever framing the wire used), all
   * other fields and every transaction preserved verbatim. Returns the input unchanged
   * (fail-closed) if the bytes are not the 4-field non-segregated shape, so an unrecognised body is
   * never silently normalised into a plausible-but-wrong preimage — it will simply fail the hash
   * check.
   */
  public static byte[] canonicalize(byte[] wireBody) {
    CborReader r = new CborReader(MemorySegment.ofArray(wireBody));
    long fields = r.readArrayHeader();
    boolean indefiniteOuter = fields == -1;
    if (!indefiniteOuter && fields != BODY_FIELDS) {
      return wireBody; // not the CIP-176 non-segregated body — hash verbatim (fail closed)
    }
    Optional<byte[]> invalid = readStrictMaybe(r);
    List<byte[]> txs = readTransactions(r);
    Optional<byte[]> leios = readStrictMaybe(r);
    Optional<byte[]> peras = readStrictMaybe(r);
    if (indefiniteOuter) {
      r.tryReadBreak(); // close the (rare) indefinite outer array
    }
    return serialize(invalid, txs, leios, peras);
  }

  /**
   * The committed {@code block_body_hash} for a non-segregated Dijkstra body: {@code
   * Blake2b256(canonicalize(wireBody))}. Equal to the value the forge computes over the same parts
   * (both go through {@link #FRAMING}), independent of how a peer framed the wire body.
   */
  public static byte[] bodyHash(byte[] wireBody) {
    return Blake2b.hash256(canonicalize(wireBody));
  }

  /**
   * Read a {@code transactions} array (definite or indefinite) as a list of raw transaction bytes.
   */
  private static List<byte[]> readTransactions(CborReader r) {
    long count = r.readArrayHeader();
    List<byte[]> txs = new ArrayList<>();
    if (count == -1) { // indefinite: 0x9f … 0xff
      while (!r.tryReadBreak()) {
        txs.add(r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
      }
    } else {
      for (long i = 0; i < count; i++) {
        txs.add(r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
      }
    }
    return txs;
  }

  /**
   * Read a {@code StrictMaybe}: CBOR {@code null} (0xF6) → {@link Optional#empty()}; any other item
   * → its raw CBOR bytes (read whole so a multi-byte present value is preserved).
   */
  private static Optional<byte[]> readStrictMaybe(CborReader r) {
    byte[] item = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    if (item.length == 1 && item[0] == CBOR_NULL) {
      return Optional.empty();
    }
    return Optional.of(item);
  }

  /** Write a {@code StrictMaybe}: empty → CBOR {@code null}; present → its raw bytes verbatim. */
  private static void writeStrictMaybe(CborWriter w, Optional<byte[]> field) {
    if (field.isEmpty()) {
      w.writeNull();
    } else {
      w.writeEncoded(field.get());
    }
  }
}
