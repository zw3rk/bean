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

import static com.zw3rk.bean.cbor.CborSegments.bytes;
import static com.zw3rk.bean.cbor.StrictCborReader.forEachByteKey;
import static com.zw3rk.bean.ledger.conway.ConwayCbor.forEachMapEntry;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.StrictCborReader.DuplicateKeyPolicy;
import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.cbor.TxPartGrammar;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Decodes the Conway transaction-output wire format: the post-Alonzo {@code TxOut} map (and the
 * legacy array form), its {@code value} (ada-only or {@code [coin, multiasset]}), {@code
 * datum_option}, and {@code script_ref}. Extracted from {@code ConwayTx} so the on-the-wire TxOut
 * codec — reused standalone by the off-heap UTxO view to decode entries on demand — is one cohesive
 * responsibility rather than mixed into the transaction-body decoder.
 */
final class ConwayOutputCodec {

  private ConwayOutputCodec() {}

  /**
   * Decode a single raw Conway TxOut (the verbatim CBOR the off-heap {@code RawUtxoStore} keeps) to
   * a resolved {@link UtxoEntry} — its coin, payment credential and multi-asset value. The off-heap
   * UTxO view decodes on demand here rather than holding decoded entries on the heap; the
   * construction mirrors {@code LedgerDbBlockSink}'s from a block output.
   */
  static UtxoEntry decodeTxOutEntry(byte[] conwayTxOut) {
    // The off-heap UTxO holds Conway-normalized outputs (no zero-amount assets) — strict domain.
    // Stored bytes decode leniently (allowEmpty true): bean never throws on data it already holds.
    // The address bytes are decoded once and shared by the credential and payment-address reads.
    Transaction.Output o =
        decodeOutput(
            new CborReader(MemorySegment.ofArray(conwayTxOut)),
            false,
            true,
            true,
            POST_CONWAY_ADDRESS_VERSION,
            new OutputDecodeState());
    byte[] rawAddr = o.addressReadOnly();
    // Decode once: the payment credential rides along on the Shelley variant instead of being
    // re-derived with a second address scan.
    Addresses.PaymentAddress paymentAddr = Addresses.decodePaymentAddress(rawAddr);
    return new UtxoEntry(
        o.value().coin(),
        switch (paymentAddr) {
          case Addresses.PaymentAddress.Shelley s -> s.credential();
          case Addresses.PaymentAddress.Bootstrap ignored -> null;
          default -> Addresses.paymentCredentialOf(rawAddr);
        },
        Addresses.stakeCredentialOf(rawAddr),
        o.value().multiAsset(),
        o.referenceScript(),
        o.referenceNativeScript(),
        o.referenceScriptHash(),
        o.datum(),
        o.refScriptSize(),
        paymentAddr);
  }

  /**
   * The {@code originalBytes} size of an output's reference script — the per-output contribution
   * the Conway reference-script min-fee surcharge sums over a tx's resolved inputs ∪ reference
   * inputs (TX-3, cardano-ledger {@code txNonDistinctRefScriptsSize} → {@code originalBytesSize}).
   * 0 for a legacy array output or one with no reference script.
   *
   * <p>The {@code script_ref} (map key 3) is {@code #6.24(bytes .cbor script)} where {@code script
   * = [type, content]} ({@code type} 0=native, 1/2/3=PlutusV1/V2/V3). The size the ledger charges
   * is the script's {@code originalBytes} — the inner {@code content} ALONE, <em>excluding</em> the
   * {@code [type, content]} array-union wrapper (the {@code [0,…]}/{@code [1,…]} arm exists only in
   * {@code encodeScript}, never in {@code originalBytes} — see {@code SafeToHash (AlonzoScript)},
   * which delegates straight to the inner script). For a Plutus script {@code content} is the raw
   * flat program (a byte string; {@code PlutusBinary} {@code originalBytes} is its
   * <em>payload</em>, with no length header); for a native script {@code content} is the timelock's
   * own memoized CBOR.
   *
   * <p>bean previously measured the whole tag-24 byte-string payload ({@code len(CBOR([type,
   * content]))}), over-counting every reference script by the 2-byte union header — and a Plutus
   * script additionally by its inner length header. On Preview slot 114405980 that over-charged
   * min-fee by {@code 2 × minFeeRefScriptCostPerByte = 30 lovelace} for a native reference script,
   * false-rejecting the tx (regression {@code
   * Regression_refscript_minfee_size_excludes_union_wrapper}).
   *
   * <p>The size is measured during the single output-decode pass now: when map key 3 ({@code
   * script_ref}) is read, the peeled tag-24 inner payload feeds both the script decode and the size
   * measure, so no second parse runs.
   */
  /**
   * Decode an output and record its serialized CBOR size (used by the min-UTxO check).
   *
   * <p>{@code allowEmptyMultiAssetTop} is {@code !word64RatioTerms}: Conway (PV 9..11) accepts the
   * on-chain {@code [coin, {}]} empty-multiasset form, Dijkstra (PV 12+, {@code word64RatioTerms})
   * rejects it with {@code "Empty Assets are not allowed"} (CBOR-35, {@code
   * Cardano/Ledger/Mary/Value.hs:334-353}).
   */
  static Transaction.Output decodeSizedOutput(
      CborReader r, boolean preConway, boolean allowEmptyMultiAssetTop) {
    return decodeSizedOutput(
        r,
        preConway,
        outputAddressVersion(preConway, TxEnvelope.CONWAY_DECODER_VERSION, false),
        allowEmptyMultiAssetTop);
  }

  /**
   * As {@link #decodeSizedOutput(CborReader, boolean, boolean)}, the address judged at {@code
   * addressVersion} ({@link #outputAddressVersion}).
   */
  static Transaction.Output decodeSizedOutput(
      CborReader r, boolean preConway, int addressVersion, boolean allowEmptyMultiAssetTop) {
    // The output carries its own wire size (TX-8), the value's size, and the reference script's
    // originalBytes size (TX-3) — measured from the raw bytes so it is present for native ref
    // scripts too (referenceScript() is null for those). A block-created output thus carries the
    // size needed for the Conway reference-script min-fee surcharge when a later transaction
    // resolves it (entryOf / LedgerDbBlockSink). decodeOutput fills all three in one pass.
    return decodeOutput(
        r, preConway, false, allowEmptyMultiAssetTop, addressVersion, new OutputDecodeState());
  }

