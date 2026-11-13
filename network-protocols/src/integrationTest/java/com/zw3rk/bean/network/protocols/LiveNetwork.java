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

package com.zw3rk.bean.network.protocols;

import org.junit.jupiter.api.extension.ConditionEvaluationResult;
import org.junit.jupiter.api.extension.ExecutionCondition;
import org.junit.jupiter.api.extension.ExtensionContext;

/**
 * Opt-in gate for integration tests that dial a LIVE public network (Preview, the Leios testnet,
 * a local devnet, public DNS) and assert on its current state. Such tests depend on a third party's
 * availability and state, so they must never gate a merge: they run only when the JVM property
 * {@code cardano.bean.it.live=true} is set. The Gradle {@code integrationTest} task derives it from
 * the environment variable {@code BEAN_IT_LIVE=1}; {@code make integration-check-live} sets both.
 *
 * <p>Use as {@code @ExtendWith(LiveNetwork.class)} on the test class. Each test is then reported as
 * SKIPPED with the reason below unless live mode is on. The tests' own "skip if unreachable" guard
 * stays as a second line of defence once live mode is on.
 */
public final class LiveNetwork implements ExecutionCondition {

  /** System property that enables live-network integration tests. */
  public static final String PROPERTY = "cardano.bean.it.live";

  /** True when live-network integration tests are enabled for this JVM. */
  public static boolean enabled() {
    return Boolean.getBoolean(PROPERTY);
  }

  @Override
  public ConditionEvaluationResult evaluateExecutionCondition(ExtensionContext context) {
    return enabled()
        ? ConditionEvaluationResult.enabled("live-network tests enabled (" + PROPERTY + "=true)")
        : ConditionEvaluationResult.disabled(
            "live-network test: opt in with BEAN_IT_LIVE=1 or -D" + PROPERTY + "=true");
  }
}
