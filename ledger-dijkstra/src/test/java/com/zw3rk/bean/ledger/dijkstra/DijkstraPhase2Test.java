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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Phase2Validator;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.dijkstra.DijkstraPhase2.CollectError;
import com.zw3rk.bean.ledger.dijkstra.DijkstraPhase2.CollectFailure;
import com.zw3rk.bean.ledger.dijkstra.DijkstraPhase2.Result;
import com.zw3rk.bean.ledger.dijkstra.DijkstraPhase2.ScriptRun;
import com.zw3rk.bean.ledger.dijkstra.plutus.PlutusV4Data;
import com.zw3rk.bean.ledger.dijkstra.plutus.V4TopTxInfoBuilder;
import com.zw3rk.bean.ledger.dijkstra.plutus.V4TxInfoBuilder;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * Plutus V4 step L5 (J4): phase 2 of a Dijkstra transaction of rc-2026w41 ({@link DijkstraPhase2}),
 * end to end with upstream's compiled example scripts (specification T3).
 *
 * <p><b>The rule</b> under W42 is cardano-ledger {@code 9df9f98c}: the whole batch is collected and
 * then run, the top and then each sub-transaction ({@code Dijkstra/UTxO.hs:266-276}). A
 * sub-transaction's V4 script is translated in its own level ({@code txInfoSubTxIx = Just i}, no
 * {@code TopTxInfo}; {@code purposeIsWellformedNoDatum} requires {@code isJust txInfoSubTxIx ==
 * isNothing topTxInfo}). A V1–V3 script in a sub-transaction is context error 19 and nothing runs.
 * Below W42 this class is not reached. The pin {@code 505fa722} ({@code Dijkstra/UTxO.hs:258-270})
 * and {@code a8202cd7f3} ({@code :238-250}) collected the top only. A level's needs are Conway's
 * plus a guarding purpose per script-hash guard, indexed by the guard's position ({@code
 * Dijkstra/UTxO.hs:188-199}), resolved against the scripts of the whole batch ({@code :167-186}).
 * Collection fails with {@code NoRedeemer}, {@code NoCostModel} or {@code BadTranslation} ({@code
 * alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/Evaluate.hs:131-182}); a V4 script gets the V4
 * {@code ScriptContext} ({@code Dijkstra/TxInfo.hs:773-807, 927-956}); a V1-V3 script at the top is
 * refused when the body carries direct deposits (20), account balance intervals (21), required
 * top-level guards (23) or a script-hash guard (22), in that order ({@code
 * guardDijkstraFeaturesForPlutusV1toV3}, {@code Dijkstra/TxInfo.hs:486-519}; the pin {@code
 * a8202cd7f3} {@code :494-527} is the same).
 *
 * <p>The scripts are {@code libs/cardano-ledger-core/testlib/Test/Cardano/Ledger/Plutus/
 * Examples.hs} at {@code 505fa722}: {@code purposeIsWellformedNoDatum} PlutusV4 ({@code :766-800},
 * Plutus Core 1.2.0; for a guarding purpose it checks {@code txInfoGuards !! ix == ScriptCredential
 * sh} and {@code isJust txInfoSubTxIx == isNothing topTxInfo}), {@code alwaysFailsNoDatum} PlutusV4
 * ({@code :243-261}) and {@code alwaysSucceedsNoDatum} PlutusV3 ({@code :82-87}).
 */
final class DijkstraPhase2Test {

  private static final HexFormat HEX = HexFormat.of();

  /** {@code purposeIsWellformedNoDatum SPlutusV4}, ScriptHash {@code c17ef442…}. */
  private static final String PURPOSE_IS_WELLFORMED_NO_DATUM_V4 =
      "5902700102009800aba3aba0aba1ab9cabd8488888c8a64dd6000c8a4006452003229375800d229001914800c8"
          + "a4cc03d2004001914800c8a40064526602a9003000c8a4cc05d2006001911919499b8748002400a44004991949"
          + "9b874800a401244004c99b874801a401244004c99b8748022401244004c99b874802a401244004c99b87480124"
          + "01244004c99b8748032401244004994800c004d9900491000a4465266ebccdd2a4004660466ea4dd7181100c25"
          + "eb824cdc4000a40013301f001375801732633021490103505436004994a132993300575a02d24a34a0c800d28d"
          + "282002933004200130220029250a510dd6801198009000cc07e4012440029bab00a400ca51660024003301f900"
          + "491000a6eac01900333200922001488c08e600240032001919baf30220020019bac00e40106640124400291499"
          + "80190009810800c9284c08e600240032001919baf00393758003220024dd600920080452003280098019810800"
          + "a50021111911801000991800800914800c88ca4c0180066600a00a005323302730080020013300500500218038"
          + "0152f5c0cc005d4cdd7180ec80148800532980091bab00191ba600191949811000e002002c009300175b237500"
          + "0329337109000000e00580080090014009375601a8008888c8c0040048a4006526008600d200322001488cc098"
          + "cdd84801c88008600e0046600a00a00323300400400152f5bded8c040042232230020013230010012290019499"
          + "baf3005004900191001246600800800324a2a501baa01200132633004491035054350049a930c8c004004888e4"
          + "006445266e1d2000005994c00401e003003401c66e040152002801a464c6600c92010350543700498931";

  /** {@code alwaysFailsNoDatum SPlutusV4}. */
  private static final String ALWAYS_FAILS_V4 =
      "584c0102009800aba1ab9cabd84888a64cc00920043758003223293370e90014800c880094a19900191000a45"
          + "32601200328009805000a50024928d280375400499319801a49035054350049a931";

