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
package com.zw3rk.bean.index;

import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection;
import java.util.Objects;
import java.util.Optional;

/**
 * The bean-index era selector for owner-neutral certificate state events.
 *
 * <p>The ledger provider intentionally accepts a wire-format selector instead of the node's
 * internal era types. This facade maps the header protocol version captured by {@link IngestBlock}
 * to that selector once for every downstream certificate consumer. Byron blocks carry synthetic
 * empty transaction-body bytes in the ingest model and therefore have no projection.
 */
public final class LedgerStateEvents {

  private LedgerStateEvents() {}

  /**
   * Project the transaction at {@code transactionIndex} from its exact body bytes.
   *
   * <p>An empty result means the block is Byron. A present result may contain no events when the
   * transaction is phase-2-invalid. Callers that historically skipped invalid transaction bytes
   * before validation should retain that check before calling this method.
   */
  public static Optional<LedgerStateEventProjection.Events> project(
      IngestBlock block, int transactionIndex) {
    Objects.requireNonNull(block, "block");
    if (block.hasProtoVersion() && block.protoMajor() == 0) {
      return Optional.empty();
    }
    var transaction = block.transactions().get(transactionIndex);
    return Optional.of(
        LedgerStateEventProjection.fromBody(
            transaction.transaction().components().bodyCbor(),
            transaction.transaction().phase2Valid(),
            bodyFormat(block)));
  }

  static LedgerStateEventProjection.BodyFormat bodyFormat(IngestBlock block) {
    return block.hasProtoVersion() && block.protoMajor() >= 2 && block.protoMajor() <= 8
        ? LedgerStateEventProjection.BodyFormat.PRE_CONWAY
        : LedgerStateEventProjection.BodyFormat.CONWAY;
  }
}
