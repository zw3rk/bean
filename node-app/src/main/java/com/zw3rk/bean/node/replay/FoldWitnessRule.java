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
package com.zw3rk.bean.node.replay;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.conway.Witnessing;
import java.nio.ByteBuffer;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

/**
 * The required-witness rule of the import fold ({@link MultiEraReplay}): every key a transaction
 * needs has signed it (C7), as far as a fold that carries the UTxO and each output's payment
 * credential can judge it.
 *
 * <p>The ledger's rule (cardano-ledger a8202cd7f3 {@code validateNeededWitnesses}, {@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxow.hs:423-434}; relays' revision
 * cardano-ledger-conway-1.22.1.0 {@code :421-432}): {@code needed \ provided} is empty, else {@code
 * MissingVKeyWitnessesUTXOW}. {@code provided} is the key hash of every vkey witness and the
 * address root of every bootstrap witness ({@code keyHashWitnessesTxWits}, {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Core.hs:542-548}; relays {@code :506-512}). {@code
 * needed} is ({@code getShelleyWitsVKeyNeededNoGov}, {@code Shelley/UTxO.hs:205-251}; relays {@code
 * :217-263}; with the required signers from Alonzo, {@code Alonzo/UTxO.hs:414-428}, and the voters
 * in Conway, {@code Conway/UTxO.hs:172-195}):
 *
 * <p><b>What this fold judges exactly:</b>
 *
 * <ul>
 *   <li>the payment key of every output the transaction <em>consumes</em> that sits at a Shelley
 *       address with a key payment credential, whatever its staking part (base, pointer,
 *       enterprise): a vkey witness of that key;
 *   <li>every consumed output at a Byron address: a bootstrap witness whose key, chain code and
 *       attributes give the address root, and whose signature over the transaction id verifies;
 *   <li>the keys the body names: of its withdrawals' reward accounts, of its certificates, of the
 *       owners of a pool it registers, its required signers, and the key voters of its votes.
 * </ul>
 *
 * <p><b>What it does not judge:</b>
 *
 * <ul>
 *   <li><b>a consumed output at a script address.</b> The ledger asks for the script and runs it;
 *       this fold runs no script, native or Plutus, so a block may spend such an output without
 *       authority and the fold takes it;
 *   <li>the keys of inputs the transaction names and does not consume: the collateral of a valid
 *       transaction and the inputs of a failed one. The fold does not look those outputs up;
 *   <li>the genesis delegates' signatures on a protocol-parameter update before Conway ({@code
 *       witsVKeyNeededGenDelegs}): the delegation map is ledger state this fold does not have;
 *   <li>a bootstrap witness that is present and does not verify, when no consumed output needs it
 *       (the ledger refuses every invalid witness; the fold's signature pass covers vkey
 *       witnesses);
 *   <li><b>a Byron transaction</b> (in a Byron block). Its witness is checked against the whole
 *       address of the output it spends, attributes included ({@code validateWitness}, {@code
 *       eras/byron/ledger/impl/src/Cardano/Chain/UTxO/Validation.hs:298-331}), and the fold keeps
 *       the address root only.
 * </ul>
 */
final class FoldWitnessRule {

  private FoldWitnessRule() {}

  /**
   * The first key hash the transaction needs and no witness provides, as hex, or {@code null} when
   * none is missing.
   *
   * @param consumedCredentials the payment credentials of the outputs the transaction consumed,
   *     {@value CoinUtxoMap#CREDENTIAL_BYTES} bytes each ({@link OutputCredential})
   */
  static String firstMissing(Transaction tx, WitnessSet witnessSet, byte[] consumedCredentials) {
    Set<ByteBuffer> provided = null; // built on the first key that is needed
    for (int at = 0; at < consumedCredentials.length; at += CoinUtxoMap.CREDENTIAL_BYTES) {
      byte kind = consumedCredentials[at];
      if (kind == OutputCredential.UNSPENDABLE) {
        // No witness can unlock an output whose address does not decode (ZD120).
        return "unspendable output: its Byron address does not decode";
      }
      if (kind == OutputCredential.KEY || kind == OutputCredential.BOOTSTRAP) {
        provided = provided != null ? provided : provided(tx, witnessSet);
        if (!provided.contains(ByteBuffer.wrap(consumedCredentials, at + 1, 28).slice())) {
          return HexFormat.of().formatHex(consumedCredentials, at + 1, at + 29);
        }
      }
    }
    for (byte[] keyHash : declaredKeyWitnesses(tx)) {
      provided = provided != null ? provided : provided(tx, witnessSet);
      if (!provided.contains(ByteBuffer.wrap(keyHash))) {
        return HexFormat.of().formatHex(keyHash);
      }
    }
    for (byte[] keyHash : tx.requiredSigners()) {
      provided = provided != null ? provided : provided(tx, witnessSet);
      if (!provided.contains(ByteBuffer.wrap(keyHash))) {
        return HexFormat.of().formatHex(keyHash);
      }
    }
    Governance.TxGovernance governance = tx.governance();
    Set<Governance.Voter> voters = governance == null ? Set.of() : governance.votes().keySet();
    for (Governance.Voter voter : voters) {
      Governance.Role role = voter.role();
      if (role == Governance.Role.CC_HOT_KEY
          || role == Governance.Role.DREP_KEY
          || role == Governance.Role.POOL_KEY) {
        provided = provided != null ? provided : provided(tx, witnessSet);
        if (!provided.contains(ByteBuffer.wrap(voter.hash()))) {
          return HexFormat.of().formatHex(voter.hash());
        }
      }
    }
    return null;
  }

  /**
   * The keys the body names, less what the fold cannot judge. From {@link LeiosPrototype#W49} the
   * owners of a pool registration sign only when the pool is new or the certificate changes
   * something but its BLS key ({@code poolOwnersWitnessRequired}, cardano-ledger {@code 7e72138b}
   * {@code Dijkstra/UTxO.hs:187-202}). That reads the pool's parameters, which this fold does not
   * hold, so it takes the owners of no pool registration there: the rule that does ({@code
   * WitnessValidator}) runs on every block the node validates. Every earlier generation keeps them.
   */
  private static List<byte[]> declaredKeyWitnesses(Transaction tx) {
    return LeiosPrototype.active().atLeast(LeiosPrototype.W49)
        ? Witnessing.keyWitnessesWithoutExemptOwners(tx, registration -> false)
        : tx.requiredKeyWitnesses();
  }

  /**
   * The key hashes a witness set provides: {@code Blake2b-224} of every vkey witness's key (their
   * signatures are verified by the fold's signature pass), and the address root of every bootstrap
   * witness whose signature over the transaction id verifies.
   */
  private static Set<ByteBuffer> provided(Transaction tx, WitnessSet witnessSet) {
    Set<ByteBuffer> provided = new HashSet<>();
    for (WitnessSet.VkeyWitness witness : witnessSet.vkeyWitnesses()) {
      provided.add(ByteBuffer.wrap(Blake2b.hash224(witness.vkey())));
    }
    for (WitnessSet.BootstrapWitness witness : witnessSet.bootstrapWitnesses()) {
      if (witness instanceof WitnessSet.BootstrapWitness.Valid valid
          && valid.verifySignature(tx.txId())) {
        provided.add(ByteBuffer.wrap(valid.addressRoot()));
      }
    }
    return provided;
  }
}