  /** {@code alwaysSucceedsNoDatum SPlutusV4} ({@code Examples.hs:102-105}). */
  private static final String ALWAYS_SUCCEEDS_V4 =
      "58590102003322232993370e90014800c880094a39900191000a4532600c00328009803800a500249285288993"
          + "19801a49035054350049a930dd54c9bac001914800c8a400645001006802400a6eb8c024004244440045742ae7"
          + "01";

  /** {@code alwaysSucceedsNoDatum SPlutusV3}. */
  private static final String ALWAYS_SUCCEEDS_V3 =
      "58ab0101009800aab9daba2ab9aaab9eaba1ab9c48888889660026464b30013370e90011804800c4cc00888c8c"
          + "94cd4d6600266e1d2000001891909118010019805000c56600266e1d200200189091000c5900b2016300a00221"
          + "4a02944c030004dd518038009803000c528a00e37546a66002446464253001005801c009001180398050011803"
          + "00098029baa0022220012233002300500130080018a4d1326330024901035054350049900501";

  private static final WitnessSet.PlutusScript WELLFORMED =
      new WitnessSet.PlutusScript(
          WitnessSet.PlutusScript.Language.V4, HEX.parseHex(PURPOSE_IS_WELLFORMED_NO_DATUM_V4));
  private static final WitnessSet.PlutusScript FAILS =
      new WitnessSet.PlutusScript(
          WitnessSet.PlutusScript.Language.V4, HEX.parseHex(ALWAYS_FAILS_V4));
  private static final WitnessSet.PlutusScript SUCCEEDS_V4 =
      new WitnessSet.PlutusScript(
          WitnessSet.PlutusScript.Language.V4, HEX.parseHex(ALWAYS_SUCCEEDS_V4));
  private static final WitnessSet.PlutusScript SUCCEEDS_V3 =
      new WitnessSet.PlutusScript(
          WitnessSet.PlutusScript.Language.V3, HEX.parseHex(ALWAYS_SUCCEEDS_V3));

  private static final byte[] KH_K = filled(28, 0x11);
  private static final byte[] KH_B = filled(28, 0x12);
  private static final byte[] SH_X = filled(28, 0x2f);
  private static final byte[] TXID_1 = filled(32, 0xa1);
  private static final byte[] TXID_2 = filled(32, 0xa2); // sorts after TXID_1
  private static final byte[] REDEEMER = {0x00}; // I 0
  private static final long MEM = 14_000_000L;
  private static final long STEPS = 10_000_000_000L;

  /** The respun magic-164 schedule: 1 s slots from 2026-07-01T00:00:00Z. */
  private static final SlotTime SLOTS = SlotTime.of(1_782_864_000_000L, 0);

