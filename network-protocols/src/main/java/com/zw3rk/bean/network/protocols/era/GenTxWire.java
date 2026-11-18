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
package com.zw3rk.bean.network.protocols.era;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Set;

/**
 * issue#1: the HardFork {@code GenTx} / {@code GenTxId} wire forms of <b>every</b> Cardano era, as
 * the upstream hard-fork codecs decode them on N2C (LocalTxSubmission, LocalTxMonitor) and N2N
 * (TxSubmission2). Pure functions; no I/O, no state.
 *
 * <p><b>Envelope.</b> {@code encodeNS}/{@code decodeNS}: {@code [eraIndex(word8), payload]}
 * (ouroboros-consensus {@code 0ce94ef21} {@code HardFork/Combinator/AcrossEras.hs:128-157}, {@code
 * 817363d62} {@code :129-158}). Every era arm is enabled on every N2C version bean negotiates
 * (V16..V23) and on N2N V14..V16 ({@code Cardano/Node.hs:285-458} at the pin, {@code :280-355} at
 * {@code 817363d62}); the per-era codecs ignore the version, so these bytes are the same on all of
 * them (the upstream golden files agree; {@code HistoricalEraGoldenTest}). An index past Dijkstra
 * fails {@code decodeNS} upstream.
 *
 * <ul>
 *   <li><b>Shelley family</b> (1..7): {@code GenTx = [i, #6.24(bstr .cbor tx)]} ({@code
 *       wrapCBORinCBOR}, {@code Shelley/Ledger/Mempool.hs:256-264} pin) and {@code GenTxId = [i,
 *       bstr32]}, the Blake2b-256 of the body ({@code :217-225}).
 *   <li><b>Byron</b> (0): {@code GenTx = [0, [k, payload]]} with <b>no</b> tag 24 — the {@code
 *       MempoolPayload} {@code k} = 0 tx ({@code ATxAux [tx, wits]}), 1 delegation certificate, 2
 *       update proposal, 3 update vote (cardano-ledger {@code a8202cd7f3} {@code
 *       Cardano/Chain/MempoolPayload.hs:62-93}; {@code Byron/Ledger/Mempool.hs:322-353} pin) — and
 *       {@code GenTxId = [0, [k, bstr32]]}, a <em>nested</em> pair ({@code :357-375}).
 * </ul>
 *
 * <p><b>The arm code.</b> A wire item's era arm travels through bean as one {@code int}: the era
 * index itself for the Shelley family, and {@code k << 8} for Byron (so its low byte is still the
 * era index 0 and its high byte the Byron {@code GenTxId} kind). {@code -1} means "not off the
 * wire; use the tip era". {@link #eraOf} and {@link #byronKindOf} take it apart.
 */
public final class GenTxWire {

  private GenTxWire() {}

  /** Byron's telescope index. */
  public static final int BYRON = Era.BYRON.telescopeIndex();

  /** Conway's telescope index — the first era bean runs; every lower index is a historical era. */
  public static final int CONWAY = Era.CONWAY.telescopeIndex();

  /** Dijkstra's telescope index — the last era arm upstream's {@code decodeNS} knows. */
  public static final int DIJKSTRA = Era.DIJKSTRA.telescopeIndex();

  /**
   * The Byron arm code for {@code GenTxId} kind {@code k} (0 tx, 1 dlg, 2 update proposal, 3 vote).
   */
  public static int byronArm(int kind) {
    return kind << 8;
  }

  /** The era index of an arm code ({@code -1} stays {@code -1}). */
  public static int eraOf(int arm) {
    return arm < 0 ? arm : arm & 0xFF;
  }

  /** The Byron {@code GenTxId} kind of an arm code (0 for every Shelley-family arm). */
  public static int byronKindOf(int arm) {
    return arm < 0 ? 0 : arm >>> 8;
  }

  /**
   * Whether {@code arm} names a historical (pre-Conway) era — the arms bean must match (issue#1).
   */
  public static boolean isHistorical(int arm) {
    int era = eraOf(arm);
    return era >= 0 && era < CONWAY;
  }

