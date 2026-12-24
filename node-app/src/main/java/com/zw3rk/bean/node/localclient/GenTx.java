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
package com.zw3rk.bean.node.localclient;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.era.DijkstraIntake;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.network.protocols.era.GenTxWire;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * The HardFork {@code GenTx} envelope that LocalTxSubmission carries, and the standalone Conway
 * transaction inside it. ouroboros-consensus encodes a HardFork GenTx with {@code encodeNS}, i.e.
 * {@code [eraIndex, innerGenTx]} (a 2-element array, era index a word8); for a Shelley-based era
 * the inner GenTx is the transaction itself ({@code [body, witness_set, is_valid,
 * auxiliary_data/null]}), possibly wrapped in CBOR-in-CBOR (tag 24).
 */
public final class GenTx {

  /** Conway's index in the Cardano era telescope (Byron 0 … Conway 6). */
  public static final int CONWAY_ERA_INDEX = Era.CONWAY.telescopeIndex();

  /** Dijkstra's index in the Cardano era telescope (7) — the arm past the Conway→Dijkstra fork. */
  public static final int DIJKSTRA_ERA_INDEX = Era.DIJKSTRA.telescopeIndex();

  private GenTx() {}

  /** Wrap a standalone Conway transaction as a Conway HardFork GenTx: {@code [6, tx]}. */
  public static byte[] wrapConway(byte[] standaloneTx) {
    return new CborWriter(standaloneTx.length + 2)
        .writeArrayHeader(2)
        .writeUInt(CONWAY_ERA_INDEX)
        .writeEncoded(standaloneTx)
        .toByteArray();
  }

  /**
   * The wire-faithful Conway HardFork GenTx — {@code [6, #6.24(bstr .cbor tx)]} — with the inner tx
   * CBOR-in-CBOR (tag 24) wrapped, as ouroboros-consensus encodes it ({@code
   * Shelley/Ledger/Mempool.hs}: {@code wrapCBORinCBOR}). This is what we serve to a client (e.g.
   * LocalTxMonitor {@code NextTx}); {@link #extractStandaloneTx} accepts it on the way in.
   */
  public static byte[] wrapConwayInCbor(byte[] standaloneTx) {
    return wrapInCbor(CONWAY_ERA_INDEX, standaloneTx);
  }

  /**
   * The wire-faithful HardFork GenTx for an explicit era arm — {@code [eraIndex, #6.24(bstr .cbor
   * tx)]}. Use {@link #eraIndexOf} to derive the arm from the transaction itself rather than
   * hardcoding one: a Dijkstra transaction served under Conway's index 6 is an era-mislabelled
   * GenTx, and the matching {@code GenTxId} then never byte-matches what a Dijkstra {@code
   * cardano-cli} sends, so {@code query tx-mempool tx-exists} answers <b>false</b> for a
   * genuinely-held transaction (A-MED-25a).
   */
  public static byte[] wrapInCbor(int eraIndex, byte[] standaloneTx) {
    return new CborWriter(standaloneTx.length + 16)
        .writeArrayHeader(2)
        .writeUInt(eraIndex)
        .writeCborInCbor(standaloneTx)
        .toByteArray();
  }

  /**
   * The HardFork {@code GenTxId} for an explicit era arm — {@code [eraIndex, bstr(txid)]}, the
   * value LocalTxMonitor {@code HasTx} byte-compares against the id a client sends.
   */
  public static byte[] genTxId(int eraIndex, byte[] txId) {
    return new CborWriter(txId.length + 8)
        .writeArrayHeader(2)
        .writeUInt(eraIndex)
        .writeBytes(txId)
        .toByteArray();
  }