  private static byte[] filled(int n, int v) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) v);
    return a;
  }

  // ---- fixtures ---------------------------------------------------------------------------------

  /**
   * The variant-E PlutusV3 cost model, deployed for PlutusV3 and (PlutusV3's names) PlutusV4. The
   * whole named vector, not the w41 genesis's 251 values: past name 250 plutus prices a builtin at
   * 2^63-1 (specification 1.3), and {@code purposeIsWellformedNoDatum} then exhausts any budget
   * (the first run of this test: spent {@code cpu=memory=9223372036854775807}). A
   * protocol-parameter cost model may carry more values than genesis ({@code decodeCostModels} is
   * lenient, {@code libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/CostModels.hs:302-315}).
   */
  private static ProtocolParams pparams(boolean withV4) {
    long[] v3 =
        CostModelFromFlat.flatten(
            PlutusLanguage.PLUTUS_V3, CostModelFromFlat.CostModelTemplate.VARIANT_E);
    Map<Integer, long[]> models = new HashMap<>();
    models.put(CostModels.PLUTUS_V3, v3);
    if (withV4) {
      models.put(CostModels.PLUTUS_V4, v3.clone());
    }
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

  /** A map of the given fields, keys ascending. */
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

  private static byte[] keyAccount(byte[] keyHash) {
    byte[] account = new byte[29];
    account[0] = (byte) 0xe0;
    System.arraycopy(keyHash, 0, account, 1, 28);
    return account;
  }

  /** {@code guards}: credentials in order, {@code [script?, hash]}. */
  private static byte[] guards(Object... scriptAndHash) {
    return encoded(
        w -> {
          w.writeTag(258).writeArrayHeader(scriptAndHash.length / 2);
          for (int k = 0; k < scriptAndHash.length; k += 2) {
            w.writeArrayHeader(2)
                .writeUInt((Boolean) scriptAndHash[k] ? 1 : 0)
                .writeBytes((byte[]) scriptAndHash[k + 1]);
          }
        });
  }

  /** A top-level body: one key-locked input, one output, a fee, and {@code extra} fields. */
  private static Map<Integer, byte[]> topFields(int input) {
    Map<Integer, byte[]> f = new HashMap<>();
    f.put(0, inputs(input));
    f.put(1, outputs());
    f.put(2, encoded(w -> w.writeUInt(200_000)));
    return f;
  }

  /** {@code {[tag, index]: [I 0, [mem, steps]], …}} for each pointer. */
  private static byte[] redeemers(int[][] pointers) {
    return encoded(
        w -> {
          w.writeMapHeader(pointers.length);
          for (int[] ptr : pointers) {
            w.writeArrayHeader(2).writeUInt(ptr[0]).writeUInt(ptr[1]);
            w.writeArrayHeader(2).writeEncoded(REDEEMER);
            w.writeArrayHeader(2).writeUInt(MEM).writeUInt(STEPS);
          }
        });
  }

  /** {@code {[tag, index]: [I 0, [mem, steps]]}}. */
  private static byte[] redeemers(int tag, int index) {
    return encoded(
        w ->
            w.writeMapHeader(1)
                .writeArrayHeader(2)
                .writeUInt(tag)
                .writeUInt(index)
                .writeArrayHeader(2)
                .writeEncoded(REDEEMER)
                .writeArrayHeader(2)
                .writeUInt(MEM)
                .writeUInt(STEPS));
  }

  private static byte[] scripts(WitnessSet.PlutusScript script) {
    return encoded(w -> w.writeTag(258).writeArrayHeader(1).writeBytes(script.cbor()));
  }

  /** A witness set with one redeemer and one script (key 7 for V3, key 8 for V4). */
  private static byte[] witnessSet(int tag, int index, WitnessSet.PlutusScript script) {
    Map<Integer, byte[]> f = new HashMap<>();
    f.put(5, redeemers(tag, index));
    f.put(script.language() == WitnessSet.PlutusScript.Language.V4 ? 8 : 7, scripts(script));
    return map(f);
  }

  private static byte[] transaction(byte[] body, byte[] witnessSet) {
    return encoded(
        w -> w.writeArrayHeader(3).writeEncoded(body).writeEncoded(witnessSet).writeNull());
  }

  private static DijkstraTx.DecodedTransaction decode(byte[] tx, LeiosPrototype generation) {
    return DijkstraTx.decodeTransaction(tx, generation);
  }

  /**
   * The top-level guard: guards {@code [key K, script WELLFORMED]}, so the script-hash guard is at
   * position 1 behind a key-hash guard; its redeemer at {@code [6, redeemerIndex]}.
   */
  private static byte[] guardedTransaction(
      WitnessSet.PlutusScript guard, int redeemerIndex, List<byte[]> subTransactions) {
    Map<Integer, byte[]> body = topFields(0);
    body.put(14, guards(false, KH_K, true, guard.scriptHash()));
    if (!subTransactions.isEmpty()) {
      body.put(
          23,
          encoded(
              w -> {
                w.writeTag(258).writeArrayHeader(subTransactions.size());
                subTransactions.forEach(w::writeEncoded);
              }));
    }
    return transaction(map(body), witnessSet(6, redeemerIndex, guard));
  }

  /** A sub-transaction whose script guard has no redeemer. */
  private static byte[] subTransactionScriptWithoutRedeemer(WitnessSet.PlutusScript guard) {
    Map<Integer, byte[]> body = new HashMap<>();
    body.put(0, inputs(1));
    body.put(1, outputs());
    body.put(14, guards(true, guard.scriptHash()));
    Map<Integer, byte[]> ws = new HashMap<>();
    ws.put(guard.language() == WitnessSet.PlutusScript.Language.V4 ? 8 : 7, scripts(guard));
    return encoded(
        w -> w.writeArrayHeader(3).writeEncoded(map(body)).writeEncoded(map(ws)).writeNull());
  }

  /** A sub-transaction guarded by {@code guard} (script-hash guard 0), its redeemer and script. */
  private static byte[] guardedSubTransaction(WitnessSet.PlutusScript guard) {
    Map<Integer, byte[]> body = new HashMap<>();
    body.put(0, inputs(1));
    body.put(1, outputs());
    body.put(14, guards(true, guard.scriptHash()));
    return encoded(
        w ->
            w.writeArrayHeader(3)
                .writeEncoded(map(body))
                .writeEncoded(witnessSet(6, 0, guard))
                .writeNull());
  }

  private static Result evaluate(byte[] tx) {
    return DijkstraPhase2.evaluate(
        decode(tx, LeiosPrototype.W42), utxo(), pparams(true), SLOTS, 12);
  }

  private static Result evaluate(byte[] tx, LeiosPrototype generation) {
    return DijkstraPhase2.evaluate(decode(tx, generation), utxo(), pparams(true), SLOTS, 12);
  }

  // ---- a top-level guard ------------------------------------------------------------------------

  /**
   * (−) {@code purposeIsWellformedNoDatum} as the top-level guard at guard position 1 (behind a
   * key-hash guard): the guarding redeemer {@code [6, 1]} is decoded, the script is found in
   * witness-set key 8, collected with {@code GuardingScript [1, Just TopTxInfo]} and passes.
   */
  @Test
  void aTopLevelGuardRunsAndPasses() {
    Result result = evaluate(guardedTransaction(WELLFORMED, 1, List.of()));
    assertTrue(result.collected(), () -> result.collectErrors().toString());
    assertEquals(1, result.runs().size());
    ScriptRun run = result.runs().getFirst();
    assertEquals(WitnessSet.Redeemer.Tag.GUARD, run.tag());
    assertEquals(1, run.index());
    assertEquals(WitnessSet.PlutusScript.Language.V4, run.language());
    assertEquals(
        "c17ef442371ccb694a6c43ce6c8e2980bbdb2bd5bfa486b641ea4980",
        HEX.formatHex(run.scriptHash()));
    assertTrue(run.passed(), run.error());
    assertTrue(result.valid());
  }

  /**
   * (+) The script checks its index and its {@code TopTxInfo}: the context of the passing run,
   * built by hand from the L3/L4 builders, passes with the same budget; with the index of the
   * key-hash guard (0), or with {@code Nothing} for the {@code TopTxInfo}, it fails. So a guard run
   * with a wrong index or without its top-level info would fail.
   */
  @Test
  void theGuardChecksItsIndexAndItsTopTxInfo() {
    DijkstraTx.DecodedTransaction decoded =
        decode(guardedTransaction(WELLFORMED, 1, List.of()), LeiosPrototype.W42);
    Map<Transaction.Input, UtxoEntry> utxo = utxo();
    byte[] sh = WELLFORMED.scriptHash();
    V4TxInfoBuilder.Pointer pointer = new V4TxInfoBuilder.Pointer(V4TxInfoBuilder.Tag.GUARDING, 1);
    Map<V4TxInfoBuilder.Pointer, byte[]> hashes = Map.of(pointer, sh);
    V4TxInfoBuilder.Level level =
        new V4TxInfoBuilder.Level(
            decoded.body(),
            List.of(new V4TxInfoBuilder.Redeemer(pointer, REDEEMER)),
            List.of(),
            OptionalLong.empty());
    PlutusV4Data.TxInfo info = V4TxInfoBuilder.txInfo(level, utxo, SLOTS, hashes);
    byte[] top =
        V4TopTxInfoBuilder.topTxInfo(
                new V4TopTxInfoBuilder.LevelInfo(level, hashes), info, List.of(), utxo, SLOTS, sh)
            .toData();

    Phase2Validator.ScriptRun right = run(info, PlutusV4Data.guardingScript(1, Optional.of(top)));
    assertTrue(right.passed(), right.error());
    ScriptRun phase2 = evaluate(guardedTransaction(WELLFORMED, 1, List.of())).runs().getFirst();
    assertEquals(right.budget(), phase2.budget(), "DijkstraPhase2 ran exactly this context");

    assertFalse(run(info, PlutusV4Data.guardingScript(0, Optional.of(top))).passed(), "wrong ix");
    assertFalse(run(info, PlutusV4Data.guardingScript(1, Optional.empty())).passed(), "Nothing");
  }

  private static Phase2Validator.ScriptRun run(PlutusV4Data.TxInfo info, byte[] scriptInfo) {
    byte[] context =
        PlutusV4Data.scriptContext(info.toData(), REDEEMER, scriptInfo, WELLFORMED.scriptHash());
    return Phase2Validator.evaluateWithArguments(
        WELLFORMED, List.of(context), MEM, STEPS, pparams(true), 12, LeiosPrototype.W42);
  }

  /**
   * (−) The same guard with its redeemer at the key-hash guard's index ({@code [6, 0]}): the guard
   * at position 1 has no redeemer, a {@code NoRedeemer} collect failure, and nothing runs.
   */
  @Test
  void aGuardingRedeemerAtTheWrongIndexLeavesTheGuardWithoutItsRedeemer() {
    Result result = evaluate(guardedTransaction(WELLFORMED, 0, List.of()));
    assertFalse(result.valid());
    assertEquals(List.of(), result.runs());
    CollectError error = result.collectErrors().getFirst();
    assertEquals(1, result.collectErrors().size());
    assertEquals(CollectFailure.NO_REDEEMER, error.failure());
    assertEquals(WitnessSet.Redeemer.Tag.GUARD, error.tag());
    assertEquals(1, error.index());
  }

  /**
   * (−) One PlutusV4 script serving two purposes of the top, minting under its policy ({@code
   * MintingScript}: the policy is in {@code txInfoMint}) and guarding ({@code GuardingScript}):
   * each redeemer runs with its own {@code ScriptInfo} and passes.
   */
  @Test
  void oneV4ScriptMintsAndGuardsAtTheTop() {
    byte[] sh = WELLFORMED.scriptHash();
    Map<Integer, byte[]> body = topFields(0);
    body.put(
        9,
        encoded(
            w ->
                w.writeMapHeader(1)
                    .writeBytes(sh)
                    .writeMapHeader(1)
                    .writeBytes(new byte[] {'t'})
                    .writeUInt(1)));
    body.put(14, guards(false, KH_K, true, sh));
    Map<Integer, byte[]> ws = new HashMap<>();
    ws.put(5, redeemers(new int[][] {{1, 0}, {6, 1}}));
    ws.put(8, scripts(WELLFORMED));
    Result result = evaluate(transaction(map(body), map(ws)));
    assertTrue(result.collected(), () -> result.collectErrors().toString());
    assertEquals(
        List.of(WitnessSet.Redeemer.Tag.MINT, WitnessSet.Redeemer.Tag.GUARD),
        result.runs().stream().map(ScriptRun::tag).toList());
    for (ScriptRun run : result.runs()) {
      assertTrue(run.passed(), run.tag() + ": " + run.error());
    }
    assertTrue(result.valid());
  }

  /**
   * (−) A PlutusV4 spending script receives its datum as {@code getBabbageSpendingDatum} resolves
   * it ({@code eras/babbage/impl/src/Cardano/Ledger/Babbage/UTxO.hs:96-102} at the pin): {@code
   * alwaysFailsNoDatum} passes only for {@code SpendingScript [_, Just _]}, so it passes for an
   * output with an inline datum and for one whose datum hash names a witness datum; {@code
   * alwaysSucceedsNoDatum} fails only for {@code Just}, so it passes for an output without a datum
   * ({@code Nothing}).
   */
  @Test
  void aV4SpendingScriptReceivesTheOutputsDatum() {
    byte[] inline = {0x07};
    byte[] witnessed = {0x08};
    Map<Integer, byte[]> body = topFields(0);
    body.put(
        0,
        encoded(
            w -> {
              w.writeTag(258).writeArrayHeader(4);
              w.writeArrayHeader(2).writeBytes(TXID_1).writeUInt(0);
              for (int ix = 0; ix < 3; ix++) {
                w.writeArrayHeader(2).writeBytes(TXID_2).writeUInt(ix);
              }
            }));
    Map<Integer, byte[]> ws = new HashMap<>();
    ws.put(4, encoded(w -> w.writeTag(258).writeArrayHeader(1).writeEncoded(witnessed)));
    ws.put(5, redeemers(new int[][] {{0, 1}, {0, 2}, {0, 3}}));
    ws.put(
        8,
        encoded(
            w ->
                w.writeTag(258)
                    .writeArrayHeader(2)
                    .writeBytes(FAILS.cbor())
                    .writeBytes(SUCCEEDS_V4.cbor())));
    Map<Transaction.Input, UtxoEntry> utxo = utxo();
    utxo.put(
        new Transaction.Input(TXID_2, 0),
        lockedBy(FAILS, new Transaction.Output.OutputDatum(null, inline)));
    utxo.put(new Transaction.Input(TXID_2, 1), lockedBy(SUCCEEDS_V4, null));
    utxo.put(
        new Transaction.Input(TXID_2, 2),
        lockedBy(FAILS, new Transaction.Output.OutputDatum(Blake2b.hash256(witnessed), null)));
    Result result =
        DijkstraPhase2.evaluate(
            decode(transaction(map(body), map(ws)), LeiosPrototype.W42),
            utxo,
            pparams(true),
            SLOTS,
            12);
    assertTrue(result.collected(), () -> result.collectErrors().toString());
    assertEquals(3, result.runs().size());
    for (ScriptRun run : result.runs()) {
      assertEquals(WitnessSet.Redeemer.Tag.SPEND, run.tag());
      assertTrue(run.passed(), run.index() + ": " + run.error());
    }
    assertTrue(result.valid());

    // The same alwaysFailsNoDatum spending an output without a datum gets Nothing and fails: its
    // context is a well-formed SpendingScript (a malformed one would make it pass).
    utxo.put(new Transaction.Input(TXID_2, 0), lockedBy(FAILS, null));
    Result noDatum =
        DijkstraPhase2.evaluate(
            decode(transaction(map(body), map(ws)), LeiosPrototype.W42),
            utxo,
            pparams(true),
            SLOTS,
            12);
    assertEquals(
        List.of(false, true, true), noDatum.runs().stream().map(ScriptRun::passed).toList());
    assertFalse(noDatum.valid());
  }

  private static UtxoEntry lockedBy(
      WitnessSet.PlutusScript script, Transaction.Output.OutputDatum datum) {
    return new UtxoEntry(
        5_000_000,
        Credential.scriptHash(script.scriptHash()),
        null,
        MultiAsset.EMPTY,
        null,
        null,
        null,
        datum,
        0);
  }

  /** (+) A top-level guard that fails makes the transaction phase-2 invalid. */
  @Test
  void aFailingTopLevelGuardFailsPhase2() {
    Result result = evaluate(guardedTransaction(FAILS, 1, List.of()));
    assertTrue(result.collected(), () -> result.collectErrors().toString());
    assertEquals(1, result.runs().size());
    assertFalse(result.runs().getFirst().passed());
    assertFalse(result.valid());
  }

  /** (−) Without a PlutusV4 cost model the guard fails collection ({@code NoCostModel}). */
  @Test
  void withoutAPlutusV4CostModelTheGuardIsNotCollected() {
    Result result =
        DijkstraPhase2.evaluate(
            decode(guardedTransaction(WELLFORMED, 1, List.of()), LeiosPrototype.W42),
            utxo(),
            pparams(false),
            SLOTS,
            12);
    assertEquals(CollectFailure.NO_COST_MODEL, result.collectErrors().getFirst().failure());
    assertFalse(result.valid());
  }

  // ---- sub-transactions -------------------------------------------------------------------------

  /**
   * (−) A failing sub-transaction script invalidates the batch. The top's guard runs first and
   * passes; the sub-transaction's {@code alwaysFailsNoDatum} runs second and fails.
   */
  @Test
  void aFailingSubTransactionScriptInvalidatesTheBatch() {
    Result result =
        evaluate(guardedTransaction(WELLFORMED, 1, List.of(guardedSubTransaction(FAILS))));
    assertTrue(result.collected(), () -> result.collectErrors().toString());
    assertEquals(2, result.runs().size());
    assertTrue(result.runs().get(0).passed(), result.runs().get(0).error());
    assertEquals(WELLFORMED.language(), result.runs().get(0).language());
    assertFalse(result.runs().get(1).passed());
    assertEquals(FAILS.language(), result.runs().get(1).language());
    assertFalse(result.valid());
  }

  /**
   * (+) A script a sub-transaction provides serves a top-level need, and the sub-transaction's own
   * guard runs in its level. The top witness set has the redeemer only; both passes prove the
   * script was shared, and the sub-transaction pass proves {@code Just subTxIx} with no {@code
   * TopTxInfo}.
   */
  @Test
  void aSubTransactionsWitnessScriptIsProvidedToTheTop() {
    Map<Integer, byte[]> body = topFields(0);
    body.put(14, guards(true, WELLFORMED.scriptHash()));
    byte[] sub = guardedSubTransaction(WELLFORMED);
    body.put(23, encoded(w -> w.writeTag(258).writeArrayHeader(1).writeEncoded(sub)));
    Map<Integer, byte[]> ws = new HashMap<>();
    ws.put(5, redeemers(6, 0));
    byte[] tx = transaction(map(body), map(ws));
    assertTrue(DijkstraPhase2.hasPlutus(decode(tx, LeiosPrototype.W42), null));
    Result result = evaluate(tx);
    assertTrue(result.collected(), () -> result.collectErrors().toString());
    assertEquals(2, result.runs().size());
    assertTrue(result.runs().get(0).passed(), result.runs().get(0).error());
    assertTrue(result.runs().get(1).passed(), result.runs().get(1).error());
    assertTrue(result.valid());
  }

  /** (−) A sub-transaction script with no redeemer is {@code NoRedeemer}, and nothing runs. */
  @Test
  void aSubTransactionWithoutItsRedeemerRefusesTheBatchBeforeAnyScriptRuns() {
    Result result =
        evaluate(
            guardedTransaction(
                WELLFORMED, 1, List.of(subTransactionScriptWithoutRedeemer(WELLFORMED))));
    assertEquals(List.of(), result.runs());
    assertEquals(1, result.collectErrors().size());
    assertEquals(CollectFailure.NO_REDEEMER, result.collectErrors().getFirst().failure());
  }

  /**
   * (−) A PlutusV3 script in a sub-transaction is context error 19 ({@code
   * UnsupportedScriptInSubTx}), a {@code BadTranslation} of that sub-transaction, and nothing runs.
   */
  @Test
  void aPlutusV3ScriptInASubTransactionIsContextError19() {
    byte[] tx = guardedTransaction(WELLFORMED, 1, List.of(guardedSubTransaction(SUCCEEDS_V3)));
    byte[] subTxId =
        decode(tx, LeiosPrototype.W42)
            .body()
            .subTransactionsDecoded()
            .orElseThrow()
            .getFirst()
            .body()
            .txId();
    Result result = evaluate(tx);
    assertEquals(List.of(), result.runs());
    assertEquals(1, result.collectErrors().size(), () -> result.collectErrors().toString());
    CollectError error = result.collectErrors().getFirst();
    assertEquals(CollectFailure.BAD_TRANSLATION, error.failure());
    assertEquals(OptionalInt.of(19), error.contextErrorTag());
    assertArrayEquals(
        DijkstraPhase2.encodeUnsupportedScriptInSubTx(WitnessSet.PlutusScript.Language.V3, subTxId),
        error.contextErrorCbor().orElseThrow());
  }

  // ---- PlutusV1-V3 at the top -------------------------------------------------------------------

  /** A top-level mint under {@code alwaysSucceedsNoDatum} PlutusV3, plus {@code extra} fields. */
  private static byte[] v3MintTransaction(Map<Integer, byte[]> extra) {
    Map<Integer, byte[]> body = topFields(0);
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
    return transaction(map(body), witnessSet(1, 0, SUCCEEDS_V3));
  }

  /** (+) Without a Dijkstra feature, the PlutusV3 minting script runs under W41 and passes. */
  @Test
  void aPlutusV3ScriptRunsAtTheTop() {
    Result result = evaluate(v3MintTransaction(Map.of()));
    assertTrue(result.collected(), () -> result.collectErrors().toString());
    assertEquals(1, result.runs().size());
    assertEquals(WitnessSet.PlutusScript.Language.V3, result.runs().getFirst().language());
    assertTrue(result.valid(), result.runs().getFirst().error());
  }

  /**
   * (−) A PlutusV3 script at the top of a transaction with a direct deposit: {@code
   * DirectDepositsNotSupported}, context error 20, a collect failure; nothing runs.
   */
  @Test
  void aPlutusV3ScriptBesideADirectDepositIsContextError20() {
    Result result =
        evaluate(
            v3MintTransaction(
                Map.of(
                    25,
                    encoded(w -> w.writeMapHeader(1).writeBytes(keyAccount(KH_B)).writeUInt(6)))));
    assertFalse(result.valid());
    assertEquals(List.of(), result.runs());
    CollectError error = result.collectErrors().getFirst();
    assertEquals(CollectFailure.BAD_TRANSLATION, error.failure());
    assertEquals(WitnessSet.Redeemer.Tag.MINT, error.tag());
    assertEquals(OptionalInt.of(20), error.contextErrorTag());
    assertEquals("DirectDepositsNotSupported", error.detail());
  }

  /**
   * (−) The other refusals, in upstream's order: account balance intervals 21, required top-level
   * guards 23, a script-hash guard 22 (even one whose script is absent); a direct deposit (20) is
   * reported before a script-hash guard.
   */
  @Test
  void theOtherPlutusV1toV3RefusalsInUpstreamsOrder() {
    byte[] intervals = encoded(w -> w.writeMapHeader(1).writeBytes(keyAccount(KH_B)).writeUInt(50));
    byte[] required =
        encoded(
            w -> w.writeMapHeader(1).writeArrayHeader(2).writeUInt(1).writeBytes(SH_X).writeNull());
    byte[] scriptGuard = guards(true, SH_X);
    byte[] deposit = encoded(w -> w.writeMapHeader(1).writeBytes(keyAccount(KH_B)).writeUInt(6));
    assertEquals(21, refusal(Map.of(26, intervals)));
    assertEquals(23, refusal(Map.of(24, required)));
    assertEquals(22, refusal(Map.of(14, scriptGuard)));
    assertEquals(20, refusal(Map.of(14, scriptGuard, 25, deposit)));
    assertEquals(21, refusal(Map.of(14, scriptGuard, 24, required, 26, intervals)));
    assertEquals(23, refusal(Map.of(14, scriptGuard, 24, required)));
  }

  private static int refusal(Map<Integer, byte[]> extra) {
    Result result = evaluate(v3MintTransaction(extra));
    assertFalse(result.valid());
    return result.collectErrors().getFirst().contextErrorTag().orElseThrow();
  }

  // ---- #6382 tags follow the TRANSACTION's generation, not the armed global (senior-review P1) --

  /** A non-empty starting-account-balance-intervals field (body key 27): {account => exact 50}. */
  private static byte[] startingIntervals() {
    return encoded(w -> w.writeMapHeader(1).writeBytes(keyAccount(KH_B)).writeUInt(50));
  }

  /**
   * (−) A W51A-decoded PlutusV3 mint beside starting intervals is refused at tag 22
   * ({@code StartingAccountBalanceIntervalsNotSupported}) even while the armed global generation
   * is only W42 — the tag follows {@code top.prototype()}, not {@code LeiosPrototype.active()}.
   */
  @Test
  void aW51aStartingIntervalsRefusalTags22WhileW42IsArmed() {
    LeiosPrototype.arm(LeiosPrototype.W42);
    try {
      Result result =
          evaluate(v3MintTransaction(Map.of(27, startingIntervals())), LeiosPrototype.W51A);
      assertFalse(result.valid());
      CollectError error = result.collectErrors().getFirst();
      assertEquals(CollectFailure.BAD_TRANSLATION, error.failure());
      assertEquals(OptionalInt.of(22), error.contextErrorTag());
      assertEquals("StartingAccountBalanceIntervalsNotSupported", error.detail());
      assertEquals(
          22,
          error.contextErrorCbor().orElseThrow()[1] & 0xff,
          "the encoded summand agrees with the transaction's generation");
    } finally {
      LeiosPrototype.resetForTesting();
    }
  }

  /**
   * (+) A PlutusV4 script never reaches the legacy guard: a W51A top guard carrying starting
   * intervals collects and runs (the field is visible to V4 contexts).
   */
  @Test
  void aPlutusV4ScriptSeesStartingIntervalsAtTheTop() {
    Map<Integer, byte[]> body = topFields(0);
    body.put(14, guards(false, KH_K, true, WELLFORMED.scriptHash()));
    body.put(27, startingIntervals());
    byte[] tx = transaction(map(body), witnessSet(6, 1, WELLFORMED));
    LeiosPrototype.arm(LeiosPrototype.W42);
    try {
      Result result = evaluate(tx, LeiosPrototype.W51A);
      assertTrue(result.collected(), () -> result.collectErrors().toString());
      assertTrue(result.valid(), () -> result.runs().toString());
    } finally {
      LeiosPrototype.resetForTesting();
    }
  }

  /**
   * (+) Only the TOP body is guarded for legacy scripts: a PlutusV3 top mint whose SUB-transaction
   * alone carries account balance intervals still runs (upstream {@code UtxosSpec.hs}).
   */
  @Test
  void aPlutusV3ScriptIgnoresAccountBalanceIntervalsInASubTransaction() {
    Map<Integer, byte[]> subBody = new HashMap<>();
    subBody.put(0, inputs(1));
    subBody.put(1, outputs());
    subBody.put(26, encoded(w -> w.writeMapHeader(1).writeBytes(keyAccount(KH_B)).writeUInt(50)));
    byte[] sub =
        encoded(
            w ->
                w.writeArrayHeader(3)
                    .writeEncoded(map(subBody))
                    .writeEncoded(map(Map.of()))
                    .writeNull());
    Result result =
        evaluate(
            v3MintTransaction(
                Map.of(
                    23,
                    encoded(
                        w -> w.writeTag(258).writeArrayHeader(1).writeEncoded(sub)))),
            LeiosPrototype.W51A);
    assertTrue(result.collected(), () -> result.collectErrors().toString());
    assertTrue(result.valid(), () -> result.runs().toString());
  }

  /**
   * (−) {@code ScriptHashNotFoundForPurpose} encodes at tag 25 for a W51A transaction even while
   * W42 is armed: an extra spending redeemer on the key-locked input (a purpose with no script
   * hash in the level's used map) fails the V4 context translation of the top guard.
   */
  @Test
  void scriptHashNotFoundTags25ForAW51aTransactionWhileW42IsArmed() {
    Map<Integer, byte[]> ws = new HashMap<>();
    ws.put(5, encoded(w -> {
      w.writeMapHeader(2);
      w.writeArrayHeader(2).writeUInt(6).writeUInt(1);
      w.writeArrayHeader(2).writeEncoded(REDEEMER).writeArrayHeader(2).writeUInt(MEM).writeUInt(STEPS);
      w.writeArrayHeader(2).writeUInt(0).writeUInt(0);
      w.writeArrayHeader(2).writeEncoded(REDEEMER).writeArrayHeader(2).writeUInt(MEM).writeUInt(STEPS);
    }));
    ws.put(8, scripts(WELLFORMED));
    Map<Integer, byte[]> body = topFields(0);
    body.put(14, guards(false, KH_K, true, WELLFORMED.scriptHash()));
    byte[] tx = transaction(map(body), map(ws));
    LeiosPrototype.arm(LeiosPrototype.W42);
    try {
      Result result = evaluate(tx, LeiosPrototype.W51A);
      assertFalse(result.valid());
      CollectError error = result.collectErrors().getFirst();
      assertEquals(
          CollectFailure.BAD_TRANSLATION, error.failure(), () -> result.collectErrors().toString());
      assertEquals(OptionalInt.of(25), error.contextErrorTag());
      // [2, 25, ...]: tag 25 encodes as the two-byte uint 0x18 0x19.
      assertEquals(25, error.contextErrorCbor().orElseThrow()[2] & 0xff);
    } finally {
      LeiosPrototype.resetForTesting();
    }
  }

  /** (+) A key-hash guard alone is no Dijkstra feature a PlutusV3 script must refuse. */
  @Test
  void aKeyHashGuardIsNoRefusal() {
    Result result = evaluate(v3MintTransaction(Map.of(14, guards(false, KH_K))));
    assertTrue(result.valid(), () -> result.collectErrors() + " " + result.runs());
  }

  // ---- generations ------------------------------------------------------------------------------

  /** (+) A transaction of an earlier generation keeps the J4 deferral: it is not judged here. */
  @Test
  void anEarlierGenerationIsNotJudged() {
    byte[] tx = v3MintTransaction(Map.of());
    for (LeiosPrototype generation : List.of(LeiosPrototype.NONE)) {
      DijkstraTx.DecodedTransaction decoded = decode(tx, generation);
      assertThrows(
          IllegalStateException.class,
          () -> DijkstraPhase2.evaluate(decoded, utxo(), pparams(true), SLOTS, 12),
          generation.toString());
      assertThrows(
          IllegalStateException.class,
          () -> DijkstraPhase2.Witnesses.of(decoded.rawWitnessSet(), generation));
    }
  }

  // ---- T140: guards decode once across hasPlutus + evaluate ----

  /**
   * T140: the shared witness cache decodes each level's guards once, and the shared-cache passes
   * reach the same verdicts as fresh caches. The top carries a script-hash guard and so does its
   * sub-transaction; {@code hasPlutus} and {@code evaluate} each build a batch, and the second
   * build must hit the memo, not the decoder.
   */
  @Test
  void guardsDecodeOnceAcrossHasPlutusAndEvaluate() {
    byte[] tx = guardedTransaction(WELLFORMED, 1, List.of(guardedSubTransaction(WELLFORMED)));
    DijkstraTx.DecodedTransaction decoded = decode(tx, LeiosPrototype.W42);
    Map<Transaction.Input, UtxoEntry> utxo = utxo();
    boolean freshHasPlutus = DijkstraPhase2.hasPlutus(decoded, utxo);
    Result freshResult = DijkstraPhase2.evaluate(decoded, utxo, pparams(true), SLOTS, 12);
    DijkstraPhase2.WitnessCache cache = new DijkstraPhase2.WitnessCache();
    assertSame(cache.guards(decoded.body()), cache.guards(decoded.body()), "top guards memoised");
    DijkstraTransaction subBody = cache.subs(decoded.body()).getFirst().body();
    assertSame(cache.guards(subBody), cache.guards(subBody), "sub guards memoised");
    assertEquals(freshHasPlutus, DijkstraPhase2.hasPlutus(decoded, utxo, cache));
    Result sharedResult = DijkstraPhase2.evaluate(decoded, utxo, pparams(true), SLOTS, 12, cache);
    assertEquals(freshResult.valid(), sharedResult.valid());
    assertEquals(freshResult.runs().size(), sharedResult.runs().size());
  }

  // ---- T154: the simplified fold reuses the LevelCaches ----

  /**
   * T154: {@code cachedBatch} over caller-built {@code LevelCache}s assembles byte-identical {@code
   * TopTxInfo} to the {@code topTxInfo} path that builds its own caches. The withdrawal and
   * direct-deposit folds read the cached views, not fresh decodes of body key 25.
   */
  @Test
  void cachedBatchWithCachesMatchesTopTxInfo() {
    DijkstraTx.DecodedTransaction decoded =
        decode(guardedTransaction(WELLFORMED, 1, List.of()), LeiosPrototype.W42);
    Map<Transaction.Input, UtxoEntry> utxo = utxo();
    byte[] sh = WELLFORMED.scriptHash();
    V4TxInfoBuilder.Pointer pointer = new V4TxInfoBuilder.Pointer(V4TxInfoBuilder.Tag.GUARDING, 1);
    Map<V4TxInfoBuilder.Pointer, byte[]> hashes = Map.of(pointer, sh);
    V4TxInfoBuilder.Level level =
        new V4TxInfoBuilder.Level(
            decoded.body(),
            List.of(new V4TxInfoBuilder.Redeemer(pointer, REDEEMER)),
            List.of(),
            OptionalLong.empty());
    PlutusV4Data.TxInfo info = V4TxInfoBuilder.txInfo(level, utxo, SLOTS, hashes);
    V4TopTxInfoBuilder.LevelInfo top = new V4TopTxInfoBuilder.LevelInfo(level, hashes);
    byte[] expected = V4TopTxInfoBuilder.topTxInfo(top, info, List.of(), utxo, SLOTS, sh).toData();
    V4TxInfoBuilder.LevelCache cache = V4TxInfoBuilder.LevelCache.of(decoded.body());
    V4TopTxInfoBuilder.CachedBatch batch =
        V4TopTxInfoBuilder.cachedBatch(
            top, cache, info, List.of(), List.of(), List.of(), utxo, SLOTS);
    assertArrayEquals(expected, batch.assemble(sh).toData());
  }

  /** (+) The W42 witness set types the guarding redeemer and key 8 through one decoder. */
  @Test
  void theWitnessSetTypesTheGuardingRedeemerAndKey8() {
    byte[] tx = guardedTransaction(WELLFORMED, 1, List.of());
    DijkstraTx.DecodedTransaction decoded = decode(tx, LeiosPrototype.W42);
    assertTrue(decoded.witnessSet().isPresent(), "the decode path types the novelty (L6)");
    DijkstraPhase2.Witnesses witnesses =
        DijkstraPhase2.Witnesses.of(decoded.rawWitnessSet(), LeiosPrototype.W42);
    assertEquals(WitnessSet.Redeemer.Tag.GUARD, witnesses.typed().redeemers().getFirst().tag());
    assertEquals(List.of(), witnesses.typed().plutusV3Scripts());
    assertEquals(1, witnesses.plutusV4Scripts().size());
    assertEquals(
        HEX.formatHex(WELLFORMED.scriptHash()),
        HEX.formatHex(witnesses.plutusV4Scripts().getFirst().scriptHash()));
  }
}