  /**
   * A decoded {@code GenTx}: its arm code and its payload — the inner standalone transaction for a
   * Shelley-family arm (the tag-24 bytes, verbatim), or the Byron {@code MempoolPayload} item
   * {@code [k, payload]} (verbatim) for the Byron arm.
   */
  public record SourceTx(int arm, byte[] payload) {
    /** The era index (0..7). */
    public int era() {
      return eraOf(arm);
    }
  }

  // ----- GenTx -----

  /**
   * Read one {@code GenTx} {@code [i, payload]} item. The era index is range-checked UNSIGNED
   * before narrowing; an index past Dijkstra is refused as upstream's {@code decodeNS} refuses it.
   * A Shelley-family payload must be tag 24; a Byron payload is checked by {@link
   * #requireByronPayload}. The Dijkstra arm is decoded here; LF2 refuses it by policy at the intake
   * that called this ({@link DijkstraIntake}), not here.
   *
   * @throws ProtocolException for an era index past Dijkstra
   * @throws CborException for a malformed envelope or payload
   */
  public static SourceTx readGenTx(CborReader r) {
    long n = r.readArrayHeader();
    if (n != 2) {
      throw new CborException("GenTx: expected a 2-element [eraIndex, tx], got " + n);
    }
    return readPayload(r, readEraIndex(r, "tx"));
  }

  /**
   * Read the payload of a {@code GenTx} whose era index {@code era} has just been read: the Byron
   * {@code MempoolPayload} item, or the tag-24 inner transaction of a Shelley-family arm. A
   * historical Shelley-family payload must also have its era's shape ({@link
   * #requireHistoricalShape}), the part of upstream's source-era decode that bean runs.
   */
  public static SourceTx readPayload(CborReader r, int era) {
    if (era == BYRON) {
      byte[] payload = CborSegments.bytes(r.readRawItem());
      int kind = requireByronPayload(payload);
      return new SourceTx(byronArm(kind), payload);
    }
    byte[] tx = r.readCborInCbor().toArray(ValueLayout.JAVA_BYTE);
    if (era < CONWAY) {
      requireHistoricalShape(era, tx);
    }
    return new SourceTx(era, tx);
  }

  /**
   * Read the era index of an {@code encodeNS} pair: a word8 upstream ({@code Dec.decodeWord8}), at
   * most Dijkstra (7), compared UNSIGNED before narrowing.
   *
   * @throws ProtocolException for an index past Dijkstra
   */
  public static int readEraIndex(CborReader r, String what) {
    long era = r.readUInt();
    if (Long.compareUnsigned(era, DIJKSTRA) > 0) {
      throw new ProtocolException(
          "unknown " + what + " era index " + Long.toUnsignedString(era) + " (past Dijkstra)");
    }
    return (int) era;
  }

  // ----- GenTxId -----

  /**
   * Read one {@code GenTxId} item, returning its 32-byte hash and writing its arm code to {@code
   * armOut[0]}: {@code [i, bstr32]} for the Shelley family, {@code [0, [k, bstr32]]} for Byron.
   *
   * @throws ProtocolException for an era index past Dijkstra, an unknown Byron kind or a hash that
   *     is not 32 bytes
   */
  public static byte[] readGenTxId(CborReader r, int[] armOut) {
    long n = r.readArrayHeader();
    if (n != 2) {
      throw new ProtocolException("txid arm: expected arity 2, got " + n);
    }
    int era = readEraIndex(r, "txid");
    int arm = era;
    if (era == BYRON) {
      long inner = r.readArrayHeader();
      if (inner != 2) {
        throw new ProtocolException("Byron GenTxId: expected [kind, hash], got arity " + inner);
      }
      arm = byronArm(readByronKind(r, "GenTxId"));
    }
    byte[] hash = CborSegments.bytes(r.readByteString());
    if (hash.length != 32) {
      throw new ProtocolException("txid must be exactly 32 bytes, got " + hash.length);
    }
    armOut[0] = arm;
    return hash;
  }

  /**
   * Write the {@code GenTxId} of {@code arm} and {@code hash} (the inverse of {@link
   * #readGenTxId}).
   */
  public static void writeGenTxId(CborWriter w, int arm, byte[] hash) {
    int era = eraOf(arm);
    w.writeArrayHeader(2).writeUInt(era);
    if (era == BYRON) {
      w.writeArrayHeader(2).writeUInt(byronKindOf(arm));
    }
    w.writeBytes(hash);
  }

