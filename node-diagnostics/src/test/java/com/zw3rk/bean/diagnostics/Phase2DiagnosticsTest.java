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
package com.zw3rk.bean.diagnostics;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.diagnostics.Phase2Diagnostics.CostVector;
import com.zw3rk.bean.diagnostics.Phase2Diagnostics.DataArguments;
import com.zw3rk.bean.diagnostics.Phase2Diagnostics.Language;
import com.zw3rk.bean.ledger.conway.ScriptDataBuilderBridge;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class Phase2DiagnosticsTest {

  @Test
  void costVectorParsesAndOwnsItsCoefficients() {
    CostVector vector = CostVector.parse(Language.PLUTUS_V2, "[ 1, 2,\n3 ]");

    long[] exposed = vector.coefficients();
    exposed[0] = 99;

    assertEquals(Language.PLUTUS_V2, vector.language());
    assertArrayEquals(new long[] {1, 2, 3}, vector.coefficients());
  }

  @Test
  void dataArgumentsAreDeeplyImmutable() {
    byte[] first = new byte[] {1, 2};
    List<byte[]> source = new ArrayList<>();
    source.add(first);
    DataArguments arguments = new DataArguments(source);

    first[0] = 9;
    source.clear();
    List<byte[]> exposed = arguments.values();
    exposed.getFirst()[1] = 9;

    assertEquals(1, arguments.values().size());
    assertArrayEquals(new byte[] {1, 2}, arguments.values().getFirst());
  }

  @Test
  void selectsCopiedExactVectorsByNetworkAndSlot() {
    assertTrue(Phase2Diagnostics.hasExactCostModels(" PREVIEW "));
    Phase2Diagnostics.ExactCostModels selected =
        Phase2Diagnostics.exactCostModels(" PREVIEW ", 884_789L).orElseThrow();

    assertEquals("preview", selected.network());
    assertEquals(884_789L, selected.slot());
    CostVector v2 =
        selected.vectors().stream()
            .filter(v -> v.language() == Language.PLUTUS_V2)
            .findFirst()
            .orElseThrow();
    assertEquals(175, v2.coefficients().length);
    long original = v2.coefficients()[0];
    long[] exposed = v2.coefficients();
    exposed[0] = original + 1;
    assertEquals(original, v2.coefficients()[0]);

    assertTrue(Phase2Diagnostics.exactCostModels("mainnet", 0).isEmpty());
  }

  @Test
  void mintingContextUsesTheProductionBuilder() {
    byte[] txInfo = new byte[] {(byte) 0xd8, 0x79, (byte) 0x9f, (byte) 0xff};
    byte[] policy = new byte[] {1, 2, 3};

    byte[] actual = Phase2Diagnostics.mintingContextV1V2(txInfo, policy);
    byte[] expected =
        ScriptDataBuilderBridge.scriptContextV1V2(
            txInfo, ScriptDataBuilderBridge.mintPurpose(policy));

    assertArrayEquals(expected, actual);
  }

  @Test
  void deployedEvaluatorsRejectTheWrongLanguageAtTheFacade() {
    CostVector v1 = new CostVector(Language.PLUTUS_V1, new long[] {1});
    CostVector v3 = new CostVector(Language.PLUTUS_V3, new long[] {1});

    assertThrows(
        IllegalArgumentException.class,
        () -> Phase2Diagnostics.evaluateV3(new byte[] {1}, new byte[] {2}, v1));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            Phase2Diagnostics.evaluateV1V2(
                new byte[] {1},
                v3,
                Phase2Diagnostics.Semantics.D,
                new DataArguments(List.of(new byte[] {2}))));
  }

  @Test
  void rejectsEmptyOrMalformedVectors() {
    assertThrows(
        IllegalArgumentException.class, () -> new CostVector(Language.PLUTUS_V1, new long[0]));
    assertThrows(IllegalArgumentException.class, () -> CostVector.parse(Language.PLUTUS_V1, "[]"));
    assertThrows(
        NumberFormatException.class, () -> CostVector.parse(Language.PLUTUS_V1, "1,nope,3"));
  }

  @Test
  void contextHashPrefixRemainsSixteenHexCharacters() {
    byte[] context = {1, 2, 3, 4};
    String expected = HexFormat.of().formatHex(Blake2b.hash256(context)).substring(0, 16);

    assertEquals(expected, Phase2Diagnostics.contextHashPrefix(context));
    assertEquals(16, Phase2Diagnostics.contextHashPrefix(context).length());
  }

  @Test
  void immutableRcaIsBoundedAndFailsClosedWhenTheTargetIsAbsent(@TempDir Path dir)
      throws Exception {
    var request =
        new Phase2Diagnostics.RcaRequest(dir, new byte[32], 0, 4, 1024 * 1024, 100, "preprod");
    var report =
        Phase2Diagnostics.analyzeImmutable(
            request, new java.io.PrintStream(new java.io.ByteArrayOutputStream()));

    assertFalse(report.found());
    assertFalse(report.complete());
    assertEquals(0, report.transactionsScanned());
    assertTrue(report.analysis().contains("not found"));
  }

  @Test
  void immutableRcaRequestOwnsItsTargetAndRejectsUnsafeBounds(@TempDir Path dir) {
    byte[] target = new byte[32];
    target[0] = 7;
    var request = new Phase2Diagnostics.RcaRequest(dir, target, 0, 4, 1024, 100, "preprod");
    target[0] = 0;
    assertEquals(7, request.targetTransactionId()[0]);
    byte[] exposed = request.targetTransactionId();
    exposed[0] = 0;
    assertEquals(7, request.targetTransactionId()[0]);

    assertThrows(
        IllegalArgumentException.class,
        () -> new Phase2Diagnostics.RcaRequest(dir, new byte[31], 0, 4, 1024, 100, "preprod"));
    assertThrows(
        IllegalArgumentException.class,
        () -> new Phase2Diagnostics.RcaRequest(dir, new byte[32], 5, 4, 1024, 100, "preprod"));
  }

  @Test
  void immutableRcaRejectsMalformedChunks(@TempDir Path dir) throws Exception {
    java.nio.file.Files.write(dir.resolve("00000.chunk"), new byte[] {1, 2, 3});
    var request = new Phase2Diagnostics.RcaRequest(dir, new byte[32], 0, 0, 1024, 100, "preprod");

    assertThrows(
        IllegalArgumentException.class,
        () ->
            Phase2Diagnostics.analyzeImmutable(
                request, new java.io.PrintStream(new java.io.ByteArrayOutputStream())));
  }
}
