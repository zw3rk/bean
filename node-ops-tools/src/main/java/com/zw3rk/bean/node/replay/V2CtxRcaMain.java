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
package com.zw3rk.bean.node.replay;

import com.zw3rk.bean.diagnostics.Phase2Diagnostics;
import com.zw3rk.bean.diagnostics.Phase2Diagnostics.CostVector;
import com.zw3rk.bean.diagnostics.Phase2Diagnostics.DataArguments;
import com.zw3rk.bean.diagnostics.Phase2Diagnostics.Language;
import com.zw3rk.bean.diagnostics.Phase2Diagnostics.Semantics;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.OptionalInt;
import java.util.Set;

/**
 * Diagnostic single-transaction phase-2 RCA harness.
 *
 * <p>The operator-facing modes and artifacts remain here; bounded immutable-store scanning,
 * transaction decoding, ScriptContext construction, and evaluation are supplied by {@link
 * Phase2Diagnostics}.
 */
public final class V2CtxRcaMain {

  private static final HexFormat HEX = HexFormat.of();
  private static final long MAX_CHUNK_BYTES = 1024L * 1024L * 1024L;
  private static final long MAX_TRANSACTIONS = 1_000_000_000L;
  private static final int MAX_CHUNKS_PER_REQUEST = 100_000;
  private static final int MAX_CHUNK_INDEX = 10_000_000;
  private static final PrintStream QUIET =
      new PrintStream(OutputStream.nullOutputStream(), true, StandardCharsets.UTF_8);

  private V2CtxRcaMain() {}

  public static void main(String[] args) throws IOException {
    if (args.length >= 1 && args[0].equals("dumpEpochVec")) {
      dumpEpochVector(args);
      return;
    }
    if (args.length >= 1 && args[0].equals("probeTx")) {
      probeTxMode(args);
      return;
    }
    if (args.length >= 1 && args[0].equals("lean")) {
      leanMode(args);
      return;
    }
    if (args.length >= 1 && args[0].equals("evalTx")) {
      evalTxMode(args);
      return;
    }
    if (args.length >= 1 && args[0].equals("wrapV2mint")) {
      byte[] txInfo = readHexFile(args[1]);
      byte[] policy = HEX.parseHex(args[2].trim());
      byte[] context = Phase2Diagnostics.mintingContextV1V2(txInfo, policy);
      writeHexArtifact(Path.of(args[3]), context);
      System.out.println("wrapped V2 MINT ctx → " + args[3]);
      return;
    }
    if (args.length >= 1 && args[0].equals("evalV3")) {
      System.out.println(Phase2Diagnostics.evaluateV3(readHexFile(args[1]), readHexFile(args[2])));
      return;
    }
    if (args.length >= 1 && args[0].equals("evalV3d")) {
      System.out.println(
          Phase2Diagnostics.evaluateV3(
              readHexFile(args[1]),
              readHexFile(args[2]),
              CostVector.parse(Language.PLUTUS_V3, Files.readString(Path.of(args[3])).trim())));
      return;
    }
    if (args.length >= 1 && args[0].equals("evalV2")) {
      evalV2Mode(args);
      return;
    }
    if (args.length >= 1 && args[0].equals("evalV2spend")) {
      System.out.println(
          Phase2Diagnostics.evaluateV1V2Spend(
              readHexFile(args[1]),
              HEX.parseHex(args[2].trim()),
              HEX.parseHex(args[3].trim()),
              readHexFile(args[4])));
      return;
    }
    if (args.length >= 1 && args[0].equals("evalV1V2dep")) {
      evalV1V2DeployedMode(args);
      return;
    }
    if (args.length >= 1 && args[0].equals("producers")) {
      producersMode(args);
      return;
    }
    defaultMode(args);
  }

  private static void dumpEpochVector(String[] args) {
    long slot = Long.parseLong(args[2].trim());
    var selected = Phase2Diagnostics.exactCostModels(args[1], slot);
    if (selected.isEmpty()) {
      System.err.println("no vendored cost-model table for network " + args[1]);
      System.exit(2);
      return;
    }
    Language[] languages = {Language.PLUTUS_V1, Language.PLUTUS_V2};
    for (int languageId = 0; languageId < languages.length; languageId++) {
      Language language = languages[languageId];
      var vector =
          selected.orElseThrow().vectors().stream()
              .filter(candidate -> candidate.language() == language)
              .findFirst();
      if (vector.isEmpty()) {
        System.out.println("lang" + languageId + ": (absent)");
        continue;
      }
      long[] coefficients = vector.orElseThrow().coefficients();
      StringBuilder encoded = new StringBuilder();
      for (int index = 0; index < coefficients.length; index++) {
        if (index > 0) {
          encoded.append(',');
        }
        encoded.append(coefficients[index]);
      }
      System.out.println("lang" + languageId + " len=" + coefficients.length + " vec=" + encoded);
    }
  }

