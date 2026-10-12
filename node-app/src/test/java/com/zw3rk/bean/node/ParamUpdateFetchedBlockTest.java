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

import static com.zw3rk.bean.node.BlockFixtures.bodyHashOf;
import static com.zw3rk.bean.node.BlockFixtures.conwayBlock;
import static com.zw3rk.bean.node.BlockFixtures.conwayHeader;
import static com.zw3rk.bean.node.BlockFixtures.filled;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.Point;
import java.io.ByteArrayOutputStream;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * A fetched Conway block whose transaction holds a parameter-change proposal with a malformed
 * {@code protocol_param_update} is refused by the follow path's decode, as the Haskell decoder
 * refuses the block ({@code DecCBOR (PParamsUpdate era)}, {@code Core/PParams.hs:262-298} at {@code
 * a8202cd7f3}). The body hash is correct: the sender chose the header, so the hash proves nothing
 * about the update. The well-formed twin passes. Hand-built; the malformed updates mirror {@code
 * conway:protocol_param_update/invalid-zap-2/00079-3451817f7fff6d82} (a word past {@code Word16})
 * and {@code conway:protocol_param_update/invalid-zap-1/00079-fb53c9134cf5e6ff} (a ratio without
 * tag 30).
 */
final class ParamUpdateFetchedBlockTest {

  private static byte[] hex(String s) {
    return HexFormat.of().parseHex(s.replace(" ", ""));
  }

  private static byte[] cat(byte[]... parts) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (byte[] p : parts) {
      out.write(p, 0, p.length);
    }
    return out.toByteArray();
  }

  /** {@code [{0: [], 1: [], 2: 1, 20: [[1, account, [0, nil, update, nil], anchor]]}]}. */
  private static List<byte[]> segments(byte[] update) {
    byte[] body =
        cat(
            hex("81 a4 0080 0180 0201 1481 84 01"),
            hex("581d e0"),
            new byte[28],
            hex("8400f6"),
            update,
            hex("f6 82 60 5820"),
            new byte[32]);
    return List.of(body, hex("81a0"), hex("a0"), hex("80"));
  }

  private static byte[] block(List<byte[]> segs) {
    int size = segs.stream().mapToInt(s -> s.length).sum();
    return conwayBlock(conwayHeader(42, size, bodyHashOf(segs)), segs);
  }

  private static byte[] hashOf(List<byte[]> segs) {
    int size = segs.stream().mapToInt(s -> s.length).sum();
    return Blake2b.hash256(conwayHeader(42, size, bodyHashOf(segs)));
  }

  @Test
  void aFetchedBlockWithAMalformedUpdateIsRefusedAndTheWellFormedTwinIsNot() {
    Map<String, byte[]> cases = new LinkedHashMap<>();
    cases.put("good", hex("a1 02 1a00016000"));
    cases.put("key 4 = 65536", hex("a1 04 1a00010000"));
    cases.put("key 9 without tag 30", hex("a1 09 820102"));
    cases.put("key 18 language 256", hex("a1 12 a1 190100 80"));
    for (Map.Entry<String, byte[]> c : cases.entrySet()) {
      List<byte[]> segs = segments(c.getValue());
      byte[] raw = block(segs);
      byte[] hash = hashOf(segs);
      if (c.getKey().equals("good")) {
        assertEquals(
            1,
            NodeFollower.validateFetchedBlock(raw, hash, Point.at(42, hash))
                .body()
                .transactions()
                .size());
      } else {
        assertThrows(
            CborException.class,
            () -> NodeFollower.validateFetchedBlock(raw, hash, Point.at(42, hash)),
            c.getKey());
      }
    }
  }
}
