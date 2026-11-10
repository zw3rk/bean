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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.plutus.uplc.CostModelParamOrder;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Boot-path loaders read a cost-model coefficient the way aeson reads an {@code Int64}: a
 * whole-valued number written {@code 5.0} or {@code 1e3} is the integer, a fraction is refused.
 * Three sites: {@link GenesisParamInputs} vector and object forms, and {@link DijkstraGenesis}
 * {@code plutusV4CostModel}. The phase-2 loader was fixed the same way by ZD219.
 */
final class Regression_boot_loaders_accept_whole_number_doubles {

  private static String alonzo() throws IOException {
    return LiveGenesisFiles.text("alonzo-genesis.json");
  }

  /** The Alonzo genesis with the first PlutusV1 vector entry rewritten to {@code first}. */
  private static String withFirstV1Entry(String first) throws IOException {
    String json = alonzo();
    int v1 = json.indexOf("\"PlutusV1\"", json.indexOf("\"costModels\""));
    int open = json.indexOf('[', v1);
    int end = open + 1;
    while (Character.isWhitespace(json.charAt(end))) {
      end++;
    }
    int numEnd = end;
    while (json.charAt(numEnd) != ',' && json.charAt(numEnd) != ']') {
      numEnd++;
    }
    return json.substring(0, end) + first + json.substring(numEnd);
  }

  private static String originalFirst() throws IOException {
    String json = alonzo();
    int open = json.indexOf('[', json.indexOf("\"PlutusV1\"", json.indexOf("\"costModels\"")));
    int end = open + 1;
    while (Character.isWhitespace(json.charAt(end))) {
      end++;
    }
    int numEnd = end;
    while (json.charAt(numEnd) != ',' && json.charAt(numEnd) != ']') {
      numEnd++;
    }
    return json.substring(end, numEnd).trim();
  }

  /** (+) vector form: {@code N.0} and {@code NeX} equal the plain integer; (-) {@code N.5}. */
  @Test
  void vectorFormAcceptsWholeNumberDoublesAndRefusesFractions() throws IOException {
    String plain = originalFirst();
    var base = GenesisParamInputs.alonzoParams(alonzo());
    assertArrayEquals(
        base.costModelsCbor(),
        GenesisParamInputs.alonzoParams(withFirstV1Entry(plain + ".0")).costModelsCbor());
    assertArrayEquals(
        base.costModelsCbor(),
        GenesisParamInputs.alonzoParams(withFirstV1Entry(plain + "e0")).costModelsCbor());
    assertThrows(
        IllegalArgumentException.class,
        () -> GenesisParamInputs.alonzoParams(withFirstV1Entry(plain + ".5")));
  }

  private static String objectForm(String firstValue) throws IOException {
    List<String> names = CostModelParamOrder.names(PlutusLanguage.PLUTUS_V1).subList(0, 166);
    StringBuilder obj = new StringBuilder("{");
    for (int i = 0; i < 166; i++) {
      String key =
          names.get(i)
              .replace("blake2b_256", "blake2b")
              .replace("verifyEd25519Signature", "verifySignature");
      obj.append(i == 0 ? "" : ", ").append('"').append(key).append("\": ");
      obj.append(i == 0 ? firstValue : "7");
    }
    obj.append('}');
    String json = alonzo();
    int open = json.indexOf('[', json.indexOf("\"PlutusV1\"", json.indexOf("\"costModels\"")));
    int close = json.indexOf(']', open);
    return json.substring(0, open) + obj + json.substring(close + 1);
  }

  /** (+/-) object form (the named Alonzo PlutusV1 map). */
  @Test
  void objectFormAcceptsWholeNumberDoublesAndRefusesFractions() throws IOException {
    var whole = GenesisParamInputs.alonzoParams(objectForm("5.0"));
    var plain = GenesisParamInputs.alonzoParams(objectForm("5"));
    assertArrayEquals(plain.costModelsCbor(), whole.costModelsCbor());
    assertThrows(
        IllegalArgumentException.class,
        () -> GenesisParamInputs.alonzoParams(objectForm("5.5")));
  }

  private static String w41WithV4Head(String first) throws IOException {
    String json;
    try (InputStream in =
        Regression_boot_loaders_accept_whole_number_doubles.class.getResourceAsStream(
            "/genesis/synthetic-dijkstra-genesis-w41.json")) {
      json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
    StringBuilder sb = new StringBuilder("[").append(first);
    for (int i = 1; i < 251; i++) {
      sb.append(", ").append(i);
    }
    sb.append(']');
    String out = json.replaceFirst("(\"plutusV4CostModel\": )\\[[^\\]]*\\]", "$1" + sb);
    assertTrue(!out.equals(json), "the fixture carries plutusV4CostModel");
    return out;
  }

  /** (+/-) Dijkstra {@code plutusV4CostModel}. */
  @Test
  void dijkstraV4CostModelAcceptsWholeNumberDoublesAndRefusesFractions() throws IOException {
    for (String ok : new String[] {"5.0", "5e0", "0.5e1"}) {
      List<Long> v4 =
          DijkstraGenesis.parse(w41WithV4Head(ok)).w41().orElseThrow().plutusV4CostModel();
      assertEquals(5L, v4.get(0), ok);
    }
    assertThrows(
        IllegalArgumentException.class, () -> DijkstraGenesis.parse(w41WithV4Head("5.5")));
  }
}
