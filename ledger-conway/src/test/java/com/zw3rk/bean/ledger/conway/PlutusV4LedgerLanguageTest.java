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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.WitnessSet.PlutusScript.Language;
import com.zw3rk.bean.plutus.uplc.CostModel;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import com.zw3rk.bean.plutus.uplc.ExBudget;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Plutus V4 step L1 (J4): PlutusV4 as a ledger language. The rules, cardano-ledger {@code
 * 505fa72260632fca6df33e18e18719730bf9a460} (the same lines at the pin {@code a8202cd7f3}; the
 * relays' {@code cardano-ledger-conway-1.22.1.0} at the line numbers given in brackets):
 *
 * <ul>
 *   <li>{@code Language} has a fourth constructor {@code PlutusV4}, wire value 3 ({@code
 *       libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Language.hs:273-279} [{@code
 *       :225-231}]);
 *   <li>its script hash is {@code Blake2b-224(0x04 ‖ PlutusBinary)} ({@code plutusLanguageTag _ =
 *       0x04}, {@code :586} [{@code :541}]; {@code hashPlutusScript}, {@code :201-205});
 *   <li>its cost model is language 3 of {@code cost_models}, read with PlutusV3's parameter names
 *       and evaluation context ({@code Plutus/CostModels.hs:266, :289} [{@code :264, :287}]), and
 *       the ledger deserialises and runs the script as PlutusV3 ({@code Language.hs:582-601});
 *   <li>its script-integrity language view is {@code latestLangDepView}: the bare tag {@code 0x03}
 *       and the cost model as a definite list ({@code eras/alonzo/impl/src/Cardano/Ledger/Alonzo/
 *       PParams.hs:553, :568} [{@code :564, :579}]).
 * </ul>
 *
 * The example scripts and their {@code ScriptHash} comments are upstream's ({@code
 * libs/cardano-ledger-core/testlib/Test/Cardano/Ledger/Plutus/Examples.hs} at {@code 505fa722}: the
 * "Preprocessed PlutusV4 Script" arms of {@code alwaysSucceedsNoDatum}, {@code alwaysFailsNoDatum}
 * and {@code purposeIsWellformedNoDatum}, {@code :89-105}, {@code :766-800}).
 */
final class PlutusV4LedgerLanguageTest {

  private static final HexFormat HEX = HexFormat.of();

  /** {@code alwaysSucceedsNoDatum SPlutusV4} ({@code Examples.hs:102-105}). */
  private static final String ALWAYS_SUCCEEDS_V4 =
      "58590102003322232993370e90014800c880094a39900191000a4532600c00328009803800a500249285288993"
          + "19801a49035054350049a930dd54c9bac001914800c8a400645001006802400a6eb8c024004244440045742ae7"
          + "01";

  /** {@code alwaysFailsNoDatum SPlutusV4}. */
  private static final String ALWAYS_FAILS_V4 =
      "584c0102009800aba1ab9cabd84888a64cc00920043758003223293370e90014800c880094a19900191000a45"
          + "32601200328009805000a50024928d280375400499319801a49035054350049a931";

  /** {@code purposeIsWellformedNoDatum SPlutusV4} ({@code Examples.hs:766-800}). */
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

  /** {@code alwaysSucceedsNoDatum SPlutusV3} ({@code Examples.hs:82-87}), the V3 neighbour. */
  private static final String ALWAYS_SUCCEEDS_V3 =
      "58ab0101009800aab9daba2ab9aaab9eaba1ab9c48888889660026464b30013370e90011804800c4cc00888c8c"
          + "94cd4d6600266e1d2000001891909118010019805000c56600266e1d200200189091000c5900b2016300a00221"
          + "4a02944c030004dd518038009803000c528a00e37546a66002446464253001005801c009001180398050011803"
          + "00098029baa0022220012233002300500130080018a4d1326330024901035054350049900501";

  private static WitnessSet.PlutusScript script(Language language, String hex) {
    return new WitnessSet.PlutusScript(language, HEX.parseHex(hex));
  }

  // ---- T3: the hash of upstream's V4 example scripts ---------------------------------------

  /**
   * (−) A PlutusV4 script hashes with prefix {@code 0x04}: each example's hash is its upstream
   * {@code ScriptHash} comment ({@code Examples.hs:88, :243, :766}).
   */
  @Test
  void v4ExampleScriptsHashToTheirUpstreamScriptHash() {
    assertEquals(
        "df3c23786bd8473dcf099b4b34b9d04944701b65d369a53052a2819c",
        HEX.formatHex(script(Language.V4, ALWAYS_SUCCEEDS_V4).scriptHash()));
    assertEquals(
        "b9b514f0e07b6ab86a525ed4b9af93c812c400bff4d8f0d836ef2b8d",
        HEX.formatHex(script(Language.V4, ALWAYS_FAILS_V4).scriptHash()));
    assertEquals(
        "c17ef442371ccb694a6c43ce6c8e2980bbdb2bd5bfa486b641ea4980",
        HEX.formatHex(script(Language.V4, PURPOSE_IS_WELLFORMED_NO_DATUM_V4).scriptHash()));
  }