  /**
   * Decode a Conway TxOut {@code datum_option} (key 2): {@code [0, hash32]} = a datum hash; {@code
   * [1, data]} where {@code data = #6.24(bytes .cbor plutus_data)} = an inline datum (unwrapped to
   * the inner plutus_data CBOR).
   */
  private static Transaction.Output.OutputDatum decodeDatumOption(CborReader r, boolean atRest) {
    // BEAN-AR-20260818-11: this is a CLOSED two-arm union, not "0 means hash, anything else means
    // inline". Upstream at bean's pinned cardano-ledger rev 9edd1c66
    // (eras/conway/impl/cddl/data/conway.cddl:204, identical in babbage.cddl:159 and dijkstra):
    //
    //     datum_option = [0, hash32 // 1, data]
    //
    // Both the arity and the tag domain are part of it. Accepting `[5, <arbitrary>]` as an inline
    // datum — or a 3-element array — admits an output the network rejects, on a field the peer
    // controls, which is an accept-vs-reject divergence rather than mere leniency.
    // Either spelling, as decodeRecordSum "Datum" / Summands "Datum" (Plutus/Data.hs:303-319): a
    // definite header must declare 2 elements, an indefinite one must break right after them.
    long arity = r.readArrayHeader(); // [tag, value]; -1 => indefinite
    if (arity >= 0 && arity != 2) {
      throw new IllegalStateException("datum_option must be a 2-element array, got " + arity);
    }
    long tag = r.readUInt();
    if (tag != 0 && tag != 1) {
      throw new IllegalStateException(
          "datum_option tag must be 0 (hash) or 1 (inline), got " + tag);
    }
    if (tag == 0) {
      byte[] datumHash = bytes(r.readByteString());
      // The datum hash is hash32 (exactly 32 bytes); cardano-node's Hash decoder rejects any other
      // length (never truncates — the Poison-Piggy class). Found by the tx-fuzzer.
      if (datumHash.length != 32) {
        throw new TxFieldRefused(
            "output datum hash must be 32 bytes (hash32), got " + datumHash.length);
      }
      RecordFraming.end(r, arity, 2);
      return new Transaction.Output.OutputDatum(datumHash, null);
    }
    // tag 1: inline datum, wrapped #6.24(bytes .cbor plutus_data); unwrap to the inner plutus_data.
    // ZD124: the wrapper is mandatory. `data = #6.24(bytes .cbor plutus_data)` is read by
    // `decodeNestedCborBytes`, which fails on any item that is not tag 24 (cardano-ledger 9df9f98c,
    // Plutus/Data.hs:303-319); the transaction-part walk refuses a bare datum too
    // (TxPartGrammar), and this typed reader must not be the laxer of the two.
    // A stored output was accepted earlier, by this or another reader, so the at-rest read keeps
    // taking what it finds, as it does for a script_ref it cannot read.
    if (r.peekMajorType() != 6 && !atRest) {
      throw new TxFieldRefused("inline datum is not #6.24(bytes): a tag 24 is required");
    }
    byte[] inline = r.peekMajorType() == 6 ? bytes(r.readCborInCbor()) : bytes(r.readRawItem());
    RecordFraming.end(r, arity, 2);
    return new Transaction.Output.OutputDatum(null, inline);
  }

  /**
   * A decoded {@code script_ref}: the {@code plutus} script (for phase-2 — {@code null} for a
   * native timelock, which is not a phase-2 validator) and its {@code hash} (the address
   * credential, for <em>any</em> script type — the Plutus {@code ScriptContext}'s {@code
   * TxOut.referenceScript} field is a {@code Maybe ScriptHash} that carries native scripts too).
   * Both {@code null} when the {@code script_ref} could not be parsed.
   */
  private record RefScript(
      WitnessSet.PlutusScript plutus, WitnessSet.NativeScriptWitness nativeScript, byte[] hash) {
    static final RefScript NONE = new RefScript(null, null, null);
  }

  /**
   * Decode a Conway TxOut reference script (key 3): {@code script_ref = #6.24(bytes .cbor script)}
   * where {@code script = [0, native_script] / [1, plutus_v1] / [2, plutus_v2] / [3, plutus_v3]}
   * (and {@code [4, plutus_v4]} in Dijkstra). Note the second element differs by type: a native
   * script (0) is an inline CBOR <b>array</b> (its serialization IS the {@code native_script}),
   * whereas Plutus (1-4) is a {@code bytes} holding the {@code plutus_vN} value. Returns the Plutus
   * script (hashed/decoded exactly like a witness script) — {@code null} for a native (timelock)
   * reference script — alongside the script hash for any type. The hash is {@code Blake2b-224(byte
   * (type) ‖ scriptBytes)}: the {@code type} field doubles as the language/native tag, so the one
   * formula covers native (0, over the native script's CBOR) and Plutus (1-4, over the {@code
   * plutus_vN} bytes), matching {@link WitnessSet.PlutusScript#scriptHash()} and {@link
   * NativeScript#scriptHash()}.
   *
   * <p>The content is read as {@code decodeCIC "Script"} reads it (cardano-ledger {@code
   * a8202cd7f3}, {@code Babbage/TxOut.hs:640, :657-660, :769-776}; {@code Binary/Decoding.hs:
   * 120-126}; {@code Alonzo/Scripts.hs:695-702, :728-759}): a record of exactly two fields, a type
   * of 0..4, and no byte after the script. A script that does not read throws (the transaction-part
   * walk has already refused it on every wire, block and forge path, so this is the typed read's
   * own check). The typed reader does not model the Dijkstra guard script (native tag 6): for it it
   * carries the hash and no script. A type-4 script is a PlutusV4 script (X50; {@code
   * Dijkstra/Scripts.hs:471-476}), which only Dijkstra data carries: the walk refuses type 4 below
   * decoder version 12. {@code atRest} is the stored-output read ({@link #decodeTxOutEntry}): it
   * never throws, it returns {@link RefScript#NONE}, and it counts and logs the script it cannot
   * read (the bytes were accepted earlier, by this or by another node).
   */
  /**
   * The mutable per-output decode accumulator: the map-form walk fills it field by field (the
   * single-element capture arrays it replaces cost one allocation per field per output), and the
   * finished output is built from it in one constructor call.
   */
  static final class OutputDecodeState {
    byte[] address;
    Transaction.Value value;
    int valueSize;
    RefScript refScript = RefScript.NONE;
    Transaction.Output.OutputDatum datum;
    int seenKeys;
    int refScriptSize;
  }

