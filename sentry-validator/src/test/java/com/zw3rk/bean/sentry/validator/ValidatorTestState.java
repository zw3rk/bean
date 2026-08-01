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

import com.zw3rk.bean.storage.RollbackUtxoStore;
import java.nio.file.Path;
import java.util.List;

/** Small neutral-provider fixture used by the sentry-validator tests. */
final class ValidatorTestState {

  private static final RollbackUtxoStore.ChainIdentity CHAIN_IDENTITY =
      new RollbackUtxoStore.ChainIdentity(filled(32, 0x5A));
  private static final RollbackUtxoStore.BootstrapLimits BOOTSTRAP_LIMITS =
      new RollbackUtxoStore.BootstrapLimits(10_000, 128, 8, 64L << 20);

  private ValidatorTestState() {}

  static LiveLedgerState empty(Path root, byte[] protocolParamsCbor) {
    RollbackUtxoStore store =
        RollbackUtxoStore.createOrOpen(
            root,
            settings(
                RollbackUtxoStore.OpenMode.CREATE_NEW,
                RollbackUtxoStore.Origin.INSTANCE,
                LiveLedgerState.SECURITY_PARAM_K));
    return new LiveLedgerState(store, protocolParamsCbor);
  }

  static LiveLedgerState at(
      Path root, byte[] protocolParamsCbor, LedgerStatePoint base, int maximumRollbackBlocks) {
    return seeded(root, protocolParamsCbor, base, maximumRollbackBlocks, List.of());
  }

  static LiveLedgerState seeded(
      Path root,
      byte[] protocolParamsCbor,
      LedgerStatePoint base,
      List<RollbackUtxoStore.CreatedOutput> outputs) {
    return seeded(root, protocolParamsCbor, base, LiveLedgerState.SECURITY_PARAM_K, outputs);
  }

  static LiveLedgerState seeded(
      Path root,
      byte[] protocolParamsCbor,
      LedgerStatePoint base,
      int maximumRollbackBlocks,
      List<RollbackUtxoStore.CreatedOutput> outputs) {
    RollbackUtxoStore.Point point = new RollbackUtxoStore.Point(base.slot(), base.hash());
    RollbackUtxoStore store =
        RollbackUtxoStore.bootstrap(
            root,
            settings(RollbackUtxoStore.OpenMode.CREATE_NEW, point, maximumRollbackBlocks),
            point,
            outputs.size(),
            outputs.iterator());
    return new LiveLedgerState(store, protocolParamsCbor);
  }

  static RollbackUtxoStore.CreatedOutput output(
      byte[] transactionId, long index, byte[] txOutCbor) {
    return new RollbackUtxoStore.CreatedOutput(
        new RollbackUtxoStore.OutputRef(transactionId, index), txOutCbor);
  }

  static RollbackUtxoStore.ChainIdentity chainIdentity() {
    return CHAIN_IDENTITY;
  }

  private static RollbackUtxoStore.Settings settings(
      RollbackUtxoStore.OpenMode mode,
      RollbackUtxoStore.ChainPoint restorePoint,
      int maximumRollbackBlocks) {
    return new RollbackUtxoStore.Settings(
        mode, CHAIN_IDENTITY, restorePoint, maximumRollbackBlocks, 1_000_000, BOOTSTRAP_LIMITS);
  }

  private static byte[] filled(int length, int value) {
    byte[] bytes = new byte[length];
    java.util.Arrays.fill(bytes, (byte) value);
    return bytes;
  }
}
