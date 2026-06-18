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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.crypto.Blake2b;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Decoders for Conway transactions and witness sets, from the raw block body segments. Verified
 * against conway.cddl:
 *
 * <pre>
 *   transaction_body = { 0: set&lt;input&gt;, 1: [output], 2: coin(fee), ? ... }
 *   transaction_input = [ tx_id, index ]
 *   transaction_output = [addr, value, ?datum] / { 0:addr, 1:value, ? ... }
 *   value = coin / [coin, multiasset]
 *   transaction_witness_set = { ? 0: [ [vkey, signature] ], ? ... }
 * </pre>
 *
 * The transaction id is Blake2b-256 of the canonical transaction_body bytes. Certificates,
 * withdrawals, mint, datums and non-vkey witnesses are skipped for M2 phase-1 (multi-asset values
 * are flagged but not enumerated).
 */
public final class ConwayTx {

  private ConwayTx() {}

  /**
   * A decoded standalone transaction — the wire/submission form {@code transaction =
   * [transaction_body, transaction_witness_set, bool valid, auxiliary_data / null]} (conway.cddl),
   * as opposed to the parallel-array layout inside a block. The raw CBOR of each part is preserved
   * so the forge can splice it into a block body byte-for-byte (no re-encoding). {@code
   * rawAuxiliaryData} is {@code null} when the transaction carries none.
   */
  public record DecodedTransaction(
      Transaction body,
      WitnessSet witnessSet,
      byte[] rawBody,
      byte[] rawWitnessSet,
      byte[] rawAuxiliaryData,
      boolean valid) {}

  /**
   * Decode a standalone Conway transaction (as submitted over TxSubmission2 or by a client),
   * preserving each part's raw bytes. The decoded body/witnesses drive validation; the raw bytes
   * drive block inclusion ({@link BlockForge#body}).
   */
  public static DecodedTransaction decodeTransaction(byte[] txCbor) {
    CborReader r = new CborReader(MemorySegment.ofArray(txCbor));
    r.readArrayHeader(); // [body, witness_set, valid, auxiliary_data/null]
    byte[] rawBody = bytes(r.readRawItem());
    byte[] rawWitnessSet = bytes(r.readRawItem());
    boolean valid = r.readBool();
    byte[] rawAuxiliaryData = null;
    if (r.peekMajorType() == 7) {
      r.readNull(); // no auxiliary data
    } else {
      rawAuxiliaryData = bytes(r.readRawItem());
    }
    return new DecodedTransaction(
        decodeBody(rawBody),
        decodeWitnessSet(rawWitnessSet),
        rawBody,
        rawWitnessSet,
        rawAuxiliaryData,
        valid);
  }

  /**
   * The transaction body's declared {@code auxiliary_data_hash} (tx_body key 7), or {@code null}
   * when the body declares none — for validating it against the carried auxiliary data (TX-12): the
   * auxiliary data must hash (Blake2b-256) to this value, and a body declaring no hash must carry
   * no auxiliary data. A focused scan that reads only key 7 (skipping the rest).
   */
  public static byte[] auxDataHash(byte[] body) {
    CborReader r = new CborReader(MemorySegment.ofArray(body));
    byte[][] hash = {null};
    forEachMapEntry(
        r,
        key -> {
          if (key == 7) {
            hash[0] = bytes(r.readByteString());
          } else {
            r.skipValue();
          }
        });
    return hash[0];
  }

  /**
   * Maximum bytes of a single {@code transaction_metadatum} text/byte-string leaf (.size 0..64).
   */
  private static final int MAX_METADATUM_BYTES = 64;

  /**
   * TX-21: enforce the {@code transaction_metadatum} size rule — every text or byte-string leaf in
   * the transaction's metadata must be at most 64 bytes ({@code text/bytes .size (0..64)} in the
   * Conway CDDL). cardano-node rejects a transaction whose metadata exceeds this, so bean must too
   * or it would admit (and diffuse/forge) a transaction the network rejects. Throws {@link
   * IllegalStateException} on a violation; a no-op when there is no auxiliary data.
   *
   * <p>{@code rawAux} is the transaction's {@code auxiliary_data} CBOR. Only the <em>metadata</em>
   * portion is size-bounded: the native/Plutus scripts that share the auxiliary-data structure
   * carry legitimately larger byte strings, so we walk only the metadata map (Alonzo+ {@code
   * #6.259({0 ==> metadata, …})}; the bare map of Shelley; element 0 of the Allegra {@code
   * [metadata, scripts]} array). The walk is iterative (depth-safe — CBOR-DEPTH) since a metadatum
   * may nest maps/arrays arbitrarily within the transaction size.
   */
  public static void requireValidMetadata(byte[] rawAux) {
    if (rawAux == null) {
      return;
    }
    CborReader r = new CborReader(MemorySegment.ofArray(rawAux));
    switch (r.peekMajorType()) {
      case 6 -> { // Alonzo+ : #6.259({ 0 ==> metadata, 1 ==> native, 2.. ==> plutus })
        r.readTag();
        if (r.peekMajorType() != 5) {
          return; // not the expected tagged-map shape; the aux-hash check already vetted structure
        }
        forEachMapEntry(
            r,
            key -> {
              if (key == 0) {
                walkMetadataLeaves(r); // the metadata map — size-bounded
              } else {
                r.skipValue(); // native/Plutus scripts — not size-bounded
              }
            });
      }
      case 5 -> walkMetadataLeaves(r); // Shelley: the bare metadata map
      case 4 -> { // Allegra/Mary: [ metadata, [* native_script] ]
        long n = r.readArrayHeader();
        if (n != 0) {
          walkMetadataLeaves(r); // element 0 is the metadata map
        }
      }
      default -> {
        /* unknown auxiliary-data shape: nothing to size-check */
      }
    }
  }

  /**
   * Walk exactly one metadata item (the {@code {label => metadatum}} map) iteratively, asserting
   * every text/byte-string leaf — in keys and values, at any nesting depth — is at most {@link
   * #MAX_METADATUM_BYTES} bytes. Frames track items still to read at each container level ({@code
   * [remaining, isMap]}; {@code remaining == -1} is an indefinite container).
   */
  private static void walkMetadataLeaves(CborReader r) {
    Deque<long[]> stack = new ArrayDeque<>();
    stack.push(new long[] {1, 0}); // one top-level item: the metadata map
    while (!stack.isEmpty()) {
      long[] top = stack.peek();
      if (top[0] == 0) {
        stack.pop(); // definite container exhausted
        continue;
      }
      boolean isMap = top[1] == 1;
      if (top[0] < 0) { // indefinite container: a break ends it (at a key position for a map)
        if (r.tryReadBreak()) {
          stack.pop();
          continue;
        }
      } else {
        top[0]--; // consume one item (or, for a map, one key+value pair)
      }
      if (isMap) {
        stack.push(new long[] {1, 0}); // the value, read after the key's subtree
      }
      switch (r.peekMajorType()) {
        case 2 -> { // byte string leaf
          long len = r.readByteString().byteSize();
          if (len > MAX_METADATUM_BYTES) {
            throw new IllegalStateException(
                "metadatum byte string " + len + " > " + MAX_METADATUM_BYTES + " bytes");
          }
        }
        case 3 -> { // text string leaf — bounded by its UTF-8 byte length
          int len = r.readTextString().getBytes(StandardCharsets.UTF_8).length;
          if (len > MAX_METADATUM_BYTES) {
            throw new IllegalStateException(
                "metadatum text string " + len + " > " + MAX_METADATUM_BYTES + " bytes");
          }
        }
        case 4 -> { // array metadatum
          long n = r.readArrayHeader();
          if (n != 0) {
            stack.push(new long[] {n, 0});
          }
        }
        case 5 -> { // map metadatum
          long n = r.readMapHeader();
          if (n != 0) {
            stack.push(new long[] {n, 1});
          }
        }
        default -> r.skipValue(); // int (major 0/1) leaf, or anything else: consume as a scalar
      }
    }
  }