  private static RefScript decodeReferenceScript(
      MemorySegment inner, boolean atRest, OutputDecodeState state) {
    try {
      return readReferenceScript(inner, atRest, state);
    } catch (RuntimeException unreadable) {
      if (!atRest) {
        throw unreadable;
      }
      noteUnreadableStoredScript(unreadable.toString());
      return RefScript.NONE;
    }
  }

  /** Count a stored script that does not read, and log it (the 1st, 2nd, 4th, 8th ...). */
  private static void noteUnreadableStoredScript(String why) {
    long n = UNREADABLE_STORED_SCRIPTS.incrementAndGet();
    if (Long.bitCount(n) == 1) {
      LOG.log(
          System.Logger.Level.WARNING,
          "stored output holds a script_ref that does not read ({0} so far): {1}",
          n,
          why);
    }
  }

  private static RefScript readReferenceScript(
      MemorySegment inner, boolean atRest, OutputDecodeState state) {
    // The size measure rides the script parse: the whole inner payload until the content bytes
    // are known, then the content alone (the ledger's originalBytes).
    state.refScriptSize = (int) inner.byteSize();
    CborReader sr = new CborReader(inner);
    long head = sr.readArrayHeader(); // [type, script]
    if (sr.peekMajorType() != 0) {
      throw new IllegalStateException("script_ref type is not an unsigned integer");
    }
    // D-REFTYPE: validate the full argument before narrowing (`(int) readUInt()` read 0x1_0000_0000
    // as 0). Upstream (decodeRecordSum) fails anything but 0..3 (4 in Dijkstra: the typed reader
    // has no version, the walk gates it) as `Invalid n`. A stored output keeps its old reading of
    // an unknown type up to 255, the byte the script hash takes: hash carried, no script.
    long rawType = sr.readUInt();
    if (rawType < 0 || rawType > (atRest ? 255 : MAX_SCRIPT_TYPE)) {
      throw new IllegalStateException("unknown script_ref type " + Long.toUnsignedString(rawType));
    }
    if (rawType > MAX_SCRIPT_TYPE) {
      noteUnreadableStoredScript("unknown script_ref type " + rawType);
    }
    int type = (int) rawType;
    // Native (0): the script element is the native_script CBOR array itself — hash over its raw
    // bytes. Plutus (1-4): the element is a bytestring holding the plutus_vN value.
    byte[] scriptBytes = type == 0 ? bytes(sr.readRawItem()) : bytes(sr.readByteString());
    state.refScriptSize = scriptBytes.length;
    if (head >= 0 ? head != 2 : !sr.tryReadBreak()) {
      throw new IllegalStateException("script_ref is not a record of exactly two fields");
    }
    if (sr.hasRemaining()) {
      throw new IllegalStateException("script_ref has bytes after the script (leftover bytes)");
    }
    byte[] tagged = new byte[scriptBytes.length + 1];
    tagged[0] = (byte) type; // 0=native, 1..4=PlutusV1..V4 — the script-hash language tag
    System.arraycopy(scriptBytes, 0, tagged, 1, scriptBytes.length);
    byte[] hash = com.zw3rk.bean.crypto.Blake2b.hash224(tagged);
    // X50: type 4 is PlutusV4. The ledger decodes [4, bytes] as SPlutusV4 from decoder version 12
    // and the Dijkstra era takes it (a8202cd7f3 and d93c6546: Alonzo/Scripts.hs:756,
    // Dijkstra/Scripts.hs:471-476); the walk refuses type 4 below 12, as Conway does.
    WitnessSet.PlutusScript.Language lang =
        switch (type) {
          case 1 -> WitnessSet.PlutusScript.Language.V1;
          case 2 -> WitnessSet.PlutusScript.Language.V2;
          case 3 -> WitnessSet.PlutusScript.Language.V3;
          case 4 -> WitnessSet.PlutusScript.Language.V4;
          default -> null; // 0 = native (timelock): hash carried, no phase-2 script
        };
    WitnessSet.NativeScriptWitness nativeScript = null;
    if (type == 0) {
      NativeScript tree = nativeTreeOrNullForDijkstraOnly(scriptBytes);
      nativeScript =
          tree == null ? null : new WitnessSet.NativeScriptWitness(hash, tree, scriptBytes);
    }
    return new RefScript(
        lang == null ? null : new WitnessSet.PlutusScript(lang, scriptBytes), nativeScript, hash);
  }

  /**
   * The tree of a native reference script. A script the tree decoder cannot build but that the
   * script grammar accepts at the Dijkstra decoder version (the guard script, native tag 6) is
   * valid on the Leios network: it keeps its hash and has no tree. Anything else is malformed and
   * throws.
   */
  private static NativeScript nativeTreeOrNullForDijkstraOnly(byte[] scriptBytes) {
    try {
      return NativeScript.decode(scriptBytes);
    } catch (RuntimeException notATree) {
      byte[] asReference = new byte[scriptBytes.length + 2];
      asReference[0] = (byte) 0x82; // [0, script]
      asReference[1] = 0x00;
      System.arraycopy(scriptBytes, 0, asReference, 2, scriptBytes.length);
      try {
        TxPartGrammar.checkScriptRefContent(asReference, TxEnvelope.DIJKSTRA_DECODER_VERSION);
      } catch (RuntimeException malformed) {
        throw notATree;
      }
      return null;
    }
  }

