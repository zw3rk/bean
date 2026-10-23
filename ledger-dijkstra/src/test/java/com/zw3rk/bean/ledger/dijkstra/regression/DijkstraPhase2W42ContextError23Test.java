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
package com.zw3rk.bean.ledger.dijkstra.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxLevels;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * W42 context error 23. While W42 is not armed, {@code RequiredTopLevelGuardsNotSupported} stays
 * the W41 map of credential to {@code StrictMaybe Data}. Once {@link LeiosPrototype#active()} is
 * W42, the payload is the set of those credentials (tag 258), and the datum is dropped.
 * cardano-ledger {@code 9df9f98c} {@code Dijkstra/TxInfo.hs}.
 */
final class DijkstraPhase2W42ContextError23Test {

  private static final HexFormat HEX = HexFormat.of();

  /** {@code alwaysSucceedsNoDatum SPlutusV3} ({@code Examples.hs:82-87}). */
  private static final WitnessSet.PlutusScript SUCCEEDS_V3 =
      new WitnessSet.PlutusScript(
          WitnessSet.PlutusScript.Language.V3,
          HEX.parseHex(
              "58ab0101009800aab9daba2ab9aaab9eaba1ab9c48888889660026464b30013370e90011804800c4cc00"
                  + "888c8c94cd4d6600266e1d2000001891909118010019805000c56600266e1d200200189091000c"
                  + "5900b2016300a002214a02944c030004dd518038009803000c528a00e37546a660024464642530"
                  + "01005801c00900118039805001180300098029baa0022220012233002300500130080018a4d132"
                  + "6330024901035054350049900501"));

  private static final byte[] SEED_A = filled(32, 0x31);
  private static final byte[] VKEY_A = Ed25519.derivePublicKey(SEED_A);
  private static final byte[] KH_A = Blake2b.hash224(VKEY_A);
  private static final byte[] KH_B = filled(28, 0x12);
  private static final byte[] SH_X = filled(28, 0x2f);
  private static final byte[] TXID_1 = filled(32, 0xa1);
  private static final byte[] REDEEMER = {0x00};
  private static final long MEM = 14_000_000L;
  private static final long STEPS = 10_000_000_000L;

  @AfterEach
  void resetArm() {
    System.clearProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42);
    LeiosPrototype.resetForTesting();
    TxLevelProjection.resetForTesting();
  }

  /** (−) Unarmed: the same guards still answer the W41 map, datum included. */
  @Test
  void unarmedKeepsTheCredentialToDatumMap() {
    System.clearProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42);
    LeiosPrototype.resetForTesting();
    assertArrayEquals(w41Map(), contextError());
  }

  /**
   * (+) Armed W42: tag 23 is the set of credentials, script before key, and the datum is not on the
   * wire.
   */
  @Test
  void armedW42AnswersTheCredentialSet() {
    System.setProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42, "true");
    LeiosPrototype.arm(LeiosPrototype.W42);
    byte[] answered = contextError();
    assertArrayEquals(w42Set(), answered);
    assertFalse(Arrays.equals(w41Map(), answered));
  }

  private static byte[] contextError() {
    Map<Integer, byte[]> body = baseTopBody(4_800_000L, 200_000L);
    body.put(
        9,
        cbor(
            w ->
                w.writeMapHeader(1)
                    .writeBytes(SUCCEEDS_V3.scriptHash())
                    .writeMapHeader(1)
                    .writeBytes(new byte[] {'t'})
                    .writeUInt(1)));
    body.put(
        24,
        cbor(
            w ->
                w.writeMapHeader(2)
                    .writeArrayHeader(2)
                    .writeUInt(0)
                    .writeBytes(KH_A)
                    .writeNull()
                    .writeArrayHeader(2)
                    .writeUInt(1)
                    .writeBytes(SH_X)
                    .writeUInt(7)));
    Mempool.Rejected rejected =
        assertInstanceOf(
            Mempool.Rejected.class, newW41Mempool(baseUtxo()).admit(signedTx(body, SUCCEEDS_V3)));
    ConwayApplyTxErr.BadTranslation translation =
        assertInstanceOf(
            ConwayApplyTxErr.BadTranslation.class, rejected.structured().orElseThrow());
    return translation.contextError();
  }

  /**
   * Ord Credential: ScriptHashObj before KeyHashObj. StrictMaybe Data is {@code [7]} and {@code
   * []}.
   */
  private static byte[] w41Map() {
    return cbor(
        w ->
            w.writeArrayHeader(2)
                .writeUInt(23)
                .writeMapHeader(2)
                .writeArrayHeader(2)
                .writeUInt(1)
                .writeBytes(SH_X)
                .writeArrayHeader(1)
                .writeUInt(7)
                .writeArrayHeader(2)
                .writeUInt(0)
                .writeBytes(KH_A)
                .writeArrayHeader(0));
  }

  /** Tag 258 set of the same credentials. The datum {@code 7} is not encoded. */
  private static byte[] w42Set() {
    return cbor(
        w ->
            w.writeArrayHeader(2)
                .writeUInt(23)
                .writeTag(258)
                .writeArrayHeader(2)
                .writeArrayHeader(2)
                .writeUInt(1)
                .writeBytes(SH_X)
                .writeArrayHeader(2)
                .writeUInt(0)
                .writeBytes(KH_A));
  }

  private static byte[] filled(int n, int v) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) v);
    return a;
  }

  private static byte[] cbor(Consumer<CborWriter> fn) {
    CborWriter w = new CborWriter();
    fn.accept(w);
    return w.toByteArray();
  }

  private static byte[] map(Map<Integer, byte[]> fields) {
    return cbor(
        w -> {
          w.writeMapHeader(fields.size());
          for (Map.Entry<Integer, byte[]> e : new TreeMap<>(fields).entrySet()) {
            w.writeUInt(e.getKey()).writeEncoded(e.getValue());
          }
        });
  }

  private static ProtocolParams pparams() {
    long[] v3 =
        CostModelFromFlat.flatten(
            PlutusLanguage.PLUTUS_V3, CostModelFromFlat.CostModelTemplate.VARIANT_E);
    Map<Integer, long[]> models = new HashMap<>();
    models.put(CostModels.PLUTUS_V3, v3);
    return new ProtocolParams(
        0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, 0, 0, 0, new CostModels(models));
  }

  private static Map<Transaction.Input, UtxoEntry> baseUtxo() {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    for (int ix = 0; ix < 3; ix++) {
      utxo.put(
          new Transaction.Input(TXID_1, ix),
          new UtxoEntry(
              5_000_000L,
              Credential.keyHash(KH_A),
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

  private static Mempool newW41Mempool(Map<Transaction.Input, UtxoEntry> utxo) {
    TxLevelProjection.resetForTesting();
    TxLevelProjection.arm(DijkstraTxLevels.of(LeiosPrototype.W42));
    Mempool mempool = new Mempool(utxo, pparams(), -1, 1_000_000L);
    mempool.setDijkstraTip(() -> true);
    return mempool;
  }

  private static byte[] signWitness(byte[] txId) {
    return cbor(
        w -> w.writeArrayHeader(2).writeBytes(VKEY_A).writeBytes(Ed25519.sign(SEED_A, txId)));
  }

  private static byte[] signedTx(Map<Integer, byte[]> bodyFields, WitnessSet.PlutusScript script) {
    byte[] redeemersCbor =
        cbor(
            w -> {
              w.writeMapHeader(1);
              w.writeArrayHeader(2).writeUInt(1).writeUInt(0);
              w.writeArrayHeader(2).writeEncoded(REDEEMER);
              w.writeArrayHeader(2).writeUInt(MEM).writeUInt(STEPS);
            });
    Map<Integer, byte[]> effectiveBody = new HashMap<>(bodyFields);
    byte[] sdh =
        com.zw3rk.bean.ledger.conway.ScriptIntegrity.scriptDataHash(
                redeemersCbor,
                null,
                com.zw3rk.bean.ledger.conway.ScriptIntegrity.languageViews(
                    Map.of(
                        script.language(),
                        pparams().costModels().forLanguage(CostModels.PLUTUS_V3).orElseThrow())))
            .orElseThrow();
    effectiveBody.put(11, cbor(w -> w.writeBytes(sdh)));
    byte[] rawBody = map(effectiveBody);
    byte[] txId = Blake2b.hash256(rawBody);
    Map<Integer, byte[]> ws = new HashMap<>();
    ws.put(0, cbor(w -> w.writeTag(258).writeArrayHeader(1).writeEncoded(signWitness(txId))));
    ws.put(5, redeemersCbor);
    ws.put(7, cbor(w -> w.writeTag(258).writeArrayHeader(1).writeBytes(script.cbor())));
    return cbor(w -> w.writeArrayHeader(3).writeEncoded(rawBody).writeEncoded(map(ws)).writeNull());
  }

  private static Map<Integer, byte[]> baseTopBody(long outputCoin, long fee) {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(KH_B, 0, addr, 1, 28);
    Map<Integer, byte[]> f = new HashMap<>();
    f.put(
        0,
        cbor(
            w ->
                w.writeTag(258)
                    .writeArrayHeader(1)
                    .writeArrayHeader(2)
                    .writeBytes(TXID_1)
                    .writeUInt(0)));
    f.put(
        1,
        cbor(
            w ->
                w.writeArrayHeader(1)
                    .writeMapHeader(2)
                    .writeUInt(0)
                    .writeBytes(addr)
                    .writeUInt(1)
                    .writeUInt(outputCoin)));
    f.put(2, cbor(w -> w.writeUInt(fee)));
    f.put(
        13,
        cbor(
            w ->
                w.writeTag(258)
                    .writeArrayHeader(1)
                    .writeArrayHeader(2)
                    .writeBytes(TXID_1)
                    .writeUInt(2)));
    return f;
  }
}