  /** Decode the {@code transaction_bodies} block segment into transactions. */
  public static List<Transaction> decodeBodies(byte[] segment) {
    return decodeBodies(segment, false);
  }

  /**
   * Decode a transaction_bodies segment. {@code preConway} selects the value domain: pre-Conway
   * eras (Shelley through Babbage) decoded multi-asset/mint amounts with {@code decodeWord64} and
   * then pruned zeros, so real pre-Conway blocks carry 0-quantity output assets and 0 mint amounts
   * that Conway forbids ({@code positive_coin}/{@code nonZeroInt64}). Pass {@code true} when
   * decoding a pre-Conway block so those zero entries are pruned rather than rejected; the default
   * ({@code false}) is the strict Conway domain bean enforces at the tip.
   */
  public static List<Transaction> decodeBodies(byte[] segment, boolean preConway) {
    CborReader r = new CborReader(MemorySegment.ofArray(segment));
    List<Transaction> txs = new ArrayList<>();
    forEachItem(r, () -> txs.add(decodeBody(bytes(r.readRawItem()), preConway)));
    return txs;
  }

  /** Decode one transaction_body (its raw bytes also give the transaction id) — strict Conway. */
  public static Transaction decodeBody(byte[] body) {
    return decodeBody(body, false);
  }

  /**
   * Decode one transaction_body; {@code preConway} selects the value domain (see {@link
   * #decodeBodies(byte[], boolean)}).
   */
  public static Transaction decodeBody(byte[] body, boolean preConway) {
    CborReader r = new CborReader(MemorySegment.ofArray(body));
    List<Transaction.Input> inputs = new ArrayList<>();
    List<Transaction.Output> outputs = new ArrayList<>();
    long[] fee = {0};
    long[] withdrawals = {0};
    long[] donation = {0};
    Certificates[] certificates = {Certificates.NONE};
    List<Transaction.Input> collateralInputs = new ArrayList<>();
    Transaction.Output[] collateralReturn = {null};
    long[] totalCollateral = {0};
    List<byte[]> requiredSigners = new ArrayList<>();
    long[] validityStart = {-1}; // invalid_before (key 8); -1 => unconstrained
    long[] validityEnd = {-1}; // invalid_hereafter (key 3); -1 => unconstrained
    MultiAsset[] mint = {MultiAsset.EMPTY};
    List<Transaction.Input> referenceInputs = new ArrayList<>();
    int[] networkId = {-1}; // network_id (key 15); -1 => not declared
    long[] currentTreasuryValue = {-1}; // current_treasury_value (key 21); -1 => not declared
    // Key-credential witnesses authorized by withdrawals/certs/pool-owners (H-2).
    List<byte[]> requiredKeyWitnesses = new ArrayList<>();
    // Script-credential needs from certificates (certifying) plus governance voting/proposing
    // (TX-9/TX-10): the cert authorizing credentials, committee/DRep script voters, and
    // parameter-change/treasury-withdrawal guardrail policies.
    List<byte[]> requiredScriptWitnesses = new ArrayList<>();
    // Whether the tx carries governance actions (voting/proposal procedures, keys 19/20). When set,
    // the structured votes/proposals are decoded from the body (Governance.fromTxBody) below — that
    // populates Transaction.governance, which the phase-2 TxInfo votes map (B5a) reads.
    boolean[] hasGovernanceActions = {false};
    // The withdrawals (reward account ‖ coin): the network-id check (TX-6, phase-1) needs the
    // account headers; the phase-2 TxInfo withdrawals map needs the per-account coin (B3).
    List<Transaction.Withdrawal> withdrawalEntries = new ArrayList<>();
    forEachMapEntry(
        r,
        key -> {
          switch (key) {
            case 0 -> inputs.addAll(decodeInputs(r, preConway));
            case 1 -> outputs.addAll(decodeOutputs(r, preConway));
            case 2 -> fee[0] = r.readUInt();
            case 3 -> validityEnd[0] = r.readUInt(); // invalid_hereafter (ttl)
            case 4 ->
                certificates[0] =
                    decodeCertificates(r, requiredKeyWitnesses, requiredScriptWitnesses, preConway);
            case 5 -> // {reward_account => coin}
                withdrawals[0] = sumWithdrawals(r, requiredKeyWitnesses, withdrawalEntries);
            case 6 -> {
              // update (protocol-parameter update proposals) — present Shelley→Babbage, REMOVED in
              // Conway (governance replaced it). Skip it for a pre-Conway body; Conway has no key
              // 6,
              // so it is an unknown/malformed key there.
              if (!preConway) {
                throw new IllegalStateException(
                    "transaction_body key 6 (update) is not valid in Conway");
              }
              r.skipValue();
            }
            case 7 -> r.skipValue(); // auxiliary_data_hash (validated elsewhere)
            case 8 -> validityStart[0] = r.readUInt(); // invalid_before
            case 9 ->
                mint[0] = decodeMultiAsset(r, true, preConway); // mint/burn (signed, non-zero)
            case 11 -> r.skipValue(); // script_data_hash (phase-2 / deferred)
            case 13 -> collateralInputs.addAll(decodeInputs(r, preConway)); // collateral inputs
            case 14 -> requiredSigners.addAll(decodeKeyHashes(r)); // required_signers
            case 15 -> networkId[0] = (int) r.readUInt(); // network_id (0 testnet / 1 mainnet)
            case 16 -> collateralReturn[0] = decodeSizedOutput(r, preConway); // collateral return
            case 17 -> totalCollateral[0] = r.readUInt(); // total collateral coin
            case 18 ->
                referenceInputs.addAll(
                    decodeInputs(r, preConway)); // reference_inputs (read, not spent)
            case 19 -> { // voting_procedures: script voters (committee/drep) are scripts needed
              hasGovernanceActions[0] = true;
              collectVotingScriptNeeds(bytes(r.readRawItem()), requiredScriptWitnesses);
            }
            case 20 -> { // proposal_procedures: parameter-change/treasury-withdrawal guardrail
              // policy
              hasGovernanceActions[0] = true;
              collectProposalScriptNeeds(bytes(r.readRawItem()), requiredScriptWitnesses);
            }
            case 21 -> currentTreasuryValue[0] = r.readUInt(); // current_treasury_value
            case 22 -> donation[0] = r.readUInt(); // treasury donation
            // Conway's decoder is strict: an out-of-range key is a malformed body, not skippable.
            default -> throw new IllegalStateException("unknown transaction_body key " + key);
          }
        });
    Transaction.Collateral collateral =
        collateralInputs.isEmpty() && collateralReturn[0] == null && totalCollateral[0] == 0
            ? Transaction.Collateral.NONE
            : new Transaction.Collateral(collateralInputs, collateralReturn[0], totalCollateral[0]);
    Transaction.ValidityInterval validity =
        validityStart[0] < 0 && validityEnd[0] < 0
            ? Transaction.ValidityInterval.ALWAYS
            : new Transaction.ValidityInterval(
                validityStart[0] < 0
                    ? java.util.OptionalLong.empty()
                    : java.util.OptionalLong.of(validityStart[0]),
                validityEnd[0] < 0
                    ? java.util.OptionalLong.empty()
                    : java.util.OptionalLong.of(validityEnd[0]));
    // GOV: when the tx carries governance procedures, decode the structured proposals + votes for
    // per-tx GOV validation. Reuses Governance.fromTxBody — the same decoder GovState applies to
    // followed blocks — so it is exercised only for governance txs.
    Governance.TxGovernance governance =
        hasGovernanceActions[0] ? Governance.fromTxBody(body) : Governance.TxGovernance.EMPTY;
    return new Transaction(
        Blake2b.hash256(body),
        inputs,
        outputs,
        fee[0],
        withdrawals[0],
        donation[0],
        certificates[0],
        collateral,
        requiredSigners,
        validity,
        mint[0],
        referenceInputs,
        networkId[0],
        currentTreasuryValue[0],
        requiredKeyWitnesses,
        withdrawalEntries,
        requiredScriptWitnesses,
        hasGovernanceActions[0],
        governance);
  }

