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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.util.Arrays;
import java.util.List;

/**
 * Shared test fixtures for synthesising a minimal, body-hash-correct, genesis-linking empty Conway
 * block — a {@code [7, [header, ...segments]]} era-wrapped block whose header commits to the empty
 * body's hash so it passes {@link NodeFollower#validateFetchedBlock} (CONS-3). Used by the
 * block-lifecycle and performance-measurement tests; the per-block {@code slot} varies the header
 * hash so callers can build a stream of distinct blocks.
 */
final class BlockFixtures {

  private BlockFixtures() {}

  /** transaction_bodies=[] · transaction_witness_sets=[] · auxiliary_data_set={} · invalid_transactions=[]. */
  static final List<byte[]> EMPTY_BODY =
      List.of(
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0xA0},
          new byte[] {(byte) 0x80});

  /** block_body_hash = Blake2b256( || Blake2b256(segment_i) ). */
  static byte[] bodyHashOf(List<byte[]> segments) {
    byte[] concat = new byte[segments.size() * 32];
    for (int i = 0; i < segments.size(); i++) {
      System.arraycopy(Blake2b.hash256(segments.get(i)), 0, concat, i * 32, 32);
    }
    return Blake2b.hash256(concat);
  }

  static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A Conway header [header_body, kes_sig]; {@code slot} drives the header hash (filler elsewhere). */
  static byte[] conwayHeader(long slot, long bodySize, byte[] bodyHash) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1) // 0 block_number
        .writeUInt(slot) // 1 slot
        .writeNull() // 2 prev_hash
        .writeBytes(filled(32, 0x11)) // 3 issuer_vkey
        .writeBytes(filled(32, 0x22)) // 4 vrf_vkey
        .writeArrayHeader(2)
        .writeBytes(filled(64, 0x33))
        .writeBytes(filled(80, 0x44)) // 5 vrf_cert
        .writeUInt(bodySize) // 6 block_body_size
        .writeBytes(bodyHash) // 7 block_body_hash
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x55))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(filled(64, 0x66)) // 8 operational_cert
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0) // 9 [protocol_version]
        .writeBytes(filled(448, 0x77)) // body_signature
        .toByteArray();
  }

  /** An era-tagged Conway block {@code [7, [header, ...segments]]}. */
  static byte[] conwayBlock(byte[] header, List<byte[]> segments) {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(1 + segments.size())
            .writeEncoded(header);
    for (byte[] seg : segments) {
      w.writeEncoded(seg);
    }
    return w.toByteArray();
  }

  /** A decoded, body-hash-correct empty Conway block at {@code slot} (distinct slots → distinct hashes). */
  static NodeFollower.DecodedBlock decodedEmptyBlock(long slot) {
    byte[] header = conwayHeader(slot, 4, bodyHashOf(EMPTY_BODY));
    byte[] raw = conwayBlock(header, EMPTY_BODY);
    BlockView view = BlockView.decode(raw);
    return new NodeFollower.DecodedBlock(
        view, com.zw3rk.bean.ledger.conway.ConwayBlockBody.decode(view.bodySegments()));
  }
}
