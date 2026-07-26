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

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Verifies the CLAUDE.md byte[]-in-record rule: mutating a constructor argument after construction
 * must not affect the stored value (the record defensively copies in its compact constructor).
 */
final class ByteArrayDefensiveCopyTest {

  @Test
  @DisplayName("AssetId owns policy and asset-name bytes at construction and exposure")
  void assetIdOwnsArrays() {
    byte[] policyId = {1, 2};
    byte[] assetName = {3, 4};
    AssetId assetId = new AssetId(policyId, assetName);

    policyId[0] = 99;
    assetName[0] = 99;
    assertArrayEquals(new byte[] {1, 2}, assetId.policyId());
    assertArrayEquals(new byte[] {3, 4}, assetId.assetName());

    assetId.policyId()[0] = 88;
    assetId.assetName()[0] = 88;
    assertArrayEquals(new byte[] {1, 2}, assetId.policyId());
    assertArrayEquals(new byte[] {3, 4}, assetId.assetName());
  }

  @Test
  @DisplayName("Credential owns its hash at construction and exposure")
  void credentialOwnsHash() {
    byte[] hash = new byte[28];
    hash[0] = 1;
    Credential credential = Credential.keyHash(hash);

    hash[0] = 99;
    assertEquals(1, credential.hash()[0]);
    credential.hash()[0] = 88;
    assertEquals(1, credential.hash()[0]);
  }

  @Test
  @DisplayName("Nonce owns its value at construction and exposure")
  void nonceOwnsValue() {
    byte[] value = {1, 2};
    Nonce nonce = new Nonce(value);

    value[0] = 99;
    assertArrayEquals(new byte[] {1, 2}, nonce.value());
    nonce.value()[0] = 88;
    assertArrayEquals(new byte[] {1, 2}, nonce.value());
  }

  @Test
  @DisplayName("certificate byte values own arrays and nested collection elements")
  void certificatesOwnArraysAndCollections() {
    byte[] poolId = {1};
    byte[] vrfKeyHash = {2};
    byte[] rewardAccount = {3};
    byte[] owner = {4};
    List<byte[]> owners = new ArrayList<>();
    owners.add(owner);
    List<String> relays = new ArrayList<>();
    relays.add("relay");
    Cert.PoolRegister registration =
        new Cert.PoolRegister(poolId, vrfKeyHash, null, 0, 0, 0.0, rewardAccount, owners, relays);

    poolId[0] = 99;
    vrfKeyHash[0] = 99;
    rewardAccount[0] = 99;
    owner[0] = 99;
    owners.clear();
    relays.clear();
    assertEquals(1, registration.poolId()[0]);
    assertEquals(2, registration.vrfKeyHash()[0]);
    assertEquals(3, registration.rewardAccount()[0]);
    assertEquals(4, registration.owners().getFirst()[0]);
    assertEquals(List.of("relay"), registration.relays());

    registration.poolId()[0] = 88;
    registration.vrfKeyHash()[0] = 88;
    registration.rewardAccount()[0] = 88;
    registration.owners().getFirst()[0] = 88;
    assertEquals(1, registration.poolId()[0]);
    assertEquals(2, registration.vrfKeyHash()[0]);
    assertEquals(3, registration.rewardAccount()[0]);
    assertEquals(4, registration.owners().getFirst()[0]);

    byte[] retiredPoolId = {5};
    Cert.PoolRetire retire = new Cert.PoolRetire(retiredPoolId, 7);
    retiredPoolId[0] = 99;
    retire.poolId()[0] = 88;
    assertEquals(5, retire.poolId()[0]);

    byte[] stakePoolId = {6};
    Cert.Delegatee.Stake stake = new Cert.Delegatee.Stake(stakePoolId);
    stakePoolId[0] = 99;
    stake.poolId()[0] = 88;
    assertEquals(6, stake.poolId()[0]);

    byte[] stakeVotePoolId = {7};
    Cert.Delegatee.StakeVote stakeVote =
        new Cert.Delegatee.StakeVote(
            stakeVotePoolId, new Cert.DRep.Cred(Credential.keyHash(new byte[28])));
    stakeVotePoolId[0] = 99;
    stakeVote.poolId()[0] = 88;
    assertEquals(7, stakeVote.poolId()[0]);

    List<Cert> certs = new ArrayList<>();
    certs.add(retire);
    Certificates certificates = new Certificates(0, 0, false, 0, 0, certs);
    certs.clear();
    assertEquals(List.of(retire), certificates.certs());
  }

