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
package com.zw3rk.bean.ledger.conway.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.cbor.TxPartGrammar;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A Dijkstra pool registration carrying the CIP-0164 {@code leios_key} slot ({@code [3,
 * pool_id, vrf_hash, [bls_vkey, bls_pop], …]}, the W49 {@code [bstr192, bstr96]} form) must be
 * projected at decoder version 12 — the version {@code LedgerAccountingProvider}
 * derives from the block's protocol major — and the identical certificate must still be refused
 * under Conway (majors 9/10, decoder version 9), where the token after {@code vrf_keyhash} is the
 * pledge. Preview slot 131761875 wedged on exactly this shape: the block decoded at 12, then
 * {@code LedgerTransactionProjection} re-framed the body at the hardcoded Conway version 9.
 */
final class Regression_dijkstra_leios_key_projection {

  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;
  private static final long POOL_DEPOSIT = 500_000_000L;
  private static final long FEE = 10L;
  private static final long FUNDING = 3_000_000_000L;
  private static final long EPOCH = 42L;

  private static final byte[] FUNDING_TX = filled(32, 0x19);
  private static final byte[] OPERATOR = filled(28, 0xD2);
  private static final byte[] VRF = filled(32, 0x44);
  private static final byte[] BLS_VKEY = filled(192, 0xBB);
  private static final byte[] BLS_POP = filled(96, 0xCC);

  @BeforeEach
  void armW49() {
    LeiosPrototype.resetForTesting();
    LeiosPrototype.arm(LeiosPrototype.W49);
  }

  @AfterEach
  void reset() {
    LeiosPrototype.resetForTesting();
  }

  /** (+) Dijkstra major 12: the 11-element registration projects, and its key is captured. */
  @Test
  void dijkstraBodyWithLeiosKeyProjectsAtVersion12() {
    byte[] body = body(true);
    int version = TxEnvelope.decoderVersionFor(12);
    assertEquals(12, version);

    LedgerTransactionProjection.TransactionView view =
        assertDoesNotThrow(
            () ->
                LedgerTransactionProjection.fromBody(
                    body, true, LedgerStateEventProjection.BodyFormat.CONWAY, version));
    assertArrayEquals(ConwayTx.txId(body), view.txId());
    assertEquals(1, view.inputs().size());

    // The provider's exact sequence (decodeBody, then fromDecodedBody at the block's version):
    Transaction decoded = ConwayTx.decodeBody(body, false);
    assertDoesNotThrow(() -> LedgerTransactionProjection.fromDecodedBody(decoded, body, true, 12));
    // The verdict reader at 12 reads the 11-element certificate at its exact size too.
    assertDoesNotThrow(
        () -> ConwayTx.decodeBody(body, false, ConwayTx.BodyLevel.TOP_LEVEL, 12));

    // The single-pass auxiliary decode captures the key verbatim onto the pool parameters.
    LedgerAccountingProvider.AuxiliaryEffects auxiliary =
        LedgerAccountingProvider.decodeAuxiliarySinglePass(
            TxPartGrammar.normalize(body, TxPartGrammar.Part.BODY), 12, false);
    List<StakeDelegationCerts.PoolRegistration> pools =
        auxiliary.stakeCertificates().poolRegistrations();
    assertEquals(1, pools.size());
    PoolParameters.BlsKey key = pools.getFirst().params().blsKey().orElseThrow();
    assertArrayEquals(BLS_VKEY, key.publicKey());
    assertArrayEquals(BLS_POP, key.possessionProof());
  }

  /** (+) The state-event and governance projections frame a Dijkstra body at 12 as well. */
  @Test
  void dijkstraBodyProjectsThroughStateAndGovernanceAtVersion12() {
    byte[] body = body(true);
    LedgerStateEventProjection.Events events =
        assertDoesNotThrow(
            () ->
                LedgerStateEventProjection.fromBody(
                    body, true, LedgerStateEventProjection.BodyFormat.CONWAY, 12));
    assertEquals(1, events.pool().size());
    assertDoesNotThrow(
        () ->
            LedgerGovernanceProjection.fromBody(
                body, true, LedgerStateEventProjection.BodyFormat.CONWAY, 12));
  }

