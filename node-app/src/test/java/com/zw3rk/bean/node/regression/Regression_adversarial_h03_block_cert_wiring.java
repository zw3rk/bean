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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.node.BlockValidator;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import com.zw3rk.bean.node.MempoolTxs;
import com.zw3rk.bean.node.NodeConfig;
import com.zw3rk.bean.node.StatefulValidationWiring;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.node.leios.LeiosEbValidatingGate;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.MultiForkUtxo;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** H-03 followed-block liveness and the production wiring of the certificate state. */
final class Regression_adversarial_h03_block_cert_wiring {

  private static final long POOL_DEPOSIT = 500_000_000L;
  private static final ProtocolParams PP = new ProtocolParams(0, 0, 0, POOL_DEPOSIT, 0, 0);
  private static final byte[] SEED = filled(32, 0x42);
  private static final long KEY_DEPOSIT = 2_000_000L; // the leios-164 genesis keyDeposit

  @Test
  void validPoolRegistrationStillValidatesWithTheLiveParentState() {
    Transaction.Input in = new Transaction.Input(filled(32, 1), 0);
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    live.put(in, UtxoEntry.ofCoin(992_000_000L));
    BlockValidator validator =
        new BlockValidator(live, new ProtocolParams(0, 0, 0, 500_000_000L, 0, 0), -1, true);
    validator.setValidationCertStateSource((credentials, pools) -> CertState.EMPTY);
    validator.requireValidationCertState();

    assertEquals(
        List.of(),
        validator.divergences(10, body(registration(in))),
        "wiring the fail-closed rule must preserve valid pool-registration liveness");
  }

  /**
   * The mempool and the followed-block validator: {@link
   * StatefulValidationWiring#wireLedgerStateIntoMempool}, the step the boot runs, gives both the
   * live tracker's targeted certificate state and arms both, the source first.
   */
  @Test
  void fullNodeMainWiresEveryProductionValidationConstructionSite() {
    Transaction.Input in = new Transaction.Input(filled(32, 1), 0);
    Mempool mempool = new Mempool(tip(in), PP, -1, 1 << 20);
    assertTrue(mempool.add(MempoolTxs.signedOf(registration(in))));
    BlockValidator validator = new BlockValidator(tip(in), PP, -1, true);

    StatefulValidationWiring.wireLedgerStateIntoMempool(
        new LedgerStateTracker(), mempool, validator);

    assertTrue(
        mempool.forgeValidationState().certStateRequired(),
        "mempool admission is armed on the live certificate snapshot");
    assertEquals(
        1,
        mempool.snapshot().size(),
        "wired before armed: the arm's re-validation already reads the tracker");
    assertTrue(validator.validationCertStateRequired(), "the block validator is armed");
    assertEquals(
        List.of(),
        validator.divergences(10, body(registration(in))),
        "followed-block validation reads the tracker's targeted certificate state");

    // Controls: both checks above have teeth. Armed without the tracker, the same registration
    // fails closed in both places.
    BlockValidator unwired = new BlockValidator(tip(in), PP, -1, true);
    unwired.requireValidationCertState();
    assertFalse(unwired.divergences(10, body(registration(in))).isEmpty());
    Mempool armedFirst = new Mempool(tip(in), PP, -1, 1 << 20);
    assertTrue(armedFirst.add(MempoolTxs.signedOf(registration(in))));
    armedFirst.requireCertState();
    assertTrue(armedFirst.snapshot().isEmpty());
  }

