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
package com.zw3rk.bean.node.genesis;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.GenesisPParams;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.StockShapes;
import java.lang.foreign.MemorySegment;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * B1 T0-T2: the live genesis files, their hashes, and the 54 entries built from them. The expected
 * entries are written out by hand from the JSON and the upstream rules (cardano-ledger {@code
 * 505fa722}); see {@code DESIGN-genesis-params.md} section 3.2. They are not produced by the code
 * under test.
 */
final class GenesisParamInputsTest {

  private static final HexFormat HEX = HexFormat.of();

  /** {@code *GenesisHash} of iohk-nix d68984be {@code cardano-lib/leios-config.nix}. */
  private static final Map<String, String> HASHES =
      Map.of(
          "shelley", "d1b19e006c1198fb7ac9d53073c1a9f77acb1a9474c92310006ae4418290cda3",
          "alonzo", "a0f11e3609a551b5f6cb8feeeea30cb5b70839ec9dffcd726a5323a1e3f3b12a",
          "conway", "7e237f0c935539f5571297e3171946dd83929719496cbf51d0dab814a47ae0de",
          "dijkstra", "868a465b7115ae653ec532f46eca1a31a89211a96e810d78f82d6e60e3cdca87");

  @Test
  void t0TheVendoredFilesAreTheLiveOnes() throws Exception {
    for (Map.Entry<String, String> e : HASHES.entrySet()) {
      byte[] file = LiveGenesisFiles.bytes(LiveGenesisFiles.DIR + e.getKey() + "-genesis.json");
      assertEquals(e.getValue(), HEX.formatHex(Blake2b.hash256(file)), e.getKey());
    }
  }

  private static GenesisPParams.Inputs live() throws Exception {
    ShelleyGenesis shelley = ShelleyGenesis.parse(LiveGenesisFiles.text("shelley-genesis.json"));
    return GenesisParamInputs.parse(
        shelley,
        LiveGenesisFiles.text("alonzo-genesis.json"),
        LiveGenesisFiles.text("conway-genesis.json"),
        LiveGenesisFiles.text("dijkstra-genesis.json"));
  }

  // ---- hand encoders (the oracle side)

  private static byte[] u(long v) {
    return new CborWriter().writeUInt(v).toByteArray();
  }

  private static byte[] r(long n, long d) {
    return new CborWriter()
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(n)
        .writeUInt(d)
        .toByteArray();
  }

  private static byte[] pair(long a, long b) {
    return new CborWriter().writeArrayHeader(2).writeUInt(a).writeUInt(b).toByteArray();
  }

  private static byte[] ratios(long... nd) {
    CborWriter w = new CborWriter().writeArrayHeader(nd.length / 2);
    for (int i = 0; i < nd.length; i += 2) {
      w.writeEncoded(r(nd[i], nd[i + 1]));
    }
    return w.toByteArray();
  }

  private static byte[] none() {
    return new CborWriter().writeNull().toByteArray();
  }

  /** Expected cost models: the extraConfig vectors for 0-2, the dijkstra vector for 3. */
  private static byte[] models() throws Exception {
    Map<?, ?> alonzo =
        (Map<?, ?>) DiagnosticsJson.parse(LiveGenesisFiles.text("alonzo-genesis.json"));
    Map<?, ?> extra = (Map<?, ?>) ((Map<?, ?>) alonzo.get("extraConfig")).get("costModels");
    Map<?, ?> dijkstra =
        (Map<?, ?>) DiagnosticsJson.parse(LiveGenesisFiles.text("dijkstra-genesis.json"));
    CborWriter w = new CborWriter().writeMapHeader(4);
    String[] names = {"PlutusV1", "PlutusV2", "PlutusV3"};
    for (int i = 0; i < 3; i++) {
      w.writeUInt(i).writeEncoded(vector((List<?>) extra.get(names[i])));
    }
    w.writeUInt(3).writeEncoded(vector((List<?>) dijkstra.get("plutusV4CostModel")));
    return w.toByteArray();
  }

