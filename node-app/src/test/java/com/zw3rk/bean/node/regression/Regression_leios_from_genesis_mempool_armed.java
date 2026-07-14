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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.node.FullNodeMain;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.node.leios.LeiosProducerNotifier;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Regression (WP6) — <b>the from-genesis Leios mempool was never armed</b>, so the EB producer
 * refused to forge forever: {@code FullNodeMain} upgraded the relaxed (witness-only) mempool to
 * full phase-1 validation ONLY on the Mithril-snapshot path ({@code snapshotStateBytes != null});
 * the snapshot-less magic-164 producer kept {@code isFullValidationEnabled() == false} and {@code
 * LeiosProducerNotifier.onForgeTick} bailed with "ignoring a relaxed mempool", leaving every bean
 * RB empty and no EB ever forged.
 *
 * <p>Pins the fix: {@link FullNodeMain#armFromGenesisMempool} arms full validation from the
 * GENESIS-seeded pparams ({@link ShelleyGenesis#protocolParams()}) over the live UTxO view — after
 * which (a) a valid, fee-covering tx is admitted, and (b) the EB producer forges an EB from the
 * non-empty mempool.
 */
final class Regression_leios_from_genesis_mempool_armed {

  /** A minimal leios-shaped shelley-genesis (the respin scalars; 1 s slots, no Byron prefix). */
  private static ShelleyGenesis genesis() throws IOException {
    Path fixture =
        Path.of("src/test/resources/genesis/preview-shelley-genesis.json").toAbsolutePath();
    return ShelleyGenesis.parse(Files.readString(fixture));
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * A self-contained standalone Conway tx spending {@code inputId}: fee 200,000 (covers the
   * genesis min-fee for its ~110 bytes), output = input − fee (value conserved).
   */
  private static byte[] feePayingTx(byte[] inputId, long inputCoin, long fee) {
    byte[] body =
        new com.zw3rk.bean.cbor.CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inputId)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(filled(29, 0x10))
            .writeUInt(1)
            .writeUInt(inputCoin - fee)
            .writeUInt(2)
            .writeUInt(fee)
            .toByteArray();
    byte[] wits = new com.zw3rk.bean.cbor.CborWriter().writeMapHeader(0).toByteArray();
    return new com.zw3rk.bean.cbor.CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  @Test
  void armingUnlocksTxAdmissionAndEbProduction() throws IOException {
    // The from-genesis boot shape: a relaxed mempool + a live (folded) UTxO view.
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    byte[] inputId = filled(32, 0x0A);
    Map<Transaction.Input, UtxoEntry> liveUtxo = new HashMap<>();
    liveUtxo.put(new Transaction.Input(inputId, 0), UtxoEntry.ofCoin(10_000_000));

    LeiosProducerNotifier notifier =
        new LeiosProducerNotifier(mempool, new LeiosProducerStore(), 12_000_000);
    assertFalse(mempool.isFullValidationEnabled(), "the from-genesis boot mempool is relaxed");
    // Seed a tx pre-arming so the notifier's refusal is about the GATE, not an empty mempool.
    assertTrue(
        mempool.add(Mempool.Tx.decode(feePayingTx(inputId, 10_000_000, 200_000))),
        "the relaxed mempool admits the witness-valid tx");
    assertTrue(
        notifier.onForgeTick(100).isEmpty(),
        "pre-fix: the EB producer refuses a relaxed mempool even with txs in it");

    // THE FIX: arm from the genesis pparams over the live UTxO view.
    ShelleyGenesis genesis = genesis();
    assertTrue(FullNodeMain.armFromGenesisMempool(mempool, liveUtxo, genesis, 0));
    assertTrue(mempool.isFullValidationEnabled(), "full validation is armed (pparams present)");

    // (2) a VALID fee-covering tx is (re-)admitted under full validation.
    byte[] input2 = filled(32, 0x0B);
    liveUtxo.put(new Transaction.Input(input2, 0), UtxoEntry.ofCoin(10_000_000));
    assertTrue(
        mempool.add(Mempool.Tx.decode(feePayingTx(input2, 10_000_000, 200_000))),
        "a valid tx (inputs live, fee ≥ genesis min-fee, value conserved) is admitted");

    // (1) the EB producer now forges from the non-empty mempool.
    Optional<EndorserBlock> eb = notifier.onForgeTick(101);
    assertTrue(eb.isPresent(), "the armed mempool unlocks EB production");
    assertTrue(eb.get().referenceCount() >= 1, "the EB references the mempool tx(s)");
    assertEquals(
        0,
        mempool.snapshot().size(),
        "the EB forge drained the packed txs from the mempool (the #137 rule)");
  }

  @Test
  void genesisPParamsCarryTheForgeAndFeeScalars() throws IOException {
    // The genesis-seeded pparams populate exactly what the validator + BlockPacker consume.
    var pp = genesis().protocolParams();
    assertEquals(44, pp.minFeeA(), "txFeePerByte from genesis");
    assertEquals(155_381, pp.minFeeB(), "txFeeFixed from genesis");
    assertEquals(2_000_000, pp.keyDeposit());
    assertEquals(500_000_000, pp.poolDeposit());
    assertEquals(16_384, pp.maxTxSize());
    assertEquals(65_536, pp.maxBlockBodySize(), "maxBlockBodySize feeds the body packer");
    assertEquals(0, pp.coinsPerUtxoByte(), "Babbage-era param absent from shelley-genesis ⇒ 0");
  }
}