  /** Decode a {@code set<addr_keyhash>} (optional set tag 258) into 28-byte hashes. */
  private static List<byte[]> decodeKeyHashes(CborReader r) {
    List<byte[]> hashes = new ArrayList<>();
    if (r.peekMajorType() == 6) {
      r.readTag(); // optional set tag (258)
    }
    forEachItem(r, () -> hashes.add(bytes(r.readByteString())));
    return hashes;
  }

  /**
   * Summarise a tx's certificates for deposit accounting and collect the key-credential witnesses
   * each one authorizes (H-2, mirroring cardano-ledger {@code getVKeyWitnessTxCert}): the
   * authorizing credential of (de)registration/delegation certs, a pool's cold key and all its
   * owners, a committee cold key, etc. Script credentials are script-authorized and excluded here
   * (deferred, like script-locked inputs). Tags with no required witness — bare stake_registration
   * (0) and reg_drep (16) — contribute none.
   */
  /**
   * Collect the <em>script</em>-credential voters from a {@code voting_procedures} map
   * (cardano-ledger {@code getVoterScriptHash}). The Conway CDDL fixes {@code voter = [type, hash]}
   * for types 0..4, where type 1 = committee-hot script and type 3 = DRep script; both are voting
   * scripts needed (TX-9/TX-10). The parse is <em>strict</em>: an out-of-range voter type is a
   * malformed body (the node rejects it too), so we throw rather than risk an incomplete needed-set
   * — that guarantee is what lets the extraneous check enforce for governance txs. The bytes were
   * already consumed via {@code readRawItem}, so a throw here propagates to reject the whole tx.
   */
  private static void collectVotingScriptNeeds(byte[] raw, List<byte[]> scriptWitnesses) {
    CborReader r = new CborReader(MemorySegment.ofArray(raw));
    long n = r.readMapHeader();
    Runnable entry =
        () -> {
          r.readArrayHeader(); // voter = [type, hash]
          long type = r.readUInt();
          byte[] hash = bytes(r.readByteString());
          if (type == 1 || type == 3) {
            scriptWitnesses.add(hash); // committee-hot script / DRep script
          } else if (type != 0 && type != 2 && type != 4) {
            throw new IllegalStateException("unknown voter type " + type);
          }
          r.skipValue(); // inner { gov_action_id => voting_procedure }
        };
    if (n < 0) {
      while (!r.tryReadBreak()) {
        entry.run();
      }
    } else {
      for (long i = 0; i < n; i++) {
        entry.run();
      }
    }
  }

  /**
   * Collect the guardrail <em>policy</em> script hashes from a {@code proposal_procedures} set
   * (cardano-ledger {@code getProposalScriptHash}). {@code proposal_procedure = [deposit,
   * reward_account, gov_action, anchor]}; only {@code parameter_change} (gov_action 0) and {@code
   * treasury_withdrawals} (gov_action 2) carry a {@code guardrails_script_hash}, and per the Conway
   * CDDL it is the trailing element of the gov_action array. The parse is <em>strict</em>: an
   * out-of-range gov_action type (∉ 0..6) is a malformed body, so we throw rather than risk missing
   * a guardrail — that guarantee is what lets the extraneous check enforce for governance txs.
   */
  private static void collectProposalScriptNeeds(byte[] raw, List<byte[]> scriptWitnesses) {
    CborReader r = new CborReader(MemorySegment.ofArray(raw));
    if (r.peekMajorType() == 6) {
      r.readTag(); // optional set tag (258)
    }
    forEachItem(
        r,
        () -> {
          r.readArrayHeader(); // [deposit, reward_account, gov_action, anchor]
          r.skipValue(); // deposit
          r.skipValue(); // reward_account
          long len = r.readArrayHeader(); // gov_action = [type, ...]
          int type = (int) r.readUInt();
          if (type < 0 || type > 6) {
            throw new IllegalStateException("unknown gov_action type " + type);
          }
          long rest = len - 1;
          for (long i = 0; i < rest; i++) {
            boolean trailingPolicy = i == rest - 1 && (type == 0 || type == 2);
            if (trailingPolicy && r.peekMajorType() == 2) {
              scriptWitnesses.add(bytes(r.readByteString())); // guardrails_script_hash
            } else {
              r.skipValue(); // gov_action_id / pparam_update / withdrawals / nil policy
            }
          }
          r.skipValue(); // anchor
        });
  }

