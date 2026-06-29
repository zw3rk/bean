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

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

/**
 * The cryptographic core of the Conway UTXOW rule:
 *
 * <ul>
 *   <li><b>validity</b> — every vkey witness must be a valid Ed25519 signature, by its vkey, over
 *       the transaction id (the Blake2b-256 of the tx body);
 *   <li><b>completeness</b> — every required signer (the key-hash payment credentials of the spent
 *       inputs plus the explicit required_signers) must have a corresponding vkey witness present,
 *       i.e. some witnessed vkey whose Blake2b-224 hash equals the required key-hash.
 * </ul>
 *
 * Witnesses required by scripts (script-locked inputs), withdrawals and certificates are handled by
 * their own rules and are not part of this set yet.
 */
public final class Witnessing {

  private static final HexFormat HEX = HexFormat.of(); // reused on the witness-validation path

  private Witnessing() {}

  /**
   * True iff every vkey witness in {@code witnessSet} is a valid Ed25519 signature, by its vkey,
   * over {@code tx}'s id. An empty witness set is vacuously valid (there are no invalid witnesses).
   */
  public static boolean vkeyWitnessesValid(Transaction tx, WitnessSet witnessSet) {
    return vkeyWitnessesValid(tx.txId(), witnessSet);
  }

  /**
   * True iff every vkey witness is a valid Ed25519 signature, by its vkey, over {@code txId}. This
   * is the <b>era-independent</b> UTXOW witness rule: from Shelley through Conway a vkey witness
   * signs the transaction id (= {@code Blake2b256} of the transaction body), so the same check
   * validates every segwit era's witnesses given only the tx id and the decoded witness set — no
   * need to fully decode the (era-varying) body. Confirmed against real mainnet: 151,477
   * transactions across Shelley/Allegra/Mary/Alonzo/Babbage/Conway, zero invalid witnesses ({@code
   * MultiEraWitnessIT}).
   */
  public static boolean vkeyWitnessesValid(byte[] txId, WitnessSet witnessSet) {
    for (WitnessSet.VkeyWitness witness : witnessSet.vkeyWitnesses()) {
      if (!Ed25519.verify(witness.vkey(), txId, witness.signature())) {
        return false;
      }
    }
    return true;
  }

  /**
   * The verification keys whose Ed25519 signatures over {@code txId} do <b>not</b> verify — the
   * offending witnesses of an {@code InvalidWitnessesUTXOW} failure. Empty when every witness is
   * valid. Keeps the (crypto) verification confined to this helper so {@link LedgerValidator} can
   * surface the structured {@link ConwayApplyTxErr.InvalidWitnesses} reject reason (#102).
   */
  public static List<byte[]> invalidVkeys(byte[] txId, WitnessSet witnessSet) {
    List<byte[]> bad = new ArrayList<>();
    for (WitnessSet.VkeyWitness witness : witnessSet.vkeyWitnesses()) {
      if (!Ed25519.verify(witness.vkey(), txId, witness.signature())) {
        bad.add(witness.vkey());
      }
    }
    return bad;
  }

  /** A transaction paired with its witness set — the unit of {@link #allVkeyWitnessesValid}. */
  public record TxWitnesses(Transaction tx, WitnessSet witnessSet) {}

  /**
   * One independent vkey verification: a 32-byte {@code vkey}, the {@code message} it signs (the
   * 32-byte transaction id), and its 64-byte {@code signature}. The atomic unit of a batch — see
   * {@link #flattenVkeyVerifications}.
   */
  public record VkeyVerification(byte[] vkey, byte[] message, byte[] signature) {}

  /**
   * Flatten a batch of transactions+witness sets to its independent (vkey, message=txId, signature)
   * verifications. Each witness is paired with <em>its own</em> transaction's id, so the flattening
   * preserves per-tx signing semantics exactly. This is the input both the parallel per-verify path
   * ({@link #allVkeyWitnessesValid}) and an external batch verifier consume.
   */
  public static List<VkeyVerification> flattenVkeyVerifications(List<TxWitnesses> batch) {
    List<VkeyVerification> tasks = new ArrayList<>();
    for (TxWitnesses tw : batch) {
      byte[] txId = tw.tx().txId();
      for (WitnessSet.VkeyWitness witness : tw.witnessSet().vkeyWitnesses()) {
        tasks.add(new VkeyVerification(witness.vkey(), txId, witness.signature()));
      }
    }
    return tasks;
  }

  /**
   * Verify every vkey witness across <em>all</em> of {@code batch} at once, in parallel. Returns
   * the same result as ANDing {@link #vkeyWitnessesValid} over each pair — vacuously {@code true}
   * for an empty batch — but the independent Ed25519 verifications (which number in the hundreds to
   * thousands across a whole block's transactions) run across cores instead of one at a time.
   *
   * <p>Witness verification is <b>pure</b> (a signature over the txid, no ledger state), so this is
   * safe to run as a single pass <em>ahead of</em> the sequential UTxO application — the
   * block-level complement to the per-tx {@link #vkeyWitnessesValid}. Parallelism is
   * <b>fork/join</b> data-parallelism (the common pool), <b>not</b> virtual threads: each verify is
   * CPU-bound, so virtual threads — which exist to cheaply park on blocking I/O — would multiplex
   * onto the same carrier set and give no speed-up. Measured ~4× at a busy block (1024 witnesses);
   * see {@code WitnessVerifyBench} and {@code
   * lode/research/performance/chain-sync-and-block-adoption.md} §6 T2.4. The stream short-circuits
   * on the first invalid witness.
   */
  public static boolean allVkeyWitnessesValid(List<TxWitnesses> batch) {
    return flattenVkeyVerifications(batch).parallelStream()
        .allMatch(v -> Ed25519.verify(v.vkey(), v.message(), v.signature()));
  }

  /** The hex-encoded Blake2b-224 hashes of the vkeys present as witnesses (the signers). */
  public static Set<String> presentKeyHashHexes(WitnessSet witnessSet) {
    HexFormat hex = HEX;
    Set<String> present = new HashSet<>();
    for (WitnessSet.VkeyWitness witness : witnessSet.vkeyWitnesses()) {
      present.add(hex.formatHex(Blake2b.hash224(witness.vkey())));
    }
    return present;
  }

  /**
   * The first required key-hash absent from {@code presentKeyHashHexes}, or {@code null} if all
   * required signers are present. A witness matches a required key-hash when {@code
   * Blake2b-224(vkey)} equals it.
   */
  public static byte[] firstMissingKeyHash(
      Set<String> presentKeyHashHexes, List<byte[]> requiredKeyHashes) {
    HexFormat hex = HEX;
    for (byte[] required : requiredKeyHashes) {
      if (!presentKeyHashHexes.contains(hex.formatHex(required))) {
        return required;
      }
    }
    return null;
  }

  /**
   * All required key-hashes absent from {@code presentKeyHashHexes}, as formatted hex strings.
   * Returns an empty list when all required signers are present.
   */
  public static List<String> missingKeyHashHexes(
      Set<String> presentKeyHashHexes, List<byte[]> requiredKeyHashes) {
    HexFormat hex = HEX;
    List<String> missing = new ArrayList<>();
    for (byte[] required : requiredKeyHashes) {
      String h = hex.formatHex(required);
      if (!presentKeyHashHexes.contains(h)) {
        missing.add(h);
      }
    }
    return missing;
  }
}
