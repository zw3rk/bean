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
package com.zw3rk.bean.network.protocols.chainsync;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.chainsync.PraosHeaderCodec.Header;
import com.zw3rk.bean.network.protocols.chainsync.PraosHeaderCodec.Rules;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * rc-2026w49 header identity (ouroboros-leios {@code b7e5a9447}, cardano-ledger {@code 40ab7c15}
 * "Hash only header body and signature"): under {@link Rules#W49} a Dijkstra header hashes as
 * Blake2b-256 over the original {@code header_body} bytes followed by the raw KES signature — not
 * over the whole header as every earlier generation does. The header <em>bytes</em> are the w41
 * ones ({@link Rules#isLeiosRules}), so only the identity differs.
 */
final class Regression_w49_header_body_and_signature_hash {

  @AfterEach
  void restoreTheProcessRules() {
    PraosHeaderCodec.useRules(Rules.UP_TO_W36);
  }

  private static byte[] bs(int seed, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (seed + i);
    }
    return a;
  }

  private static byte[] enc(java.util.function.Consumer<CborWriter> item) {
    CborWriter w = new CborWriter();
    item.accept(w);
    return w.toByteArray();
  }

  private static byte[] bstr(byte[] b) {
    return enc(w -> w.writeBytes(b));
  }

  private static byte[] uint(long v) {
    return enc(w -> w.writeUInt(v));
  }

  /** A definite 12-field Dijkstra header body at protocol major 12, plus a 448-byte KES blob. */
  private static byte[] dijkstraHeader() {
    CborWriter body = new CborWriter();
    body.writeArrayHeader(12);
    body.writeEncoded(uint(1)); // block_number
    body.writeEncoded(uint(5000)); // slot
    body.writeEncoded(bstr(bs(1, 32))); // prev_hash
    body.writeEncoded(bstr(bs(2, 32))); // issuer_vkey
    body.writeEncoded(bstr(bs(3, 32))); // vrf_vkey
    body.writeEncoded(
        enc(
            w -> {
              w.writeArrayHeader(2);
              w.writeEncoded(bstr(bs(4, 64)));
              w.writeEncoded(bstr(bs(5, 80)));
            })); // vrf_result
    body.writeEncoded(uint(4)); // block_body_size
    body.writeEncoded(bstr(bs(5, 32))); // block_body_hash
    body.writeEncoded(
        enc(
            w -> {
              w.writeArrayHeader(4);
              w.writeEncoded(bstr(bs(6, 32)));
              w.writeEncoded(uint(0));
              w.writeEncoded(uint(0));
              w.writeEncoded(bstr(bs(7, 64)));
            })); // operational_cert
    body.writeEncoded(
        enc(
            w -> {
              w.writeArrayHeader(2);
              w.writeEncoded(uint(12));
              w.writeEncoded(uint(0));
            })); // header_version_info
    body.writeEncoded(enc(w -> w.writeBool(false))); // block_body_contains_leios_cert = false
    body.writeEncoded(
        enc(
            w -> {
              w.writeArrayHeader(2);
              w.writeEncoded(bstr(bs(8, 32)));
              w.writeEncoded(uint(123));
            })); // eb_references_announcement
    byte[] bodyBytes = body.toByteArray();
    CborWriter h = new CborWriter();
    h.writeArrayHeader(2);
    h.writeEncoded(bodyBytes);
    h.writeEncoded(bstr(bs(9, 448))); // body_signature
    return h.toByteArray();
  }

  private static BlockHeader dijkstra(byte[] rawHeader) {
    return new BlockHeader(
        BlockHeader.DIJKSTRA_ERA,
        1,
        5000,
        bs(1, 32),
        new byte[28],
        bs(3, 32),
        4,
        bs(5, 32),
        0,
        12,
        0,
        rawHeader);
  }

  /** (+) The pure function hashes body bytes followed by the signature. */
  @Test
  void w49HashIsBlake2bOverBodyFollowedBySignature() {
    byte[] body = bstr(bs(1, 32));
    byte[] sig = bs(9, 448);
    byte[] preimage = new byte[body.length + sig.length];
    System.arraycopy(body, 0, preimage, 0, body.length);
    System.arraycopy(sig, 0, preimage, body.length, sig.length);
    assertArrayEquals(Blake2b.hash256(preimage), PraosHeaderCodec.w49DijkstraHeaderHash(body, sig));
  }

  /** (+) A Dijkstra header's identity under W49 is the body-and-signature hash. */
  @Test
  void dijkstraHeaderHashUnderW49IsBodyAndSignature() {
    byte[] raw = dijkstraHeader();
    PraosHeaderCodec.useRules(Rules.W49);
    Header full =
        PraosHeaderCodec.read(
            new CborReader(MemorySegment.ofArray(raw)), BlockHeader.DIJKSTRA_ERA, Rules.W49);
    assertArrayEquals(
        PraosHeaderCodec.w49DijkstraHeaderHash(full.bodyBytes(), full.kesSignature()),
        dijkstra(raw).headerHash());
  }

  /** (−) The same bytes hash differently before W49 (whole-header hash). */
  @Test
  void dijkstraHeaderHashBeforeW49IsTheWholeHeader() {
    byte[] raw = dijkstraHeader();
    PraosHeaderCodec.useRules(Rules.W41);
    assertArrayEquals(Blake2b.hash256(raw), dijkstra(raw).headerHash());
    PraosHeaderCodec.useRules(Rules.W49);
    byte[] w49 = dijkstra(raw).headerHash();
    assertFalse(
        Arrays.equals(Blake2b.hash256(raw), w49),
        "W49 identity differs from the whole-header hash");
  }

  /** (+) The ChainStore/BlockFetch point hash follows the same W49 identity. */
  @Test
  void dijkstraPointHashUnderW49IsBodyAndSignature() {
    byte[] raw = dijkstraHeader();
    int dijkstraArm = com.zw3rk.bean.network.protocols.era.Era.DIJKSTRA.blockArm();
    PraosHeaderCodec.useRules(Rules.W49);
    assertArrayEquals(
        dijkstra(raw).headerHash(), EraHeaderPoint.fromSegwitHeader(dijkstraArm, raw).headerHash());
  }

  /** (−) The point hash is the whole-header hash before W49. */
  @Test
  void dijkstraPointHashBeforeW49IsTheWholeHeader() {
    byte[] raw = dijkstraHeader();
    int dijkstraArm = com.zw3rk.bean.network.protocols.era.Era.DIJKSTRA.blockArm();
    PraosHeaderCodec.useRules(Rules.W41);
    assertArrayEquals(
        Blake2b.hash256(raw), EraHeaderPoint.fromSegwitHeader(dijkstraArm, raw).headerHash());
  }

  /** (+) A Conway header's identity is the whole-header hash under every rules generation. */
  @Test
  void conwayHeaderHashIsWholeHeaderUnderEveryRules() {
    byte[] raw = dijkstraHeader();
    BlockHeader conway =
        new BlockHeader(
            BlockHeader.CONWAY_ERA,
            1,
            5000,
            bs(1, 32),
            new byte[28],
            bs(3, 32),
            4,
            bs(5, 32),
            0,
            12,
            0,
            raw);
    for (Rules rules : Rules.values()) {
      PraosHeaderCodec.useRules(rules);
      assertArrayEquals(Blake2b.hash256(raw), conway.headerHash(), rules.toString());
    }
  }
}
