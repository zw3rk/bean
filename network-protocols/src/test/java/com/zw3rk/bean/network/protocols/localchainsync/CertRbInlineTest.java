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
package com.zw3rk.bean.network.protocols.localchainsync;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.PraosHeaderCodec;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * rc-2026w44 N2C CertRB inlining ({@link CertRbInline}) against bytes written out by hand from
 * upstream's rule, not by bean's writer: {@code inlineCertifiedEbTxs} (ouroboros-consensus {@code
 * 2416493b}, {@code ChainSync/Server.hs:188-229}), {@code inlineLeiosClosure} ({@code
 * Shelley/Ledger/Leios.hs:254-261}) and the ledger encoders at cardano-ledger {@code 9df9f98c}
 * ({@code Dijkstra/BlockBody/Internal.hs:184-189}, {@code Dijkstra/Tx.hs:527-533}, {@code
 * Encoding/Encoder.hs:363-366, 433-443}, {@code EncCBOR.hs:477-485}, {@code Cardano/Node.hs:173,
 * 258-264}). Upstream has no Cardano golden for an inlined block: its tests use {@code
 * LeiosTestBlock} ({@code test/consensus-test/Test/Consensus/MiniProtocol/ChainSync/Server.hs}).
 * The cases mirror those tests (one block: not a CertRB, a CertRB, no announcement, undecodable,
 * closure missing).
 *
 * <p>The CertRB is the real magic-164 block 30708 (slot 664674), body {@code [[], cert, nil]}.
 */
