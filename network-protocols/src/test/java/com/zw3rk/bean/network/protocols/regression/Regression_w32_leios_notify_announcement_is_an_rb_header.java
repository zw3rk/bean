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
package com.zw3rk.bean.network.protocols.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import java.io.IOException;
import java.io.InputStream;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * Regression (Leios/Musashi w32): {@code MsgLeiosBlockAnnouncement} — LeiosNotify key 1, mux 18 —
 * changed shape in the w32 respin and bean's codec threw on every one of them.
 *
 * <p><b>The defect.</b> Pre-w32 the message was {@code [1, [ebHash: bytes32, ebSize: uint]]}.
 * In w32 it is {@code [1, [eraIdx: uint, #6.24(rbHeader)]]} — the <b>announcing ranking-block
 * header</b>, era-tagged exactly as ChainSync's {@code MsgRollForward} carries one. {@code
 * DemoLeiosNotify.decode} read element 0 of the inner array as the {@code ebHash} byte string and
 * raised {@code IllegalStateException: expected byte string (major 2) but found major 0} on the
 * era index. Nothing on the notify path catches that: {@code LeiosEbFollower.followIntoImpl} has
 * no per-message guard, and {@code LeiosFollowMain}'s notify thread catches {@code Throwable} and
 * <em>returns</em> — so the first announcement (roughly one per ranking block) permanently killed
 * bean's LeiosNotify consumer, ending EB-offer and committee-vote intake for the whole connection.
 *
 * <p><b>The fixture is live w32 wire</b>, captured 2026-08-20 from {@code
 * leios-node.play.dev.cardano.org:3001} (magic 164) as a verbatim LeiosNotify item:
 *
 * <ul>
 *   <li>{@code notify-w32-announcement-rb51942.cbor} — a key-1 message carrying the header of RB
 *       {@code blockNo=51942 slot=1126429}. Its Blake2b-256 {@code 008908c1…733dd2} is exactly the
 *       {@code announcing_rb_hash} the committee votes that followed it on the wire bound, and its
 *       {@code leios_announcement} {@code [659c6a28…56ce0, 46335]} is exactly the {@code
 *       MsgLeiosBlockOffer} that followed it — so the header really is the announcement.
 *   <li>{@code hdr-w32-rb51905-ns8-nil-announcement.cbor} — a live RollForward header whose {@code
 *       leios_announcement} is {@code nil}: the announce-nothing case the codec must also survive.
 * </ul>
 *
 * <p>Pinned bytes, not a live connection, so this still protects when the prototype net is down or
 * respun again.
 */
final class Regression_w32_leios_notify_announcement_is_an_rb_header {

  /** The announcing RB's header hash — the {@code rbHash} the live committee votes bound. */
  private static final String RB_HASH =
      "008908c1940f54b30aa5c22d053670abeaca76c8ebfa1b678c6886d981733dd2";

  /** The EB the announcing header announced — the {@code MsgLeiosBlockOffer} that followed. */
  private static final String ANNOUNCED_EB =
      "659c6a286cffe25ad0a187ee606f413a2fd912e2815488315009b4a34d556ce0";

  private static final long ANNOUNCED_EB_SIZE = 46_335;

  private static byte[] resource(String name) throws IOException {
    try (InputStream in =
        Regression_w32_leios_notify_announcement_is_an_rb_header.class.getResourceAsStream(
            "/leios/" + name)) {
      if (in == null) {
        throw new IllegalStateException("fixture " + name + " not found");
      }
      return in.readAllBytes();
    }
  }

  /** RED before the fix: {@code IllegalStateException: expected byte string … but found major 0}. */
  @Test
  void decodesTheW32AnnouncementAndRecoversTheAnnouncedEb() throws IOException {
    byte[] wire = resource("notify-w32-announcement-rb51942.cbor");

    DemoLeiosNotify.BlockAnnouncement a =
        assertInstanceOf(DemoLeiosNotify.BlockAnnouncement.class, DemoLeiosNotify.decode(wire));

    // (1) the message carries the announcing ranking-block header, verbatim.
    assertTrue(a.hasRbHeader(), "a w32 announcement carries the announcing RB header");
    BlockHeader rb = BlockHeader.decode(a.rbHeader());
    assertEquals(BlockHeader.DIJKSTRA_ERA, rb.eraIndex(), "the w32 tip is Dijkstra-era");
    assertEquals(51_942, rb.blockNo());
    assertEquals(1_126_429, rb.slot());
    assertTrue(rb.hasLeiosHeaderExtension(), "a w32 header_body is the 12-field Leios layout");

    // (2) its hash is the announcing_rb_hash the committee votes bind.
    assertEquals(RB_HASH, HexFormat.of().formatHex(rb.headerHash()));

    // (3) the (ebHash, ebSize) the pre-w32 pair used to carry is now leios_announcement.
    assertTrue(a.announcement().isPresent(), "this header announces an EB");
    assertEquals(ANNOUNCED_EB, HexFormat.of().formatHex(a.announcement().ebHash()));
    assertEquals(ANNOUNCED_EB_SIZE, a.announcement().ebSize());
  }

  /** The header is hashed, so re-encoding an announcement must return the wire bytes verbatim. */
  @Test
  void reEncodesTheW32AnnouncementByteIdentically() throws IOException {
    byte[] wire = resource("notify-w32-announcement-rb51942.cbor");
    assertArrayEquals(wire, DemoLeiosNotify.decode(wire).encode());
  }

  /** An announcing header with {@code leios_announcement = nil} announces nothing, and must not throw. */
  @Test
  void anAnnouncingHeaderThatAnnouncesNoEbDecodesToTheAbsentAnnouncement() throws IOException {
    byte[] ns8Header = resource("hdr-w32-rb51905-ns8-nil-announcement.cbor");
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(1).writeEncoded(ns8Header);

    DemoLeiosNotify.BlockAnnouncement a =
        assertInstanceOf(
            DemoLeiosNotify.BlockAnnouncement.class, DemoLeiosNotify.decode(w.toByteArray()));
    assertTrue(a.hasRbHeader());
    assertArrayEquals(ns8Header, a.rbHeader(), "the header is carried verbatim");
    assertFalse(a.announcement().isPresent(), "leios_announcement = nil ⇒ no announced EB");
    assertEquals(0, a.announcement().ebHash().length);
  }

  /** A peer still speaking the pre-w32 pair keeps decoding exactly as before. */
  @Test
  void thePreW32PairFormStillDecodes() {
    byte[] ebHash = Blake2b.hash256(new byte[] {1, 2, 3});
    var pair = new DemoLeiosNotify.BlockAnnouncement(new DemoLeiosNotify.Announcement(ebHash, 777));

    var back =
        assertInstanceOf(
            DemoLeiosNotify.BlockAnnouncement.class, DemoLeiosNotify.decode(pair.encode()));
    assertFalse(back.hasRbHeader(), "the pre-w32 form carries no header");
    assertArrayEquals(ebHash, back.announcement().ebHash());
    assertEquals(777, back.announcement().ebSize());
    assertEquals(pair, back, "the pre-w32 form round-trips unchanged");
  }

  /**
   * Blast-radius guard: the fix lives entirely in the Leios demo notify codec ({@code
   * DemoLeiosNotify} plus two additive readers on {@code DemoCbor}); {@code BlockHeader}, {@code
   * CborReader} and the consensus header validator are untouched, so bean's Praos header parsing —
   * the path the mainnet producer runs — decodes byte-for-byte as before. Pinned over the existing
   * non-Leios golden {@code blk-17246-conway.cbor} (a real Conway-arm block, the same golden the
   * body-hash regressions use): era arm, block number, slot, issuer identity and header hash.
   */
  @Test
  void conwayHeaderParsingIsUnaffected() throws IOException {
    BlockView v = BlockView.decode(resource("blk-17246-conway.cbor"));
    assertEquals(BlockView.CONWAY_BLOCK, v.eraIndex(), "the golden is a Conway-arm block");
    BlockHeader h = v.header();
    assertTrue(h.isConway(), "and its header parses as Conway");
    assertEquals(BlockHeader.CONWAY_ERA, h.eraIndex());
    assertEquals(17_246, h.blockNo());
    assertEquals(345_595, h.slot());
    assertEquals(28, h.issuerVkeyHash().length, "the issuer is still a Blake2b-224 pool id");
    assertEquals(
        "f6033a0714c8f2992dd4c8f14e3dc3729b113ff2390ed9ee033978df1cf61ddf",
        HexFormat.of().formatHex(h.headerHash()),
        "the Conway header hashes to exactly the id it did before the fix");
  }
}
