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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.NonSegregatedBlockBody;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.blockfetch.DijkstraNonSegregatedBody;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * LF4, rc-2026w41 step 7b: the two BBODY rules the w41 ledger adds, judged at the fetch boundary
 * ({@link BlockValidator#judgeBlockBodySize}) for a Dijkstra block under {@link
 * LeiosPrototype#W41}, and only there.
 *
 * <ul>
 *   <li><b>{@code HeaderProtVerTooLow}</b> — cardano-ledger {@code 505fa722} (rc-2026w41), {@code
 *       eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Bbody.hs:366-378}: after the body size
 *       ({@code :362}) and the body hash ({@code :364}), the header's {@code
 *       highest_supported_major_version} must be {@code >=} the major of the ledger's current
 *       protocol parameters, else BBODY fails with tag 6 ({@code :128}).
 *   <li><b>{@code PerasCertValidationFailed}</b> — {@code Rules/Bbody.hs:396-400} with {@code
 *       validatePerasCert _ _ _ = False} ({@code BlockBody/Internal.hs:246}): a block whose {@code
 *       peras_certificate} is not {@code nil} fails.
 * </ul>
 *
 * The pin ({@code a8202cd7f3}) and the relays ({@code cardano-ledger-conway-1.22.1.0}) have
 * neither: no {@code HeaderProtVerTooLow} at all, and {@code validatePerasCert} returns {@code
 * True} ({@code BlockBody/Internal.hs:241} at the pin, {@code
 * libs/cardano-ledger-core/.../BaseTypes.hs:1039} at the relays), as at the Leios testnet's {@code
 * d93c6546} ({@code Internal.hs:241}). So W36 and W35 keep accepting both.
 */
final class Regression_lf4_w41_bbody_rules {

  private static final Path RB_67555 =
      Path.of("src/test/resources/leios/rb-67555-dijkstra-nonseg-330tx.cbor");

  /** A {@code PerasCert}: a newtype over a byte string ({@code BlockBody/Internal.hs:222-224}). */
  private static final byte[] PERAS_CERT = {0x43, 0x01, 0x02, 0x03};

  /** (−) W41: a header major one below the ledger's major is refused (HeaderProtVerTooLow). */
  @Test
  void w41RefusesAHeaderMajorOneBelowTheLedgerMajor() throws Exception {
    BlockView view = genuine();
    BlockValidator validator = enforcing(LeiosPrototype.W41, view.header().protocolMajor() + 1);

    ProtocolException refused =
        assertThrows(
            ProtocolException.class, () -> validator.judgeBlockBodySize(view, pointOf(view)));

    assertTrue(refused.getMessage().contains("HeaderProtVerTooLow"), refused.getMessage());
    long major = view.header().protocolMajor();
    String failure =
        HexFormat.of().formatHex(new BlockValidator.HeaderProtVerTooLow(major, major + 1).toCbor());
    assertTrue(refused.getMessage().contains(failure), refused.getMessage());
  }

  /**
   * The tag-6 bytes, {@code [6, [supplied, expected]]}: {@code Sum HeaderProtVerTooLow 6 !> To mm}
   * ({@code Bbody.hs:128} at {@code 505fa722}) over {@code Rec Mismatch !> To supplied !> To
   * expected} ({@code BaseTypes.hs:861-866}), hand-assembled here, and read back by the decoder
   * route ({@code Bbody.hs:143}, {@code BaseTypes.hs:868-873}).
   */
  @Test
  void headerProtVerTooLowEncodesAsTagSixOverTheMismatch() {
    BlockValidator.HeaderProtVerTooLow twelveUnderThirteen =
        new BlockValidator.HeaderProtVerTooLow(12, 13);
    assertArrayEquals(
        HexFormat.of().parseHex("8206820c0d"), twelveUnderThirteen.toCbor(), "[6, [12, 13]]");
    assertEquals(
        twelveUnderThirteen,
        BlockValidator.HeaderProtVerTooLow.fromCbor(HexFormat.of().parseHex("8206820c0d")));

    BlockValidator.HeaderProtVerTooLow widest =
        new BlockValidator.HeaderProtVerTooLow(0xFFFF_FFFFL, 0);
    assertArrayEquals(HexFormat.of().parseHex("8206821affffffff00"), widest.toCbor());
    assertEquals(widest, BlockValidator.HeaderProtVerTooLow.fromCbor(widest.toCbor()));
  }

