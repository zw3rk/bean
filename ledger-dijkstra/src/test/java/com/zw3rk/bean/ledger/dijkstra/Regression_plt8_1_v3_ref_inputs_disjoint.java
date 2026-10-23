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
package com.zw3rk.bean.ledger.dijkstra;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.HardForkApplyTxErrCodec;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.ScriptContextBuilder;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.dijkstra.DijkstraPhase2.CollectError;
import com.zw3rk.bean.ledger.dijkstra.DijkstraPhase2.CollectFailure;
import com.zw3rk.bean.ledger.dijkstra.DijkstraPhase2.Result;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * PLT8-1: a PlutusV3 script context whose transaction spends an input that is also a reference
 * input fails translation with {@code ReferenceInputsNotDisjointFromInputs} (Conway {@code
 * ContextError} tag 15) whenever {@code protocolMajor >= 11} — and unconditionally in Dijkstra,
 * where the top-level context always translates at PV 12 or later. The Dijkstra envelope wraps it
 * as {@code [16, [15, nonEmptySet<TxIn>]]}.
 *
 * <p>(-) cases fail before the fix (the overlap is silently accepted) and pass after; (+) cases
 * hold on both.
 */
final class Regression_plt8_1_v3_ref_inputs_disjoint {

  private static final HexFormat HEX = HexFormat.of();

  private static final String ALWAYS_SUCCEEDS_V3 =
      "58ab0101009800aab9daba2ab9aaab9eaba1ab9c48888889660026464b30013370e90011804800c4cc00888c8c"
          + "94cd4d6600266e1d2000001891909118010019805000c56600266e1d200200189091000c5900b2016300a00221"
          + "4a02944c030004dd518038009803000c528a00e37546a66002446464253001005801c009001180398050011803"
          + "00098029baa0022220012233002300500130080018a4d1326330024901035054350049900501";

  private static final WitnessSet.PlutusScript SUCCEEDS_V3 =
      new WitnessSet.PlutusScript(
          WitnessSet.PlutusScript.Language.V3, HEX.parseHex(ALWAYS_SUCCEEDS_V3));

  private static final byte[] TXID_1 = filled(32, 0xa1);
  private static final byte[] KH_K = filled(28, 0x11);
  private static final byte[] KH_B = filled(28, 0x12);
  private static final byte[] REDEEMER = {0x00}; // I 0
  private static final long MEM = 14_000_000L;
  private static final long STEPS = 10_000_000_000L;
  private static final SlotTime SLOTS = SlotTime.of(1_782_864_000_000L, 0);