  private static Certificates decodeCertificates(
      CborReader r, List<byte[]> witnesses, List<byte[]> scriptWitnesses, boolean preConway) {
    int[] keyRegs = {0};
    int[] keyDeregs = {0};
    boolean[] poolReg = {false};
    long[] deposits = {0};
    long[] refunds = {0};
    List<Cert> certs = new ArrayList<>();
    if (r.peekMajorType() == 6) {
      r.readTag(); // optional set tag (258)
    }
    forEachItem(
        r,
        () -> {
          long fields = r.readArrayHeader(); // [tag, ...]
          int tag = (int) r.readUInt();
          long rest = fields - 1;
          switch (tag) {
            case 0 -> { // stake_registration => +keyDeposit (no required witness)
              keyRegs[0]++;
              Credential c = readCredentialValue(r);
              certs.add(new Cert.RegStaking(c, java.util.OptionalLong.empty()));
              skipItems(r, rest - 1);
            }
            case 1 -> { // stake_deregistration => -keyDeposit; the credential authorizes
              keyDeregs[0]++;
              Credential c = readCredentialValue(r);
              addCredWitness(c, witnesses, scriptWitnesses);
              certs.add(new Cert.UnRegStaking(c, java.util.OptionalLong.empty()));
              skipItems(r, rest - 1);
            }
            case 2 -> { // stake_delegation (to a pool): the credential authorizes
              Credential c = readCredentialValue(r);
              addCredWitness(c, witnesses, scriptWitnesses);
              byte[] pool = bytes(r.readByteString());
              certs.add(new Cert.DelegStaking(c, new Cert.Delegatee.Stake(pool)));
              skipItems(r, rest - 2);
            }
            case 9 -> { // vote_deleg (to a DRep): the credential authorizes
              Credential c = readCredentialValue(r);
              addCredWitness(c, witnesses, scriptWitnesses);
              Cert.DRep drep = readDRep(r);
              certs.add(new Cert.DelegStaking(c, new Cert.Delegatee.Vote(drep)));
              skipItems(r, rest - 2);
            }
            case 10 -> { // stake_vote_deleg: the credential authorizes
              Credential c = readCredentialValue(r);
              addCredWitness(c, witnesses, scriptWitnesses);
              byte[] pool = bytes(r.readByteString());
              Cert.DRep drep = readDRep(r);
              certs.add(new Cert.DelegStaking(c, new Cert.Delegatee.StakeVote(pool, drep)));
              skipItems(r, rest - 3);
            }
            case 3 -> { // pool_registration: the operator (cold) key and every owner authorize
              poolReg[0] = true; // poolDeposit is conditional on untracked state (see conservation)
              byte[] operator = bytes(r.readByteString()); // operator cold key-hash
              witnesses.add(operator);
              byte[] vrf = bytes(r.readByteString()); // vrf key-hash (32 bytes)
              skipItems(r, 4); // pledge, cost, margin, reward_account
              if (r.peekMajorType() == 6) {
                r.readTag(); // optional set tag (258) on pool_owners
              }
              forEachItem(r, () -> witnesses.add(bytes(r.readByteString()))); // pool_owners
              skipItems(r, 2); // relays, pool_metadata
              certs.add(new Cert.PoolRegister(operator, vrf));
            }
            case 4 -> { // pool_retirement: the pool (cold) key authorizes
              byte[] pool = bytes(r.readByteString()); // pool cold key-hash
              witnesses.add(pool);
              long epoch = r.readUInt();
              certs.add(new Cert.PoolRetire(pool, epoch));
              skipItems(r, rest - 2);
            }
            case 7 -> { // reg_cert: credential authorizes, then explicit deposit
              Credential c = readCredentialValue(r);
              addCredWitness(c, witnesses, scriptWitnesses);
              long deposit = r.readUInt();
              deposits[0] += deposit;
              certs.add(new Cert.RegStaking(c, java.util.OptionalLong.of(deposit)));
              skipItems(r, rest - 2);
            }
            case 8 -> { // unreg_cert: credential authorizes, then refund
              Credential c = readCredentialValue(r);
              addCredWitness(c, witnesses, scriptWitnesses);
              long refund = r.readUInt();
              refunds[0] += refund;
              certs.add(new Cert.UnRegStaking(c, java.util.OptionalLong.of(refund)));
              skipItems(r, rest - 2);
            }
            case 17 -> { // unreg_drep_cert: credential authorizes, then refund
              Credential c = readCredentialValue(r);
              addCredWitness(c, witnesses, scriptWitnesses);
              long refund = r.readUInt();
              refunds[0] += refund;
              certs.add(new Cert.UnRegDRep(c, refund));
              skipItems(r, rest - 2);
            }
            case 16 -> { // reg_drep_cert: credential authorizes, then deposit, then anchor.
              // A script-credential DRep registration needs the script as a certifying witness, a
              // key credential a vkey witness — upstream Conway getScriptWitnessConwayTxCert /
              // getVKeyWitnessConwayTxCert: `ConwayRegDRep cred _ _ -> credScriptHash cred` (and
              // credKeyHashWitness). The "no witness" exception is for ConwayRegCert _ SNothing
              // (stake registration without a deposit, tag 0) only — never DRep registration.
              Credential c = readCredentialValue(r);
              addCredWitness(c, witnesses, scriptWitnesses);
              long deposit = r.readUInt();
              deposits[0] += deposit;
              certs.add(new Cert.RegDRep(c, deposit));
              skipItems(r, rest - 2); // anchor (dropped)
            }
            case 18 -> { // update_drep: the credential authorizes; anchor dropped
              Credential c = readCredentialValue(r);
              addCredWitness(c, witnesses, scriptWitnesses);
              certs.add(new Cert.UpdateDRep(c));
              skipItems(r, rest - 1); // anchor (dropped)
            }
            case 14 -> { // auth_committee_hot: the cold credential authorizes
              Credential cold = readCredentialValue(r);
              addCredWitness(cold, witnesses, scriptWitnesses);
              Credential hot = readCredentialValue(r);
              certs.add(new Cert.AuthHotCommittee(cold, hot));
              skipItems(r, rest - 2);
            }
            case 15 -> { // resign_committee_cold: the cold credential authorizes; anchor dropped
              Credential cold = readCredentialValue(r);
              addCredWitness(cold, witnesses, scriptWitnesses);
              certs.add(new Cert.ResignColdCommittee(cold));
              skipItems(r, rest - 1); // anchor (dropped)
            }
            case 11 -> { // stake_reg_deleg (to a pool): credential authorizes, then deposit
              Credential c = readCredentialValue(r);
              addCredWitness(c, witnesses, scriptWitnesses);
              byte[] pool = bytes(r.readByteString());
              long deposit = r.readUInt();
              deposits[0] += deposit;
              certs.add(new Cert.RegDeleg(c, new Cert.Delegatee.Stake(pool), deposit));
              skipItems(r, rest - 3);
            }
            case 12 -> { // vote_reg_deleg (to a DRep): credential authorizes, then deposit
              Credential c = readCredentialValue(r);
              addCredWitness(c, witnesses, scriptWitnesses);
              Cert.DRep drep = readDRep(r);
              long deposit = r.readUInt();
              deposits[0] += deposit;
              certs.add(new Cert.RegDeleg(c, new Cert.Delegatee.Vote(drep), deposit));
              skipItems(r, rest - 3);
            }
            case 13 -> { // stake_vote_reg_deleg: credential authorizes, pool, drep, then deposit
              Credential c = readCredentialValue(r);
              addCredWitness(c, witnesses, scriptWitnesses);
              byte[] pool = bytes(r.readByteString());
              Cert.DRep drep = readDRep(r);
              long deposit = r.readUInt();
              deposits[0] += deposit;
              certs.add(new Cert.RegDeleg(c, new Cert.Delegatee.StakeVote(pool, drep), deposit));
              skipItems(r, rest - 4);
            }
            case 5 -> {
              // genesis_key_delegation [5, genesishash, genesis_delegate_hash, vrf_keyhash] —
              // Shelley→Babbage only (removed in Conway). No deposit; not modelled for
              // conservation.
              if (!preConway) {
                throw new IllegalStateException(
                    "certificate tag 5 (genesis_key_delegation) is not valid in Conway");
              }
              skipItems(r, rest);
            }
            case 6 -> {
              // move_instantaneous_rewards [6, {pot, {credential => coin}}] — Shelley→Babbage only
              // (removed in Conway). Moves reserves/treasury into reward accounts; no tx UTxO
              // deposit, so it does not enter the (UTxO) value-conservation balance.
              if (!preConway) {
                throw new IllegalStateException(
                    "certificate tag 6 (move_instantaneous_rewards) is not valid in Conway");
              }
              skipItems(r, rest);
            }
            default -> throw new IllegalStateException("unknown certificate tag " + tag);
          }
        });
    return new Certificates(keyRegs[0], keyDeregs[0], poolReg[0], deposits[0], refunds[0], certs);
  }

  /** Read a credential {@code [type, hash]} ({@code type} 0 = key-hash, 1 = script-hash). */
  private static Credential readCredentialValue(CborReader r) {
    r.readArrayHeader(); // [type, hash]
    long type = r.readUInt();
    byte[] hash = bytes(r.readByteString());
    return new Credential(type == 1, hash);
  }

  /**
   * Collect a certificate credential's witness need: a <em>key</em> credential (type 0) must be
   * vkey-witnessed (added to {@code witnesses}); a <em>script</em> credential (type 1) is a
   * certifying-script need (TX-9/TX-10) — its hash is collected into {@code scriptWitnesses} so its
   * native script can be checked for satisfaction and presence (Plutus/reference scripts deferred).
   */
  private static void addCredWitness(
      Credential c, List<byte[]> witnesses, List<byte[]> scriptWitnesses) {
    if (c.isScript()) {
      scriptWitnesses.add(c.hash());
    } else {
      witnesses.add(c.hash());
    }
  }

  /** Read a {@code drep} ({@code [0,keyhash] / [1,scripthash] / [2] / [3]}). */
  private static Cert.DRep readDRep(CborReader r) {
    r.readArrayHeader(); // [type] or [type, hash]
    int type = (int) r.readUInt();
    return switch (type) {
      case 0 -> new Cert.DRep.Cred(Credential.keyHash(bytes(r.readByteString())));
      case 1 -> new Cert.DRep.Cred(Credential.scriptHash(bytes(r.readByteString())));
      case 2 -> new Cert.DRep.AlwaysAbstain();
      case 3 -> new Cert.DRep.AlwaysNoConfidence();
      default -> throw new IllegalStateException("unknown drep type " + type);
    };
  }

  private static void skipItems(CborReader r, long count) {
    for (long i = 0; i < count; i++) {
      r.skipValue();
    }
  }