  /** (−) The decoder refuses what upstream's refuses; the record refuses a non-Word32 value. */
  @Test
  void headerProtVerTooLowRefusesOtherShapes() {
    for (String bad : new String[] {"8205820c0d", "8306820c0d00", "8206830c0d00", "8206820c0d00"}) {
      assertThrows(
          RuntimeException.class,
          () -> BlockValidator.HeaderProtVerTooLow.fromCbor(HexFormat.of().parseHex(bad)),
          bad);
    }
    assertThrows(
        IllegalArgumentException.class,
        () ->
            BlockValidator.HeaderProtVerTooLow.fromCbor(
                HexFormat.of().parseHex("8206821b000000010000000000")));
    assertThrows(
        IllegalArgumentException.class, () -> new BlockValidator.HeaderProtVerTooLow(1L << 32, 12));
  }

  /** (+) W41: a header major equal to the ledger's major passes. */
  @Test
  void w41AcceptsAHeaderMajorEqualToTheLedgerMajor() throws Exception {
    BlockView view = genuine();
    BlockValidator validator = enforcing(LeiosPrototype.W41, view.header().protocolMajor());

    assertDoesNotThrow(() -> validator.judgeBlockBodySize(view, pointOf(view)));
  }

  /** (−) W41: a block carrying a Peras certificate is refused (PerasCertValidationFailed). */
  @Test
  void w41RefusesABlockCarryingAPerasCertificate() throws Exception {
    BlockView view = withPerasCertificate(genuine());
    BlockValidator validator = enforcing(LeiosPrototype.W41, view.header().protocolMajor());

    ProtocolException refused =
        assertThrows(
            ProtocolException.class, () -> validator.judgeBlockBodySize(view, pointOf(view)));

    assertTrue(refused.getMessage().contains("PerasCertValidationFailed"), refused.getMessage());
  }

  /** (+) W36 is unchanged: neither rule exists there, so both blocks pass. */
  @Test
  void w36KeepsAcceptingBoth() throws Exception {
    BlockView view = genuine();
    BlockValidator validator = enforcing(LeiosPrototype.W36, view.header().protocolMajor() + 1);

    assertDoesNotThrow(() -> validator.judgeBlockBodySize(view, pointOf(view)));
    BlockView peras = withPerasCertificate(view);
    assertDoesNotThrow(() -> validator.judgeBlockBodySize(peras, pointOf(peras)));
  }

  /** (+) A monitoring validator logs a W41 violation and lets the block through, as for phase-1. */
  @Test
  void aMonitoringValidatorDoesNotReject() throws Exception {
    BlockView view = withPerasCertificate(genuine());
    BlockValidator validator = new BlockValidator(null, null, -1, false);
    validator.setLeiosPrototype(LeiosPrototype.W41);
    long major = view.header().protocolMajor() + 1;
    validator.setEnactedProtocolMajor(() -> (int) major);

    assertDoesNotThrow(() -> validator.judgeBlockBodySize(view, pointOf(view)));
  }

  private static BlockValidator enforcing(LeiosPrototype generation, long ledgerMajor) {
    BlockValidator validator = new BlockValidator(null, null, -1, true);
    validator.setLeiosPrototype(generation);
    validator.setEnactedProtocolMajor(() -> (int) ledgerMajor);
    return validator;
  }

  private static BlockView genuine() throws Exception {
    BlockView view = BlockView.decode(BlockView.unwrapFetchedBlock(Files.readAllBytes(RB_67555)));
    assertTrue(view.isNonSegregatedDijkstra(), "67555 is a non-segregated Dijkstra block");
    return view;
  }

  /** The same block with its {@code peras_certificate} slot filled; nothing else differs. */
  private static BlockView withPerasCertificate(BlockView view) {
    NonSegregatedBlockBody body = NonSegregatedBlockBody.decode(view.bodySegments().get(0));
    byte[] withPeras =
        DijkstraNonSegregatedBody.serializeW36(
            body.transactions(), body.leiosCertificate(), Optional.of(PERAS_CERT));
    return new BlockView(
        view.eraIndex(), view.header(), view.headerCbor(), List.of(withPeras), view.raw());
  }

  private static Point pointOf(BlockView view) {
    return Point.at(view.header().slot(), view.header().headerHash());
  }
}
