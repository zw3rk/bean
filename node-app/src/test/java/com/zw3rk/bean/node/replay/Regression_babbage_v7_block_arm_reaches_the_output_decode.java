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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.node.mithril.ImmutableChunkInfo;
import com.zw3rk.bean.node.mithril.history.HistoryBlockDecode;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/**
 * Babbage outputs at decoder version 7 on the two history paths that decode a block by its era arm:
 * the chunk replay ({@link MultiEraReplay#decodeOne}, which {@code ImmutableChunk} and the genesis
 * fold use) and the history decode scan ({@link HistoryBlockDecode}, the deploy gate's T2-R tool).
 * Both derive the version from the arm ({@code TxPartGrammar.decoderVersionOfBlockArm(6) = 7},
 * upstream's {@code ProtVerLow BabbageEra}, cardano-ledger {@code a8202cd7f3} {@code
 * Internal/Definition/Era.hs:124}); under {@code cardano.bean.ledger.babbageOutputsAtV7} a Babbage
 * output address with bytes after it fails the decode, as {@code fromCborRigorousBothAddr True}
 * does ({@code Address.hs:459-476, :672-673} at {@code a8202cd7f3}).
 *
 * <p>The fixture is a real Preview Babbage block (era arm 6). The tampered copy appends one byte to
 * its first Shelley output address: only that byte-string head changes, so the block still frames
 * and its body hash no longer matches the header. (-) cases fail before the fix; (+) hold on both.
 */
final class Regression_babbage_v7_block_arm_reaches_the_output_decode {

  private static final String SWITCH = "cardano.bean.ledger.babbageOutputsAtV7";
  private static final ImmutableChunkInfo PREVIEW = ImmutableChunkInfo.forNetwork("preview");

  private static byte[] realBlock() throws IOException {
    try (InputStream in =
        Regression_babbage_v7_block_arm_reaches_the_output_decode.class.getResourceAsStream(
            "/block/preview-babbage-block-invalid.cbor")) {
      assertNotNull(in);
      return in.readAllBytes();
    }
  }

  private static byte[] tampered(byte[] tagged) {
    SegwitBlock block = SegwitBlock.decode(tagged);
    assertEquals(6, block.blockArm(), "the fixture is a Babbage block");
    byte[] address = null;
    for (ConwayBlockBody.BlockTransaction tx :
        ConwayBlockBody.decode(block.segments(), true, 7).transactions()) {
      for (Transaction.Output output : tx.tx().outputs()) {
        if ((output.address()[0] & 0xff) != 0x82) {
          address = output.address();
          break;
        }
      }
      if (address != null) {
        break;
      }
    }
    assertNotNull(address, "a Shelley output address");
    ByteArrayOutputStream needle = new ByteArrayOutputStream();
    needle.write(0x58);
    needle.write(address.length);
    needle.writeBytes(address);
    byte[] n = needle.toByteArray();
    int at = indexOf(tagged, n);
    assertTrue(at >= 0);
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(tagged, 0, at);
    out.write(0x58);
    out.write(address.length + 1);
    out.writeBytes(address);
    out.write(0);
    out.write(tagged, at + n.length, tagged.length - at - n.length);
    return out.toByteArray();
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

  private static <T> T withSwitch(String value, Supplier<T> run) {
    String before = System.getProperty(SWITCH);
    try {
      System.setProperty(SWITCH, value);
      return run.get();
    } finally {
      if (before == null) {
        System.clearProperty(SWITCH);
      } else {
        System.setProperty(SWITCH, before);
      }
    }
  }

  private static String findings(HistoryBlockDecode.Outcome outcome) {
    StringBuilder s = new StringBuilder();
    for (HistoryBlockDecode.Finding f : outcome.findings()) {
      s.append(f.cause()).append(" | ");
    }
    return s.toString();
  }

  /** (-) The chunk replay's decode refuses the tampered Babbage block at 7. */
  @Test
  void theChunkReplayRefusesATrailingByteInABabbageOutput() throws IOException {
    byte[] bad = tampered(realBlock());
    RuntimeException refused =
        withSwitch(
            "true",
            () -> assertThrows(RuntimeException.class, () -> MultiEraReplay.decodeOne(bad)));
    assertTrue(
        String.valueOf(refused.getMessage()).contains("trailing bytes after Shelley address"),
        String.valueOf(refused));
  }

  /** (-) The history decode scan reports the address, not just the body hash, at 7. */
  @Test
  void theHistoryScanReportsTheAddressRefusal() throws IOException {
    byte[] bad = tampered(realBlock());
    HistoryBlockDecode.Outcome outcome =
        withSwitch("true", () -> HistoryBlockDecode.decode(bad, PREVIEW));
    assertFalse(outcome.findings().isEmpty());
    assertTrue(
        findings(outcome).contains("trailing bytes after Shelley address"), findings(outcome));
  }

  /** (+) The real Babbage block decodes clean on both paths, switch on and off. */
  @Test
  void theRealBabbageBlockStaysClean() throws IOException {
    byte[] good = realBlock();
    for (String value : new String[] {"true", "false"}) {
      HistoryBlockDecode.Outcome outcome =
          withSwitch(value, () -> HistoryBlockDecode.decode(good, PREVIEW));
      assertTrue(outcome.findings().isEmpty(), value + ": " + findings(outcome));
      assertTrue(outcome.txCount() > 0);
      withSwitch(value, () -> assertDoesNotThrow(() -> MultiEraReplay.decodeOne(good)));
    }
  }

  /** (+) With the switch off the tampered block keeps decoding; the scan sees the hash only. */
  @Test
  void withTheSwitchOffOnlyTheBodyHashIsReported() throws IOException {
    byte[] bad = tampered(realBlock());
    withSwitch("false", () -> assertDoesNotThrow(() -> MultiEraReplay.decodeOne(bad)));
    HistoryBlockDecode.Outcome outcome =
        withSwitch("false", () -> HistoryBlockDecode.decode(bad, PREVIEW));
    assertFalse(outcome.findings().isEmpty());
    assertFalse(
        findings(outcome).contains("trailing bytes after Shelley address"), findings(outcome));
    assertTrue(findings(outcome).contains("body hash"), findings(outcome));
  }
}