  private static void defaultMode(String[] args) throws IOException {
    if (args.length < 3) {
      System.err.println("usage: V2CtxRcaMain <immutableDir> <txIdHex> <outDir> [stopChunk]");
      System.err.println("       V2CtxRcaMain producers <immutableDir> <txid,..> <outFile> [stop]");
      System.exit(2);
      return;
    }
    Path immutableDirectory = Path.of(args[0]);
    byte[] targetTransactionId = HEX.parseHex(args[1]);
    Path outputDirectory = Path.of(args[2]);
    int requestedStop = args.length > 3 ? Integer.parseInt(args[3]) : Integer.MAX_VALUE;
    System.out.printf(
        "scanning %d chunks for tx %s (stopChunk=%d)%n",
        countChunks(immutableDirectory), args[1], requestedStop);

    Phase2Diagnostics.RcaReport report =
        analyzeConway(
            immutableDirectory,
            targetTransactionId,
            0,
            scanLast(immutableDirectory, 0, requestedStop));
    if (!report.found()) {
      System.err.println("target tx not found within scanned range");
      System.exit(1);
      return;
    }
    System.out.printf(
        "FOUND target in chunk %d, arm=7, valid=%s%n",
        report.targetChunk(), validity(report.analysis()));
    writeRcaArtifacts(outputDirectory, report);
    System.out.print(report.analysis());
    System.out.println("done — dumped to " + outputDirectory);
  }

  private static void leanMode(String[] args) throws IOException {
    if (args.length < 4) {
      System.err.println("usage: V2CtxRcaMain lean <immutableDir> <txIdHex> <outDir>");
      System.exit(2);
      return;
    }
    Path immutableDirectory = Path.of(args[1]);
    byte[] targetTransactionId = HEX.parseHex(args[2]);
    Path outputDirectory = Path.of(args[3]);
    Phase2Diagnostics.RcaReport report =
        analyze(
            immutableDirectory,
            targetTransactionId,
            0,
            scanLast(immutableDirectory, 0, Integer.MAX_VALUE));
    if (!report.found()) {
      System.err.println("target tx not found");
      System.exit(1);
      return;
    }
    int producerCount =
        report.producerTransactionsFound() + report.missingProducerTransactionIds().size();
    System.out.printf(
        "FOUND target in chunk %d, valid=%s, %d producer txids%n",
        report.targetChunk(), validity(report.analysis()), producerCount);
    printResolvedOutputs(System.out, report.producerOutputsResolved());
    writeRcaArtifacts(outputDirectory, report);
    System.out.print(report.analysis());
    System.out.println("done — dumped to " + outputDirectory);
  }

  private static void probeTxMode(String[] args) throws IOException {
    Path immutableDirectory = Path.of(args[1]);
    byte[] targetTransactionId = HEX.parseHex(args[2]);
    Path outputDirectory = Path.of(args[3]);
    int firstChunk = Integer.parseInt(args[4].trim());
    int lastChunk = Integer.parseInt(args[5].trim());
    Phase2Diagnostics.RcaReport report =
        analyze(immutableDirectory, targetTransactionId, firstChunk, lastChunk);
    if (!report.found()) {
      System.out.printf(
          "target NOT found in chunks [%d,%d] (scanned %d txs)%n",
          firstChunk, lastChunk, report.transactionsScanned());
      System.exit(1);
      return;
    }
    int producerCount =
        report.producerTransactionsFound() + report.missingProducerTransactionIds().size();
    System.out.printf(
        "FOUND target in chunk %d, valid=%s, %d producers, scanned=%d txs%n",
        report.targetChunk(),
        validity(report.analysis()),
        producerCount,
        report.transactionsScanned());
    printResolvedOutputs(System.out, report.producerOutputsResolved());
    writeRcaArtifacts(outputDirectory, report);
    System.out.print(report.analysis());
    System.out.println("done — dumped to " + outputDirectory);
  }

