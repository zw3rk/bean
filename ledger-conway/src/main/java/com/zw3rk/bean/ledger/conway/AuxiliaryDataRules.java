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
import java.util.Arrays;
import java.util.HashSet;
import java.util.OptionalLong;
import java.util.Set;

/**
 * Stateless auxiliary-data validation core, extracted from {@link LedgerValidator}: the
 * hash-binding rule plus the version-gated metadata, auxiliary-map key and duplicate-label rules.
 * The readable-body guard ({@code isKeyedMap}) stays with {@link LedgerValidator}.
 */
final class AuxiliaryDataRules {
  private AuxiliaryDataRules() {}

  /**
   * Enforce the auxiliary-data rules on a transaction whose body is known to be a readable keyed
   * map: the {@code auxiliary_data_hash} binding, the metadatum size bound (protocol major &gt; 2),
   * the {@code #6.259} auxiliary-map key allowlist (each Plutus script key {@code 2..5} only from
   * the protocol major that introduced its language; a repeated key refused from protocol major
   * 12), and the duplicate metadata-label refusal (from {@link
   * MetadataLabels#DISTINCT_FROM_MAJOR}).
   */
  static void requireAuxiliaryData(byte[] bodyBytes, byte[] rawAuxiliaryData, int protocolMajor) {
    byte[] declared = ConwayTx.auxDataHash(bodyBytes);
    if (rawAuxiliaryData == null) {
      if (declared != null) {
        throw new ValidationException(
            "auxiliary_data_hash present but the tx carries no auxiliary data",
            new ConwayApplyTxErr.MissingMetadata(declared));
      }
      return;
    }
    byte[] computed = Blake2b.hash256(rawAuxiliaryData);
    if (declared == null) {
      throw new ValidationException(
          "auxiliary data present but the tx body declares no auxiliary_data_hash",
          new ConwayApplyTxErr.MissingMetadataHash(computed));
    }
    if (!Arrays.equals(computed, declared)) {
      throw new ValidationException(
          "auxiliary_data_hash does not match the auxiliary data",
          new ConwayApplyTxErr.ConflictingMetadataHash(declared, computed));
    }
    if (protocolMajor > 2) {
      try {
        ConwayTx.requireValidMetadata(rawAuxiliaryData);
      } catch (RuntimeException badMetadata) {
        throw new ValidationException(badMetadata.getMessage());
      }
      // CBOR6-2 (batch-2 half): the #6.259 auxiliary-data keys the ledger decodes. See
      // requireAuxiliaryDataKeys.
      requireAuxiliaryDataKeys(rawAuxiliaryData, protocolMajor);
    }
    if (protocolMajor >= MetadataLabels.DISTINCT_FROM_MAJOR) {
      // E8: from decoder version 9 the metadata map fails on a repeated label (decodeMap,
      // Decoding/Decoder.hs:800-819 at a8202cd7f3); before it the last value was kept.
      OptionalLong repeated = MetadataLabels.firstRepeated(rawAuxiliaryData);
      if (repeated.isPresent()) {
        throw new ValidationException(
            "duplicate metadata label "
                + Long.toUnsignedString(repeated.getAsLong())
                + ": the metadata map takes no repeated label from protocol major "
                + MetadataLabels.DISTINCT_FROM_MAJOR);
      }
    }
  }

  /**
   * CBOR6-2 (batch-2 half; batch 1 owns {@link ConwayTx#requireValidMetadata}): the {@code #6.259}
   * auxiliary-data map takes only the keys the ledger decodes — {@code 0} (transaction metadata),
   * {@code 1} (native scripts) and {@code 2} to {@code 5} (Plutus V1 to V4 scripts). Each Plutus
   * script key {@code 2..5} is admitted only from the protocol major that introduced its language
   * ({@link #minMajorForAuxScriptKey}), and a repeated key is refused at every version (upstream
   * {@code Alonzo/TxAuxData.hs}: both of its map engines refuse one, HC7). Any other key is refused
   * at every version: the ledger has no decoder for it, so accepting it would admit auxiliary data
   * the network drops at decode.
   *
   * @param protocolMajor the tip's protocol major; at {@code <= 2} only the tag/map shape is judged
   *     (the key gates need a post-Shelley era)
   */
  static void requireAuxiliaryDataKeys(byte[] rawAuxiliaryData, int protocolMajor) {
    CborReader reader = new CborReader(MemorySegment.ofArray(rawAuxiliaryData));
    if (reader.peekMajorType() != 6) {
      return;
    }
    if (reader.readTag() != 259) {
      return;
    }
    if (reader.peekMajorType() != 5) {
      // Not a map: requireValidMetadata already refused it above; nothing more to judge here.
      return;
    }
    long n = reader.readMapHeader();
    boolean indefinite = n < 0;
    Set<Long> seenKeys = new HashSet<>();
    for (long i = 0; indefinite ? !reader.tryReadBreak() : i < n; i++) {
      long key = reader.readInt();
      if (key < 0 || key > 5) {
        throw new ValidationException("unknown auxiliary_data map key " + key);
      }
      if (key >= 2
          && key <= 5
          && protocolMajor > 2
          && protocolMajor < minMajorForAuxScriptKey(key)) {
        throw new ValidationException(auxScriptKeyMessage(key));
      }
      // HC7: a repeated key fails at every version (Coders.hs:565-571 below 12,
      // Decoder.hs:1267-1276
      // from 12): the version picks upstream's engine, not its strictness.
      if (!seenKeys.add(key)) {
        throw new ValidationException("duplicate auxiliary_data map key " + key);
      }
      reader.skipValue();
    }
  }

  /**
   * The first protocol major whose decoder reads the Plutus script auxiliary-data key {@code key}
   * ({@code 2..5} are Plutus V1 to V4): V1 arrives with Alonzo (5), V2 with Babbage (7), V3 with
   * Conway (9) and V4 with Dijkstra (12) — the same floor the CBOR grammar's {@code
   * guardPlutusAuxKey} enforces. {@code 0} for any other key (no gate).
   */
  static int minMajorForAuxScriptKey(long key) {
    return switch ((int) key) {
      case 2 -> 5;
      case 3 -> 7;
      case 4 -> 9;
      case 5 -> 12;
      default -> 0;
    };
  }

  /**
   * The refusal for a Plutus script auxiliary-data key below {@link #minMajorForAuxScriptKey}: for
   * key {@code 5} this is byte-identical to the historical message.
   */
  static String auxScriptKeyMessage(long key) {
    return "auxiliary_data key "
        + key
        + " (plutus_v"
        + (key - 1)
        + "_scripts) is not supported before protocol major "
        + minMajorForAuxScriptKey(key);
  }
}
