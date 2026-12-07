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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.GenesisPParams;
import com.zw3rk.bean.node.NodeConfigFile.GenesisHashMismatchException;
import com.zw3rk.bean.node.genesis.ConwayGenesis;
import com.zw3rk.bean.node.genesis.GenesisParamInputs;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.network.protocols.era.Era;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Items 4 + 5: {@code config.json} {@code *GenesisFile} names resolve the genesis files (relative
 * to the config's directory unless absolute), and declared {@code *GenesisHash} pins fail closed.
 *
 * <p>The fixtures are the live d68984be geneses ({@link B4Rig}): a Dijkstra-born chain (shelley
 * major 12), so the full B1 build reads all four siblings. Custom names prove the config keys —
 * not the fixed sibling names — select the files.
 */
final class GenesisConfigFilesTest {

  @TempDir Path dir;

  private static final HexFormat HEX = HexFormat.of();

  private static String hash(String text) {
    return HEX.formatHex(Blake2b.hash256(text.getBytes(StandardCharsets.UTF_8)));
  }

  private Path write(String name, String text) throws Exception {
    Path file = dir.resolve(name);
    Files.writeString(file, text);
    return file;
  }

  private NodeConfigFile config(String json, Path shelleyFile) {
    Path configFile = dir.resolve("config.json");
    try {
      Files.writeString(configFile, json);
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
    return NodeConfigFile.locate(configFile, k -> null, shelleyFile);
  }

  // ---------------------------------------------------------------- Item 4: custom file names

  @Test
  void customFilenamesResolveAgainstTheConfigDir() throws Exception {
    Path shelleyFile = write("shelley-genesis.json", B4Rig.text("shelley-genesis.json"));
    write("genesis.alonzo.json", B4Rig.text("alonzo-genesis.json"));
    write("genesis.conway.json", B4Rig.text("conway-genesis.json"));
    write("genesis.dijkstra.json", B4Rig.text("dijkstra-genesis.json"));
    NodeConfigFile doc =
        config(
            "{\"AlonzoGenesisFile\": \"genesis.alonzo.json\","
                + " \"ConwayGenesisFile\": \"genesis.conway.json\","
                + " \"DijkstraGenesisFile\": \"genesis.dijkstra.json\"}",
            shelleyFile);
    assertTrue(doc.loaded());
    ShelleyGenesis shelley = ShelleyGenesis.parse(B4Rig.text("shelley-genesis.json"));
    GenesisPParams.Inputs inputs = GenesisParamInputs.readSiblings(shelleyFile, shelley, doc);
    assertEquals(44, inputs.shelley().minFeeA(), "the custom alonzo/shelley files were read");
    // The full Dijkstra state builds from the four custom-named files.
    assertEquals(GenesisPParams.WIDTH, GenesisPParams.build(inputs).size());
  }

  @Test
  void absoluteFilenamesWinOverTheConfigDir() throws Exception {
    Path shelleyFile = write("shelley-genesis.json", B4Rig.text("shelley-genesis.json"));
    Path sub = dir.resolve("sub");
    Files.createDirectories(sub);
    Path conway = sub.resolve("elsewhere.conway.json");
    Files.writeString(conway, B4Rig.text("conway-genesis.json"));
    write(ConwayGenesis.FILE_NAME, "{}");
    NodeConfigFile doc =
        config("{\"ConwayGenesisFile\": \"" + conway.toString().replace("\\", "\\\\") + "\"}",
            shelleyFile);
    assertEquals(
        conway,
        doc.resolveGenesisFile(
            NodeConfigFile.CONWAY_GENESIS_FILE, ConwayGenesis.FILE_NAME, shelleyFile));
    assertTrue(
        ConwayGenesis.readSibling(shelleyFile, doc).map(ConwayGenesis::ratifyCapable).orElse(false),
        "the absolute config path wins over the (unparsable) default sibling");
  }

  @Test
  void absentKeysKeepTheFixedSiblingNames() throws Exception {
    Path shelleyFile = write("shelley-genesis.json", B4Rig.text("shelley-genesis.json"));
    write("alonzo-genesis.json", B4Rig.text("alonzo-genesis.json"));
    write("conway-genesis.json", B4Rig.text("conway-genesis.json"));
    write("dijkstra-genesis.json", B4Rig.text("dijkstra-genesis.json"));
    NodeConfigFile doc = config("{}", shelleyFile);
    ShelleyGenesis shelley = ShelleyGenesis.parse(B4Rig.text("shelley-genesis.json"));
    GenesisPParams.Inputs inputs = GenesisParamInputs.readSiblings(shelleyFile, shelley, doc);
    assertEquals(GenesisPParams.WIDTH, GenesisPParams.build(inputs).size());
  }

  @Test
  void shelleyGenesisFileResolvesAgainstTheConfigDir() throws Exception {
    Path shelleyFile = write("genesis.shelley.json", B4Rig.text("shelley-genesis.json"));
    NodeConfigFile doc = config("{\"ShelleyGenesisFile\": \"genesis.shelley.json\"}", null);
    assertEquals(
        shelleyFile.toAbsolutePath(),
        doc.resolveGenesisFile(NodeConfigFile.SHELLEY_GENESIS_FILE, "shelley-genesis.json", null)
            .toAbsolutePath());
  }

  // ---------------------------------------------------------------- Item 5: hash pins

  private static final Map<String, String> FILE_KEYS =
      Map.of(
          NodeConfigFile.SHELLEY_GENESIS_HASH, "shelley",
          NodeConfigFile.ALONZO_GENESIS_HASH, "alonzo",
          NodeConfigFile.CONWAY_GENESIS_HASH, "conway",
          NodeConfigFile.DIJKSTRA_GENESIS_HASH, "dijkstra");

  @Test
  void matchingHashesPassForAllFourGeneses() {
    for (Map.Entry<String, String> e : FILE_KEYS.entrySet()) {
      byte[] raw = new byte[] {1, 2, 3};
      String digest = HEX.formatHex(Blake2b.hash256(raw));
      NodeConfigFile doc = NodeConfigFile.parse("{\"" + e.getKey() + "\": \"" + digest + "\"}", "t");
      NodeConfigFile.verifyGenesisHash(doc, e.getKey(), raw, e.getValue() + "-genesis.json");
    }
  }

  @Test
  void mismatchedHashesFailClosedNamingFileExpectedAndActual() {
    for (Map.Entry<String, String> e : FILE_KEYS.entrySet()) {
      byte[] raw = new byte[] {1, 2, 3};
      String actual = HEX.formatHex(Blake2b.hash256(raw));
      String wrong =
          actual.substring(0, 63) + (actual.charAt(63) == '0' ? '1' : '0');
      NodeConfigFile doc = NodeConfigFile.parse("{\"" + e.getKey() + "\": \"" + wrong + "\"}", "t");
      GenesisHashMismatchException thrown =
          assertThrows(
              GenesisHashMismatchException.class,
              () -> NodeConfigFile.verifyGenesisHash(doc, e.getKey(), raw, "some/dir/" + e.getValue()
                  + "-genesis.json"));
      String message = thrown.getMessage();
      assertTrue(message.contains(e.getValue() + "-genesis.json"), message);
      assertTrue(message.contains(wrong), message);
      assertTrue(message.contains(actual), message);
    }
  }

  @Test
  void uppercaseDeclarationsMatchTheLowercaseDigest() {
    byte[] raw = new byte[] {9, 8, 7};
    String upper = HEX.formatHex(Blake2b.hash256(raw)).toUpperCase();
    NodeConfigFile doc =
        NodeConfigFile.parse("{\"" + NodeConfigFile.CONWAY_GENESIS_HASH + "\": \"" + upper + "\"}",
            "t");
    NodeConfigFile.verifyGenesisHash(doc, NodeConfigFile.CONWAY_GENESIS_HASH, raw, "conway");
  }

  @Test
  void absentBlankAndUnloadedHashesPass() {
    byte[] raw = new byte[] {5};
    NodeConfigFile.verifyGenesisHash(NodeConfigFile.parse("{}", "t"),
        NodeConfigFile.SHELLEY_GENESIS_HASH, raw, "shelley");
    NodeConfigFile.verifyGenesisHash(
        NodeConfigFile.parse("{\"" + NodeConfigFile.SHELLEY_GENESIS_HASH + "\": \"  \"}", "t"),
        NodeConfigFile.SHELLEY_GENESIS_HASH,
        raw,
        "shelley");
    NodeConfigFile.verifyGenesisHash(null, NodeConfigFile.SHELLEY_GENESIS_HASH, raw, "shelley");
    NodeConfigFile.verifyGenesisHash(
        NodeConfigFile.parse("[1, 2]", "t"), NodeConfigFile.SHELLEY_GENESIS_HASH, raw, "shelley");
  }

  // ------------------------------------------------- Item 5: end to end through the boot reads

  @Test
  void aWrongAlonzoHashRefusesTheSiblingRead() throws Exception {
    Path shelleyFile = write("shelley-genesis.json", B4Rig.text("shelley-genesis.json"));
    String alonzo = B4Rig.text("alonzo-genesis.json");
    write("alonzo-genesis.json", alonzo);
    write("conway-genesis.json", B4Rig.text("conway-genesis.json"));
    write("dijkstra-genesis.json", B4Rig.text("dijkstra-genesis.json"));
    NodeConfigFile doc =
        config("{\"" + NodeConfigFile.ALONZO_GENESIS_HASH + "\": \"" + hash("{}") + "\"}",
            shelleyFile);
    ShelleyGenesis shelley = ShelleyGenesis.parse(B4Rig.text("shelley-genesis.json"));
    assertThrows(
        GenesisHashMismatchException.class,
        () -> GenesisParamInputs.readSiblings(shelleyFile, shelley, doc));
  }

  @Test
  void aWrongShelleyHashRefusesTheB1BuildInsteadOfDegrading() throws Exception {
    Path shelleyFile = write("shelley-genesis.json", B4Rig.text("shelley-genesis.json"));
    write("alonzo-genesis.json", B4Rig.text("alonzo-genesis.json"));
    write("conway-genesis.json", B4Rig.text("conway-genesis.json"));
    write("dijkstra-genesis.json", B4Rig.text("dijkstra-genesis.json"));
    NodeConfigFile doc =
        config("{\"" + NodeConfigFile.SHELLEY_GENESIS_HASH + "\": \"" + hash("{}") + "\"}",
            shelleyFile);
    ShelleyGenesis shelley = ShelleyGenesis.parse(B4Rig.text("shelley-genesis.json"));
    // Fail closed: the mismatch propagates out of build — the boot refuses instead of
    // degrading to the frozen genesis scalars.
    assertThrows(
        GenesisHashMismatchException.class,
        () -> FromGenesisParamFollower.build(shelleyFile, shelley, doc));
  }

  @Test
  void correctHashesBuildTheDijkstraStateFromCustomNames() throws Exception {
    String shelleyText = B4Rig.text("shelley-genesis.json");
    String alonzoText = B4Rig.text("alonzo-genesis.json");
    String conwayText = B4Rig.text("conway-genesis.json");
    String dijkstraText = B4Rig.text("dijkstra-genesis.json");
    Path shelleyFile = write("shelley-genesis.json", shelleyText);
    write("genesis.alonzo.json", alonzoText);
    write("genesis.conway.json", conwayText);
    write("genesis.dijkstra.json", dijkstraText);
    NodeConfigFile doc =
        config(
            "{\"AlonzoGenesisFile\": \"genesis.alonzo.json\","
                + " \"ConwayGenesisFile\": \"genesis.conway.json\","
                + " \"DijkstraGenesisFile\": \"genesis.dijkstra.json\","
                + " \""
                + NodeConfigFile.SHELLEY_GENESIS_HASH
                + "\": \""
                + hash(shelleyText)
                + "\", \""
                + NodeConfigFile.ALONZO_GENESIS_HASH
                + "\": \""
                + hash(alonzoText)
                + "\", \""
                + NodeConfigFile.CONWAY_GENESIS_HASH
                + "\": \""
                + hash(conwayText)
                + "\", \""
                + NodeConfigFile.DIJKSTRA_GENESIS_HASH
                + "\": \""
                + hash(dijkstraText)
                + "\"}",
            shelleyFile);
    ShelleyGenesis shelley = ShelleyGenesis.parse(shelleyText);
    FromGenesisParamFollower.Built built = FromGenesisParamFollower.build(shelleyFile, shelley, doc);
    assertEquals(Optional.of(Era.DIJKSTRA), built.birth(), "matching pins build the state");
    assertEquals(
        GenesisPParams.WIDTH,
        GenesisPParams.build(GenesisParamInputs.readSiblings(shelleyFile, shelley, doc)).size());
  }
}
