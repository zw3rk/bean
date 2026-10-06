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
package com.zw3rk.bean.ledger.dijkstra;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.testkit.cbordataset.EraContext;
import com.zw3rk.bean.testkit.cbordataset.RuleMapping;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;

/**
 * The Dijkstra rules of the CBOR dataset and how each is run against bean (CBD rules 6 and 7): one
 * explicit entry per rule of the corpus, in the dataset's own order, so the workstream that maps
 * the remaining rules (CBD-D) edits only this file.
 *
 * <p><b>Rejection types.</b> bean's Dijkstra decoders signal malformed bytes with {@link
 * IllegalStateException} (a failed grammar check, e.g. {@code DijkstraCredentials.java:63}), {@link
 * IllegalArgumentException} (a value-type invariant, e.g. the 28-byte hash of {@code Credential})
 * and {@link CborException} (the reader). Anything else a decoder throws is a CRASH.
 */
final class DijkstraCborDatasetMappings {

  private DijkstraCborDatasetMappings() {}

  private static final String PENDING = "PENDING CBD-D: not yet mapped by the harness workstream";

  @SuppressWarnings("unchecked")
  private static final Class<? extends Throwable>[] REJECTS =
      new Class[] {
        IllegalStateException.class, IllegalArgumentException.class, CborException.class
      };

  /** One mapping per corpus rule. */
  static List<RuleMapping> rules(EraContext ctx) {
    List<RuleMapping> m = new ArrayList<>();
    m.add(RuleMapping.unmapped("account_balance_interval", PENDING));
    m.add(RuleMapping.unmapped("account_balance_intervals", PENDING));
    m.add(RuleMapping.unmapped("auxiliary_data", PENDING));
    m.add(RuleMapping.unmapped("block", PENDING));
    m.add(RuleMapping.unmapped("block_body", PENDING));
    m.add(RuleMapping.unmapped("certificate", PENDING));
    m.add(RuleMapping.unmapped("certificates", PENDING));
    m.add(RuleMapping.unmapped("cost_models", PENDING));
    m.add(credential());
    m.add(RuleMapping.unmapped("datum_option", PENDING));
    m.add(RuleMapping.unmapped("drep", PENDING));
    m.add(RuleMapping.unmapped("gov_action", PENDING));
    m.add(RuleMapping.unmapped("header", PENDING));
    m.add(RuleMapping.unmapped("header_body", PENDING));
    m.add(RuleMapping.unmapped("native_script", PENDING));
    m.add(RuleMapping.unmapped("plutus_data", PENDING));
    m.add(RuleMapping.unmapped("proposal_procedure", PENDING));
    m.add(RuleMapping.unmapped("proposal_procedures", PENDING));
    m.add(RuleMapping.unmapped("protocol_param_update", PENDING));
    m.add(RuleMapping.unmapped("redeemers", PENDING));
    m.add(RuleMapping.unmapped("relay", PENDING));
    m.add(RuleMapping.unmapped("script", PENDING));
    m.add(RuleMapping.unmapped("sub_transaction_body", PENDING));
    m.add(RuleMapping.unmapped("transaction", PENDING));
    m.add(RuleMapping.unmapped("transaction_body", PENDING));
    m.add(RuleMapping.unmapped("transaction_input", PENDING));
    m.add(RuleMapping.unmapped("transaction_output", PENDING));
    m.add(RuleMapping.unmapped("transaction_witness_set", PENDING));
    m.add(RuleMapping.unmapped("value", PENDING));
    m.add(RuleMapping.unmapped("voting_procedure", PENDING));
    m.add(RuleMapping.unmapped("voting_procedures", PENDING));
    return m;
  }

  /**
   * {@code credential}: DECODE_ONLY, the one decoder the three Dijkstra credential-keyed body
   * fields share. ledger-dijkstra and ledger-conway have no credential encoder; the only ones are
   * node-app's {@code StakingQueryCodec.writeCredential} and {@code
   * PulserFreezeSidecarCodec.writeCred}, which a ledger-dijkstra test cannot reach, and an encoder
   * written inside this mapping would measure test code (CBD rule 6). So the decode verdict is the
   * whole check.
   */
  private static RuleMapping credential() {
    return RuleMapping.decodeOnly(
        "credential",
        "ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/DijkstraCredentials.java:59"
            + " (decode)",
        "neither ledger-dijkstra nor ledger-conway has a credential encoder (the only ones are in"
            + " node-app: StakingQueryCodec.writeCredential, PulserFreezeSidecarCodec.writeCred,"
            + " unreachable from this module)",
        input -> {
          CborReader r = new CborReader(MemorySegment.ofArray(input));
          DijkstraCredentials.decode(r);
          if (r.hasRemaining()) {
            throw new IllegalStateException("bytes after the credential item");
          }
          return null;
        },
        REJECTS);
  }
}