  private static void producersMode(String[] args) throws IOException {
    Path immutableDirectory = Path.of(args[1]);
    Set<String> wanted = new LinkedHashSet<>(List.of(args[2].split(",")));
    Path outputFile = Path.of(args[3]);
    int requestedStop = args.length > 4 ? Integer.parseInt(args[4]) : Integer.MAX_VALUE;
    List<byte[]> transactionIds = wanted.stream().map(HEX::parseHex).toList();
    System.out.printf(
        "producers: scanning %d chunks for %d txids%n",
        countChunks(immutableDirectory), wanted.size());
    var request =
        new Phase2Diagnostics.CaptureRequest(
            immutableDirectory,
            transactionIds,
            0,
            scanLast(immutableDirectory, 0, requestedStop),
            MAX_CHUNK_BYTES,
            MAX_TRANSACTIONS);
    Phase2Diagnostics.CaptureReport report =
        Phase2Diagnostics.captureTransactionsInScanOrder(request, QUIET);
    StringBuilder encoded = new StringBuilder();
    for (Phase2Diagnostics.TransactionArtifact artifact : report.captured()) {
      encoded.append(HEX.formatHex(artifact.bytes())).append('\n');
    }
    Files.writeString(outputFile, encoded, StandardCharsets.UTF_8);
    System.out.printf(
        "producers: captured %d/%d → %s%n", report.captured().size(), wanted.size(), outputFile);
  }

  static void printResolvedOutputs(PrintStream out, long outputCount) {
    out.printf("resolved %d producer outputs%n", outputCount);
  }

  private static void evalTxMode(String[] args) throws IOException {
    byte[] target = readHexFile(args[1]);
    List<byte[]> producers = new ArrayList<>();
    for (String line : Files.readAllLines(Path.of(args[2]))) {
      if (!line.isBlank()) {
        producers.add(HEX.parseHex(line.trim()));
      }
    }
    System.out.print(
        Phase2Diagnostics.evaluateTransaction(
            target,
            producers,
            args[3].trim(),
            Long.parseLong(args[4].trim()),
            Integer.parseInt(args[5].trim())));
  }

  private static void evalV2Mode(String[] args) throws IOException {
    System.out.println(
        Phase2Diagnostics.evaluateV2(
            readHexFile(args[1]), HEX.parseHex(args[2].trim()), readHexFile(args[3])));
  }

  private static void evalV1V2DeployedMode(String[] args) throws IOException {
    int languageId = Integer.parseInt(args[2].trim());
    Language language =
        switch (languageId) {
          case 0 -> Language.PLUTUS_V1;
          case 1 -> Language.PLUTUS_V2;
          default -> throw new IllegalArgumentException("langId must be 0 or 1");
        };
    Semantics semantics = Semantics.valueOf(args[3].trim().toUpperCase(Locale.ROOT));
    CostVector vector = CostVector.parse(language, Files.readString(Path.of(args[4])).trim());
    byte[] context = readHexFile(args[5]);
    List<byte[]> arguments = new ArrayList<>();
    if (args.length > 6 && !args[6].isEmpty()) {
      arguments.add(HEX.parseHex(args[6].trim()));
    }
    if (args.length > 7 && !args[7].isEmpty()) {
      arguments.add(HEX.parseHex(args[7].trim()));
    }
    arguments.add(context);
    System.out.println(
        Phase2Diagnostics.evaluateV1V2(
            readHexFile(args[1]), vector, semantics, new DataArguments(arguments)));
  }

  private static Phase2Diagnostics.RcaReport analyze(
      Path immutableDirectory, byte[] targetTransactionId, int firstChunk, int lastChunk)
      throws IOException {
    return analyze(immutableDirectory, targetTransactionId, firstChunk, lastChunk, false);
  }

  private static Phase2Diagnostics.RcaReport analyzeConway(
      Path immutableDirectory, byte[] targetTransactionId, int firstChunk, int lastChunk)
      throws IOException {
    return analyze(immutableDirectory, targetTransactionId, firstChunk, lastChunk, true);
  }