  /** The Byron {@code GenTxId}/{@code MempoolPayload} kind, a word8 in 0..3 upstream. */
  private static int readByronKind(CborReader r, String what) {
    long kind = r.readUInt();
    if (Long.compareUnsigned(kind, 3) > 0) {
      throw new ProtocolException(
          "Byron " + what + ": unknown kind " + Long.toUnsignedString(kind));
    }
    return (int) kind;
  }

  // ----- Byron payload -----

  /**
   * Check a Byron {@code MempoolPayload} {@code [k, payload]} item and return {@code k}. This is a
   * structural check, not the full Byron decoder: {@code k} in 0..3, exactly two elements, and for
   * a tx ({@code k = 0}) an {@code ATxAux [tx, witnesses]} whose {@code tx} is the 3-element {@code
   * [inputs, outputs, attributes]}. Nothing more is needed: a Byron transaction can never match a
   * Conway or Dijkstra ledger ({@code matchTx}, see {@link #byronPayloadId}), so its only outcomes
   * are "malformed" (this check) or the era-mismatch reject.
   */
  public static int requireByronPayload(byte[] payload) {
    CborReader r = new CborReader(MemorySegment.ofArray(payload));
    long n = r.readArrayHeader();
    if (n != 2) {
      throw new CborException("Byron MempoolPayload: expected [kind, payload], got arity " + n);
    }
    int kind;
    try {
      kind = readByronKind(r, "MempoolPayload");
    } catch (ProtocolException unknown) {
      throw new CborException(unknown.getMessage());
    }
    if (kind == 0) {
      long aux = r.readArrayHeader();
      if (aux != 2) {
        throw new CborException("Byron ATxAux: expected [tx, witnesses], got arity " + aux);
      }
      long tx = r.readArrayHeader();
      if (tx != 3) {
        throw new CborException(
            "Byron Tx: expected [inputs, outputs, attributes], got arity " + tx);
      }
      r.skipValue();
      r.skipValue();
      r.skipValue();
      r.skipValue(); // the witnesses
    } else {
      r.skipValue();
    }
    if (r.hasRemaining()) {
      throw new CborException("Byron MempoolPayload: trailing bytes");
    }
    return kind;
  }

  /**
   * The id hash of a Byron {@code MempoolPayload}: Blake2b-256 of the {@code Tx} inside the {@code
   * ATxAux} for a tx ({@code byronIdTx = hashDecoded . aTaTx}, {@code
   * Byron/Ledger/Mempool.hs:264-265} pin), else of the certificate, proposal or vote itself ({@code
   * fromMempoolPayload}, {@code :249-262}). Upstream hashes the canonical re-encoding ({@code
   * decodeByronGenTx}'s {@code canonicalise}); this hashes the bytes as sent, which is the same for
   * a canonically encoded payload (every payload a node relays).
   */
  public static byte[] byronPayloadId(byte[] payload) {
    CborReader r = new CborReader(MemorySegment.ofArray(payload));
    r.readArrayHeader();
    long kind = r.readUInt();
    if (kind == 0) {
      r.readArrayHeader(); // ATxAux [tx, wits]
      return Blake2b.hash256(r.readRawItem());
    }
    return Blake2b.hash256(r.readRawItem());
  }

  // ----- historical Shelley-family shape -----

  private static final Set<Integer> SHELLEY_BODY = Set.of(0, 1, 2, 3, 4, 5, 6, 7);
  private static final Set<Integer> ALLEGRA_BODY = Set.of(0, 1, 2, 3, 4, 5, 6, 7, 8);
  private static final Set<Integer> MARY_BODY = Set.of(0, 1, 2, 3, 4, 5, 6, 7, 8, 9);
  private static final Set<Integer> ALONZO_BODY =
      Set.of(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 11, 13, 14, 15);
  private static final Set<Integer> BABBAGE_BODY =
      Set.of(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 11, 13, 14, 15, 16, 17, 18);
  private static final Set<Integer> SHELLEY_WITS = Set.of(0, 1, 2);
  private static final Set<Integer> ALONZO_WITS = Set.of(0, 1, 2, 3, 4, 5);
  private static final Set<Integer> BABBAGE_WITS = Set.of(0, 1, 2, 3, 4, 5, 6);

