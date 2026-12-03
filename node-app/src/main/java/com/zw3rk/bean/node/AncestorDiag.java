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
package com.zw3rk.bean.node;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Default-off diagnostic for a branch the ledger gate cannot judge (wbheld).
 *
 * <p>When the gate returns {@code STATE_UNAVAILABLE} it reports only that the ancestor state "is
 * not retained", naming every store that could be responsible. With {@code
 * -Dcardano.bean.multipeer.ledgerGate.ancestorDiag=true} the failing lookup is named exactly
 * ({@code utxo.handleAt}, {@code accounts.lookupAt}, {@code governance.govStateAt}, {@code
 * certs.certStateAt}, {@code params.protocolParamsForEpoch}, {@code validator.forkForEpoch},
 * {@code params.uncertain}, the slot→epoch schedule, or the wiring that was never installed)
 * together with the retained range of every store at that moment, so a held fork says which
 * history fell short instead of only that one did.
 *
 * <p>Scope: only {@code STATE_UNAVAILABLE} failures are named. A branch the gate holds for
 * another reason — an unjudgeable leg (including a leg refused under parameters that may not
 * be the chain's with no uncertainty recorded), a missing Endorser Block closure ({@code
 * CLOSURE_NOT_HELD}), or blocks past the epoch boundary ({@code BOUNDARY_UNJUDGED}) — logs no
 * line from this carrier.
 *
 * <p>Diagnostic only: collecting it never changes a verdict, a counter, or the verdict detail.
 * The gate logs one {@code ancestorDiag} line per unavailable fork while armed. Unarmed, the
 * carrier is never allocated and no store range is read.
 */
public final class AncestorDiag {

  /** Default off. Only the string {@code true} arms it, via {@link Boolean#getBoolean}. */
  public static final String PROPERTY = "cardano.bean.multipeer.ledgerGate.ancestorDiag";

  public static boolean enabled() {
    return Boolean.getBoolean(PROPERTY);
  }

  /** The first lookup that reported the ancestor state unavailable. Null while judging. */
  private String failedStep;

  /** Retained range per store, in first-failure order. */
  private final Map<String, String> ranges = new LinkedHashMap<>();

  /** Record the failing lookup; only the first one is kept. */
  public void fail(String step) {
    if (failedStep == null) {
      failedStep = step;
    }
  }

  /** Record one store's retained range at the failure moment; first write wins per store. */
  public void range(String store, String retained) {
    ranges.putIfAbsent(store, retained == null ? "unreadable" : retained);
  }

  /** The first failing lookup, or null when nothing failed. */
  public String failedStep() {
    return failedStep;
  }

  /** The retained ranges in first-failure order. */
  public Map<String, String> ranges() {
    return Map.copyOf(ranges);
  }

  /** One log line: the failed lookup and every retained range. */
  public String render() {
    StringBuilder out = new StringBuilder("failed=");
    out.append(failedStep == null ? "none" : failedStep);
    for (Map.Entry<String, String> range : ranges.entrySet()) {
      out.append(' ').append(range.getKey()).append("=<").append(range.getValue()).append('>');
    }
    return out.toString();
  }
}
