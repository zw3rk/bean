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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * CN28: the Conway BBODY rule {@code HeaderProtVerTooHigh} (cardano-ledger {@code Conway/Rules/
 * Bbody.hs:296-318}): a header whose declared major exceeds the ledger major plus one is refused on
 * Mainnet, and on any network once the ledger major is 12 or more. The view is the Dijkstra
 * fixture re-labelled Conway: the rule reads only the header's slot and major.
 */
final class Regression_cn28_header_prot_ver_too_high {

  private static final Path RB_67555 =
      Path.of("src/test/resources/leios/rb-67555-dijkstra-nonseg-330tx.cbor");

  private static final int MAINNET = 1;
  private static final int TESTNET = 0;

  private static BlockView conwayView() throws Exception {
    return conwayView(-1);
  }

  /** The fixture re-labelled Conway, with the header's declared major replaced when {@code >= 0}. */
  private static BlockView conwayView(long major) throws Exception {
    BlockView d = BlockView.decode(BlockView.unwrapFetchedBlock(Files.readAllBytes(RB_67555)));
    BlockHeader h = d.header();
    BlockHeader header =
        major < 0
            ? h
            : new BlockHeader(
                h.eraIndex(),
                h.blockNo(),
                h.slot(),
                h.prevHash(),
                h.issuerVkeyHash(),
                h.vrfOutput(),
                h.bodySize(),
                h.bodyHash(),
                h.opcertCounter(),
                major,
                h.protocolMinor(),
                h.rawHeader());
    return new BlockView(BlockView.CONWAY_BLOCK, header, d.headerCbor(), d.bodySegments(), d.raw());
  }

  private static BlockValidator validator(int networkId, boolean enforce, long ledgerMajor) {
    BlockValidator v = new BlockValidator(null, null, networkId, enforce);
    v.setEnactedProtocolMajor(() -> (int) ledgerMajor);
    return v;
  }

  private static Point pointOf(BlockView view) {
    return Point.at(view.header().slot(), view.header().headerHash());
  }

  /** CN28 (-): on Mainnet a header major two above the ledger major is refused. */
  @Test
  void cn28_mainnetRefusesAHeaderMoreThanOneMajorAboveTheLedger() throws Exception {
    BlockView view = conwayView();
    long supplied = view.header().protocolMajor();
    assertTrue(supplied >= 11, "fixture header major " + supplied);
    ProtocolException refused =
        assertThrows(
            ProtocolException.class,
            () ->
                validator(MAINNET, true, supplied - 2)
                    .judgeHeaderProtVerTooHigh(view, pointOf(view)));
    assertTrue(refused.getMessage().contains("HeaderProtVerTooHigh"), refused.getMessage());
  }

  /** CN28 (+): a header at the ledger major, or one above it, is accepted. */
  @Test
  void cn28_headerAtOrOneAboveTheLedgerMajorIsAccepted() throws Exception {
    BlockView view = conwayView();
    long supplied = view.header().protocolMajor();
    assertDoesNotThrow(
        () -> validator(MAINNET, true, supplied).judgeHeaderProtVerTooHigh(view, pointOf(view)));
    assertDoesNotThrow(
        () ->
            validator(MAINNET, true, supplied - 1).judgeHeaderProtVerTooHigh(view, pointOf(view)));
  }

  /** CN28 regression: testnets signal freely below major 12; from 12 the rule binds everywhere. */
  @Test
  void cn28_testnetsAreExemptBelowMajor12AndBoundFrom12() throws Exception {
    BlockView signalling = conwayView(14);
    assertDoesNotThrow(
        () -> validator(TESTNET, true, 10).judgeHeaderProtVerTooHigh(signalling, pointOf(signalling)),
        "ledger major 10 on a testnet: the check is disabled (cardano-ledger #5763)");
    assertThrows(
        ProtocolException.class,
        () -> validator(TESTNET, true, 12).judgeHeaderProtVerTooHigh(signalling, pointOf(signalling)),
        "ledger major 12: header 14 > 13 is refused even on a testnet");
    assertDoesNotThrow(
        () -> validator(TESTNET, true, 12).judgeHeaderProtVerTooHigh(conwayView(13), pointOf(signalling)));
    BlockView view = conwayView();
    long supplied = view.header().protocolMajor();
    assertDoesNotThrow(
        () -> validator(MAINNET, false, supplied - 2).judgeHeaderProtVerTooHigh(view, pointOf(view)),
        "a monitoring validator logs and lets the block through");
  }
}