  /**
   * A cost-model vector in upstream's form: definite up to 23 elements, indefinite {@code 9f ...
   * ff} above (cardano-ledger 9df9f98c {@code Encoder.hs:499-508}, threshold {@code :443}). The
   * oracle is the Haskell node's epoch-33 reply, {@code haskell-pparams-epoch33.cbor}.
   */
  private static byte[] vector(List<?> values) {
    boolean indefinite = values.size() > 23;
    CborWriter w = new CborWriter();
    if (indefinite) {
      w.beginIndefiniteArray();
    } else {
      w.writeArrayHeader(values.size());
    }
    for (Object v : values) {
      w.writeInt((Long) v);
    }
    if (indefinite) {
      w.writeBreak();
    }
    return w.toByteArray();
  }

  private static List<byte[]> expected() throws Exception {
    byte[] version = pair(12, 0);
    byte[][] e = {
      u(44),
      u(155_381),
      u(90_112),
      u(16_384),
      u(1_100),
      u(2_000_000),
      u(500_000_000),
      u(18),
      u(150),
      r(3, 10),
      r(3, 1000),
      r(1, 5),
      version,
      u(170_000_000),
      u(4_310),
      models(),
      new CborWriter()
          .writeArrayHeader(2)
          .writeEncoded(r(577, 10_000))
          .writeEncoded(r(721, 10_000_000))
          .toByteArray(),
      pair(16_500_000, 10_000_000_000L),
      pair(72_000_000, 20_000_000_000L),
      u(5_000),
      u(150),
      u(3),
      ratios(51, 100, 51, 100, 51, 100, 51, 100, 51, 100),
      ratios(67, 100, 67, 100, 3, 5, 3, 4, 3, 5, 67, 100, 67, 100, 67, 100, 3, 4, 67, 100),
      u(3),
      u(293),
      u(120),
      u(100_000_000_000L),
      u(500_000_000),
      u(20),
      r(15, 1),
      u(1_048_576),
      u(204_800),
      u(25_600),
      r(6, 5),
      none(),
      r(3, 200),
      u(1_000),
      u(4_000),
      u(7_000),
      u(900),
      r(3, 4),
      u(40_000),
      u(260_000),
      pair(720_000_000, 200_000_000_000L),
      u(1_048_576),
      u(0),
      r(1, 1),
      u(0),
      u(0),
      new byte[] {(byte) 0x80},
      r(0, 1),
      u(0),
      u(0)
    };
    return List.of(e);
  }

  @Test
  void t1GoldenArray() throws Exception {
    List<byte[]> built = GenesisPParams.build(live());
    List<byte[]> want = expected();
    assertEquals(GenesisPParams.WIDTH, built.size());
    assertEquals(want.size(), built.size());
    for (int i = 0; i < want.size(); i++) {
      assertArrayEquals(want.get(i), built.get(i), "entry " + i);
    }
  }

  @Test
  void t1CostModelLanguagesAndLengths() throws Exception {
    CostModels m =
        CostModels.decode(
            new CborReader(MemorySegment.ofArray(GenesisPParams.build(live()).get(15))));
    assertEquals(332, m.forLanguage(0).orElseThrow().length);
    assertEquals(332, m.forLanguage(1).orElseThrow().length);
    assertEquals(350, m.forLanguage(2).orElseThrow().length);
    assertEquals(251, m.forLanguage(3).orElseThrow().length);
  }

  @Test
  void t2ShapeAndWidth() throws Exception {
    byte[] array = GenesisPParams.toArray(GenesisPParams.build(live()));
    assertTrue(StockShapes.isProtocolParameters(array, LeiosPrototype.W42));
    ProtocolParams wide = SnapshotLoader.protocolParamsFromArray(array);
    assertEquals(44, wide.minFeeA());
    assertEquals(4_310, wide.coinsPerUtxoByte());
    assertEquals(1_048_576, wide.maxRefScriptSizePerBlock());
    assertEquals(204_800, wide.maxRefScriptSizePerTx());
    assertEquals(16_500_000, wide.maxTxExUnitsMem());
    assertEquals(72_000_000, wide.maxBlockExUnitsMem());
    assertEquals(100_000_000_000L, wide.govActionDeposit());
  }