  /**
   * The ledger-bearing Leios closure gate: {@link StatefulValidationWiring#buildEbValidatingGate},
   * the step the boot runs, hands Gate B the same targeted live source. A deregistration refunding
   * the key deposit is judged against the deposit the tracker records: with no record it is bounded
   * by the parameter and folds; with a recorded smaller deposit it must equal it, and is refused.
   */
  @Test
  void theLeiosClosureGateReadsTheSameTargetedLiveSource(@TempDir Path dir) throws Exception {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] address = enterprise(Blake2b.hash224(vkey));
    byte[] input = filled(32, 0xA7);
    byte[] stakeHash = Blake2b.hash224(vkey); // one key signs the spend and the deregistration
    byte[] tx = stakeDeregistrationTx(vkey, input, address, stakeHash);
    try (LsmUtxoStore store = LsmUtxoStore.create(dir, BloomFilter.DEFAULT_BITS_PER_KEY)) {
      store.put(input, 0, txOut(address, 1_170_000L), 5);
      store.flush(5);
      SnapshotUtxoLsm lsm = new SnapshotUtxoLsm(null, 0, null, store);
      MultiForkUtxoSink forkSink =
          new MultiForkUtxoSink(
              new MultiForkUtxo(lsm.settledBacking(), "main"),
              "main",
              lsm,
              new LedgerPoint(5, new byte[32]));

      EbFoldingBlockSink.Verdict unrecorded =
          gate(forkSink, new LedgerStateTracker())
              .validate(81_117, filled(32, 0x0E), List.of(tx));
      assertEquals(
          EbFoldingBlockSink.Verdict.Decision.FOLD,
          unrecorded.decision(),
          "no deposit recorded: the refund is bounded by keyDeposit and folds: "
              + unrecorded.reason());

      Credential credential = Credential.keyHash(stakeHash);
      LedgerStateTracker recorded = new LedgerStateTracker();
      recorded.ledgerState().seedRegisteredStake(List.of(credential));
      recorded.ledgerState().seedStakeDeposits(Map.of(credential, 1_500_000L));
      EbFoldingBlockSink.Verdict refused =
          gate(forkSink, recorded).validate(81_117, filled(32, 0x0F), List.of(tx));
      assertEquals(
          EbFoldingBlockSink.Verdict.Decision.BODY_ONLY,
          refused.decision(),
          "the tracker records 1.5 ADA paid, so a 2 ADA refund is refused — the gate reads the"
              + " tracker's certificate state");
    }
  }

  private static LeiosEbValidatingGate gate(MultiForkUtxoSink forkSink, LedgerStateTracker tracker)
      throws Exception {
    return StatefulValidationWiring.buildEbValidatingGate(
        NodeConfig.LeiosWire.CIP,
        forkSink,
        LeiosEbValidatingGate.Mode.MONITOR,
        null,
        Optional.of(genesis()),
        0,
        tracker,
        new GovernanceTracker());
  }

  private static ShelleyGenesis genesis() throws Exception {
    try (InputStream in =
        Regression_adversarial_h03_block_cert_wiring.class.getResourceAsStream(
            "/genesis/leios-164-shelley-genesis.json")) {
      return ShelleyGenesis.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
    }
  }

  /**
   * Spends {@code input} (1.17 ADA), deregisters {@code stakeHash} (unreg_cert, 8) with a refund of
   * the key deposit, and pays out input + refund - fee.
   */
  private static byte[] stakeDeregistrationTx(
      byte[] vkey, byte[] input, byte[] address, byte[] stakeHash) {
    byte[] rawBody =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(input)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(txOut(address, 1_170_000L + KEY_DEPOSIT - 170_000L))
            .writeUInt(2)
            .writeUInt(170_000L)
            .writeUInt(4)
            .writeArrayHeader(1)
            .writeArrayHeader(3)
            .writeUInt(8)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(stakeHash)
            .writeUInt(KEY_DEPOSIT)
            .toByteArray();
    byte[] rawWits =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(vkey)
            .writeBytes(Ed25519.sign(SEED, Blake2b.hash256(rawBody)))
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(rawBody)
        .writeEncoded(rawWits)
        .writeNull()
        .toByteArray();
  }

  private static byte[] txOut(byte[] address, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static byte[] enterprise(byte[] paymentKeyHash) {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(paymentKeyHash, 0, addr, 1, 28);
    return addr;
  }

  private static Map<Transaction.Input, UtxoEntry> tip(Transaction.Input in) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    tip.put(in, UtxoEntry.ofCoin(992_000_000L));
    return tip;
  }

  private static WitnessSet noWits() {
    return new WitnessSet(List.of());
  }

  /**
   * A pool registration whose operator is a test-ring key (its witness is real, HC29) and whose
   * reward account is the operator's own testnet account: HC29 encodes the certificate, and the
   * wire has no empty reward account.
   */
  private static Cert.PoolRegister poolRegistration(byte[] poolId) {
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xE0;
    System.arraycopy(poolId, 0, rewardAccount, 1, 28);
    return new Cert.PoolRegister(
        poolId, new byte[32], null, 0L, 0L, 0.0, rewardAccount, List.of(), List.of());
  }

  private static Transaction registration(Transaction.Input in) {
    Certificates certs =
        new Certificates(
            0, 0, true, 0, 0, List.of(poolRegistration(MempoolTxs.keyHash(0x77))));
    return new Transaction(
        Blake2b.hash256(new byte[] {2}),
        List.of(in),
        List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.noCredential(), Transaction.Value.ada(490_000_000L))),
        2_000_000L,
        0,
        0,
        certs);
  }

  private static ConwayBlockBody body(Transaction tx) {
    return new ConwayBlockBody(
        List.of(
            new ConwayBlockBody.BlockTransaction(
                tx, new byte[1], new WitnessSet(List.of()), new byte[1], null, true)));
  }

  private static byte[] filled(int n, int value) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) value);
    return out;
  }
}
