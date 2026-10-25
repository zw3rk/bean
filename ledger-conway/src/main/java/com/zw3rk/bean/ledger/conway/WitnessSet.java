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
import com.zw3rk.bean.crypto.Sha3;
import java.io.ByteArrayOutputStream;
import java.util.List;

/**
 * A Conway transaction witness set, covering all witness types per the CDDL:
 *
 * <pre>
 *   transaction_witness_set =
 *     { 0: [* vkeywitness]
 *     , 1: [* native_script]
 *     , 2: [* bootstrap_witness]
 *     , 3: [* plutus_v1_script]
 *     , 4: [* plutus_data]
 *     , 5: redeemers
 *     , 6: [* plutus_v2_script]
 *     , 7: [* plutus_v3_script]
 *     , ... }
 * </pre>
 */
public record WitnessSet(
    List<VkeyWitness> vkeyWitnesses,
    List<BootstrapWitness> bootstrapWitnesses,
    boolean bootstrapWitnessesPresent,
    List<NativeScriptWitness> nativeScripts,
    List<PlutusScript> plutusV1Scripts,
    List<PlutusScript> plutusV2Scripts,
    List<PlutusScript> plutusV3Scripts,
    List<byte[]> plutusDatums, // raw CBOR Plutus Data; elements are read-only decoder references
    List<Redeemer> redeemers) {

  /** Preserve key-2 presence and keep its newly retained decoded list immutable. */
  public WitnessSet {
    bootstrapWitnesses = List.copyOf(bootstrapWitnesses);
  }

  /** Convenience: a witness set with only vkey witnesses. */
  public WitnessSet(List<VkeyWitness> vkeyWitnesses) {
    this(
        vkeyWitnesses,
        List.of(),
        false,
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of());
  }

  /** Convenience: vkey + native scripts, no Plutus. */
  public WitnessSet(List<VkeyWitness> vkeyWitnesses, List<NativeScriptWitness> nativeScripts) {
    this(
        vkeyWitnesses,
        List.of(),
        false,
        nativeScripts,
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of());
  }

  /** Back-compatible full construction without bootstrap witnesses. */
  public WitnessSet(
      List<VkeyWitness> vkeyWitnesses,
      List<NativeScriptWitness> nativeScripts,
      List<PlutusScript> plutusV1Scripts,
      List<PlutusScript> plutusV2Scripts,
      List<PlutusScript> plutusV3Scripts,
      List<byte[]> plutusDatums,
      List<Redeemer> redeemers) {
    this(
        vkeyWitnesses,
        List.of(),
        nativeScripts,
        plutusV1Scripts,
        plutusV2Scripts,
        plutusV3Scripts,
        plutusDatums,
        redeemers);
  }

  /** Full construction with bootstrap witnesses; a non-empty list represents a present key 2. */
  public WitnessSet(
      List<VkeyWitness> vkeyWitnesses,
      List<BootstrapWitness> bootstrapWitnesses,
      List<NativeScriptWitness> nativeScripts,
      List<PlutusScript> plutusV1Scripts,
      List<PlutusScript> plutusV2Scripts,
      List<PlutusScript> plutusV3Scripts,
      List<byte[]> plutusDatums,
      List<Redeemer> redeemers) {
    this(
        vkeyWitnesses,
        bootstrapWitnesses,
        !bootstrapWitnesses.isEmpty(),
        nativeScripts,
        plutusV1Scripts,
        plutusV2Scripts,
        plutusV3Scripts,
        plutusDatums,
        redeemers);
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

  /**
   * A witness-set key-2 item. The decoder yields only {@link Valid}: an item that is not the
   * four-field bootstrap witness record fails the witness set ({@code ConwayTx}, X16). {@link
   * Malformed} is built only by hand, and the witness rules still judge it.
   */
  public sealed interface BootstrapWitness
      permits BootstrapWitness.Valid, BootstrapWitness.Malformed {

    /**
     * A typed Shelley bootstrap witness: {@code [vkey32, signature64, chainCode, attributes]}.
     *
     * <p>The address root and signature domain follow cardano-ledger revision {@code
     * 9edd1c664054803348e5f9edfa13529e4e844284}, {@code
     * libs/cardano-ledger-core/src/Cardano/Ledger/Keys/Bootstrap.hs}. They compose the repository's
     * existing Ed25519, SHA3-256, and Blake2b-224 primitives; no cryptographic primitive is
     * implemented here.
     */
    record Valid(byte[] vkey, byte[] signature, byte[] chainCode, byte[] attributesCbor)
        implements BootstrapWitness {

      public Valid {
        vkey = vkey.clone();
        signature = signature.clone();
        chainCode = chainCode.clone();
        attributesCbor = attributesCbor.clone();
      }

      @Override
      public byte[] vkey() {
        return vkey.clone();
      }

      @Override
      public byte[] signature() {
        return signature.clone();
      }

      @Override
      public byte[] chainCode() {
        return chainCode.clone();
      }

      @Override
      public byte[] attributesCbor() {
        return attributesCbor.clone();
      }

      /** Verify Ed25519 over the exact 32-byte transaction-body hash. */
      public boolean verifySignature(byte[] transactionBodyHash) {
        return transactionBodyHash != null
            && transactionBodyHash.length == 32
            && Ed25519.verify(vkey, transactionBodyHash, signature);
      }

      /**
       * Rebuild the Byron address root bound by this witness's vkey, chain code, and attributes.
       */
      public byte[] addressRoot() {
        // CBOR [ATVerKey(0), VerKeyASD([0, XPub(vkey || chainCode)]), attributes].
        // Pre-PV12 hashes the exact decoded chain-code bytes; PV>=12 constrains them to 32 bytes.
        byte[] prefix = {(byte) 0x83, 0x00, (byte) 0x82, 0x00, 0x58, 0x40};
        ByteArrayOutputStream preimage = new ByteArrayOutputStream();
        preimage.writeBytes(prefix);
        preimage.writeBytes(vkey);
        preimage.writeBytes(chainCode);
        preimage.writeBytes(attributesCbor);
        return Blake2b.hash224(Sha3.hash256(preimage.toByteArray()));
      }
    }

    /** A key-2 item that cannot be decoded as the four-field bootstrap witness record. */
    record Malformed(byte[] raw, String reason) implements BootstrapWitness {
      public Malformed {
        raw = raw.clone();
      }

      @Override
      public byte[] raw() {
        return raw.clone();
      }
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
   * A Plutus script (V1 to V4). Carries the raw UPLC program bytes. The script hash (its address
   * credential) is {@code Blake2b-224(languageTag ‖ scriptCbor)}.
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

    /**
     * The script bytes <b>without</b> the defensive copy — for read-only consumers (flat-script
     * decoding) that never retain or mutate the array. The record stays immutable: callers must
     * treat the result as read-only.
     */
    byte[] cborReadOnly() {
      return cbor;
    }

    /**
     * The ledger language, in cardano-ledger's {@code Language} order: the {@code ordinal} is the
     * wire value ({@code PlutusV1 = 0} to {@code PlutusV4 = 3}, a derived {@code Enum}), so V1 to
     * V3 keep ordinals 0 to 2 (cardano-ledger {@code 505fa722}, {@code
     * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Language.hs:273-279}; the pin {@code
     * a8202cd7f3} {@code :273-279}; the relays' {@code cardano-ledger-conway-1.22.1.0} {@code
     * :225-231}).
     */
    public enum Language {
      V1,
      V2,
      V3,

      /**
       * PlutusV4: script tag 4 and hash prefix {@code 0x04} ({@code plutusLanguageTag _ = 0x04},
       * {@code Language.hs:586} at {@code 505fa722} and the pin, {@code :541} at the relays),
       * decodable from protocol version 12 ({@code guardPlutus}, {@code :643-651}), cost-model
       * language 3 ({@link CostModels#PLUTUS_V4}). The ledger runs it through PlutusV3's
       * deserialiser, evaluator and parameter names ({@code :582-601}); only its script context
       * differs. In bean a Dijkstra ledger language of rc-2026w41.
       */
      V4
    }

    /** Compute the script hash (Blake2b-224 prefixed with the language tag). */
    public byte[] scriptHash() {
      byte tag =
          switch (language) {
            case V1 -> 1;
            case V2 -> 2;
            case V3 -> 3;
            case V4 -> 4;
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
     * map — then the Dijkstra guarding tag 6 ({@link #GUARD}).
     */
    public enum Tag {
      SPEND,
      MINT,
      CERT,
      REWARD,
      VOTE,
      PROPOSE,

      /**
       * Dijkstra {@code redeemer_tag} 6, the guarding purpose: its index is the position of a
       * script-hash credential in the body's {@code guards} ({@code DijkstraGuarding}, the seventh
       * {@code DijkstraPlutusPurpose} constructor, cardano-ledger {@code 505fa722} {@code
       * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Scripts.hs:122-129, 173-182}; the pin {@code
       * a8202cd7f3} {@code :125, :177}). Only the Dijkstra decode of {@link LeiosPrototype#W42}
       * yields it ({@link ConwayTx#decodeWitnessSet(byte[], int, LeiosPrototype)}); a Conway
       * transaction never carries it.
       */
      GUARD
    }
  }
}