  /**
   * Sum the coins in a withdrawals map {@code { reward_account => coin }}, recording each {@code
   * (account, coin)} entry (for the phase-2 TxInfo withdrawals map) and collecting each reward
   * account's key-credential witness (H-2): withdrawing from a key-credential reward account
   * requires that key to sign. Entries are recorded in CBOR wire order; the ScriptContext encoder
   * re-sorts them into the ledger's {@code Ord RewardAccount} order.
   */
  private static long sumWithdrawals(
      CborReader r, List<byte[]> witnesses, List<Transaction.Withdrawal> entries) {
    long total = 0;
    long n = r.readMapHeader();
    if (n < 0) {
      while (!r.tryReadBreak()) {
        byte[] account = bytes(r.readByteString()); // reward_account
        long coin = r.readUInt();
        entries.add(new Transaction.Withdrawal(account, coin));
        addRewardAccountWitness(account, witnesses);
        total += coin;
      }
    } else {
      for (long i = 0; i < n; i++) {
        byte[] account = bytes(r.readByteString());
        long coin = r.readUInt();
        entries.add(new Transaction.Withdrawal(account, coin));
        addRewardAccountWitness(account, witnesses);
        total += coin;
      }
    }
    return total;
  }

  /**
   * A reward account is a 29-byte stake address (header ‖ 28-byte hash); require its key-hash
   * unless the credential is a script (header bit 4 set — script-authorized, deferred).
   */
  private static void addRewardAccountWitness(byte[] rewardAccount, List<byte[]> witnesses) {
    if (rewardAccount.length == 29 && (rewardAccount[0] & 0x10) == 0) {
      witnesses.add(Arrays.copyOfRange(rewardAccount, 1, 29));
    }
  }

  /** Decode the {@code transaction_witness_sets} block segment. */
  public static List<WitnessSet> decodeWitnessSets(byte[] segment) {
    CborReader r = new CborReader(MemorySegment.ofArray(segment));
    List<WitnessSet> sets = new ArrayList<>();
    forEachItem(r, () -> sets.add(decodeWitnessSet(r)));
    return sets;
  }

  /** Split an array block segment into the raw CBOR bytes of each element. */
  public static List<byte[]> rawItems(byte[] arraySegment) {
    CborReader r = new CborReader(MemorySegment.ofArray(arraySegment));
    List<byte[]> items = new ArrayList<>();
    forEachItem(r, () -> items.add(bytes(r.readRawItem())));
    return items;
  }

  /** The transaction id — Blake2b-256 of the transaction body's CBOR (the key its outputs use). */
  public static byte[] txId(byte[] bodyBytes) {
    return Blake2b.hash256(bodyBytes);
  }

  /**
   * The raw CBOR of each transaction output (body key 1), in order — for re-serving outputs created
   * by a followed block as UTxO entries without re-encoding (the block's bytes are already the
   * era's TxOut form).
   */
  public static List<byte[]> rawOutputs(byte[] bodyBytes) {
    byte[] outputsArray = rawAtBodyKey(bodyBytes, 1);
    return outputsArray == null ? List.of() : rawItems(outputsArray);
  }

  /** The raw CBOR of the collateral-return output (body key 16), or {@code null} if absent. */
  public static byte[] rawCollateralReturn(byte[] bodyBytes) {
    return rawAtBodyKey(bodyBytes, 16);
  }

  /**
   * The distinct transaction inputs at body map {@code key} (0 = spent inputs, 13 = collateral
   * inputs), decoded <em>leniently</em> for era-agnostic UTxO replay: only the requested key is
   * read, so the body may carry any other (era-specific) keys this strict Conway decoder would
   * reject — e.g. key 6 {@code update}, present in Alonzo/Babbage bodies but removed in Conway.
   * Returns an empty list when the key is absent.
   *
   * <p>Crucially it mirrors <em>pre-Conway</em> {@code decodeSet}, which silently collapses
   * duplicate array elements; only Conway's {@code decodeSetEnforceNoDuplicates} (TX-14, see {@link
   * #decodeInputs}) rejects them. Real historical Babbage transactions on Preview carry duplicate
   * input array elements, so a strict decode would (wrongly) reject a chain block. Here we return
   * the <em>distinct</em> inputs, order preserved, never throwing — the set of UTxO entries to
   * consume.
   *
   * <p>This does not weaken {@link #decodeBody}/{@link #decodeInputs}: those remain strict for
   * Conway validation and its negative tests. This is a replay-only projection.
   */
  public static List<Transaction.Input> bodyInputs(byte[] bodyBytes, int key) {
    byte[] raw = rawAtBodyKey(bodyBytes, key);
    if (raw == null) {
      return List.of();
    }
    CborReader r = new CborReader(MemorySegment.ofArray(raw));
    if (r.peekMajorType() == 6) {
      r.readTag(); // optional set tag (258)
    }
    List<Transaction.Input> inputs = new ArrayList<>();
    Set<String> seen =
        new HashSet<>(); // Transaction.Input has reference equality; dedupe on content
    forEachItem(
        r,
        () -> {
          r.readArrayHeader(); // [tx_id, index]
          byte[] txId = bytes(r.readByteString());
          long index = r.readUInt();
          if (seen.add(HexFormat.of().formatHex(txId) + ':' + index)) {
            inputs.add(new Transaction.Input(txId, index));
          }
        });
    return inputs;
  }