  /**
   * The source-era check of a historical Shelley-family transaction (eras 1..5): the bytes must be
   * a transaction of THAT era, as upstream's source-era codec requires before {@code matchTx} runs
   * (issue#1 review N4: "do not relabel old bytes as Conway"). bean's own block-path decoder of the
   * era is a union decoder (it reads every segwit era's bodies), so the constructs that era's
   * decoder has not got are checked here, one by one, against that era's upstream decoder
   * (cardano-ledger {@code a8202cd7f3}):
   *
   * <ul>
   *   <li>The envelope grammar at the era's decoder version ({@code eraProtVerLow}: 2, 3, 4, 5, 7;
   *       {@link TxEnvelope#read(byte[], int)}). Shelley, Allegra and Mary have no {@code is_valid}
   *       flag ({@code ShelleyTx}); Alonzo and Babbage use {@code AlonzoTx}, where it is optional
   *       ({@code Alonzo/Tx.hs:536-553}).
   *   <li>Body and witness keys of the era (CDDL; body: Shelley 0..7 with the {@code ttl} 3
   *       required, Allegra + 8, Mary + 9, Alonzo + 11, 13, 14, 15, Babbage + 16, 17, 18 — {@code
   *       Alonzo/TxBody.hs:465}, {@code Babbage/TxBody.hs:541}; witnesses: 0..2, Alonzo + 3..5,
   *       Babbage + 6 — {@code Alonzo/TxWits.hs:642-677}).
   *   <li>No CBOR tag on a set: the 258 set tag is allowed from decoder version 9 only ({@code
   *       decodeSet}, {@code Binary/Decoding/Decoder.hs:942-951}).
   *   <li>Outputs: an array before Babbage — {@code [addr, value]} through Mary ({@code
   *       Shelley/TxOut.hs:158}), {@code [addr, value, ?datum_hash]} in Alonzo ({@code
   *       Alonzo/TxOut.hs:390}) — and the map form from Babbage. A value is a coin in Shelley and
   *       Allegra and a coin or {@code [coin, multiasset]} from Mary.
   *   <li>Certificates: tags 0..6 ({@code ShelleyTxCert}, {@code Shelley/TxCert.hs:478-487}); 7..18
   *       are Conway's.
   *   <li>Redeemers: the list form ({@code Alonzo/TxWits.hs:552-567}: the map form from version 9).
   *   <li>Native scripts: Shelley's {@code MultiSig} has tags 0..3 ({@code
   *       Shelley/Scripts.hs:267-278}); the timelock tags 4 and 5 are Allegra's.
   *   <li>Auxiliary data: Shelley's is the metadata map ({@code Shelley/TxAuxData.hs:67-86});
   *       Allegra and Mary add {@code [metadata, scripts]}; Alonzo and Babbage add {@code #6.259}.
   * </ul>
   *
   * <p>The mempool then runs bean's block-path decoder of a historical transaction over the parts
   * ({@code Mempool.admitFromEra}). What remains outside both, and is judged by the tip-era decode
   * alone, are field-value details the union decoder reads for every era alike.
   *
   * @throws CborException when the bytes are not a transaction of {@code era}
   */
  public static void requireHistoricalShape(int era, byte[] standaloneTx) {
    if (era < 1 || era >= CONWAY) {
      throw new IllegalArgumentException("not a historical Shelley-family era: " + era);
    }
    int version =
        TxEnvelope.decoderVersionFor(Era.forTelescopeIndex(era).orElseThrow().protocolMajorLow());
    TxEnvelope.Parts parts = TxEnvelope.read(standaloneTx, version);
    String name = eraName(era);
    if (era <= Era.MARY.telescopeIndex() && parts.flagPresent()) {
      throw new CborException(
          name + " transaction carries an is_valid flag; it is [body, wits, aux/null]");
    }
    requireBody(era, parts.body(), name + " transaction_body");
    requireWitnesses(era, parts.witnessSet(), name + " transaction_witness_set");
    if (parts.auxiliaryData() != null) {
      requireAuxiliaryData(era, parts.auxiliaryData(), name + " auxiliary_data");
    }
  }

  private static final int ALLEGRA = 2;
  private static final int MARY = 3;
  private static final int ALONZO = 4;
  private static final int BABBAGE = 5;