  private static final System.Logger LOG = System.getLogger(ConwayOutputCodec.class.getName());

  /** Stored outputs whose {@code script_ref} did not read (see {@link #decodeTxOutEntry}). */
  private static final AtomicLong UNREADABLE_STORED_SCRIPTS = new AtomicLong();

  /** The number of stored-output {@code script_ref}s that could not be read since start-up. */
  static long unreadableStoredScripts() {
    return UNREADABLE_STORED_SCRIPTS.get();
  }

  /** The largest script type the typed reader takes: 0 native, 1..3 Plutus V1..V3, 4 Plutus V4. */
  private static final int MAX_SCRIPT_TYPE = 4;

  /**
   * D-TXOUT: the Babbage+ map {@code transaction_output} is a <b>closed</b> sparse map with two
   * required keys, and this decoder used to treat it as open — unknown keys were skipped, a missing
   * address defaulted to {@code new byte[0]} and a missing value to {@code ada(0)}, so {@code {0:
   * addr, 1: 2000000, 9: h'00'}} decoded and bean could admit (and forge) a body the network cannot
   * deserialize.
   *
   * <p>The rule is the decoder's, not the CDDL's. Conway and Dijkstra both reuse {@code
   * BabbageTxOut} ({@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxOut.hs:29}), and {@code
   * decodeTxOut} (cardano-ledger {@code a8202cd7f3}, {@code
   * eras/babbage/impl/src/Cardano/Ledger/Babbage/TxOut.hs:610-665}) selects between two engines
   * that agree on both points: {@code bodyFields n = invalidField n} / {@code decoderByKey … _ ->
   * Nothing} reject an unknown key, and {@code requiredFields = [(0, "addr"), (1, "val")]} fails a
   * body missing either. The table has been 0..3 since Babbage and no later era widens it. A
   * repeated key fails too ({@code decodeRecordNamed} / {@code RecD}, {@code Decoder.hs:1267-1276},
   * {@code Coders.hs:552-571}), tracked here as a bitmask of the seen keys 0..3.
   */
  private static Transaction.Output decodeOutput(
      CborReader r,
      boolean preConway,
      boolean atRest,
      boolean allowEmptyMultiAssetTop,
      int addressVersion,
      OutputDecodeState state) {
    // The output's own wire size (TX-8) spans this whole item; the map and legacy arms fill it
    // from the same start.
    long start = r.position();
    // The map arm is the Haskell token-type dispatch (decodeBabbageTxOut, Babbage/TxOut.hs:554-557
    // at 6176e413): TypeMapLen and TypeMapLenIndef take it; an 8-byte definite head (cborg
    // TypeMapLen64, 0xBB) is not listed and falls to the array arm, which refuses the major
    // mismatch. A major-type check alone would take the map arm for 0xBB.
    if (r.peekMajorType() == 5 && r.peekHeadByte() != 0xBB) { // post-alonzo map form
      // HC2: a repeated field key fails the decode at EVERY decoder version. The version picks
      // upstream's engine only: below 12 the Coders SparseKeyed engine, whose applyField fails
      // `Set.member tag seen` with duplicateKey unconditionally (Coders.hs:565-571, :634-640 at
      // a8202cd7f3 and cardano-ledger-conway-1.22.1.0, which has no other engine), from 12
      // decodeSparseKeyed ("Duplicate field key", Decoder.hs:1267-1276); Babbage/TxOut.hs:614-618.
      // Stored outputs (atRest) were judged when admitted, and bean never throws on data it holds.
      boolean enforceDistinctKeys = !atRest || StrictWireValidation.enforcementConfigured();
      forEachMapEntry(
          r,
          key -> {
            if (enforceDistinctKeys && key >= 0 && key <= 3) {
              if ((state.seenKeys & (1 << key)) != 0) {
                throw new IllegalStateException(
                    "duplicate transaction_output key " + key + " (the TxOut table is 0..3)");
              }
              state.seenKeys |= 1 << key;
            }
            switch (key) {
              case 0 -> state.address = bytes(r.readByteString());
              case 1 -> {
                // Capture the value's serialized byte size for the maxValueSize check (TX-8).
                long valStart = r.position();
                state.value = decodeValue(r, preConway, allowEmptyMultiAssetTop);
                state.valueSize = Math.toIntExact(r.position() - valStart);
              }
              case 2 -> state.datum = decodeDatumOption(r, atRest); // datum hash or inline datum
              case 3 -> {
                // Peel tag 24 + the byte string once: the inner payload feeds both the script
                // decode and the originalBytes size measure, so no second parse ever runs.
                MemorySegment inner = r.readCborInCbor();
                state.refScript =
                    decodeReferenceScript(inner, atRest, state); // the on-chain script
              }
              default ->
                  throw new IllegalStateException(
                      "unknown transaction_output key " + key + " (the TxOut table is 0..3)");
            }
          });
      if (state.address == null) {
        throw new IllegalStateException("transaction_output is missing the required key 0 (addr)");
      }
      requireDecodableAddress(state.address, addressVersion, atRest);
      if (state.value == null) {
        throw new IllegalStateException("transaction_output is missing the required key 1 (val)");
      }
      // The whole-output size (TX-8) and the refScriptSize captured inline at key 3 above
      // ride this same pass — no second parse, no re-wrap by the callers.
      return new Transaction.Output(
          state.address,
          state.value,
          Math.toIntExact(r.position() - start),
          state.valueSize,
          state.refScript.plutus(),
          state.refScript.nativeScript(),
          state.refScript.hash(),
          state.datum,
          state.refScriptSize);
    }
    // legacy array form: [address, value, ?datum_hash] — the optional 3rd element is a datum hash.
    // oldTxOut (Babbage/TxOut.hs:559-582 at a8202cd7f3, :568 at d93c6546) reads 2 or 3 terms,
    // definite or indefinite, the third a DataHash of 32 bytes; "Wrong number of terms in TxOut"
    // and "Excess terms in TxOut" fail the decode of the block. A stored output (atRest) is read
    // as it stands: nothing here throws on data bean already holds.
    long len = r.readArrayHeader();
    if (!atRest && len >= 0 && (len < 2 || len > 3)) {
      throw new TxFieldRefused("legacy output has " + len + " terms, expected 2 or 3");
    }
    byte[] address = bytes(r.readByteString());
    requireDecodableAddress(address, addressVersion, atRest);
    long valStart = r.position();
    Transaction.Value value = decodeValue(r, preConway, allowEmptyMultiAssetTop);
    int rawValueLen = Math.toIntExact(r.position() - valStart);
    Transaction.Output.OutputDatum datum = null;
    if (len < 0) {
      // Indefinite: upstream reads the datum hash iff decodeBreakOr finds no break after the
      // value, then needs the break to close the array.
      if (!r.tryReadBreak()) {
        datum = new Transaction.Output.OutputDatum(legacyDatumHash(r, atRest), null);
        if (atRest) {
          RecordFraming.skipRest(r, len, 3); // AD80: a stored output never throws
        } else if (!r.tryReadBreak()) {
          throw new TxFieldRefused("legacy output has more than 3 terms");
        }
      }
    } else if (len > 2) {
      datum = new Transaction.Output.OutputDatum(legacyDatumHash(r, atRest), null);
      for (long i = 3; i < len; i++) {
        r.skipValue(); // only a stored output reaches here with more than 3 terms
      }
    }
    return new Transaction.Output(
        address,
        value,
        Math.toIntExact(r.position() - start),
        rawValueLen,
        null,
        null,
        null,
        datum,
        state.refScriptSize);
  }

