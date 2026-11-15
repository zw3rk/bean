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
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.diagnostics.Phase2Diagnostics.CostVector;
import com.zw3rk.bean.diagnostics.Phase2Diagnostics.DataArguments;
import com.zw3rk.bean.diagnostics.Phase2Diagnostics.Language;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ScriptDataBuilderBridge;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.OptionalInt;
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
        () -> Phase2Diagnostics.evaluateV3(new byte[] {1}, new byte[] {2}, v1, 11));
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
  void incompleteInputStateIsReportedAsUnjudged() {
    byte[] target = transaction(transactionBody(fill(32, 77)));
    String report = Phase2Diagnostics.evaluateTransaction(target, List.of(), "preview", 0, 9);
    assertTrue(report.contains("NOT JUDGED"), report);
    assertFalse(report.contains("bean valid="), report);
  }

  @Test
  void completeInputStateRetainsScriptlessMatch() {
    byte[] producerBody = transactionBody(fill(32, 1));
    byte[] targetBody = transactionBody(transactionId(producerBody));
    String report =
        Phase2Diagnostics.evaluateTransaction(
            transaction(targetBody), List.of(transaction(producerBody)), "preview", 0, 9);
    assertTrue(report.contains("MATCH"), report);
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

    var legacyDefault = new Phase2Diagnostics.RcaRequest(dir, new byte[32], 0, 4, 1024, 100, null);
    assertEquals(null, legacyDefault.network());

    assertThrows(
        IllegalArgumentException.class,
        () -> new Phase2Diagnostics.RcaRequest(dir, new byte[31], 0, 4, 1024, 100, "preprod"));
    assertThrows(
        IllegalArgumentException.class,
        () -> new Phase2Diagnostics.RcaRequest(dir, new byte[32], 5, 4, 1024, 100, "preprod"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new Phase2Diagnostics.RcaRequest(
                dir, new byte[32], 0, 4, 1024, 100, "preprod", OptionalInt.of(-1)));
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

  @Test
  void immutableRcaFindsTargetAndProducerWithOneSharedTransactionBudget(@TempDir Path dir)
      throws Exception {
    byte[] producerBody = transactionBodyWithOutputs(fill(32, 1), 2);
    byte[] producerId = transactionId(producerBody);
    byte[] targetBody = transactionBody(producerId);
    byte[] targetId = transactionId(targetBody);
    Files.write(dir.resolve("00000.chunk"), conwayBlock(producerBody, targetBody));

    var roomy =
        new Phase2Diagnostics.RcaRequest(
            dir, targetId, 0, 0, 1024 * 1024, 10, "preview", OptionalInt.of(42));
    var report =
        Phase2Diagnostics.analyzeImmutable(
            roomy, new java.io.PrintStream(new java.io.ByteArrayOutputStream()));
    assertTrue(report.found());
    assertTrue(report.complete());
    assertEquals(1, report.producerTransactionsFound());
    assertEquals(2, report.producerOutputsResolved());
    assertEquals(42, report.protocolMajor());
    assertTrue(report.analysis().contains("protocolMajor=42"));
    assertTrue(report.analysis().contains("-- resolved inputs (sorted TxIn order) --"));
    assertTrue(report.transactionsScanned() <= roomy.maxTransactions());
    assertArrayEquals(transaction(producerBody), report.artifacts().producers().getFirst().bytes());
    assertArrayEquals(transaction(targetBody), report.artifacts().targetTransaction());
    assertEquals(report.analysis(), report.artifacts().analysis());
    byte[] exposedTarget = report.artifacts().targetTransaction();
    exposedTarget[0] ^= 1;
    assertArrayEquals(transaction(targetBody), report.artifacts().targetTransaction());

    var exhausted =
        new Phase2Diagnostics.RcaRequest(dir, targetId, 0, 0, 1024 * 1024, 2, "preview");
    assertThrows(
        IllegalArgumentException.class,
        () ->
            Phase2Diagnostics.analyzeImmutable(
                exhausted, new java.io.PrintStream(new java.io.ByteArrayOutputStream())));
  }

  @Test
  void conwayRcaExcludesTargetsFromEarlierShelleyFamilyArms(@TempDir Path dir) throws Exception {
    byte[] producerBody = transactionBody(fill(32, 1));
    byte[] producerId = transactionId(producerBody);
    byte[] targetBody = transactionBody(producerId);
    byte[] targetId = transactionId(targetBody);
    Files.write(dir.resolve("00000.chunk"), shelleyFamilyBlock(6, producerBody, targetBody));
    var request =
        new Phase2Diagnostics.RcaRequest(
            dir, targetId, 0, 0, 1024 * 1024, 10, "preview", OptionalInt.of(42));

    var allEra =
        Phase2Diagnostics.analyzeImmutable(
            request, new java.io.PrintStream(new java.io.ByteArrayOutputStream()));
    var conwayOnly =
        Phase2Diagnostics.analyzeImmutableConway(
            request, new java.io.PrintStream(new java.io.ByteArrayOutputStream()));

    assertTrue(allEra.found());
    assertFalse(conwayOnly.found());

    Path mixedEras = Files.createDirectory(dir.resolve("mixed-eras"));
    Files.write(mixedEras.resolve("00000.chunk"), shelleyFamilyBlock(6, producerBody));
    Files.write(mixedEras.resolve("00001.chunk"), shelleyFamilyBlock(7, targetBody));
    var mixedRequest =
        new Phase2Diagnostics.RcaRequest(
            mixedEras, targetId, 0, 1, 1024 * 1024, 10, "preview", OptionalInt.of(42));

    var conwayTargetWithEarlierProducer =
        Phase2Diagnostics.analyzeImmutableConway(
            mixedRequest, new java.io.PrintStream(new java.io.ByteArrayOutputStream()));

    assertTrue(conwayTargetWithEarlierProducer.complete());
    assertEquals(1, conwayTargetWithEarlierProducer.producerTransactionsFound());
  }

  @Test
  void immutableRcaRetainsNamedWitnessAndReferenceScripts(@TempDir Path dir) throws Exception {
    byte[] referenceFlat = new byte[] {1, 2, 3};
    byte[] witnessFlat = new byte[] {4, 5, 6};
    byte[] producerBody = transactionBody(fill(32, 1), referenceFlat);
    byte[] producerId = transactionId(producerBody);
    byte[] targetBody = transactionBody(producerId);
    byte[] targetId = transactionId(targetBody);
    byte[] targetWitness =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(6)
            .writeArrayHeader(1)
            .writeBytes(witnessFlat)
            .toByteArray();
    Files.write(
        dir.resolve("00000.chunk"),
        conwayBlock(
            new byte[][] {producerBody, targetBody},
            new byte[][] {new CborWriter().writeMapHeader(0).toByteArray(), targetWitness}));

    var report =
        Phase2Diagnostics.analyzeImmutable(
            new Phase2Diagnostics.RcaRequest(
                dir, targetId, 0, 0, 1024 * 1024, 10, "preview", OptionalInt.of(42)),
            new java.io.PrintStream(new java.io.ByteArrayOutputStream()));

    String witnessHash =
        HexFormat.of()
            .formatHex(
                new com.zw3rk.bean.ledger.conway.WitnessSet.PlutusScript(
                        com.zw3rk.bean.ledger.conway.WitnessSet.PlutusScript.Language.V2,
                        witnessFlat)
                    .scriptHash());
    String referenceHash =
        HexFormat.of()
            .formatHex(
                new com.zw3rk.bean.ledger.conway.WitnessSet.PlutusScript(
                        com.zw3rk.bean.ledger.conway.WitnessSet.PlutusScript.Language.V2,
                        referenceFlat)
                    .scriptHash());
    assertTrue(report.complete());
    assertTrue(
        report.artifacts().scripts().stream()
            .anyMatch(
                script ->
                    script.name().equals("witscript-" + witnessHash + ".flat")
                        && Arrays.equals(witnessFlat, script.bytes())));
    assertTrue(
        report.artifacts().scripts().stream()
            .anyMatch(
                script ->
                    script.name().equals("refscript-" + referenceHash + ".flat")
                        && Arrays.equals(referenceFlat, script.bytes())));
    String expectedLegacyAnalysis =
        """
        txid=%s
        is_valid=true
        protocolMajor=42
        v1Scripts=0 v2Scripts=1 v3Scripts=0
        datums(plutusDatums.size=0):

        -- resolved inputs (sorted TxIn order) --
          in=%s#0 resolved=true coin=1000000 payCred=key:%s assets=present datum=none refScript=true

        -- reference inputs --

        -- mint policies (sorted, the Mint RdmrPtr order) --

        -- redeemers --

        -- witness scripts (all langs, peeled flat) --
          lang=V2 hash=%s flat=040506

        -- reference scripts on resolved inputs/refInputs (peeled flat) --
          in=%s#0 lang=V2 hash=%s flat=010203

        -- producer txids (for ctxdump producers mode) --
        %s
        """
            .formatted(
                HexFormat.of().formatHex(targetId),
                HexFormat.of().formatHex(producerId),
                "0".repeat(56),
                witnessHash,
                HexFormat.of().formatHex(producerId),
                referenceHash,
                HexFormat.of().formatHex(producerId));
    assertEquals(expectedLegacyAnalysis, report.artifacts().analysis());
    assertEquals(expectedLegacyAnalysis, report.analysis());
  }

  @Test
  void immutableRcaDoesNotEmitCollateralReferenceScriptArtifacts(@TempDir Path dir)
      throws Exception {
    byte[] collateralFlat = new byte[] {7, 8, 9};
    byte[] regularProducerBody = transactionBody(fill(32, 1));
    byte[] collateralProducerBody = transactionBody(fill(32, 2), collateralFlat);
    byte[] regularProducerId = transactionId(regularProducerBody);
    byte[] collateralProducerId = transactionId(collateralProducerBody);
    byte[] targetBody = transactionBodyWithCollateral(regularProducerId, collateralProducerId);
    byte[] targetId = transactionId(targetBody);
    Files.write(
        dir.resolve("00000.chunk"),
        conwayBlock(regularProducerBody, collateralProducerBody, targetBody));

    var report =
        Phase2Diagnostics.analyzeImmutable(
            new Phase2Diagnostics.RcaRequest(
                dir, targetId, 0, 0, 1024 * 1024, 20, null, OptionalInt.of(42)),
            new java.io.PrintStream(new java.io.ByteArrayOutputStream()));

    String collateralHash =
        HexFormat.of()
            .formatHex(
                new com.zw3rk.bean.ledger.conway.WitnessSet.PlutusScript(
                        com.zw3rk.bean.ledger.conway.WitnessSet.PlutusScript.Language.V2,
                        collateralFlat)
                    .scriptHash());
    assertTrue(report.complete());
    assertEquals(2, report.producerTransactionsFound());
    assertFalse(
        report.artifacts().scripts().stream()
            .anyMatch(script -> script.name().equals("refscript-" + collateralHash + ".flat")));
    assertTrue(report.analysis().contains(HexFormat.of().formatHex(collateralProducerId)));
    assertFalse(report.analysis().contains("hash=" + collateralHash + " flat=070809"));
  }

  @Test
  void rcaArtifactsDeeplyOwnTransactionsAndNamedScripts() {
    byte[] transactionBody = transactionBody(fill(32, 1));
    byte[] transaction = transaction(transactionBody);
    byte[] expectedTransaction = transaction.clone();
    byte[] script = new byte[] {3, 4};
    var producer =
        new Phase2Diagnostics.TransactionArtifact(
            HexFormat.of().formatHex(Blake2b.hash256(transactionBody)), transaction);
    var named = new Phase2Diagnostics.NamedArtifact("witscript-deadbeef.flat", script);
    var artifacts =
        new Phase2Diagnostics.RcaArtifacts(new byte[] {5, 6}, List.of(producer), List.of(named));
    transaction[0] = 9;
    script[0] = 9;
    artifacts.producers().getFirst().bytes()[0] = 9;
    artifacts.scripts().getFirst().bytes()[0] = 9;

    assertArrayEquals(expectedTransaction, artifacts.producers().getFirst().bytes());
    assertArrayEquals(new byte[] {3, 4}, artifacts.scripts().getFirst().bytes());
    assertThrows(
        IllegalArgumentException.class,
        () -> new Phase2Diagnostics.NamedArtifact("../escape", new byte[] {1}));
  }

  @Test
  void transactionArtifactsBindIdsToTheExactEraNeutralBodyBytes() {
    byte[] preConwayBody =
        new CborWriter().writeMapHeader(1).writeUInt(6).writeMapHeader(0).toByteArray();
    byte[] assembled = transaction(preConwayBody);
    byte[] expectedId = Blake2b.hash256(preConwayBody);
    String expectedHex = HexFormat.of().formatHex(expectedId);
    byte[] wrongId = expectedId.clone();
    wrongId[0] ^= 1;

    assertDoesNotThrow(
        () -> new Phase2Diagnostics.TransactionArtifact(expectedHex, assembled),
        "key 6 is valid before Conway, so artifact identity must not use the strict Conway"
            + " decoder");
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new Phase2Diagnostics.TransactionArtifact(
                HexFormat.of().formatHex(wrongId), assembled));
  }

  @Test
  void rcaArtifactsRequireUniqueProducerIdsAndFilenames() {
    byte[] body = transactionBody(fill(32, 1));
    byte[] assembled = transaction(body);
    String id = HexFormat.of().formatHex(Blake2b.hash256(body));
    var producer = new Phase2Diagnostics.TransactionArtifact(id, assembled);
    var script = new Phase2Diagnostics.NamedArtifact("witscript-deadbeef.flat", new byte[] {1});

    assertThrows(
        IllegalArgumentException.class,
        () ->
            new Phase2Diagnostics.RcaArtifacts(
                new byte[0], List.of(producer, producer), List.of(), "analysis"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new Phase2Diagnostics.RcaArtifacts(
                new byte[0], List.of(), List.of(script, script), "analysis"));
  }

  @Test
  void rcaReportValidatesMissingIdsAndRepresentableArtifactConsistency() {
    byte[] targetBody = transactionBody(fill(32, 7));
    byte[] targetTransaction = transaction(targetBody);
    String id = HexFormat.of().formatHex(Blake2b.hash256(targetBody));
    byte[] producerBody = transactionBody(fill(32, 8));
    var producer =
        new Phase2Diagnostics.TransactionArtifact(
            HexFormat.of().formatHex(Blake2b.hash256(producerBody)), transaction(producerBody));
    var artifacts =
        new Phase2Diagnostics.RcaArtifacts(
            targetTransaction, List.of(producer), List.of(), "analysis");

    assertThrows(
        IllegalArgumentException.class,
        () ->
            new Phase2Diagnostics.RcaReport(
                true,
                false,
                0,
                0,
                9,
                id,
                1,
                0,
                List.of("not-a-txid"),
                "analysis",
                new Phase2Diagnostics.RcaArtifacts(
                    targetTransaction, List.of(), List.of(), "analysis")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new Phase2Diagnostics.RcaReport(
                true,
                true,
                0,
                0,
                9,
                id,
                1,
                0,
                List.of(id),
                "analysis",
                new Phase2Diagnostics.RcaArtifacts(
                    targetTransaction, List.of(), List.of(), "analysis")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new Phase2Diagnostics.RcaReport(
                true, true, 0, 0, 9, id, 1, 0, List.of(), "analysis", artifacts));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new Phase2Diagnostics.RcaReport(
                false,
                false,
                -1,
                -1,
                -1,
                id,
                0,
                1,
                List.of(),
                "analysis",
                new Phase2Diagnostics.RcaArtifacts(new byte[0], List.of(), List.of(), "analysis")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new Phase2Diagnostics.RcaReport(
                true,
                false,
                0,
                0,
                9,
                id,
                1,
                0,
                java.util.Collections.nCopies(1_000_001, id),
                "analysis"));
  }

  @Test
  void rcaReportBindsNonemptyTargetArtifactsButKeepsCompatibilityReports() {
    byte[] body = transactionBody(fill(32, 7));
    byte[] targetTransaction = transaction(body);
    byte[] targetId = Blake2b.hash256(body);
    String targetHex = HexFormat.of().formatHex(targetId);
    byte[] wrongId = targetId.clone();
    wrongId[0] ^= 1;
    var artifacts =
        new Phase2Diagnostics.RcaArtifacts(targetTransaction, List.of(), List.of(), "analysis");

    assertThrows(
        IllegalArgumentException.class,
        () ->
            new Phase2Diagnostics.RcaReport(
                true,
                false,
                0,
                0,
                9,
                HexFormat.of().formatHex(wrongId),
                1,
                0,
                List.of(),
                "analysis",
                artifacts));
    assertDoesNotThrow(
        () ->
            new Phase2Diagnostics.RcaReport(
                true, false, 0, 0, 9, targetHex, 1, 0, List.of(), "analysis", artifacts));
    assertDoesNotThrow(
        () ->
            new Phase2Diagnostics.RcaReport(
                true, false, 0, 0, 9, targetHex, 0, 0, List.of(), "analysis"),
        "the source-compatible report constructor intentionally carries no target bytes");
  }

  @Test
  void captureAndRcaReportsEnforceTheirPublicSetInvariants() {
    byte[] firstBody = transactionBody(fill(32, 1));
    byte[] secondBody = transactionBody(fill(32, 2));
    String firstId = HexFormat.of().formatHex(Blake2b.hash256(firstBody));
    String secondId = HexFormat.of().formatHex(Blake2b.hash256(secondBody));
    var first = new Phase2Diagnostics.TransactionArtifact(firstId, transaction(firstBody));
    var second = new Phase2Diagnostics.TransactionArtifact(secondId, transaction(secondBody));

    assertThrows(
        IllegalArgumentException.class,
        () -> new Phase2Diagnostics.CaptureReport(2, List.of(first, first), List.of()));
    assertThrows(
        IllegalArgumentException.class,
        () -> new Phase2Diagnostics.CaptureReport(0, List.of(), List.of(firstId, firstId)));
    assertThrows(
        IllegalArgumentException.class,
        () -> new Phase2Diagnostics.CaptureReport(1, List.of(first), List.of(firstId)));
    assertThrows(
        IllegalArgumentException.class,
        () -> new Phase2Diagnostics.CaptureReport(1, List.of(first, second), List.of()));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new Phase2Diagnostics.CaptureReport(
                1, List.of(first), java.util.Collections.nCopies(1_000_000, secondId)));

    var retainedProducerArtifacts =
        new Phase2Diagnostics.RcaArtifacts(new byte[0], List.of(first), List.of(), "analysis");
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new Phase2Diagnostics.RcaReport(
                true, false, 0, 0, 9, secondId, 1, 0, List.of(secondId, secondId), "analysis"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new Phase2Diagnostics.RcaReport(
                true,
                false,
                0,
                0,
                9,
                secondId,
                1,
                1,
                List.of(firstId),
                "analysis",
                retainedProducerArtifacts));
  }

  @Test
  void rcaReportsBindProducerCountsForEmptyTargetArtifactsAndBoundCombinedCardinality() {
    byte[] producerBody = transactionBody(fill(32, 1));
    String producerId = HexFormat.of().formatHex(Blake2b.hash256(producerBody));
    var producer = new Phase2Diagnostics.TransactionArtifact(producerId, transaction(producerBody));
    var retainedProducerArtifacts =
        new Phase2Diagnostics.RcaArtifacts(new byte[0], List.of(producer), List.of(), "analysis");

    assertThrows(
        IllegalArgumentException.class,
        () ->
            new Phase2Diagnostics.RcaReport(
                true,
                false,
                0,
                0,
                9,
                producerId,
                1,
                0,
                List.of(),
                "analysis",
                retainedProducerArtifacts));

    List<String> unmaterializedBoundary =
        new java.util.AbstractList<String>() {
          @Override
          public String get(int index) {
            throw new AssertionError("combined cardinality must be rejected before list traversal");
          }

          @Override
          public int size() {
            return 1_000_000;
          }
        };
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new Phase2Diagnostics.RcaReport(
                true,
                false,
                0,
                0,
                9,
                producerId,
                1,
                1,
                unmaterializedBoundary,
                "analysis",
                retainedProducerArtifacts));
  }

  @Test
  void rcaReportProducerCountCannotExceedTransactionsScanned() {
    String id = HexFormat.of().formatHex(fill(32, 7));

    assertThrows(
        IllegalArgumentException.class,
        () ->
            new Phase2Diagnostics.RcaReport(true, false, 0, 0, 9, id, 0, 1, List.of(), "analysis"));
    assertDoesNotThrow(
        () ->
            new Phase2Diagnostics.RcaReport(true, false, 0, 0, 9, id, 0, 0, List.of(), "analysis"));
  }

  @Test
  void captureRequestRejectsDuplicatesAndCapsRequestedIdCardinality(@TempDir Path dir) {
    byte[] id = fill(32, 7);
    assertThrows(
        IllegalArgumentException.class,
        () -> new Phase2Diagnostics.CaptureRequest(dir, List.of(id, id.clone()), 0, 0, 1024, 10));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new Phase2Diagnostics.CaptureRequest(
                dir, java.util.Collections.nCopies(1_000_001, id), 0, 0, 1024, 10));
  }

  @Test
  void captureTransactionsIsOrderedBoundedAndDefensivelyOwned(@TempDir Path dir) throws Exception {
    byte[] firstBody = transactionBody(fill(32, 1));
    byte[] secondBody = transactionBody(fill(32, 2));
    byte[] firstId = transactionId(firstBody);
    byte[] secondId = transactionId(secondBody);
    String secondHex = HexFormat.of().formatHex(secondId);
    Files.write(dir.resolve("00000.chunk"), conwayBlock(firstBody, secondBody));
    var request =
        new Phase2Diagnostics.CaptureRequest(dir, List.of(secondId, firstId), 0, 0, 1024 * 1024, 2);
    secondId[0] ^= 1;
    assertEquals(secondHex, HexFormat.of().formatHex(request.transactionIds().getFirst()));
    request.transactionIds().getFirst()[0] ^= 1;

    Phase2Diagnostics.CaptureReport report =
        Phase2Diagnostics.captureTransactions(
            request, new java.io.PrintStream(new java.io.ByteArrayOutputStream()));
    assertEquals(2, report.transactionsScanned());
    assertEquals(secondHex, report.captured().getFirst().transactionId());
    assertEquals(HexFormat.of().formatHex(firstId), report.captured().get(1).transactionId());
    assertTrue(report.missingTransactionIds().isEmpty());
    byte[] exposed = report.captured().getFirst().bytes();
    exposed[0] ^= 1;
    assertArrayEquals(transaction(secondBody), report.captured().getFirst().bytes());

    Phase2Diagnostics.CaptureReport scanOrdered =
        Phase2Diagnostics.captureTransactionsInScanOrder(
            request, new java.io.PrintStream(new java.io.ByteArrayOutputStream()));
    assertEquals(
        List.of(HexFormat.of().formatHex(firstId), secondHex),
        scanOrdered.captured().stream()
            .map(Phase2Diagnostics.TransactionArtifact::transactionId)
            .toList());

    var exhausted =
        new Phase2Diagnostics.CaptureRequest(dir, List.of(secondId), 0, 0, 1024 * 1024, 1);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            Phase2Diagnostics.captureTransactions(
                exhausted, new java.io.PrintStream(new java.io.ByteArrayOutputStream())));
  }

  @Test
  void immutableRcaCapsTheNumericChunkRangeWithoutListingTheDirectory(@TempDir Path dir) {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new Phase2Diagnostics.RcaRequest(
                dir, new byte[32], 0, 1_000_000, 1024, 100, "preview"));
  }

  @Test
  void immutableRcaRejectsSymbolicLinkChunks(@TempDir Path dir) throws Exception {
    Path target = Files.write(dir.resolve("target"), new byte[] {(byte) 0x80});
    Files.createSymbolicLink(dir.resolve("00000.chunk"), target);
    var request = new Phase2Diagnostics.RcaRequest(dir, new byte[32], 0, 0, 1024, 100, "preview");

    assertThrows(
        IllegalArgumentException.class,
        () ->
            Phase2Diagnostics.analyzeImmutable(
                request, new java.io.PrintStream(new java.io.ByteArrayOutputStream())));
  }

  private static byte[] transactionBody(byte[] inputTxId) {
    return transactionBody(inputTxId, null);
  }

  private static byte[] transactionBody(byte[] inputTxId, byte[] referenceScript) {
    CborWriter output =
        new CborWriter()
            .writeMapHeader(referenceScript == null ? 2 : 3)
            .writeUInt(0)
            .writeBytes(enterpriseAddress(0))
            .writeUInt(1)
            .writeUInt(1_000_000);
    if (referenceScript != null) {
      output
          .writeUInt(3)
          .writeCborInCbor(
              new CborWriter()
                  .writeArrayHeader(2)
                  .writeUInt(2)
                  .writeBytes(referenceScript)
                  .toByteArray());
    }
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(inputTxId)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeEncoded(output.toByteArray())
        .writeUInt(2)
        .writeUInt(170_000)
        .toByteArray();
  }

  private static byte[] transactionBodyWithOutputs(byte[] inputTxId, int outputCount) {
    CborWriter body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inputTxId)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(outputCount);
    for (int outputIndex = 0; outputIndex < outputCount; outputIndex++) {
      body.writeMapHeader(2)
          .writeUInt(0)
          .writeBytes(enterpriseAddress(outputIndex))
          .writeUInt(1)
          .writeUInt(1);
    }
    return body.writeUInt(2).writeUInt(170_000).toByteArray();
  }

  private static byte[] transactionBodyWithCollateral(
      byte[] inputTxId, byte[] collateralInputTxId) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(inputTxId)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(enterpriseAddress(0))
        .writeUInt(1)
        .writeUInt(1_000_000)
        .writeUInt(2)
        .writeUInt(170_000)
        .writeUInt(13)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(collateralInputTxId)
        .writeUInt(0)
        .toByteArray();
  }

  private static byte[] transactionId(byte[] body) {
    byte[] emptyWitness = new CborWriter().writeMapHeader(0).toByteArray();
    var decoded =
        ConwayBlockBody.decode(
            List.of(
                new CborWriter().writeArrayHeader(1).writeEncoded(body).toByteArray(),
                new CborWriter().writeArrayHeader(1).writeEncoded(emptyWitness).toByteArray(),
                new CborWriter().writeMapHeader(0).toByteArray(),
                new CborWriter().writeArrayHeader(0).toByteArray()));
    return decoded.transactions().getFirst().tx().txId();
  }

  private static byte[] transaction(byte[] body) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeMapHeader(0)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] conwayBlock(byte[]... bodies) throws Exception {
    byte[][] witnesses = new byte[bodies.length][];
    byte[] emptyWitness = new CborWriter().writeMapHeader(0).toByteArray();
    Arrays.fill(witnesses, emptyWitness);
    return conwayBlock(bodies, witnesses);
  }

  private static byte[] conwayBlock(byte[][] bodies, byte[][] witnesses) throws Exception {
    return shelleyFamilyBlock(7, bodies, witnesses);
  }

  private static byte[] shelleyFamilyBlock(int eraTag, byte[]... bodies) throws Exception {
    byte[][] witnesses = new byte[bodies.length][];
    byte[] emptyWitness = new CborWriter().writeMapHeader(0).toByteArray();
    Arrays.fill(witnesses, emptyWitness);
    return shelleyFamilyBlock(eraTag, bodies, witnesses);
  }

  private static byte[] shelleyFamilyBlock(int eraTag, byte[][] bodies, byte[][] witnesses)
      throws Exception {
    if (bodies.length != witnesses.length) {
      throw new IllegalArgumentException("body and witness counts differ");
    }
    BlockView fixture = BlockView.decode(Files.readAllBytes(blockFixture()));
    CborWriter bodySegment = new CborWriter().writeArrayHeader(bodies.length);
    CborWriter witnessSegment = new CborWriter().writeArrayHeader(bodies.length);
    for (int index = 0; index < bodies.length; index++) {
      bodySegment.writeEncoded(bodies[index]);
      witnessSegment.writeEncoded(witnesses[index]);
    }
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(eraTag)
        .writeArrayHeader(5)
        .writeEncoded(fixture.headerCbor())
        .writeEncoded(bodySegment.toByteArray())
        .writeEncoded(witnessSegment.toByteArray())
        .writeMapHeader(0)
        .writeArrayHeader(0)
        .toByteArray();
  }

  private static Path blockFixture() {
    Path root = Path.of("node-app/src/test/resources/block/preview-conway-block-txs.cbor");
    return Files.isRegularFile(root)
        ? root
        : Path.of("../node-app/src/test/resources/block/preview-conway-block-txs.cbor");
  }

  /**
   * A 29-byte testnet enterprise key address (header {@code 0x60}) whose key hash is {@code value}
   * repeated: an output address the Conway decoder can read (HC2 refuses one upstream cannot).
   */
  private static byte[] enterpriseAddress(int value) {
    byte[] address = fill(29, value);
    address[0] = 0x60;
    return address;
  }

  private static byte[] fill(int size, int value) {
    byte[] result = new byte[size];
    Arrays.fill(result, (byte) value);
    return result;
  }
}