  private static void requireBody(int era, byte[] body, String what) {
    Set<Integer> allowed =
        switch (era) {
          case 1 -> SHELLEY_BODY;
          case ALLEGRA -> ALLEGRA_BODY;
          case MARY -> MARY_BODY;
          case ALONZO -> ALONZO_BODY;
          default -> BABBAGE_BODY;
        };
    CborReader r = reader(body);
    long n = readMapHead(r, what);
    boolean ttl = false;
    for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
      int key = readKey(r, allowed, what);
      switch (key) {
        case 0, 13, 14, 18 -> requireUntaggedSet(r, what + " key " + key);
        case 1 -> {
          long outs = readArrayHead(r, what + " outputs");
          for (long j = 0; outs < 0 ? !r.tryReadBreak() : j < outs; j++) {
            requireOutput(era, r, what + " output");
          }
        }
        case 16 -> requireOutput(era, r, what + " collateral return");
        case 4 -> {
          long certs = readArrayHead(r, what + " certificates");
          for (long j = 0; certs < 0 ? !r.tryReadBreak() : j < certs; j++) {
            requireShelleyCertificate(r, what);
          }
        }
        default -> {
          ttl |= key == 3;
          r.skipValue();
        }
      }
    }
    if (era == 1 && !ttl) {
      throw new CborException("Shelley transaction_body lacks its required ttl (key 3)");
    }
    requireConsumed(r, what);
  }

  private static void requireWitnesses(int era, byte[] wits, String what) {
    Set<Integer> allowed = era <= MARY ? SHELLEY_WITS : era == ALONZO ? ALONZO_WITS : BABBAGE_WITS;
    CborReader r = reader(wits);
    long n = readMapHead(r, what);
    for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
      int key = readKey(r, allowed, what);
      switch (key) {
        case 1 -> requireNativeScripts(era, r, what + " native scripts");
        case 5 -> {
          if (r.peekMajorType() != 4) {
            throw new CborException(
                what + ": redeemers are a list before Conway, not a map or a tagged value");
          }
          r.skipValue();
        }
        default -> requireUntaggedSet(r, what + " key " + key);
      }
    }
    requireConsumed(r, what);
  }

  private static void requireAuxiliaryData(int era, byte[] aux, String what) {
    int major = reader(aux).peekMajorType();
    boolean ok =
        major == 5
            || (era >= ALLEGRA && major == 4)
            || (era >= ALONZO && major == 6 && reader(aux).readTag() == 259);
    if (!ok) {
      throw new CborException(what + " is not of a form the era's decoder reads");
    }
  }

  /**
   * An output: an array of 2 (through Mary) or 2..3 (Alonzo), or from Babbage also the map form.
   */
  private static void requireOutput(int era, CborReader r, String what) {
    int major = r.peekMajorType();
    if (major == 5 && era >= BABBAGE) {
      long n = r.readMapHeader();
      for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
        long key = -1;
        if (r.peekMajorType() == 0) {
          key = r.readUInt();
        } else {
          r.skipValue(); // a non-integer key: Babbage's decoder refuses it; the tip decode will too
        }
        if (key == 1) {
          requireValue(era, r, what);
        } else {
          r.skipValue();
        }
      }
      return;
    }
    if (major != 4) {
      throw new CborException(what + " is not an array (the map form exists from Babbage)");
    }
    long n = r.readArrayHeader();
    long max = era >= ALONZO ? 3 : 2;
    if (n >= 0 && (n < 2 || n > max)) {
      throw new CborException(
          what + " has " + n + " elements; this era's has 2" + (max > 2 ? "..3" : ""));
    }
    r.skipValue(); // address
    requireValue(era, r, what);
    long seen = 2;
    while (n < 0 ? !r.tryReadBreak() : seen < n) {
      if (++seen > max) {
        throw new CborException(what + " has more elements than this era's output");
      }
      r.skipValue();
    }
  }

  /** A value: a coin through Allegra, a coin or {@code [coin, multiasset]} from Mary. */
  private static void requireValue(int era, CborReader r, String what) {
    int major = r.peekMajorType();
    if (major != 0 && !(era >= MARY && major == 4)) {
      throw new CborException(
          what + " value is not a coin" + (era >= MARY ? " or [coin, assets]" : ""));
    }
    r.skipValue();
  }

  /** A {@code ShelleyTxCert}: an array whose tag is 0..6. */
  private static void requireShelleyCertificate(CborReader r, String what) {
    if (r.peekMajorType() != 4) {
      throw new CborException(what + " certificate is not an array");
    }
    long n = r.readArrayHeader();
    if (n == 0) {
      throw new CborException(what + " certificate is empty");
    }
    long tag = r.peekMajorType() == 0 ? r.readUInt() : -1;
    if (tag < 0 || tag > 6) {
      throw new CborException(
          what + " certificate tag " + tag + " is not a Shelley-era certificate (0..6)");
    }
    for (long i = 1; n < 0 ? !r.tryReadBreak() : i < n; i++) {
      r.skipValue();
    }
  }

  /**
   * Native scripts: a list of scripts, each {@code [tag, …]}, nested through {@code [1, [s]]},
   * {@code [2, [s]]}, {@code [3, n, [s]]}. Tags 0..3 in Shelley, 0..5 from Allegra. Iterative, so a
   * deeply nested script cannot overflow the stack.
   */
  private static void requireNativeScripts(int era, CborReader r, String what) {
    requireUntagged(r, what);
    long maxTag = era == 1 ? 3 : 5;
    // Each frame: {remaining items in a script list (-1: indefinite), whether the enclosing script
    // record was indefinite and must be closed by a break when the list ends}.
    java.util.ArrayDeque<long[]> frames = new java.util.ArrayDeque<>();
    frames.push(new long[] {readArrayHead(r, what), 0});
    while (!frames.isEmpty()) {
      long[] top = frames.peek();
      boolean done = top[0] == 0 || (top[0] < 0 && r.tryReadBreak());
      if (done) {
        frames.pop();
        if (top[1] == 1 && !r.tryReadBreak()) {
          throw new CborException(what + ": an indefinite script record is not closed");
        }
        continue;
      }
      if (top[0] > 0) {
        top[0]--;
      }
      long n = readArrayHead(r, what + " script");
      long tag = r.peekMajorType() == 0 ? r.readUInt() : -1;
      if (tag < 0 || tag > maxTag) {
        throw new CborException(
            what + ": script tag " + tag + " is not a " + eraName(era) + " native script");
      }
      long close = n < 0 ? 1 : 0;
      switch ((int) tag) {
        case 1, 2 -> frames.push(new long[] {readArrayHead(r, what), close});
        case 3 -> {
          r.skipValue(); // the threshold
          frames.push(new long[] {readArrayHead(r, what), close});
        }
        default -> {
          r.skipValue();
          if (close == 1 && !r.tryReadBreak()) {
            throw new CborException(what + ": an indefinite script record is not closed");
          }
        }
      }
    }
  }

  private static void requireUntaggedSet(CborReader r, String what) {
    requireUntagged(r, what);
    r.skipValue();
  }

  private static void requireUntagged(CborReader r, String what) {
    if (r.peekMajorType() == 6) {
      throw new CborException(
          what + " carries a CBOR tag (the set tag 258 exists from decoder version 9)");
    }
  }

  private static CborReader reader(byte[] b) {
    return new CborReader(MemorySegment.ofArray(b));
  }

  private static long readMapHead(CborReader r, String what) {
    if (r.peekMajorType() != 5) {
      throw new CborException(what + " is not a map");
    }
    return r.readMapHeader();
  }

  private static long readArrayHead(CborReader r, String what) {
    if (r.peekMajorType() != 4) {
      throw new CborException(what + " is not an array");
    }
    return r.readArrayHeader();
  }

  private static int readKey(CborReader r, Set<Integer> allowed, String what) {
    if (r.peekMajorType() != 0) {
      throw new CborException(what + " has a non-integer key");
    }
    long key = r.readUInt();
    if (key > Integer.MAX_VALUE || !allowed.contains((int) key)) {
      throw new CborException(
          what + " has key " + Long.toUnsignedString(key) + ", unknown in its era");
    }
    return (int) key;
  }

  private static void requireConsumed(CborReader r, String what) {
    if (r.hasRemaining()) {
      throw new CborException(what + ": trailing bytes");
    }
  }

  private static String eraName(int era) {
    return Era.forTelescopeIndex(era).map(Era::displayName).orElse("era" + era);
  }
}
