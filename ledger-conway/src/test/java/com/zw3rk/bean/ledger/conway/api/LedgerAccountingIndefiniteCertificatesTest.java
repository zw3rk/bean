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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * CBD T2-B, blast radius of the certificate fold readers on the accounting provider
 * ({@code LedgerAccountingProvider#decodeTransactions} reads each body through {@code
 * StakeDelegationCerts.fromTxBody} and {@code DelegationCerts.fromTxBody}). A body whose first
 * certificate, {@code stake_reg_deleg_cert} {@code [11, stake_credential, pool, deposit]}, is
 * spelled as an indefinite-length array keeps its second certificate, and the definite twin
 * agrees. Hand-built bytes.
 */
final class LedgerAccountingIndefiniteCertificatesTest {

  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;

  private static byte[] bytes(int count, int value) {
    byte[] bytes = new byte[count];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }

  /** {@code {0: [], 1: [], 2: 170000, 4: [cert_1, cert_2]}} as a standalone transaction. */
  private static byte[] standaloneTransaction(boolean indefinite) {
    String cred1 = "8200581c" + HexFormat.of().formatHex(bytes(28, 0x71));
    String cred2 = "8200581c" + HexFormat.of().formatHex(bytes(28, 0x72));
    String pool = "581c" + HexFormat.of().formatHex(bytes(28, 0x7A));
    String first =
        indefinite
            ? "9f0b" + cred1 + pool + "1a001e8480ff"
            : "840b" + cred1 + pool + "1a001e8480";
    String second = "840b" + cred2 + pool + "1a001e8480";
    byte[] body =
        HexFormat.of()
            .parseHex("a4" + "00" + "80" + "01" + "80" + "02" + "1a00029810" + "04" + "82" + first + second);
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeMapHeader(0)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  @Test
  void theProviderKeepsBothCertificatesOfABodyWhoseFirstIsIndefinite() {
    for (boolean indefinite : new boolean[] {true, false}) {
      LedgerAccountingProvider provider = provider();
      byte[] raw = standaloneTransaction(indefinite);
      var decoded = com.zw3rk.bean.ledger.conway.ConwayTx.decodeTransaction(raw);
      provider.apply(
          new LedgerAccountingProvider.Block(
              identity(),
              0L,
              Optional.empty(),
              new LedgerAccountingProvider.Point(1_000L, bytes(32, 0x31)),
              42L,
              9,
              0,
              bytes(28, 0x41),
              List.of(
                  new LedgerAccountingProvider.BodyTransaction(
                      decoded.rawBody(),
                      decoded.valid(),
                      LedgerStateEventProjection.BodyFormat.CONWAY))));
      for (int staker : new int[] {0x71, 0x72}) {
        assertTrue(
            provider
                .account(new LedgerStateEventProjection.Credential(false, bytes(28, staker)))
                .registered(),
            "staker " + Integer.toHexString(staker) + ", indefinite=" + indefinite);
      }
    }
  }

  private static LedgerAccountingProvider provider() {
    return LedgerAccountingProvider.fromLedgerCheckpoint(
        identity(),
        "CONWAY",
        new LedgerAccountingProvider.Configuration(MAX_SUPPLY, 0L, 0L, 8),
        seededLedgerCheckpoint(),
        bootstrapProtocol(),
        true,
        LedgerAccountingProvider.Frontier.origin(),
        List.of(),
        0L);
  }

  private static LedgerAccountingProvider.ChainIdentity identity() {
    return new LedgerAccountingProvider.ChainIdentity("preview", 0, 2L, bytes(32, 0x11));
  }

  private static byte[] seededLedgerCheckpoint() {
    LedgerState ledger = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ledger.seedSnapshots(empty, empty, empty, 42L);
    ledger.seedPots(new Pots(1_000L, MAX_SUPPLY - 1_000L, 0L));
    ledger.seedPoolVrf(
        new PoolDistribution(
            List.of(new PoolDistribution.PoolStake(bytes(28, 0x7A), bytes(32, 0x7B), 0L, 1L, 0L)),
            0L));
    return LedgerStateCheckpointCodec.encode(ledger.snapshot());
  }

  private static byte[] bootstrapProtocol() {
    CborWriter writer = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i < 31; i++) {
      if (i == 6) {
        writer.writeUInt(500_000_000L);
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
}
