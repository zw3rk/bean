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
package com.zw3rk.bean.node.leios;

import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.SettledStore;
import com.zw3rk.bean.storage.UtxoLookup;
import com.zw3rk.bean.storage.UtxoRun;

/**
 * An opaque, empty ledger handle for test doubles of {@link LeiosVoteClosureCheck} that never read
 * it. ENFORCE needs the exact announcer handle to run a check at all, so a double that stands in
 * for the real check must still offer one.
 */
final class LeiosTestLedgers {
  private LeiosTestLedgers() {}

  /** One shared marker handle. */
  static final LedgerHandle MARKER =
      LedgerHandle.base(
          new SettledStore() {
            @Override
            public UtxoLookup lookup(byte[] txId, long ix) {
              return UtxoLookup.ABSENT;
            }

            @Override
            public void put(byte[] txId, long ix, byte[] value, long slot) {}

            @Override
            public void delete(byte[] txId, long ix, long slot) {}

            @Override
            public UtxoRun flush(long slot) {
              return null;
            }

            @Override
            public long highestFlushedSlot() {
              return 0;
            }
          });
}
