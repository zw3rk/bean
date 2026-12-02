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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ConsensusHeaderProjection;
import com.zw3rk.bean.consensus.HeaderFacts;
import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosSpecPin;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.era.Era;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * A-ERA: one era identity. {@code network.protocols.era.Era} is the source of truth; every other
 * place that names an era is a projection of it, and this guard fails when one drifts, when a
 * further {@code enum Era} appears, or when production code starts to dispatch on the {@code
 * codecsImplemented} release declaration (which is {@code false} for Dijkstra although Dijkstra
 * blocks are decoded today, so a caller that trusted it would skip live Dijkstra codecs).
 */
final class Regression_a_era_single_era_identity {

  private static final Pattern ENUM_ERA = Pattern.compile("\\benum\\s+Era\\b");
  private static final Pattern CODECS_FLAG_READ = Pattern.compile("\\.codecsImplemented\\(\\)");

  /** The canonical registry plus its two JDK-only consensus projections. */
  private static final Set<String> KNOWN_ERA_ENUMS =
      Set.of(
          "network-protocols/src/main/java/com/zw3rk/bean/network/protocols/era/Era.java",
          "consensus/src/main/java/com/zw3rk/bean/consensus/HeaderFacts.java",
          "consensus/src/main/java/com/zw3rk/bean/consensus/ConsensusHeaderProjection.java");

  @Test
  void consensusProjectionsNameExactlyThePraosFamilyRegistryEras() {
    List<String> registryPraosFamily =
        Arrays.stream(Era.values()).filter(e -> e != Era.BYRON).map(Era::name).toList();

    assertEquals(
        registryPraosFamily,
        Arrays.stream(HeaderFacts.Era.values()).map(Enum::name).toList(),
        "HeaderFacts.Era must project the registry (all eras but Byron, same order)");
    assertEquals(
        registryPraosFamily,
        Arrays.stream(ConsensusHeaderProjection.Era.values()).map(Enum::name).toList(),
        "ConsensusHeaderProjection.Era must project the registry (all eras but Byron)");
  }

  @Test
  void protocolMajorTwelveIsDijkstraAndNothingAboveItHasAnEra() {
    for (int major = 9; major <= 11; major++) {
      assertEquals(Optional.of(Era.CONWAY), Era.forProtocolMajor(major), "major " + major);
    }
    assertEquals(Optional.of(Era.DIJKSTRA), Era.forProtocolMajor(12), "major 12 is not Conway");
    for (int major = 13; major <= 64; major++) {
      assertEquals(Optional.empty(), Era.forProtocolMajor(major), "major " + major);
    }
    assertEquals(Optional.empty(), Era.forProtocolMajor(-1));
    assertEquals(Optional.empty(), Era.forProtocolMajor(Integer.MAX_VALUE));
  }

  @Test
  void ledgerDijkstraRestatementMatchesTheRegistry() {
    assertEquals(Era.DIJKSTRA.displayName(), LeiosSpecPin.ERA_NAME);
    assertEquals(Era.DIJKSTRA.telescopeIndex(), LeiosSpecPin.ERA_TELESCOPE_INDEX);
    assertEquals(Era.DIJKSTRA.blockArm(), LeiosSpecPin.ERA_BLOCK_ARM);
    assertEquals(Era.DIJKSTRA.protocolMajorLow(), LeiosSpecPin.ERA_PROTOCOL_MAJOR);
    assertEquals(Era.DIJKSTRA.protocolMajorHigh(), LeiosSpecPin.ERA_PROTOCOL_MAJOR);
    for (int major = -1; major <= 64; major++) {
      assertEquals(
          Era.forProtocolMajor(major).equals(Optional.of(Era.DIJKSTRA)),
          LeiosSpecPin.authoritativeForProtocolMajor(major),
          "major " + major);
    }
    for (int arm = 0; arm <= 16; arm++) {
      assertEquals(
          Era.forBlockArm(arm).equals(Optional.of(Era.DIJKSTRA)),
          LeiosSpecPin.authoritativeForBlockArm(arm),
          "arm " + arm);
    }
  }

