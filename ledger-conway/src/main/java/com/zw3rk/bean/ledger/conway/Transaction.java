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

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.OptionalLong;

/**
 * A Conway transaction, decoded to the fields M2 phase-1 validation needs: its id (Blake2b-256 of
 * the canonical body CBOR), inputs, outputs, fee, total withdrawals, treasury donation, the
 * certificate deposit summary, the collateral (consumed only when the transaction fails phase-2),
 * the explicit required signers (key-hashes that must witness), the validity interval (against
 * which timelock scripts are evaluated), the mint/burn bundle, the reference inputs (tx_body key 18
 * — inputs read but not spent), the optional declared {@code networkId} (key 15, {@code -1} when
 * absent), the optional declared {@code currentTreasuryValue} (key 21: the raw 64 bits of the
 * unsigned wire value, {@code -1} when absent, with {@link #currentTreasuryValuePresent()} telling
 * the two apart), and the <em>key-credential</em> hashes that must witness the tx beyond its spent
 * inputs and explicit required_signers — the reward-account, certificate and pool-owner authorizers
 * (script credentials are script-authorized and excluded here). Outputs carry datum hashes or
 * inline datum CBOR ({@link Output.OutputDatum}), while witness datums belong to the witness
 * representation. A Dijkstra body projected onto this record also carries its {@code
 * direct_deposits} (key 25) when its generation applies them ({@link DirectDeposit}); every other
 * transaction carries none. It likewise carries the credentials its {@code
 * account_balance_intervals} (keys 26/27) bind ({@link #accountReads}): accounts the transaction
 * reads but never changes, which a pass's reward-account union must still resolve (HC8).
 */