final class CertRbInlineTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final Point POINT = Point.at(664674, new byte[] {7});
  private static final long ANNOUNCE_SLOT = 664_600;
  private static final byte[] EB_HASH = filled(32, 0xEB);

  @BeforeEach
  void liveHeaderRules() {
    PraosHeaderCodec.useRules(PraosHeaderCodec.Rules.W41); // the rules a W42 node arms
  }

  @AfterEach
  void restoreHeaderRules() {
    PraosHeaderCodec.useRules(PraosHeaderCodec.Rules.UP_TO_W36);
  }

  // ───────────────────────────────────── fixture pieces ──────────────────────────────────────

  private static byte[] resource(String name) throws IOException {
    try (InputStream in = CertRbInlineTest.class.getResourceAsStream("/leios/" + name)) {
      if (in == null) {
        throw new IllegalStateException("missing /leios/" + name);
      }
      return in.readAllBytes();
    }
  }

  /** The stored CertRB split by hand: {@code 82 08 82 <header> 83 80 <cert> f6}. */
  private record CertRb(byte[] stored, byte[] header, byte[] cert, byte[] prevHash) {}

  private static CertRb certRb() throws IOException {
    byte[] b = resource("magic164-certrb-664674.cbor");
    // body = 83 | 80 | 82 52 <18 signer bytes> 58 30 <48 signature bytes> | f6 = 73 bytes
    int bodyAt = b.length - 73;
    assertEquals("820882", HEX.formatHex(b, 0, 3), "[8, [header, body]]");
    assertEquals("8380", HEX.formatHex(b, bodyAt, bodyAt + 2), "body = [[], …");
    assertEquals("8252", HEX.formatHex(b, bodyAt + 2, bodyAt + 4), "cert = [signers(18), …");
    assertEquals("f6", HEX.formatHex(b, b.length - 1, b.length), "…, nil]");
    byte[] header = Arrays.copyOfRange(b, 3, bodyAt);
    byte[] cert = Arrays.copyOfRange(b, bodyAt + 2, b.length - 1);
    // prev_hash: field 2 of header_body (header = [header_body, kes_signature]).
    CborReader r = new CborReader(MemorySegment.ofArray(header));
    r.readArrayHeader();
    r.readArrayHeader();
    r.readUInt();
    r.readUInt();
    byte[] prev = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
    return new CertRb(b, header, cert, prev);
  }

  /** {@code [8, [header, body]]} around a hand-written body. */
  private static byte[] block(byte[] header, byte[] body) {
    return cat(hex("820882"), header, body);
  }

  /** A closure tx in the block format: {@code 84 {0: i} {} nil valid}. */
  private static byte[] tx(int i, boolean valid) {
    return cat(hex("84a100"), uint(i), hex("a0f6"), hex(valid ? "f5" : "f4"));
  }

  private static byte[] uint(int i) {
    return i < 24 ? new byte[] {(byte) i} : new byte[] {0x18, (byte) i};
  }

  private static List<byte[]> txs(int n) {
    List<byte[]> l = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      l.add(tx(i, true));
    }
    return l;
  }

  /** Records what it is asked; announces EB_HASH at ANNOUNCE_SLOT for {@code parent}. */
  private static final class Source implements CertRbInline.ClosureSource {
    final byte[] parent;
    final List<byte[]> closure;
    byte[] askedParent;
    long askedSlot = -1;
    byte[] askedEb;

    Source(byte[] parent, List<byte[]> closure) {
      this.parent = parent;
      this.closure = closure;
    }

    @Override
    public Optional<CertRbInline.Announcement> announcementOf(byte[] blockHash) {
      askedParent = blockHash.clone();
      return parent != null && Arrays.equals(parent, blockHash)
          ? Optional.of(new CertRbInline.Announcement(ANNOUNCE_SLOT, EB_HASH))
          : Optional.empty();
    }

    @Override
    public Optional<List<byte[]>> closure(long slot, byte[] ebHash, Point certRb) {
      assertSame(POINT, certRb, "asked for the CertRB being served");
      askedSlot = slot;
      askedEb = ebHash.clone();
      return slot == ANNOUNCE_SLOT && Arrays.equals(EB_HASH, ebHash)
          ? Optional.ofNullable(closure)
          : Optional.empty();
    }
  }

  /** A source that fails the test if asked: a non-CertRB must never be looked up. */
  private static final CertRbInline.ClosureSource NEVER_ASKED =
      new CertRbInline.ClosureSource() {
        @Override
        public Optional<CertRbInline.Announcement> announcementOf(byte[] blockHash) {
          throw new AssertionError("asked for an announcement of a block that is not a CertRB");
        }

        @Override
        public Optional<List<byte[]>> closure(long slot, byte[] ebHash, Point certRb) {
          throw new AssertionError("asked for a closure of a block that is not a CertRB");
        }
      };

  // ───────────────────────────────────────── positive ────────────────────────────────────────

  @Test
  void aCertRbIsSentWithItsEbTransactionsByteForByte() throws IOException {
    CertRb rb = certRb();
    Source source = new Source(rb.prevHash(), List.of(tx(0, true), tx(1, false)));

    byte[] served = CertRbInline.forServe(rb.stored(), POINT, source);

    // 82 08 | 82 header | 83 | 82 tx0 tx1 | cert | f6
    byte[] expected =
        cat(hex("8208"), hex("82"), rb.header(), hex("83"), hex("82"), tx(0, true), tx(1, false));
    expected = cat(expected, rb.cert(), hex("f6"));
    assertEquals(HEX.formatHex(expected), HEX.formatHex(served));
    assertArrayEquals(rb.prevHash(), source.askedParent, "the EB is the parent's announcement");
    assertEquals(ANNOUNCE_SLOT, source.askedSlot);
    assertArrayEquals(EB_HASH, source.askedEb);
    // The inlined block still reads as a non-segregated Dijkstra block with the same header.
    BlockView view = BlockView.decode(served);
    assertTrue(view.isNonSegregatedDijkstra());
    assertArrayEquals(rb.header(), view.headerCbor());
  }

  @Test
  void upTo23TransactionsAreADefiniteListAndMoreAnIndefiniteOne() throws IOException {
    CertRb rb = certRb();
    // 23: 0x97 (definite); 24: 0x9f … 0xff (encodeFoldableEncoder, lengthThreshold = 23).
    for (int n : new int[] {0, 1, 23, 24, 30}) {
      List<byte[]> closure = txs(n);
      byte[] served = CertRbInline.forServe(rb.stored(), POINT, new Source(rb.prevHash(), closure));
      byte[] list =
          n <= 23
              ? cat(new byte[] {(byte) (0x80 + n)}, cat(closure.toArray(byte[][]::new)))
              : cat(hex("9f"), cat(closure.toArray(byte[][]::new)), hex("ff"));
      byte[] expected = cat(hex("820882"), rb.header(), hex("83"), list, rb.cert(), hex("f6"));
      assertEquals(HEX.formatHex(expected), HEX.formatHex(served), n + " transactions");
    }
  }

  @Test
  void aNonCanonicalFramingIsWrittenAsTheLedgerWritesIt() throws IOException {
    CertRb rb = certRb();
    // A closure tx framed indefinite, and a stored body / certificate framed indefinite with a
    // non-minimal byte-string length: upstream decodes and re-encodes all of it.
    byte[] indefiniteTx = cat(hex("9fa100"), uint(5), hex("a0f6f4ff"));
    byte[] signers = Arrays.copyOfRange(rb.cert(), 2, 20); // the 18 bytes after 82 52
    byte[] signature = Arrays.copyOfRange(rb.cert(), 22, 70); // the 48 bytes after 58 30
    byte[] looseCert = cat(hex("9f5812"), signers, hex("5830"), signature, hex("ff"));
    byte[] looseBody = cat(hex("9f9fff"), looseCert, hex("f6ff"));
    byte[] stored = cat(hex("9f089f"), rb.header(), looseBody, hex("ffff"));

    byte[] served =
        CertRbInline.forServe(stored, POINT, new Source(rb.prevHash(), List.of(indefiniteTx)));

    byte[] expected =
        cat(hex("820882"), rb.header(), hex("8381"), tx(5, false), rb.cert(), hex("f6"));
    assertEquals(HEX.formatHex(expected), HEX.formatHex(served));
  }

  @Test
  void aPerasCertificateIsKept() throws IOException {
    CertRb rb = certRb();
    byte[] stored = block(rb.header(), cat(hex("8380"), rb.cert(), hex("43010203")));
    byte[] served =
        CertRbInline.forServe(stored, POINT, new Source(rb.prevHash(), List.of(tx(0, true))));
    assertEquals(
        HEX.formatHex(
            cat(hex("820882"), rb.header(), hex("8381"), tx(0, true), rb.cert(), hex("43010203"))),
        HEX.formatHex(served));
  }

  // ─────────────────────────────────────── as stored ─────────────────────────────────────────

  @Test
  void aBlockThatIsNotACertRbIsSentAsStored() throws IOException {
    CertRb rb = certRb();
    byte[] uncertified = block(withCertFlag(rb.header(), false), hex("8380f6f6"));
    assertSame(uncertified, CertRbInline.forServe(uncertified, POINT, NEVER_ASKED));

    byte[] conway = BlockView.unwrapFetchedBlock(resource("blk-17246-conway.cbor"));
    assertSame(conway, CertRbInline.forServe(conway, POINT, NEVER_ASKED));

    byte[] notABlock = hex("abcd");
    assertSame(notABlock, CertRbInline.forServe(notABlock, POINT, NEVER_ASKED));
  }

  // ─────────────────────────────────────── refusals ──────────────────────────────────────────

  @Test
  void throwsIfTheBlockBeforeAnnouncedNoEb() throws IOException {
    CertRb rb = certRb();
    CertRbWithoutEbTxs e =
        assertThrows(
            CertRbWithoutEbTxs.class,
            () -> CertRbInline.forServe(rb.stored(), POINT, new Source(null, txs(1))));
    assertEquals(CertRbWithoutEbTxs.Reason.NO_ANNOUNCEMENT, e.reason());
    assertSame(POINT, e.point());
  }

  @Test
  void throwsIfTheStoredCertRbDoesNotDecode() throws IOException {
    CertRb rb = certRb();
    Source source = new Source(rb.prevHash(), txs(1));
    for (byte[] stored :
        List.of(
            // the w35 four-field body [invalid, txs, cert, peras]
            block(rb.header(), cat(hex("84f680"), rb.cert(), hex("f6"))),
            // a body that is not a record
            block(rb.header(), hex("a0")),
            // bytes after the block
            cat(rb.stored(), hex("00")),
            // a certificate that is not [signers, signature]
            block(rb.header(), hex("83808140f6")))) {
      CertRbWithoutEbTxs e =
          assertThrows(
              CertRbWithoutEbTxs.class, () -> CertRbInline.forServe(stored, POINT, source));
      assertEquals(CertRbWithoutEbTxs.Reason.UNDECODABLE, e.reason(), HEX.formatHex(stored));
      assertEquals(-1, source.askedSlot, "decoded before the closure is looked up");
    }
    // Upstream checks the announcement first (Server.hs:207-208).
    CertRbWithoutEbTxs first =
        assertThrows(
            CertRbWithoutEbTxs.class,
            () ->
                CertRbInline.forServe(
                    block(rb.header(), hex("a0")), POINT, new Source(null, null)));
    assertEquals(CertRbWithoutEbTxs.Reason.NO_ANNOUNCEMENT, first.reason());
  }

  @Test
  void throwsIfTheEbTransactionsAreNotHeld() throws IOException {
    CertRb rb = certRb();
    CertRbWithoutEbTxs e =
        assertThrows(
            CertRbWithoutEbTxs.class,
            () -> CertRbInline.forServe(rb.stored(), POINT, new Source(rb.prevHash(), null)));
    assertEquals(CertRbWithoutEbTxs.Reason.EB_TXS_UNAVAILABLE, e.reason());
    assertSame(POINT, e.point());
  }

  @Test
  void throwsIfAnEbTransactionDoesNotDecode() throws IOException {
    CertRb rb = certRb();
    for (byte[] bad :
        List.of(
            hex("83a0a0f6"), // the mempool format, no is_valid
            hex("84a0a0f6f6"), // is_valid not a bool
            hex("8480a0f6f5"), // body not a map
            cat(tx(0, true), hex("00")))) { // trailing bytes
      CertRbWithoutEbTxs e =
          assertThrows(
              CertRbWithoutEbTxs.class,
              () ->
                  CertRbInline.forServe(
                      rb.stored(), POINT, new Source(rb.prevHash(), List.of(tx(1, true), bad))));
      assertEquals(CertRbWithoutEbTxs.Reason.EB_TXS_UNAVAILABLE, e.reason(), HEX.formatHex(bad));
    }
  }

  // ───────────────────────────────────────── helpers ─────────────────────────────────────────

  /** {@code header} with {@code block_body_contains_leios_cert} (field 10) set to {@code cert}. */
  private static byte[] withCertFlag(byte[] header, boolean cert) {
    CborReader r = new CborReader(MemorySegment.ofArray(header));
    r.readArrayHeader();
    r.readArrayHeader();
    for (int i = 0; i < 10; i++) {
      r.skipValue();
    }
    byte[] copy = header.clone();
    int at = (int) r.position();
    assertTrue((copy[at] & 0xFF) == 0xF4 || (copy[at] & 0xFF) == 0xF5, "field 10 is the flag");
    copy[at] = (byte) (cert ? 0xF5 : 0xF4);
    return copy;
  }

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

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
