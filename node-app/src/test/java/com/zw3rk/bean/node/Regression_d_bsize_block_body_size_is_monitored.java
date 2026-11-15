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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * D-BSIZE — upstream BBODY's {@code WrongBlockBodySizeBBODY} as a COUNT-ONLY {@link
 * MonitoredRule#BLOCK_BODY_SIZE}: judged once per received block at both live fetch boundaries,
 * counted and logged, rejected only under {@code -Dcardano.bean.blockBodySize.blockEnforce=true}.
 *
 * <p>The census test is the evidence the comparand is right: every real block fixture in the
 * repository, every era present, declares exactly the size bean measures.
 */
final class Regression_d_bsize_block_body_size_is_monitored {

  /**
   * Every real block fixture in the repository (git ls-files, then header/tx/golden files dropped),
   * duplicates included, read from the module checkouts. Paths are relative to {@code node-app}.
   */
  private static final String[] ALL_BLOCK_FIXTURES = {
    "../consensus/src/test/resources/block/preview-alonzo-block.cbor",
    "../consensus/src/test/resources/block/preview-alonzo-fullblock-slot0.cbor",
    "../consensus/src/test/resources/block/preview-alonzo-fullblock-slot20.cbor",
    "../consensus/src/test/resources/block/preview-conway-block.cbor",
    "../consensus/src/test/resources/leios/rb-81117-dijkstra.cbor",
    "../ledger-byron/src/test/resources/byron/mainnet-byron-block-1tx.cbor",
    "../ledger-byron/src/test/resources/byron/mainnet-byron-block-multitx.cbor",
    "../ledger-byron/src/test/resources/byron/preprod-byron-block-0.cbor",
    "../ledger-byron/src/test/resources/byron/preprod-byron-block-1.cbor",
    "../ledger-byron/src/test/resources/byron/preprod-byron-block-2.cbor",
    "../ledger-byron/src/test/resources/byron/preprod-byron-block-3.cbor",
    "../ledger-byron/src/test/resources/byron/preprod-byron-block-4.cbor",
    "../ledger-conway/src/integrationTest/resources/corpus/preview-conway-block-txs.cbor",
    "../network-protocols/src/test/resources/leios/blk-17246-conway.cbor",
    "../network-protocols/src/test/resources/leios/rb-17247-dijkstra-nonseg.cbor",
    "../network-protocols/src/test/resources/leios/rb-67555-dijkstra-nonseg-330tx.cbor",
    "../network-protocols/src/test/resources/leios/rb-81117-dijkstra.cbor",
    "../node-app/src/integrationTest/resources/block/preview-conway-block.cbor",
    "../node-app/src/test/resources/block/preview-alonzo-block-txs.cbor",
    "../node-app/src/test/resources/block/preview-alonzo-block-update.cbor",
    "../node-app/src/test/resources/block/preview-babbage-block-invalid.cbor",
    "../node-app/src/test/resources/block/preview-conway-block-txs.cbor",
    "../node-app/src/test/resources/block/preview-conway-block.cbor",
    "../node-app/src/test/resources/com/zw3rk/bean/node/preprod-133883340.block.cbor",
    "../node-app/src/test/resources/leios/blk-17246-conway.cbor",
    "../node-app/src/test/resources/leios/rb-67555-dijkstra-nonseg-330tx.cbor",
    "../node-app/src/test/resources/leios/rb-81117-dijkstra.cbor",
    "../node-app/src/test/resources/mithril/immutable/27201.chunk",
    "../testkit/src/main/resources/immutable/preview-alonzo-head.cbor",
  };

  private static final String RB_67555 =
      "../node-app/src/test/resources/leios/rb-67555-dijkstra-nonseg-330tx.cbor";

  private static final long MAGIC = 164L;

