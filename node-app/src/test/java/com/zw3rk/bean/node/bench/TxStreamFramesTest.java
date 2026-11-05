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
package com.zw3rk.bean.node.bench;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.localclient.GenTx;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for the tx-stream framing and era-wrapping ({@link TxStreamFrames}) behind {@code
 * TxStreamImportMain}. Network-free: submission itself is covered by the N2C loopback tests.
 */
final class TxStreamFramesTest {

  /** A bare Conway-shaped standalone tx: definite 4-element array. */
  private static final byte[] BARE_CONWAY = {(byte) 0x84, 0x01, 0x02, 0x03, 0x04};

  /** A bare Dijkstra-shaped standalone tx: definite 3-element array. */
  private static final byte[] BARE_DIJKSTRA = {(byte) 0x83, 0x01, 0x02, 0x03};

  @TempDir
  private Path tmp;

  @Test
  void framedRoundTrip() throws Exception {
    byte[] encoded = TxStreamFrames.encodeFramed(List.of(BARE_CONWAY, BARE_DIJKSTRA));
    Path file = tmp.resolve("txs.framed");
    Files.write(file, encoded);
    List<byte[]> items = TxStreamFrames.readStream(file, TxStreamFrames.Framing.FRAMED);
    assertEquals(2, items.size());
    assertArrayEquals(BARE_CONWAY, items.get(0));
    assertArrayEquals(BARE_DIJKSTRA, items.get(1));
  }

  @Test
  void framedEmptyStream() throws Exception {
    Path file = tmp.resolve("empty.framed");
    Files.write(file, new byte[0]);
    assertTrue(TxStreamFrames.readStream(file, TxStreamFrames.Framing.FRAMED).isEmpty());
  }

  @Test
  void framedTruncatedLength() throws Exception {
    Path file = tmp.resolve("short.framed");
    Files.write(file, new byte[] {0x00, 0x00});
    assertThrows(java.io.IOException.class,
        () -> TxStreamFrames.readStream(file, TxStreamFrames.Framing.FRAMED));
  }

  @Test
  void framedTruncatedPayload() throws Exception {
    Path file = tmp.resolve("cut.framed");
    Files.write(file, new byte[] {0x00, 0x00, 0x00, 0x10, 0x01, 0x02});
    assertThrows(java.io.IOException.class,
        () -> TxStreamFrames.readStream(file, TxStreamFrames.Framing.FRAMED));
  }

  @Test
  void concatSplitsItems() throws Exception {
    byte[] raw = new byte[BARE_CONWAY.length + BARE_DIJKSTRA.length];
    System.arraycopy(BARE_CONWAY, 0, raw, 0, BARE_CONWAY.length);
    System.arraycopy(BARE_DIJKSTRA, 0, raw, BARE_CONWAY.length, BARE_DIJKSTRA.length);
    Path file = tmp.resolve("txs.concat");
    Files.write(file, raw);
    List<byte[]> items = TxStreamFrames.readStream(file, TxStreamFrames.Framing.CONCAT);
    assertEquals(2, items.size());
    assertArrayEquals(BARE_CONWAY, items.get(0));
    assertArrayEquals(BARE_DIJKSTRA, items.get(1));
  }

  @Test
  void looksWrappedDetectsEnvelope() {
    assertTrue(TxStreamFrames.looksWrapped(GenTx.wrapConway(BARE_CONWAY)));
    assertFalse(TxStreamFrames.looksWrapped(BARE_CONWAY));
    assertFalse(TxStreamFrames.looksWrapped(BARE_DIJKSTRA));
    assertFalse(TxStreamFrames.looksWrapped(new byte[] {0x01, 0x02}));
  }

  @Test
  void toGenTxPassesWrappedThrough() {
    byte[] wrapped = GenTx.wrapConway(BARE_CONWAY);
    assertArrayEquals(wrapped, TxStreamFrames.toGenTx(wrapped, GenTx.DIJKSTRA_ERA_INDEX));
  }

  @Test
  void toGenTxWrapsBareWithOverride() {
    byte[] genTx = TxStreamFrames.toGenTx(BARE_CONWAY, GenTx.CONWAY_ERA_INDEX);
    assertArrayEquals(BARE_CONWAY, GenTx.extractStandaloneTx(genTx));
    assertEquals("conway", GenTx.eraName(genTx));
  }

  @Test
  void toGenTxAutoKeepsConwayShapeOnConway() {
    // A 4-element tx is Conway regardless of the Dijkstra process flag.
    byte[] genTx = TxStreamFrames.toGenTx(BARE_CONWAY, -1);
    assertEquals("conway", GenTx.eraName(genTx));
    assertArrayEquals(BARE_CONWAY, GenTx.extractStandaloneTx(genTx));
  }
}