  /**
   * HC2 residual + F4: an output's address is read by upstream's {@code fromCborBothAddr} as part
   * of decoding the output, so an address that decoder cannot read fails the decode of the
   * transaction, with or without the strict-wire switch (cardano-ledger {@code a8202cd7f3} and
   * {@code cardano-ledger-conway-1.22.1.0} ({@code 226b002d5}), {@code Cardano/Ledger/Address.hs}
   * {@code fromCborBothAddr} :459-476 / :459-469 and {@code decodeAddrStateLenientT} :643-675 /
   * :636-668; both pins pick the same three modes).
   *
   * <p>F4 (owner decision 2026-11-16): the mode is the one of the decoder version upstream reads
   * the output at, {@code eraProtVerLow} of the block's or the mempool transaction's era ({@code
   * eraDecoder}, {@code Cardano/Ledger/Core/Era.hs:259-265} at {@code a8202cd7f3}; consensus {@code
   * Shelley/Ledger/Block.hs:328,355} and {@code Mempool.hs:265} at ouroboros-consensus {@code
   * 0ce94ef21}). {@code addressVersion} is that version as {@link #outputAddressVersion} derives
   * it: a Conway or Dijkstra output decodes at 9 or 12 ({@code Internal/Definition/Era.hs:132,140})
   * and is judged at {@value #POST_CONWAY_ADDRESS_VERSION}: no trailing bytes (from v7) and a
   * bounded 32/16/16-bit pointer (from v9) are decode failures, as upstream. A Babbage output
   * decodes at 7 ({@code ProtVerLow BabbageEra = 7}, {@code :124}), where trailing bytes fail and
   * the pointer stays unbounded ({@code fromCborRigorousBothAddr True}); it is judged at {@value
   * #BABBAGE_ADDRESS_VERSION} when the caller knows the block is a Babbage one and {@value
   * #BABBAGE_AT_V7_PROPERTY} is on. Every other pre-Conway output keeps the lenient reading
   * ({@value #PRE_CONWAY_ADDRESS_VERSION}, {@code fromCborBackwardsBothAddr}), which is upstream's
   * below 7 (Shelley to Alonzo, 2..5); real Mary/Alonzo history carries over-wide pointers ({@code
   * Regression_l_net_pointer_address_decode}). Where the decoder stays lenient, the ledger rule
   * {@code LedgerValidator#requireOutputAddress} reads the era's mode with the enacted major: it
   * refuses on the mempool path, but on the block path it refuses only what the older shape check
   * also refuses and merely counts the rest (a Babbage pointer address with trailing bytes) as
   * {@code MonitoredRule.OUTPUT_ADDRESS}, which is off by default.
   *
   * <p>Refused at every version: an empty buffer; a Shelley header with any unused bit {@code
   * 0b1000_1110} set, header {@code 0x82} being a Byron address ({@code headerNonShelleyBits},
   * {@code Address.hs:554-555, :663-666} at {@code a8202cd7f3}, {@code :547-548, :656-659} at
   * {@code 226b002d5}, in all three modes; F4 moved it here from the ledger rule); a Shelley
   * address cut short of its credentials or pointer; a Byron address {@code decodeFull'} refuses (a
   * bad CRC, an attribute map that is not canonical, a network magic that is not a canonical
   * Word32). A stored output ({@code atRest}) was judged when admitted and is read as it stands.
   */
  private static void requireDecodableAddress(byte[] address, int addressVersion, boolean atRest) {
    if (atRest) {
      return;
    }
    String violation = Addresses.outputAddressViolation(address, addressVersion);
    if (violation != null) {
      throw new TxFieldRefused("transaction_output address does not decode: " + violation);
    }
  }

