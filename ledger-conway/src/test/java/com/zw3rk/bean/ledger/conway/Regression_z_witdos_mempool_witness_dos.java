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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Regression tests for {@code Z-WITDOS}:
 *
 * <ul>
 *   <li>{@link WitnessValidator#requireWitnesses} must verify each VKey witness in a single pass
 *       rather than re-verifying every witness from index 0 when any witness is invalid.
 *   <li>{@link Mempool} must run cheap stateless pre-checks ({@code MAX_WITNESSES}, validity
 *       interval, fee/size, metadata) before opening {@code beginAccountsPass} and replaying held
 *       account/certificate/governance state.
 *   <li>{@link Mempool#admit(byte[], boolean)} and {@link Mempool#add(Mempool.Tx)} must perform
 *       standalone CBOR decoding and Ed25519 witness verification outside {@code synchronized
 *       (this)}.
 * </ul>
 */
final class Regression_z_witdos_mempool_witness_dos {

  private static byte[] filled(int len, int b) {
    byte[] out = new byte[len];
    Arrays.fill(out, (byte) b);
    return out;
  }

  private static byte[] rewardAccountForKeyHash(byte[] keyHash28) {
    byte[] acct = new byte[29];
    acct[0] = (byte) 0xE0; // testnet key-hash reward account
    System.arraycopy(keyHash28, 0, acct, 1, 28);
    return acct;
  }

  private static byte[] enterpriseKeyAddress(byte[] keyHash28) {
    byte[] addr = new byte[29];
    addr[0] = (byte) 0x60; // enterprise key-hash address (testnet)
    System.arraycopy(keyHash28, 0, addr, 1, 28);
    return addr;
  }

  private static byte[] buildStandaloneTxCbor(
      Transaction.Input input,
      byte[] outputAddr,
      long outputLovelace,
      List<WitnessSet.VkeyWitness> vkeyWitnesses) {
    byte[] rawBody =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(input.txId())
            .writeUInt(input.index())
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(outputAddr)
            .writeUInt(1)
            .writeUInt(outputLovelace)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();
    CborWriter witsWriter =
        new CborWriter().writeMapHeader(1).writeUInt(0).writeArrayHeader(vkeyWitnesses.size());
    for (WitnessSet.VkeyWitness w : vkeyWitnesses) {
      witsWriter.writeArrayHeader(2).writeBytes(w.vkey()).writeBytes(w.signature());
    }
    byte[] rawWits = witsWriter.toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(rawBody)
        .writeEncoded(rawWits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] rawBodyTxId(
      Transaction.Input input, byte[] outputAddr, long outputLovelace) {
    byte[] rawBody =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(input.txId())
            .writeUInt(input.index())
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(outputAddr)
            .writeUInt(1)
            .writeUInt(outputLovelace)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();
    return Blake2b.hash256(rawBody);
  }

  @Test
  void invalidWitnessIsVerifiedInSinglePassNotTwice() {
    byte[] txId = Blake2b.hash256(new byte[] {0x42});
    int witnessCount = 8;
    List<WitnessSet.VkeyWitness> rawWitnesses = new ArrayList<>(witnessCount);
    byte[] spendKeyHash = null;
    byte[] badVkey = null;
    for (int i = 0; i < witnessCount; i++) {
      byte[] seed = filled(32, i + 1);
      byte[] vkey = Ed25519.derivePublicKey(seed);
      if (i == 0) {
        spendKeyHash = Blake2b.hash224(vkey);
      }
      byte[] sig = Ed25519.sign(seed, txId);
      if (i == witnessCount - 1) {
        // Corrupt the final witness signature so the earlier N-1 valid witnesses were already
        // checked when the failure is discovered.
        sig[0] ^= (byte) 0xFF;
        badVkey = vkey;
      }
      rawWitnesses.add(new WitnessSet.VkeyWitness(vkey, sig));
    }

    AtomicInteger elementReads = new AtomicInteger();
    List<WitnessSet.VkeyWitness> countingList =
        new AbstractList<>() {
          @Override
          public WitnessSet.VkeyWitness get(int index) {
            elementReads.incrementAndGet();
            return rawWitnesses.get(index);
          }

          @Override
          public int size() {
            return rawWitnesses.size();
          }
        };

    Transaction.Input input = new Transaction.Input(filled(32, 0x11), 0);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(input, new UtxoEntry(10_000_000L, Credential.keyHash(spendKeyHash), MultiAsset.EMPTY));
    Transaction tx =
        new Transaction(
            txId,
            List.of(input),
            List.of(
                new Transaction.Output(
                    enterpriseKeyAddress(spendKeyHash), Transaction.Value.ada(10_000_000))),
            0L);
    WitnessSet witnessSet = new WitnessSet(countingList);
    WitnessValidator validator = new WitnessValidator(utxo, 0);

    ValidationException ex =
        assertThrows(
            ValidationException.class,
            () -> validator.requireWitnesses(tx, witnessSet, tx.inputs()));
    assertEquals("invalid vkey witness in tx " + HexFormat.of().formatHex(txId), ex.getMessage());
    ConwayApplyTxErr.InvalidWitnesses err =
        assertInstanceOf(
            ConwayApplyTxErr.InvalidWitnesses.class, ex.structuredError().orElseThrow());
    assertEquals(1, err.vkeys().size());
    assertArrayEquals(badVkey, err.vkeys().get(0));
    assertEquals(
        witnessCount,
        elementReads.get(),
        "WitnessValidator must verify each witness once in a single pass, not re-verify all"
            + " witnesses from index 0 on failure");
  }

  @Test
  void goodAndBadWitnessAndUtxoErrorPrecedencePreservedAcrossAdmit() {
    byte[] goodSeed = filled(32, 0x10);
    byte[] goodVkey = Ed25519.derivePublicKey(goodSeed);
    byte[] goodKeyHash = Blake2b.hash224(goodVkey);
    byte[] addr = enterpriseKeyAddress(goodKeyHash);
    byte[] badSeed = filled(32, 0x20);
    byte[] badVkey = Ed25519.derivePublicKey(badSeed);

    Transaction.Input presentInput = new Transaction.Input(filled(32, 0x11), 0);
    Transaction.Input missingInput = new Transaction.Input(filled(32, 0x99), 0);
    Map<Transaction.Input, UtxoEntry> tipUtxo = new HashMap<>();
    tipUtxo.put(
        presentInput, new UtxoEntry(2_000_000L, Credential.keyHash(goodKeyHash), MultiAsset.EMPTY));
    Mempool mempool = new Mempool(tipUtxo, null, 0, 1 << 20);

    // 1. 1 good witness + 1 bad witness on a present input -> InvalidWitnesses([badVkey]) with
    // exact message "invalid vkey witness in tx <txId>", and ThreadLocal cleared afterwards.
    byte[] txId1 = rawBodyTxId(presentInput, addr, 2_000_000L);
    byte[] goodSig1 = Ed25519.sign(goodSeed, txId1);
    byte[] badSig1 = Ed25519.sign(badSeed, txId1);
    badSig1[0] ^= (byte) 0xFF;
    byte[] txCborGoodAndBad =
        buildStandaloneTxCbor(
            presentInput,
            addr,
            2_000_000L,
            List.of(
                new WitnessSet.VkeyWitness(goodVkey, goodSig1),
                new WitnessSet.VkeyWitness(badVkey, badSig1)));
    Mempool.Rejected rej1 =
        assertInstanceOf(Mempool.Rejected.class, mempool.admit(txCborGoodAndBad));
    assertEquals("invalid vkey witness in tx " + HexFormat.of().formatHex(txId1), rej1.reason());
    ConwayApplyTxErr.InvalidWitnesses invWits =
        assertInstanceOf(ConwayApplyTxErr.InvalidWitnesses.class, rej1.structured().orElseThrow());
    assertEquals(1, invWits.vkeys().size());
    assertArrayEquals(badVkey, invWits.vkeys().get(0));
    assertNull(
        Witnessing.currentPreverifiedForTest(),
        "Preverified ThreadLocal must be cleared after admit rejects");

    // 2. Missing UTxO input + invalid witness signature -> BadInputsUTxO (NOT InvalidWitnesses),
    // proving off-monitor pre-verification never short-circuits ahead of UTXO rules.
    byte[] txId2 = rawBodyTxId(missingInput, addr, 2_000_000L);
    byte[] badSig2 = Ed25519.sign(goodSeed, txId2);
    badSig2[0] ^= (byte) 0xFF;
    byte[] txCborMissingInputAndBadSig =
        buildStandaloneTxCbor(
            missingInput, addr, 2_000_000L, List.of(new WitnessSet.VkeyWitness(goodVkey, badSig2)));
    Mempool.Rejected rej2 =
        assertInstanceOf(Mempool.Rejected.class, mempool.admit(txCborMissingInputAndBadSig));
    // IL1 (CN78): every input is spent, so the MEMPOOL rule's duplicate guard (MempoolFailure) is
    // the first failure, ahead of both UTXO BadInputsUTxO and UTXOW InvalidWitnesses.
    assertInstanceOf(
        ConwayApplyTxErr.MempoolFailure.class,
        rej2.structured().orElseThrow(),
        "the MEMPOOL all-inputs-spent guard must take precedence over UTXOW InvalidWitnesses");
    assertNull(
        Witnessing.currentPreverifiedForTest(),
        "Preverified ThreadLocal must be cleared after BadInputsUTxO rejection");
  }

  @Test
  void statefulCandidateRejectedByCheapPrechecksBeforeOpeningAccountsPass() {
    byte[] seed = filled(32, 0x07);
    byte[] vkey = Ed25519.derivePublicKey(seed);
    byte[] keyHash = Blake2b.hash224(vkey);
    Transaction.Input input = new Transaction.Input(filled(32, 0x22), 0);
    Map<Transaction.Input, UtxoEntry> tipUtxo = new HashMap<>();
    tipUtxo.put(input, new UtxoEntry(5_000_000L, Credential.keyHash(keyHash), MultiAsset.EMPTY));

    Mempool mempool = new Mempool(tipUtxo, null, 0, 1 << 20);
    mempool.setCurrentSlot(100L);

    AtomicInteger accountLookups = new AtomicInteger();
    mempool.setRewardAccounts(
        new RewardAccountView() {
          @Override
          public Accounts lookup(Collection<Credential> credentials) {
            accountLookups.incrementAndGet();
            Map<Credential, Long> balances = new HashMap<>();
            for (Credential c : credentials) {
              balances.put(c, 1_000_000L);
            }
            return new Accounts(Set.copyOf(credentials), balances, 1L);
          }

          @Override
          public long accountsVersion() {
            return 1L;
          }
        });

    byte[] rewardAccount = rewardAccountForKeyHash(keyHash);
    List<Transaction.Withdrawal> withdrawals =
        List.of(new Transaction.Withdrawal(rewardAccount, 1_000_000L));

    // (a) Stateful withdrawal-bearing tx with > MAX_WITNESSES (1025) witnesses.
    byte[] txIdTooManyWits = Blake2b.hash256(new byte[] {0x01});
    List<WitnessSet.VkeyWitness> tooManyWits = new ArrayList<>(1025);
    byte[] dummySig = new byte[64];
    for (int i = 0; i < 1025; i++) {
      tooManyWits.add(new WitnessSet.VkeyWitness(vkey, dummySig));
    }
    Transaction txTooMany =
        new Transaction(
            txIdTooManyWits,
            List.of(input),
            List.of(
                new Transaction.Output(
                    enterpriseKeyAddress(keyHash), Transaction.Value.ada(6_000_000))),
            0L,
            1_000_000L,
            0L,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            Transaction.ValidityInterval.ALWAYS,
            MultiAsset.EMPTY,
            List.of(),
            -1,
            -1L,
            List.of(keyHash),
            withdrawals,
            List.of(),
            false,
            Governance.TxGovernance.EMPTY);
    assertFalse(mempool.add(MempoolTxs.of(txTooMany, new WitnessSet(tooManyWits))));
    assertEquals(
        0,
        accountLookups.get(),
        "MAX_WITNESSES rejection must not open beginAccountsPass / query RewardAccountView");

    // (b) Stateful withdrawal-bearing tx with expired validity interval (invalid_hereafter = 50 at
    // slot 100).
    byte[] txIdExpired = Blake2b.hash256(new byte[] {0x02});
    Transaction txExpired =
        new Transaction(
            txIdExpired,
            List.of(input),
            List.of(
                new Transaction.Output(
                    enterpriseKeyAddress(keyHash), Transaction.Value.ada(6_000_000))),
            0L,
            1_000_000L,
            0L,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            new Transaction.ValidityInterval(OptionalLong.empty(), OptionalLong.of(50L)),
            MultiAsset.EMPTY,
            List.of(),
            -1,
            -1L,
            List.of(keyHash),
            withdrawals,
            List.of(),
            false,
            Governance.TxGovernance.EMPTY);
    assertFalse(
        mempool.add(
            MempoolTxs.signed(
                txExpired,
                id ->
                    new WitnessSet(
                        List.of(new WitnessSet.VkeyWitness(vkey, Ed25519.sign(seed, id)))))));
    assertEquals(
        0,
        accountLookups.get(),
        "Expired validity-interval rejection must not open beginAccountsPass / query"
            + " RewardAccountView");
  }

  @Test
  void admitAndAddDecodeAndVerifyWitnessesOutsideMempoolMonitor() {
    byte[] seed = filled(32, 0x33);
    byte[] vkey = Ed25519.derivePublicKey(seed);
    byte[] keyHash = Blake2b.hash224(vkey);
    byte[] addr = enterpriseKeyAddress(keyHash);
    Transaction.Input input1 = new Transaction.Input(filled(32, 0x44), 0);
    Transaction.Input input2 = new Transaction.Input(filled(32, 0x55), 0);
    Map<Transaction.Input, UtxoEntry> tipUtxo = new HashMap<>();
    tipUtxo.put(input1, new UtxoEntry(2_000_000L, Credential.keyHash(keyHash), MultiAsset.EMPTY));
    tipUtxo.put(input2, new UtxoEntry(2_000_000L, Credential.keyHash(keyHash), MultiAsset.EMPTY));

    Mempool mempool = new Mempool(tipUtxo, null, 0, 1 << 20);

    // 1. Verify standalone CBOR decode AND Ed25519 witness verification in admit(byte[]) run
    // outside synchronized (mempool), each witness is verified at most once, and ThreadLocal is
    // cleared after admit returns (IF-WITDOS-3).
    AtomicBoolean heldLockDuringDecode = new AtomicBoolean(false);
    AtomicBoolean sampledOffMonitor = new AtomicBoolean(false);
    mempool.setDijkstraTip(
        () -> {
          if (!Thread.holdsLock(mempool)) {
            sampledOffMonitor.set(true);
          } else if (!sampledOffMonitor.get()) {
            heldLockDuringDecode.set(true);
          }
          return false;
        });
    heldLockDuringDecode.set(false);
    sampledOffMonitor.set(false);

    byte[] txId1 = rawBodyTxId(input1, addr, 2_000_000L);
    byte[] sig1 = Ed25519.sign(seed, txId1);
    byte[] txCbor =
        buildStandaloneTxCbor(
            input1, addr, 2_000_000L, List.of(new WitnessSet.VkeyWitness(vkey, sig1)));

    AtomicBoolean heldLockDuringEd25519Verify = new AtomicBoolean(false);
    AtomicInteger ed25519VerifyCalls = new AtomicInteger();
    Witnessing.setVerifyObserverForTest(
        () -> {
          if (Thread.holdsLock(mempool)) {
            heldLockDuringEd25519Verify.set(true);
          }
          ed25519VerifyCalls.incrementAndGet();
        });
    try {
      Mempool.Result admitRes = mempool.admit(txCbor);
      assertInstanceOf(Mempool.Accepted.class, admitRes);
      assertFalse(
          heldLockDuringDecode.get(),
          "Mempool.admit must pre-decode standalone CBOR outside synchronized (mempool)");
      assertFalse(
          heldLockDuringEd25519Verify.get(),
          "Mempool.admit must verify valid witnesses outside synchronized (mempool)");
      assertEquals(
          1,
          ed25519VerifyCalls.get(),
          "Mempool.admit must verify each valid witness at most once across pre-verify + under-lock"
              + " validation");
      assertNull(
          Witnessing.currentPreverifiedForTest(),
          "Preverified ThreadLocal must be cleared after admit returns");

      // Re-admitting an already-held tx (hasTxLockFree(txId) == true) must skip pre-verification
      // altogether (IF-WITDOS-2).
      ed25519VerifyCalls.set(0);
      Mempool.Result duplicateRes = mempool.admit(txCbor);
      // CN78: the held duplicate is now refused (was an idempotent Accepted).
      assertInstanceOf(Mempool.Rejected.class, duplicateRes);
      assertTrue(Mempool.isHeldDuplicate((Mempool.Rejected) duplicateRes));
      assertEquals(
          0,
          ed25519VerifyCalls.get(),
          "Duplicate admit must skip off-monitor Ed25519 pre-verification via hasTxLockFree");

      // 2. Verify Ed25519 witness verification in add(Tx) also runs outside synchronized (mempool).
      heldLockDuringEd25519Verify.set(false);
      ed25519VerifyCalls.set(0);
      byte[] txId2 = Blake2b.hash256(new byte[] {0x66});
      Transaction tx2 =
          new Transaction(
              txId2,
              List.of(input2),
              List.of(new Transaction.Output(addr, Transaction.Value.ada(2_000_000))),
              0L);
      // HC29: the witness signs tx2's real id, the hash of its body.
      assertTrue(
          mempool.add(
              MempoolTxs.signed(
                  tx2,
                  id ->
                      new WitnessSet(
                          List.of(new WitnessSet.VkeyWitness(vkey, Ed25519.sign(seed, id)))))));
      assertFalse(
          heldLockDuringEd25519Verify.get(),
          "Valid witness Ed25519 verification in add(Tx) must run outside synchronized (mempool)");
      assertEquals(
          1,
          ed25519VerifyCalls.get(),
          "Valid witness in add(Tx) must be verified once off-monitor and skipped under the"
              + " monitor");
      assertNull(
          Witnessing.currentPreverifiedForTest(),
          "Preverified ThreadLocal must be cleared after add(Tx) returns");
    } finally {
      Witnessing.setVerifyObserverForTest(null);
    }
  }
}