  /**
   * + Every vendored real block (Preview Alonzo/Babbage/Conway, magic-164 Conway and Dijkstra,
   * including the non-segregated 330-tx Dijkstra RB) resolves to the same era through every
   * projection: the block arm, the registry, the telescope index, both consensus header
   * projections, and the BlockFetch view that decides which blocks are parsed.
   */
  @Test
  void realBlocksDispatchToTheSameEraThroughEveryProjection() throws IOException {
    Map<String, Era> fixtures = new LinkedHashMap<>();
    fixtures.put("/block/preview-alonzo-block-txs.cbor", Era.ALONZO);
    fixtures.put("/block/preview-alonzo-block-update.cbor", Era.ALONZO);
    fixtures.put("/block/preview-babbage-block-invalid.cbor", Era.BABBAGE);
    fixtures.put("/block/preview-conway-block.cbor", Era.CONWAY);
    fixtures.put("/block/preview-conway-block-txs.cbor", Era.CONWAY);
    fixtures.put("/leios/blk-17246-conway.cbor", Era.CONWAY);
    fixtures.put("/leios/rb-81117-dijkstra.cbor", Era.DIJKSTRA);
    fixtures.put("/leios/rb-67555-dijkstra-nonseg-330tx.cbor", Era.DIJKSTRA);

    for (Map.Entry<String, Era> fixture : fixtures.entrySet()) {
      String name = fixture.getKey();
      Era expected = fixture.getValue();
      byte[] raw = resource(name);

      SegwitBlock block = SegwitBlock.decode(BlockView.unwrapFetchedBlock(raw));
      assertEquals(expected.blockArm(), block.blockArm(), name);
      assertEquals(Optional.of(expected), block.era(), name);
      assertEquals(
          expected.name(),
          HeaderFacts.decodeBlockArm(block.blockArm(), block.header()).era().name(),
          name);
      assertEquals(
          expected.name(),
          HeaderFacts.decodeTelescopeIndex(expected.telescopeIndex(), block.header()).era().name(),
          name);
      assertEquals(
          expected.name(),
          ConsensusHeaderProjection.decodeBlockArm(block.blockArm(), block.header()).era().name(),
          name);

      BlockView view = BlockView.decode(raw);
      assertEquals(Optional.of(expected), view.era(), name);
      assertEquals(
          expected == Era.CONWAY || expected == Era.DIJKSTRA,
          view.isParsed(),
          name + ": only Conway and Dijkstra arms are parsed on the follow path");
    }
  }

  private static byte[] resource(String path) throws IOException {
    try (InputStream in = Regression_a_era_single_era_identity.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IllegalStateException("fixture not found: " + path);
      }
      return in.readAllBytes();
    }
  }

  @Test
  void noFurtherEraEnumAppearsInProductionSources() {
    Set<String> found = new TreeSet<>();
    for (Path source : productionSources()) {
      if (ENUM_ERA.matcher(read(source)).find()) {
        found.add(relative(source));
      }
    }
    assertEquals(
        new TreeSet<>(KNOWN_ERA_ENUMS),
        found,
        "a new enum Era is a second era identity; project the registry instead (A-ERA)");
  }

  @Test
  void productionCodeDoesNotDispatchOnTheCodecsReleaseDeclaration() {
    Set<String> readers = new TreeSet<>();
    for (Path source : productionSources()) {
      if (CODECS_FLAG_READ.matcher(read(source)).find()) {
        readers.add(relative(source));
      }
    }
    assertTrue(
        readers.isEmpty(),
        "Era.codecsImplemented() is false for Dijkstra while Dijkstra blocks are decoded; a"
            + " production reader would skip live codecs. Dispatch on the wire tag instead: "
            + readers);
  }

  private static List<Path> productionSources() {
    Path root = repositoryRoot();
    try (Stream<Path> modules = Files.list(root)) {
      return modules
          .map(module -> module.resolve("src/main/java"))
          .filter(Files::isDirectory)
          .flatMap(Regression_a_era_single_era_identity::javaFiles)
          .toList();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static Stream<Path> javaFiles(Path dir) {
    try (Stream<Path> paths = Files.walk(dir)) {
      return paths.filter(p -> p.toString().endsWith(".java")).toList().stream();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static String read(Path source) {
    try {
      return Files.readString(source);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static String relative(Path source) {
    return repositoryRoot().relativize(source).toString().replace('\\', '/');
  }

  private static Path repositoryRoot() {
    Path path = Path.of(System.getProperty("user.dir")).toAbsolutePath();
    while (path != null && !Files.exists(path.resolve("settings.gradle.kts"))) {
      path = path.getParent();
    }
    if (path == null) {
      throw new IllegalStateException("cannot locate repository root");
    }
    return path;
  }
}
