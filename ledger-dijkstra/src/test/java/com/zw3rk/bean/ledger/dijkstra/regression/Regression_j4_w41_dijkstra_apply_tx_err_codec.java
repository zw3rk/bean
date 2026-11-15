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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.HardForkApplyTxErrCodec;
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
 * J4 (rc-2026w41 part 3): Dijkstra-era {@code HardForkApplyTxErr} envelope (era 7, Dijkstra
 * LEDGER/UTXOW/UTXO/ENTITIES/GOV/GOVCERT/POOL tags and nested {@code Mismatch} encodings) and
 * {@code DijkstraContextError} tags 16–24 following cardano-ledger {@code 505fa722}:
 *
 * <ul>
 *   <li>{@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxInfo.hs:155-173, :253-288} — {@code
 *       DijkstraContextError} tags 16 ({@code ConwayContextError}), 17 ({@code SubTxContextError}),
 *       18 ({@code PointerPresentInOutput}), 19 ({@code UnsupportedScriptInSubTx}), 20 ({@code
 *       DirectDepositsNotSupported}), 21 ({@code AccountBalanceIntervalsNotSupported}), 22 ({@code
 *       GuardScriptHashesNotSupported}), 23 ({@code RequiredTopLevelGuardsNotSupported}), 24
 *       ({@code ScriptHashNotFoundForPurpose}). (At {@code cardano-ledger-conway-1.22.1.0} {@code
 *       Dijkstra/TxInfo.hs:157-158} only tags 16 and 17 = {@code PointerPresentInOutput} exist;
 *       owner ruling selects {@code 505fa722} under {@link LeiosPrototype#W41}.)
 *   <li>{@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Ledger.hs:252-277}, {@code
 *       Rules/Utxow.hs:379-431}, {@code Rules/Utxo.hs:496-555}, {@code Rules/Entities.hs:154-192},
 *       {@code Rules/Gov.hs:135-198}, {@code Rules/GovCert.hs:76-95}, {@code Rules/Pool.hs:99-148}
 *       — Dijkstra predicate-failure sum tags and nested {@code To mm} ({@code [supplied,
 *       expected]}) encodings.
 * </ul>
 */
final class Regression_j4_w41_dijkstra_apply_tx_err_codec {

  private static final HexFormat HEX = HexFormat.of();
  private static final int DIJKSTRA_ERA_INDEX = 7;

  /**
   * Upstream {@code purposeIsWellformedNoDatum SPlutusV4} ({@code Examples.hs:766-800} at {@code
   * 505fa722}).
   */
  private static final WitnessSet.PlutusScript SUCCEEDS_V4 =
      new WitnessSet.PlutusScript(
          WitnessSet.PlutusScript.Language.V4,
          HEX.parseHex(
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
                  + "006445266e1d2000005994c00401e003003401c66e040152002801a464c6600c92010350543700498931"));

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

  /** {@code alwaysSucceedsWithDatum SPlutusV1} (minimal 3-arg V1 script returning unit). */
  private static final WitnessSet.PlutusScript SUCCEEDS_V1 =
      new WitnessSet.PlutusScript(
          WitnessSet.PlutusScript.Language.V1, HEX.parseHex("4d01000033222220051200120011"));

  private static final byte[] SEED_A = filled(32, 0x31);
  private static final byte[] VKEY_A = Ed25519.derivePublicKey(SEED_A);
  private static final byte[] KH_A = Blake2b.hash224(VKEY_A);
  private static final byte[] KH_B = filled(28, 0x12);
  private static final byte[] SH_X = filled(28, 0x2f);
  private static final byte[] TXID_1 = filled(32, 0xa1);
  private static final byte[] TXID_2 = filled(32, 0xa2);
  private static final byte[] REDEEMER = {0x00}; // I 0
  private static final long MEM = 14_000_000L;
  private static final long STEPS = 10_000_000_000L;

  @AfterEach
  void resetSeam() {
    TxLevelProjection.resetForTesting();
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

  private static byte[] accountAddress(boolean script, int netId, byte[] hash28) {
    byte[] acct = new byte[29];
    acct[0] = (byte) (0xe0 | (script ? 0x10 : 0x00) | (netId & 0x0f));
    System.arraycopy(hash28, 0, acct, 1, 28);
    return acct;
  }

  private static ProtocolParams pparams() {
    long[] v1 =
        CostModelFromFlat.flatten(
            PlutusLanguage.PLUTUS_V1, CostModelFromFlat.CostModelTemplate.VARIANT_E);
    long[] v2 =
        CostModelFromFlat.flatten(
            PlutusLanguage.PLUTUS_V2, CostModelFromFlat.CostModelTemplate.VARIANT_E);
    long[] v3 =
        CostModelFromFlat.flatten(
            PlutusLanguage.PLUTUS_V3, CostModelFromFlat.CostModelTemplate.VARIANT_E);
    Map<Integer, long[]> models = new HashMap<>();
    models.put(CostModels.PLUTUS_V1, v1);
    models.put(CostModels.PLUTUS_V2, v2);
    models.put(CostModels.PLUTUS_V3, v3);
    models.put(CostModels.PLUTUS_V4, v3.clone());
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

  private static byte[] signWitness(byte[] txId, byte[] seed, byte[] vkey) {
    return cbor(w -> w.writeArrayHeader(2).writeBytes(vkey).writeBytes(Ed25519.sign(seed, txId)));
  }

  private static byte[] signedTx(
      Map<Integer, byte[]> bodyFields,
      int redeemerTag,
      int redeemerIndex,
      WitnessSet.PlutusScript... scripts) {
    return signedTx(bodyFields, new int[][] {{redeemerTag, redeemerIndex}}, scripts);
  }

  private static byte[] signedTx(
      Map<Integer, byte[]> bodyFields,
      int[][] redeemerPointers,
      WitnessSet.PlutusScript... scripts) {
    byte[] redeemersCbor =
        cbor(
            w -> {
              w.writeMapHeader(redeemerPointers.length);
              for (int[] ptr : redeemerPointers) {
                w.writeArrayHeader(2).writeUInt(ptr[0]).writeUInt(ptr[1]);
                w.writeArrayHeader(2).writeEncoded(REDEEMER);
                w.writeArrayHeader(2).writeUInt(MEM).writeUInt(STEPS);
              }
            });
    Map<Integer, byte[]> effectiveBody = new HashMap<>(bodyFields);
    if (!effectiveBody.containsKey(11)) {
      CostModels cms = pparams().costModels();
      Map<WitnessSet.PlutusScript.Language, long[]> views =
          new java.util.EnumMap<>(WitnessSet.PlutusScript.Language.class);
      for (WitnessSet.PlutusScript script : scripts) {
        int langTag =
            switch (script.language()) {
              case V1 -> CostModels.PLUTUS_V1;
              case V2 -> CostModels.PLUTUS_V2;
              case V3 -> CostModels.PLUTUS_V3;
              case V4 -> CostModels.PLUTUS_V4;
            };
        views.put(script.language(), cms.forLanguage(langTag).orElseThrow());
      }
      byte[] sdh =
          com.zw3rk.bean.ledger.conway.ScriptIntegrity.scriptDataHash(
                  redeemersCbor,
                  null,
                  com.zw3rk.bean.ledger.conway.ScriptIntegrity.languageViews(views))
              .orElseThrow();
      effectiveBody.put(11, cbor(w -> w.writeBytes(sdh)));
    }
    byte[] rawBody = map(effectiveBody);
    byte[] txId = Blake2b.hash256(rawBody);
    Map<Integer, byte[]> ws = new HashMap<>();
    ws.put(
        0,
        cbor(
            w ->
                w.writeTag(258)
                    .writeArrayHeader(1)
                    .writeEncoded(signWitness(txId, SEED_A, VKEY_A))));
    ws.put(5, redeemersCbor);
    for (WitnessSet.PlutusScript script : scripts) {
      int scriptKey =
          switch (script.language()) {
            case V1 -> 3;
            case V2 -> 6;
            case V3 -> 7;
            case V4 -> 8;
          };
      ws.put(scriptKey, cbor(w -> w.writeTag(258).writeArrayHeader(1).writeBytes(script.cbor())));
    }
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

  private static byte[] wrapDijkstraLedgerFailure(Consumer<CborWriter> writeLedgerFailure) {
    return cbor(
        w -> {
          w.writeArrayHeader(1); // [Right a]
          w.writeArrayHeader(2); // [eraIndex, [pf]]
          w.writeUInt(DIJKSTRA_ERA_INDEX);
          w.writeArrayHeader(1);
          w.writeArrayHeader(2).writeUInt(1); // DijkstraMempoolPredFailure.LedgerFailure
          writeLedgerFailure.accept(w);
        });
  }

  /**
   * (−) A Dijkstra-era {@code HardForkApplyTxErr} envelope (era index 7) with {@code 505fa722}'s
   * {@code DijkstraMempoolPredFailure.LedgerFailure} wrapper ({@code [1, ledgerFailure]}) and
   * {@code DijkstraLedgerPredFailure}, {@code DijkstraUtxowPredFailure}, {@code
   * DijkstraUtxoPredFailure}, {@code EntitiesPredFailure}, {@code DijkstraGovPredFailure}, {@code
   * DijkstraGovCertPredFailure} and {@code DijkstraPoolPredFailure} tags and nested {@code
   * Mismatch} {@code [supplied, expected]} arrays decodes through {@link
   * HardForkApplyTxErrCodec#decodeFirst}.
   */
  @Test
  void dijkstraEraEnvelopeDecodesUpstream505fa722Shapes() {
    // 1. FeeTooSmallUTxO: exact upstream golden bytes (CLAUDE-CONCERNS.md W41-1):
    // 81 82 07 81 82 01 82 01 82 00 82 05 82 1903e8 1a00027100
    byte[] feeTooSmallGolden = HEX.parseHex("818207818201820182008205821903e81a00027100");
    assertArrayEquals(
        feeTooSmallGolden,
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.FeeTooSmall(160_000, 1_000), LeiosPrototype.W42),
        "W41-1: encode(FeeTooSmall(160_000, 1_000), W41) must match upstream golden bytes");
    assertEquals(
        new ConwayApplyTxErr.FeeTooSmall(160_000, 1_000),
        HardForkApplyTxErrCodec.decodeFirst(feeTooSmallGolden).orElseThrow());

    // 2. NoCollateralInputs: UTXO Sum 18 (shifted down by 1 from Conway's 19) -> [1, [0, [18]]]
    byte[] noCollateralWire =
        wrapDijkstraLedgerFailure(
            w ->
                w.writeArrayHeader(2)
                    .writeUInt(1)
                    .writeArrayHeader(2)
                    .writeUInt(0)
                    .writeArrayHeader(1)
                    .writeUInt(18));
    assertEquals(
        new ConwayApplyTxErr.NoCollateralInputs(),
        HardForkApplyTxErrCodec.decodeFirst(noCollateralWire).orElseThrow());

    // 3. ExUnitsTooBigUTxO: UTXO Sum 13 !> To mm -> [1, [0, [13, [[provMem, provSteps], [maxMem,
    // maxSteps]]]]]
    byte[] exUnitsWire =
        wrapDijkstraLedgerFailure(
            w ->
                w.writeArrayHeader(2)
                    .writeUInt(1)
                    .writeArrayHeader(2)
                    .writeUInt(0)
                    .writeArrayHeader(2)
                    .writeUInt(13)
                    .writeArrayHeader(2)
                    .writeArrayHeader(2)
                    .writeUInt(200)
                    .writeUInt(300)
                    .writeArrayHeader(2)
                    .writeUInt(100)
                    .writeUInt(150));
    assertEquals(
        new ConwayApplyTxErr.ExecutionUnitsTooLarge(200, 300, 100, 150),
        HardForkApplyTxErrCodec.decodeFirst(exUnitsWire).orElseThrow());

    // 4. TooManyCollateralInputs: UTXO Sum 17 !> To mm -> [1, [0, [17, [counted, maximum]]]]
    byte[] tooManyCollWire =
        wrapDijkstraLedgerFailure(
            w ->
                w.writeArrayHeader(2)
                    .writeUInt(1)
                    .writeArrayHeader(2)
                    .writeUInt(0)
                    .writeArrayHeader(2)
                    .writeUInt(17)
                    .writeArrayHeader(2)
                    .writeUInt(5)
                    .writeUInt(3));
    assertEquals(
        new ConwayApplyTxErr.TooManyCollateralInputs(3, 5),
        HardForkApplyTxErrCodec.decodeFirst(tooManyCollWire).orElseThrow());

    // 5. ConflictingMetadataHash: UTXOW Sum 7 !> To mm -> [1, [7, [provided, computed]]]
    byte[] provHash = filled(32, 0x41);
    byte[] compHash = filled(32, 0x42);
    byte[] conflictingMetaWire =
        wrapDijkstraLedgerFailure(
            w ->
                w.writeArrayHeader(2)
                    .writeUInt(1)
                    .writeArrayHeader(2)
                    .writeUInt(7)
                    .writeArrayHeader(2)
                    .writeBytes(provHash)
                    .writeBytes(compHash));
    ConwayApplyTxErr.ConflictingMetadataHash cmh =
        assertInstanceOf(
            ConwayApplyTxErr.ConflictingMetadataHash.class,
            HardForkApplyTxErrCodec.decodeFirst(conflictingMetaWire).orElseThrow());
    assertArrayEquals(provHash, cmh.provided());
    assertArrayEquals(compHash, cmh.computed());

    // 6. WithdrawalAmountsExceedingOriginalBalance: ENTITIES(2) -> Sum 5
    byte[] acct = accountAddress(false, 0, KH_B);
    byte[] exceededWdrlWire =
        wrapDijkstraLedgerFailure(
            w ->
                w.writeArrayHeader(2)
                    .writeUInt(2)
                    .writeArrayHeader(2)
                    .writeUInt(5)
                    .writeMapHeader(1)
                    .writeBytes(acct)
                    .writeArrayHeader(2)
                    .writeUInt(600)
                    .writeUInt(500));
    ConwayApplyTxErr.ExceededBalancesInWithdrawals ew =
        assertInstanceOf(
            ConwayApplyTxErr.ExceededBalancesInWithdrawals.class,
            HardForkApplyTxErrCodec.decodeFirst(exceededWdrlWire).orElseThrow());
    assertEquals(600, ew.withdrawals().getFirst().supplied());
    assertEquals(500, ew.withdrawals().getFirst().expected());

    // 7. DijkstraTreasuryValueMismatch: LEDGER Sum 4 !> To mm -> [4, [provided, computed]]
    byte[] treasuryWire =
        wrapDijkstraLedgerFailure(
            w ->
                w.writeArrayHeader(2)
                    .writeUInt(4)
                    .writeArrayHeader(2)
                    .writeUInt(200)
                    .writeUInt(100));
    assertEquals(
        new ConwayApplyTxErr.TreasuryValueMismatch(100, 200),
        HardForkApplyTxErrCodec.decodeFirst(treasuryWire).orElseThrow());

    // 8. DijkstraTxRefScriptsSizeTooBig: LEDGER Sum 5 !> To mm -> [5, [measured, max]]
    byte[] refScriptsWire =
        wrapDijkstraLedgerFailure(
            w ->
                w.writeArrayHeader(2)
                    .writeUInt(5)
                    .writeArrayHeader(2)
                    .writeUInt(300)
                    .writeUInt(200));
    assertEquals(
        new ConwayApplyTxErr.RefScriptsSizeTooBig(300, 200),
        HardForkApplyTxErrCodec.decodeFirst(refScriptsWire).orElseThrow());
  }

  /**
   * (−) Context errors 16–24 under {@link LeiosPrototype#W41} match {@code 505fa722}'s {@code
   * DijkstraContextError} CBOR encodings ({@code Dijkstra/TxInfo.hs:253-288}) and surface through
   * {@link Mempool#admit} as {@link ConwayApplyTxErr.BadTranslation}.
   */
  @Test
  void contextErrors16To24MatchUpstream505fa722WireBytes() {
    // --- Tag 16: ConwayContextError (TreasuryDonationFieldNotSupported [16, [14, 500]]) ---
    Map<Integer, byte[]> tag16Body = baseTopBody(4_300_000L, 200_000L);
    tag16Body.put(22, cbor(w -> w.writeUInt(500))); // donation = 500
    tag16Body.put(
        25,
        cbor(w -> w.writeMapHeader(1).writeBytes(accountAddress(false, 0, KH_B)).writeUInt(100)));
    tag16Body.put(
        9,
        cbor(
            w ->
                w.writeMapHeader(1)
                    .writeBytes(SUCCEEDS_V1.scriptHash())
                    .writeMapHeader(1)
                    .writeBytes(new byte[] {'t'})
                    .writeUInt(1)));
    Mempool.Rejected r16 =
        assertInstanceOf(
            Mempool.Rejected.class,
            newW41Mempool(baseUtxo()).admit(signedTx(tag16Body, 1, 0, SUCCEEDS_V1)));
    ConwayApplyTxErr.BadTranslation bt16 =
        assertInstanceOf(ConwayApplyTxErr.BadTranslation.class, r16.structured().orElseThrow());
    byte[] expected16 =
        cbor(
            w ->
                w.writeArrayHeader(2)
                    .writeUInt(16)
                    .writeArrayHeader(2)
                    .writeUInt(14)
                    .writeUInt(500));
    assertArrayEquals(expected16, bt16.contextError(), "tag 16 ConwayContextError");

    // --- Tag 16 (TimeTranslationPastHorizon): [16, [8, [8, [7, text]]]] for both V4 and V1–V3 ---
    com.zw3rk.bean.ledger.conway.ForecastHorizon horizon =
        new com.zw3rk.bean.ledger.conway.ForecastHorizon(
            100L,
            java.util.OptionalLong.empty(),
            com.zw3rk.bean.ledger.conway.ForecastHorizon.Kind.EXPLICIT);
    com.zw3rk.bean.ledger.conway.SlotTime cappedSlotTime =
        com.zw3rk.bean.ledger.conway.SlotTime.of(0L, 0L, horizon);
    Map<Integer, byte[]> pastHorizonV4Body = baseTopBody(4_800_000L, 200_000L);
    pastHorizonV4Body.put(3, cbor(w -> w.writeUInt(200))); // invalid_hereafter = 200 >= 100
    pastHorizonV4Body.put(
        14,
        cbor(
            w ->
                w.writeTag(258)
                    .writeArrayHeader(1)
                    .writeArrayHeader(2)
                    .writeUInt(1)
                    .writeBytes(SUCCEEDS_V4.scriptHash())));
    Mempool v4HorizonPool = newW41Mempool(baseUtxo());
    v4HorizonPool.setFullValidation(baseUtxo(), pparams(), -1, cappedSlotTime);
    Mempool.Rejected r16HorizonV4 =
        assertInstanceOf(
            Mempool.Rejected.class,
            v4HorizonPool.admit(signedTx(pastHorizonV4Body, 6, 0, SUCCEEDS_V4)));
    ConwayApplyTxErr.BadTranslation bt16HorizonV4 =
        assertInstanceOf(
            ConwayApplyTxErr.BadTranslation.class, r16HorizonV4.structured().orElseThrow());
    String expectedDetail = horizon.pastHorizonDetail(200L);
    byte[] expected16Horizon =
        cbor(
            w ->
                w.writeArrayHeader(2)
                    .writeUInt(16)
                    .writeArrayHeader(2)
                    .writeUInt(8)
                    .writeArrayHeader(2)
                    .writeUInt(8)
                    .writeArrayHeader(2)
                    .writeUInt(7)
                    .writeText(expectedDetail));
    assertArrayEquals(
        expected16Horizon,
        bt16HorizonV4.contextError(),
        "tag 16 TimeTranslationPastHorizon for PlutusV4");

    Map<Integer, byte[]> pastHorizonV3Body = baseTopBody(4_800_000L, 200_000L);
    pastHorizonV3Body.put(3, cbor(w -> w.writeUInt(200)));
    pastHorizonV3Body.put(
        9,
        cbor(
            w ->
                w.writeMapHeader(1)
                    .writeBytes(SUCCEEDS_V3.scriptHash())
                    .writeMapHeader(1)
                    .writeBytes(new byte[] {'t'})
                    .writeUInt(1)));
    pastHorizonV3Body.put(
        14,
        cbor(
            w ->
                w.writeTag(258)
                    .writeArrayHeader(1)
                    .writeArrayHeader(2)
                    .writeUInt(0)
                    .writeBytes(KH_A)));
    Mempool v3HorizonPool = newW41Mempool(baseUtxo());
    v3HorizonPool.setFullValidation(baseUtxo(), pparams(), -1, cappedSlotTime);
    Mempool.Rejected r16HorizonV3 =
        assertInstanceOf(
            Mempool.Rejected.class,
            v3HorizonPool.admit(signedTx(pastHorizonV3Body, 1, 0, SUCCEEDS_V3)));
    ConwayApplyTxErr.BadTranslation bt16HorizonV3 =
        assertInstanceOf(
            ConwayApplyTxErr.BadTranslation.class, r16HorizonV3.structured().orElseThrow());
    assertArrayEquals(
        expected16Horizon,
        bt16HorizonV3.contextError(),
        "tag 16 TimeTranslationPastHorizon for PlutusV3");

    // --- Tag 18: PointerPresentInOutput ([18, [1, 0]] for TxOutFromOutput 0) ---
    byte[] ptrAddress = new byte[5 + 28];
    ptrAddress[0] = 0x40; // enterprise/pointer stake address header (0b0100_0000)
    System.arraycopy(KH_B, 0, ptrAddress, 1, 28);
    ptrAddress[29] = 1; // slot
    ptrAddress[30] = 2; // txIx
    ptrAddress[31] = 3; // certIx
    byte[] ptrAddr32 = Arrays.copyOf(ptrAddress, 32);
    Map<Integer, byte[]> tag18Body = baseTopBody(4_800_000L, 200_000L);
    tag18Body.put(
        1,
        cbor(
            w ->
                w.writeArrayHeader(1)
                    .writeMapHeader(2)
                    .writeUInt(0)
                    .writeBytes(ptrAddr32)
                    .writeUInt(1)
                    .writeUInt(4_800_000L)));
    tag18Body.put(
        14,
        cbor(
            w ->
                w.writeTag(258)
                    .writeArrayHeader(1)
                    .writeArrayHeader(2)
                    .writeUInt(1)
                    .writeBytes(SUCCEEDS_V4.scriptHash())));
    Mempool.Rejected r18 =
        assertInstanceOf(
            Mempool.Rejected.class,
            newW41Mempool(baseUtxo()).admit(signedTx(tag18Body, 6, 0, SUCCEEDS_V4)));
    ConwayApplyTxErr.BadTranslation bt18 =
        assertInstanceOf(ConwayApplyTxErr.BadTranslation.class, r18.structured().orElseThrow());
    byte[] expected18 =
        cbor(
            w -> w.writeArrayHeader(2).writeUInt(18).writeArrayHeader(2).writeUInt(1).writeUInt(0));
    assertArrayEquals(expected18, bt18.contextError(), "tag 18 PointerPresentInOutput");

    // --- Tag 17: SubTxContextError ([17, subTxId, [18, [1, 0]]]) ---
    Map<Integer, byte[]> subBody17 = new HashMap<>();
    subBody17.put(
        0,
        cbor(
            w ->
                w.writeTag(258)
                    .writeArrayHeader(1)
                    .writeArrayHeader(2)
                    .writeBytes(TXID_1)
                    .writeUInt(1)));
    subBody17.put(
        1,
        cbor(
            w ->
                w.writeArrayHeader(1)
                    .writeMapHeader(2)
                    .writeUInt(0)
                    .writeBytes(ptrAddr32)
                    .writeUInt(1)
                    .writeUInt(5_000_000L)));
    byte[] rawSubBody17 = map(subBody17);
    byte[] subTxId17 = Blake2b.hash256(rawSubBody17);
    byte[] rawSubWits17 =
        cbor(
            w ->
                w.writeMapHeader(1)
                    .writeUInt(0)
                    .writeTag(258)
                    .writeArrayHeader(1)
                    .writeEncoded(signWitness(subTxId17, SEED_A, VKEY_A)));
    byte[] subTx17 =
        cbor(
            w ->
                w.writeArrayHeader(3)
                    .writeEncoded(rawSubBody17)
                    .writeEncoded(rawSubWits17)
                    .writeNull());
    Map<Integer, byte[]> tag17Body = baseTopBody(4_800_000L, 200_000L);
    tag17Body.put(
        14,
        cbor(
            w ->
                w.writeTag(258)
                    .writeArrayHeader(1)
                    .writeArrayHeader(2)
                    .writeUInt(1)
                    .writeBytes(SUCCEEDS_V4.scriptHash())));
    tag17Body.put(23, cbor(w -> w.writeTag(258).writeArrayHeader(1).writeEncoded(subTx17)));
    Mempool.Rejected r17 =
        assertInstanceOf(
            Mempool.Rejected.class,
            newW41Mempool(baseUtxo()).admit(signedTx(tag17Body, 6, 0, SUCCEEDS_V4)));
    ConwayApplyTxErr.BadTranslation bt17 =
        assertInstanceOf(ConwayApplyTxErr.BadTranslation.class, r17.structured().orElseThrow());
    byte[] expected17 =
        cbor(
            w ->
                w.writeArrayHeader(3).writeUInt(17).writeBytes(subTxId17).writeEncoded(expected18));
    assertArrayEquals(expected17, bt17.contextError(), "tag 17 SubTxContextError");

    // --- Tag 19: UnsupportedScriptInSubTx ([19, 2, subTxId] inside era-7 envelope) ---
    byte[] expected19 =
        cbor(
            w ->
                w.writeArrayHeader(3)
                    .writeUInt(19)
                    .writeUInt(2) // PlutusV3 = 2
                    .writeBytes(subTxId17));
    assertArrayEquals(
        expected19,
        com.zw3rk.bean.ledger.dijkstra.DijkstraPhase2.encodeUnsupportedScriptInSubTx(
            com.zw3rk.bean.ledger.conway.WitnessSet.PlutusScript.Language.V3, subTxId17),
        "tag 19 helper encodeUnsupportedScriptInSubTx");
    byte[] tag19Envelope =
        wrapDijkstraLedgerFailure(
            w ->
                w.writeArrayHeader(2)
                    .writeUInt(1)
                    .writeArrayHeader(2)
                    .writeUInt(0)
                    .writeArrayHeader(2)
                    .writeUInt(0)
                    .writeArrayHeader(2)
                    .writeUInt(1)
                    .writeArrayHeader(1)
                    .writeArrayHeader(2)
                    .writeUInt(3)
                    .writeEncoded(expected19));
    ConwayApplyTxErr.BadTranslation bt19 =
        assertInstanceOf(
            ConwayApplyTxErr.BadTranslation.class,
            HardForkApplyTxErrCodec.decodeFirst(tag19Envelope).orElseThrow());
    assertArrayEquals(expected19, bt19.contextError(), "tag 19 UnsupportedScriptInSubTx");
    assertArrayEquals(
        tag19Envelope,
        HardForkApplyTxErrCodec.encode(bt19, LeiosPrototype.W42),
        "tag 19 round-trips through era-7 W41 HardForkApplyTxErrCodec.encode");

    // --- Tag 20: DirectDepositsNotSupported ([20, {scriptAcct => 9, keyAcct => 6}]) ---
    // Ord AccountAddress: ScriptHashObj (0xf0) < KeyHashObj (0xe0) on the same network (0).
    byte[] keyAcct = accountAddress(false, 0, KH_B); // 0xe0...
    byte[] scriptAcct = accountAddress(true, 0, SH_X); // 0xf0...
    Map<Integer, byte[]> tag20Body = baseTopBody(4_799_985L, 200_000L);
    tag20Body.put(
        9,
        cbor(
            w ->
                w.writeMapHeader(1)
                    .writeBytes(SUCCEEDS_V3.scriptHash())
                    .writeMapHeader(1)
                    .writeBytes(new byte[] {'t'})
                    .writeUInt(1)));
    tag20Body.put(
        25,
        cbor(
            w ->
                w.writeMapHeader(2)
                    .writeBytes(keyAcct)
                    .writeUInt(6)
                    .writeBytes(scriptAcct)
                    .writeUInt(9)));
    Mempool.Rejected r20 =
        assertInstanceOf(
            Mempool.Rejected.class,
            newW41Mempool(baseUtxo()).admit(signedTx(tag20Body, 1, 0, SUCCEEDS_V3)));
    ConwayApplyTxErr.BadTranslation bt20 =
        assertInstanceOf(ConwayApplyTxErr.BadTranslation.class, r20.structured().orElseThrow());
    byte[] expected20 =
        cbor(
            w ->
                w.writeArrayHeader(2)
                    .writeUInt(20)
                    .writeMapHeader(2)
                    .writeBytes(scriptAcct)
                    .writeUInt(9)
                    .writeBytes(keyAcct)
                    .writeUInt(6));
    assertArrayEquals(expected20, bt20.contextError(), "tag 20 DirectDepositsNotSupported");

    // --- Tag 21: AccountBalanceIntervalsNotSupported ([21, {acct => 50, ...}]) ---
    Map<Integer, byte[]> tag21Body = baseTopBody(4_800_000L, 200_000L);
    tag21Body.put(
        9,
        cbor(
            w ->
                w.writeMapHeader(1)
                    .writeBytes(SUCCEEDS_V3.scriptHash())
                    .writeMapHeader(1)
                    .writeBytes(new byte[] {'t'})
                    .writeUInt(1)));
    tag21Body.put(
        26,
        cbor(
            w ->
                w.writeMapHeader(2)
                    .writeBytes(keyAcct)
                    .writeArrayHeader(2)
                    .writeUInt(10)
                    .writeNull()
                    .writeBytes(scriptAcct)
                    .writeUInt(50)));
    Mempool.Rejected r21 =
        assertInstanceOf(
            Mempool.Rejected.class,
            newW41Mempool(baseUtxo()).admit(signedTx(tag21Body, 1, 0, SUCCEEDS_V3)));
    ConwayApplyTxErr.BadTranslation bt21 =
        assertInstanceOf(ConwayApplyTxErr.BadTranslation.class, r21.structured().orElseThrow());
    byte[] expected21 =
        cbor(
            w ->
                w.writeArrayHeader(2)
                    .writeUInt(21)
                    .writeMapHeader(2)
                    .writeBytes(scriptAcct)
                    .writeUInt(50)
                    .writeBytes(keyAcct)
                    .writeArrayHeader(2)
                    .writeUInt(10)
                    .writeNull());
    assertArrayEquals(
        expected21, bt21.contextError(), "tag 21 AccountBalanceIntervalsNotSupported");

    // --- Tag 22: GuardScriptHashesNotSupported ([22, [sh]]) ---
    Map<Integer, byte[]> tag22Body = baseTopBody(4_800_000L, 200_000L);
    tag22Body.put(
        9,
        cbor(
            w ->
                w.writeMapHeader(1)
                    .writeBytes(SUCCEEDS_V3.scriptHash())
                    .writeMapHeader(1)
                    .writeBytes(new byte[] {'t'})
                    .writeUInt(1)));
    tag22Body.put(
        14,
        cbor(
            w ->
                w.writeTag(258)
                    .writeArrayHeader(2)
                    .writeArrayHeader(2)
                    .writeUInt(0)
                    .writeBytes(KH_A)
                    .writeArrayHeader(2)
                    .writeUInt(1)
                    .writeBytes(SUCCEEDS_V3.scriptHash())));
    Mempool.Rejected r22 =
        assertInstanceOf(
            Mempool.Rejected.class,
            newW41Mempool(baseUtxo())
                .admit(signedTx(tag22Body, new int[][] {{1, 0}, {6, 1}}, SUCCEEDS_V3)));
    ConwayApplyTxErr.BadTranslation bt22 =
        assertInstanceOf(ConwayApplyTxErr.BadTranslation.class, r22.structured().orElseThrow());
    byte[] expected22 =
        cbor(
            w ->
                w.writeArrayHeader(2)
                    .writeUInt(22)
                    .writeArrayHeader(1)
                    .writeBytes(SUCCEEDS_V3.scriptHash()));
    assertArrayEquals(expected22, bt22.contextError(), "tag 22 GuardScriptHashesNotSupported");

    // --- Tag 23: RequiredTopLevelGuardsNotSupported ([23, {[1, shX] => [I 7], [0, khA] => []}])
    // ---
    Map<Integer, byte[]> tag23Body = baseTopBody(4_800_000L, 200_000L);
    tag23Body.put(
        9,
        cbor(
            w ->
                w.writeMapHeader(1)
                    .writeBytes(SUCCEEDS_V3.scriptHash())
                    .writeMapHeader(1)
                    .writeBytes(new byte[] {'t'})
                    .writeUInt(1)));
    tag23Body.put(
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
    Mempool.Rejected r23 =
        assertInstanceOf(
            Mempool.Rejected.class,
            newW41Mempool(baseUtxo()).admit(signedTx(tag23Body, 1, 0, SUCCEEDS_V3)));
    ConwayApplyTxErr.BadTranslation bt23 =
        assertInstanceOf(ConwayApplyTxErr.BadTranslation.class, r23.structured().orElseThrow());
    // Ord Credential: ScriptHashObj [1, SH_X] < KeyHashObj [0, KH_A]; StrictMaybe Data: [7] / []
    byte[] expected23 =
        cbor(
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
    assertArrayEquals(expected23, bt23.contextError(), "tag 23 RequiredTopLevelGuardsNotSupported");

    // --- Tag 24: ScriptHashNotFoundForPurpose ([24, [0, 0]] when SPENDING#0 is key-locked) ---
    // Top tx spends key-locked input 0 (not in scriptHashesUsed), guards with V4 at [6, 0],
    // and carries an extra spending redeemer [0, 0]: V4TxInfoBuilder.transTxRedeemers resolves
    // [0, 0] to input 0, finds no script hash in scriptHashesUsed, and raises tag 24.
    Map<Integer, byte[]> tag24Body = baseTopBody(4_800_000L, 200_000L);
    tag24Body.put(
        14,
        cbor(
            w ->
                w.writeTag(258)
                    .writeArrayHeader(1)
                    .writeArrayHeader(2)
                    .writeUInt(1)
                    .writeBytes(SUCCEEDS_V4.scriptHash())));
    Mempool.Rejected r24 =
        assertInstanceOf(
            Mempool.Rejected.class,
            newW41Mempool(baseUtxo())
                .admit(signedTx(tag24Body, new int[][] {{0, 0}, {6, 0}}, SUCCEEDS_V4)));
    ConwayApplyTxErr.BadTranslation bt24 =
        assertInstanceOf(ConwayApplyTxErr.BadTranslation.class, r24.structured().orElseThrow());
    byte[] expected24 =
        cbor(
            w -> w.writeArrayHeader(2).writeUInt(24).writeArrayHeader(2).writeUInt(0).writeUInt(0));
    assertArrayEquals(expected24, bt24.contextError(), "tag 24 ScriptHashNotFoundForPurpose");
  }

  /**
   * (+) Valid W41 neighbour: the same guarded V4 transaction without a pointer output or extra
   * redeemer is admitted by the W41 mempool, while below W42 it is still refused at decode.
   */
  @Test
  void validW41NeighbourWithoutContextErrorIsAdmitted() {
    Map<Integer, byte[]> validBody = baseTopBody(4_800_000L, 200_000L);
    validBody.put(
        14,
        cbor(
            w ->
                w.writeTag(258)
                    .writeArrayHeader(1)
                    .writeArrayHeader(2)
                    .writeUInt(1)
                    .writeBytes(SUCCEEDS_V4.scriptHash())));
    byte[] rawTx = signedTx(validBody, 6, 0, SUCCEEDS_V4);

    Mempool w41 = newW41Mempool(baseUtxo());
    assertInstanceOf(Mempool.Accepted.class, w41.admit(rawTx));

    TxLevelProjection.resetForTesting();
    TxLevelProjection.arm(DijkstraTxLevels.of(LeiosPrototype.NONE));
    Mempool preW42 = new Mempool(baseUtxo(), pparams(), -1, 1_000_000L);
    preW42.setDijkstraTip(() -> true);
    Mempool.Rejected preW42Rejected = assertInstanceOf(Mempool.Rejected.class, preW42.admit(rawTx));
    assertTrue(preW42Rejected.reason().startsWith("malformed transaction:"));
  }

  /**
   * (W41-5) A PlutusV3 context error on a transaction that also carries a Conway-only body field
   * (donation, key 22) must encode the V3 context error itself ({@code ByronTxOutInContext}, {@code
   * [16, [8, [0, [1, 0]]]]}), never {@code guardConwayFeaturesForPlutusV1V2}'s V1/V2 refusal
   * ({@code TreasuryDonationFieldNotSupported}, {@code [16, [14, ...]]}).
   */
  @Test
  void v3ContextErrorOnDonationBearingTxIsNotMislabelledAsV1V2Refusal() {
    byte[] byronAddr = com.zw3rk.bean.testkit.TestAddresses.byron(0x42, true);
    Map<Integer, byte[]> body = baseTopBody(4_300_000L, 200_000L);
    body.put(
        1,
        cbor(
            w ->
                w.writeArrayHeader(1)
                    .writeMapHeader(2)
                    .writeUInt(0)
                    .writeBytes(byronAddr)
                    .writeUInt(1)
                    .writeUInt(4_300_000L)));
    body.put(22, cbor(w -> w.writeUInt(500))); // donation = 500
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
        14,
        cbor(
            w ->
                w.writeTag(258)
                    .writeArrayHeader(1)
                    .writeArrayHeader(2)
                    .writeUInt(0)
                    .writeBytes(KH_A)));
    byte[] rawV3Tx = signedTx(body, 1, 0, SUCCEEDS_V3);
    Mempool.Rejected rejected =
        assertInstanceOf(Mempool.Rejected.class, newW41Mempool(baseUtxo()).admit(rawV3Tx));
    ConwayApplyTxErr.BadTranslation bt =
        assertInstanceOf(
            ConwayApplyTxErr.BadTranslation.class, rejected.structured().orElseThrow());
    byte[] expectedByronOut =
        cbor(
            w ->
                w.writeArrayHeader(2)
                    .writeUInt(16)
                    .writeArrayHeader(2)
                    .writeUInt(8)
                    .writeArrayHeader(2)
                    .writeUInt(0)
                    .writeArrayHeader(2)
                    .writeUInt(1)
                    .writeUInt(0));
    assertArrayEquals(
        expectedByronOut,
        bt.contextError(),
        "W41-5: PlutusV3 ByronTxOutInContext on Conway mempool path must not be mislabelled as"
            + " V1/V2 TreasuryDonationFieldNotSupported");

    // Also verify DijkstraPhase2 seam path directly on the same V3 transaction
    com.zw3rk.bean.ledger.dijkstra.DijkstraTx.DecodedTransaction decodedV3Tx =
        com.zw3rk.bean.ledger.dijkstra.DijkstraTx.decodeTransaction(
            rawV3Tx, LeiosPrototype.W42);
    com.zw3rk.bean.ledger.dijkstra.DijkstraPhase2.Result seamRes =
        com.zw3rk.bean.ledger.dijkstra.DijkstraPhase2.evaluate(
            decodedV3Tx,
            baseUtxo(),
            pparams(),
            com.zw3rk.bean.ledger.conway.SlotTime.of(0L, 0L),
            12);
    assertArrayEquals(
        expectedByronOut,
        seamRes.collectErrors().getFirst().contextErrorCbor().orElseThrow(),
        "W41-5: PlutusV3 ByronTxOutInContext on DijkstraPhase2 seam path must match");
  }

  /**
   * (W41-6) Non-guarding {@code RedeemerPointerPointsToNothing} (e.g. SPEND index 5) and {@code
   * CertificateNotSupported} in a legacy Plutus context encode full tag-16 {@code
   * ConwayContextError} payloads ({@code [16, [8, [2, [tag, index]]]]} and {@code [16, [8, [8, [9,
   * txCert]]]]}), never falling back to a malformed one-element {@code [16]}.
   */
  @Test
  void nonGuardingRedeemerPointerAndCertificateNotSupportedEncodeFullTag16Payloads() {
    WitnessSet.PlutusScript v2Mint =
        new WitnessSet.PlutusScript(WitnessSet.PlutusScript.Language.V2, SUCCEEDS_V1.cbor());
    Map<Integer, byte[]> ptrBody = baseTopBody(4_800_000L, 200_000L);
    ptrBody.put(
        9,
        cbor(
            w ->
                w.writeMapHeader(1)
                    .writeBytes(v2Mint.scriptHash())
                    .writeMapHeader(1)
                    .writeBytes(new byte[] {'t'})
                    .writeUInt(1)));
    byte[] rawPtrTx = signedTx(ptrBody, new int[][] {{0, 5}, {1, 0}}, v2Mint);
    com.zw3rk.bean.ledger.dijkstra.DijkstraTx.DecodedTransaction decodedPtrTx =
        com.zw3rk.bean.ledger.dijkstra.DijkstraTx.decodeTransaction(
            rawPtrTx, LeiosPrototype.W42);
    com.zw3rk.bean.ledger.dijkstra.DijkstraPhase2.Result ptrRes =
        com.zw3rk.bean.ledger.dijkstra.DijkstraPhase2.evaluate(
            decodedPtrTx,
            baseUtxo(),
            pparams(),
            com.zw3rk.bean.ledger.conway.SlotTime.of(0L, 0L),
            12);
    byte[] expectedPtr16 =
        cbor(
            w ->
                w.writeArrayHeader(2)
                    .writeUInt(16)
                    .writeArrayHeader(2)
                    .writeUInt(8)
                    .writeArrayHeader(2)
                    .writeUInt(2)
                    .writeArrayHeader(2)
                    .writeUInt(0)
                    .writeUInt(5));
    assertArrayEquals(
        expectedPtr16,
        ptrRes.collectErrors().getFirst().contextErrorCbor().orElseThrow(),
        "W41-6: SPEND#5 RedeemerPointerPointsToNothing must encode [16, [8, [2, [0, 5]]]]");

    // CertificateNotSupported: V1 script on a tx carrying supported tag-7 cert followed by
    // Conway-only cert [17, [0, KH_A], 0] (W4-C305-5: tag 7 must be skipped!)
    byte[] supportedTag7Cert =
        cbor(
            w ->
                w.writeArrayHeader(3)
                    .writeUInt(7)
                    .writeArrayHeader(2)
                    .writeUInt(0)
                    .writeBytes(KH_A)
                    .writeUInt(2_000_000L));
    byte[] rawConwayCert =
        cbor(
            w ->
                w.writeArrayHeader(3)
                    .writeUInt(17)
                    .writeArrayHeader(2)
                    .writeUInt(0)
                    .writeBytes(KH_A)
                    .writeUInt(0));
    Map<Integer, byte[]> certBody = baseTopBody(2_800_000L, 200_000L);
    certBody.put(
        4,
        cbor(
            w ->
                w.writeTag(258)
                    .writeArrayHeader(2)
                    .writeEncoded(supportedTag7Cert)
                    .writeEncoded(rawConwayCert)));
    certBody.put(
        9,
        cbor(
            w ->
                w.writeMapHeader(1)
                    .writeBytes(SUCCEEDS_V1.scriptHash())
                    .writeMapHeader(1)
                    .writeBytes(new byte[] {'t'})
                    .writeUInt(1)));
    byte[] rawCertTx = signedTx(certBody, 1, 0, SUCCEEDS_V1);
    com.zw3rk.bean.ledger.dijkstra.DijkstraTx.DecodedTransaction decodedCertTx =
        com.zw3rk.bean.ledger.dijkstra.DijkstraTx.decodeTransaction(
            rawCertTx, LeiosPrototype.W42);
    com.zw3rk.bean.ledger.dijkstra.DijkstraPhase2.Result certRes =
        com.zw3rk.bean.ledger.dijkstra.DijkstraPhase2.evaluate(
            decodedCertTx,
            baseUtxo(),
            pparams(),
            com.zw3rk.bean.ledger.conway.SlotTime.of(0L, 0L),
            12);
    byte[] expectedCert16 =
        cbor(
            w ->
                w.writeArrayHeader(2)
                    .writeUInt(16)
                    .writeArrayHeader(2)
                    .writeUInt(8)
                    .writeArrayHeader(2)
                    .writeUInt(8)
                    .writeArrayHeader(2)
                    .writeUInt(9)
                    .writeEncoded(rawConwayCert));
    assertArrayEquals(
        expectedCert16,
        certRes.collectErrors().getFirst().contextErrorCbor().orElseThrow(),
        "W41-6 / W4-C305-5: CertificateNotSupported must skip tag 7 and encode"
            + " [16, [8, [8, [9, txCert]]]]");
  }

  /**
   * (W41-7 & DUPASSET-3 / W4-S305-4) {@code LedgerDryRun} emits era-7 Dijkstra {@code
   * HardForkApplyTxErr} bytes under {@link LeiosPrototype#W41}, and {@link HardForkApplyTxErrCodec}
   * encodes and decodes {@link ConwayApplyTxErr.ValueNotConserved} asset quantities in {@code
   * [2^63, 2^64-1]} (uint64) and {@code >= 2^64} (CBOR tag-2 bignum) without throwing {@link
   * ArithmeticException}.
   */
  @Test
  void ledgerDryRunEmitsW41Era7EnvelopeAndLargeAssetQuantitiesRoundTripWithoutOverflow() {
    TxLevelProjection.resetForTesting();
    TxLevelProjection.arm(DijkstraTxLevels.of(LeiosPrototype.W42));

    Map<Integer, byte[]> dryRunBody = baseTopBody(4_999_000L, 1_000L);
    byte[] rawBody = map(dryRunBody);
    byte[] txId = Blake2b.hash256(rawBody);
    byte[] rawWits =
        cbor(
            w ->
                w.writeMapHeader(1)
                    .writeUInt(0)
                    .writeTag(258)
                    .writeArrayHeader(1)
                    .writeEncoded(signWitness(txId, SEED_A, VKEY_A)));
    byte[] conwayEnvelopeTx =
        cbor(
            w ->
                w.writeArrayHeader(4)
                    .writeEncoded(rawBody)
                    .writeEncoded(rawWits)
                    .writeBool(true)
                    .writeNull());
    com.zw3rk.bean.ledger.conway.api.LedgerDryRun.Outcome outcome =
        com.zw3rk.bean.ledger.conway.api.LedgerDryRun.validate(
            new com.zw3rk.bean.ledger.conway.api.LedgerDryRun.Request(
                conwayEnvelopeTx,
                ref -> java.util.Optional.empty(),
                null,
                -1,
                null,
                java.util.OptionalLong.empty(),
                com.zw3rk.bean.ledger.conway.api.LedgerDryRun.ValidationMode.PHASE_ONE));
    byte[] dryRunErrCbor =
        outcome.structuredFailure().orElseThrow().hardForkApplyTxErrCbor().orElseThrow();
    assertEquals(0x81, dryRunErrCbor[0] & 0xff);
    assertEquals(0x82, dryRunErrCbor[1] & 0xff);
    assertEquals(
        DIJKSTRA_ERA_INDEX,
        dryRunErrCbor[2] & 0xff,
        "W41-7: LedgerDryRun under W41 must emit era-7 Dijkstra HardForkApplyTxErr bytes");
    assertInstanceOf(
        ConwayApplyTxErr.BadInputsUtxo.class,
        HardForkApplyTxErrCodec.decodeFirst(dryRunErrCbor).orElseThrow());

    // W4-C305-6: invalid cardano.bean.leios.prototype property must be caught as INTERNAL_ERROR
    TxLevelProjection.resetForTesting();
    String prevProto = System.setProperty(LeiosPrototype.PROPERTY, "invalid-prototype");
    try {
      com.zw3rk.bean.ledger.conway.api.LedgerDryRun.Outcome badPropOutcome =
          com.zw3rk.bean.ledger.conway.api.LedgerDryRun.validate(
              new com.zw3rk.bean.ledger.conway.api.LedgerDryRun.Request(
                  conwayEnvelopeTx,
                  ref -> java.util.Optional.empty(),
                  null,
                  -1,
                  null,
                  java.util.OptionalLong.empty(),
                  com.zw3rk.bean.ledger.conway.api.LedgerDryRun.ValidationMode.PHASE_ONE));
      assertEquals(
          outcome.rejection(),
          badPropOutcome.rejection(),
          "an unarmed dry run does not read -Dcardano.bean.leios.prototype");
    } finally {
      if (prevProto == null) {
        System.clearProperty(LeiosPrototype.PROPERTY);
      } else {
        System.setProperty(LeiosPrototype.PROPERTY, prevProto);
      }
      TxLevelProjection.arm(DijkstraTxLevels.of(LeiosPrototype.W42));
    }

    // DUPASSET-3 / W4-S305-4 / W4-C305-6: asset quantities of 2^63 (uint64) and 2^64 (tag-2 bignum)
    java.math.BigInteger twoPow63 = java.math.BigInteger.ONE.shiftLeft(63);
    java.math.BigInteger twoPow64 = java.math.BigInteger.ONE.shiftLeft(64);
    com.zw3rk.bean.ledger.conway.AssetId assetA =
        new com.zw3rk.bean.ledger.conway.AssetId(SH_X, new byte[] {'a'});
    com.zw3rk.bean.ledger.conway.AssetId assetB =
        new com.zw3rk.bean.ledger.conway.AssetId(SH_X, new byte[] {'b'});
    Map<com.zw3rk.bean.ledger.conway.AssetId, java.math.BigInteger> qMap =
        new java.util.LinkedHashMap<>();
    qMap.put(assetA, twoPow63);
    qMap.put(assetB, twoPow64);
    ConwayApplyTxErr.ValueNotConserved vnc =
        new ConwayApplyTxErr.ValueNotConserved(
            1_000_000L, MultiAsset.EMPTY, 1_000_000L, new MultiAsset(qMap));
    byte[] encodedConway = HardForkApplyTxErrCodec.encode(vnc);
    String conwayHex = HexFormat.of().formatHex(encodedConway);
    assertTrue(
        conwayHex.contains("41611b8000000000000000"),
        "2^63 must encode as uint64 1b8000000000000000: " + conwayHex);
    assertTrue(
        conwayHex.contains("4162c249010000000000000000"),
        "2^64 must encode as tag-2 bignum c249010000000000000000: " + conwayHex);
    assertEquals(vnc, HardForkApplyTxErrCodec.decodeFirst(encodedConway).orElseThrow());
    byte[] encodedW41 = HardForkApplyTxErrCodec.encode(vnc, LeiosPrototype.W42);
    String w41Hex = HexFormat.of().formatHex(encodedW41);
    assertTrue(
        w41Hex.contains("41611b8000000000000000"),
        "2^63 must encode as uint64 1b8000000000000000: " + w41Hex);
    assertTrue(
        w41Hex.contains("4162c249010000000000000000"),
        "2^64 must encode as tag-2 bignum c249010000000000000000: " + w41Hex);
    assertEquals(vnc, HardForkApplyTxErrCodec.decodeFirst(encodedW41).orElseThrow());
  }
}
