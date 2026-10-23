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
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.consensus.BlockForge;
import com.zw3rk.bean.consensus.CandidateFragment;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Regression (CBOR dataset triage, cluster header-decoder-skips-fields), the multi-peer admission
 * point: a hand-built header goes through {@code BlockHeader.decode} on the ChainSync wire form and
 * then {@code CandidateFragment.extend} with the production verifier ({@code
 * PeerHeaderValidator.forSnapshot}), the pair of calls {@code MultiPeerFollower} makes for a
 * RollForward. Cryptography is valid (bean's test keys); no input comes from the dataset.
 *
 * <p>(+) A header whose body is not canonical (a {@code slot} with a nine-byte head), carrying the
 * signature of the canonical body, is admitted: every Haskell node verifies the re-encoding. (−) A
 * chunked {@code issuer_vkey} (mirrors {@code conway:header/invalid-zap-0/00001-56f2f2e4c1c116eb}),
 * an indefinite {@code vrf_result} and protocol major 14 are refused by the decoder before the
 * validator is reached, though each is signed. (+) A Dijkstra announcing header with protocol minor
 * 2^31, a valid {@code Word32}, yields its announcement.
 */
final class Regression_cbd_header_admission {

  private static final HexFormat HEX = HexFormat.of();
  private static final long SLOT = 5000;
  private static final byte[] NONCE = fill(32, 4);
  private static final byte[] PREV = fill(32, 0x20);

  private static byte[] cat(byte[]... parts) {
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    for (byte[] p : parts) {
      o.writeBytes(p);
    }
    return o.toByteArray();
  }

  private static byte[] hex(String s) {
    return HEX.parseHex(s);
  }

  private static byte[] head(int major, long n) {
    int m = major << 5;
    if (n < 24) {
      return new byte[] {(byte) (m | n)};
    }
    if (n < 256) {
      return new byte[] {(byte) (m | 24), (byte) n};
    }
    if (n < 65536) {
      return new byte[] {(byte) (m | 25), (byte) (n >> 8), (byte) n};
    }
    return new byte[] {
      (byte) (m | 26), (byte) (n >> 24), (byte) (n >> 16), (byte) (n >> 8), (byte) n
    };
  }

  private static byte[] wide(long n) {
    byte[] b = new byte[9];
    b[0] = 0x1b;
    for (int i = 0; i < 8; i++) {
      b[1 + i] = (byte) (n >>> (56 - 8 * i));
    }
    return b;
  }

  private static byte[] uint(long n) {
    return head(0, n);
  }

  private static byte[] bstr(byte[] b) {
    return cat(head(2, b.length), b);
  }

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  private static byte[] chunked(byte[] b) {
    int h = b.length / 2;
    return cat(
        hex("5f"),
        bstr(java.util.Arrays.copyOfRange(b, 0, h)),
        bstr(java.util.Arrays.copyOfRange(b, h, b.length)),
        hex("ff"));
  }

  private static String genesisJson(String resource) throws Exception {
    try (InputStream in = Regression_cbd_header_admission.class.getResourceAsStream(resource)) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  /** A fresh fragment anchored at {@link #PREV} with the production per-peer validator. */
  private static CandidateFragment fragment() throws Exception {
    PraosParams praos =
        PraosParams.resolve(
            164L,
            Optional.of(
                ShelleyGenesis.parse(genesisJson("/genesis/leios-164-shelley-genesis.json"))));
    PraosNonces seed =
        new PraosNonces(
            new Nonce(NONCE), Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL);
    // CON3-3: an explicitly supplied EMPTY snapshot distribution is settled and in force, so it
    // would refuse every header here by issuer-absence. This test's subject is CBOR decode
    // parity (canonical vs non-canonical framing), not leadership — so no snapshot epoch is
    // wired (-1L): the header epoch never matches, leadership is skipped exactly as before,
    // and only the decoder plus the sigma-independent chain judge.
    PeerHeaderValidator v =
        PeerHeaderValidator.forSnapshot(
            seed,
            0L,
            Map.of(),
            -1L,
            new PoolDistribution(List.of(), 0L),
            EpochSchedule.fromGenesis(21_600L),
            praos);
    return new CandidateFragment(PREV, v, 108);
  }

  /** The multi-peer pair of calls: BlockHeader.decode, then CandidateFragment.extend. */
  private static String admit(byte[] header) throws Exception {
    try {
      byte[] ns8 = cat(hex("8206d818"), bstr(header));
      BlockHeader decoded = BlockHeader.decode(ns8);
      return fragment().extend(decoded) ? "ADMITTED" : "REFUSED";
    } catch (CborException refusedByTheDecoder) {
      return "DECODE_REFUSED";
    }
  }

  private static String admitDijkstra(byte[] header) throws Exception {
    try {
      byte[] ns8 = cat(hex("8207d818"), bstr(header));
      BlockHeader decoded = BlockHeader.decode(ns8);
      return fragment().extend(decoded) ? "ADMITTED" : "REFUSED";
    } catch (CborException refusedByTheDecoder) {
      return "DECODE_REFUSED";
    }
  }

  @Test
  void admissionFollowsTheHaskellDecoder() throws Exception {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(fill(Sum6Kes.SEED_SIZE, 1));
    byte[] kesVkey = Sum6Kes.verificationKey(kes);
    byte[] coldSecret = fill(Ed25519.SECRET_KEY_SIZE, 2);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    Vrf.KeyPair vrf = Vrf.keypairFromSeed(fill(Vrf.SEED_SIZE, 3));
    OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 0, 0);
    BlockForge.VrfCert cert = BlockForge.evaluateVrf(SLOT, NONCE, vrf.secretKey());

    byte[] f0 = uint(1);
    byte[] f1 = uint(SLOT);
    byte[] f2 = bstr(PREV);
    byte[] f3 = bstr(coldVkey);
    byte[] f4 = bstr(vrf.verificationKey());
    byte[] f5 = cat(hex("82"), bstr(cert.output()), bstr(cert.proof()));
    byte[] f6 = uint(4);
    byte[] f7 = bstr(fill(32, 0x40));
    byte[] f8 =
        cat(hex("84"), bstr(opcert.hotKesVKey()), uint(0), uint(0), bstr(opcert.coldSignature()));
    byte[] f9 = cat(hex("82"), uint(10), uint(0));

    byte[] canonBody = cat(hex("8a"), f0, f1, f2, f3, f4, f5, f6, f7, f8, f9);
    byte[] canonSig = Sum6Kes.sign(kes, 0, canonBody);
    byte[] nonCanonicalSlot = cat(hex("8a"), f0, wide(SLOT), f2, f3, f4, f5, f6, f7, f8, f9);
    byte[] chunkedIssuer = cat(hex("8a"), f0, f1, f2, chunked(coldVkey), f4, f5, f6, f7, f8, f9);
    byte[] indefiniteVrf =
        cat(
            hex("8a"),
            f0,
            f1,
            f2,
            f3,
            f4,
            cat(hex("9f"), bstr(cert.output()), bstr(cert.proof()), hex("ff")),
            f6,
            f7,
            f8,
            f9);
    byte[] majorFourteen =
        cat(hex("8a"), f0, f1, f2, f3, f4, f5, f6, f7, f8, cat(hex("82"), uint(14), uint(0)));

    assertEquals("ADMITTED", admit(cat(hex("82"), canonBody, bstr(canonSig))), "the control");
    assertEquals(
        "ADMITTED",
        admit(cat(hex("82"), nonCanonicalSlot, bstr(canonSig))),
        "a non-canonical body, signed over its canonical form");
    for (byte[] body : List.of(chunkedIssuer, indefiniteVrf, majorFourteen)) {
      assertEquals(
          "DECODE_REFUSED",
          admit(cat(hex("82"), body, bstr(Sum6Kes.sign(kes, 0, body)))),
          "a signed header the Haskell decoder refuses is refused by the decoder");
    }

    byte[] ann = cat(hex("82"), bstr(fill(32, 0x70)), uint(1000));
    byte[] announcingMinor0 =
        cat(
            hex("8c"),
            f0,
            f1,
            f2,
            f3,
            f4,
            f5,
            f6,
            f7,
            f8,
            cat(hex("82"), uint(12), uint(0)),
            hex("f4"),
            ann);
    byte[] announcingMinor2p31 =
        cat(
            hex("8c"),
            f0,
            f1,
            f2,
            f3,
            f4,
            f5,
            f6,
            f7,
            f8,
            cat(hex("82"), uint(12), hex("1a80000000")),
            hex("f4"),
            ann);
    for (byte[] body : List.of(announcingMinor0, announcingMinor2p31)) {
      byte[] header = cat(hex("82"), body, bstr(Sum6Kes.sign(kes, 0, body)));
      assertEquals("ADMITTED", admitDijkstra(header), "an announcing Dijkstra header");
      assertNotNull(
          EbFoldingBlockSink.decodeHeaderAnnouncement(header),
          "its Leios announcement is kept, whatever the protocol minor");
    }
  }
}
