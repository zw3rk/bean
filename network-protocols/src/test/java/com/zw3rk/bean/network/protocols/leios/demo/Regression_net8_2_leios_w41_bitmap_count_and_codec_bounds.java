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
package com.zw3rk.bean.network.protocols.leios.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * NET8-2: the W41 Leios demo codecs enforce peer-declared shapes. Pre-fix, the W41 {@code
 * MsgLeiosBlockTxs} skipped the tx-count/bitmap-popcount check, and the point, vote, EB reference
 * and block-offer decoders accepted whatever lengths the peer declared — a malicious peer could
 * smuggle mismatched or oversized values past the codec.
 */
final class Regression_net8_2_leios_w41_bitmap_count_and_codec_bounds {

  private static final HexFormat HEX = HexFormat.of();

  /** {@code [9, h'AB..AB']} (slot 9, 32 bytes of {@code 0xAB}). */
  private static final String POINT_HEX = "8209" + "5820" + "ab".repeat(32);

  /** {@code {_ 0 => 0xC000000000000000}}: chunk 0 selects indices 0 and 1. */
  private static final String BITMAPS_TWO_HEX = "bf" + "00" + "1bc000000000000000" + "ff";

  /** {@code {_ 0 => 0x8000000000000000}}: chunk 0 selects only index 0. */
  private static final String BITMAPS_ONE_HEX = "bf" + "00" + "1b8000000000000000" + "ff";

  private static final String TWO_TXS_HEX = "82" + "420102" + "4103";

  private static byte[] bytes(String hex) {
    return HEX.parseHex(hex);
  }

  private static DemoLeiosFetch fetch(String hex, WireGeneration wire) {
    return DemoLeiosFetch.decode(new DemoCbor(bytes(hex)), wire);
  }

  private static DemoLeiosNotify notify(String hex, WireGeneration wire) {
    return DemoLeiosNotify.decode(new DemoCbor(bytes(hex)), wire);
  }

  /** (+) A W41 {@code MsgLeiosBlockTxs} whose tx count matches the bitmap popcount decodes. */
  @Test
  void w41BlockTxsWithMatchingBitmapCountDecodes() {
    DemoLeiosFetch got =
        fetch("8404" + POINT_HEX + BITMAPS_TWO_HEX + TWO_TXS_HEX, WireGeneration.W41);
    assertTrue(got instanceof DemoLeiosFetch.BlockTxs, "expected BlockTxs, got " + got);
    assertEquals(2, ((DemoLeiosFetch.BlockTxs) got).txs().size());
  }

  /**
   * (−) A W41 {@code MsgLeiosBlockTxs} with 2 txs but only 1 selected index is refused. Pre-fix the
   * W41 arm called the unchecked reader and decoded it.
   */
  @Test
  void w41BlockTxsWithMismatchedBitmapCountIsRefused() {
    assertThrows(
        IllegalStateException.class,
        () -> fetch("8404" + POINT_HEX + BITMAPS_ONE_HEX + TWO_TXS_HEX, WireGeneration.W41),
        "tx count must equal the bitmap-selected count");
  }

  /** (+) A well-formed point decodes. */
  @Test
  void wellFormedPointDecodes() {
    DemoPoint p = DemoPoint.decode(new DemoCbor(bytes(POINT_HEX)));
    assertEquals(9L, p.slot());
    assertEquals(32, p.ebHash().length);
  }

  /** (−) A 3-element point is refused. Pre-fix the extra element was silently ignored. */
  @Test
  void threeElementPointIsRefused() {
    assertThrows(
        IllegalStateException.class,
        () -> DemoPoint.decode(new DemoCbor(bytes("8309" + "5820" + "ab".repeat(32) + "00"))));
  }

  /** (−) A point with a 3-byte hash is refused. Pre-fix it decoded. */
  @Test
  void shortHashPointIsRefused() {
    assertThrows(
        IllegalStateException.class,
        () -> DemoPoint.decode(new DemoCbor(bytes("8209" + "43010203"))));
  }