  /**
   * The decoder version the outputs of a transaction body are judged at ({@link
   * #requireDecodableAddress}). {@code eraDecoderVersion} is the version of the body's era when the
   * caller knows it (a block decoded by its era arm, {@code
   * TxPartGrammar.decoderVersionOfBlockArm}: 2 Shelley .. 5 Alonzo, 7 Babbage); {@link
   * TxEnvelope#CONWAY_DECODER_VERSION} stands for "not known" on a pre-Conway body (the era-neutral
   * entries), which keeps the lenient reading.
   *
   * <ul>
   *   <li>Conway and Dijkstra ({@code !preConway}): {@value #POST_CONWAY_ADDRESS_VERSION};
   *   <li>a Babbage body ({@code eraDecoderVersion} 7) with {@code babbageAtV7}: {@value
   *       #BABBAGE_ADDRESS_VERSION};
   *   <li>any other pre-Conway body: {@value #PRE_CONWAY_ADDRESS_VERSION}.
   * </ul>
   */
  static int outputAddressVersion(boolean preConway, int eraDecoderVersion, boolean babbageAtV7) {
    if (!preConway) {
      return POST_CONWAY_ADDRESS_VERSION;
    }
    return babbageAtV7 && eraDecoderVersion == BABBAGE_ADDRESS_VERSION
        ? BABBAGE_ADDRESS_VERSION
        : PRE_CONWAY_ADDRESS_VERSION;
  }

  /**
   * {@link #outputAddressVersion(boolean, int, boolean)} under the configured {@value
   * #BABBAGE_AT_V7_PROPERTY}. The property is read only for a Babbage body, once per body.
   */
  static int outputAddressVersion(boolean preConway, int eraDecoderVersion) {
    boolean babbage = preConway && eraDecoderVersion == BABBAGE_ADDRESS_VERSION;
    return outputAddressVersion(preConway, eraDecoderVersion, babbage && babbageAtV7Configured());
  }

  /**
   * Whether a Babbage block's outputs are judged at {@value #BABBAGE_ADDRESS_VERSION}: {@value
   * #BABBAGE_AT_V7_PROPERTY}, default {@value #BABBAGE_AT_V7_DEFAULT}. Read per call, as {@link
   * StrictWireValidation#enforcementConfigured()} is, so a test can drive both readings.
   */
  static boolean babbageAtV7Configured() {
    return Boolean.parseBoolean(
        System.getProperty(BABBAGE_AT_V7_PROPERTY, Boolean.toString(BABBAGE_AT_V7_DEFAULT)));
  }

  /** The switch of {@link #babbageAtV7Configured()}. */
  static final String BABBAGE_AT_V7_PROPERTY = "cardano.bean.ledger.babbageOutputsAtV7";

  /**
   * On: the count-first scan of real Babbage history found no output the version-7 reading refuses
   * and the lenient one admits (mainnet chunks 3347-6188, PreProd 163-3184, Preview 59-12920).
   * {@code false} restores the lenient reading.
   */
  static final boolean BABBAGE_AT_V7_DEFAULT = true;

  /**
   * The decoder version a pre-Conway output's address is judged at when its era is not Babbage or
   * not known: below Babbage, upstream's lenient {@code fromCborBackwardsBothAddr} (trailing bytes
   * allowed, unbounded pointer).
   */
  static final int PRE_CONWAY_ADDRESS_VERSION = 6;

  /**
   * The decoder version of a Babbage block ({@code eraProtVerLow}): {@code fromCborRigorousBothAddr
   * True}, no trailing bytes, unbounded pointer.
   */
  static final int BABBAGE_ADDRESS_VERSION = 7;

  /**
   * The decoder version a Conway or Dijkstra output's address is judged at: Conway's {@code
   * eraProtVerLow}; Dijkstra's (12) reads the same mode ({@code fromCborRigorousBothAddr False}).
   */
  static final int POST_CONWAY_ADDRESS_VERSION = TxEnvelope.CONWAY_DECODER_VERSION;

  /** The third term of a legacy output: a 32-byte {@code DataHash}; any size for a stored one. */
  private static byte[] legacyDatumHash(CborReader r, boolean atRest) {
    return atRest
        ? bytes(r.readByteString())
        : ConwayCbor.readHash(r, 32, "legacy output datum hash");
  }

  /**
   * D-TXOUT: the {@code [coin, multiasset]} pair's arity is exactly 2 upstream and was unchecked
   * here. {@code decodeValuePair} ({@code eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:306-318})
   * is {@code decodeRecordNamed "MaryValue" (const 2)} at decoder version 12 and {@code decode $
   * RecD MaryValue <! From <! D (decodeMultiAsset …)} below it, and {@code decodeCount (RecD cn) n
   * = decodeRecordNamed "RecD" (const n) …} — so both paths run {@code matchSize} against 2.
   *
   * <p>{@code decodeRecordNamed} reads {@code decodeListLenOrIndef}: a definite length must equal
   * 2, and an <b>indefinite</b> array must break immediately after the second element ("Excess
   * terms in array" otherwise). Both forms are honoured here — refusing the indefinite one would be
   * stricter than the node at the decode step.
   */
  private static Transaction.Value decodeValue(
      CborReader r, boolean preConway, boolean allowEmptyMultiAssetTop) {
    if (r.peekMajorType() == 0) {
      return Transaction.Value.ada(r.readUInt()); // ada-only
    }
    long arity = r.readArrayHeader(); // [coin, multiasset]; -1 => indefinite
    if (arity >= 0 && arity != 2) {
      throw new IllegalStateException(
          "output value must be a 2-element [coin, multiasset] array, got " + arity);
    }
    long coin = r.readUInt();
    MultiAsset multiAsset = decodeMultiAsset(r, false, preConway, allowEmptyMultiAssetTop);
    if (arity < 0 && !r.tryReadBreak()) {
      throw new IllegalStateException(
          "indefinite output value carries more than the 2 [coin, multiasset] elements");
    }
    if (multiAsset.isEmpty()) {
      // Canonically an ada-only value is the bare coin, but some encoders emit the [coin, {}] form
      // with an empty multiasset map — and the Haskell ledger accepts it (such outputs are
      // on-chain,
      // e.g. Preview slot 114551628). Decode it as ada-only rather than rejecting the whole block.
      return Transaction.Value.ada(coin);
    }
    return new Transaction.Value(coin, multiAsset);
  }

