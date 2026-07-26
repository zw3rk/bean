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

import java.util.List;

/**
 * A Conway transaction witness set, covering all witness types per the CDDL:
 *
 * <pre>
 *   transaction_witness_set =
 *     { 0: [* vkeywitness]
 *     , 1: [* native_script]
 *     , 2: [* plutus_v1_script]
 *     , 3: [* plutus_data]
 *     , 4: [* redeemer]
 *     , 5: [* plutus_v2_script]
 *     , 6: [* plutus_v3_script]
 *     , ... }
 * </pre>
 */
public record WitnessSet(
    List<VkeyWitness> vkeyWitnesses,
    List<NativeScriptWitness> nativeScripts,
    List<PlutusScript> plutusV1Scripts,
    List<PlutusScript> plutusV2Scripts,
    List<PlutusScript> plutusV3Scripts,
    List<byte[]> plutusDatums, // raw CBOR Plutus Data; elements are read-only decoder references
    List<Redeemer> redeemers) {

  /** Convenience: a witness set with only vkey witnesses. */
  public WitnessSet(List<VkeyWitness> vkeyWitnesses) {
    this(vkeyWitnesses, List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
  }

  /** Convenience: vkey + native scripts, no Plutus. */
  public WitnessSet(List<VkeyWitness> vkeyWitnesses, List<NativeScriptWitness> nativeScripts) {
    this(vkeyWitnesses, nativeScripts, List.of(), List.of(), List.of(), List.of(), List.of());
  }

  /**
   * Whether this witness set carries any Plutus-script artefact — a Plutus script (V1/V2/V3) or a
   * redeemer. Until phase-2 (M5) is implemented and conformance-green, bean cannot determine the
   * {@code is_valid} outcome of such a transaction, so it must refuse to admit/forge it rather than
   * trust the declared flag (TX-1) — otherwise it would diffuse, and an SPO would forge, blocks the
   * network rejects.
   */
  public boolean hasPlutus() {
    return !plutusV1Scripts.isEmpty()
        || !plutusV2Scripts.isEmpty()
        || !plutusV3Scripts.isEmpty()
        || !redeemers.isEmpty();
  }

  // ---- Sub-types -----------------------------------------------------------

  /** A vkey witness: an Ed25519 public key (32B) and signature (64B). */
  public record VkeyWitness(byte[] vkey, byte[] signature) {
    /**
     * Defensively copies the key/signature bytes; accessors return the internal (read-only) arrays.
     */
    public VkeyWitness {
      vkey = vkey.clone();
      signature = signature.clone();
    }
  }

  /** A native script paired with its (consensus) script hash, for credential matching. */
  public record NativeScriptWitness(byte[] scriptHash, NativeScript script, byte[] rawScript) {
    /**
     * Defensively copies the byte[] components. {@code rawScript} is the original native-script
     * CBOR — the exact bytes {@code scriptHash} is computed over — retained so an indexer can serve
     * the script body verbatim (re-encoding the decoded {@link NativeScript} could fail to match
     * the hash). It is {@code null} when not retained.
     */
    public NativeScriptWitness {
      scriptHash = scriptHash == null ? null : scriptHash.clone();
      rawScript = rawScript == null ? null : rawScript.clone();
    }

    /** Back-compat: a witness without the retained raw script bytes. */
    public NativeScriptWitness(byte[] scriptHash, NativeScript script) {
      this(scriptHash, script, null);
    }

    /** The original native-script CBOR, or {@code null} if not retained. <b>Returns a copy.</b> */
    @Override
    public byte[] rawScript() {
      return rawScript == null ? null : rawScript.clone();
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof NativeScriptWitness w
          && java.util.Arrays.equals(scriptHash, w.scriptHash)
          && java.util.Objects.equals(script, w.script)
          && java.util.Arrays.equals(rawScript, w.rawScript);
    }

    @Override
    public int hashCode() {
      return 31 * (31 * java.util.Arrays.hashCode(scriptHash) + java.util.Objects.hashCode(script))
          + java.util.Arrays.hashCode(rawScript);
    }
  }

  /**
   * A Plutus script (V1, V2, or V3). Carries the raw UPLC program bytes. The script hash (its
   * address credential) is {@code Blake2b-224(languageTag ‖ scriptCbor)}.
   */
  public record PlutusScript(Language language, byte[] cbor) {
    /** Defensively copies the script bytes at construction and exposure. */
    public PlutusScript {
      cbor = cbor.clone();
    }

    @Override
    public byte[] cbor() {
      return cbor.clone();
    }

    public enum Language {
      V1,
      V2,
      V3
    }

    /** Compute the script hash (Blake2b-224 prefixed with the language tag). */
    public byte[] scriptHash() {
      byte tag =
          switch (language) {
            case V1 -> 1;
            case V2 -> 2;
            case V3 -> 3;
          };
      byte[] tagged = new byte[cbor.length + 1];
      tagged[0] = tag;
      System.arraycopy(cbor, 0, tagged, 1, cbor.length);
      return com.zw3rk.bean.crypto.Blake2b.hash224(tagged);
    }
  }

  /**
   * A redeemer: the index of the input/mint/cert/withdrawal this redeems, the execution-unit
   * budget, and its tag (spend/mint/cert/reward).
   *
   * <p>Positional field ordering matches the CDDL redeemer specification: {@code redeemer = [tag,
   * index, datum, redeemerCbor, exUnitsMem, exUnitsSteps]}.
   */
  public record Redeemer(
      Tag tag, int index, byte[] datum, byte[] redeemerCbor, long exUnitsMem, long exUnitsSteps) {

    /** Defensively copies the datum/redeemer bytes; accessors return the internal arrays. */
    public Redeemer {
      datum = datum == null ? null : datum.clone();
      redeemerCbor = redeemerCbor == null ? null : redeemerCbor.clone();
    }

    /**
     * The redeemer tag, in the Conway {@code redeemer_tag} wire order (0 spend, 1 mint, 2 cert, 3
     * reward, 4 voting, 5 proposing) — which is also the V3 {@code PlutusPurpose}/{@code
     * ScriptInfo} constructor order and the {@code RdmrPtr} {@code Ord} used to order the redeemers
     * map.
     */
    public enum Tag {
      SPEND,
      MINT,
      CERT,
      REWARD,
      VOTE,
      PROPOSE
    }
  }
}