  private static final String RB32_HEX = "5820" + "cd".repeat(32);
  private static final String SIG48_HEX = "5830" + "ef".repeat(48);

  private static String voteMsg(String voteItemHex) {
    return "8207" + "81" + voteItemHex;
  }

  /** (+) A well-formed vote decodes. */
  @Test
  void wellFormedVoteDecodes() {
    DemoLeiosNotify got = notify(voteMsg("83" + RB32_HEX + "05" + SIG48_HEX), WireGeneration.W41);
    assertTrue(got instanceof DemoLeiosNotify.Votes, "expected Votes, got " + got);
    List<DemoLeiosNotify.Vote> votes = ((DemoLeiosNotify.Votes) got).votes();
    assertEquals(1, votes.size());
    assertEquals(5, votes.get(0).voterId());
  }

  /** (−) A vote with a 2-element body is refused. Pre-fix the arity was ignored. */
  @Test
  void twoElementVoteIsRefused() {
    // A trailing 48-byte string follows so the pre-fix reader (which ignores the arity) finds a
    // "signature" and decodes — only the arity check refuses it.
    assertThrows(
        IllegalStateException.class,
        () -> notify(voteMsg("82" + RB32_HEX + "05") + SIG48_HEX, WireGeneration.W41),
        "a vote must have exactly 3 elements");
  }

  /** (−) A vote with a 3-byte rbHash is refused. */
  @Test
  void shortRbHashVoteIsRefused() {
    assertThrows(
        IllegalStateException.class,
        () -> notify(voteMsg("83" + "43010203" + "05" + SIG48_HEX), WireGeneration.W41));
  }

  /** (−) A vote with voterId 2^16 is refused. Pre-fix it decoded as voter 65536. */
  @Test
  void outOfRangeVoterIdIsRefused() {
    assertThrows(
        IllegalStateException.class,
        () -> notify(voteMsg("83" + RB32_HEX + "1a00010000" + SIG48_HEX), WireGeneration.W41));
  }

  /** (−) A vote with a 3-byte signature is refused. */
  @Test
  void shortSignatureVoteIsRefused() {
    assertThrows(
        IllegalStateException.class,
        () -> notify(voteMsg("83" + RB32_HEX + "05" + "43010203"), WireGeneration.W41));
  }

  /** (+) A block offer with a Word32 size decodes. */
  @Test
  void wellFormedBlockOfferDecodes() {
    DemoLeiosNotify got = notify("8305" + POINT_HEX + "191000", WireGeneration.W41);
    assertTrue(got instanceof DemoLeiosNotify.BlockOffer, "expected BlockOffer, got " + got);
    assertEquals(4096L, ((DemoLeiosNotify.BlockOffer) got).ebSize());
  }

  /** (−) A block offer with a 2^32 size is refused. Pre-fix it decoded. */
  @Test
  void oversizedBlockOfferIsRefused() {
    assertThrows(
        IllegalStateException.class,
        () -> notify("8305" + POINT_HEX + "1b0000000100000000", WireGeneration.W41));
  }

  /** (+) An EB reference block with a Word32 size decodes. */
  @Test
  void wellFormedBlockReferenceDecodes() {
    DemoLeiosFetch got =
        fetch("8202" + "a1" + "5820" + "11".repeat(32) + "1864", WireGeneration.W41);
    assertTrue(got instanceof DemoLeiosFetch.Block, "expected Block, got " + got);
    assertEquals(100L, ((DemoLeiosFetch.Block) got).references().get(0).txSize());
  }

  /** (−) An EB reference with a 2^32 size is refused. Pre-fix it decoded. */
  @Test
  void oversizedBlockReferenceSizeIsRefused() {
    assertThrows(
        IllegalStateException.class,
        () ->
            fetch(
                "8202" + "a1" + "5820" + "11".repeat(32) + "1b0000000100000000",
                WireGeneration.W41));
  }
}
