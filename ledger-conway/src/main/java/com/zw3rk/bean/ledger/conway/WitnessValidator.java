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

import com.zw3rk.bean.crypto.BytesKey;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The Conway <b>UTXOW</b> rule: the witnessing half of transaction validation, split out of {@link
 * LedgerValidator} per ADR-0015 so the two rules the Cardano ledger STS keeps distinct are distinct
 * here too. {@code LedgerValidator} retains the UTXO rules and the orchestration, and invokes this
 * one exactly where it used to run the same checks inline.
 *
 * <p>The rules here are: every present vkey witness verifies over the tx id; every key-locked spent
 * input, required signer and required key-credential has a matching witness; every native script a
 * spent input / minting policy / reward account / certificate-voter-proposal credential needs is
 * satisfied, whether the witness set or a reference input supplies it; the ADR-04 bootstrap (Byron)
 * witness family; and the TX-10 missing/extraneous script-witness checks. Plutus scripts are
 * deferred here and decided by phase-2.
 *
 * <p><b>Shared state, not a copy.</b> The {@code utxo} map is the <em>same mutable instance</em>
 * {@link LedgerValidator} spends and produces into, so a witness check sees the block's intra-block
 * UTxO evolution exactly as it did when these rules lived in that class. The thread-safety contract
 * is therefore also the same: no internal synchronization, callers synchronize externally (see
 * {@link LedgerValidator}'s class javadoc).
 *
 * <p><b>Behaviour-preserving.</b> The split itself changed no rule — same checks, same order, same
 * exception types and reason strings (the tx-id rendering is still {@link LedgerValidator#id}, so
 * messages are identical by construction). Rules corrected since are named where they live (C2,
 * {@link #requireByronInputWitnesses}; C3, {@link NeededNativeScripts}).
 */
final class WitnessValidator {

  private static final HexFormat HEX = HexFormat.of(); // reused on the validation path

  /** The shared, mutable UTxO — the same instance {@link LedgerValidator} applies into. */
  private final Map<Transaction.Input, UtxoEntry> utxo;

  // T2: when an orchestrator has already verified every vkey witness in the block in one parallel
  // batch (Witnessing.allVkeyWitnessesValid), it sets this so the per-tx UTXOW rule skips the
  // now-redundant serial Ed25519 re-verify. Default false — the mempool path (single tx) and any
  // caller that has not pre-verified always do the per-tx check. Only ever set true when the batch
  // confirmed ALL of the block's witnesses valid, so it never weakens validation; a false batch
  // result leaves it false and the per-tx path runs as before (see requireWitnesses).
  private boolean vkeyWitnessesPreVerified = false;

  // ADR-04 owner gate. Bootstrap witnesses and discriminated Byron addresses are always decoded.
  // The witness a Byron input needs to be spent is always required (requireByronInputWitnesses,
  // C2); the rest of the bootstrap family affects acceptance only when the node explicitly enables
  // this gate.
  private boolean bootstrapWitnessEnforce = false;

  /**
   * A19: the native scripts a Dijkstra sub-transaction hierarchy provides at any of its levels, by
   * hex script hash, or null outside a hierarchy. See {@link LedgerValidator#setHierarchyScripts}.
   */
  private Map<String, NativeScript> hierarchyNativeScripts;

  /**
   * T14: the guards (Dijkstra body key 14) of the transaction this validator judges, which a {@link
   * NativeScript.RequireGuard} arm reads; empty for a Conway transaction. See {@link
   * LedgerValidator#setGuards}.
   */
  private Set<Credential> guards = Set.of();

  /**
   * J4 (Plutus V4 step L6): the hex hashes of the PlutusV4 scripts the witness set carries in key
   * 8, which {@link WitnessSet} does not hold; empty for every transaction before rc-2026w41. See
   * {@link LedgerValidator#setPlutusV4WitnessScripts}.
   */
  private Set<String> plutusV4WitnessHashes = Set.of();

  /**
   * Wire the state the UTXOW rules share with the UTXO rules: the (mutable) UTxO the transaction is
   * validated against. {@code networkId} is accepted for the call sites but read by no UTXOW rule:
   * upstream judges no spent input's network (HC39), so the bootstrap gate no longer does either.
   */
  WitnessValidator(Map<Transaction.Input, UtxoEntry> utxo, int networkId) {
    this.utxo = utxo;
  }

  /** See {@link LedgerValidator#setVkeyWitnessesPreVerified}, which owns the public contract. */
  void setVkeyWitnessesPreVerified(boolean preVerified) {
    this.vkeyWitnessesPreVerified = preVerified;
  }

  /** See {@link LedgerValidator#setBootstrapWitnessEnforce}, which owns the public contract. */
  void setBootstrapWitnessEnforce(boolean enforce) {
    this.bootstrapWitnessEnforce = enforce;
  }

  /** See {@link LedgerValidator#setHierarchyScripts}, which owns the public contract. */
  void setHierarchyNativeScripts(Map<String, NativeScript> scripts) {
    this.hierarchyNativeScripts = scripts == null ? null : Map.copyOf(scripts);
  }

  /**
   * Dijkstra's {@code poolOwnersWitnessRequired}: whether the owners of a pool-registration
   * certificate must sign. {@code null}, the default, is every era before Dijkstra: they always
   * must. See {@link LedgerValidator#poolOwnersWitnessRequired}, which owns the contract.
   */
  private java.util.function.Predicate<Cert.PoolRegister> poolOwnersRequired;

  void setPoolOwnersRequired(java.util.function.Predicate<Cert.PoolRegister> required) {
    this.poolOwnersRequired = required;
  }

  /**
   * {@code tx.requiredKeyWitnesses()} less the owners of every pool-registration certificate whose
   * owners need not sign. The decode adds each certificate's owners to that list once, a
   * certificate at a time and in wire order, so removing one occurrence per exempt owner takes back
   * exactly what the certificate added and leaves the same key needed for another reason (a
   * withdrawal, a delegation, another pool's owner) in place.
   */
  private List<byte[]> declaredKeyWitnesses(Transaction tx) {
    List<byte[]> declared = tx.requiredKeyWitnesses();
    if (poolOwnersRequired == null) {
      return declared;
    }
    List<byte[]> kept = null;
    for (Cert cert : tx.certificates().certs()) {
      if (cert instanceof Cert.PoolRegister registration
          && !registration.owners().isEmpty()
          && !poolOwnersRequired.test(registration)) {
        kept = kept == null ? new ArrayList<>(declared) : kept;
        for (byte[] owner : registration.owners()) {
          for (int i = 0; i < kept.size(); i++) {
            if (Arrays.equals(kept.get(i), owner)) {
              kept.remove(i);
              break;
            }
          }
        }
      }
    }
    return kept == null ? declared : kept;
  }

  /** See {@link LedgerValidator#setGuards}, which owns the public contract. */
  void setGuards(Set<Credential> guards) {
    this.guards = guards == null ? Set.of() : Set.copyOf(guards);
  }

  /** See {@link LedgerValidator#setPlutusV4WitnessScripts}, which owns the public contract. */
  void setPlutusV4WitnessHashes(Set<String> hashes) {
    this.plutusV4WitnessHashes = hashes == null ? Set.of() : Set.copyOf(hashes);
  }

  /** Whether this level belongs to a hierarchy, whose script equality is judged once (A19). */
  boolean judgesHierarchyLevel() {
    return hierarchyNativeScripts != null;
  }

  /**
   * The transaction id, hex-rendered for a reject message. Delegates to {@link LedgerValidator#id}
   * rather than re-deriving it, so every reason string these rules throw stays byte-identical to
   * the one they threw when they lived in that class (ADR-0015).
   */
  private static String id(Transaction tx) {
    return LedgerValidator.id(tx);
  }

  /**
   * Enforce the UTXOW rule's witness checks. Every present vkey witness must be a valid signature
   * over the tx id. Every key-locked <em>spendable</em> input — {@code inputs ∪ collateral}, see
   * {@link #spendableInputs}, independent of {@code spentInputs} — and every explicit
   * required_signer must have a matching witness ({@code Blake2b-224(vkey)} == the key-hash). Every
   * script-locked spent input whose script is a native script the transaction provides, in the
   * witness set or by reference ({@link NeededNativeScripts}), must have that script satisfied (by
   * the signers and the validity interval); script-locked inputs without a matching native script
   * (a Plutus script, or none provided) are deferred, not rejected.
   */
  void requireWitnesses(
      Transaction tx, WitnessSet witnessSet, List<Transaction.Input> spentInputs) {
    // The vkey hashes, read once and only when something needs them: a native script evaluated
    // ahead of the signature pass must not add a second walk over the witnesses (WITDOS).
    PresentKeyHashes signers = new PresentKeyHashes(witnessSet);
    requireNativeScripts(tx, witnessSet, spentInputs, signers);
    requireVkeyWitnesses(tx, witnessSet, signers);
  }

  /**
   * L5: UTXOW's first test alone ({@code validateFailedBabbageScripts}, every failing needed native
   * script as one set). A caller that also runs {@link #requireScriptWitnesses} and the
   * script-purpose plan runs this, then those, then {@link #requireVkeyWitnesses}: upstream's order
   * (cardano-ledger {@code a8202cd7f3} {@code Babbage/Rules/Utxow.hs:364-387}).
   */
  void requireNativeScripts(
      Transaction tx, WitnessSet witnessSet, List<Transaction.Input> spentInputs) {
    requireNativeScripts(tx, witnessSet, spentInputs, new PresentKeyHashes(witnessSet));
  }

  /**
   * L5: UTXOW's signature tests alone — {@code validateVerifiedWits} (vkey and bootstrap), then
   * {@code validateNeededWitnesses} — which upstream runs after the script, datum and redeemer
   * tests. See {@link #requireNativeScripts}.
   */
  void requireVkeyWitnesses(Transaction tx, WitnessSet witnessSet) {
    requireVkeyWitnesses(tx, witnessSet, new PresentKeyHashes(witnessSet));
  }

  private void requireNativeScripts(
      Transaction tx,
      WitnessSet witnessSet,
      List<Transaction.Input> spentInputs,
      PresentKeyHashes signers) {
    HexFormat hex = HEX;
    NeededNativeScripts nativeByHash = new NeededNativeScripts(tx, witnessSet);
    // HC41: ScriptWitnessNotValidatingUTXOW is UTXOW's FIRST test (validateFailedBabbageScripts,
    // cardano-ledger a8202cd7f3 Babbage/Rules/Utxow.hs:364), ahead of validateVerifiedWits and
    // validateNeededWitnesses (:383-387), and it reports the whole set of failing native scripts.
    // So every needed native script is judged before any signature, and the failures accumulate.
    Set<String> failingNative = new java.util.TreeSet<>();
    String firstFailing = null;
    for (Transaction.Input input : spentInputs) {
      UtxoEntry entry = utxo.get(input);
      if (entry == null) {
        continue;
      }
      Credential cred = entry.paymentCredential();
      if (cred != null && cred.isScript()) {
        NativeScript script = nativeByHash.get(hex.formatHex(cred.hash()));
        if (script != null
            && !script.satisfiedBytes(
                signers.get(),
                tx.validityInterval().start(),
                tx.validityInterval().end(),
                guards)) {
          failingNative.add(hex.formatHex(cred.hash()));
          if (firstFailing == null) {
            firstFailing = "input " + input;
          }
        }
        // else: a Plutus script, or no script provided — deferred, not rejected.
      }
    }
    // TX-9: a NATIVE minting policy must be satisfied just like a script-locked input. Each
    // distinct policy id in the mint/burn bundle is a "minting script needed" (cardano-ledger
    // getMintingScriptsNeeded — Conway folds it into getScriptsNeeded); when its script is
    // provided as a native script it must evaluate true against the signers and validity
    // interval. Plutus minting policies (a Plutus script is provided, or none) are deferred.
    firstFailing =
        collectFailingNativeScripts(
            tx,
            mintPolicyHashes(tx),
            nativeByHash,
            signers,
            "minting policy",
            failingNative,
            firstFailing);
    // TX-9: a script-credential reward account's native script must likewise be satisfied
    // (cardano-ledger getRewardingScriptsNeeded). Key-credential reward accounts are handled via
    // requiredKeyWitnesses below. Plutus reward scripts defer.
    firstFailing =
        collectFailingNativeScripts(
            tx,
            rewardScriptHashes(tx),
            nativeByHash,
            signers,
            "reward account",
            failingNative,
            firstFailing);
    // TX-9: a script-credential certificate / governance voter / proposal-guardrail native script
    // must likewise be satisfied (cardano-ledger certifying/voting/proposing scripts needed).
    firstFailing =
        collectFailingNativeScripts(
            tx,
            scriptCredentialNeeds(tx),
            nativeByHash,
            signers,
            "script credential",
            failingNative,
            firstFailing);
    if (!failingNative.isEmpty()) {
      // ScriptWitnessNotValidatingUTXOW (UTXOW Sum 4): every failing native script by its 28-byte
      // script hash (#102), in the Set's order.
      throw new ValidationException(
          "native script not satisfied for "
              + firstFailing
              + (failingNative.size() > 1 ? " (+" + (failingNative.size() - 1) + " more)" : "")
              + " in tx "
              + id(tx),
          new ConwayApplyTxErr.FailingNativeScripts(
              failingNative.stream().map(hex::parseHex).toList()));
    }
  }

  private void requireVkeyWitnesses(
      Transaction tx, WitnessSet witnessSet, PresentKeyHashes signers) {
    // The Ed25519 vkey-witness check is the costly part of UTXOW. Skip it here only when the
    // orchestrator already verified the whole block's witnesses in one parallel batch (T2); that
    // batch covers a superset of these (every block tx), so a true result means these are valid
    // too. Otherwise verify per-tx as before. The completeness/script checks below always run.
    if (!vkeyWitnessesPreVerified) {
      // InvalidWitnessesUTXOW (UTXOW Sum 1): verify every vkey witness in a single pass and collect
      // the NonEmpty (VKey Witness) whose Ed25519 signatures over this tx id do not verify (#102).
      List<byte[]> badVkeys = Witnessing.invalidVkeys(tx.txId(), witnessSet);
      if (!badVkeys.isEmpty()) {
        throw new ValidationException(
            "invalid vkey witness in tx " + id(tx),
            new ConwayApplyTxErr.InvalidWitnesses(badVkeys));
      }
    }
    // Single spendable-inputs union (inputs ∪ collateral, de-duplicated in wire order) reused
    // for both the bootstrap witness check and the payment-key witness loop below.
    final List<Transaction.Input> spendable = spendableInputs(tx);
    Set<String> bootstrapNeededSigners = requireBootstrapWitnesses(tx, witnessSet, spendable);
    List<byte[]> requiredKeys = new ArrayList<>();
    // L-COLW / catalogue UTX-32. The vkey-need set is `spendableInputsTxBodyF` = inputs ∪
    // collateral — NOT the caller's spend set and NOT the read set. It is derived from the
    // transaction, never from `spentInputs`, so no caller can narrow it: a Plutus tx that names a
    // third party's vkey-locked UTxO as collateral without their signature is a
    // MissingVKeyWitnessesUTXOW upstream, and bean used to admit, diffuse and pack it. This was
    // previously wired only under `bootstrapWitnessEnforce` (a Byron-specific, default-off gate);
    // that gate now covers the Byron bootstrap arm alone, which is where it belongs.
    for (Transaction.Input input : spendable) {
      UtxoEntry entry = utxo.get(input);
      if (entry == null) {
        continue; // unresolved (bare test input / not present)
      }
      Credential cred = entry.paymentCredential();
      if (cred != null && !cred.isScript()) {
        requiredKeys.add(cred.hash()); // key-locked input: its payment key must sign
      }
    }
    requiredKeys.addAll(tx.requiredSigners());
    // Reward-account, certificate and pool-owner key-credentials must also witness (H-2): a tx that
    // withdraws rewards, deregisters/delegates a key stake credential, or registers a pool must
    // carry those signatures. Script-credential authorizers are excluded at decode (script-locked,
    // deferred like script inputs).
    requiredKeys.addAll(declaredKeyWitnesses(tx));
    // RV1: the third union of Conway's need set, `voterWitnesses` (cardano-ledger a8202cd7f3
    // eras/conway/impl/src/Cardano/Ledger/Conway/UTxO.hs:172-195; Dijkstra/UTxO.hs:160 reuses it).
    addVoterKeyWitnesses(tx, requiredKeys);
    Set<BytesKey> neededKeySigners = new HashSet<>(signers.get());
    for (String bootstrapHex : bootstrapNeededSigners) {
      neededKeySigners.add(BytesKey.fromHex(bootstrapHex));
    }
    List<byte[]> missingHashes = Witnessing.missingKeyHashes(neededKeySigners, requiredKeys);
    if (!missingHashes.isEmpty() && !bootstrapWitnessEnforce) {
      // HC40: upstream's witness key hashes are the vkey witnesses' hashes UNION every bootstrap
      // witness's bootstrapWitKeyHash (keyHashWitnessesTxWits, cardano-ledger a8202cd7f3
      // libs/cardano-ledger-core/src/Cardano/Ledger/Core.hs:542-548), so a required key hash a
      // bootstrap witness's root answers is witnessed. Under the gate those roots are already in
      // bootstrapNeededSigners (every one verified); with it off, only a root whose signature
      // verifies may answer — a forged bootstrap witness is InvalidWitnesses upstream, a refusal
      // either way.
      missingHashes = withoutVerifiedBootstrapRoots(tx, witnessSet, missingHashes);
    }
    if (!missingHashes.isEmpty()) {
      // MissingVKeyWitnessesUTXOW (UTXOW Sum 2): the NonEmptySet (KeyHash Witness) of required
      // verification-key hashes that did not sign (#102). A set: a key needed twice (a voter that
      // is also a required signer, say) is one member, as upstream's Set.union makes it.
      missingHashes = distinctHashes(missingHashes);
      List<String> missing = missingHashes.stream().map(HEX::formatHex).toList();
      throw new ValidationException(
          "missing required vkey witness(es) " + String.join(", ", missing) + " in tx " + id(tx),
          new ConwayApplyTxErr.MissingSignatories(missingHashes));
    }
  }

  /**
   * RV1: add the key hash every voting-procedure author with a key credential must sign with —
   * upstream's {@code voterWitnesses} (cardano-ledger {@code a8202cd7f3} {@code
   * eras/conway/impl/src/Cardano/Ledger/Conway/UTxO.hs:182-195}): a committee hot key ({@code
   * CommitteeVoter cred -> credKeyHashWitness cred}), a DRep key ({@code DRepVoter}, the same) and,
   * unconditionally, every stake pool ({@code StakePoolVoter poolId -> Just (asWitness poolId)}).
   * Script voters contribute nothing here ({@code credKeyHashWitness} is {@code Nothing}); they are
   * scripts needed ({@link ConwayTx}'s {@code collectVotingScriptNeeds}).
   *
   * <p>Read from the decoded {@link Transaction#governance()}, the one structure every decode site
   * fills from body key 19, so the need binds at admission and on both block-path arms through this
   * single need-set builder.
   */
  private static void addVoterKeyWitnesses(Transaction tx, List<byte[]> requiredKeys) {
    Governance.TxGovernance governance = tx.governance();
    if (governance == null || governance.votes().isEmpty()) {
      return;
    }
    for (Governance.Voter voter : governance.votes().keySet()) {
      switch (voter.role()) {
        case CC_HOT_KEY, DREP_KEY, POOL_KEY -> requiredKeys.add(voter.hash());
        case CC_HOT_SCRIPT, DREP_SCRIPT -> {
          // a script credential: a script needed, not a key
        }
      }
    }
  }

  /** {@code hashes} without repeats, first occurrence kept: the members of a {@code Set}. */
  private static List<byte[]> distinctHashes(List<byte[]> hashes) {
    if (hashes.size() < 2) {
      return hashes;
    }
    Set<BytesKey> seen = new HashSet<>();
    List<byte[]> out = new ArrayList<>(hashes.size());
    for (byte[] h : hashes) {
      if (seen.add(BytesKey.of(h))) {
        out.add(h);
      }
    }
    return out;
  }

  /**
   * HC40: {@code missing} less every hash some bootstrap witness's address root equals, when that
   * witness is well-shaped and its signature over this transaction verifies. Only reached when a
   * required key hash is already missing, so the common path pays nothing.
   */
  private static List<byte[]> withoutVerifiedBootstrapRoots(
      Transaction tx, WitnessSet witnessSet, List<byte[]> missing) {
    if (witnessSet.bootstrapWitnesses().isEmpty()) {
      return missing;
    }
    Map<BytesKey, WitnessSet.BootstrapWitness.Valid> byRoot = new HashMap<>();
    for (WitnessSet.BootstrapWitness witness : witnessSet.bootstrapWitnesses()) {
      if (witness instanceof WitnessSet.BootstrapWitness.Valid valid) {
        byRoot.put(BytesKey.of(valid.addressRoot()), valid); // equal roots: the later one
      }
    }
    List<byte[]> still = new ArrayList<>(missing.size());
    for (byte[] hash : missing) {
      WitnessSet.BootstrapWitness.Valid witness = byRoot.get(BytesKey.of(hash));
      boolean answered =
          witness != null
              && witness.vkey().length == 32
              && witness.signature().length == 64
              && Witnessing.bootstrapSignatureValid(witness, tx.txId());
      if (!answered) {
        still.add(hash);
      }
    }
    return still;
  }

  /**
   * Enforce cardano-ledger's Shelley bootstrap-witness rules when the ADR-04 owner gate is on. The
   * root binds the vkey, chain code, and exact address attributes; the signature binds the witness
   * to the exact transaction-body hash.
   *
   * <p>With the gate off, the one rule of the family that authorizes a spend still binds: {@link
   * #requireByronInputWitnesses}.
   */
  private Set<String> requireBootstrapWitnesses(
      Transaction tx, WitnessSet witnessSet, List<Transaction.Input> spentInputs) {
    if (!bootstrapWitnessEnforce) {
      requireByronInputWitnesses(tx, witnessSet, spentInputs);
      return Set.of();
    }
    if (witnessSet.bootstrapWitnessesPresent() && witnessSet.bootstrapWitnesses().isEmpty()) {
      throw new ValidationException("explicit empty bootstrap-witness set in tx " + id(tx));
    }

    // cardano-ledger@9edd1c6, Alonzo/TxWits.hs decodes protocol versions below 12 with
    // Set.fromList. BootstrapWitness Ord compares only bootstrapWitKeyHash, so equal roots collapse
    // to the later representative. Mirror that ordering before signature verification: rejecting a
    // discarded item, or retaining the earlier one, would diverge from deployed (<12) Conway
    // semantics.
    Map<String, WitnessSet.BootstrapWitness.Valid> witnessesByRoot = new HashMap<>();
    for (WitnessSet.BootstrapWitness witness : witnessSet.bootstrapWitnesses()) {
      if (!(witness instanceof WitnessSet.BootstrapWitness.Valid valid)) {
        throw new ValidationException("malformed bootstrap witness in tx " + id(tx));
      }
      if (valid.vkey().length != 32 || valid.signature().length != 64) {
        throw new ValidationException("invalid bootstrap witness shape in tx " + id(tx));
      }
      String root = HEX.formatHex(valid.addressRoot());
      witnessesByRoot.put(root, valid);
    }
    for (WitnessSet.BootstrapWitness.Valid valid : witnessesByRoot.values()) {
      if (!Witnessing.bootstrapSignatureValid(valid, tx.txId())) {
        // InvalidWitnessesUTXOW (UTXOW Sum 1): the failing witness's verification key (bwKey),
        // as for an ordinary vkey witness (Shelley Utxow.hs:402-418) (NDC-5 g).
        throw new ValidationException(
            "invalid bootstrap witness signature in tx " + id(tx),
            new ConwayApplyTxErr.InvalidWitnesses(List.of(valid.vkey())));
      }
    }

    for (Transaction.Input input : spentInputs) {
      UtxoEntry entry = utxo.get(input);
      if (entry == null) {
        continue;
      }
      switch (entry.paymentAddress()) {
        case Addresses.PaymentAddress.Shelley ignored -> {
          // Shelley credentials are checked by the ordinary UTXOW path below.
        }
        case Addresses.PaymentAddress.Bootstrap bootstrap -> {
          if (bootstrap.addressType() != 0) {
            throw new ValidationException("bootstrap redeem address cannot be spent by " + input);
          }
          // HC39: no network test on a spent input. Upstream's network rules judge outputs and
          // withdrawals only (validateWrongNetwork / validateWrongNetworkWithdrawal, cardano-ledger
          // a8202cd7f3 Shelley/Rules/Utxo.hs:478-507); a bootstrap input is judged by its root.
          String root = HEX.formatHex(bootstrap.root());
          if (!witnessesByRoot.containsKey(root)) {
            // MissingVKeyWitnessesUTXOW (UTXOW Sum 2): a Byron input's needed key hash is its
            // address root (Shelley UTxO.hs:224-225) (NDC-5 g).
            throw new ValidationException(
                "missing bootstrap witness for root " + root + " and input " + input,
                new ConwayApplyTxErr.MissingSignatories(List.of(bootstrap.root())));
          }
        }
        case Addresses.PaymentAddress.Malformed malformed ->
            throw new ValidationException(
                "malformed spent-input address for " + input + ": " + malformed.reason());
        case Addresses.PaymentAddress.Unknown ignored -> {
          if (entry.paymentCredential() == null) {
            throw new ValidationException(
                "spent input has no retained payment address or credential: " + input);
          }
        }
      }
    }
    return Set.copyOf(witnessesByRoot.keySet());
  }

  /**
   * C2: every spendable input at a Byron (bootstrap) address needs a bootstrap witness that
   * rebuilds that address's root and signs this transaction body. This holds with the ADR-04 owner
   * gate off, because it is what authorizes the spend: a Byron output has no Shelley payment
   * credential, so the key loop in {@link #requireWitnesses} asks it for nothing.
   *
   * <p>cardano-ledger {@code a8202cd7f3}: {@code getShelleyWitsVKeyNeededNoGov} adds {@code
   * bootstrapKeyHash bootAddr} (the address root) to the needed key hashes for each spendable input
   * at a bootstrap address ({@code eras/shelley/impl/src/Cardano/Ledger/Shelley/UTxO.hs:224-225}),
   * {@code validateNeededWitnesses} requires each needed hash among {@code keyHashWitnessesTxWits},
   * which holds {@code bootstrapWitKeyHash} of every bootstrap witness ({@code
   * eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxow.hs:423-434}, {@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Core.hs:542-548}), and {@code validateVerifiedWits}
   * refuses a bootstrap witness whose signature does not verify ({@code Utxow.hs:402-418}).
   *
   * <p>Only that much. A transaction that spends no Byron input is not looked at, and the rest of
   * the family stays behind the gate: the empty key-2 set, a malformed witness, a witness nothing
   * needs, the address type of the input, and an input whose retained address is malformed or
   * unknown. Equal roots collapse to the later witness, as under the gate.
   */
  private void requireByronInputWitnesses(
      Transaction tx, WitnessSet witnessSet, List<Transaction.Input> spendable) {
    Map<String, WitnessSet.BootstrapWitness.Valid> witnessesByRoot = null;
    for (Transaction.Input input : spendable) {
      UtxoEntry entry = utxo.get(input);
      if (entry == null
          || !(entry.paymentAddress() instanceof Addresses.PaymentAddress.Bootstrap bootstrap)) {
        continue;
      }
      if (witnessesByRoot == null) {
        witnessesByRoot = new HashMap<>();
        for (WitnessSet.BootstrapWitness witness : witnessSet.bootstrapWitnesses()) {
          if (witness instanceof WitnessSet.BootstrapWitness.Valid valid) {
            witnessesByRoot.put(HEX.formatHex(valid.addressRoot()), valid);
          }
        }
      }
      String root = HEX.formatHex(bootstrap.root());
      WitnessSet.BootstrapWitness.Valid witness = witnessesByRoot.get(root);
      if (witness == null) {
        throw new ValidationException(
            "missing bootstrap witness for root " + root + " and input " + input,
            new ConwayApplyTxErr.MissingSignatories(List.of(bootstrap.root())));
      }
      if (witness.vkey().length != 32
          || witness.signature().length != 64
          || !Witnessing.bootstrapSignatureValid(witness, tx.txId())) {
        // A key or signature of the wrong length is the same InvalidWitnessesUTXOW failure of the
        // witness (bwKey), as under the gate (NDC-5 g).
        throw new ValidationException(
            "invalid bootstrap witness signature in tx " + id(tx),
            new ConwayApplyTxErr.InvalidWitnesses(List.of(witness.vkey())));
      }
    }
  }

  /**
   * Conway/Babbage {@code spendableInputsTxBodyF}: the regular inputs union the collateral inputs,
   * de-duplicated in wire order. This is the set {@code getShelleyWitsVKeyNeeded} folds over
   * ({@code eras/conway/impl/src/Cardano/Ledger/Conway/TxBody.hs:341-342}, used by {@code
   * eras/shelley/impl/src/Cardano/Ledger/Shelley/UTxO.hs:217}), so it is what decides which payment
   * keys must witness. Reference inputs are <b>never</b> part of it — they are read, not spent.
   */
  private static List<Transaction.Input> spendableInputs(Transaction tx) {
    LinkedHashSet<Transaction.Input> spendable = new LinkedHashSet<>(tx.inputs());
    spendable.addAll(tx.collateral().inputs());
    return List.copyOf(spendable);
  }

  /** The distinct hex-encoded policy ids (minting script hashes) in the tx's mint/burn bundle. */
  private static Set<String> mintPolicyHashes(Transaction tx) {
    Set<String> policies = new HashSet<>();
    for (AssetId asset : tx.mint().quantities().keySet()) {
      policies.add(HEX.formatHex(asset.policyIdReadOnly()));
    }
    return policies;
  }

  /**
   * The distinct hex-encoded script hashes of the tx's <em>script-credential</em> reward accounts:
   * a 29-byte reward account is {@code header ‖ 28-byte hash}, script-credentialled when header bit
   * {@code 0x10} is set (key-credentialled accounts are witnessed via {@code
   * requiredKeyWitnesses}).
   */
  private static Set<String> rewardScriptHashes(Transaction tx) {
    Set<String> hashes = new HashSet<>();
    for (byte[] account : tx.withdrawalRewardAccounts()) {
      if (account.length == 29 && (account[0] & 0x10) != 0) {
        hashes.add(HEX.formatHex(Arrays.copyOfRange(account, 1, 29)));
      }
    }
    return hashes;
  }

  /**
   * The hex-encoded script hashes captured at decode for the tx's non-input/mint/reward
   * script-credential needs: certifying (cert authorizing credentials), voting (committee/DRep
   * script voters), and proposing (parameter-change/treasury-withdrawal guardrail policies) —
   * cardano-ledger {@code getScriptsNeeded}'s certifying/voting/proposing terms, in {@link
   * Transaction#requiredScriptWitnesses()}.
   */
  private static Set<String> scriptCredentialNeeds(Transaction tx) {
    Set<String> hashes = new HashSet<>();
    for (byte[] hash : tx.requiredScriptWitnesses()) {
      hashes.add(HEX.formatHex(hash));
    }
    return hashes;
  }

  /**
   * The native scripts a transaction <em>provides</em>, looked up by the hash of a script it needs:
   * the witness set's, and the reference scripts on the resolved entries of its spending and
   * reference inputs (C3).
   *
   * <p>Upstream evaluates every provided native script whose hash is needed, wherever it was
   * provided (cardano-ledger {@code a8202cd7f3}, {@code
   * eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxow.hs:226-244} {@code
   * validateFailedBabbageScripts}; the provided set is {@code getBabbageScriptsProvided}, the
   * witness scripts plus {@code getReferenceScripts utxo (inputs ∪ referenceInputs)}). A native
   * script bean looked up in the witness set alone was never run when it came by reference, so the
   * output it locks was spent, or the policy it guards minted, unconditionally.
   *
   * <p>The read set is resolved on the first hash the witness set does not answer and at most once,
   * so a transaction that needs no script, or whose native scripts are all witnessed, costs no UTxO
   * lookup here.
   */
  private final class NeededNativeScripts {
    private final Transaction tx;
    private final Map<String, NativeScript> witnessed = new HashMap<>();

    /** By script hash; null until a needed hash is missing from {@link #witnessed}. */
    private Map<String, NativeScript> referenced;

    NeededNativeScripts(Transaction tx, WitnessSet witnessSet) {
      this.tx = tx;
      for (WitnessSet.NativeScriptWitness nsw : witnessSet.nativeScripts()) {
        witnessed.put(HEX.formatHex(nsw.scriptHash()), nsw.script());
      }
    }

    /** The provided native script whose hash is {@code scriptHashHex}, or null. */
    NativeScript get(String scriptHashHex) {
      NativeScript script = witnessed.get(scriptHashHex);
      if (script != null) {
        return script;
      }
      if (hierarchyNativeScripts != null) {
        // A19: in a Dijkstra hierarchy every level is evaluated against the scripts the whole
        // hierarchy provides (its own reference scripts among them), the top transaction's
        // recursive scriptsProvided (cardano-ledger d93c6546, Dijkstra.hs:125-133, :174-201).
        return hierarchyNativeScripts.get(scriptHashHex);
      }
      if (referenced == null) {
        referenced = new HashMap<>();
        for (Transaction.Input input : tx.readInputs()) {
          UtxoEntry entry = utxo.get(input);
          WitnessSet.NativeScriptWitness reference =
              entry == null ? null : entry.referenceNativeScript();
          if (reference == null) {
            continue;
          }
          byte[] hash =
              reference.scriptHash() != null ? reference.scriptHash() : entry.referenceScriptHash();
          if (hash != null) {
            referenced.putIfAbsent(HEX.formatHex(hash), reference.script());
          }
        }
      }
      return referenced.get(scriptHashHex);
    }
  }

  /** {@link Witnessing#presentKeyHashes}, computed on first use and then reused. */
  private static final class PresentKeyHashes {
    private final WitnessSet witnessSet;
    private Set<BytesKey> hashes;

    PresentKeyHashes(WitnessSet witnessSet) {
      this.witnessSet = witnessSet;
    }

    Set<BytesKey> get() {
      if (hashes == null) {
        hashes = Witnessing.presentKeyHashes(witnessSet);
      }
      return hashes;
    }
  }

  /**
   * TX-9: for each script hash a tx <em>needs</em> (minting policies, script-credential reward
   * accounts, certificates, voters, proposal guardrails), judge its native script — when the
   * transaction provides one, in the witness set or by reference — against the present signers and
   * the validity interval, and collect every failing hash into {@code failing} (HC41: upstream
   * reports the whole set). A hash with no matching native script is a Plutus script or is not
   * provided, and is deferred, not rejected (the same policy as for script-locked inputs). Returns
   * the description of the first failure seen so far.
   */
  private String collectFailingNativeScripts(
      Transaction tx,
      Set<String> neededHashes,
      NeededNativeScripts nativeByHash,
      PresentKeyHashes signers,
      String what,
      Set<String> failing,
      String firstFailing) {
    String first = firstFailing;
    for (String hash : neededHashes) {
      NativeScript script = nativeByHash.get(hash);
      if (script != null
          && !script.satisfiedBytes(
              signers.get(), tx.validityInterval().start(), tx.validityInterval().end(), guards)) {
        // ScriptWitnessNotValidatingUTXOW (UTXOW Sum 4): collected; requireWitnesses reports the
        // whole failing set (HC41).
        failing.add(hash);
        if (first == null) {
          first = what + " (" + hash + ")";
        }
      }
    }
    return first;
  }

  /**
   * TX-10 (missing script witnesses): every script a tx <em>needs</em> must be provided either in
   * the witness set or as a reference script on a resolved spend or reference input (cardano-ledger
   * {@code MissingScriptWitnessesUTXOW}, {@code a8202cd7f3} {@code
   * eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxow.hs:208-224, :363-365}; the same at
   * cardano-ledger-conway-1.22.1.0, {@code :212-228, :347-349}):
   *
   * <pre>{@code
   * neededNonRefs = sNeeded `Set.difference` sRefs
   * missing = neededNonRefs `Set.difference` sReceived
   * }</pre>
   *
   * with {@code sRefs} the hashes of the reference scripts on the resolved {@code referenceInputs ∪
   * inputs} ({@code getReferenceScripts}, {@code Babbage/UTxO.hs:150-166}). We defer only when a
   * read input carries an unnamed reference script ({@code refScriptSize > 0} without a resolved
   * {@link #referenceScriptHashOf}) or a reference input is unresolved in {@code utxo}.
   */
  /**
   * TX-10 (extraneous + missing) in one pass over the shared sets: the needed script hashes and the
   * provided witness-script hashes are computed once, then the NoExtraneous check runs before the
   * Present check — upstream's {@code babbageMissingScripts} order ({@code failureOnNonEmptySet
   * extra} before {@code missing}, cardano-ledger {@code a8202cd7f3} {@code
   * Babbage/Rules/Utxow.hs:215-219}, HC41). Same refusals as calling {@link
   * #requireNoExtraneousScriptWitnesses} followed by {@link #requireScriptWitnessesPresent}.
   */
  void requireScriptWitnesses(
      Transaction tx, WitnessSet witnessSet, List<Transaction.Input> spentInputs) {
    Set<String> needed = neededScriptHashes(tx, spentInputs);
    Set<String> provided = providedScriptHashes(witnessSet);
    requireNoExtraneousScripts(tx, needed, provided, spentInputs);
    requireScriptsPresent(tx, needed, provided, spentInputs);
  }

  void requireScriptWitnessesPresent(
      Transaction tx, WitnessSet witnessSet, List<Transaction.Input> spentInputs) {
    requireScriptsPresent(
        tx, neededScriptHashes(tx, spentInputs), providedScriptHashes(witnessSet), spentInputs);
  }

  private void requireScriptsPresent(
      Transaction tx,
      Set<String> needed,
      Set<String> provided,
      List<Transaction.Input> spentInputs) {
    Set<String> references = null;
    boolean referencesNamed = true;
    Set<String> missing = new java.util.TreeSet<>();
    for (String hash : needed) {
      if (provided.contains(hash)) {
        continue;
      }
      if (references == null) {
        references = new HashSet<>();
        for (Transaction.Input input : spentInputs) {
          UtxoEntry entry = utxo.get(input);
          if (entry == null) {
            continue;
          }
          byte[] refHash = referenceScriptHashOf(entry);
          if (refHash != null) {
            references.add(HEX.formatHex(refHash));
          } else if (entry.refScriptSize() > 0) {
            referencesNamed = false;
          }
        }
        for (Transaction.Input refIn : tx.referenceInputs()) {
          UtxoEntry refEntry = utxo.get(refIn);
          if (refEntry == null) {
            referencesNamed = false;
            continue;
          }
          byte[] refHash = referenceScriptHashOf(refEntry);
          if (refHash != null) {
            references.add(HEX.formatHex(refHash));
          } else if (refEntry.refScriptSize() > 0) {
            referencesNamed = false;
          }
        }
      }
      if (references.contains(hash) || !referencesNamed) {
        continue;
      }
      missing.add(hash);
    }
    if (!missing.isEmpty()) {
      // MissingScriptWitnessesUTXOW (UTXOW Sum 3): every needed script hash not supplied, as the
      // Set upstream reports (#102, HC41).
      throw new ValidationException(
          "missing script witness ("
              + String.join(", ", missing)
              + ") in tx "
              + id(tx)
              + " (MissingScriptWitnessesUTXOW)",
          new ConwayApplyTxErr.MissingScripts(missing.stream().map(HEX::parseHex).toList()));
    }
  }

  /**
   * TX-10 (extraneous script witnesses): every script <em>provided</em> in the witness set must be
   * needed and not provided by reference (cardano-ledger {@code ExtraneousScriptWitnessesUTXOW}).
   * Upstream judges the witness set against the needed scripts the transaction's resolved inputs do
   * not carry as reference scripts ({@code a8202cd7f3}, {@code
   * eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxow.hs:215-223, :367-369}; the same at
   * cardano-ledger-conway-1.22.1.0, {@code :219-227, :351-353}):
   *
   * <pre>{@code
   * neededNonRefs = sNeeded `Set.difference` sRefs
   * extra = sReceived `Set.difference` neededNonRefs
   * }</pre>
   *
   * with {@code sRefs} the hashes of the reference scripts on the resolved {@code referenceInputs ∪
   * inputs} ({@code getReferenceScripts}, {@code Babbage/UTxO.hs:150-166}). A witness script whose
   * hash a resolved input also carries is therefore extraneous ({@link #referenceScriptHashes}; an
   * entry that carries a reference script without its hash names none, so it refuses nothing).
   *
   * <p>It needs the <em>complete</em> needed-set: all six Conway {@code getScriptsNeeded} sources
   * are now computed — spending, minting, rewarding, certifying, and the (strictly decoded)
   * voting/proposing governance needs — so the check is exact for every tx, governance included. A
   * governance shape bean does not recognise is rejected at decode (the strict voter/gov_action
   * parse throws), so it can never reach here with a silently-incomplete needed-set.
   */
  void requireNoExtraneousScriptWitnesses(
      Transaction tx, WitnessSet witnessSet, List<Transaction.Input> spentInputs) {
    requireNoExtraneousScripts(
        tx, neededScriptHashes(tx, spentInputs), providedScriptHashes(witnessSet), spentInputs);
  }

  private void requireNoExtraneousScripts(
      Transaction tx,
      Set<String> needed,
      Set<String> provided,
      List<Transaction.Input> spentInputs) {
    // sRefs is read only for a witness script that is needed, so a transaction without one costs
    // no further UTxO lookup here.
    Set<String> references = null;
    Set<String> extraneous = new java.util.TreeSet<>();
    String firstExtraneous = null;
    for (String hash : provided) {
      if (needed.contains(hash) && references == null) {
        List<Transaction.Input> read = new ArrayList<>(spentInputs);
        read.addAll(tx.referenceInputs());
        references = referenceScriptHashes(read, utxo);
      }
      boolean byReference = references != null && references.contains(hash);
      if (needed.contains(hash) && !byReference) {
        continue;
      }
      extraneous.add(hash); // HC41: the whole Set is reported; the text names the first
      if (firstExtraneous == null) {
        StringBuilder diag = new StringBuilder(" [needed=").append(needed).append(" spent=");
        for (Transaction.Input in : spentInputs) {
          UtxoEntry e = utxo.get(in);
          diag.append(HEX.formatHex(in.txId()), 0, 8)
              .append('#')
              .append(in.index())
              .append(':')
              .append(
                  e == null
                      ? "UNRESOLVED"
                      : (e.paymentCredential() == null
                          ? "null-cred"
                          : (e.paymentCredential().isScript() ? "script:" : "key:")
                              + HEX.formatHex(e.paymentCredential().hash()).substring(0, 8)))
              .append(' ');
        }
        diag.append("refIns=").append(tx.referenceInputs().size()).append(']');
        firstExtraneous =
            "extraneous script witness ("
                + hash
                + (byReference ? ", also provided by reference" : "")
                + ") in tx "
                + id(tx)
                + " (ExtraneousScriptWitnessesUTXOW)"
                + diag;
      }
    }
    if (!extraneous.isEmpty()) {
      // ExtraneousScriptWitnessesUTXOW (UTXOW Sum 9): every provided script hash not needed, or
      // needed but provided by reference (#102, X66), as the Set upstream reports (HC41).
      throw new ValidationException(
          firstExtraneous
              + (extraneous.size() > 1 ? " (+" + (extraneous.size() - 1) + " more)" : ""),
          new ConwayApplyTxErr.ExtraneousScripts(extraneous.stream().map(HEX::parseHex).toList()));
    }
  }

  /**
   * The hex-encoded hashes of every script the tx <em>needs</em> — all six Conway {@code
   * getScriptsNeeded} sources: script-locked spent inputs (spending), minting policies (minting),
   * script-credential reward accounts (rewarding), and the decode-captured
   * certifying/voting/proposing script credentials ({@link #scriptCredentialNeeds}). The governance
   * (voting/proposing) terms are decoded strictly, so this set is complete for every
   * successfully-decoded tx — which is what lets the extraneous check enforce for governance txs.
   */
  private Set<String> neededScriptHashes(Transaction tx, List<Transaction.Input> spentInputs) {
    return neededScriptHashes(tx, spentInputs, utxo);
  }

  /**
   * {@link #neededScriptHashes(Transaction, List)} against a caller-supplied resolved-input view.
   *
   * <p>Package-private and static because the Dijkstra {@code prototype-2026w36} withdrawal rule
   * needs the same needed-set outside a UTXOW pass: {@code plutusLegacyMode} is defined over the
   * needed ∧ resolved Plutus scripts, so computing it from anything other than THIS set would
   * silently disagree with upstream (see {@link #plutusLegacyMode}).
   */
  static Set<String> neededScriptHashes(
      Transaction tx, List<Transaction.Input> spentInputs, Map<Transaction.Input, UtxoEntry> utxo) {
    Set<String> needed = new HashSet<>();
    for (Transaction.Input input : spentInputs) {
      UtxoEntry entry = utxo.get(input);
      if (entry != null
          && entry.paymentCredential() != null
          && entry.paymentCredential().isScript()) {
        needed.add(HEX.formatHex(entry.paymentCredential().hash()));
      }
    }
    needed.addAll(mintPolicyHashes(tx));
    needed.addAll(rewardScriptHashes(tx));
    needed.addAll(scriptCredentialNeeds(tx));
    return needed;
  }

  /**
   * Whether this transaction is in the Dijkstra <b>Plutus legacy mode</b> — the predicate that
   * decides whether {@code prototype-2026w36} judges its withdrawals by exact drain or by {@code
   * declared <= balance}.
   *
   * <p>cardano-ledger {@code 1587f21a7d1306dc590c2749a5c66232ef66aad0}, {@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra.hs} (inside {@code mkDijkstraStAnnTopTx}):
   *
   * <pre>
   *   :126  (newStAnnTxCache, plutusScriptsUsed) =
   *   :127    resolveNeededPlutusScriptsWithPurpose protVer scriptsProvided scriptsNeeded stAnnTxCache
   *   :149  languagesUsed =
   *   :150    Set.fromList [plutusLanguage spr | (_, SupportedPlutusRunnable spr) &lt;- plutusScriptsUsed]
   *   :156  dsattPlutusLegacyMode = not $ Set.null $ Set.filter (&lt;= PlutusV3) languagesUsed
   * </pre>
   *
   * Read literally, that is: legacy iff at least one script the transaction <b>needs</b>
   * <b>resolves</b> to a runnable Plutus script of language V1, V2 or V3. Each half matters.
   *
   * <ul>
   *   <li><b>Needed</b> is {@code getScriptsNeeded utxo txBody} — bean's {@link
   *       #neededScriptHashes}, which covers all six Conway purposes including <em>rewarding</em>
   *       (a script-credential reward account, the classic trap: the withdrawal's own account is
   *       what makes the transaction legacy). Intersecting with it is what makes the predicate
   *       order-independent: an unneeded witness script must not force legacy mode, even though
   *       {@code requireNoExtraneousScriptWitnesses} happens to run first at today's call sites.
   *   <li><b>Resolved</b> is {@code getScriptsProvided utxo tx} — the witness set <em>and</em>
   *       reference scripts on resolved spend/reference inputs ({@code Dijkstra/UTxO.hs:166-185}),
   *       and for a {@code TopTx} it is <b>RECURSIVE</b>: it unions {@code
   *       getBabbageScriptsProvided} over the top transaction AND every sub-transaction, each
   *       contributing its own witness scripts and the reference scripts on its {@code
   *       referenceInputs ∪ inputs}. {@code Dijkstra.hs:128-130} says so in as many words. A
   *       hierarchical caller therefore passes one {@link LedgerValidator.ProvidedScripts} per
   *       sub-transaction; {@code scriptsNeeded} stays the PARENT body's alone ({@code
   *       UTxO.hs:187-197} does not recurse).
   *       <p>Missing either provided source is the dangerous direction: it is a legacy-mode false
   *       negative, so bean would apply the permissive rule to a transaction the network judges by
   *       exact drain, then forge and vote for it. Note the converse is also a defect — refusing to
   *       compute the provided set over a hierarchy at all and failing closed to exact drain would
   *       falsely reject every network-valid non-legacy hierarchy partial withdrawal.
   *   <li>A needed hash that resolves to <b>nothing</b> contributes nothing — upstream leaves the
   *       missing-witness verdict to UTXOW, so this predicate must NOT fail closed on it.
   *   <li>Native scripts contribute nothing (they are not Plutus), and a future PlutusV4 must not
   *       either — hence the explicit language filter rather than "any Plutus script". Today a
   *       V4-bearing or Plutus-guard Dijkstra witness set fails Conway typing and the transaction
   *       is deferred before any withdrawal rule runs ({@code
   *       DijkstraLedgerValidator.requireTypedWitnessSet}), so no V4 path can reach here yet.
   *       <b>Marker:</b> when guard typing lands, a Plutus guard script becomes a seventh needed
   *       purpose and must be added to {@link #neededScriptHashes}, or this predicate acquires a
   *       false negative.
   * </ul>
   */
  static boolean plutusLegacyMode(
      Transaction tx, WitnessSet witnessSet, Map<Transaction.Input, UtxoEntry> utxo) {
    return plutusLegacyMode(tx, witnessSet, utxo, List.of());
  }

  /**
   * {@link #plutusLegacyMode(Transaction, WitnessSet, Map)} over a HIERARCHY: {@code subLevels}
   * carries each sub-transaction's share of upstream's recursive {@code getScriptsProvided}, while
   * the needed set stays {@code tx}'s own (upstream's {@code getScriptsNeeded} does not recurse).
   */
  static boolean plutusLegacyMode(
      Transaction tx,
      WitnessSet witnessSet,
      Map<Transaction.Input, UtxoEntry> utxo,
      List<LedgerValidator.ProvidedScripts> subLevels) {
    Set<String> needed = neededScriptHashes(tx, tx.inputs(), utxo);
    if (needed.isEmpty()) {
      return false; // nothing to resolve, so no language is used — upstream's Set.null case
    }
    if (providesLegacyScript(needed, witnessSet, tx.readInputs(), utxo)) {
      return true;
    }
    for (LedgerValidator.ProvidedScripts sub : subLevels) {
      if (providesLegacyScript(needed, sub.witnessSet(), sub.readInputs(), sub.resolved())) {
        return true;
      }
    }
    return false;
  }

  /**
   * Whether ONE level's provided scripts — its witness set plus the reference scripts on its
   * resolved {@code readInputs} — resolve any hash in {@code needed} to a V1/V2/V3 Plutus script.
   * This is upstream's {@code getBabbageScriptsProvided} for that level, intersected with the
   * needed set, and it is applied identically to the top transaction and to every sub.
   */
  private static boolean providesLegacyScript(
      Set<String> needed,
      WitnessSet witnessSet,
      List<Transaction.Input> readInputs,
      Map<Transaction.Input, UtxoEntry> utxo) {
    for (List<WitnessSet.PlutusScript> provided :
        List.of(
            witnessSet.plutusV1Scripts(),
            witnessSet.plutusV2Scripts(),
            witnessSet.plutusV3Scripts())) {
      for (WitnessSet.PlutusScript script : provided) {
        if (isLegacyLanguage(script) && needed.contains(HEX.formatHex(script.scriptHash()))) {
          return true;
        }
      }
    }
    // Reference scripts, on the resolved entries of the SPEND and REFERENCE inputs alike — both are
    // "provided" upstream. referenceNativeScript never counts: it is not Plutus.
    for (Transaction.Input input : readInputs) {
      UtxoEntry entry = utxo.get(input);
      if (entry == null || entry.referenceScript() == null) {
        continue;
      }
      if (!isLegacyLanguage(entry.referenceScript())) {
        continue;
      }
      byte[] hash =
          entry.referenceScriptHash() != null
              ? entry.referenceScriptHash()
              : entry.referenceScript().scriptHash();
      if (needed.contains(HEX.formatHex(hash))) {
        return true;
      }
    }
    return false;
  }

  /** {@code plutusLanguage spr <= PlutusV3} — V1/V2/V3 are legacy, anything later is not. */
  private static boolean isLegacyLanguage(WitnessSet.PlutusScript script) {
    return switch (script.language()) {
      case V1, V2, V3 -> true;
      case V4 -> false;
    };
  }

  /**
   * The native scripts one level of a Dijkstra hierarchy provides, by hex script hash: its witness
   * set's and the reference native scripts on the resolved entries of its spending and reference
   * inputs — that level's share of {@code getBabbageScriptsProvided} (cardano-ledger {@code
   * d93c6546}, {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/UTxO.hs:166-185}).
   */
  static Map<String, NativeScript> providedNativeScripts(
      Transaction tx, WitnessSet witnessSet, Map<Transaction.Input, UtxoEntry> utxo) {
    Map<String, NativeScript> provided = new HashMap<>();
    for (WitnessSet.NativeScriptWitness nsw : witnessSet.nativeScripts()) {
      provided.putIfAbsent(HEX.formatHex(nsw.scriptHash()), nsw.script());
    }
    for (Transaction.Input input : tx.readInputs()) {
      UtxoEntry entry = utxo.get(input);
      WitnessSet.NativeScriptWitness reference =
          entry == null ? null : entry.referenceNativeScript();
      if (reference == null) {
        continue;
      }
      byte[] hash =
          reference.scriptHash() != null ? reference.scriptHash() : entry.referenceScriptHash();
      if (hash != null) {
        provided.putIfAbsent(HEX.formatHex(hash), reference.script());
      }
    }
    return provided;
  }

  /**
   * A19: the missing- and extraneous-script tests of a Dijkstra sub-transaction hierarchy, judged
   * over every level together, as the top transaction's UTXOW judges them (cardano-ledger {@code
   * d93c6546}, {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxow.hs:252-277};
   * SUBUTXOW runs neither, {@code Rules/SubUtxow.hs:231-271}):
   *
   * <pre>{@code
   * allScriptHashesNeeded = Set.unions (topScriptHashesNeeded : (scriptsHashesNeededStAnnTx <$> subs))
   * witnessScripts = keysSet (top scriptTxWitsL) <> foldMap (keysSet . scriptTxWitsL) subTxs
   * refScripts = keysSet $ getReferenceScripts originalUtxo (refInputs ∪ inputs of every level)
   * babbageMissingScripts pp allScriptHashesNeeded refScripts witnessScripts
   * }</pre>
   *
   * Each of {@code levels} is paired with its witness set at the same index; {@code utxo} resolves
   * the inputs of every level. Both halves are the per-level rules with their sets widened to the
   * whole hierarchy, and with their scope unchanged:
   *
   * <ul>
   *   <li><b>extraneous</b>: a script some level witnesses that no level needs, or that some
   *       level's resolved read inputs also carry as a reference script ({@code extra = sReceived \
   *       (sNeeded \ sRefs)}, {@link #requireNoExtraneousScriptWitnesses});
   *   <li><b>missing</b>: a script a level needs that no level witnesses and no level's resolved
   *       read inputs carry as a reference script ({@link #requireScriptWitnessesPresent}). It is
   *       deferred only while some level reads an unresolved input or a reference script whose hash
   *       its entry does not carry.
   * </ul>
   */
  static void requireHierarchyScriptWitnesses(
      List<Transaction> levels,
      List<WitnessSet> witnessSets,
      Map<Transaction.Input, UtxoEntry> utxo) {
    requireHierarchyScriptWitnesses(levels, witnessSets, List.of(), utxo);
  }

  /**
   * {@link #requireHierarchyScriptWitnesses(List, List, Map)} where the level at index {@code i}
   * also witnesses the PlutusV4 scripts of hex hashes {@code plutusV4WitnessHashes.get(i)} (its key
   * 8, from rc-2026w41; a missing index witnesses none).
   */
  static void requireHierarchyScriptWitnesses(
      List<Transaction> levels,
      List<WitnessSet> witnessSets,
      List<Set<String>> plutusV4WitnessHashes,
      Map<Transaction.Input, UtxoEntry> utxo) {
    Transaction top = levels.get(0);
    Set<String> needed = new HashSet<>();
    Set<String> received = new HashSet<>();
    Set<String> references = new HashSet<>();
    boolean referencesNamed = true;
    List<Set<String>> perLevelNeeded = new ArrayList<>(levels.size());
    for (int i = 0; i < levels.size(); i++) {
      Transaction level = levels.get(i);
      Set<String> levelNeeded = neededScriptHashes(level, level.inputs(), utxo);
      perLevelNeeded.add(levelNeeded);
      needed.addAll(levelNeeded);
      received.addAll(providedScriptHashesOf(witnessSets.get(i)));
      if (i < plutusV4WitnessHashes.size()) {
        received.addAll(plutusV4WitnessHashes.get(i));
      }
      for (Transaction.Input input : level.readInputs()) {
        UtxoEntry entry = utxo.get(input);
        if (entry == null) {
          referencesNamed = false;
          continue;
        }
        byte[] hash = referenceScriptHashOf(entry);
        if (hash != null) {
          references.add(HEX.formatHex(hash));
        } else if (entry.refScriptSize() > 0) {
          referencesNamed = false;
        }
      }
    }
    // HC41: each failure carries the whole Set upstream reports, in the Set's order.
    Set<String> extraneous = new java.util.TreeSet<>();
    for (String hash : received) {
      if (!needed.contains(hash) || references.contains(hash)) {
        extraneous.add(hash);
      }
    }
    if (!extraneous.isEmpty()) {
      String first = extraneous.iterator().next();
      throw new ValidationException(
          "extraneous script witness ("
              + String.join(", ", extraneous)
              + (references.contains(first) ? ", also provided by reference" : "")
              + ") in tx "
              + id(top)
              + " (ExtraneousScriptWitnessesUTXOW, across the sub-transaction hierarchy)",
          new ConwayApplyTxErr.ExtraneousScripts(extraneous.stream().map(HEX::parseHex).toList()));
    }
    Set<String> missing = new java.util.TreeSet<>();
    for (int i = 0; i < levels.size(); i++) {
      for (String hash : perLevelNeeded.get(i)) {
        if (received.contains(hash) || references.contains(hash) || !referencesNamed) {
          continue;
        }
        missing.add(hash);
      }
    }
    if (!missing.isEmpty()) {
      throw new ValidationException(
          "missing script witness ("
              + String.join(", ", missing)
              + ") in tx "
              + id(top)
              + " (MissingScriptWitnessesUTXOW, across the sub-transaction hierarchy)",
          new ConwayApplyTxErr.MissingScripts(missing.stream().map(HEX::parseHex).toList()));
    }
  }

  /**
   * {@code sRefs}: the hex hashes of the reference scripts the resolved {@code inputs} carry
   * ({@code keysSet (getReferenceScripts utxo inputs)}, cardano-ledger {@code a8202cd7f3} {@code
   * eras/babbage/impl/src/Cardano/Ledger/Babbage/UTxO.hs:150-166}). An unresolved input, and an
   * entry whose reference script bean holds without its hash, contribute none.
   */
  private static Set<String> referenceScriptHashes(
      List<Transaction.Input> inputs, Map<Transaction.Input, UtxoEntry> utxo) {
    Set<String> hashes = new HashSet<>();
    for (Transaction.Input input : inputs) {
      UtxoEntry entry = utxo.get(input);
      byte[] hash = entry == null ? null : referenceScriptHashOf(entry);
      if (hash != null) {
        hashes.add(HEX.formatHex(hash));
      }
    }
    return hashes;
  }

  /** The hash of the reference script {@code entry} carries, or null when it names none. */
  private static byte[] referenceScriptHashOf(UtxoEntry entry) {
    if (entry.referenceScriptHash() != null) {
      return entry.referenceScriptHash();
    }
    if (entry.referenceScript() != null) {
      return entry.referenceScript().scriptHash();
    }
    if (entry.referenceNativeScript() != null) {
      return entry.referenceNativeScript().scriptHash();
    }
    return null;
  }

  /**
   * The hex-encoded hashes of every script supplied in the witness set (native + Plutus), its
   * PlutusV4 key 8 included ({@link #plutusV4WitnessHashes}): every key of the witness set's
   * scripts map is a witness script ({@code addScriptsTxWitsRaw} for keys 1, 3, 6, 7 and 8,
   * cardano-ledger {@code 505fa722} {@code eras/alonzo/impl/src/Cardano/Ledger/Alonzo/
   * TxWits.hs:657-664}).
   */
  private Set<String> providedScriptHashes(WitnessSet witnessSet) {
    Set<String> hashes = providedScriptHashesOf(witnessSet);
    hashes.addAll(plutusV4WitnessHashes);
    return hashes;
  }

  /** {@link #providedScriptHashes}, static. */
  private static Set<String> providedScriptHashesOf(WitnessSet witnessSet) {
    Set<String> hashes = new HashSet<>();
    for (WitnessSet.NativeScriptWitness nsw : witnessSet.nativeScripts()) {
      hashes.add(HEX.formatHex(nsw.scriptHash()));
    }
    for (WitnessSet.PlutusScript p : witnessSet.plutusV1Scripts()) {
      hashes.add(HEX.formatHex(p.scriptHash()));
    }
    for (WitnessSet.PlutusScript p : witnessSet.plutusV2Scripts()) {
      hashes.add(HEX.formatHex(p.scriptHash()));
    }
    for (WitnessSet.PlutusScript p : witnessSet.plutusV3Scripts()) {
      hashes.add(HEX.formatHex(p.scriptHash()));
    }
    return hashes;
  }
}