  /**
   * A decoded multiasset map key (a policy id or an asset name): the raw bytes with their hash
   * cached. The decoder used to key these maps with {@code ByteBuffer.wrap(...)} — and {@code
   * ByteBuffer.hashCode} walks the bytes through per-byte virtual gets, which was the profile's
   * {@code ByteBuffer.hashCode} slice — while the final {@link AssetId} rehashed the same bytes
   * again. This key hashes once with {@link Arrays#hashCode} at construction; equality is the same
   * content equality {@code ByteBuffer} gave.
   *
   * <p>The numeric hash differs from {@code ByteBuffer.hashCode} by construction. Nothing relies on
   * that value: these keys never escape the decode (only their byte arrays move on into the adopted
   * {@link AssetId}s), so no persisted, hashed or compared form can observe it. The only contract
   * is the standard {@link Object#hashCode} one — equal keys hash equally — which content equality
   * plus {@link Arrays#hashCode} gives.
   */
  private static final class ByteKey {
    private final byte[] bytes;
    private final int hash;

    private ByteKey(byte[] bytes) {
      this.bytes = bytes;
      this.hash = Arrays.hashCode(bytes);
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof ByteKey other && Arrays.equals(bytes, other.bytes);
    }

    @Override
    public int hashCode() {
      return hash;
    }
  }

  /**
   * Decode a multiasset map {@code { policy_id => { asset_name => amount } }}. {@code mint} selects
   * the value domain (M-6): mint amounts are {@code nonZeroInt64} (signed, non-zero); output
   * amounts are {@code positive_coin} (≥ 1). Amounts are read as {@link BigInteger} because an
   * output {@code positive_coin} spans the full unsigned 64-bit range — a signed {@code long} would
   * wrap a value ≥ 2^63 to negative and silently corrupt conservation (H-1). An empty inner asset
   * map is malformed (Conway's CDDL requires at least one asset per policy).
   *
   * <p><b>{@code preConway} selects the value domain.</b> Conway is strict: a 0-quantity
   * <em>output</em> asset is rejected, matching cardano-ledger's Conway {@code decodeValue} →
   * {@code decodePositiveCoin} ("Expected a positive Coin. Got 0"), so bean never admits a
   * 0-quantity Conway output cardano-node rejects. Pre-Conway (Babbage and earlier) decoded amounts
   * with {@code decodeWord64} and then {@code prune}d zeros — and real Mary/Alonzo/Babbage blocks
   * <em>do</em> carry 0-quantity output assets and 0 mint amounts (found while validating mainnet
   * across eras: {@code MultiEraWitnessIT}). With {@code preConway=true} those zero entries (and a
   * policy left empty by pruning) are pruned rather than rejected, so the multi-era validator
   * decodes real pre-Conway blocks; the default ({@code false}) stays Conway-strict. See
   * lode/research/ledger/genesis-replay-snapshot-crosscheck.md.
   */
  static MultiAsset decodeMultiAsset(
      CborReader r, boolean mint, boolean preConway, boolean allowEmptyMultiAssetTop) {
    // Conway is strict (no zero pruning, duplicates rejected): decode straight into the flat
    // value, skipping the intermediate per-policy maps and their repack. The mint and pre-Conway
    // paths keep the lenient shape below.
    if (!preConway) {
      return decodeMultiAssetStrict(r, mint, allowEmptyMultiAssetTop);
    }
    // Pre-sized for the common one-policy output; larger bundles resize as before.
    Map<ByteKey, Map<ByteKey, BigInteger>> policyMap = new LinkedHashMap<>(4);
    int[] outerEntries = {0};
    forEachByteKey(
        r,
        DuplicateKeyPolicy.ALLOW,
        policyId -> {
          outerEntries[0]++;
          // policy_id is a minting-policy script hash — hash28 (exactly 28 bytes). cardano-node's
          // Hash decoder rejects any other length; bean must too, or it admits a value the network
          // rejects at decode (the wrong-length-hash / Poison-Piggy class). Era-invariant, so it
          // also holds for the multi-era replay path.
          if (policyId.length != 28) {
            throw new TxFieldRefused(
                "multiasset policy_id must be 28 bytes (hash28), got " + policyId.length);
          }
          // A repeated policy overwrites the earlier inner map via the put below, exactly as
          // before: this path runs only with preConway=true (the strict path rejects duplicates),
          // so no seen-set is kept.
          ByteKey policyKey = new ByteKey(policyId);
          Map<ByteKey, BigInteger> innerMap = new LinkedHashMap<>(4);
          forEachByteKey(
              r,
              DuplicateKeyPolicy.ALLOW,
              assetName -> {
                // asset_name = bytes .size (0..32); a longer name is off-grammar (the ledger
                // rejects it). Found by the tx-fuzzer (lode/research/fuzzing/).
                if (assetName.length > 32) {
                  throw new TxFieldRefused(
                      "multiasset asset_name must be at most 32 bytes, got " + assetName.length);
                }
                BigInteger amount = r.readBigInteger();
                requireAmountDomain(amount, mint, preConway);
                // A repeated asset overwrites the earlier amount via the put, exactly as before:
                // on this path duplicates are the node's fold, not a rejection.
                innerMap.put(new ByteKey(assetName), amount);
              });
          // A policy whose assets were all pruned to nothing is fine pre-Conway (it pruned to
          // empty); Conway's CDDL requires at least one asset per policy, so an empty map is
          // malformed there — enforced on the strict path, which alone runs with preConway=false.
          policyMap.put(policyKey, innerMap);
        });
    // CBOR-35: at decoder version 12+ (Dijkstra, !allowEmptyMultiAssetTop) an output value's
    // outer multiasset map must be non-empty — upstream `decodeMultiAsset` fails `[coin, {}]`
    // with "Empty Assets are not allowed" (Mary/Value.hs:334-353). The mint domain (mint == true)
    // is exempt: an empty mint map is the common "no mint" case.
    if (!mint && !allowEmptyMultiAssetTop && outerEntries[0] == 0) {
      throw new CborException("Empty Assets are not allowed");
    }
    Map<AssetId, BigInteger> quantities = new HashMap<>(4);
    Set<ByteKey> nonEmptyPolicies = new HashSet<>(4);
    for (var policyEntry : policyMap.entrySet()) {
      byte[] policyId = policyEntry.getKey().bytes;
      for (var assetEntry : policyEntry.getValue().entrySet()) {
        BigInteger amount = assetEntry.getValue();
        if (amount.signum() != 0) {
          // Both arrays are fresh per-callback decoder copies: adopted, not cloned again. One
          // policy's ids share its policyId array — safe, it is never mutated afterwards.
          quantities.put(AssetId.adopt(policyId, assetEntry.getKey().bytes), amount);
          nonEmptyPolicies.add(policyEntry.getKey());
        }
      }
    }
    // CBOR-35 / FEE-09 / RUL-26: upstream `isMultiAssetSmallEnough` decoder check
    // (Mary/Value.hs:341, 743-745) — 44 bytes per asset plus 28 bytes per policy, bounded by
    // a Word16 representation.
    long repOverhead = 44L * quantities.size() + 28L * nonEmptyPolicies.size();
    if (repOverhead > 65535L) {
      throw new CborException("MultiAsset exceeds max representation overhead: " + repOverhead);
    }
    return MultiAsset.copyOf(quantities);
  }

