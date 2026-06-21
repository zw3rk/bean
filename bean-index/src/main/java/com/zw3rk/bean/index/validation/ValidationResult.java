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
package com.zw3rk.bean.index.validation;

import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Optional;

/**
 * The outcome of a quarantined dry-run phase-1 validation of one captured transaction against a
 * chain tip (Workstream D; lode/plan/bean-sentry-enrichment-design.md §D). A {@link
 * DryRunValidator} produces one of these per tx; the enrichment pipeline renders it into a {@code
 * sentry.tx_validation_result} row.
 *
 * <p><b>"Rejected" always means <em>at this tip</em>, never "invalid everywhere".</b> A reject is a
 * signal fed to analytics — the same tx may accept once the UTxO catches up (an input it spends
 * gets created) or once a later tip is reached, and may reject again if a competing tx spends its
 * inputs first. A reject is therefore <em>never</em> a gate and <em>never</em> dropped: every
 * result carries the {@code tip} it was judged at so a downstream consumer reads it as "result,
 * relative to T", not "permanent verdict". The {@code tip} + {@code network} are recorded on both
 * arms for exactly this reason.
 *
 * <p>Phase-2 (Plutus) validity is deferred (design §D.3): until it is wired into the validator,
 * phase-2 checks pass, so an {@code Accept} is a phase-1 accept (phase-2-deferred), not a full
 * accept. See {@link DryRunValidator}.
 */
public sealed interface ValidationResult permits ValidationResult.Accept, ValidationResult.Reject {

  /** The real Cardano transaction id this result is about (a defensive copy is returned). */
  byte[] txId();

  /** The chain tip this verdict is relative to (never "invalid everywhere"). */
  LedgerPoint tip();

  /** The network the tip belongs to (e.g. {@code "preview"}). */
  String network();

  /** Whether this tx was accepted (phase-1) at the tip. */
  boolean accepted();

  /** A phase-1 accept of the transaction at the tip (phase-2 deferred — see the interface doc). */
  record Accept(byte[] txId, LedgerPoint tip, String network) implements ValidationResult {
    public Accept {
      txId = txId.clone();
    }

    /**
     * The transaction id; the returned array is a defensive copy, safe for the caller to retain or
     * mutate.
     */
    @Override
    public byte[] txId() {
      return txId.clone();
    }

    @Override
    public boolean accepted() {
      return true;
    }
  }

  /**
   * A phase-1 reject of the transaction at the tip. {@code rejectReason} is the human-readable
   * failure text; {@code structured} carries the modelled Conway {@link ConwayApplyTxErr} when one
   * is available (e.g. {@link ConwayApplyTxErr.BadInputsUtxo} for a missing input), and is empty
   * for a decode failure or a rule without a structured form.
   */
  record Reject(
      byte[] txId,
      LedgerPoint tip,
      String network,
      String rejectReason,
      Optional<ConwayApplyTxErr> structured)
      implements ValidationResult {
    public Reject {
      txId = txId.clone();
      structured = structured == null ? Optional.empty() : structured;
    }

    /**
     * The transaction id; the returned array is a defensive copy, safe for the caller to retain or
     * mutate.
     */
    @Override
    public byte[] txId() {
      return txId.clone();
    }

    @Override
    public boolean accepted() {
      return false;
    }
  }

  /** An {@link Accept} factory. */
  static Accept accept(byte[] txId, LedgerPoint tip, String network) {
    return new Accept(txId, tip, network);
  }

  /** A {@link Reject} factory with a structured Conway error. */
  static Reject reject(
      byte[] txId,
      LedgerPoint tip,
      String network,
      String rejectReason,
      Optional<ConwayApplyTxErr> structured) {
    return new Reject(txId, tip, network, rejectReason, structured);
  }

  /** A {@link Reject} factory without a structured error (e.g. a decode failure). */
  static Reject reject(byte[] txId, LedgerPoint tip, String network, String rejectReason) {
    return new Reject(txId, tip, network, rejectReason, Optional.empty());
  }

  /**
   * Render this result as a single {@code sentry.tx_validation_result} JSONEachRow object (design
   * §D.2). The {@code validatorNodeId} and {@code protocolParamsHash} are threaded in by the caller
   * (the node identity + a hash of the protocol parameters the tip was validated under), and {@code
   * validatedAtEpochSec} is the wall-clock second the validation ran. The {@code validation_mode}
   * is fixed to {@code "dryrun"} — this is the ephemeral, non-propagating path; a {@code
   * "quarantined_mempool"} variant is a future addition. {@code result} is {@code "accept"} /
   * {@code "reject"}; {@code reject_reason} is {@code ""} on an accept.
   */
  default String toJson(
      String validatorNodeId, String protocolParamsHash, long validatedAtEpochSec) {
    HexFormat hex = HexFormat.of();
    StringBuilder b = new StringBuilder(384).append('{');
    field(b, "network", network()).append(',');
    field(b, "tx_id", hex.formatHex(txId())).append(',');
    field(b, "validator_node_id", validatorNodeId).append(',');
    field(b, "tip_hash", hex.formatHex(tip().hash())).append(',');
    b.append("\"tip_slot\":").append(tip().slot()).append(',');
    field(b, "validation_mode", "dryrun").append(',');
    field(b, "protocol_params_hash", protocolParamsHash).append(',');
    field(b, "result", accepted() ? "accept" : "reject").append(',');
    field(b, "reject_reason", this instanceof Reject r ? r.rejectReason() : "").append(',');
    b.append("\"validated_at\":").append(validatedAtEpochSec);
    return b.append('}').toString();
  }

  private static StringBuilder field(StringBuilder b, String key, String value) {
    return b.append('"').append(key).append("\":").append(quote(value));
  }

  /** Minimal JSON string escaping (mirrors the bean-index feed renderers, e.g. PoolDimFeed). */
  private static String quote(String s) {
    StringBuilder b = new StringBuilder(s.length() + 2).append('"');
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      switch (c) {
        case '"' -> b.append("\\\"");
        case '\\' -> b.append("\\\\");
        case '\n' -> b.append("\\n");
        case '\r' -> b.append("\\r");
        case '\t' -> b.append("\\t");
        default -> {
          if (c < 0x20) {
            b.append(String.format("\\u%04x", (int) c));
          } else {
            b.append(c);
          }
        }
      }
    }
    return b.append('"').toString();
  }

  /** Equality over arrays — records' default identity-on-array{@code []} is not what we want. */
  static boolean sameId(ValidationResult a, ValidationResult b) {
    return Arrays.equals(a.txId(), b.txId());
  }
}