  /** Narrow decodes agree with the wide one on every field the narrow array carries. */
  @Test
  void t2WideAndNarrowDecodeAgree() throws Exception {
    List<byte[]> entries = GenesisPParams.build(live());
    ProtocolParams wide = SnapshotLoader.protocolParamsFromArray(GenesisPParams.toArray(entries));
    for (int width : new int[] {33, 35}) {
      ProtocolParams narrow =
          SnapshotLoader.protocolParamsFromArray(GenesisPParams.toArray(entries.subList(0, width)));
      assertEquals(wide, narrow, "width " + width);
    }
    ProtocolParams conway =
        SnapshotLoader.protocolParamsFromArray(GenesisPParams.toArray(entries.subList(0, 31)));
    assertEquals(
        wide,
        conway.withRefScriptCaps(wide.maxRefScriptSizePerTx(), wide.maxRefScriptSizePerBlock()));
  }

  /**
   * T3 negative control: the same files without the alonzo {@code extraConfig} (as the abandoned
   * chain's alonzo-genesis had it) and with protocol version 11 (as its shelley-genesis had it).
   */
  @Test
  void t3WithoutExtraConfigTheModelsAreTheGenesisFieldsOnly() throws Exception {
    String alonzo = LiveGenesisFiles.text("alonzo-genesis.json");
    int at = alonzo.indexOf("\"extraConfig\"");
    int open = alonzo.indexOf('{', at);
    int depth = 0;
    int end = open;
    for (; end < alonzo.length(); end++) {
      char c = alonzo.charAt(end);
      depth += c == '{' ? 1 : c == '}' ? -1 : 0;
      if (depth == 0) {
        break;
      }
    }
    String stripped =
        alonzo.substring(0, at) + alonzo.substring(end + 1).replaceFirst("^\\s*,", "");
    stripped = stripped.replaceAll(",\\s*}\\s*$", "}");
    String shelleyText =
        LiveGenesisFiles.text("shelley-genesis.json").replace("\"major\": 12", "\"major\": 11");
    GenesisPParams.Inputs in =
        GenesisParamInputs.parse(
            ShelleyGenesis.parse(shelleyText),
            stripped,
            LiveGenesisFiles.text("conway-genesis.json"),
            LiveGenesisFiles.text("dijkstra-genesis.json"));
    List<byte[]> built = GenesisPParams.build(in);
    CostModels m = CostModels.decode(new CborReader(MemorySegment.ofArray(built.get(15))));
    assertEquals(List.of(0, 2, 3), List.copyOf(new java.util.TreeSet<>(m.byLanguage().keySet())));
    assertEquals(166, m.forLanguage(0).orElseThrow().length);
    assertEquals(251, m.forLanguage(2).orElseThrow().length);
    assertEquals(251, m.forLanguage(3).orElseThrow().length);
    assertArrayEquals(pair(11, 0), built.get(12));
  }

