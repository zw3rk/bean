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
package com.zw3rk.bean.ledger.byron;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborException;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * AD181 / AD182 — the outer {@code [tag, block]} envelope of a Byron block must be exactly two
 * items with the block read whole and nothing after it; {@link ByronTx#decodeBlock} and {@link
 * ByronUpdates#readSignal} share one reader ({@link ByronEnvelope}). Count-first: default-off
 * counts and reads the legacy way, {@code -Dcardano.bean.byron.envelope.enforce=true} refuses.
 */
final class Regression_ad181_ad182_byron_outer_envelope_strict {

  @AfterEach
  void clearGate() {
    System.clearProperty(ByronEnvelope.ENFORCE_PROPERTY);
  }

  private static byte[] resource(String name) throws IOException {
    try (InputStream in =
        Regression_ad181_ad182_byron_outer_envelope_strict.class.getResourceAsStream(
            "/byron/" + name)) {
      if (in == null) {
        throw new IllegalStateException("fixture not found: " + name);
      }
      return in.readAllBytes();
    }
  }

  private static byte[] withArity(byte[] block, int arityByte) {
    byte[] out = block.clone();
    out[0] = (byte) arityByte; // 0x82 -> 0x81 / 0x83
    return out;
  }

  private static byte[] withTrailing(byte[] block) {
    byte[] out = Arrays.copyOf(block, block.length + 2);
    out[block.length] = 0x00;
    out[block.length + 1] = 0x01;
    return out;
  }

  private static void enforce() {
    System.setProperty(ByronEnvelope.ENFORCE_PROPERTY, "true");
  }

  // ------------------------------------------------------------------ + valid still reads

  @Test
  void validEnvelopesStillDecodeAndAreNotCounted() throws IOException { // +
    enforce();
    long before = ByronEnvelope.disagreements();
    assertEquals(0, ByronTx.decodeBlockTxs(resource("preprod-byron-block-0.cbor")).size()); // EBB
    ByronTx.decodeBlock(resource("preprod-byron-block-1.cbor")); // main
    assertNotNull(ByronUpdates.readSignal(resource("preprod-byron-block-1.cbor")));
    assertEquals(before, ByronEnvelope.disagreements());
  }

  // ------------------------------------------------------------------ - enforced refusals

  @Test
  void enforcedRefusesArityTrailingAndMissingBlockInByronTx() throws IOException { // -  AD181
    enforce();
    byte[] main = resource("preprod-byron-block-1.cbor");
    byte[] ebb = resource("preprod-byron-block-0.cbor");
    assertThrows(CborException.class, () -> ByronTx.decodeBlock(withArity(main, 0x83)));
    assertThrows(CborException.class, () -> ByronTx.decodeBlock(withTrailing(main)));
    assertThrows(CborException.class, () -> ByronTx.decodeBlock(withTrailing(ebb)));
    assertThrows(CborException.class, () -> ByronTx.decodeBlock(withArity(ebb, 0x83)));
    assertThrows(
        CborException.class, () -> ByronTx.decodeBlock(new byte[] {(byte) 0x81, 0x00})); // [0]
  }

  @Test
  void enforcedRefusesArityAndTrailingInReadSignal() throws IOException { // -  AD182
    enforce();
    byte[] main = resource("preprod-byron-block-1.cbor");
    assertThrows(IllegalArgumentException.class, () -> ByronUpdates.readSignal(withTrailing(main)));
    assertThrows(
        IllegalArgumentException.class, () -> ByronUpdates.readSignal(withArity(main, 0x83)));
    assertThrows(
        IllegalArgumentException.class, () -> ByronUpdates.readSignal(withArity(main, 0x81)));
  }

  // ------------------------------------------------------------------ regression: count first

  @Test
  void defaultOffCountsButReadsTheLegacyWay() throws IOException { // regression AD181 / AD182
    byte[] main = resource("preprod-byron-block-1.cbor");
    byte[] ebb = resource("preprod-byron-block-0.cbor");
    long before = ByronEnvelope.disagreements();
    assertDoesNotThrow(() -> ByronTx.decodeBlock(withTrailing(main)));
    assertDoesNotThrow(() -> ByronTx.decodeBlock(withArity(main, 0x83)));
    assertDoesNotThrow(() -> ByronTx.decodeBlock(withTrailing(ebb)));
    assertDoesNotThrow(() -> ByronTx.decodeBlock(new byte[] {(byte) 0x81, 0x00})); // [0]: EBB arm
    assertDoesNotThrow(() -> ByronUpdates.readSignal(withTrailing(main)));
    assertEquals(before + 5, ByronEnvelope.disagreements());
  }
}