  /**
   * The raw CBOR of the transaction-body map value at {@code wantKey}, or {@code null} if absent.
   */
  private static byte[] rawAtBodyKey(byte[] bodyBytes, int wantKey) {
    CborReader r = new CborReader(MemorySegment.ofArray(bodyBytes));
    long n = r.readMapHeader();
    boolean indef = n < 0;
    for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
      long key = r.readUInt();
      if (key == wantKey) {
        return bytes(r.readRawItem());
      }
      r.skipValue();
    }
    return null;
  }

  /** Decode a single witness set from its raw bytes. */
  public static WitnessSet decodeWitnessSet(byte[] witnessBytes) {
    return decodeWitnessSet(new CborReader(MemorySegment.ofArray(witnessBytes)));
  }

  /**
   * Decode the {@code auxiliary_data_set} block segment — a map {@code {tx_index =>
   * auxiliary_data}} — into the raw aux-data bytes by index (transactions without aux data are
   * absent).
   */
  public static Map<Integer, byte[]> decodeAuxiliaryDataSet(byte[] segment) {
    CborReader r = new CborReader(MemorySegment.ofArray(segment));
    Map<Integer, byte[]> auxByIndex = new HashMap<>();
    forEachMapEntry(r, key -> auxByIndex.put(key, bytes(r.readRawItem())));
    return auxByIndex;
  }

  /**
   * Decode the {@code invalid_transactions} block segment: the indices of transactions that failed
   * phase-2 (so their collateral, not their inputs, is consumed). Callers skip applying these for
   * now.
   */
  public static Set<Integer> decodeInvalidTransactions(byte[] segment) {
    CborReader r = new CborReader(MemorySegment.ofArray(segment));
    Set<Integer> invalid = new HashSet<>();
    forEachItem(r, () -> invalid.add((int) r.readUInt()));
    return invalid;
  }

  // ----- internals -----

  private static List<Transaction.Input> decodeInputs(CborReader r, boolean preConway) {
    List<Transaction.Input> inputs = new ArrayList<>();
    if (r.peekMajorType() == 6) {
      r.readTag(); // optional set tag (258)
    }
    // Conway (decoder version 9+) decodes these `set<transaction_input>` fields with
    // decodeSetEnforceNoDuplicates: a duplicate element FAILS to decode, so cardano-node rejects
    // the whole transaction at deserialization. We mirror that — collect into a List but throw on
    // a repeated (tx_id, index) — so bean does not admit/diffuse a duplicate-input transaction the
    // network rejects (TX-14, audit 2026-06-13). Applies to inputs (key 0), collateral inputs
    // (key 13) and reference inputs (key 18), the three set-typed input fields. (Transaction.Input
    // is a record over a byte[]: its equals is reference-based, so we dedupe on a content key.)
    //
    // Pre-Conway (preConway=true) those fields used plain decodeSet, which silently COLLAPSES
    // duplicate elements — real historical Babbage transactions carry duplicate input array
    // elements — so for a multi-era replay we dedupe (skip the repeat) instead of rejecting.
    Set<String> seen = new HashSet<>();
    forEachItem(
        r,
        () -> {
          r.readArrayHeader(); // [tx_id, index]
          byte[] txId = bytes(r.readByteString());
          long index = r.readUInt();
          if (!seen.add(HexFormat.of().formatHex(txId) + ':' + index)) {
            if (preConway) {
              return; // pre-Conway decodeSet collapses duplicates
            }
            throw new IllegalStateException(
                "duplicate transaction input in set (Conway sets enforce no duplicates)");
          }
          inputs.add(new Transaction.Input(txId, index));
        });
    return inputs;
  }

  private static List<Transaction.Output> decodeOutputs(CborReader r, boolean preConway) {
    List<Transaction.Output> outputs = new ArrayList<>();
    forEachItem(r, () -> outputs.add(decodeSizedOutput(r, preConway)));
    return outputs;
  }

  /**
   * Decode a single raw Conway TxOut (the verbatim CBOR the off-heap {@code RawUtxoStore} keeps) to
   * a resolved {@link UtxoEntry} — its coin, payment credential and multi-asset value. The off-heap
   * UTxO view decodes on demand here rather than holding decoded entries on the heap; the
   * construction mirrors {@code LedgerDbBlockSink}'s from a block output.
   */
  public static UtxoEntry decodeTxOutEntry(byte[] conwayTxOut) {
    // The off-heap UTxO holds Conway-normalized outputs (no zero-amount assets) — strict domain.
    Transaction.Output o = decodeOutput(new CborReader(MemorySegment.ofArray(conwayTxOut)), false);
    return new UtxoEntry(
        o.value().coin(),
        Addresses.paymentCredentialOf(o.address()),
        Addresses.stakeCredentialOf(o.address()),
        o.value().multiAsset(),
        o.referenceScript(),
        o.referenceScriptHash(),
        o.datum(),
        referenceScriptSize(conwayTxOut));
  }

  /**
   * The {@code originalBytes} size of an output's reference script — the per-output contribution
   * the Conway reference-script min-fee surcharge sums over a tx's resolved inputs ∪ reference
   * inputs (TX-3, cardano-ledger {@code txNonDistinctRefScriptsSize} → {@code originalBytesSize}).
   * 0 for a legacy array output or one with no reference script.
   *
   * <p>The {@code script_ref} (map key 3) is {@code #6.24(bytes .cbor script)} where {@code script
   * = [type, content]} ({@code type} 0=native, 1/2/3=PlutusV1/V2/V3). The size the ledger charges
   * is the script's {@code originalBytes} — the inner {@code content} ALONE, <em>excluding</em> the
   * {@code [type, content]} array-union wrapper (the {@code [0,…]}/{@code [1,…]} arm exists only in
   * {@code encodeScript}, never in {@code originalBytes} — see {@code SafeToHash (AlonzoScript)},
   * which delegates straight to the inner script). For a Plutus script {@code content} is the raw
   * flat program (a byte string; {@code PlutusBinary} {@code originalBytes} is its
   * <em>payload</em>, with no length header); for a native script {@code content} is the timelock's
   * own memoized CBOR.
   *
   * <p>bean previously measured the whole tag-24 byte-string payload ({@code len(CBOR([type,
   * content]))}), over-counting every reference script by the 2-byte union header — and a Plutus
   * script additionally by its inner length header. On Preview slot 114405980 that over-charged
   * min-fee by {@code 2 × minFeeRefScriptCostPerByte = 30 lovelace} for a native reference script,
   * false-rejecting the tx (regression {@code
   * Regression_refscript_minfee_size_excludes_union_wrapper}).
   */
  private static int referenceScriptSize(byte[] conwayTxOut) {
    CborReader r = new CborReader(MemorySegment.ofArray(conwayTxOut));
    if (r.peekMajorType() != 5) {
      return 0; // legacy array output: there is no script_ref field
    }
    int[] size = {0};
    forEachMapEntry(
        r,
        key -> {
          if (key == 3) {
            // Peel tag 24 + the byte string, then descend into [type, content] and measure the
            // content's originalBytes — not the [type, content] union (cf. decodeReferenceScript).
            CborReader sr = new CborReader(r.readCborInCbor());
            try {
              sr.readArrayHeader(); // [type, content]
              int type = (int) sr.readUInt();
              size[0] =
                  type == 0
                      ? (int) sr.readRawItem().byteSize() // native: the timelock's own CBOR
                      : (int) sr.readByteString().byteSize(); // plutus: the flat program payload
            } catch (RuntimeException malformed) {
              // A script_ref we cannot parse as [type, content] (not seen on-chain) — leave it 0
              // rather than wedge the whole TxOut decode; the script is unresolved for phase-2 too.
              size[0] = 0;
            }
          } else {
            r.skipValue();
          }
        });
    return size[0];
  }

  /** Decode an output and record its serialized CBOR size (used by the min-UTxO check). */
  private static Transaction.Output decodeSizedOutput(CborReader r, boolean preConway) {
    byte[] raw = bytes(r.readRawItem());
    Transaction.Output o = decodeOutput(new CborReader(MemorySegment.ofArray(raw)), preConway);
    // Keep the value's own size (TX-8) alongside the whole-output size + the phase-2 fields (B1),
    // and the reference script's originalBytes size (TX-3) — measured from the raw bytes so it is
    // present for native ref scripts too (referenceScript() is null for those). A block-created
    // output thus carries the size needed for the Conway reference-script min-fee surcharge when a
    // later transaction resolves it (entryOf / LedgerDbBlockSink).
    return new Transaction.Output(
        o.address(),
        o.value(),
        raw.length,
        o.valueSize(),
        o.referenceScript(),
        o.referenceScriptHash(),
        o.datum(),
        referenceScriptSize(raw));
  }

  /**
   * Decode a Conway TxOut {@code datum_option} (key 2): {@code [0, hash32]} = a datum hash; {@code
   * [1, data]} where {@code data = #6.24(bytes .cbor plutus_data)} = an inline datum (unwrapped to
   * the inner plutus_data CBOR).
   */
  private static Transaction.Output.OutputDatum decodeDatumOption(CborReader r) {
    r.readArrayHeader(); // [tag, ...]
    int tag = (int) r.readUInt();
    if (tag == 0) {
      return new Transaction.Output.OutputDatum(bytes(r.readByteString()), null); // datum hash
    }
    // tag 1: inline datum, wrapped #6.24(bytes .cbor plutus_data); unwrap to the inner plutus_data.
    byte[] inline = r.peekMajorType() == 6 ? bytes(r.readCborInCbor()) : bytes(r.readRawItem());
    return new Transaction.Output.OutputDatum(null, inline);
  }

  /**
   * A decoded {@code script_ref}: the {@code plutus} script (for phase-2 — {@code null} for a
   * native timelock, which is not a phase-2 validator) and its {@code hash} (the address
   * credential, for <em>any</em> script type — the Plutus {@code ScriptContext}'s {@code
   * TxOut.referenceScript} field is a {@code Maybe ScriptHash} that carries native scripts too).
   * Both {@code null} when the {@code script_ref} could not be parsed.
   */
  private record RefScript(WitnessSet.PlutusScript plutus, byte[] hash) {
    static final RefScript NONE = new RefScript(null, null);
  }

  /**
   * Decode a Conway TxOut reference script (key 3): {@code script_ref = #6.24(bytes .cbor script)}
   * where {@code script = [0, native_script] / [1, plutus_v1] / [2, plutus_v2] / [3, plutus_v3]}.
   * Note the second element differs by type: a native script (0) is an inline CBOR <b>array</b>
   * (its serialization IS the {@code native_script}), whereas Plutus (1-3) is a {@code bytes}
   * holding the {@code plutus_vN} value. Returns the Plutus script (hashed/decoded exactly like a
   * witness script) — {@code null} for a native (timelock) reference script — alongside the script
   * hash for any type. The hash is {@code Blake2b-224(byte(type) ‖ scriptBytes)}: the {@code type}
   * field doubles as the language/native tag, so the one formula covers native (0, over the native
   * script's CBOR) and Plutus (1-3, over the {@code plutus_vN} bytes), matching {@link
   * WitnessSet.PlutusScript#scriptHash()} and {@link NativeScript#scriptHash()}.
   */
  private static RefScript decodeReferenceScript(CborReader r) {
    // Peel tag 24 + the byte string off the reader (always consumed, so the caller stays aligned).
    CborReader sr = new CborReader(r.readCborInCbor());
    try {
      sr.readArrayHeader(); // [type, script]
      int type = (int) sr.readUInt();
      // Native (0): the script element is the native_script CBOR array itself — hash over its raw
      // bytes. Plutus (1-3): the element is a bytestring holding the plutus_vN value.
      byte[] scriptBytes = type == 0 ? bytes(sr.readRawItem()) : bytes(sr.readByteString());
      byte[] tagged = new byte[scriptBytes.length + 1];
      tagged[0] = (byte) type; // 0=native, 1/2/3=PlutusV1/V2/V3 — the script-hash language tag
      System.arraycopy(scriptBytes, 0, tagged, 1, scriptBytes.length);
      byte[] hash = com.zw3rk.bean.crypto.Blake2b.hash224(tagged);
      WitnessSet.PlutusScript.Language lang =
          switch (type) {
            case 1 -> WitnessSet.PlutusScript.Language.V1;
            case 2 -> WitnessSet.PlutusScript.Language.V2;
            case 3 -> WitnessSet.PlutusScript.Language.V3;
            default -> null; // 0 = native (timelock): hash carried, no phase-2 script
          };
      return new RefScript(
          lang == null ? null : new WitnessSet.PlutusScript(lang, scriptBytes), hash);
    } catch (RuntimeException malformed) {
      // A script_ref we cannot structurally parse as [type, script] (e.g. a non-array inner value):
      // leave it unresolved for phase-2 rather than wedge the whole tx decode. Its byte size for
      // the
      // TX-3 reference-script min-fee surcharge is computed separately (referenceScriptSize).
      return RefScript.NONE;
    }
  }

  private static Transaction.Output decodeOutput(CborReader r, boolean preConway) {
    if (r.peekMajorType() == 5) { // post-alonzo map form
      byte[][] address = {new byte[0]};
      Transaction.Value[] value = {Transaction.Value.ada(0)};
      int[] valueSize = {0};
      RefScript[] refScript = {RefScript.NONE};
      Transaction.Output.OutputDatum[] datum = {null};
      forEachMapEntry(
          r,
          key -> {
            switch (key) {
              case 0 -> address[0] = bytes(r.readByteString());
              case 1 -> {
                // Capture the value's serialized byte size for the maxValueSize check (TX-8).
                byte[] rawValue = bytes(r.readRawItem());
                value[0] = decodeValue(new CborReader(MemorySegment.ofArray(rawValue)), preConway);
                valueSize[0] = rawValue.length;
              }
              case 2 -> datum[0] = decodeDatumOption(r); // datum hash or inline datum
              case 3 -> refScript[0] = decodeReferenceScript(r); // script_ref (the on-chain script)
              default -> r.skipValue();
            }
          });
      // refScriptSize 0 here — the size-aware callers (decodeSizedOutput / decodeTxOutEntry)
      // recompute it from the raw TxOut bytes via referenceScriptSize().
      return new Transaction.Output(
          address[0],
          value[0],
          0,
          valueSize[0],
          refScript[0].plutus(),
          refScript[0].hash(),
          datum[0],
          0);
    }
    // legacy array form: [address, value, ?datum_hash] — the optional 3rd element is a datum hash.
    long len = r.readArrayHeader();
    byte[] address = bytes(r.readByteString());
    byte[] rawValue = bytes(r.readRawItem());
    Transaction.Value value =
        decodeValue(new CborReader(MemorySegment.ofArray(rawValue)), preConway);
    Transaction.Output.OutputDatum datum = null;
    if (len > 2) {
      datum = new Transaction.Output.OutputDatum(bytes(r.readByteString()), null);
      for (long i = 3; i < len; i++) {
        r.skipValue();
      }
    }
    return new Transaction.Output(address, value, 0, rawValue.length, null, null, datum, 0);
  }

  private static Transaction.Value decodeValue(CborReader r, boolean preConway) {
    if (r.peekMajorType() == 0) {
      return Transaction.Value.ada(r.readUInt()); // ada-only
    }
    r.readArrayHeader(); // [coin, multiasset]
    long coin = r.readUInt();
    MultiAsset multiAsset = decodeMultiAsset(r, false, preConway);
    if (multiAsset.isEmpty()) {
      // Canonically an ada-only value is the bare coin, but some encoders emit the [coin, {}] form
      // with an empty multiasset map — and the Haskell ledger accepts it (such outputs are
      // on-chain,
      // e.g. Preview slot 114551628). Decode it as ada-only rather than rejecting the whole block.
      return Transaction.Value.ada(coin);
    }
    return new Transaction.Value(coin, multiAsset);
  }

  /**
   * Decode a multiasset map {@code { policy_id => { asset_name => amount } }}. {@code mint} selects
   * the value domain (M-6): mint amounts are {@code nonZeroInt64} (signed, non-zero); output
   * amounts are {@code positive_coin} (≥ 1). Amounts are read as {@link BigInteger} because an
   * output {@code positive_coin} spans the full unsigned 64-bit range — a signed {@code long} would
   * wrap a value ≥ 2^63 to negative and silently corrupt conservation (H-1). An empty inner asset
   * map is malformed (Conway's CDDL requires at least one asset per policy).
   *
   * <p><b>{@code preConway} selects the value domain.</b> Conway is strict: a 0-quantity
   * <em>output</em> asset is rejected, matching cardano-ledger's Conway {@code decodeValue} →
   * {@code decodePositiveCoin} ("Expected a positive Coin. Got 0"), so bean never admits a
   * 0-quantity Conway output cardano-node rejects. Pre-Conway (Babbage and earlier) decoded amounts
   * with {@code decodeWord64} and then {@code prune}d zeros — and real Mary/Alonzo/Babbage blocks
   * <em>do</em> carry 0-quantity output assets and 0 mint amounts (found while validating mainnet
   * across eras: {@code MultiEraWitnessIT}). With {@code preConway=true} those zero entries (and a
   * policy left empty by pruning) are pruned rather than rejected, so the multi-era validator
   * decodes real pre-Conway blocks; the default ({@code false}) stays Conway-strict. See
   * lode/research/ledger/genesis-replay-snapshot-crosscheck.md.
   */
  private static MultiAsset decodeMultiAsset(CborReader r, boolean mint, boolean preConway) {
    Map<AssetId, BigInteger> quantities = new HashMap<>();
    forEachByteKey(
        r,
        policyId -> {
          long[] assetCount = {0};
          forEachByteKey(
              r,
              assetName -> {
                BigInteger amount = r.readBigInteger();
                if (preConway && amount.signum() == 0) {
                  return; // pre-Conway decoded with decodeWord64 then pruned zeros (see
                  // decodeBodies)
                }
                requireAmountDomain(amount, mint);
                quantities.merge(new AssetId(policyId, assetName), amount, BigInteger::add);
                assetCount[0]++;
              });
          // A policy whose assets were all pruned to nothing is fine pre-Conway (it pruned to
          // empty);
          // Conway's CDDL requires at least one asset per policy, so an empty map is malformed
          // there.
          if (!preConway && assetCount[0] == 0) {
            throw new IllegalStateException(
                "native-asset policy with an empty asset map is malformed");
          }
        });
    return quantities.isEmpty() ? MultiAsset.EMPTY : new MultiAsset(quantities);
  }

  /** Enforce the CDDL amount domain: mint amounts are non-zero, output amounts are ≥ 1 (M-6). */
  private static void requireAmountDomain(BigInteger amount, boolean mint) {
    if (mint) {
      if (amount.signum() == 0) {
        throw new IllegalStateException("mint amount must be non-zero (nonZeroInt64)");
      }
    } else if (amount.signum() <= 0) {
      throw new IllegalStateException(
          "output asset amount must be >= 1 (positive_coin), was " + amount);
    }
  }

  private static WitnessSet decodeWitnessSet(CborReader r) {
    List<WitnessSet.VkeyWitness> vkeyWitnesses = new ArrayList<>();
    List<WitnessSet.NativeScriptWitness> nativeScripts = new ArrayList<>();
    List<WitnessSet.PlutusScript> plutusV1 = new ArrayList<>();
    List<WitnessSet.PlutusScript> plutusV2 = new ArrayList<>();
    List<WitnessSet.PlutusScript> plutusV3 = new ArrayList<>();
    List<byte[]> plutusDatums = new ArrayList<>();
    List<WitnessSet.Redeemer> redeemers = new ArrayList<>();
    forEachMapEntry(
        r,
        key -> {
          switch (key) {
            case 0 -> { // vkey witnesses
              if (r.peekMajorType() == 6) r.readTag();
              forEachItem(
                  r,
                  () -> {
                    r.readArrayHeader();
                    byte[] vkey = bytes(r.readByteString());
                    byte[] signature = bytes(r.readByteString());
                    vkeyWitnesses.add(new WitnessSet.VkeyWitness(vkey, signature));
                  });
            }
            case 1 -> { // native_scripts
              if (r.peekMajorType() == 6) r.readTag();
              forEachItem(
                  r,
                  () -> {
                    byte[] raw = bytes(r.readRawItem());
                    nativeScripts.add(
                        new WitnessSet.NativeScriptWitness(
                            NativeScript.hashOf(raw), NativeScript.decode(raw)));
                  });
            }
            case 2 -> { // bootstrap_witness (set) — Byron-address witnesses. Consumed (phase-1
              // tracks the UTxO, not bootstrap witnesses) but decoded so the block parses.
              if (r.peekMajorType() == 6) r.readTag();
              forEachItem(r, () -> r.readRawItem());
            }
            case 3 -> { // plutus_v1_script (set)
              if (r.peekMajorType() == 6) r.readTag();
              forEachItem(
                  r,
                  () ->
                      plutusV1.add(
                          new WitnessSet.PlutusScript(
                              WitnessSet.PlutusScript.Language.V1, bytes(r.readByteString()))));
            }
            case 4 -> { // plutus_data (set / list)
              if (r.peekMajorType() == 6) r.readTag();
              forEachItem(r, () -> plutusDatums.add(bytes(r.readRawItem())));
            }
            case 5 -> decodeRedeemers(r, redeemers); // Conway map form or legacy array form
            case 6 -> { // plutus_v2_script (set)
              if (r.peekMajorType() == 6) r.readTag();
              forEachItem(
                  r,
                  () ->
                      plutusV2.add(
                          new WitnessSet.PlutusScript(
                              WitnessSet.PlutusScript.Language.V2, bytes(r.readByteString()))));
            }
            case 7 -> { // plutus_v3_script (set)
              if (r.peekMajorType() == 6) r.readTag();
              forEachItem(
                  r,
                  () ->
                      plutusV3.add(
                          new WitnessSet.PlutusScript(
                              WitnessSet.PlutusScript.Language.V3, bytes(r.readByteString()))));
            }
            default -> r.skipValue();
          }
        });
    return new WitnessSet(
        vkeyWitnesses, nativeScripts, plutusV1, plutusV2, plutusV3, plutusDatums, redeemers);
  }

  /**
   * Decode the redeemers witness (witness-set key 5). Conway encodes redeemers as a map {@code {
   * [tag, index] => [data, ex_units] }}; earlier eras use an array {@code [ [tag, index, data,
   * ex_units], ... ]} (optionally set-tagged). Either way each redeemer carries one plutus_data and
   * ex_units {@code [mem, steps]}.
   */
  private static void decodeRedeemers(CborReader r, List<WitnessSet.Redeemer> out) {
    if (r.peekMajorType() == 5) { // Conway map form
      long n = r.readMapHeader();
      boolean indef = n < 0;
      for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
        r.readArrayHeader(); // key: [tag, index]
        int tag = (int) r.readUInt();
        int index = (int) r.readUInt();
        r.readArrayHeader(); // value: [data, ex_units]
        byte[] data = bytes(r.readRawItem());
        r.readArrayHeader(); // ex_units: [mem, steps]
        long mem = r.readUInt();
        long steps = r.readUInt();
        out.add(redeemer(tag, index, data, mem, steps));
      }
    } else { // legacy array form
      if (r.peekMajorType() == 6) r.readTag();
      forEachItem(
          r,
          () -> {
            r.readArrayHeader(); // [tag, index, data, ex_units]
            int tag = (int) r.readUInt();
            int index = (int) r.readUInt();
            byte[] data = bytes(r.readRawItem());
            r.readArrayHeader(); // ex_units: [mem, steps]
            long mem = r.readUInt();
            long steps = r.readUInt();
            out.add(redeemer(tag, index, data, mem, steps));
          });
    }
  }

  private static WitnessSet.Redeemer redeemer(
      int tag, int index, byte[] data, long mem, long steps) {
    WitnessSet.Redeemer.Tag t =
        switch (tag) {
          case 0 -> WitnessSet.Redeemer.Tag.SPEND;
          case 1 -> WitnessSet.Redeemer.Tag.MINT;
          case 2 -> WitnessSet.Redeemer.Tag.CERT;
          case 3 -> WitnessSet.Redeemer.Tag.REWARD;
          case 4 -> WitnessSet.Redeemer.Tag.VOTE; // Conway voting redeemer
          case 5 -> WitnessSet.Redeemer.Tag.PROPOSE; // Conway proposing redeemer
          default -> throw new IllegalStateException("unknown redeemer tag " + tag);
        };
    // A redeemer carries no datum of its own — the datum comes from the spent output, resolved at
    // phase-2 time. Store the redeemer's plutus_data as the redeemer payload.
    return new WitnessSet.Redeemer(t, index, new byte[0], data, mem, steps);
  }

  private static byte[] bytes(MemorySegment segment) {
    return segment.toArray(ValueLayout.JAVA_BYTE);
  }

  @FunctionalInterface
  private interface ItemReader {
    void read();
  }

  @FunctionalInterface
  private interface EntryReader {
    void read(int key);
  }

  private static void forEachItem(CborReader r, ItemReader item) {
    long n = r.readArrayHeader();
    if (n < 0) {
      while (!r.tryReadBreak()) {
        item.read();
      }
    } else {
      for (long i = 0; i < n; i++) {
        item.read();
      }
    }
  }

  private static void forEachMapEntry(CborReader r, EntryReader entry) {
    long n = r.readMapHeader();
    if (n < 0) {
      while (!r.tryReadBreak()) {
        entry.read((int) r.readUInt());
      }
    } else {
      for (long i = 0; i < n; i++) {
        entry.read((int) r.readUInt());
      }
    }
  }

  @FunctionalInterface
  private interface ByteKeyReader {
    void read(byte[] key);
  }

  /** Iterate a map whose keys are byte strings, leaving the reader at each value. */
  private static void forEachByteKey(CborReader r, ByteKeyReader entry) {
    long n = r.readMapHeader();
    if (n < 0) {
      while (!r.tryReadBreak()) {
        entry.read(bytes(r.readByteString()));
      }
    } else {
      for (long i = 0; i < n; i++) {
        entry.read(bytes(r.readByteString()));
      }
    }
  }
}
