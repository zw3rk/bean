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

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.testkit.cbordataset.EraContext;
import com.zw3rk.bean.testkit.cbordataset.RuleMapping;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;

/**
 * The Conway rules of the CBOR dataset and how each is run against bean (CBD rules 6 and 7): one
 * explicit entry per rule of the corpus, in the dataset's own order, so the workstream that maps
 * the remaining rules (CBD-C) edits only this file, one rule per line block.
 *
 * <p><b>Rejection types.</b> bean's Conway decoders signal malformed bytes with {@link
 * IllegalStateException} (a failed grammar check, e.g. {@code ConwayOutputCodec.java:352}), {@link
 * IllegalArgumentException} (a value-type invariant, e.g. {@code Credential.java:31}) and {@link
 * CborException} (the reader). Anything else a decoder throws is a CRASH.
 *
 * <p><b>Whole input.</b> The dataset's sample is one complete CBOR item. Where bean's entry point
 * decodes a larger structure, the sample is embedded in the smallest wrapper that reaches the entry
 * point, and the mapping rejects a sample whose bytes are not exactly the embedded item.
 */
final class ConwayCborDatasetMappings {

  private ConwayCborDatasetMappings() {}

  private static final String PENDING = "PENDING CBD-C: not yet mapped by the harness workstream";

  @SuppressWarnings("unchecked")
  private static final Class<? extends Throwable>[] REJECTS =
      new Class[] {
        IllegalStateException.class, IllegalArgumentException.class, CborException.class
      };

  /** One mapping per corpus rule. */
  static List<RuleMapping> rules(EraContext ctx) {
    int pv = ctx.protocolMajor();
    List<RuleMapping> m = new ArrayList<>();
    m.add(RuleMapping.unmapped("auxiliary_data", PENDING));
    m.add(RuleMapping.unmapped("block", PENDING));
    m.add(RuleMapping.unmapped("certificate", PENDING));
    m.add(RuleMapping.unmapped("cost_models", PENDING));
    m.add(RuleMapping.unmapped("credential", PENDING));
    m.add(RuleMapping.unmapped("datum_option", PENDING));
    m.add(RuleMapping.unmapped("drep", PENDING));
    m.add(RuleMapping.unmapped("gov_action", PENDING));
    m.add(RuleMapping.unmapped("header", PENDING));
    m.add(RuleMapping.unmapped("header_body", PENDING));
    m.add(RuleMapping.unmapped("native_script", PENDING));
    m.add(plutusData(pv));
    m.add(RuleMapping.unmapped("proposal_procedure", PENDING));
    m.add(RuleMapping.unmapped("protocol_param_update", PENDING));
    m.add(RuleMapping.unmapped("redeemer", PENDING));
    m.add(RuleMapping.unmapped("redeemers", PENDING));
    m.add(RuleMapping.unmapped("relay", PENDING));
    m.add(RuleMapping.unmapped("script", PENDING));
    m.add(RuleMapping.unmapped("transaction", PENDING));
    m.add(RuleMapping.unmapped("transaction_body", PENDING));
    m.add(RuleMapping.unmapped("transaction_input", PENDING));
    m.add(RuleMapping.unmapped("transaction_output", PENDING));
    m.add(RuleMapping.unmapped("transaction_witness_set", PENDING));
    m.add(value());
    m.add(RuleMapping.unmapped("voting_procedure", PENDING));
    return m;
  }

  /**
   * {@code plutus_data}: DECODE_ONLY, bytes hashed. bean has no Plutus {@code Data} type on the
   * ledger side: a datum in a witness set is kept as the verbatim bytes of its CBOR item ({@code
   * WitnessSet.plutusDatums}, "raw CBOR Plutus Data"), exactly like the reference's memoized bytes,
   * so there is no encoder and a "re-encoding" would be the input compared with itself. The entry
   * point is the witness-set decoder the wire uses ({@code ConwayTx.decodeWitnessSet}, key 4 {@code
   * [* plutus_data]}); the sample is wrapped as {@code {4: [sample]}}.
   */
  private static RuleMapping plutusData(int protocolMajor) {
    return RuleMapping.decodeOnly(
        "plutus_data",
        "ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayTx.java:1608"
            + " (decodeWitnessSet, case 4 at :1782)",
        "bean keeps a datum as the verbatim bytes of its CBOR item (WitnessSet.plutusDatums), so it"
            + " has no encoder; the exact-bytes comparison of a hashed rule would compare the input"
            + " with itself",
        input -> {
          byte[] wrapped = new byte[input.length + 3];
          wrapped[0] = (byte) 0xa1; // {
          wrapped[1] = 0x04; //   4:
          wrapped[2] = (byte) 0x81; //   [ one element
          System.arraycopy(input, 0, wrapped, 3, input.length);
          WitnessSet ws = ConwayTx.decodeWitnessSet(wrapped, protocolMajor);
          List<byte[]> datums = ws.plutusDatums();
          if (datums.size() != 1 || datums.get(0).length != input.length) {
            throw new IllegalStateException("bytes after the plutus_data item");
          }
          return null;
        },
        REJECTS);
  }

  /**
   * {@code value}: ROUND_TRIP. bean decodes a {@code value} only inside a transaction output, so
   * the sample is embedded as the second element of a legacy array output {@code [h'', value]} and
   * decoded by the TxOut decoder every block output goes through ({@code
   * ConwayOutputCodec.decodeSizedOutput}, Conway-strict). Its re-encoding is {@link
   * MaryValueEncoder}, bean's byte-identical encoder of the reference's {@code EncCBOR MaryValue}.
   */
  private static RuleMapping value() {
    return RuleMapping.roundTrip(
        "value",
        "ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayOutputCodec.java:125"
            + " (decodeSizedOutput; the value arm is decodeValue at :346)",
        input -> {
          byte[] wrapped = new byte[input.length + 2];
          wrapped[0] = (byte) 0x82; // [
          wrapped[1] = 0x40; //   h'' (the address, not examined here)
          System.arraycopy(input, 0, wrapped, 2, input.length);
          CborReader outer = new CborReader(MemorySegment.ofArray(wrapped));
          Transaction.Output out = ConwayOutputCodec.decodeSizedOutput(outer, false);
          if (outer.hasRemaining()) {
            throw new IllegalStateException("bytes after the value item");
          }
          return MaryValueEncoder.encode(out.value());
        },
        REJECTS);
  }
}