  /** (−) Conway majors 9 and 10: the identical body is still refused at decoder version 9. */
  @Test
  void conwayBodyWithLeiosKeyIsStillRefused() {
    byte[] body = body(true);
    for (int major : new int[] {9, 10}) {
      int version = TxEnvelope.decoderVersionFor(major);
      assertEquals(9, version);
      TxPartGrammar.Refused refused =
          assertThrows(
              TxPartGrammar.Refused.class,
              () ->
                  LedgerTransactionProjection.fromBody(
                      body, true, LedgerStateEventProjection.BodyFormat.CONWAY, version),
              "major " + major);
      assertTrue(refused.getMessage().contains("leios_key"), refused.getMessage());
    }
    // The Conway-default entry (no version) keeps the same strictness.
    assertThrows(
        TxPartGrammar.Refused.class,
        () ->
            LedgerTransactionProjection.fromBody(
                body, true, LedgerStateEventProjection.BodyFormat.CONWAY));
  }

  /** (+) The legacy 10-element registration (no slot) reads at both versions. */
  @Test
  void legacyPoolRegistrationWithoutLeiosKeyReadsAtBothVersions() {
    byte[] body = body(false);
    for (int version : new int[] {9, 12}) {
      assertDoesNotThrow(
          () ->
              LedgerTransactionProjection.fromBody(
                  body, true, LedgerStateEventProjection.BodyFormat.CONWAY, version),
          "version " + version);
    }
    LedgerAccountingProvider.AuxiliaryEffects auxiliary =
        LedgerAccountingProvider.decodeAuxiliarySinglePass(
            TxPartGrammar.normalize(body, TxPartGrammar.Part.BODY), 12, false);
    assertTrue(
        auxiliary.stakeCertificates().poolRegistrations().getFirst().params().blsKey().isEmpty());
  }

  /** (+) Segment splitting follows the version: at 12 the Dijkstra body is kept whole. */
  @Test
  void segmentHelpersFollowTheDecoderVersion() {
    byte[] body = body(true);
    byte[] segment =
        new CborWriter().writeArrayHeader(1).writeEncoded(body).toByteArray();
    assertArrayEquals(body, ConwayTx.rawBodies(segment, 12).getFirst());
    assertThrows(TxPartGrammar.Refused.class, () -> ConwayTx.rawBodies(segment));
    assertDoesNotThrow(() -> ConwayTx.decodeAuxiliaryDataSet(new byte[] {(byte) 0xa0}, 12));
    // A segregated block's segments project at 12 (witness sets: one empty set; aux: empty map).
    List<byte[]> segments =
        List.of(
            segment,
            new CborWriter().writeArrayHeader(1).writeMapHeader(0).toByteArray(),
            new byte[] {(byte) 0xa0},
            new CborWriter().writeArrayHeader(0).toByteArray());
    assertEquals(
        1, LedgerTransactionProjection.fromBlockSegments(segments, 12).size());
    assertThrows(
        TxPartGrammar.Refused.class, () -> LedgerTransactionProjection.fromBlockSegments(segments));
  }

  /** (+) End to end: a Dijkstra (major 12) block carrying the registration applies. */
  @Test
  void dijkstraBlockWithLeiosKeyAppliesThroughTheProvider() {
    LedgerAccountingProvider provider = provider();
    LedgerAccountingProvider.ApplyResult applied =
        assertDoesNotThrow(
            () -> provider.apply(block(12, body(true)), List.of(), List.of()));
    assertEquals(1, applied.transactions().size());
    assertArrayEquals(ConwayTx.txId(body(true)), applied.transactions().getFirst().txId());
  }

  /** (−) End to end: the same body under a Conway (major 10) block is refused in decode. */
  @Test
  void conwayBlockWithLeiosKeyIsRefusedThroughTheProvider() {
    LedgerAccountingProvider provider = provider();
    LedgerAccountingProvider.StateView before = provider.state();
    TxPartGrammar.Refused refused =
        assertThrows(
            TxPartGrammar.Refused.class,
            () -> provider.apply(block(10, body(true)), List.of(), List.of()));
    assertTrue(refused.getMessage().contains("leios_key"), refused.getMessage());
    assertEquals(before, provider.state());
  }

  // ---- fixtures ----------------------------------------------------------------------------