  /**
   * The Conway-strict half of {@link #decodeMultiAsset}: amounts are never zero here (the domain
   * check rejects them), so every decoded policy is non-empty and the duplicate-policy rule is
   * exactly "already in {@code nonEmptyPolicies}". Policies and assets accumulate straight into the
   * flat value: no per-policy map, no seen-set, no repack — the same verdicts, the same messages,
   * in the same encounter order.
   */
  private static MultiAsset decodeMultiAssetStrict(
      CborReader r, boolean mint, boolean allowEmptyMultiAssetTop) {
    // Pre-sized for the common one-policy/one-asset output; larger bundles resize as before.
    Map<AssetId, BigInteger> quantities = new HashMap<>(4);
    Set<ByteKey> nonEmptyPolicies = new HashSet<>(4);
    forEachByteKey(
        r,
        DuplicateKeyPolicy.ALLOW,
        policyId -> {
          // policy_id is a minting-policy script hash — hash28 (exactly 28 bytes). cardano-node's
          // Hash decoder rejects any other length; bean must too, or it admits a value the network
          // rejects at decode (the wrong-length-hash / Poison-Piggy class). Era-invariant, so it
          // also holds for the multi-era replay path.
          if (policyId.length != 28) {
            throw new TxFieldRefused(
                "multiasset policy_id must be 28 bytes (hash28), got " + policyId.length);
          }
          if (!nonEmptyPolicies.add(new ByteKey(policyId))) {
            throw new CborException("duplicate PolicyID in multiasset map");
          }
          // An empty asset map adds nothing: compare the flat value's size before and after.
          int assetsBefore = quantities.size();
          forEachByteKey(
              r,
              DuplicateKeyPolicy.ALLOW,
              assetName -> {
                // asset_name = bytes .size (0..32); a longer name is off-grammar (the ledger
                // rejects it). Found by the tx-fuzzer (lode/research/fuzzing/).
                if (assetName.length > 32) {
                  throw new TxFieldRefused(
                      "multiasset asset_name must be at most 32 bytes, got " + assetName.length);
                }
                BigInteger amount = r.readBigInteger();
                requireAmountDomain(amount, mint, false);
                // Both arrays are fresh per-callback decoder copies: adopted, not cloned again.
                AssetId id = AssetId.adopt(policyId, assetName);
                if (quantities.put(id, amount) != null) {
                  throw new CborException("duplicate AssetName in multiasset map");
                }
              });
          // Conway's CDDL requires at least one asset per policy, so an empty map is malformed
          // there (no pruning exists on this path to empty one).
          if (quantities.size() == assetsBefore) {
            throw new IllegalStateException(
                "native-asset policy with an empty asset map is malformed");
          }
        });
    // CBOR-35: at decoder version 12+ (Dijkstra, !allowEmptyMultiAssetTop) an output value's
    // outer multiasset map must be non-empty — upstream `decodeMultiAsset` fails `[coin, {}]`
    // with "Empty Assets are not allowed" (Mary/Value.hs:334-353). The mint domain (mint == true)
    // is exempt: an empty mint map is the common "no mint" case.
    if (!mint && !allowEmptyMultiAssetTop && nonEmptyPolicies.isEmpty()) {
      throw new CborException("Empty Assets are not allowed");
    }
    // CBOR-35 / FEE-09 / RUL-26: upstream `isMultiAssetSmallEnough` decoder check
    // (Mary/Value.hs:341, 743-745) — 44 bytes per asset plus 28 bytes per policy, bounded by
    // a Word16 representation. Every strict policy is non-empty by construction.
    long repOverhead = 44L * quantities.size() + 28L * nonEmptyPolicies.size();
    if (repOverhead > 65535L) {
      throw new CborException("MultiAsset exceeds max representation overhead: " + repOverhead);
    }
    return MultiAsset.copyOf(quantities);
  }

  private static final BigInteger MIN_INT64 = BigInteger.valueOf(Long.MIN_VALUE);
  private static final BigInteger MAX_INT64 = BigInteger.valueOf(Long.MAX_VALUE);

  /**
   * Enforce the CDDL amount domain: mint amounts are nonZeroInt64, output amounts are ≥ 1 (M-6).
   */
  private static void requireAmountDomain(BigInteger amount, boolean mint, boolean preConway) {
    if (mint) {
      if (amount.compareTo(MIN_INT64) < 0 || amount.compareTo(MAX_INT64) > 0) {
        throw new CborException("mint amount outside signed Int64 range: " + amount);
      }
      if (!preConway && amount.signum() == 0) {
        throw new IllegalStateException("mint amount must be non-zero (nonZeroInt64)");
      }
    } else if (preConway ? amount.signum() < 0 : amount.signum() <= 0) {
      throw new IllegalStateException(
          "output asset amount must be >= 1 (positive_coin), was " + amount);
    }
  }
}
