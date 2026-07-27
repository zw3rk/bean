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

import com.zw3rk.bean.index.IndexPoint;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;

/**
 * Local outcome of a quarantined transaction validation against an index point.
 *
 * <p>“Rejected” always means <em>at this point</em>, never “invalid everywhere”. Both arms retain
 * the transaction id, local {@link IndexPoint}, and network label. The rejection category and
 * optional standard {@code HardForkApplyTxErr} wire bytes are owned by this package; no private
 * ledger model or exception type crosses the consumer boundary.
 *
 * <p>Every byte array is copied at construction and access.
 */
public sealed interface ValidationResult permits ValidationResult.Accept, ValidationResult.Reject {

  /** Stable local rejection categories projected from the supported ledger facade. */
  enum Rejection {
    MALFORMED_TRANSACTION,
    UNRESOLVED_INPUT,
    PHASE_ONE,
    PHASE_TWO,
    INTERNAL_ERROR
  }

  /**
   * Local structured rejection evidence.
   *
   * @param code stable local category
   * @param hardForkApplyTxErrCbor optional standard LocalTxSubmission error CBOR
   */
  record StructuredFailure(Rejection code, Optional<byte[]> hardForkApplyTxErrCbor) {
    public StructuredFailure {
      Objects.requireNonNull(code, "code");
      hardForkApplyTxErrCbor =
          Objects.requireNonNull(hardForkApplyTxErrCbor, "hardForkApplyTxErrCbor")
              .map(bytes -> Objects.requireNonNull(bytes, "hardForkApplyTxErrCbor value").clone());
    }

    @Override
    public Optional<byte[]> hardForkApplyTxErrCbor() {
      return hardForkApplyTxErrCbor.map(bytes -> bytes.clone());
    }
  }

  /** The real transaction id, or empty bytes when malformed input has no decodable id. */
  byte[] txId();

  /** The local index point this result is relative to. */
  IndexPoint tip();

  /** The network the point belongs to. */
  String network();

  /** Whether the selected dry-run checks accepted the transaction. */
  boolean accepted();

  /** A phase-one accept of the transaction at the point. */
  record Accept(byte[] txId, IndexPoint tip, String network) implements ValidationResult {
    public Accept {
      txId = Objects.requireNonNull(txId, "txId").clone();
      Objects.requireNonNull(tip, "tip");
      Objects.requireNonNull(network, "network");
    }

    @Override
    public byte[] txId() {
      return txId.clone();
    }

    @Override
    public boolean accepted() {
      return true;
    }
  }

  /** A point-relative reject with local category, reason, and optional standard wire evidence. */
  record Reject(
      byte[] txId, IndexPoint tip, String network, String rejectReason, StructuredFailure failure)
      implements ValidationResult {
    public Reject {
      txId = Objects.requireNonNull(txId, "txId").clone();
      Objects.requireNonNull(tip, "tip");
      Objects.requireNonNull(network, "network");
      Objects.requireNonNull(rejectReason, "rejectReason");
      Objects.requireNonNull(failure, "failure");
    }

    @Override
    public byte[] txId() {
      return txId.clone();
    }

    @Override
    public boolean accepted() {
      return false;
    }
  }

  /** Construct a local accept result. */
  static Accept accept(byte[] txId, IndexPoint tip, String network) {
    return new Accept(txId, tip, network);
  }

  /** Construct a local reject result from stable category and optional standard wire evidence. */
  static Reject reject(
      byte[] txId,
      IndexPoint tip,
      String network,
      String rejectReason,
      Rejection rejection,
      Optional<byte[]> hardForkApplyTxErrCbor) {
    return new Reject(
        txId, tip, network, rejectReason, new StructuredFailure(rejection, hardForkApplyTxErrCbor));
  }

  /**
   * Render this result as one {@code sentry.tx_validation_result} JSONEachRow object.
   *
   * <p>The established accept/reject fields and point-relative interpretation are unchanged.
   */
  default String toJson(
      String validatorNodeId, String protocolParamsHash, long validatedAtEpochSec) {
    HexFormat hex = HexFormat.of();
    StringBuilder builder = new StringBuilder(384).append('{');
    field(builder, "network", network()).append(',');
    field(builder, "tx_id", hex.formatHex(txId())).append(',');
    field(builder, "validator_node_id", validatorNodeId).append(',');
    field(builder, "tip_hash", tip().hashHex()).append(',');
    builder.append("\"tip_slot\":").append(tip().slot()).append(',');
    field(builder, "validation_mode", "dryrun").append(',');
    field(builder, "protocol_params_hash", protocolParamsHash).append(',');
    field(builder, "result", accepted() ? "accept" : "reject").append(',');
    field(builder, "reject_reason", this instanceof Reject reject ? reject.rejectReason() : "")
        .append(',');
    builder.append("\"validated_at\":").append(validatedAtEpochSec);
    return builder.append('}').toString();
  }

  private static StringBuilder field(StringBuilder builder, String key, String value) {
    return builder.append('"').append(key).append("\":").append(quote(value));
  }

  /** Minimal JSON string escaping shared with the other bean-index feed renderers. */
  private static String quote(String value) {
    StringBuilder builder = new StringBuilder(value.length() + 2).append('"');
    for (int i = 0; i < value.length(); i++) {
      char character = value.charAt(i);
      switch (character) {
        case '"' -> builder.append("\\\"");
        case '\\' -> builder.append("\\\\");
        case '\n' -> builder.append("\\n");
        case '\r' -> builder.append("\\r");
        case '\t' -> builder.append("\\t");
        default -> {
          if (character < 0x20) {
            builder.append(String.format("\\u%04x", (int) character));
          } else {
            builder.append(character);
          }
        }
      }
    }
    return builder.append('"').toString();
  }

  /** Equality over transaction-id arrays rather than record array identity. */
  static boolean sameId(ValidationResult left, ValidationResult right) {
    return Arrays.equals(left.txId(), right.txId());
  }
}