  /** A body spending {@code FUNDING} to a small output, paying {@code FEE} + the pool deposit. */
  private static byte[] body(boolean withLeiosKey) {
    CborWriter cert =
        new CborWriter()
            .writeArrayHeader(withLeiosKey ? 11 : 10)
            .writeUInt(3)
            .writeBytes(OPERATOR)
            .writeBytes(VRF);
    if (withLeiosKey) {
      cert.writeArrayHeader(2).writeBytes(BLS_VKEY).writeBytes(BLS_POP);
    }
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xe1;
    Arrays.fill(rewardAccount, 1, 29, (byte) 0x96);
    cert
        .writeUInt(1_000_000) // pledge
        .writeUInt(340) // cost
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeUInt(2) // margin 1/2
        .writeBytes(rewardAccount)
        .writeArrayHeader(1)
        .writeBytes(OPERATOR) // owners
        .writeArrayHeader(0) // relays
        .writeNull(); // metadata
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(FUNDING_TX)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(baseAddress(0x96))
        .writeUInt(FUNDING - FEE - POOL_DEPOSIT)
        .writeUInt(2)
        .writeUInt(FEE)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeEncoded(cert.toByteArray())
        .toByteArray();
  }

  private static LedgerAccountingProvider.Block block(int protocolMajor, byte[] body) {
    return new LedgerAccountingProvider.Block(
        new LedgerAccountingProvider.ChainIdentity("preview", 0, 2L, filled(32, 0x11)),
        0L,
        Optional.empty(),
        new LedgerAccountingProvider.Point(10_000L, filled(32, 0x35)),
        EPOCH,
        protocolMajor,
        0,
        filled(28, 0x7A),
        List.of(
            new LedgerAccountingProvider.BodyTransaction(
                body, true, LedgerStateEventProjection.BodyFormat.CONWAY)));
  }

  private static LedgerAccountingProvider provider() {
    LedgerState ledger = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ledger.seedSnapshots(empty, empty, empty, EPOCH);
    ledger.seedPots(new Pots(1_000L, MAX_SUPPLY - 1_000L, 0L));
    ledger.seedRegisteredStake(List.of(Credential.keyHash(filled(28, 0x96))));
    ledger.seedUtxo(
        new Transaction.Input(FUNDING_TX, 0), baseAddress(0x96), FUNDING);
    ledger.seedPoolDeposit(POOL_DEPOSIT);
    LedgerAccountingProvider.UtxoSeed liveFunding =
        new LedgerAccountingProvider.UtxoSeed(
            new LedgerDryRun.InputRef(FUNDING_TX, 0),
            new LedgerTransactionProjection.Output(
                baseAddress(0x96), new LedgerTransactionProjection.Value(FUNDING, List.of())));
    return LedgerAccountingProvider.fromLedgerCheckpoint(
        new LedgerAccountingProvider.ChainIdentity("preview", 0, 2L, filled(32, 0x11)),
        "CONWAY",
        new LedgerAccountingProvider.Configuration(MAX_SUPPLY, 0L, 0L, 8),
        LedgerStateCheckpointCodec.encode(ledger.snapshot()),
        bootstrapProtocol(),
        true,
        LedgerAccountingProvider.Frontier.origin(),
        List.of(liveFunding),
        0L);
  }

  private static byte[] bootstrapProtocol() {
    CborWriter writer = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i < 31; i++) {
      if (i == 6) {
        writer.writeUInt(POOL_DEPOSIT);
      } else if (i == 9 || i == 10 || i == 11 || i == 30) {
        writer.writeTag(30).writeArrayHeader(2).writeUInt(i == 10 ? 3 : 0).writeUInt(1000);
      } else if (i == 12) {
        writer.writeArrayHeader(2).writeUInt(9).writeUInt(0);
      } else if (i == 15) {
        writer.writeMapHeader(0);
      } else if (i == 16) {
        writer.writeArrayHeader(2);
        writer.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(10);
        writer.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(10);
      } else if (i == 17 || i == 18) {
        writer.writeArrayHeader(2).writeUInt(1).writeUInt(1);
      } else if (i == 22) {
        writer.writeArrayHeader(5);
        for (int k = 0; k < 5; k++) {
          writer.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(2);
        }
      } else if (i == 23) {
        writer.writeArrayHeader(10);
        for (int k = 0; k < 10; k++) {
          writer.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(2);
        }
      } else {
        writer.writeUInt(i);
      }
    }
    return writer.toByteArray();
  }

  private static byte[] baseAddress(int stakeByte) {
    byte[] address = new byte[57];
    address[0] = 0;
    Arrays.fill(address, 1, 29, (byte) 0x60);
    Arrays.fill(address, 29, 57, (byte) stakeByte);
    return address;
  }

  private static byte[] filled(int size, int value) {
    byte[] bytes = new byte[size];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }
}
