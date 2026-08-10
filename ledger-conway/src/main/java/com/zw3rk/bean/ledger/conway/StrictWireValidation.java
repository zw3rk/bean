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

import static com.zw3rk.bean.ledger.conway.ConwayCbor.bytes;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import java.lang.foreign.MemorySegment;
import java.util.List;
import java.util.Map;

/**
 * The single raw-byte boundary for H-06's source-verified strict Conway checks.
 *
 * <p>The checks remain <b>default off</b>. They may reject live traffic only when the owner-gated
 * {@link #ENFORCE_PROPERTY} is explicitly true or a caller explicitly supplies {@code true}. The
 * checks are the exact implementations exercised by the existing {@code RejectDifferentialHarness}
 * and its settled-history fixtures. This boundary composes them and narrows the harness's
 * era-generic three-or-four-element envelope band to Conway's source-verified exact arity of four.
 *
 * <p>This deliberately excludes script-integrity-hash enforcement. That rule still requires the
 * complete active language-view/cost-model state called out by {@link ScriptIntegrity}; pretending
 * it is covered here would be a fail-open observability claim.
 */
public final class StrictWireValidation {

  /** Explicit owner gate. Absent/false is monitor-compatible legacy behaviour. */
  public static final String ENFORCE_PROPERTY = "cardano.bean.strict-wire.enforce";

  private StrictWireValidation() {}

  /** Resolve the current property value; construction sites decide whether to sample or re-read. */
  public static boolean enforcementConfigured() {
    return Boolean.getBoolean(ENFORCE_PROPERTY);
  }

  /** Enforce the strict checks over one standalone Conway submission when explicitly enabled. */
  public static void enforceStandalone(byte[] txCbor, boolean enforce) {
    if (!enforce) {
      return;
    }
    try {
      inspectStandalone(txCbor);
    } catch (RuntimeException rejected) {
      throw strictReject(rejected);
    }
  }

  /** Enforce the strict checks over one segregated Conway block body when explicitly enabled. */
  public static void enforceBlock(List<byte[]> segments, boolean enforce) {
    if (!enforce) {
      return;
    }
    try {
      inspectBlock(segments);
    } catch (RuntimeException rejected) {
      throw strictReject(rejected);
    }
  }

  /** Inspect one standalone Conway transaction without changing an accept decision. */
  public static void inspectStandalone(byte[] txCbor) {
    StrictTxArityCheck.inspect(txCbor);
    CborReader reader = new CborReader(MemorySegment.ofArray(txCbor));
    long arity = reader.readArrayHeader();
    if (arity != 4) {
      throw new CborException(
          "strict wire validation: Conway transaction envelope arity " + arity + " (expected 4)");
    }
    byte[] body = bytes(reader.readRawItem());
    byte[] witnesses = bytes(reader.readRawItem());
    reader.readBool();
    byte[] auxiliaryData = null;
    if (reader.peekMajorType() == 7) {
      reader.readNull();
    } else {
      auxiliaryData = bytes(reader.readRawItem());
    }
    inspectTransaction(body, witnesses, auxiliaryData);
  }

  /** Inspect one four-segment Conway block body without changing an accept decision. */
  public static void inspectBlock(List<byte[]> segments) {
    StrictBlockVectorCheck.inspect(segments);
    List<byte[]> bodies = ConwayTx.rawItems(segments.get(0));
    List<byte[]> witnesses = ConwayTx.rawItems(segments.get(1));
    Map<Integer, byte[]> auxiliaryData = ConwayTx.decodeAuxiliaryDataSet(segments.get(2));
    for (int i = 0; i < bodies.size(); i++) {
      inspectTransaction(bodies.get(i), witnesses.get(i), auxiliaryData.get(i));
    }
  }

  private static void inspectTransaction(byte[] body, byte[] witnesses, byte[] auxiliaryData) {
    StrictTxOutWireCheck.inspect(body);
    StrictMintQuantityCheck.inspect(body);
    StrictDonationCheck.inspect(body);
    StrictMapDuplicateKeyCheck.inspect(body);
    StrictRefScriptCheck.inspect(body);
    StrictRedeemerTagCheck.inspect(witnesses);
    StrictAuxiliaryDataCheck.inspect(body, auxiliaryData);
  }

  private static CborException strictReject(RuntimeException rejected) {
    if (rejected instanceof CborException cbor
        && cbor.getMessage() != null
        && cbor.getMessage().startsWith("strict wire validation:")) {
      return cbor;
    }
    return new CborException("strict wire validation: " + rejected.getMessage(), rejected);
  }
}