  /**
   * (+) The census: every real block, every era. Conway and Dijkstra blocks go through the rule
   * itself; Alonzo and Babbage blocks (which bean's fetch boundary does not parse) are measured the
   * way upstream measures a segregated body, to show the comparand is not Conway-specific. Byron
   * headers carry no {@code block_body_size}, so there is nothing to compare.
   */
  @Test
  void everyRealBlockFixtureInTheRepositoryDeclaresTheSizeBeanMeasures() throws Exception {
    BlockValidator validator = new BlockValidator(null, null, -1);
    int byron = 0;
    int preConway = 0;
    int judged = 0;
    for (String path : ALL_BLOCK_FIXTURES) {
      for (byte[] block : blocksIn(Files.readAllBytes(Path.of(path)))) {
        int arm = eraArm(block);
        if (arm <= 1) {
          assertFalse(BlockView.decode(block).isParsed(), path + ": Byron is not judged");
          byron++;
        } else if (arm < BlockView.CONWAY_BLOCK) {
          long[] declaredAndActual = segregatedSizes(block, path);
          assertEquals(declaredAndActual[0], declaredAndActual[1], path + " (era arm " + arm + ")");
          preConway++;
        } else {
          BlockView view = BlockView.decode(block);
          assertEquals(view.header().bodySize(), view.committedBodySize(), path);
          validator.judgeBlockBodySize(view, pointOf(view));
          judged++;
        }
      }
    }
    assertEquals(7, byron, "the seven Byron blocks");
    assertEquals(9, preConway, "Alonzo and Babbage blocks");
    assertEquals(19, judged, "Conway and Dijkstra blocks");
    assertEquals(judged, validator.monitoredJudged(MonitoredRule.BLOCK_BODY_SIZE));
    assertEquals(
        0,
        validator.monitoredDivergenceCount(MonitoredRule.BLOCK_BODY_SIZE),
        String.valueOf(validator.monitoredDivergenceDetails(MonitoredRule.BLOCK_BODY_SIZE)));
  }

  /** (−) Default posture: a violation is counted and logged with both values, never rejected. */
  @Test
  void aViolationIsCountedNotRejectedByDefault() throws Exception {
    assertEquals(
        "cardano.bean.blockBodySize.blockEnforce", MonitoredRule.BLOCK_BODY_SIZE.property());
    assertFalse(
        MonitoredRule.BLOCK_BODY_SIZE.enforcementConfigured(),
        "the shipped test posture must not set the enforce property");
    BlockValidator validator = new BlockValidator(null, null, -1);
    BlockView underDeclared = BlockView.decode(underDeclared67555());

    assertDoesNotThrow(() -> validator.judgeBlockBodySize(underDeclared, pointOf(underDeclared)));

    assertEquals(1, validator.monitoredJudged(MonitoredRule.BLOCK_BODY_SIZE));
    assertEquals(1, validator.monitoredDivergenceCount(MonitoredRule.BLOCK_BODY_SIZE));
    String detail = validator.monitoredDivergenceDetails(MonitoredRule.BLOCK_BODY_SIZE).get(0);
    assertTrue(detail.contains("declared 66006, actual 66007"), detail);
    assertTrue(detail.contains("WrongBlockBodySizeBBODY"), detail);
  }

  /**
   * (−) Enforced, the same violation rejects; it is judged and counted as a divergence (HC72: the
   * enforcing node's counter must not read clean while it rejects).
   */
  @Test
  void anEnforcedViolationRejects() throws Exception {
    BlockValidator validator = new BlockValidator(null, null, -1);
    validator.setBlockBodySizeEnforce(true);
    BlockView underDeclared = BlockView.decode(underDeclared67555());

    ProtocolException ex =
        assertThrows(
            ProtocolException.class,
            () -> validator.judgeBlockBodySize(underDeclared, pointOf(underDeclared)));

    assertTrue(ex.getMessage().contains("WrongBlockBodySizeBBODY"), ex.getMessage());
    assertEquals(1, validator.monitoredJudged(MonitoredRule.BLOCK_BODY_SIZE));
    assertEquals(1, validator.monitoredDivergenceCount(MonitoredRule.BLOCK_BODY_SIZE));
    assertTrue(
        validator
            .monitoredDivergenceDetails(MonitoredRule.BLOCK_BODY_SIZE)
            .get(0)
            .contains("WrongBlockBodySizeBBODY"));
  }

  /** (+/−) The single-peer ({@code --target}) fetch boundary judges every block it accepts. */
  @Test
  void theTargetFollowJudgesEveryFetchedBlock() throws Exception {
    BlockValidator validator = new BlockValidator(null, null, -1);
    byte[] genuine = Files.readAllBytes(Path.of(RB_67555));
    BlockView view = BlockView.decode(BlockView.unwrapFetchedBlock(genuine));
    // These captured RBs carry bean's retired 4-field w35 body: the body size is judged first, then
    // the fetch boundary refuses the shape (security-b follow-up 1; upstream's body has 3 fields,
    // cardano-ledger 9df9f98c Dijkstra/BlockBody/Internal.hs:184-208).
    assertThrows(
        IllegalStateException.class,
        () ->
            NodeFollower.validateFetchedBlock(
                MAGIC, genuine, view.header(), pointOf(view), validator));

    byte[] bad = underDeclared67555();
    BlockView badView = BlockView.decode(bad);
    assertThrows(
        IllegalStateException.class,
        () ->
            NodeFollower.validateFetchedBlock(
                MAGIC, bad, badView.header(), pointOf(badView), validator));

    assertEquals(2, validator.monitoredJudged(MonitoredRule.BLOCK_BODY_SIZE));
    assertEquals(1, validator.monitoredDivergenceCount(MonitoredRule.BLOCK_BODY_SIZE));

    validator.setBlockBodySizeEnforce(true);
    assertThrows(
        ProtocolException.class,
        () ->
            NodeFollower.validateFetchedBlock(
                MAGIC, bad, badView.header(), pointOf(badView), validator));
  }

