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
import static org.junit.jupiter.api.Assertions.assertNull;

import com.zw3rk.bean.node.Regression_ws75_recd_records_read_as_upstream.Framing;
import com.zw3rk.bean.node.Regression_ws75_recd_records_read_as_upstream.Tx;
import com.zw3rk.bean.node.replay.MultiEraReplay;
import java.io.ByteArrayOutputStream;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * HC70 — {@code witnessViolations} was bumped once per batch (up to a chunk of blocks) and no first
 * offender was kept, so a refusal could not name the culprit. It now counts each offending block
 * and records the first offending transaction id.
 */
final class Regression_hc70_witness_violations_count_per_block {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] block(Tx tx, boolean tamper) {
    byte[] ws = tx.witnessSet().clone();
    if (tamper) {
      // The vkey witness signature is the 64-byte string `5840 …`: flip one of its bytes.
      int at = -1;
      for (int i = 0; i + 1 < ws.length; i++) {
        if ((ws[i] & 0xff) == 0x58 && (ws[i + 1] & 0xff) == 0x40) {
          at = i; // last 5840 wins (the signature follows the 5820 vkey)
        }
      }
      org.junit.jupiter.api.Assertions.assertTrue(at >= 0, "witness set carries a signature");
      ws[at + 2 + 5] ^= 0x01;
    }
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    o.writeBytes(HEX.parseHex("82" + "07" + "85a081"));
    o.writeBytes(tx.body());
    o.write(0x81);
    o.writeBytes(ws);
    o.writeBytes(HEX.parseHex("a100"));
    o.writeBytes(tx.aux());
    o.write(0x80);
    return o.toByteArray();
  }

  // Two distinct transactions (different bodies, so different ids).
  private static final Tx TX =
      Regression_ws75_recd_records_read_as_upstream.everywhere(Framing.HEADER_FIRST);
  private static final Tx OTHER =
      Regression_ws75_recd_records_read_as_upstream.everywhere(Framing.DEFINITE);

  @Test
  void twoBadBlocksInOneBatchCountTwoAndNameTheFirst() {
    MultiEraReplay replay = new MultiEraReplay(2_000_000L);
    // good (OTHER), bad (TX) first, bad (OTHER) second: the first offender is TX's id.
    replay.applyBlocks(List.of(block(OTHER, false), block(TX, true), block(OTHER, true)));
    assertEquals(2, replay.witnessViolations(), "one per offending block, not one per batch");
    assertEquals(
        HEX.formatHex(com.zw3rk.bean.crypto.Blake2b.hash256(TX.body())),
        replay.firstWitnessViolation(),
        "names the first offending transaction, not the last");
  }

  @Test
  void aCleanBatchCountsNothing() {
    MultiEraReplay replay = new MultiEraReplay(2_000_000L);
    replay.applyBlocks(List.of(block(TX, false), block(OTHER, false)));
    assertEquals(0, replay.witnessViolations());
    assertNull(replay.firstWitnessViolation());
  }
}