  @Test
  @DisplayName("pool distribution owns its entries and each entry's hashes")
  void poolDistributionOwnsValues() {
    byte[] poolId = {1};
    byte[] vrfKeyHash = {2};
    PoolDistribution.PoolStake stake = new PoolDistribution.PoolStake(poolId, vrfKeyHash, 1, 2, 3);
    List<PoolDistribution.PoolStake> pools = new ArrayList<>();
    pools.add(stake);
    PoolDistribution distribution = new PoolDistribution(pools, 3);

    poolId[0] = 99;
    vrfKeyHash[0] = 99;
    pools.clear();
    assertEquals(1, distribution.pools().size());
    assertEquals(1, stake.poolId()[0]);
    assertEquals(2, stake.vrfKeyHash()[0]);

    stake.poolId()[0] = 88;
    stake.vrfKeyHash()[0] = 88;
    assertEquals(1, stake.poolId()[0]);
    assertEquals(2, stake.vrfKeyHash()[0]);
  }

  @Test
  @DisplayName("supported transaction value records own every exposed byte array")
  void transactionValueRecordsOwnArrays() {
    byte[] inputId = {1};
    Transaction.Input input = new Transaction.Input(inputId, 0);
    inputId[0] = 99;
    input.txId()[0] = 88;
    assertEquals(1, input.txId()[0]);

    byte[] address = {2};
    byte[] referenceScriptHash = {3};
    Transaction.Output output =
        new Transaction.Output(
            address, Transaction.Value.ada(1), 0, 0, null, referenceScriptHash, null, 0);
    address[0] = 99;
    referenceScriptHash[0] = 99;
    output.address()[0] = 88;
    output.referenceScriptHash()[0] = 88;
    assertEquals(2, output.address()[0]);
    assertEquals(3, output.referenceScriptHash()[0]);

    byte[] hash = {4};
    Transaction.Output.OutputDatum hashDatum = new Transaction.Output.OutputDatum(hash, null);
    hash[0] = 99;
    hashDatum.hash()[0] = 88;
    assertEquals(4, hashDatum.hash()[0]);

    byte[] inline = {5};
    Transaction.Output.OutputDatum inlineDatum = new Transaction.Output.OutputDatum(null, inline);
    inline[0] = 99;
    inlineDatum.inline()[0] = 88;
    assertEquals(5, inlineDatum.inline()[0]);

    byte[] rewardAccount = {6};
    Transaction.Withdrawal withdrawal = new Transaction.Withdrawal(rewardAccount, 1);
    rewardAccount[0] = 99;
    withdrawal.rewardAccount()[0] = 88;
    assertEquals(6, withdrawal.rewardAccount()[0]);

    byte[] cbor = {7};
    WitnessSet.PlutusScript script =
        new WitnessSet.PlutusScript(WitnessSet.PlutusScript.Language.V3, cbor);
    cbor[0] = 99;
    script.cbor()[0] = 88;
    assertEquals(7, script.cbor()[0]);
  }

  @Test
  @DisplayName("RawTx copies body/witnessSet/auxiliaryData")
  void rawTxClonesArrays() {
    byte[] body = {1, 2};
    byte[] wit = {3, 4};
    byte[] aux = {5, 6};
    RawTx tx = new RawTx(body, wit, aux, true);
    body[0] = 99;
    wit[0] = 99;
    aux[0] = 99;
    assertEquals(1, tx.body()[0]);
    assertEquals(3, tx.witnessSet()[0]);
    assertEquals(5, tx.auxiliaryData()[0]);
  }

  @Test
  @DisplayName("LedgerPoint copies hash")
  void ledgerPointClonesHash() {
    byte[] h = {7, 8};
    LedgerPoint p = new LedgerPoint(42, h);
    h[0] = 99;
    assertEquals(7, p.hash()[0]);
  }

  @Test
  @DisplayName("UtxoEntry copies referenceScriptHash")
  void utxoEntryClonesRefScriptHash() {
    byte[] hash = {0x11, 0x22};
    UtxoEntry e = new UtxoEntry(10L, null, null, MultiAsset.EMPTY, null, hash, null, 0);
    hash[0] = 99;
    assertEquals(0x11, e.referenceScriptHash()[0]);
  }

  @Test
  @DisplayName("WitnessSet.VkeyWitness copies vkey/signature")
  void vkeyWitnessClonesArrays() {
    byte[] vk = {1};
    byte[] sig = {2};
    WitnessSet.VkeyWitness w = new WitnessSet.VkeyWitness(vk, sig);
    vk[0] = 99;
    sig[0] = 99;
    assertEquals(1, w.vkey()[0]);
    assertEquals(2, w.signature()[0]);
  }
}