  /** (+/−) The multi-peer fork-fetch boundary runs the same judge on every verified block. */
  @Test
  void theMultiPeerForkFetchJudgesEveryFetchedBlock() throws Exception {
    BlockValidator validator = new BlockValidator(null, null, -1);
    byte[] bad = underDeclared67555();
    BlockView badView = BlockView.decode(bad);

    MultiPeerFollower.verifyFetchedForkBlock(
        bad, badView.header(), 0L, validator::judgeBlockBodySize, false);

    assertEquals(1, validator.monitoredJudged(MonitoredRule.BLOCK_BODY_SIZE));
    assertEquals(1, validator.monitoredDivergenceCount(MonitoredRule.BLOCK_BODY_SIZE));

    validator.setBlockBodySizeEnforce(true);
    assertThrows(
        ProtocolException.class,
        () ->
            MultiPeerFollower.verifyFetchedForkBlock(
                bad, badView.header(), 0L, validator::judgeBlockBodySize, false));
  }

  // ---- fixtures and the independent segregated measure ---------------------------------------

  /**
   * Block 67555 (bare) with its declared {@code block_body_size} rewritten from 66 007 to 66 006 —
   * the length it arrives in. Same encoded width, so the body and its hash commitment are intact.
   */
  private static byte[] underDeclared67555() throws Exception {
    byte[] bare = BlockView.unwrapFetchedBlock(Files.readAllBytes(Path.of(RB_67555)));
    byte[] needle = {0x1a, 0x00, 0x01, 0x01, (byte) 0xd7, 0x58, 0x20};
    int at = indexOf(bare, needle);
    assertTrue(at >= 0, "67555's declared size precedes its body hash");
    byte[] out = bare.clone();
    out[at + 4] = (byte) 0xd6;
    return out;
  }

  /** The blocks in a fixture file: one (possibly tag-24 wrapped) block, or a chunk of several. */
  private static List<byte[]> blocksIn(byte[] file) {
    CborReader r = new CborReader(MemorySegment.ofArray(BlockView.unwrapFetchedBlock(file)));
    List<byte[]> blocks = new ArrayList<>();
    while (r.hasRemaining()) {
      blocks.add(r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
    }
    return blocks;
  }

  private static int eraArm(byte[] block) {
    CborReader r = new CborReader(MemorySegment.ofArray(block));
    r.readArrayHeader();
    return (int) r.readUInt();
  }

  /**
   * {@code [declared, actual]} for a segregated block of any Shelley-family era, measured as
   * upstream does: the summed verbatim segments ({@code Alonzo/BlockBody/Internal.hs:102,180-185}).
   * The merkle body hash is checked too, so a mis-parse cannot pass as agreement. TPraos headers
   * (15 fields) carry the size at index 7, Praos headers (10 or 12 fields) at index 6.
   */
  private static long[] segregatedSizes(byte[] block, String path) {
    CborReader r = new CborReader(MemorySegment.ofArray(block));
    r.readArrayHeader();
    r.readUInt();
    long elements = r.readArrayHeader();
    byte[] header = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    long actual = 0;
    byte[] concat = new byte[(int) (elements - 1) * 32];
    for (int i = 0; i < elements - 1; i++) {
      byte[] segment = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
      actual += segment.length;
      System.arraycopy(Blake2b.hash256(segment), 0, concat, i * 32, 32);
    }
    CborReader h = new CborReader(MemorySegment.ofArray(header));
    h.readArrayHeader(); // [header_body, body_signature]
    long arity = h.readArrayHeader();
    int sizeIndex = arity == 15 ? 7 : 6;
    for (int i = 0; i < sizeIndex; i++) {
      h.skipValue();
    }
    long declared = h.readUInt();
    byte[] bodyHash = h.readByteString().toArray(ValueLayout.JAVA_BYTE);
    assertTrue(Arrays.equals(Blake2b.hash256(concat), bodyHash), path + ": merkle body hash");
    return new long[] {declared, actual};
  }

  private static Point pointOf(BlockView v) {
    return Point.at(v.header().slot(), v.header().headerHash());
  }

  private static int indexOf(byte[] haystack, byte[] needle) {
    outer:
    for (int i = 0; i + needle.length <= haystack.length; i++) {
      for (int j = 0; j < needle.length; j++) {
        if (haystack[i + j] != needle[j]) {
          continue outer;
        }
      }
      return i;
    }
    return -1;
  }
}