public record Transaction(
    byte[] txId,
    List<Input> inputs,
    List<Output> outputs,
    long fee,
    long withdrawals,
    long donation,
    Certificates certificates,
    Collateral collateral,
    List<byte[]> requiredSigners,
    ValidityInterval validityInterval,
    MultiAsset mint,
    List<Input> referenceInputs,
    int networkId,
    long currentTreasuryValue,
    List<byte[]> requiredKeyWitnesses,
    List<Withdrawal> withdrawalEntries,
    List<byte[]> requiredScriptWitnesses,
    boolean hasGovernanceActions,
    Governance.TxGovernance governance,
    boolean currentTreasuryValuePresent,
    List<DirectDeposit> directDeposits,
    List<Credential> accountReads) {
  /** Defensive copy: the caller's txId array is not shared. */
  public Transaction {
    txId = txId.clone();
    directDeposits = directDeposits == null ? List.of() : List.copyOf(directDeposits);
    accountReads = accountReads == null ? List.of() : List.copyOf(accountReads);
  }

  /**
   * The 21-field form with no {@code accountReads}: every Conway transaction, and every rebuild of
   * a projection whose interval accounts no pass union needs. Only the Dijkstra projection sets
   * them, because only a Dijkstra body has {@code account_balance_intervals}.
   */
  public Transaction(
      byte[] txId,
      List<Input> inputs,
      List<Output> outputs,
      long fee,
      long withdrawals,
      long donation,
      Certificates certificates,
      Collateral collateral,
      List<byte[]> requiredSigners,
      ValidityInterval validityInterval,
      MultiAsset mint,
      List<Input> referenceInputs,
      int networkId,
      long currentTreasuryValue,
      List<byte[]> requiredKeyWitnesses,
      List<Withdrawal> withdrawalEntries,
      List<byte[]> requiredScriptWitnesses,
      boolean hasGovernanceActions,
      Governance.TxGovernance governance,
      boolean currentTreasuryValuePresent,
      List<DirectDeposit> directDeposits) {
    this(
        txId,
        inputs,
        outputs,
        fee,
        withdrawals,
        donation,
        certificates,
        collateral,
        requiredSigners,
        validityInterval,
        mint,
        referenceInputs,
        networkId,
        currentTreasuryValue,
        requiredKeyWitnesses,
        withdrawalEntries,
        requiredScriptWitnesses,
        hasGovernanceActions,
        governance,
        currentTreasuryValuePresent,
        directDeposits,
        List.of());
  }

  /**
   * The 20-field form with no {@code direct_deposits}: every Conway transaction, and every
   * projection of a Dijkstra body whose generation does not apply them (see {@link
   * #directDeposits()}). The decoder ({@link ConwayTx}) uses it.
   */
  public Transaction(
      byte[] txId,
      List<Input> inputs,
      List<Output> outputs,
      long fee,
      long withdrawals,
      long donation,
      Certificates certificates,
      Collateral collateral,
      List<byte[]> requiredSigners,
      ValidityInterval validityInterval,
      MultiAsset mint,
      List<Input> referenceInputs,
      int networkId,
      long currentTreasuryValue,
      List<byte[]> requiredKeyWitnesses,
      List<Withdrawal> withdrawalEntries,
      List<byte[]> requiredScriptWitnesses,
      boolean hasGovernanceActions,
      Governance.TxGovernance governance,
      boolean currentTreasuryValuePresent) {
    this(
        txId,
        inputs,
        outputs,
        fee,
        withdrawals,
        donation,
        certificates,
        collateral,
        requiredSigners,
        validityInterval,
        mint,
        referenceInputs,
        networkId,
        currentTreasuryValue,
        requiredKeyWitnesses,
        withdrawalEntries,
        requiredScriptWitnesses,
        hasGovernanceActions,
        governance,
        currentTreasuryValuePresent,
        List.of());
  }

  /**
   * The 19-field form without an explicit presence flag for {@code current_treasury_value}: the
   * value is declared exactly when it is non-negative, {@code -1} (any negative) meaning "not
   * declared". This is the pre-existing meaning, kept for callers that do not decode from the wire;
   * it cannot represent a declared value of 2^63 or more (raw negative bits). The decoder ({@link
   * ConwayTx}) and every rebuild of a decoded transaction use the canonical constructor with the
   * explicit flag.
   */
  public Transaction(
      byte[] txId,
      List<Input> inputs,
      List<Output> outputs,
      long fee,
      long withdrawals,
      long donation,
      Certificates certificates,
      Collateral collateral,
      List<byte[]> requiredSigners,
      ValidityInterval validityInterval,
      MultiAsset mint,
      List<Input> referenceInputs,
      int networkId,
      long currentTreasuryValue,
      List<byte[]> requiredKeyWitnesses,
      List<Withdrawal> withdrawalEntries,
      List<byte[]> requiredScriptWitnesses,
      boolean hasGovernanceActions,
      Governance.TxGovernance governance) {
    this(
        txId,
        inputs,
        outputs,
        fee,
        withdrawals,
        donation,
        certificates,
        collateral,
        requiredSigners,
        validityInterval,
        mint,
        referenceInputs,
        networkId,
        currentTreasuryValue,
        requiredKeyWitnesses,
        withdrawalEntries,
        requiredScriptWitnesses,
        hasGovernanceActions,
        governance,
        currentTreasuryValue >= 0);
  }

  /** The decoded governance proposals this tx tables (convenience over {@link #governance()}). */
  public List<Governance.ProposalProcedure> governanceProposals() {
    return governance.proposals();
  }

  /**
   * The single phase-1 read set: spending inputs plus reference inputs, de-duplicated in wire-group
   * order. Every existence/dependency decision must use this abstraction; only state mutation uses
   * {@link #inputs()} because reference inputs are read but never spent.
   */
  public List<Input> readInputs() {
    LinkedHashSet<Input> read = new LinkedHashSet<>(inputs);
    read.addAll(referenceInputs);
    return List.copyOf(read);
  }

  /**
   * The 18-field form without the decoded governance (GOV) — defaults it to empty. The full decode
   * ({@link ConwayTx}) uses the canonical constructor.
   */
  public Transaction(
      byte[] txId,
      List<Input> inputs,
      List<Output> outputs,
      long fee,
      long withdrawals,
      long donation,
      Certificates certificates,
      Collateral collateral,
      List<byte[]> requiredSigners,
      ValidityInterval validityInterval,
      MultiAsset mint,
      List<Input> referenceInputs,
      int networkId,
      long currentTreasuryValue,
      List<byte[]> requiredKeyWitnesses,
      List<Withdrawal> withdrawalEntries,
      List<byte[]> requiredScriptWitnesses,
      boolean hasGovernanceActions) {
    this(
        txId,
        inputs,
        outputs,
        fee,
        withdrawals,
        donation,
        certificates,
        collateral,
        requiredSigners,
        validityInterval,
        mint,
        referenceInputs,
        networkId,
        currentTreasuryValue,
        requiredKeyWitnesses,
        withdrawalEntries,
        requiredScriptWitnesses,
        hasGovernanceActions,
        Governance.TxGovernance.EMPTY);
  }

  /**
   * The pre-TX-10 form (16 fields through {@code requiredKeyWitnesses} + {@code withdrawalEntries})
   * — defaults the script-credential certificate witnesses to empty and {@code
   * hasGovernanceActions} to false (no voting/proposal procedures). The full decode ({@link
   * ConwayTx}) uses the canonical constructor.
   */
  public Transaction(
      byte[] txId,
      List<Input> inputs,
      List<Output> outputs,
      long fee,
      long withdrawals,
      long donation,
      Certificates certificates,
      Collateral collateral,
      List<byte[]> requiredSigners,
      ValidityInterval validityInterval,
      MultiAsset mint,
      List<Input> referenceInputs,
      int networkId,
      long currentTreasuryValue,
      List<byte[]> requiredKeyWitnesses,
      List<Withdrawal> withdrawalEntries) {
    this(
        txId,
        inputs,
        outputs,
        fee,
        withdrawals,
        donation,
        certificates,
        collateral,
        requiredSigners,
        validityInterval,
        mint,
        referenceInputs,
        networkId,
        currentTreasuryValue,
        requiredKeyWitnesses,
        withdrawalEntries,
        List.of(),
        false);
  }

  /**
   * The reward accounts withdrawn from (tx_body key 5), without their coins — the network-id check
   * (phase-1) only needs the 29-byte account headers. Derived from {@link #withdrawalEntries()}.
   */
  public List<byte[]> withdrawalRewardAccounts() {
    return withdrawalEntries.stream().map(Withdrawal::rewardAccount).toList();
  }

  /**
   * A single withdrawal: a 29-byte {@code rewardAccount} (header ‖ 28-byte stake credential hash)
   * and the {@code coin} claimed from it. Phase-2 needs the per-account coin to build the {@code
   * TxInfo} withdrawals map; value conservation sums these entries exactly rather than using
   * the potentially wrapping legacy {@link #withdrawals()} aggregate.
   */
  public record Withdrawal(byte[] rewardAccount, long coin) {
    /** Defensive copy: the caller's account array is not shared. */
    public Withdrawal {
      rewardAccount = rewardAccount.clone();
    }

    @Override
    public byte[] rewardAccount() {
      return rewardAccount.clone();
    }

    /**
     * The account bytes without the defensive copy {@link #rewardAccount()} makes: for read-only
     * hot-path use (header probes) where the caller never mutates them. The canonical constructor
     * cloned at construction, so they are privately owned.
     */
    byte[] rewardAccountReadOnly() {
      return rewardAccount;
    }
  }

  /**
   * One {@code direct_deposits} entry (Dijkstra body key 25): a 29-byte {@code rewardAccount} and
   * the {@code coin} paid into it.
   *
   * <p>A transaction carries these only where its generation applies them: from {@code
   * prototype-2026w36} on, the coin is produced value of the level that declares it and is added to
   * the account's balance after the level's certificates (cardano-ledger {@code a8202cd7f3}, {@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/UTxO.hs:145} and {@code
   * Rules/Entities.hs:299-303}; the Leios testnet's {@code d93c6546}, {@code UTxO.hs:145} and
   * {@code Rules/Entities.hs:306-310}). Conway has no such field, so a Conway transaction carries
   * none.
   */
  public record DirectDeposit(byte[] rewardAccount, long coin) {
    /** Defensive copy: the caller's account array is not shared. */
    public DirectDeposit {
      rewardAccount = rewardAccount.clone();
    }

    @Override
    public byte[] rewardAccount() {
      return rewardAccount.clone();
    }
  }

  /** Convenience for tests: a transaction with no withdrawals/donation/certs. */
  public Transaction(byte[] txId, List<Input> inputs, List<Output> outputs, long fee) {
    this(txId, inputs, outputs, fee, 0, 0, Certificates.NONE);
  }

  /** Convenience: a transaction without collateral (the common, phase-2-valid case). */
  public Transaction(
      byte[] txId,
      List<Input> inputs,
      List<Output> outputs,
      long fee,
      long withdrawals,
      long donation,
      Certificates certificates) {
    this(txId, inputs, outputs, fee, withdrawals, donation, certificates, Collateral.NONE);
  }

  /** Convenience: a transaction with collateral but no explicit required signers. */
  public Transaction(
      byte[] txId,
      List<Input> inputs,
      List<Output> outputs,
      long fee,
      long withdrawals,
      long donation,
      Certificates certificates,
      Collateral collateral) {
    this(txId, inputs, outputs, fee, withdrawals, donation, certificates, collateral, List.of());
  }

  /** Convenience: a transaction with no constrained validity interval and no mint. */
  public Transaction(
      byte[] txId,
      List<Input> inputs,
      List<Output> outputs,
      long fee,
      long withdrawals,
      long donation,
      Certificates certificates,
      Collateral collateral,
      List<byte[]> requiredSigners) {
    this(
        txId,
        inputs,
        outputs,
        fee,
        withdrawals,
        donation,
        certificates,
        collateral,
        requiredSigners,
        ValidityInterval.ALWAYS,
        MultiAsset.EMPTY);
  }

  /**
   * Convenience: a transaction with an explicit validity interval and mint but no reference inputs,
   * declared network id, or declared treasury value (the pre-M-3 shape).
   */
  public Transaction(
      byte[] txId,
      List<Input> inputs,
      List<Output> outputs,
      long fee,
      long withdrawals,
      long donation,
      Certificates certificates,
      Collateral collateral,
      List<byte[]> requiredSigners,
      ValidityInterval validityInterval,
      MultiAsset mint) {
    this(
        txId,
        inputs,
        outputs,
        fee,
        withdrawals,
        donation,
        certificates,
        collateral,
        requiredSigners,
        validityInterval,
        mint,
        List.of(),
        -1,
        -1,
        List.of(),
        List.of());
  }

  /**
   * The validity interval {@code [start, end)} from tx_body keys 8 (invalid_before) and 3
   * (invalid_hereafter); an absent bound is unconstrained.
   */
  public record ValidityInterval(OptionalLong start, OptionalLong end) {
    public static final ValidityInterval ALWAYS =
        new ValidityInterval(OptionalLong.empty(), OptionalLong.empty());

    /** Whether the unsigned slot is at or after the inclusive lower bound. */
    public boolean hasStartedAt(long slot) {
      return start.isEmpty() || Long.compareUnsigned(slot, start.getAsLong()) >= 0;
    }

    /** Whether the unsigned slot is at or beyond the exclusive upper bound. */
    public boolean hasExpiredAt(long slot) {
      return end.isPresent() && Long.compareUnsigned(slot, end.getAsLong()) >= 0;
    }
  }

  /**
   * A transaction input: a reference to a prior output {@code (txId, index)}. The natural order is
   * the ledger's {@code TxIn} ordering (ascending by txId bytes, then index); it compares the
   * backing arrays directly without cloning.
   */
  public record Input(byte[] txId, long index) implements Comparable<Input> {
    public Input {
      txId = txId.clone();
    }

    @Override
    public byte[] txId() {
      return txId.clone();
    }

    /**
     * The backing {@code txId} array itself, without the defensive copy {@link #txId()} makes: for
     * read-only hot-path use (projections, index keys) where the caller never mutates it. The
     * canonical constructor cloned it at construction, so it is privately owned.
     */
    public byte[] txIdReadOnly() {
      return txId;
    }

    @Override
    public int compareTo(Input other) {
      final int cmp = Arrays.compareUnsigned(this.txId, other.txId);
      return cmp != 0 ? cmp : Long.compare(this.index, other.index);
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof Input i && i.index == index && Arrays.equals(i.txId, txId);
    }

    /** Native-order 64-bit view of the txId (no byte swap); the hash never leaves the process. */
    private static final VarHandle LONG_NATIVE =
        MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.nativeOrder());

    @Override
    public int hashCode() {
      // O(1) for a 32-byte txId: fold txId[0..7] ^ txId[24..31] (both ends, so a prefix-only
      // collision does not suffice). Equal inputs have equal txId bytes, so equal hashes.
      long h =
          txId.length >= 32
              ? (long) LONG_NATIVE.get(txId, 0) ^ (long) LONG_NATIVE.get(txId, 24)
              : Arrays.hashCode(txId);
      return (int) (h ^ (h >>> 32)) * 31 + Long.hashCode(index);
    }

    @Override
    public String toString() {
      return HexFormat.of().formatHex(txId) + "#" + index;
    }
  }

  /**
   * A transaction output: an address, a value, the whole output's serialized CBOR size (for
   * min-UTxO), the <em>value</em>'s serialized size (for the Conway {@code maxValueSize} check,
   * TX-8 {@code OutputTooBigUTxO}), an optional {@code referenceScript} (TxOut key 3 — supply a
   * Plutus validator without a witness-set copy), an optional {@code datum} (key 2), and the
   * reference script's {@code originalBytes} size {@code refScriptSize} (the inner script content
   * alone — see {@link UtxoEntry#refScriptSize} — for the Conway reference-script min-fee
   * surcharge, TX-3). {@code valueSize} is 0 for synthetic outputs (the size check is then a
   * no-op); {@code referenceScript}/{@code datum} are {@code null} when the output attaches none;
   * {@code refScriptSize} is 0 when there is no reference script — and, unlike {@code
   * referenceScript} (which is {@code null} for a native reference script, not being a phase-2
   * validator), it is populated for <em>both</em> native and Plutus reference scripts, so a
   * block-created output that later resolves a min-fee surcharge charges the right amount.
   */
  public record Output(
      byte[] address,
      Value value,
      int serializedSize,
      int valueSize,
      WitnessSet.PlutusScript referenceScript,
      WitnessSet.NativeScriptWitness referenceNativeScript,
      byte[] referenceScriptHash,
      OutputDatum datum,
      int refScriptSize) {

    /** Defensively copies the byte[] components at construction and exposure. */
    public Output {
      address = address == null ? null : address.clone();
      referenceScriptHash = referenceScriptHash == null ? null : referenceScriptHash.clone();
    }

    /**
     * Back-compatible canonical form from before native reference-script bodies were retained. A
     * hash-only native reference remains unresolved; decoded live outputs use the full form.
     */
    public Output(
        byte[] address,
        Value value,
        int serializedSize,
        int valueSize,
        WitnessSet.PlutusScript referenceScript,
        byte[] referenceScriptHash,
        OutputDatum datum,
        int refScriptSize) {
      this(
          address,
          value,
          serializedSize,
          valueSize,
          referenceScript,
          null,
          referenceScriptHash,
          datum,
          refScriptSize);
    }

    @Override
    public byte[] address() {
      return address == null ? null : address.clone();
    }

    /**
     * The address <b>without</b> the defensive copy — for read-only decode/check call sites that
     * never retain the array. The record stays immutable: callers must treat the result as
     * read-only.
     */
    public byte[] addressReadOnly() {
      return address;
    }

    @Override
    public byte[] referenceScriptHash() {
      return referenceScriptHash == null ? null : referenceScriptHash.clone();
    }

    /**
     * Back-compat: an output without the separate reference-script hash or size. {@code
     * referenceScriptHash} carries <em>any</em> reference-script type into the Plutus {@code
     * ScriptContext}'s {@code Maybe ScriptHash} field (native scripts too); when only the typed
     * Plutus {@code referenceScript} is supplied it is derived from it ({@code null} when none).
     * {@code refScriptSize} defaults to 0 — the decode path uses the canonical 8-arg form so a
     * block-created output carries its reference script's min-fee size.
     */
    public Output(
        byte[] address,
        Value value,
        int serializedSize,
        int valueSize,
        WitnessSet.PlutusScript referenceScript,
        OutputDatum datum) {
      this(
          address,
          value,
          serializedSize,
          valueSize,
          referenceScript,
          null,
          referenceScript == null ? null : referenceScript.scriptHash(),
          datum,
          0);
    }

    /** Convenience: a reference script (no value size / datum). */
    public Output(
        byte[] address, Value value, int serializedSize, WitnessSet.PlutusScript referenceScript) {
      this(address, value, serializedSize, 0, referenceScript, null);
    }

    /** Convenience: whole-output + value size (TX-8), no reference script / datum. */
    public Output(byte[] address, Value value, int serializedSize, int valueSize) {
      this(address, value, serializedSize, valueSize, null, null, null, null, 0);
    }

    /** Convenience for callers that record the whole-output size but not the value size. */
    public Output(byte[] address, Value value, int serializedSize) {
      this(address, value, serializedSize, 0, null, null, null, null, 0);
    }

    /** Convenience for tests / synthetic outputs where the serialized sizes are irrelevant. */
    public Output(byte[] address, Value value) {
      this(address, value, 0, 0, null, null, null, null, 0);
    }

    /**
     * An output's datum (Conway TxOut key 2 = {@code datum_option}): either a 32-byte {@code hash}
     * ({@code [0, hash]}) or an {@code inline} datum's Plutus-data CBOR ({@code [1, #6.24(bytes
     * .cbor plutus_data)]}, unwrapped to the inner plutus_data). Exactly one is non-null.
     */
    public record OutputDatum(byte[] hash, byte[] inline) {
      /** Defensively copies both arrays (exactly one is non-null) at construction and exposure. */
      public OutputDatum {
        hash = hash == null ? null : hash.clone();
        inline = inline == null ? null : inline.clone();
      }

      @Override
      public byte[] hash() {
        return hash == null ? null : hash.clone();
      }

      @Override
      public byte[] inline() {
        return inline == null ? null : inline.clone();
      }

      @Override
      public boolean equals(Object o) {
        return o instanceof OutputDatum d
            && Arrays.equals(hash, d.hash)
            && Arrays.equals(inline, d.inline);
      }

      @Override
      public int hashCode() {
        return 31 * Arrays.hashCode(hash) + Arrays.hashCode(inline);
      }
    }
  }

  /**
   * The collateral a transaction pledges against phase-2 script failure: the collateral {@code
   * inputs} (tx_body key 13), an optional collateral {@code returnOutput} (key 16) for the change,
   * and the declared {@code total} collateral coin to be collected (key 17). These are consumed
   * instead of the regular inputs/outputs only when the tx is marked invalid (phase-2-failed).
   *
   * <p>{@code totalPresent} records whether {@code total_collateral} (body key 17) was actually on
   * the wire, which is <b>not</b> recoverable from {@code total} alone: Babbage {@code
   * Rules/Utxo.hs} skips the balance equality only for {@code SNothing}, so an explicit {@code
   * SJust 0} must still be compared (L2). Collapsing the two into "total == 0" let a transaction
   * declare zero while collecting a positive balance.
   */
  public record Collateral(
      List<Input> inputs, Output returnOutput, long total, boolean totalPresent) {
    public static final Collateral NONE = new Collateral(List.of(), null, 0, false);

    /**
     * As the canonical constructor, inferring presence from {@code total != 0} — today's meaning,
     * kept for every caller that does not decode from the wire and so cannot know any better. Only
     * the decoder, which sees whether key 17 appeared, supplies presence explicitly.
     */
    public Collateral(List<Input> inputs, Output returnOutput, long total) {
      this(inputs, returnOutput, total, total != 0);
    }

    public boolean isEmpty() {
      return inputs.isEmpty() && returnOutput == null && total == 0 && !totalPresent;
    }
  }

  /** A value: lovelace plus a (possibly empty) native-asset bundle. */
  public record Value(long coin, MultiAsset multiAsset) {
    public static Value ada(long coin) {
      return new Value(coin, MultiAsset.EMPTY);
    }

    public boolean hasMultiAsset() {
      return !multiAsset.isEmpty();
    }
  }
}
