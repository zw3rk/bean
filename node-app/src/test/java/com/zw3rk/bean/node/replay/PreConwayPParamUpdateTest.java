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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** P2 of the from-genesis pparam tracking (#50): the pre-Conway PPUP update + UPEC quorum. */
final class PreConwayPParamUpdateTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A protocol_param_update proposing only {@code minFeeA(0) = 50}. */
  private static void minFee50(CborWriter w) {
    w.writeMapHeader(1).writeUInt(0).writeUInt(50);
  }

  @Test
  void decodesProposalsAndAdoptsTheQuorumWinner() {
    CborWriter body = new CborWriter().writeMapHeader(2);
    body.writeUInt(0).writeArrayHeader(0); // inputs (skipped)
    body.writeUInt(6).writeArrayHeader(2); // update = [proposals, epoch]
    body.writeMapHeader(3); // three genesis keys propose
    body.writeBytes(filled(28, 0x11));
    minFee50(body); // key 1: {0:50}
    body.writeBytes(filled(28, 0x22));
    minFee50(body); // key 2: {0:50}  (identical → these two agree)
    body.writeBytes(filled(28, 0x33));
    body.writeMapHeader(2).writeUInt(0).writeUInt(99).writeUInt(3).writeUInt(16000); // key 3: differs
    body.writeUInt(200); // the update's `epoch` field — the epoch this proposal votes in

    PreConwayPParamUpdate.Proposals p =
        PreConwayPParamUpdate.decode(body.toByteArray()).orElseThrow();
    assertEquals(3, p.byGenesisKey().size());
    assertEquals(200L, p.voteEpoch());

    // Quorum 2: keys 1 + 2 proposed the identical {0:50} → adopted.
    byte[] winner = PreConwayPParamUpdate.quorumWinner(p, 2).orElseThrow();
    Map<String, Long> delta = PreConwayPParamUpdate.scalarDelta(winner, Map.of(0, "txFeePerByte"));
    assertEquals(50L, delta.get("txFeePerByte"));

    // Quorum 3: no update has three identical proposers → none adopted.
    assertTrue(PreConwayPParamUpdate.quorumWinner(p, 3).isEmpty());
  }

  @Test
  void emptyWhenBodyHasNoUpdateField() {
    CborWriter body = new CborWriter().writeMapHeader(1).writeUInt(0).writeArrayHeader(0);
    assertTrue(PreConwayPParamUpdate.decode(body.toByteArray()).isEmpty());
  }

  @Test
  void scalarDeltaExtractsOnlyMappedUintEntries() {
    // {0: 50, 9: <a0 rational>, 3: 16000} with 9 mapped but rational-valued → 9 is skipped.
    CborWriter pp = new CborWriter().writeMapHeader(3);
    pp.writeUInt(0).writeUInt(50);
    pp.writeUInt(9).writeTag(30).writeArrayHeader(2).writeUInt(3).writeUInt(10); // a0 = 3/10 (rational)
    pp.writeUInt(3).writeUInt(16000);

    Map<String, Long> d =
        PreConwayPParamUpdate.scalarDelta(
            pp.toByteArray(), Map.of(0, "txFeePerByte", 3, "maxTxSize", 9, "a0"));

    assertEquals(50L, d.get("txFeePerByte"));
    assertEquals(16000L, d.get("maxTxSize"));
    assertNull(d.get("a0"), "a mapped but rational-valued entry is not a scalar — skipped");
  }
}