  /** (+) The V3 neighbour keeps prefix {@code 0x03} ({@code Examples.hs:69}). */
  @Test
  void aV3ExampleScriptStillHashesWithPrefixThree() {
    assertEquals(
        "5eeda416cb7ee9cbafbf648b044c5f0cfd3e1f1f4b280f575676432a",
        HEX.formatHex(script(Language.V3, ALWAYS_SUCCEEDS_V3).scriptHash()));
  }

  /** (+) The ordinals are the ledger's wire values: V1 to V3 keep 0 to 2, V4 is 3. */
  @Test
  void ordinalsAreTheLedgerLanguageValues() {
    assertEquals(CostModels.PLUTUS_V1, Language.V1.ordinal());
    assertEquals(CostModels.PLUTUS_V2, Language.V2.ordinal());
    assertEquals(CostModels.PLUTUS_V3, Language.V3.ordinal());
    assertEquals(CostModels.PLUTUS_V4, Language.V4.ordinal());
    assertEquals(4, Language.values().length);
  }

  // ---- the script-integrity language view ---------------------------------------------------

  /** (−) The V4 view: key {@code 0x03}, the cost model as a definite list. */
  @Test
  void theV4LanguageViewIsTheBareTagAndADefiniteList() {
    assertEquals(
        "a103830121" + "03",
        HEX.formatHex(ScriptIntegrity.languageViews(Map.of(Language.V4, new long[] {1, -2, 3}))));
  }

  /**
   * (+) V1, V3 and V4 together: the one-byte keys {@code 0x02}, {@code 0x03} sort before V1's
   * double-bagged {@code 0x41 0x00} (shortLex), V1's value an indefinite list in a byte string.
   */
  @Test
  void theV4ViewSortsBesideTheOthers() {
    Map<Language, long[]> views = new LinkedHashMap<>();
    views.put(Language.V1, new long[] {5});
    views.put(Language.V4, new long[] {7});
    views.put(Language.V3, new long[] {6});
    assertEquals(
        "a3" + "02" + "8106" + "03" + "8107" + "4100" + "439f05ff",
        HEX.formatHex(ScriptIntegrity.languageViews(views)));
  }

  /**
   * (−) The {@code script_data_hash} of a fixed transaction whose only Plutus language is V4:
   * redeemers {@code {[0, 0] => [0, [1, 2]]}}, no datums, cost model 3 = {@code [1, 2, 3]}. The
   * expected hash is taken by a second route: Blake2b-256 over the hand-written preimage {@code
   * redeemers ‖ {3: [1, 2, 3]}} (and pinned as hex, computed independently with Python's {@code
   * hashlib.blake2b(digest_size=32)}).
   */
  @Test
  void theScriptIntegrityHashOfAFixedV4Transaction() {
    byte[] redeemers = HEX.parseHex("a18200008200820102");
    byte[] witnessSet = HEX.parseHex("a105" + "a18200008200820102");
    CostModels costModels =
        new CostModels(
            Map.of(
                CostModels.PLUTUS_V3,
                new long[] {9, 9},
                CostModels.PLUTUS_V4,
                new long[] {1, 2, 3}));
    byte[] computed =
        ScriptIntegrity.scriptDataHash(witnessSet, Set.of(Language.V4), costModels, 12)
            .orElseThrow();
    byte[] preimage = new byte[redeemers.length + 6];
    System.arraycopy(redeemers, 0, preimage, 0, redeemers.length);
    System.arraycopy(HEX.parseHex("a10383010203"), 0, preimage, redeemers.length, 6);
    assertArrayEquals(Blake2b.hash256(preimage), computed);
    assertEquals(
        "adeeaac95691914a8600ca52c0b08d536b98c342cdba14a558ff974de4f12aa7",
        HEX.formatHex(computed));
  }

  // ---- the cost model: language 3's vector, PlutusV3's names and template -------------------

  private static final ExBudget HUGE = new ExBudget(Long.MAX_VALUE, Long.MAX_VALUE);

  private static ProtocolParams pparamsWith(CostModels costModels) {
    return new ProtocolParams(0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, 0, 0, 0, costModels);
  }

