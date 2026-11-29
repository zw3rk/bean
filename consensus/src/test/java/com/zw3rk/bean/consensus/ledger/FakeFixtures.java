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
package com.zw3rk.bean.consensus.ledger;

import java.util.List;
import java.util.function.Supplier;

/** {@link LiveLedgerContract.Fixture}s over {@link FakeLiveLedger}. */
final class FakeFixtures {

  private FakeFixtures() {}

  static LiveLedgerContract.Fixture of(FakeLiveLedger.Mode mode, int k) {
    FakeLiveLedger ledger = new FakeLiveLedger(mode, k);
    return new LiveLedgerContract.Fixture() {
      @Override
      public LiveLedger ledger() {
        return ledger;
      }

      @Override
      public <T> T underWriterLock(Supplier<T> body) {
        ledger.orderingLock.lock();
        try {
          return body.get();
        } finally {
          ledger.orderingLock.unlock();
        }
      }

      @Override
      public List<Long> componentSlots(LedgerView view) {
        return FakeLiveLedger.componentSlots(view);
      }
    };
  }
}