  @Test
  void namedAlonzoPlutusV1CostModelProducesIdenticalInitialMap() throws Exception {
    String alonzoArrayJson = LiveGenesisFiles.text("alonzo-genesis.json");
    var fromArray = GenesisParamInputs.alonzoParams(alonzoArrayJson);
    long[] expectedV1 =
        CostModels.decode(new CborReader(MemorySegment.ofArray(fromArray.costModelsCbor())))
            .forLanguage(CostModels.PLUTUS_V1)
            .orElseThrow();
    assertEquals(166, expectedV1.length);

    List<String> v1Names =
        com.zw3rk.bean.plutus.uplc.CostModelParamOrder.names(
                com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage.PLUTUS_V1)
            .subList(0, 166);
    StringBuilder obj = new StringBuilder("{");
    for (int i = 0; i < 166; i++) {
      if (i > 0) {
        obj.append(", ");
      }
      String key =
          switch (v1Names.get(i)) {
            case "blake2b_256-cpu-arguments-intercept" -> "blake2b-cpu-arguments-intercept";
            case "blake2b_256-cpu-arguments-slope" -> "blake2b-cpu-arguments-slope";
            case "blake2b_256-memory-arguments" -> "blake2b-memory-arguments";
            case "verifyEd25519Signature-cpu-arguments-intercept" ->
                "verifySignature-cpu-arguments-intercept";
            case "verifyEd25519Signature-cpu-arguments-slope" ->
                "verifySignature-cpu-arguments-slope";
            case "verifyEd25519Signature-memory-arguments" -> "verifySignature-memory-arguments";
            default -> v1Names.get(i);
          };
      obj.append('"').append(key).append("\": ").append(expectedV1[i]);
    }
    obj.append('}');

    int costModelsAt = alonzoArrayJson.indexOf("\"costModels\"");
    int v1At = alonzoArrayJson.indexOf("\"PlutusV1\"", costModelsAt);
    int arrStart = alonzoArrayJson.indexOf('[', v1At);
    int arrEnd = alonzoArrayJson.indexOf(']', arrStart);
    String alonzoObjectJson =
        alonzoArrayJson.substring(0, arrStart) + obj + alonzoArrayJson.substring(arrEnd + 1);

    var fromObject = GenesisParamInputs.alonzoParams(alonzoObjectJson);
    assertArrayEquals(fromArray.costModelsCbor(), fromObject.costModelsCbor());
  }

  /**
   * The v8-preview shape: {@code costModels.PlutusV1} names every parameter the build knows (the
   * current enum length, canonical spellings) instead of the preview era's 166 legacy-spelled
   * names. It parses to the flat vector in enum order — the map ci-bench-plutus failed to read,
   * which left {@code GetCurrentPParams} with no PlutusV1 model.
   */
  @Test
  void v8NamedPlutusV1AtOrderLengthParsesInEnumOrder() throws Exception {
    String alonzoJson = LiveGenesisFiles.text("alonzo-genesis.json");
    List<Number> values = extraConfigV1(alonzoJson);
    List<String> names =
        com.zw3rk.bean.plutus.uplc.CostModelParamOrder.names(
            com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage.PLUTUS_V1);
    // The fixture is the deployed 332-name vector; the enum has grown past it (plutus 1.73).
    names = names.subList(0, values.size());
    assertEquals(values.size(), names.size());
    StringBuilder obj = new StringBuilder("{");
    for (int i = 0; i < names.size(); i++) {
      if (i > 0) {
        obj.append(", ");
      }
      obj.append('"').append(names.get(i)).append("\": ").append(values.get(i));
    }
    obj.append('}');
    var parsed = GenesisParamInputs.alonzoParams(swapBaseV1(alonzoJson, obj.toString()));
    long[] v1 =
        CostModels.decode(new CborReader(MemorySegment.ofArray(parsed.costModelsCbor())))
            .forLanguage(CostModels.PLUTUS_V1)
            .orElseThrow();
    assertEquals(values.size(), v1.length);
    for (int i = 0; i < v1.length; i++) {
      assertEquals(values.get(i).longValue(), v1[i], "param " + names.get(i));
    }
  }

