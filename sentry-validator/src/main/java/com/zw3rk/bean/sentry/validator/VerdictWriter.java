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
package com.zw3rk.bean.sentry.validator;

import com.zw3rk.bean.sentry.validator.DryRunValidator.Verdict;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Writes dry-run {@link Verdict}s as {@code tx_validation_result.jsonl} (ADR-0025, #88) — one JSON
 * object per line whose keys match the {@code sentry.tx_validation_result} columns exactly, so the
 * ClickHouse loader ingests it via {@code FORMAT JSONEachRow} (config/sentry-clickhouse/load.sh).
 *
 * <p>The two columns the validator does not compute are filled here: the constant {@code
 * validation_mode='dryrun'} and the configured {@code validator_node_id} (which co-located node
 * produced the label). Rows are appended immediately (crash-safe); {@code reject_reason} is the
 * only free-text field, so it is JSON-escaped. The table is a {@code
 * ReplacingMergeTree(validated_at)} keyed by {@code (network, tx_id, tip_hash)}, so re-appending
 * the same verdict on a restart dedupes.
 *
 * <p>{@code dryrun} means the provider-owned {@code PHASE_ONE_AND_SCRIPTS} path: modelled Conway
 * phase one plus modelled Plutus script evaluation. The exact {@code reject_class} domain is {@code
 * ''}, {@code unresolved_input}, {@code genuine}, {@code malformed_transaction}, and {@code
 * internal_error}. Only {@code genuine} is page-worthy; malformed and internal failures are never
 * promoted to genuine.
 */
public final class VerdictWriter implements VerdictSink {

  private final Path file;
  private final String validatorNodeId;

  public VerdictWriter(Path file, String validatorNodeId) {
    this.file = file;
    this.validatorNodeId = validatorNodeId;
    Path parent = file.getParent();
    if (parent != null) {
      try {
        Files.createDirectories(parent);
      } catch (IOException e) {
        throw new UncheckedIOException("creating verdict out dir " + parent, e);
      }
    }
  }

  /** Append one verdict row. */
  public void write(Verdict v) {
    String line = toJson(v, validatorNodeId) + "\n";
    try {
      Files.writeString(
          file, line, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    } catch (IOException e) {
      throw new UncheckedIOException("appending verdict to " + file, e);
    }
  }

  /**
   * The {@code sentry.tx_validation_result} JSONEachRow form of a verdict. Package-visible for
   * tests.
   */
  static String toJson(Verdict v, String validatorNodeId) {
    StringBuilder b = new StringBuilder(256);
    b.append('{');
    field(b, "network", v.network()).append(',');
    field(b, "tx_id", v.txId()).append(',');
    field(b, "validator_node_id", validatorNodeId).append(',');
    field(b, "tip_hash", v.tipHash()).append(',');
    b.append("\"tip_slot\":").append(v.tipSlot()).append(',');
    field(b, "validation_mode", "dryrun").append(',');
    field(b, "protocol_params_hash", v.protocolParamsHash()).append(',');
    field(b, "result", v.result() == DryRunValidator.Result.ACCEPT ? "accept" : "reject")
        .append(',');
    field(b, "reject_reason", v.rejectReason()).append(',');
    b.append("\"settled\":")
        .append(v.settled() ? 1 : 0)
        .append(','); // 1 = reorg-proof; 0 = volatile
    // Stable provider mapping: '' | unresolved_input | genuine | malformed_transaction |
    // internal_error. Only genuine is page-worthy; malformed/internal failures are never genuine.
    field(b, "reject_class", v.rejectClass());
    return b.append('}').toString();
  }

  /** Append {@code "key":"escaped-value"} (no trailing comma). */
  private static StringBuilder field(StringBuilder b, String key, String value) {
    return b.append('"').append(key).append("\":\"").append(escape(value)).append('"');
  }

  /**
   * Minimal JSON string escaping for the free-text {@code reject_reason} (and all string fields).
   */
  private static String escape(String s) {
    if (s == null) {
      return "";
    }
    StringBuilder out = new StringBuilder(s.length() + 8);
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      switch (c) {
        case '"' -> out.append("\\\"");
        case '\\' -> out.append("\\\\");
        case '\n' -> out.append("\\n");
        case '\r' -> out.append("\\r");
        case '\t' -> out.append("\\t");
        default -> {
          if (c < 0x20) {
            out.append(String.format("\\u%04x", (int) c));
          } else {
            out.append(c);
          }
        }
      }
    }
    return out.toString();
  }
}
