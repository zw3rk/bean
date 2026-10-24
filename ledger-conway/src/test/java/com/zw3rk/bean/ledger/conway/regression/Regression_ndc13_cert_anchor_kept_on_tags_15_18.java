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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.ConwayEncoders;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * NDC-13. The certificate decoder read the {@code StrictMaybe Anchor} of {@code
 * resign_committee_cold} (tag 15) and {@code update_drep} (tag 18), range-checked it and dropped
 * it, so a typed {@link Cert.ResignColdCommittee} / {@link Cert.UpdateDRep} could not be written
 * back and seven valid {@code certificate} samples of the CBOR dataset stayed un-re-encoded. The
 * model now keeps the anchor ({@code Optional<Anchor>}); the parse order and every check are
 * unchanged, so no verdict moves.
 *
 * <p>Upstream is cardano-ledger {@code a8202cd7f3} {@code eras/conway/impl/src/Cardano/Ledger/
 * Conway/TxCert.hs:587-589, :653-657, :669-673} ({@code ConwayResignCommitteeColdKey cred
 * (StrictMaybe Anchor)}, {@code ConwayUpdateDRep cred (StrictMaybe Anchor)}); {@code
 * cardano-ledger-conway-1.22.1.0} the same at {@code :587-614}.
 *
 * <p>The inputs mirror the shapes of the dataset's valid {@code certificate} samples {@code
 * 00001-3c454b125be2e776}, {@code 00005-66cf5cffec17f775}, {@code 00015-96ec90908a74e2ed}, {@code
 * 00022-4fe8fb9013da01da}, {@code 00024-ef2aaecfb7005401}, {@code 00026-47c9455879682ab2} and
 * {@code 00032-41ea4047c0895365} (tag 15 or 18, a nil anchor, definite and indefinite framing, key
 * and script credentials) without containing their bytes.
 */
