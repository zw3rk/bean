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

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.UtxoBlockDiff;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * WS44 item 4: an Endorser-Block closure entry in the 4-element standalone form whose {@code
 * is_valid} is {@code false} is not a transaction any Dijkstra rule admits. cardano-ledger {@code
 * a8202cd7f3} {@code Dijkstra/Tx.hs:144-161} ({@code decodeDijkstraTopTx}) fails the decode with
 * "Value `false` not allowed for `isPhase2Valid`" (:154), and phase-2 invalidity is a block-level
 * {@code invalid_transactions} set instead.
 *
 * <p>The UTxO fold already refuses such an entry and skips it ({@code
 * UtxoBlockDiff.applyEndorserTx}, P2b), and the governance fold does not table it. σ used to fold
 * it as a phase-2-invalid transaction: it consumed the collateral from the incremental stake and
 * accrued {@code total_collateral} into the fee pot, so σ's UTxO half drifted away from the UTxO
 * sink it must mirror (#159). σ must skip it too, and count the skip in its census, exactly as it
 * already does for a Dijkstra hierarchy with {@code is_valid = false} ({@code
 * Regression_d_env_record_size}).
 */
final class Regression_ws44_sigma_skips_an_eb_entry_with_is_valid_false {

  private static final HexFormat HEX = HexFormat.of();
  private static final StakeSnapshot EMPTY_SNAPSHOT = new StakeSnapshot(Map.of(), Map.of());
  private static final Pots SEED_POTS = new Pots(100L, 1_000L, 50L);

  private static final byte[] POOL_ID = filled(28, 0xAA);
  private static final String POOL_HEX = HEX.formatHex(POOL_ID);
  private static final byte[] CRED = filled(28, 0x55);
  private static final long FUNDED = 4_000_000L;

  @Test
  void aFollowedBlockSkipsTheEntry() {
    Fixture f = new Fixture();
    f.sigma.applyBlock(point(101), conwayBlock(101), List.of(f.invalidEntry()));
    f.assertSkipped();
  }

  @Test
  void aCertifiedClosureSkipsTheEntryAndStillCommits() {
    Fixture f = new Fixture();
    f.sigma.applyCertifiedBlock(point(101), conwayBlock(101), List.of(f.invalidEntry()));
    assertEquals(101L, f.sigma.appliedPoint().orElseThrow().slot(), "the block commits");
    f.assertSkipped();
  }

  /** σ with a registered pool P and credential C delegated to it, funded by one base output. */
  private static final class Fixture {
    final LedgerStateTracker sigma;
    final byte[] fundingBody = bodyWithOutput(baseAddress(0x55), FUNDED);
    final long feesBefore;

    Fixture() {
      LedgerState state = new LedgerState();
      state.seedPots(SEED_POTS);
      state.seedSnapshots(EMPTY_SNAPSHOT, EMPTY_SNAPSHOT, EMPTY_SNAPSHOT, 300L);
      sigma = new LedgerStateTracker(state);
      sigma.applyBlock(
          point(100),
          conwayBlock(
              100,
              poolRegBody(POOL_ID, filled(32, 0x01)),
              fundingBody,
              delegationBody(CRED, POOL_ID)));
      assertEquals(FUNDED, sigma.liveDelegatedStake(POOL_HEX), "precondition: σ holds the output");
      assertTrue(sigma.sigmaFoldCensus().clean(), "precondition: a clean fold");
      feesBefore = sigma.ledgerState().pots().orElseThrow().fees(); // + the funding tx fee
    }

    /**
     * {@code [body, {}, false, null]} whose body spends the funded output as collateral and
     * declares {@code total_collateral} = its whole coin.
     */
    byte[] invalidEntry() {
      byte[] body =
          new CborWriter()
              .writeMapHeader(5)
              .writeUInt(0)
              .writeArrayHeader(0)
              .writeUInt(1)
              .writeArrayHeader(0)
              .writeUInt(2)
              .writeUInt(170_000L)
              .writeUInt(13)
              .writeArrayHeader(1)
              .writeArrayHeader(2)
              .writeBytes(ConwayTx.txId(fundingBody))
              .writeUInt(0)
              .writeUInt(17)
              .writeUInt(FUNDED)
              .toByteArray();
      return new CborWriter()
          .writeArrayHeader(4)
          .writeEncoded(body)
          .writeMapHeader(0)
          .writeBool(false)
          .writeNull()
          .toByteArray();
    }

    void assertSkipped() {
      byte[] entry = invalidEntry();
      var utxo =
          UtxoBlockDiff.of(ConwayShapedBody.of(BlockView.decode(conwayBlock(101))), List.of(entry));
      assertAll(
          () -> assertTrue(utxo.isEmpty(), "control: the UTxO fold skips the entry"),
          () ->
              assertEquals(
                  FUNDED,
                  sigma.liveDelegatedStake(POOL_HEX),
                  "σ consumed the collateral the UTxO fold left unspent"),
          () ->
              assertEquals(
                  feesBefore,
                  sigma.ledgerState().pots().orElseThrow().fees(),
                  "σ accrued total_collateral for an entry upstream refuses"),
          () ->
              assertTrue(
                  sigma.sigmaFoldCensus().total() >= 1,
                  "the skipped entry is counted in the σ census (census "
                      + sigma.sigmaFoldCensus().total()
                      + ")"));
    }
  }

  // ---------------------------------------------------------------------------------------------

  private static LedgerPoint point(long slot) {
    return new LedgerPoint(slot, filled(32, (int) (slot & 0xFF)));
  }

  private static byte[] conwayBlock(long slot, byte[]... txBodies) {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(header(slot))
            .writeArrayHeader(txBodies.length);
    for (byte[] b : txBodies) {
      w.writeEncoded(b);
    }
    w.writeArrayHeader(txBodies.length);
    for (int i = 0; i < txBodies.length; i++) {
      w.writeMapHeader(0);
    }
    return w.writeMapHeader(0).writeArrayHeader(0).toByteArray();
  }

  private static byte[] header(long slot) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1)
        .writeUInt(slot)
        .writeNull()
        .writeBytes(filled(32, 0xC0))
        .writeBytes(filled(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(filled(32, 0x33))
        .writeBytes(filled(80, 0x44))
        .writeUInt(0)
        .writeBytes(filled(32, 0x00))
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x55))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(filled(64, 0x66))
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(filled(448, 0x77))
        .toByteArray();
  }

  /** {@code {0: [], 1: [{0: addr, 1: coin}], 2: fee}} — one ada-only output. */
  private static byte[] bodyWithOutput(byte[] address, long coin) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .writeUInt(2)
        .writeUInt(170_000L)
        .toByteArray();
  }

  /** {@code {0: [], 1: [], 2: 0, 4: [[2, [0, staker], pool]]}} — a stake delegation. */
  private static byte[] delegationBody(byte[] staker, byte[] poolId) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(0)
        .writeUInt(2)
        .writeUInt(0)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(3)
        .writeUInt(2)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(staker)
        .writeBytes(poolId)
        .toByteArray();
  }

  /** {@code {0: [], 1: [], 2: 0, 4: [[3, operator, vrf, …]]}} — a pool registration. */
  private static byte[] poolRegBody(byte[] poolId, byte[] vrf) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(0)
        .writeUInt(2)
        .writeUInt(0)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(10)
        .writeUInt(3)
        .writeBytes(poolId)
        .writeBytes(vrf)
        .writeUInt(0)
        .writeUInt(170_000_000L)
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeUInt(1)
        .writeBytes(filled(29, 0xE0))
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeNull()
        .toByteArray();
  }

  /** A CIP-19 base address (testnet): header 0x00, 28 payment bytes, 28 stake bytes. */
  private static byte[] baseAddress(int stakeByte) {
    byte[] a = new byte[57];
    Arrays.fill(a, 1, 29, (byte) 0x11);
    Arrays.fill(a, 29, 57, (byte) stakeByte);
    return a;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