  /**
   * N2C32-1: the canonical bytes of a {@code GenTxId} CBOR item — {@code [eraIndex, bstr(txid)]} as
   * {@link #genTxId} encodes it — so a {@code HasTx} probe carrying a valid alternate
   * representation of the same {@code (eraIndex, txId)} value (a non-minimal uint era, a
   * non-minimal or indefinite array header, a chunked indefinite tx-id byte string) matches the
   * served id by value instead of missing by bytes.
   *
   * <p>Anything that is not exactly a 2-element array (definite or indefinite) of an unsigned era
   * index in {@code [0, DIJKSTRA_ERA_INDEX]} and a 32-byte string, with no trailing bytes, falls
   * back to {@code rawGenTxIdCbor} unchanged: a malformed probe then simply misses (it cannot name
   * a held id), and the protocol never tears down over a probe. Never throws.
   */
  public static byte[] normalizeGenTxId(byte[] rawGenTxIdCbor) {
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(rawGenTxIdCbor));
      if (r.peekMajorType() != 4) {
        return rawGenTxIdCbor;
      }
      long header = r.readArrayHeader();
      if (header != 2 && header != -1) {
        return rawGenTxIdCbor;
      }
      long era = r.readUInt();
      if (era < 0 || era > DIJKSTRA_ERA_INDEX) {
        return rawGenTxIdCbor;
      }
      if (r.peekMajorType() != 2) {
        return rawGenTxIdCbor;
      }
      byte[] txId = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
      if (txId.length != 32) {
        return rawGenTxIdCbor;
      }
      if (header == -1) {
        if (!r.tryReadBreak()) {
          return rawGenTxIdCbor;
        }
      }
      if (r.hasRemaining()) {
        return rawGenTxIdCbor;
      }
      return genTxId((int) era, txId);
    } catch (RuntimeException malformed) {
      return rawGenTxIdCbor;
    }
  }

  /**
   * The era telescope index a <b>standalone</b> transaction belongs to, read from its own shape: a
   * Conway transaction is the 4-element {@code [body, wits, is_valid, aux/null]} while Dijkstra
   * dropped the top-level {@code is_valid} to the block-level {@code invalid_transactions}, leaving
   * the 3-element {@code [body, wits, aux/null]} ({@code ConwayTx.decodeTransaction} branches on
   * exactly this, and {@code DijkstraTx.decodeTransaction} rejects a 4-element array outright). The
   * mempool stores the era-native shape — it re-wraps a submitted Conway 4-element transaction to
   * the 3-element form at admission on a Dijkstra tip — so the stored bytes are the authority on
   * which era arm to serve it under.
   *
   * <p>Anything else (an unreadable or non-array value) falls back to {@link #CONWAY_ERA_INDEX},
   * the historical behaviour: this is a labelling decision on the serve path and must never throw.
   *
   * <p>Since cardano-node 12.0.0 released the Dijkstra era (#6822) this labelling no longer
   * consults any flag: a three-element standalone transaction is served under {@link
   * #DIJKSTRA_ERA_INDEX} in every process (the retired LF2 gate served it as Conway under a
   * flagless boot, which held only Conway transactions).
   */
  public static int eraIndexOf(byte[] standaloneTx) {
    return standaloneArity(standaloneTx) == 3 ? DIJKSTRA_ERA_INDEX : CONWAY_ERA_INDEX;
  }

  /**
   * Extract the standalone Conway transaction from a submitted GenTx. Unwraps the {@code [eraIndex,
   * innerTx]} HardFork envelope (and a CBOR-in-CBOR tag-24 inner, if present); a value that is
   * already a bare standalone transaction is returned unchanged. A standalone Conway transaction is
   * a 3- or 4-element array ({@code is_valid} is mandatory), so an array of exactly 2 is the era
   * envelope.
   *
   * <p>Since cardano-node 12.0.0 released PV12/Dijkstra (#6822) a Dijkstra envelope is taken in
   * every process, flag or none (the retired LF2 gate refused it by name under a flagless boot;
   * {@link DijkstraIntake#admit} no longer refuses).
   */
  public static byte[] extractStandaloneTx(byte[] genTx) {
    CborReader r = new CborReader(MemorySegment.ofArray(genTx));
    if (r.peekMajorType() == 4) {
      long elements = r.readArrayHeader();
      if (elements < 0) {
        // AD50: an indefinite-length array is never a valid GenTx envelope or standalone tx.
        throw new CborException("indefinite-length GenTx envelope is not supported");
      }
      if (elements == 2) {
        long era = r.readUInt(); // era index
        if (era != CONWAY_ERA_INDEX && era != DIJKSTRA_ERA_INDEX) {
          throw new CborException("unsupported GenTx era index: " + Long.toUnsignedString(era));
        }
        byte[] tx =
            r.peekMajorType() == 6 // CBOR-in-CBOR (tag 24) inner tx
                ? r.readCborInCbor().toArray(ValueLayout.JAVA_BYTE)
                : r.readRawItem().toArray(ValueLayout.JAVA_BYTE); // bare inner tx
        if (r.hasRemaining()) {
          throw new CborException("trailing bytes after GenTx envelope");
        }
        if (era == DIJKSTRA_ERA_INDEX) {
          DijkstraIntake.admit(
              DijkstraIntake.Intake.CLIENT_TX, Era.DIJKSTRA, () -> DijkstraIntake.txOf(tx));
        }
        return tx;
      }
    }
    return genTx;
  }

  /**
   * issue#1: decode a submitted {@code GenTx} of <b>any</b> era, as upstream's N2C hard-fork codec
   * does on every version bean negotiates (V16..V23 enable all eight arms: ouroboros-consensus
   * {@code 0ce94ef21} {@code Cardano/Node.hs:303-458}, {@code 817363d62} {@code :295-355}; dispatch
   * {@code SerialiseNodeToClient.hs:258-291,362-367}). The result keeps the arm, so admission can
   * match a historical-era transaction to the tip era ({@code Mempool.admitFromEra}).
   *
   * <ul>
   *   <li>Conway (6) and Dijkstra (7): exactly {@link #extractStandaloneTx}'s rules — the inner tx
   *       tag-24 wrapped or (a bean leniency kept for compatibility) bare, and LF2's Dijkstra
   *       refusal without {@code --leios}.
   *   <li>Shelley … Babbage (1..5): tag 24 required (upstream's {@code unwrapCBORinCBOR}), and the
   *       payload must have that era's shape ({@link GenTxWire#requireHistoricalShape}).
   *   <li>Byron (0): the {@code MempoolPayload} {@code [k, payload]}, no tag 24.
   *   <li>A value that is not a 2-element envelope is a bare standalone tx: arm {@code -1}, the tip
   *       era (unchanged behaviour).
   * </ul>
   *
   * <p><b>Deliberate bean policy (Q2, owner 2026-11-18).</b> A malformed envelope, a payload that
   * is not a transaction of its era, or an index past Dijkstra throws here, and the submit path
   * answers it with a text {@code MsgRejectTx}. Upstream's codec failure tears the client
   * connection down instead ({@code DecoderFailure}, ouroboros-network 1.2.0.0 {@code
   * Driver/Limits.hs:139}; network-mux 0.11.0.0 {@code Network/Mux.hs:458-463}).
   *
   * @throws RuntimeException for a malformed or undecodable envelope
   */
  public static GenTxWire.SourceTx decodeSubmitted(byte[] genTx) {
    CborReader r = new CborReader(MemorySegment.ofArray(genTx));
    if (r.peekMajorType() != 4) {
      return new GenTxWire.SourceTx(-1, genTx);
    }
    long elements = r.readArrayHeader();
    if (elements < 0) {
      // AD50: an indefinite-length array would otherwise fall through as a bare tip-era tx and
      // skip the tag-24 unwrap and the LF2 era-7 refusal; reject it as a malformed envelope.
      throw new CborException("indefinite-length GenTx envelope is not supported");
    }
    if (elements != 2) {
      return new GenTxWire.SourceTx(-1, genTx);
    }
    int era = GenTxWire.readEraIndex(r, "GenTx");
    if (era == CONWAY_ERA_INDEX || era == DIJKSTRA_ERA_INDEX) {
      return new GenTxWire.SourceTx(era, extractStandaloneTx(genTx));
    }
    GenTxWire.SourceTx tx = GenTxWire.readPayload(r, era);
    if (r.hasRemaining()) {
      throw new CborException("trailing bytes after GenTx envelope");
    }
    return tx;
  }

  /**
   * LF-7 (#186) diagnostics: the era name of a submitted GenTx from its {@code [eraIndex, innerTx]}
   * envelope — {@code "conway"} (6), {@code "dijkstra"} (7), {@code "era<n>"} for another index, or
   * {@code "bare"} when the value is already a standalone tx (no envelope). Never throws.
   */
  public static String eraName(byte[] genTx) {
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(genTx));
      if (r.peekMajorType() == 4 && r.readArrayHeader() == 2) {
        long era = r.readUInt();
        if (era == CONWAY_ERA_INDEX) {
          return "conway";
        }
        if (era == Era.DIJKSTRA.telescopeIndex()) {
          return "dijkstra";
        }
        return "era" + era;
      }
    } catch (RuntimeException ignored) {
      // fall through to "bare" — a diagnostic must never break the submit path
    }
    return "bare";
  }

  /**
   * LF-7 (#186) diagnostics: the CBOR array arity of a standalone transaction — {@code 4} for the
   * Conway mempool form {@code [body, wits, is_valid, aux]}, {@code 3} for the Dijkstra form {@code
   * [body, wits, aux]}, or {@code -1} if it is not a definite array. Never throws.
   */
  public static int standaloneArity(byte[] standaloneTx) {
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(standaloneTx));
      if (r.peekMajorType() == 4) {
        return (int) r.readArrayHeader();
      }
    } catch (RuntimeException ignored) {
      // fall through — diagnostics only
    }
    return -1;
  }
}
