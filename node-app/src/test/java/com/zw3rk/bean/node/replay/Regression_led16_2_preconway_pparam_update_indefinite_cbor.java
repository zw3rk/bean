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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Regression for LED16-2: {@code PreConwayPParamUpdate.decode} and {@code scalarDelta} dropped
 * {@code update} proposals (and scalar deltas) framed in indefinite-length CBOR maps/arrays ({@code
 * readMapHeader}/{@code readArrayHeader} returning {@code -1}, whose entries the old counted loops
 * never visited).
 *
 * <p>(+) a body whose outer map, {@code [proposals, epoch]} array and proposers map are
 * indefinite-length decodes identically to the definite-length spelling (same keys, same vote
 * epoch, same quorum winner, same scalar delta — including an indefinite-length {@code
 * protocol_param_update} map through {@code scalarDelta}). (-) a body without key 6 returns {@code
 * Optional.empty()}, definite or indefinite.
 */
final class Regression_led16_2_preconway_pparam_update_indefinite_cbor {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A {@code protocol_param_update} proposing {@code minFeeA(0) = 50}, definite or not. */
  private static byte[] minFee50(boolean indefinite) {
    CborWriter w = new CborWriter();
    if (indefinite) {
      w.beginIndefiniteMap();
    } else {
      w.writeMapHeader(1);
    }
    w.writeUInt(0).writeUInt(50);
    if (indefinite) {
      w.writeBreak();
    }
    return w.toByteArray();
  }

  /**
   * A tx body carrying {@code update = [proposals, 200]} from two agreeing genesis keys, with each
   * of the three containers (outer map, update array, proposers map) definite or indefinite-length
   * per the flags.
   */
  private static byte[] body(
      boolean indefOuter, boolean indefArray, boolean indefProposers, boolean indefPpupdate) {
    byte[] pp = minFee50(indefPpupdate);
    CborWriter body = new CborWriter();
    if (indefOuter) {
      body.beginIndefiniteMap();
    } else {
      body.writeMapHeader(2);
    }
    body.writeUInt(0).writeArrayHeader(0); // inputs (skipped)
    body.writeUInt(6); // update = [proposals, epoch]
    if (indefArray) {
      body.beginIndefiniteArray();
    } else {
      body.writeArrayHeader(2);
    }
    if (indefProposers) {
      body.beginIndefiniteMap();
    } else {
      body.writeMapHeader(2);
    }
    body.writeBytes(filled(28, 0x11));
    body.writeEncoded(pp);
    body.writeBytes(filled(28, 0x22));
    body.writeEncoded(pp);
    if (indefProposers) {
      body.writeBreak();
    }
    body.writeUInt(200); // the update's `epoch` field
    if (indefArray) {
      body.writeBreak();
    }
    if (indefOuter) {
      body.writeBreak();
    }
    return body.toByteArray();
  }

  private record Decoded(int keys, long voteEpoch, byte[] winner, Map<String, Long> delta) {}

  private static Decoded decodeAll(byte[] body) {
    PreConwayPParamUpdate.Proposals p =
        PreConwayPParamUpdate.decode(body)
            .orElseThrow(() -> new AssertionError("body carries key 6"));
    byte[] winner = PreConwayPParamUpdate.quorumWinner(p, 2).orElseThrow();
    Map<String, Long> delta = PreConwayPParamUpdate.scalarDelta(winner, Map.of(0, "txFeePerByte"));
    return new Decoded(p.byGenesisKey().size(), p.voteEpoch(), winner, delta);
  }

  @Test
  void definiteAndIndefiniteFramingsDecodeIdentically() {
    Decoded definite = decodeAll(body(false, false, false, false));
    assertEquals(2, definite.keys());
    assertEquals(200L, definite.voteEpoch());
    assertEquals(Map.of("txFeePerByte", 50L), definite.delta());

    // Each container indefinite on its own, then all three at once, then with an
    // indefinite-length ppupdate map inside.
    boolean[][] variants = {
      {true, false, false, false},
      {false, true, false, false},
      {false, false, true, false},
      {true, true, true, false},
      {true, true, true, true},
    };
    String[] names = {
      "indefinite outer map",
      "indefinite [proposals, epoch] array",
      "indefinite proposers map",
      "all three indefinite",
      "all three indefinite + indefinite ppupdate map",
    };
    for (int i = 0; i < variants.length; i++) {
      boolean[] v = variants[i];
      Decoded got = decodeAll(body(v[0], v[1], v[2], v[3]));
      assertEquals(definite.keys(), got.keys(), names[i] + ": same proposer count");
      assertEquals(definite.voteEpoch(), got.voteEpoch(), names[i] + ": same vote epoch");
      assertEquals(
          HexFormat.of().formatHex(PreConwayPParamUpdate.canonicalizeCbor(definite.winner())),
          HexFormat.of().formatHex(PreConwayPParamUpdate.canonicalizeCbor(got.winner())),
          names[i] + ": same quorum winner");
      assertEquals(definite.delta(), got.delta(), names[i] + ": same scalar delta");
    }
  }

  @Test
  void indefinitePpupdateMapYieldsTheSameScalarDelta() {
    Map<String, Long> definite =
        PreConwayPParamUpdate.scalarDelta(minFee50(false), Map.of(0, "txFeePerByte"));
    Map<String, Long> indefinite =
        PreConwayPParamUpdate.scalarDelta(minFee50(true), Map.of(0, "txFeePerByte"));
    assertEquals(Map.of("txFeePerByte", 50L), definite);
    assertEquals(definite, indefinite, "indefinite ppupdate map decodes like the definite one");
  }

  @Test
  void bodyWithoutKey6IsEmptyDefiniteOrIndefinite() {
    CborWriter definite = new CborWriter().writeMapHeader(1);
    definite.writeUInt(0).writeArrayHeader(0);
    assertTrue(
        PreConwayPParamUpdate.decode(definite.toByteArray()).isEmpty(),
        "definite body without key 6");
    CborWriter indefinite = new CborWriter().beginIndefiniteMap();
    indefinite.writeUInt(0).writeArrayHeader(0);
    indefinite.writeBreak();
    Optional<PreConwayPParamUpdate.Proposals> got =
        PreConwayPParamUpdate.decode(indefinite.toByteArray());
    assertTrue(got.isEmpty(), "indefinite body without key 6");
  }
}
