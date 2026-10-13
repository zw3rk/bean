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

/**
 * A resolved UTxO entry: the lovelace {@code coin} held by an output and its {@code
 * paymentCredential} (the key or script hash that must authorise spending it). The credential is
 * {@code null} for Byron/bootstrap outputs, which are witnessed differently and are not required to
 * produce a Shelley vkey witness.
 *
 * <p>Note (footprint): the forward-validation path currently materialises every snapshot entry —
 * including its 28-byte credential hash — in an on-heap map. The production path should resolve
 * credentials on demand from the off-heap store (the {@code storage} module's LedgerDB), so the
 * resident set does not scale with the UTxO size.
 *
 * <p>{@code stakingCredential}, {@code referenceScript} and {@code datum} are the resolved output's
 * phase-2 fields — the address's optional stake part ({@code null} for enterprise/pointer/reward
 * addresses) and the Conway TxOut keys 3/2 (a reference validator / a spending datum) — that the
 * Plutus {@code ScriptContext} needs. A pointer address's stake part is not a credential: it is
 * {@link #stakingPointer()}, held on {@code paymentAddress}. {@code refScriptSize} is the {@code
 * originalBytes} size of the output's reference script (key 3 {@code script_ref}), or 0 when it
 * carries none — the per-input contribution to the Conway reference-script min-fee surcharge (TX-3,
 * cardano-ledger {@code txNonDistinctRefScriptsSize}); it tracks the on-chain size of {@code
 * referenceScript} when present.
 */
public record UtxoEntry(
    long coin,
    Credential paymentCredential,
    Credential stakingCredential,
    MultiAsset assets,
    WitnessSet.PlutusScript referenceScript,
    WitnessSet.NativeScriptWitness referenceNativeScript,
    byte[] referenceScriptHash,
    Transaction.Output.OutputDatum datum,
    int refScriptSize,
    Addresses.PaymentAddress paymentAddress) {

  /** An entry without staking/refscript/datum (the common pre-phase-2 form). */
  public UtxoEntry(long coin, Credential paymentCredential, MultiAsset assets) {
    this(coin, paymentCredential, null, assets, null, null, null, null, 0);
  }

  /**
   * An entry carrying only the reference-script SIZE (TX-3 min-fee), no resolved phase-2 fields.
   */
  public UtxoEntry(long coin, Credential paymentCredential, MultiAsset assets, int refScriptSize) {
    this(coin, paymentCredential, null, assets, null, null, null, null, refScriptSize);
  }

  /**
   * An entry with a reference script but no staking/datum (back-compat with the M2 four-arg form);
   * derives {@code refScriptSize} from the script's bytes.
   */
  public UtxoEntry(
      long coin,
      Credential paymentCredential,
      MultiAsset assets,
      WitnessSet.PlutusScript referenceScript) {
    this(
        coin,
        paymentCredential,
        null,
        assets,
        referenceScript,
        null,
        referenceScript == null ? null : referenceScript.scriptHash(),
        null,
        referenceScript == null ? 0 : referenceScript.cbor().length);
  }

  /**
   * The B2 six-arg form (resolved phase-2 fields), without a separate reference-script hash —
   * derives the hash from the typed Plutus {@code referenceScript} (Plutus only) and {@code
   * refScriptSize} from its bytes when present.
   */
  public UtxoEntry(
      long coin,
      Credential paymentCredential,
      Credential stakingCredential,
      MultiAsset assets,
      WitnessSet.PlutusScript referenceScript,
      Transaction.Output.OutputDatum datum) {
    this(
        coin,
        paymentCredential,
        stakingCredential,
        assets,
        referenceScript,
        null,
        referenceScript == null ? null : referenceScript.scriptHash(),
        datum,
        referenceScript == null ? 0 : referenceScript.cbor().length);
  }

  /** Back-compatible full form from before native reference-script bodies were retained. */
  public UtxoEntry(
      long coin,
      Credential paymentCredential,
      Credential stakingCredential,
      MultiAsset assets,
      WitnessSet.PlutusScript referenceScript,
      byte[] referenceScriptHash,
      Transaction.Output.OutputDatum datum,
      int refScriptSize) {
    this(
        coin,
        paymentCredential,
        stakingCredential,
        assets,
        referenceScript,
        null,
        referenceScriptHash,
        datum,
        refScriptSize);
  }

  /**
   * The full B2 form carrying the reference-script {@code hash} explicitly — used by the TxOut
   * decoder so a <em>native</em> reference script (which has no Plutus {@code referenceScript})
   * still surfaces its hash in the Plutus {@code ScriptContext}'s {@code Maybe ScriptHash} field.
   * Derives {@code refScriptSize} from the Plutus script's bytes when present (native size is
   * tracked separately at decode).
   */
  public UtxoEntry(
      long coin,
      Credential paymentCredential,
      Credential stakingCredential,
      MultiAsset assets,
      WitnessSet.PlutusScript referenceScript,
      WitnessSet.NativeScriptWitness referenceNativeScript,
      byte[] referenceScriptHash,
      Transaction.Output.OutputDatum datum,
      int refScriptSize) {
    this(
        coin,
        paymentCredential,
        stakingCredential,
        assets,
        referenceScript,
        referenceNativeScript,
        referenceScriptHash,
        datum,
        refScriptSize,
        paymentCredential == null
            ? Addresses.UNKNOWN_PAYMENT_ADDRESS
            : new Addresses.PaymentAddress.Shelley(paymentCredential));
  }

  /**
   * Full form with exact discriminated address-authorization fields for bootstrap validation.
   * Legacy constructors synthesize a Shelley or unknown marker from their nullable credential; they
   * do not reconstruct literal raw address bytes.
   */
  public UtxoEntry {
    // Defensive copy: a record carrying byte[] must copy on the way in, so a caller mutating its
    // own array cannot rewrite a constructed value. The referenceScriptHash() accessor returns this
    // internal array by reference and callers must treat it as read-only. Cloning here in the
    // canonical constructor protects every delegating constructor.
    referenceScriptHash = referenceScriptHash == null ? null : referenceScriptHash.clone();
    paymentAddress = paymentAddress == null ? Addresses.UNKNOWN_PAYMENT_ADDRESS : paymentAddress;
  }

  /**
   * The stake pointer of an output at a pointer address, which a Plutus script sees as {@code Just
   * (StakingPtr slot txIx certIx)} (cardano-ledger {@code transStakeReference}); {@code null} for
   * every other address and for an entry whose constructor was given no raw address. It is read
   * from the address bytes with the rest of {@link #paymentAddress()} ({@link
   * Addresses#decodePaymentAddress}). An address has a stake credential, a stake pointer, or
   * neither, never both.
   */
  public Addresses.StakePointer stakingPointer() {
    return paymentAddress instanceof Addresses.PaymentAddress.Shelley shelley
        ? shelley.stakePointer()
        : null;
  }

  /** An entry with a coin but no resolved credential or assets (e.g. a synthetic test input). */
  public static UtxoEntry ofCoin(long coin) {
    return new UtxoEntry(coin, null, null, MultiAsset.EMPTY, null, null, null, null, 0);
  }
}
