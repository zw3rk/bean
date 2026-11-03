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
package com.zw3rk.bean.consensus.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.LeiosHeaderMode;
import com.zw3rk.bean.consensus.PraosHeader;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.leios.LeiosCert;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (Leios-testnet respin, WP6) — the <b>EB announce arm</b>: header field 11 {@code
 * leios_announcement = [announced_eb(hash32), announced_eb_size(uint32)] / nil} was hard-coded nil
 * (pre-#115), so bean could never put an EB on-chain. A v2 (12-field-header) NON-certifying forge
 * now consults the {@link ForgeLoop.LeiosAnnounceSource} — which forges the EB from the mempool
 * overflow and persists it before the header diffuses — and embeds its {@code [hash, size]}
 * verbatim; the v1 legacy path never consults it, and no overflow ⇒ nil.
 *
 * <p>A certifying forge announces too (the w28 cert XOR announce shortcut is retired upstream,
 * ouroboros-consensus leios-prototype eb760ad93, NodeKernel/Forge.hs:794-836): it asks the source's
 * certifying entry, never the plain overflow entry, and its body stays certificate-only.
 */
final class Regression_respin_announce_arm {

  private static final long SLOTS_PER_KES_PERIOD = 129_600;
  private static final int DIJKSTRA_MAJOR = 12;
  private static final byte[] NONCE = bytes(4, 32);

  @Test
  void v2NonCertifyingForgeEmbedsTheAnnouncement(@TempDir Path dir) throws IOException {
    ForgeLoop loop = dijkstraLoop(dir, LeiosHeaderMode.V2);
    byte[] ebHash = bytes(0x70, 32);
    byte[] announcement =
        new CborWriter().writeArrayHeader(2).writeBytes(ebHash).writeUInt(1082).toByteArray();
    loop.setLeiosAnnounceSource(slot -> Optional.of(announcement));

    ForgeLoop.Forged rb = loop.forgeSlot(100, NONCE, Ratio.of(1, 1), Ratio.of(1, 1)).orElseThrow();
    PraosHeader header = PraosHeader.decode(rb.header());
    assertFalse(header.leiosCertified(), "announcing, not certifying");
    assertArrayEquals(
        announcement,
        header.leiosAnnouncement().orElseThrow(),
        "header field 11 carries the announcement verbatim");
    // And it decodes as [announced_eb(32), announced_eb_size].
    CborReader r = new CborReader(MemorySegment.ofArray(header.leiosAnnouncement().get()));
    assertEquals(2, r.readArrayHeader());
    assertArrayEquals(ebHash, r.readByteString().toArray(ValueLayout.JAVA_BYTE));
    assertEquals(1082, r.readUInt());
  }

  @Test
  void certifyingForgeAlsoAnnouncesAnEbAndKeepsTheCertOnlyBody(@TempDir Path dir)
      throws IOException {
    // magic-164 2026-11-02/03: every Haskell certifying RB announced a fresh EB, bean's none. The
    // certifying forge asks the certifying entry (with the parent it certifies), never the plain
    // overflow entry, embeds the cert AND the announcement, and still carries no transaction.
    ForgeLoop loop = dijkstraLoop(dir, LeiosHeaderMode.V2);
    ForgeLoop.Forged parent =
        loop.forgeSlot(100, NONCE, Ratio.of(1, 1), Ratio.of(1, 1)).orElseThrow();
    byte[] certBytes =
        new LeiosCert(LeiosCert.bitfield(3, List.of(0, 1, 2)), bytes(9, 48)).encode();
    loop.setLeiosCertifySource((slot, parentHash, parentSlot) -> Optional.of(certBytes));
    byte[] announcement =
        new CborWriter()
            .writeArrayHeader(2)
            .writeBytes(bytes(0x40, 32))
            .writeUInt(77)
            .toByteArray();
    AtomicInteger plainConsults = new AtomicInteger();
    AtomicReference<byte[]> certifiedParent = new AtomicReference<>();
    AtomicBoolean committed = new AtomicBoolean();
    loop.setLeiosAnnounceSource(
        ForgeLoop.LeiosAnnounceSource.transactional(
            slot -> {
              plainConsults.incrementAndGet();
              return Optional.empty();
            },
            (slot, parentHash) -> {
              certifiedParent.set(parentHash);
              return Optional.of(
                  new ForgeLoop.LeiosAnnouncement(
                      announcement, () -> committed.set(true), () -> {}));
            }));

    ForgeLoop.Forged certRb =
        loop.forgeSlot(120, NONCE, Ratio.of(1, 1), Ratio.of(1, 1)).orElseThrow();
    PraosHeader header = PraosHeader.decode(certRb.header());
    assertTrue(header.leiosCertified(), "certifying");
    assertArrayEquals(
        announcement, header.leiosAnnouncement().orElseThrow(), "and announcing its own EB");
    assertEquals(0, certRb.txCount(), "the certifying body carries no transaction");
    assertArrayEquals(parent.hash(), certifiedParent.get(), "asked with the certified parent");
    assertEquals(0, plainConsults.get(), "the plain overflow entry is not consulted");
    assertTrue(committed.get(), "the appended certifying RB commits its EB reservation");
  }

  @Test
  void aFailingCertifyingEntryCostsTheEbNotTheCertifyingRb(@TempDir Path dir) throws IOException {
    // Review item 2: the certificate is one-shot (only this child can carry it), so an exception
    // while building the new EB must leave a cert-only RB with a nil announcement.
    ForgeLoop loop = dijkstraLoop(dir, LeiosHeaderMode.V2);
    loop.forgeSlot(100, NONCE, Ratio.of(1, 1), Ratio.of(1, 1)).orElseThrow(); // the parent
    byte[] certBytes =
        new LeiosCert(LeiosCert.bitfield(3, List.of(0, 1, 2)), bytes(9, 48)).encode();
    loop.setLeiosCertifySource((slot, parentHash, parentSlot) -> Optional.of(certBytes));
    loop.setLeiosAnnounceSource(
        ForgeLoop.LeiosAnnounceSource.transactional(
            slot -> Optional.empty(),
            (slot, parentHash) -> {
              throw new IllegalStateException("synthetic EB build failure");
            }));

    ForgeLoop.Forged certRb =
        loop.forgeSlot(120, NONCE, Ratio.of(1, 1), Ratio.of(1, 1)).orElseThrow();
    PraosHeader header = PraosHeader.decode(certRb.header());
    assertTrue(header.leiosCertified(), "the certificate is still forged");
    assertTrue(header.leiosAnnouncement().isEmpty(), "and no EB is announced");
  }

  @Test
  void certifyingForgeWithoutACertifyingEntryAnnouncesNothing(@TempDir Path dir)
      throws IOException {
    // A plain functional source (byte-only fixtures) has no certifying entry: nil, as before.
    ForgeLoop loop = dijkstraLoop(dir, LeiosHeaderMode.V2);
    loop.forgeSlot(100, NONCE, Ratio.of(1, 1), Ratio.of(1, 1)).orElseThrow(); // the parent
    byte[] certBytes =
        new LeiosCert(LeiosCert.bitfield(3, List.of(0, 1, 2)), bytes(9, 48)).encode();
    loop.setLeiosCertifySource((slot, parentHash, parentSlot) -> Optional.of(certBytes));
    AtomicInteger announceConsults = new AtomicInteger();
    loop.setLeiosAnnounceSource(
        slot -> {
          announceConsults.incrementAndGet();
          return Optional.of(
              new CborWriter()
                  .writeArrayHeader(2)
                  .writeBytes(bytes(1, 32))
                  .writeUInt(1)
                  .toByteArray());
        });

    ForgeLoop.Forged certRb =
        loop.forgeSlot(120, NONCE, Ratio.of(1, 1), Ratio.of(1, 1)).orElseThrow();
    PraosHeader header = PraosHeader.decode(certRb.header());
    assertTrue(header.leiosCertified());
    assertTrue(header.leiosAnnouncement().isEmpty(), "no certifying entry ⇒ nil announcement");
    assertEquals(0, announceConsults.get(), "the plain overflow entry is not consulted");
  }

  @Test
  void noOverflowAndLegacyV1StayNil(@TempDir Path dir) throws IOException {
    // Empty source (no overflow) ⇒ nil announcement.
    ForgeLoop v2 = dijkstraLoop(dir.resolve("v2"), LeiosHeaderMode.V2);
    v2.setLeiosAnnounceSource(slot -> Optional.empty());
    ForgeLoop.Forged plain = v2.forgeSlot(100, NONCE, Ratio.of(1, 1), Ratio.of(1, 1)).orElseThrow();
    assertTrue(PraosHeader.decode(plain.header()).leiosAnnouncement().isEmpty());

    // The v1 (10-field) legacy path never consults the source at all.
    AtomicInteger consults = new AtomicInteger();
    ForgeLoop v1 = dijkstraLoop(dir.resolve("v1"), LeiosHeaderMode.V1);
    v1.setLeiosAnnounceSource(
        slot -> {
          consults.incrementAndGet();
          return Optional.empty();
        });
    v1.forgeSlot(100, NONCE, Ratio.of(1, 1), Ratio.of(1, 1)).orElseThrow();
    assertEquals(0, consults.get(), "the v1 legacy path never consults the announce source");
  }

  @Test
  void successfulAppendCommitsAnnouncementReservation(@TempDir Path dir) throws IOException {
    ForgeLoop loop = dijkstraLoop(dir, LeiosHeaderMode.V2);
    AtomicBoolean committed = new AtomicBoolean();
    AtomicBoolean aborted = new AtomicBoolean();
    byte[] announcement =
        new CborWriter()
            .writeArrayHeader(2)
            .writeBytes(bytes(0x30, 32))
            .writeUInt(36)
            .toByteArray();
    loop.setLeiosAnnounceSource(
        ForgeLoop.LeiosAnnounceSource.transactional(
            slot ->
                Optional.of(
                    new ForgeLoop.LeiosAnnouncement(
                        announcement, () -> committed.set(true), () -> aborted.set(true)))));

    assertTrue(loop.forgeSlot(100, NONCE, Ratio.ONE, Ratio.ONE).isPresent());
    assertTrue(committed.get(), "a linked announcing RB commits its reservation");
    assertFalse(aborted.get(), "finally cannot abort an already-committed reservation");
  }

  @Test
  void bodyTooLargeAbortsAnnouncementReservation(@TempDir Path dir) throws IOException {
    ForgeLoop loop = dijkstraLoop(dir, LeiosHeaderMode.V2);
    loop.setMaxBlockBodySizeSupplier(() -> 1);
    AtomicBoolean committed = new AtomicBoolean();
    AtomicBoolean aborted = new AtomicBoolean();
    byte[] announcement =
        new CborWriter()
            .writeArrayHeader(2)
            .writeBytes(bytes(0x31, 32))
            .writeUInt(36)
            .toByteArray();
    loop.setLeiosAnnounceSource(
        ForgeLoop.LeiosAnnounceSource.transactional(
            slot ->
                Optional.of(
                    new ForgeLoop.LeiosAnnouncement(
                        announcement, () -> committed.set(true), () -> aborted.set(true)))));

    assertTrue(loop.forgeSlot(100, NONCE, Ratio.ONE, Ratio.ONE).isEmpty());
    assertFalse(committed.get(), "a rejected body never commits its reservation");
    assertTrue(aborted.get(), "every post-announcement pre-append failure releases reservation");
  }

  // ---- helpers ---------------------------------------------------------------------------------

  private static ForgeLoop dijkstraLoop(Path dir, LeiosHeaderMode mode) throws IOException {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kes);
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    Vrf.KeyPair vrf = Vrf.keypairFromSeed(bytes(3, Vrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 0, 0);
    com.zw3rk.bean.storage.ChainDb chainDb =
        new com.zw3rk.bean.storage.ChainDb(
            new com.zw3rk.bean.storage.ImmutableDb(dir.resolve("immutable")), 2160);
    ForgeLoop loop =
        new ForgeLoop(chainDb, vrf, coldVkey, opcert, kes, SLOTS_PER_KES_PERIOD, DIJKSTRA_MAJOR, 0);
    loop.setLeiosHeaderMode(mode);
    return loop;
  }

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }
}