  /**
   * The legacy length with the new spellings also parses: the six renamed builtins are looked up
   * by either spelling, so a file mixing eras is still read positionally.
   */
  @Test
  void namedPlutusV1AtLegacyLengthAcceptsCanonicalSpellings() throws Exception {
    String alonzoJson = LiveGenesisFiles.text("alonzo-genesis.json");
    var fromArray = GenesisParamInputs.alonzoParams(alonzoJson);
    long[] expected =
        CostModels.decode(new CborReader(MemorySegment.ofArray(fromArray.costModelsCbor())))
            .forLanguage(CostModels.PLUTUS_V1)
            .orElseThrow();
    List<String> names =
        com.zw3rk.bean.plutus.uplc.CostModelParamOrder.names(
                com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage.PLUTUS_V1)
            .subList(0, expected.length);
    StringBuilder obj = new StringBuilder("{");
    for (int i = 0; i < names.size(); i++) {
      if (i > 0) {
        obj.append(", ");
      }
      obj.append('"').append(names.get(i)).append("\": ").append(expected[i]);
    }
    obj.append('}');
    var fromObject = GenesisParamInputs.alonzoParams(swapBaseV1(alonzoJson, obj.toString()));
    assertArrayEquals(fromArray.costModelsCbor(), fromObject.costModelsCbor());
  }

  /**
   * Negative controls: a named map at any other length (a 175-entry PlutusV1 is a corrupt file,
   * not a new shape) and a map missing one parameter are still refused — the count stays exact.
   */
  @Test
  void namedPlutusV1AtUnknownLengthOrMissingKeyIsRefused() throws Exception {
    String alonzoJson = LiveGenesisFiles.text("alonzo-genesis.json");
    List<Number> values = extraConfigV1(alonzoJson);
    List<String> names =
        com.zw3rk.bean.plutus.uplc.CostModelParamOrder.names(
            com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage.PLUTUS_V1);
    // The fixture is the deployed 332-name vector; the enum has grown past it (plutus 1.73).
    names = names.subList(0, values.size());
    // 175 entries: neither the legacy 166, the deployed 332 nor the current enum length (351).
    StringBuilder wrong = new StringBuilder("{");
    for (int i = 0; i < 175; i++) {
      if (i > 0) {
        wrong.append(", ");
      }
      wrong.append('"').append(names.get(i)).append("\": ").append(values.get(i));
    }
    wrong.append('}');
    String wrongJson = swapBaseV1(alonzoJson, wrong.toString());
    org.junit.jupiter.api.Assertions.assertThrows(
        IllegalArgumentException.class, () -> GenesisParamInputs.alonzoParams(wrongJson));
    // Full length but one parameter doubled and another missing: 331 distinct keys, refused.
    StringBuilder missing = new StringBuilder("{");
    for (int i = 0; i < names.size(); i++) {
      if (i > 0) {
        missing.append(", ");
      }
      String key = i == 7 ? names.get(6) : names.get(i);
      missing.append('"').append(key).append("\": ").append(values.get(i));
    }
    missing.append('}');
    String missingJson = swapBaseV1(alonzoJson, missing.toString());
    org.junit.jupiter.api.Assertions.assertThrows(
        IllegalArgumentException.class, () -> GenesisParamInputs.alonzoParams(missingJson));
  }

  /** The fixture's {@code extraConfig.costModels.PlutusV1} flat values (the v8-length vector). */
  private static List<Number> extraConfigV1(String alonzoJson) {
    Map<?, ?> alonzo = (Map<?, ?>) DiagnosticsJson.parse(alonzoJson);
    Map<?, ?> models = (Map<?, ?>) ((Map<?, ?>) alonzo.get("extraConfig")).get("costModels");
    List<?> raw = (List<?>) models.get("PlutusV1");
    List<Number> out = new java.util.ArrayList<>(raw.size());
    for (Object o : raw) {
      out.add((Number) o);
    }
    return out;
  }

  /** {@code alonzoJson} with its base (first) {@code "PlutusV1"} value replaced by {@code json}. */
  private static String swapBaseV1(String alonzoJson, String json) {
    int costModelsAt = alonzoJson.indexOf("\"costModels\"");
    int v1At = alonzoJson.indexOf("\"PlutusV1\"", costModelsAt);
    int arrStart = alonzoJson.indexOf('[', v1At);
    int arrEnd = alonzoJson.indexOf(']', arrStart);
    return alonzoJson.substring(0, arrStart) + json + alonzoJson.substring(arrEnd + 1);
  }
}