  private static byte[] filled(int n, int v) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) v);
    return a;
  }

  private static ProtocolParams pparams() {
    long[] v3 =
        CostModelFromFlat.flatten(
            PlutusLanguage.PLUTUS_V3, CostModelFromFlat.CostModelTemplate.VARIANT_E);
    Map<Integer, long[]> models = new HashMap<>();
    models.put(CostModels.PLUTUS_V3, v3);
    models.put(CostModels.PLUTUS_V4, v3.clone());
    return new ProtocolParams(
        0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, 0, 0, 0, new CostModels(models));
  }

  private static Map<Transaction.Input, UtxoEntry> utxo() {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    for (int ix = 0; ix < 2; ix++) {
      utxo.put(
          new Transaction.Input(TXID_1, ix),
          new UtxoEntry(
              5_000_000,
              Credential.keyHash(KH_K),
              null,
              MultiAsset.EMPTY,
              null,
              null,
              null,
              null,
              0));
    }
    return utxo;
  }

  private static byte[] encoded(java.util.function.Consumer<CborWriter> write) {
    CborWriter w = new CborWriter();
    write.accept(w);
    return w.toByteArray();
  }

  private static byte[] map(Map<Integer, byte[]> fields) {
    CborWriter w = new CborWriter().writeMapHeader(fields.size());
    for (Map.Entry<Integer, byte[]> e : new TreeMap<>(fields).entrySet()) {
      w.writeUInt(e.getKey()).writeEncoded(e.getValue());
    }
    return w.toByteArray();
  }

  private static byte[] inputs(int ix) {
    return encoded(
        w ->
            w.writeTag(258)
                .writeArrayHeader(1)
                .writeArrayHeader(2)
                .writeBytes(TXID_1)
                .writeUInt(ix));
  }

  private static byte[] outputs() {
    byte[] address = new byte[29];
    address[0] = 0x60;
    System.arraycopy(KH_B, 0, address, 1, 28);
    return encoded(
        w ->
            w.writeArrayHeader(1)
                .writeMapHeader(2)
                .writeUInt(0)
                .writeBytes(address)
                .writeUInt(1)
                .writeUInt(1_000_000));
  }

  private static byte[] scripts(WitnessSet.PlutusScript script) {
    return encoded(w -> w.writeTag(258).writeArrayHeader(1).writeBytes(script.cbor()));
  }

  /** A witness set with one mint redeemer and one V3 script (key 7). */
  private static byte[] witnessSet() {
    Map<Integer, byte[]> f = new HashMap<>();
    f.put(
        5,
        encoded(
            w ->
                w.writeMapHeader(1)
                    .writeArrayHeader(2)
                    .writeUInt(1)
                    .writeUInt(0)
                    .writeArrayHeader(2)
                    .writeEncoded(REDEEMER)
                    .writeArrayHeader(2)
                    .writeUInt(MEM)
                    .writeUInt(STEPS)));
    f.put(7, scripts(SUCCEEDS_V3));
    return map(f);
  }

  /** A top-level V3 mint: one key-locked input, one output, a fee, a mint, plus {@code extra}. */
  private static byte[] mintTransaction(Map<Integer, byte[]> extra) {
    Map<Integer, byte[]> body = new HashMap<>();
    body.put(0, inputs(0));
    body.put(1, outputs());
    body.put(2, encoded(w -> w.writeUInt(200_000)));
    body.put(
        9,
        encoded(
            w ->
                w.writeMapHeader(1)
                    .writeBytes(SUCCEEDS_V3.scriptHash())
                    .writeMapHeader(1)
                    .writeBytes(new byte[] {'t'})
                    .writeUInt(1)));
    body.putAll(extra);
    return encoded(
        w -> w.writeArrayHeader(3).writeEncoded(map(body)).writeEncoded(witnessSet()).writeNull());
  }

  private static Result evaluate(byte[] tx) {
    DijkstraTx.DecodedTransaction decoded = DijkstraTx.decodeTransaction(tx, LeiosPrototype.W42);
    return DijkstraPhase2.evaluate(decoded, utxo(), pparams(), SLOTS, 12);
  }

  /**
   * (-) A top-level PlutusV3 mint that spends input {@code [TXID_1, 0]} while also holding it as a
   * reference input (body key 18) is a {@code BadTranslation}: Dijkstra context error 16 around
   * Conway context error 15, and nothing runs.
   */
  @Test
  void overlappingReferenceInputIsBadTranslation16() {
    Result result = evaluate(mintTransaction(Map.of(18, inputs(0))));
    assertFalse(result.valid(), () -> result.collectErrors() + " " + result.runs());
    assertEquals(List.of(), result.runs());
    CollectError error = result.collectErrors().getFirst();
    assertEquals(CollectFailure.BAD_TRANSLATION, error.failure());
    assertEquals(WitnessSet.Redeemer.Tag.MINT, error.tag());
    assertEquals(OptionalInt.of(16), error.contextErrorTag());
    assertTrue(error.detail().startsWith("ReferenceInputsNotDisjointFromInputs"), error.detail());
    assertDisjointRefInputsCbor(error.contextErrorCbor().orElseThrow());
  }

  /** The {@code [16, [15, 258([[txid, index]])]]} envelope around the overlapping input. */
  private static void assertDisjointRefInputsCbor(byte[] cbor) {
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    assertEquals(2, r.readArrayHeader());
    assertEquals(16, r.readUInt());
    assertEquals(2, r.readArrayHeader());
    assertEquals(15, r.readUInt());
    r.readTag(); // 258 (set)
    assertEquals(1, r.readArrayHeader());
    assertEquals(2, r.readArrayHeader()); // TxIn
    assertArrayEquals(TXID_1, CborSegments.bytes(r.readByteString()));
    assertEquals(0, r.readUInt());
    assertFalse(r.hasRemaining());
  }

  /** (+) The same mint without the overlap runs and passes, as before. */
  @Test
  void disjointReferenceInputsRun() {
    Result result = evaluate(mintTransaction(Map.of()));
    assertTrue(result.valid(), () -> result.collectErrors() + " " + result.runs());
    assertEquals(1, result.runs().size());
  }

  /** (+) A disjoint reference input runs and passes, as before. */
  @Test
  void disjointReferenceInputRuns() {
    Result result = evaluate(mintTransaction(Map.of(18, inputs(1))));
    assertTrue(result.valid(), () -> result.collectErrors() + " " + result.runs());
  }

  /**
   * (-) The typed {@code conwayContextError} arm encodes {@code
   * ReferenceInputsNotDisjointFromInputs} as Conway context error tag 15, and {@code
   * readConwayContextError} decodes it back.
   */
  @Test
  void typedContextErrorRoundTripsTag15() {
    Transaction.Input overlap = new Transaction.Input(filled(32, 0x07), 3);
    ScriptContextBuilder.ContextError ctxErr =
        ScriptContextBuilder.ContextError.referenceInputsNotDisjointFromInputs(List.of(overlap));
    assertEquals(
        ScriptContextBuilder.ContextError.Reason.REFERENCE_INPUTS_NOT_DISJOINT_FROM_INPUTS,
        ctxErr.reason());
    assertEquals(List.of(overlap), ctxErr.nonDisjointRefInputs());

    ValidationException failure =
        new ValidationException("CollectErrors", WitnessSet.PlutusScript.Language.V3, ctxErr);
    Optional<ConwayApplyTxErr> modelled =
        HardForkApplyTxErrCodec.conwayContextError(failure, null, null);
    assertTrue(modelled.isPresent());
    byte[] payload = ((ConwayApplyTxErr.BadTranslation) modelled.get()).contextError();
    Optional<ScriptContextBuilder.ContextError> decoded =
        HardForkApplyTxErrCodec.readConwayContextError(
            new CborReader(MemorySegment.ofArray(payload)));
    assertTrue(decoded.isPresent());
    assertEquals(ctxErr.reason(), decoded.get().reason());
    assertEquals(1, decoded.get().nonDisjointRefInputs().size());
    assertArrayEquals(overlap.txId(), decoded.get().nonDisjointRefInputs().getFirst().txId());
    assertEquals(overlap.index(), decoded.get().nonDisjointRefInputs().getFirst().index());
  }

  /**
   * (-) The message form of the same failure decodes through the added {@code
   * conwayContextErrorFromDetail} arm; other tags still read as empty.
   */
  @Test
  void messageContextErrorRoundTripsTag15() {
    String detail = HEX.formatHex(filled(32, 0x07)) + "#3";
    Optional<ConwayApplyTxErr> modelled =
        HardForkApplyTxErrCodec.conwayContextError(
            "CollectErrors [BadTranslation (ReferenceInputsNotDisjointFromInputs: "
                + detail
                + ")] for the PlutusV3 script",
            null,
            null);
    assertTrue(modelled.isPresent());
    byte[] payload = ((ConwayApplyTxErr.BadTranslation) modelled.get()).contextError();
    Optional<ScriptContextBuilder.ContextError> decoded =
        HardForkApplyTxErrCodec.readConwayContextError(
            new CborReader(MemorySegment.ofArray(payload)));
    assertTrue(decoded.isPresent());
    assertEquals(
        ScriptContextBuilder.ContextError.Reason.REFERENCE_INPUTS_NOT_DISJOINT_FROM_INPUTS,
        decoded.get().reason());
    assertArrayEquals(filled(32, 0x07), decoded.get().nonDisjointRefInputs().getFirst().txId());
  }

  /** (+) A tag-8 context error and an empty failure list are not tag 15. */
  @Test
  void readConwayContextErrorRejectsOtherShapes() {
    byte[] tag8 =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(8)
            .writeArrayHeader(2)
            .writeUInt(7)
            .writeText("past horizon")
            .toByteArray();
    assertEquals(
        Optional.empty(),
        HardForkApplyTxErrCodec.readConwayContextError(
            new CborReader(MemorySegment.ofArray(tag8))));
    assertEquals(
        Optional.empty(),
        HardForkApplyTxErrCodec.readConwayContextError(
            new CborReader(MemorySegment.ofArray(new byte[] {(byte) 0x80}))));
  }
}