  private static Phase2Diagnostics.RcaReport analyze(
      Path immutableDirectory,
      byte[] targetTransactionId,
      int firstChunk,
      int lastChunk,
      boolean conwayTargetOnly)
      throws IOException {
    String network = System.getProperty("cardano.bean.rca.network");
    String override = System.getProperty("cardano.bean.rca.pvOverride");
    OptionalInt protocolMajor =
        override == null ? OptionalInt.empty() : OptionalInt.of(Integer.parseInt(override.trim()));
    var request =
        new Phase2Diagnostics.RcaRequest(
            immutableDirectory,
            targetTransactionId,
            firstChunk,
            lastChunk,
            MAX_CHUNK_BYTES,
            MAX_TRANSACTIONS,
            network,
            protocolMajor);
    return conwayTargetOnly
        ? Phase2Diagnostics.analyzeImmutableConway(request, QUIET)
        : Phase2Diagnostics.analyzeImmutable(request, QUIET);
  }

  private static int scanLast(Path immutableDirectory, int firstChunk, int requestedStop)
      throws IOException {
    if (requestedStop < firstChunk) {
      return firstChunk;
    }
    int maximum = Math.min(requestedStop, lastNumericChunk(immutableDirectory));
    maximum = Math.min(maximum, MAX_CHUNK_INDEX);
    return Math.min(maximum, firstChunk + MAX_CHUNKS_PER_REQUEST - 1);
  }

  private static int lastNumericChunk(Path immutableDirectory) throws IOException {
    if (!Files.isDirectory(immutableDirectory)) {
      return 0;
    }
    try (var files = Files.list(immutableDirectory)) {
      return files
          .map(path -> path.getFileName().toString())
          .filter(name -> name.matches("[0-9]+\\.chunk"))
          .mapToInt(name -> Integer.parseInt(name.substring(0, name.length() - ".chunk".length())))
          .max()
          .orElse(0);
    }
  }

  private static long countChunks(Path immutableDirectory) throws IOException {
    if (!Files.isDirectory(immutableDirectory)) {
      return 0;
    }
    try (var files = Files.list(immutableDirectory)) {
      return files.filter(path -> path.getFileName().toString().endsWith(".chunk")).count();
    }
  }

  private static byte[] readHexFile(String file) throws IOException {
    return HEX.parseHex(Files.readString(Path.of(file)).trim());
  }

  static void writeHexArtifact(Path path, byte[] bytes) throws IOException {
    Files.writeString(path, HEX.formatHex(bytes) + "\n", StandardCharsets.UTF_8);
  }

  private static void writeRcaArtifacts(Path outputDirectory, Phase2Diagnostics.RcaReport report)
      throws IOException {
    Files.createDirectories(outputDirectory);
    Phase2Diagnostics.RcaArtifacts artifacts = report.artifacts();
    if (artifacts.targetTransaction().length != 0) {
      writeHexArtifact(outputDirectory.resolve("target-tx.hex"), artifacts.targetTransaction());
    }
    for (Phase2Diagnostics.NamedArtifact script : artifacts.scripts()) {
      writeHexArtifact(outputDirectory.resolve(script.name()), script.bytes());
    }
    Files.writeString(
        outputDirectory.resolve("producer-txids.txt"),
        producerIds(report) + "\n",
        StandardCharsets.UTF_8);
    Files.writeString(
        outputDirectory.resolve("v2ctx-rca-" + report.targetTransactionId() + ".txt"),
        report.analysis(),
        StandardCharsets.UTF_8);
  }

  private static String producerIds(Phase2Diagnostics.RcaReport report) {
    String marker = "-- producer txids (for ctxdump producers mode) --\n";
    int markerOffset = report.analysis().lastIndexOf(marker);
    if (markerOffset >= 0) {
      int start = markerOffset + marker.length();
      int end = report.analysis().indexOf('\n', start);
      return end < 0 ? report.analysis().substring(start) : report.analysis().substring(start, end);
    }
    List<String> ids = new ArrayList<>();
    report.artifacts().producers().stream()
        .map(Phase2Diagnostics.TransactionArtifact::transactionId)
        .forEach(ids::add);
    ids.addAll(report.missingProducerTransactionIds());
    return String.join(",", ids);
  }

  private static String validity(String analysis) {
    String prefix = "is_valid=";
    int start = analysis.indexOf(prefix);
    if (start < 0) {
      return "unknown";
    }
    int end = analysis.indexOf('\n', start);
    return analysis.substring(start + prefix.length(), end < 0 ? analysis.length() : end);
  }
}