  /** Startup, one term step and one {@code addInteger}: what a CEK evaluation charges. */
  private static ExBudget spend(CostModel cost) {
    cost.chargeStartup();
    cost.addTermCost(new UplcAst.Term.Variable(new UplcAst.Name("x", 1)));
    cost.addBuiltinCost(
        UplcAst.BuiltinFunction.ADD_INTEGER,
        List.of(
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(7)),
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(11))));
    return cost.total();
  }

  /**
   * (−) A V4 script is costed with cost model 3, read with PlutusV3's names: with the variant-E
   * vector under language 3 and a perturbed one under language 2, V4 charges exactly the variant-E
   * default, and V3 does not.
   */
  @Test
  void aV4ScriptIsCostedWithCostModelThreeUnderV3Names() {
    long[] variantE = CostModelFromFlat.flattenVariantE(PlutusLanguage.PLUTUS_V3);
    long[] perturbed = variantE.clone();
    for (int i = 0; i < perturbed.length; i++) {
      if (perturbed[i] != Long.MAX_VALUE) {
        perturbed[i] += 1000;
      }
    }
    ProtocolParams pp =
        pparamsWith(
            new CostModels(
                Map.of(CostModels.PLUTUS_V3, perturbed, CostModels.PLUTUS_V4, variantE)));
    ExBudget v4 = spend(Phase2Validator.costModelFor(Language.V4, pp, HUGE, 12));
    assertEquals(spend(new CostModel(HUGE)), v4, "cost model 3 under PlutusV3's names");
    assertNotEquals(spend(Phase2Validator.costModelFor(Language.V3, pp, HUGE, 12)), v4);
  }

  /**
   * (−) Without cost model 3 a V4 script has no cost model, as a V3 script without cost model 2 has
   * none: upstream fails script collection with {@code NoCostModel} (cardano-ledger {@code
   * a8202cd7f3} {@code eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/Evaluate.hs:159}, reached
   * from {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra.hs:157}), so neither cost model 2
   * nor a template stands in for it (X60).
   */
  @Test
  void withoutCostModelThreeAV4ScriptHasNoCostModel() {
    long[] perturbed = CostModelFromFlat.flattenVariantE(PlutusLanguage.PLUTUS_V3).clone();
    perturbed[0] += 1000;
    ProtocolParams pp = pparamsWith(new CostModels(Map.of(CostModels.PLUTUS_V3, perturbed)));
    IllegalStateException e =
        assertThrows(
            IllegalStateException.class,
            () -> Phase2Validator.costModelFor(Language.V4, pp, HUGE, 12));
    assertEquals("NoCostModel: no deployed cost model for PlutusV4", e.getMessage());
  }

  /**
   * (−) A V4 script, deserialised by the ledger as V3, refuses bytes after its byte string ({@code
   * RemainderError}); the exact wrapper is unwrapped.
   */
  @Test
  void aV4ScriptRefusesARemainderAsV3Does() {
    byte[] exact = HEX.parseHex(ALWAYS_SUCCEEDS_V4);
    assertEquals(exact.length - 2, Phase2Validator.scriptFlat(exact, Language.V4).length);
    byte[] withRemainder = HEX.parseHex(ALWAYS_SUCCEEDS_V4 + "00");
    assertThrows(
        IllegalArgumentException.class,
        () -> Phase2Validator.scriptFlat(withRemainder, Language.V4));
  }

  // ---- the snapshot tuple ------------------------------------------------------------------

  private static Transaction.Input in(int b) {
    byte[] id = new byte[32];
    java.util.Arrays.fill(id, (byte) b);
    return new Transaction.Input(id, 0);
  }

  /**
   * (−) A V4 reference script survives bean's snapshot save and resume as a V4 script with its own
   * tuple tag; V1 to V3 keep tags 1 to 3 and native keeps 4 ({@code LedgerSnapshot}).
   */
  @Test
  void aV4ReferenceScriptRoundTripsTheSnapshot() {
    WitnessSet.PlutusScript v4 = script(Language.V4, ALWAYS_SUCCEEDS_V4);
    WitnessSet.PlutusScript v3 = script(Language.V3, ALWAYS_SUCCEEDS_V3);
    Map<Transaction.Input, UtxoEntry> utxo = new LinkedHashMap<>();
    utxo.put(
        in(1),
        new UtxoEntry(
            2_000_000,
            Credential.scriptHash(v4.scriptHash()),
            null,
            MultiAsset.EMPTY,
            v4,
            v4.scriptHash(),
            null,
            91));
    utxo.put(
        in(2),
        new UtxoEntry(
            2_000_000,
            Credential.scriptHash(v3.scriptHash()),
            null,
            MultiAsset.EMPTY,
            v3,
            v3.scriptHash(),
            null,
            173));
    byte[] bytes = LedgerSnapshot.encode(new LedgerPoint(7, new byte[32]), utxo);
    LedgerSnapshot.Loaded loaded = LedgerSnapshot.decode(bytes);
    WitnessSet.PlutusScript back4 = loaded.utxo().get(in(1)).referenceScript();
    assertEquals(Language.V4, back4.language());
    assertArrayEquals(v4.cbor(), back4.cbor());
    assertArrayEquals(v4.scriptHash(), loaded.utxo().get(in(1)).referenceScriptHash());
    WitnessSet.PlutusScript back3 = loaded.utxo().get(in(2)).referenceScript();
    assertEquals(Language.V3, back3.language());
    assertArrayEquals(v3.cbor(), back3.cbor());
    assertArrayEquals(bytes, LedgerSnapshot.encode(loaded.tip(), loaded.utxo()));
  }
}