final class Regression_ndc13_cert_anchor_kept_on_tags_15_18 {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] hex(String s) {
    return HEX.parseHex(s);
  }

  private static byte[] cat(byte[]... parts) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (byte[] p : parts) {
      out.writeBytes(p);
    }
    return out.toByteArray();
  }

  private static byte[] h28(int b) {
    byte[] h = new byte[28];
    Arrays.fill(h, (byte) b);
    return h;
  }

  private static byte[] h32(int b) {
    byte[] h = new byte[32];
    Arrays.fill(h, (byte) b);
    return h;
  }

  /** {@code [kind, h28]}, definite. */
  private static byte[] cred(int kind, int b) {
    return cat(hex("820" + kind), new CborWriter().writeBytes(h28(b)).toByteArray());
  }

  /** {@code [url, hash32]}. */
  private static byte[] anchor(String url, int b) {
    return new CborWriter().writeArrayHeader(2).writeText(url).writeBytes(h32(b)).toByteArray();
  }

  /** A standalone transaction whose body holds the one certificate. */
  private static byte[] txWithCert(byte[] cert) {
    return cat(hex("84" + "a4008001800200" + "04" + "81"), cert, hex("a0f5f6"));
  }

  private static Cert decodeOnly(byte[] cert) {
    List<Cert> certs =
        ConwayTx.decodeConwayTransaction(txWithCert(cert)).body().certificates().certs();
    assertEquals(1, certs.size());
    return certs.get(0);
  }

  private static Optional<Cert.Anchor> anchorOf(Cert c) {
    return switch (c) {
      case Cert.ResignColdCommittee r -> r.anchor();
      case Cert.UpdateDRep u -> u.anchor();
      default -> throw new AssertionError(c);
    };
  }

  // ---- + : the anchor is kept, and the certificate is written back from the model -------------

  @Test
  void aPresentAnchorIsKeptAndTheCertificateRoundTripsByteForByte() {
    for (String tag : List.of("0f", "12")) {
      for (int kind : new int[] {0, 1}) {
        byte[] canonical = cat(hex("83" + tag), cred(kind, 0x21), anchor("https://a/b", 0x22));
        Cert c = decodeOnly(canonical);
        assertEquals(Optional.of(new Cert.Anchor("https://a/b", h32(0x22))), anchorOf(c), tag);
        assertArrayEquals(canonical, ConwayEncoders.certificate(c), tag + "/" + kind);
      }
    }
  }

  @Test
  void aNilAnchorIsKeptAsAbsentAndWrittenBackAsNil() {
    for (String tag : List.of("0f", "12")) {
      byte[] canonical = cat(hex("83" + tag), cred(1, 0x23), hex("f6"));
      Cert c = decodeOnly(canonical);
      assertEquals(Optional.empty(), anchorOf(c), tag);
      assertArrayEquals(canonical, ConwayEncoders.certificate(c), tag);
    }
  }

  @Test
  void theIndefiniteShapesOfTheCorpusComeOutDefiniteWithTheSameModel() {
    // 9f TAG cred f6 ff ; TAG-array(3) with an indefinite credential ; both nested forms
    List<byte[]> samples =
        List.of(
            cat(hex("9f12"), cred(0, 0x31), hex("f6ff")),
            cat(hex("9f0f"), cred(1, 0x32), hex("f6ff")),
            cat(hex("830f"), hex("9f01581c"), h28(0x33), hex("ff"), hex("f6")),
            cat(hex("8312"), hex("9f00581c"), h28(0x34), hex("ff"), hex("f6")),
            cat(hex("9f12"), hex("9f00581c"), h28(0x35), hex("ff"), hex("f6ff")));
    for (byte[] sample : samples) {
      Cert c = decodeOnly(sample);
      assertEquals(Optional.empty(), anchorOf(c), HEX.formatHex(sample));
      byte[] written = ConwayEncoders.certificate(c);
      assertEquals(0x83, written[0] & 0xff, "a definite three-element record");
      assertFalse(Arrays.equals(sample, written), "the sample's framing is not echoed");
      // writing the model again from the written bytes is a fixed point
      assertArrayEquals(written, ConwayEncoders.certificate(decodeOnly(written)));
    }
  }

  // ---- - : a different anchor is a different certificate; the verdict did not move -------------

  @Test
  void aDifferentAnchorWritesDifferentBytes() {
    for (String tag : List.of("0f", "12")) {
      byte[] a =
          ConwayEncoders.certificate(decodeOnly(cat(hex("83" + tag), cred(0, 1), anchor("u", 1))));
      byte[] otherUrl =
          ConwayEncoders.certificate(decodeOnly(cat(hex("83" + tag), cred(0, 1), anchor("v", 1))));
      byte[] otherHash =
          ConwayEncoders.certificate(decodeOnly(cat(hex("83" + tag), cred(0, 1), anchor("u", 2))));
      byte[] nil =
          ConwayEncoders.certificate(decodeOnly(cat(hex("83" + tag), cred(0, 1), hex("f6"))));
      for (byte[] other : List.of(otherUrl, otherHash, nil)) {
        assertFalse(Arrays.equals(a, other), tag);
      }
    }
  }

  @Test
  void anAnchorTheDecoderRefusedIsStillRefused() {
    // an anchor url over 128 bytes (BaseTypes.hs:679-686) and a 31-byte data hash: the anchor is
    // read and range-checked exactly as before it was kept
    String longUrl = "x".repeat(129);
    for (String tag : List.of("0f", "12")) {
      assertThrows(
          RuntimeException.class,
          () -> decodeOnly(cat(hex("83" + tag), cred(0, 1), anchor(longUrl, 1))));
      byte[] shortHash =
          new CborWriter()
              .writeArrayHeader(2)
              .writeText("u")
              .writeBytes(new byte[31])
              .toByteArray();
      assertThrows(
          RuntimeException.class, () -> decodeOnly(cat(hex("83" + tag), cred(0, 1), shortHash)));
    }
  }

  @Test
  void theAnchorIsNotPartOfTheCredentialTheCertificateAuthorizes() {
    // the keys the certificate needs a witness for are unchanged by keeping the anchor
    byte[] withAnchor = txWithCert(cat(hex("8312"), cred(0, 0x41), anchor("u", 1)));
    byte[] withNil = txWithCert(cat(hex("8312"), cred(0, 0x41), hex("f6")));
    Credential key = Credential.keyHash(h28(0x41));
    for (byte[] tx : List.of(withAnchor, withNil)) {
      Cert c = ConwayTx.decodeConwayTransaction(tx).body().certificates().certs().get(0);
      assertEquals(key, ((Cert.UpdateDRep) c).drep());
    }
  }
}
