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
package com.zw3rk.bean.consumer;

import com.zw3rk.bean.diagnostics.CheckpointDiagnostics;
import com.zw3rk.bean.diagnostics.EtaDiagnostics;
import com.zw3rk.bean.diagnostics.Phase2Diagnostics;
import com.zw3rk.bean.diagnostics.UtxoDiagnostics;
import java.math.BigInteger;
import java.util.List;
import java.util.OptionalLong;

/** Compile-only proof that every supported diagnostic facade exposes a JDK-shaped signature. */
public final class NodeDiagnosticsConsumer {

  private NodeDiagnosticsConsumer() {}

  public static void compileAgainstSupportedSurface() {
    UtxoDiagnostics health = UtxoDiagnostics.check(OptionalLong.of(1), OptionalLong.of(2), 10);
    CheckpointDiagnostics.ByteDiff difference =
        CheckpointDiagnostics.compare(new byte[] {1}, new byte[] {1});
    EtaDiagnostics.NonceState nonces =
        new EtaDiagnostics.NonceState(
            new byte[0], new byte[0], new byte[0], new byte[0], new byte[0]);
    Phase2Diagnostics.DataArguments arguments =
        new Phase2Diagnostics.DataArguments(List.of(new byte[] {0}));
    String banner =
        EtaDiagnostics.scheduleProbeBanner(
            new byte[0],
            0,
            1,
            BigInteger.ONE,
            BigInteger.TEN,
            BigInteger.ONE,
            BigInteger.valueOf(20));

    if (health.isInvariantViolated()
        || !difference.identical()
        || nonces.epoch().length != 0
        || arguments.values().isEmpty()
        || banner.isEmpty()) {
      throw new AssertionError("unreachable compile fixture guard");
    }
  }
}
