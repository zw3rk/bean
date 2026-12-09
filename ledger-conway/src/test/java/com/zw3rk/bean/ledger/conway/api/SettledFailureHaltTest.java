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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * A failed {@link LedgerAccountingProvider#applySettled} latches the provider halted fail-closed:
 * {@link LedgerAccountingProvider#isHalted} flips, and every state-reading call — including {@code
 * checkpointTo} and {@code diagnostics} — refuses with {@link IllegalStateException} instead of
 * serving the partial fold. The from-genesis fold's refusal path ({@code GenesisLedgerFoldMain})
 * relies on exactly this contract: on a halted refusal it must skip the final checkpoint and
 * diagnostics (which would throw) and exit 1.
 */
final class SettledFailureHaltTest {

  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;

  @Test
  void settledFailureLatchesHaltedAndRefusesCheckpointAndDiagnostics() {
    LedgerAccountingProvider provider = rewardProvider();
    assertFalse(provider.isHalted(), "a fresh provider is not halted");

    LedgerAccountingProvider.Point p0 = point(10_000L, 0x35);
    provider.applySettled(block(0L, null, p0, 42L, 0x7A, List.of()), List.of(), null);
    assertFalse(provider.isHalted(), "an accepted settled block does not halt");

    // Transactions that decode but overflow the treasury-donation accumulator fail mid-fold,
    // past the point a settled fold could rewind to.
    LedgerAccountingProvider.Block bad =
        block(
            1L,
            p0,
            point(10_001L, 0x36),
            42L,
            0x7A,
            List.of(donationTx(Long.MAX_VALUE), donationTx(1L)));
    assertThrows(RuntimeException.class, () -> provider.applySettled(bad, List.of(), null));
    assertTrue(provider.isHalted(), "a failed settled fold latches the halt");

    // The fold's refusal path calls these in finish(): both must refuse instead of serving the
    // partial fold, so the fold skips them and exits 1.
    assertThrows(
        IllegalStateException.class,
        () -> provider.checkpointTo(java.nio.file.Path.of("stale-checkpoint-test")),
        "checkpointTo on a halted provider refuses");
    assertThrows(
        IllegalStateException.class, provider::diagnostics, "diagnostics on a halted provider refuses");

    // The halted tip's identity stays readable (a failure never assigns it).
    assertEquals(LedgerAccountingProvider.Frontier.at(p0, 0L), provider.frontier());
    assertEquals("CONWAY", provider.era());
  }

  private static LedgerAccountingProvider rewardProvider() {
    return LedgerAccountingProvider.fromLedgerCheckpoint(
        identity(),
        "CONWAY",
        new LedgerAccountingProvider.Configuration(MAX_SUPPLY, 20L, 432_000L, 8),
        LedgerAccountingProviderTest.rewardLedgerCheckpoint(),
        LedgerAccountingProviderTest.bootstrapProtocol(),
        true,
        LedgerAccountingProvider.Frontier.origin(),
        List.of(),
        0L);
  }

  private static LedgerAccountingProvider.Block block(
      long blockNo,
      LedgerAccountingProvider.Point parent,
      LedgerAccountingProvider.Point point,
      long epoch,
      int issuerByte,
      List<byte[]> standaloneTransactions) {
    return new LedgerAccountingProvider.Block(
        identity(),
        blockNo,
        parent == null ? Optional.empty() : Optional.of(parent),
        point,
        epoch,
        9,
        0,
        bytes(28, issuerByte),
        standaloneTransactions.stream().map(SettledFailureHaltTest::toBody).toList());
  }

  private static LedgerAccountingProvider.BlockTransaction toBody(byte[] standalone) {
    ConwayTx.DecodedTransaction decoded = ConwayTx.decodeTransaction(standalone);
    return new LedgerAccountingProvider.BodyTransaction(
        decoded.rawBody(), decoded.valid(), LedgerStateEventProjection.BodyFormat.CONWAY);
  }

  private static byte[] donationTx(long donation) {
    CborWriter body = new CborWriter().writeMapHeader(4);
    body.writeUInt(0).writeArrayHeader(0);
    body.writeUInt(1).writeArrayHeader(0);
    body.writeUInt(2).writeUInt(0);
    body.writeUInt(22).writeUInt(donation);
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body.toByteArray())
        .writeMapHeader(0)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static LedgerAccountingProvider.Point point(long slot, int hashByte) {
    return new LedgerAccountingProvider.Point(slot, bytes(32, hashByte));
  }

  private static LedgerAccountingProvider.ChainIdentity identity() {
    return new LedgerAccountingProvider.ChainIdentity("preview", 0, 2L, bytes(32, 0x11));
  }

  private static byte[] bytes(int count, int value) {
    byte[] bytes = new byte[count];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }
}
