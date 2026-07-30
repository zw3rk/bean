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

import com.zw3rk.bean.index.backend.AccountingCheckpointStore;
import com.zw3rk.bean.index.backend.ProjectionSnapshot;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Objects;

/**
 * Writes one identity-bound provider checkpoint from the accounting facade.
 *
 * <p>The provider owns completeness, rollback floor, counters, live UTxO state, governance, and
 * every private ledger representation. This adapter therefore has no complete/incomplete mode and
 * never assembles a second checkpoint schema.
 */
final class AccountingCheckpointWriter {

  private AccountingCheckpointWriter() {}

  /**
   * Write the provider's exact current checkpoint at {@code tip}.
   *
   * <p>The explicit tip remains in the store envelope for independent index/checkpoint positioning;
   * the coordinator verifies it against {@link LedgerAccountingProjection#tip()} before calling.
   */
  static ProjectionSnapshot write(
      Path checkpointDir, IndexPoint tip, LedgerAccountingProjection accounting)
      throws IOException {
    Objects.requireNonNull(accounting, "accounting");
    IndexPoint accountingTip =
        accounting
            .tip()
            .orElseThrow(
                () ->
                    new IllegalStateException(
                        "cannot checkpoint an accounting provider at origin"));
    if (!tip.equals(accountingTip)) {
      throw new IllegalStateException(
          "accounting checkpoint tip "
              + tip
              + " does not match provider facade tip "
              + accountingTip);
    }
    return AccountingCheckpointStore.write(checkpointDir, tip, accounting.checkpoint());
  }
}
