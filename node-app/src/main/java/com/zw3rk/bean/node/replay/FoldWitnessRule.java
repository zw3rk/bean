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
 * <p><b>CN16, script payment credentials:</b> a consumed output at a script address needs its
 * script hash supplied ({@code MissingScriptWitnessesUTXOW}, {@code Utxow.hs:389-397}). The hash is
 * supplied by the witness set (a native or Plutus script). A transaction of a Babbage-or-later era
 * may also supply it from a reference script held by a reference input or a spent output; the fold
 * keeps no output scripts, so a transaction with reference inputs is not judged, and a script
 * supplied only by a spent output's own reference script is a known false positive of this rule.
 * Hence it is count-first: always counted ({@link #missingScriptWitnesses}), refused only under
 * {@value #ENFORCE_MISSING_SCRIPT_PROPERTY} (default off). A failed ({@code is_valid=false})
 * transaction consumes only its collateral, so its spend inputs are not judged.
 *
 * <p><b>What it does not judge:</b>
 *
 * <ul>
 *   <li><b>the execution of a script.</b> A consumed output at a script address needs its script
 *       as a witness (CN16, below); the fold never runs it, native or Plutus, so a script that is
 *       present is taken as authorised. The other script purposes (certificates, withdrawals,
 *       votes, minting) are not collected;
 *   <li>the keys of inputs the transaction names and does not consume: the collateral of a valid
 *       transaction and the inputs of a failed one. The fold does not look those outputs up;
 *   <li>the genesis delegates' signatures on a protocol-parameter update before Conway ({@code
 *       witsVKeyNeededGenDelegs}): the delegation map is ledger state this fold does not have;
 *   <li>a bootstrap witness that is present and does not verify, when no consumed output needs it
 *       (the ledger refuses every invalid witness with {@code InvalidWitnessesUTXOW}; the fold's
 *       signature pass covers vkey witnesses). CN6: {@link #invalidBootstrapWitness} finds it; the
 *       fold always COUNTS it and refuses only under {@value #ENFORCE_INVALID_BOOTSTRAP_PROPERTY}
 *       (default off, count-first);
 *   <li><b>a Byron transaction</b> (in a Byron block). Its witness is checked against the whole
 *       address of the output it spends, attributes included ({@code validateWitness}, {@code
 *       eras/byron/ledger/impl/src/Cardano/Chain/UTxO/Validation.hs:298-331}), and the fold keeps
 *       the address root only.
 * </ul>
 */
final class FoldWitnessRule {

  /**
   * CN6, default-off: refuse a transaction with a bootstrap witness whose signature does not verify
   * even when no consumed output needs its address root. Read when a transaction carries a
   * bootstrap witness that does not verify and nothing else is missing.
   */
  static final String ENFORCE_INVALID_BOOTSTRAP_PROPERTY =
      "cardano.bean.foldInvalidBootstrapWitness.enforce";

  /**
   * CN6 disagreement counter: transactions {@link #firstMissing} judged complete that carry an
   * invalid bootstrap witness no consumed output needs. A process-wide monotonic count, exported
   * by {@link ImportFoldSpanMain}; the rule itself stays a pure function of its inputs.
   */
  private static final java.util.concurrent.atomic.LongAdder INVALID_UNNEEDED_BOOTSTRAP =
      new java.util.concurrent.atomic.LongAdder();

  /** CN6: the count of invalid bootstrap witnesses no consumed output needed, so far. */
  static long invalidUnneededBootstrapWitnesses() {
    return INVALID_UNNEEDED_BOOTSTRAP.sum();
  }

  /**
   * CN16, default-off: refuse a transaction that spends a script-locked output without supplying
   * its script ({@code MissingScriptWitnessesUTXOW}). Counted always.
   */
  static final String ENFORCE_MISSING_SCRIPT_PROPERTY =
      "cardano.bean.foldMissingScriptWitness.enforce";

  /** CN16 disagreement counter: transactions with a spent script credential no witness supplies. */
  private static final java.util.concurrent.atomic.LongAdder MISSING_SCRIPT =
      new java.util.concurrent.atomic.LongAdder();

  /** CN16: the count of transactions that spent a script-locked output without its script. */
  static long missingScriptWitnesses() {
    return MISSING_SCRIPT.sum();
  }

  private FoldWitnessRule() {}

  /**
   * CN6: the address root, as hex, of the first bootstrap witness of {@code tx} whose signature over
   * the transaction id does not verify, or {@code null} when every bootstrap witness verifies. The
   * ledger fails every such witness ({@code InvalidWitnessesUTXOW}, cardano-ledger {@code
   * Utxow.hs}) whether or not an output needs it; {@link #firstMissing} sees it only when one does.
   * A malformed witness does not decode and is refused with the transaction itself.
   */
  static String invalidBootstrapWitness(Transaction tx, WitnessSet witnessSet) {
    for (WitnessSet.BootstrapWitness witness : witnessSet.bootstrapWitnesses()) {
      if (witness instanceof WitnessSet.BootstrapWitness.Valid valid
          && !valid.verifySignature(tx.txId())) {
        return HexFormat.of().formatHex(valid.addressRoot());
      }
    }
    return null;
  }

  /**
   * The first key hash the transaction needs and no witness provides, as hex, or {@code null} when
   * none is missing.
   *
   * @param consumedCredentials the payment credentials of the outputs the transaction consumed,
   *     {@value CoinUtxoMap#CREDENTIAL_BYTES} bytes each ({@link OutputCredential})
   */
  static String firstMissing(Transaction tx, WitnessSet witnessSet, byte[] consumedCredentials) {
    return firstMissing(tx, witnessSet, consumedCredentials, false);
  }

  /**
   * As {@link #firstMissing(Transaction, WitnessSet, byte[])}; {@code failed} marks an {@code
   * is_valid=false} transaction, whose credentials are its collateral's: no script is judged.
   */
  static String firstMissing(
      Transaction tx, WitnessSet witnessSet, byte[] consumedCredentials, boolean failed) {
    Set<ByteBuffer> provided = null; // built on the first key that is needed
    byte[] unsuppliedScript = null; // CN16: the first spent script hash nothing supplies
    Set<ByteBuffer> scripts = null;
    for (int at = 0; at < consumedCredentials.length; at += CoinUtxoMap.CREDENTIAL_BYTES) {
      byte kind = consumedCredentials[at];
      if (kind == OutputCredential.UNSPENDABLE) {
        // No witness can unlock an output whose address does not decode (ZD120).
        return "unspendable output: its Byron address does not decode";
      }
      if (kind == OutputCredential.SCRIPT
          && !failed
          && unsuppliedScript == null
          && tx.referenceInputs().isEmpty()) {
        scripts = scripts != null ? scripts : suppliedScripts(witnessSet);
        ByteBuffer hash = ByteBuffer.wrap(consumedCredentials, at + 1, 28).slice();
        if (!scripts.contains(hash)) {
          unsuppliedScript = java.util.Arrays.copyOfRange(consumedCredentials, at + 1, at + 29);
        }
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
    if (unsuppliedScript != null) {
      if (MISSING_SCRIPT.sum() < 5) { // bounded: the first few, the counter has the rest
        System.getLogger(FoldWitnessRule.class.getName())
            .log(
                System.Logger.Level.WARNING,
                "CN16 transaction {0} spends a script output whose script {1} no witness supplies"
                    + " (counted, admitted unless {2})",
                HexFormat.of().formatHex(tx.txId()),
                HexFormat.of().formatHex(unsuppliedScript),
                ENFORCE_MISSING_SCRIPT_PROPERTY);
      }
      MISSING_SCRIPT.increment();
      if (Boolean.getBoolean(ENFORCE_MISSING_SCRIPT_PROPERTY)) {
        return "MissingScriptWitnessesUTXOW: script " + HexFormat.of().formatHex(unsuppliedScript);
      }
    }
    // CN6: nothing is missing. An invalid bootstrap witness that nothing needed is a divergence
    // from the ledger (InvalidWitnessesUTXOW): counted always, refused only when the flag is on.
    String invalid = invalidBootstrapWitness(tx, witnessSet);
    if (invalid != null) {
      INVALID_UNNEEDED_BOOTSTRAP.increment();
      if (Boolean.getBoolean(ENFORCE_INVALID_BOOTSTRAP_PROPERTY)) {
        return "InvalidWitnessesUTXOW: bootstrap witness " + invalid;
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

  /** CN16: the hashes of the native and Plutus scripts the witness set carries. */
  private static Set<ByteBuffer> suppliedScripts(WitnessSet witnessSet) {
    Set<ByteBuffer> hashes = new HashSet<>();
    for (WitnessSet.NativeScriptWitness script : witnessSet.nativeScripts()) {
      hashes.add(ByteBuffer.wrap(script.scriptHash()));
    }
    for (List<WitnessSet.PlutusScript> plutus :
        List.of(
            witnessSet.plutusV1Scripts(),
            witnessSet.plutusV2Scripts(),
            witnessSet.plutusV3Scripts())) {
      for (WitnessSet.PlutusScript script : plutus) {
        hashes.add(ByteBuffer.wrap(script.scriptHash()));
      }
    }
    return hashes;
  }
}
