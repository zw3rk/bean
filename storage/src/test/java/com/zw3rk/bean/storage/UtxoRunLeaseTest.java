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
package com.zw3rk.bean.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A run's mapping is released only when it is retired and no reader holds a lease on it, so a
 * retirement never closes the shared arena under a reader (which would leave that reader's thread
 * interrupted — see {@link UtxoRun}). Deterministic: the lease is held by the test itself.
 */
final class UtxoRunLeaseTest {

  private static final byte[] TX = new byte[32];
  private static final byte[] VALUE = {1, 2, 3};

  private static UtxoRun run(Path dir) throws Exception {
    return UtxoRun.build(dir, "run-lease", List.of(UtxoRun.Entry.of(TX, 0, VALUE)).iterator(), 10);
  }

  @Test
  void aRetirementWaitsForTheLastLease(@TempDir Path dir) throws Exception {
    UtxoRun run = run(dir);
    assertTrue(run.tryAcquire());
    assertTrue(run.tryAcquire());
    run.close(); // retire while two readers are inside
    assertFalse(run.mappingClosed(), "closed under a reader");
    assertFalse(run.tryAcquire(), "a retired run grants no new lease");
    assertTrue(run.get(TX, 0) instanceof UtxoLookup.Present, "a leased read still answers");
    run.release();
    assertFalse(run.mappingClosed(), "one reader is still inside");
    assertEquals(1, run.leasedReaders());
    run.release();
    assertTrue(run.mappingClosed(), "the last reader releases the mapping");
    assertEquals(0, run.leasedReaders());
    run.close(); // idempotent
    assertTrue(run.mappingClosed());
  }

  @Test
  void anIdleRetirementReleasesAtOnceAndUnleasedAccessFailsAsBefore(@TempDir Path dir)
      throws Exception {
    UtxoRun run = run(dir);
    assertTrue(run.tryAcquire());
    run.release();
    run.close();
    assertTrue(run.mappingClosed(), "no reader: released at once");
    assertThrows(IllegalStateException.class, () -> run.get(TX, 0));
    assertFalse(run.tryAcquire());
  }
}
