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
package com.zw3rk.bean.cbor;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.TxPartGrammar.Part;
import java.io.ByteArrayOutputStream;
import java.lang.foreign.MemorySegment;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * X23: certificate tag 19 ({@code bls_key_registration_cert}) is refused below decoder version 12.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}: Conway's certificate decoder dispatches tags 0 to
 * 6 to {@code shelleyTxCertDelegDecoder} / {@code poolTxCertDecoder} and from 7 to {@code
 * conwayTxCertDelegDecoder} ({@code eras/conway/impl/src/Cardano/Ledger/Conway/TxCert.hs:719-726}),
 * which reads tags 7 to 18 and ends in {@code k -> invalidKey k} ({@code :728-764}), so tag 19
 * fails the decode in every Conway transaction, and in a Conway block. The tag the relays run,
 * {@code cardano-ledger-conway-1.22.1.0}, has the same rule ({@code Conway/TxCert.hs:647-654,
 * :656-692}). No era of either tree decodes tag 19 (Dijkstra reuses {@code
 * conwayTxCertDelegDecoder}); at decoder version 12 bean keeps reading it, the Leios prototype
 * certificate the owner's Leios decisions cover.
 *
 * <p>The gate sits in the walk, which runs at the decoder version of every boundary (a wire
 * transaction, a block), next to the {@code leios_key} gate of tag 3 (Q2). Hand-built inputs.
 */
final class TxPartGrammarBlsKeyRegistrationTest {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] cat(byte[]... parts) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (byte[] p : parts) {
      out.write(p, 0, p.length);
    }
    return out.toByteArray();
  }

  private static byte[] bytes(int n) {
    byte[] head = n < 24 ? new byte[] {(byte) (0x40 | n)} : new byte[] {0x58, (byte) n};
    return cat(head, new byte[n]);
  }

  /** {@code [19, pool_keyhash, bls_pubkey, bls_possession_proof]}. */
  private static final byte[] WELL_FORMED =
      cat(HEX.parseHex("8413"), bytes(28), bytes(96), bytes(48));

  /** Tag 19 in each spelling and shape: the triple, indefinite, bare, short, wrong sizes. */
  private static final byte[][] TAG_19 = {
    WELL_FORMED,
    cat(HEX.parseHex("9f13"), bytes(28), bytes(96), bytes(48), HEX.parseHex("ff")),
    HEX.parseHex("8113"),
    HEX.parseHex("9f13ff"),
    cat(HEX.parseHex("8213"), bytes(28)),
    cat(HEX.parseHex("8513"), bytes(28), bytes(32), bytes(48), HEX.parseHex("09")),
    cat(HEX.parseHex("84" + "1813"), bytes(28), bytes(96), bytes(48)), // the tag in two bytes
  };

  /** {@code [4, pool_keyhash, epoch]}: a pool retirement, the control. */
  private static final byte[] RETIREMENT = cat(HEX.parseHex("8304"), bytes(28), HEX.parseHex("05"));

  /** A body {@code {0: [], 1: [], 2: 0, 4: certificates}}. */
  private static byte[] body(byte[]... certificates) {
    return cat(
        HEX.parseHex("a400800180020004"),
        new byte[] {(byte) (0x80 | certificates.length)},
        cat(certificates));
  }

  private static byte[] walk(byte[] part, int version) {
    return TxPartGrammar.readPart(new CborReader(MemorySegment.ofArray(part)), Part.BODY, version);
  }

  @Test
  void tag19IsRefusedBelowVersion12() {
    for (byte[] certificate : TAG_19) {
      for (byte[] body : new byte[][] {body(certificate), body(RETIREMENT, certificate)}) {
        for (int version : new int[] {2, 7, 8, 9, 10, 11}) {
          assertThrows(
              TxPartGrammar.Refused.class,
              () -> walk(body, version),
              "version " + version + ", " + HEX.formatHex(certificate, 0, 2));
        }
      }
    }
  }

  @Test
  void tag19IsReadFromVersion12() {
    for (byte[] certificate : TAG_19) {
      byte[] body = body(RETIREMENT, certificate);
      assertArrayEquals(body, walk(body, 12));
    }
  }

  /** The valid neighbour: another certificate is read at every version. */
  @Test
  void anotherCertificateIsReadAtEveryVersion() {
    byte[] body = body(RETIREMENT);
    for (int version : new int[] {2, 8, 9, 11, 12}) {
      assertArrayEquals(body, walk(body, version), "version " + version);
    }
  }

  @Test
  void normalizeNeverRefusesTag19() {
    // The version-neutral rewrite judges nothing: it serves parts a walk has already admitted.
    byte[] body = body(WELL_FORMED);
    assertSame(body, TxPartGrammar.normalize(body, Part.BODY));
  }
}
