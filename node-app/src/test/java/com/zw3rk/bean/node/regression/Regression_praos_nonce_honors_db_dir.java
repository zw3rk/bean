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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * Regression: the Praos nonce checkpoint escaped {@code --db-dir}. The follow path derived it as
 * {@code Path.of("db", network).resolve("praos-nonce")} (FullNodeMain), while EVERYTHING else an
 * instance owns flows from {@code dbDir} (FullNodeMain:339 — "the per-node state directory under
 * which EVERYTHING this instance owns flows"). So the nonce checkpoint was the ONE piece of state
 * {@code --db-dir} failed to isolate: two co-located instances on the SAME {@code --network} but
 * different {@code --db-dir} both wrote {@code db/<network>/praos-nonce}, silently corrupting each
 * other's η resume. {@link PraosNonceCheckpoint#defaultPath(Path)} restores the contract.
 */
final class Regression_praos_nonce_honors_db_dir {

  @Test
  void checkpointLivesUnderTheGivenDbDir() {
    assertEquals(
        Path.of("db", "leios", "praos-nonce"),
        PraosNonceCheckpoint.defaultPath(Path.of("db", "leios")));
    assertEquals(
        Path.of("/srv/bean/leios/praos-nonce"),
        PraosNonceCheckpoint.defaultPath(Path.of("/srv/bean/leios")));
  }

  @Test
  void coLocatedInstancesGetDistinctCheckpoints() {
    // Two producers on the same --network but different --db-dir must NOT collide on the checkpoint.
    Path a = PraosNonceCheckpoint.defaultPath(Path.of("db", "leios-a"));
    Path b = PraosNonceCheckpoint.defaultPath(Path.of("db", "leios-b"));
    assertNotEquals(a, b, "distinct --db-dir ⇒ distinct praos-nonce checkpoint (no collision)");
  }
}
