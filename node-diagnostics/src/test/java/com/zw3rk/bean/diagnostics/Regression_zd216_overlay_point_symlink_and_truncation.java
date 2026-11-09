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
package com.zw3rk.bean.diagnostics;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.diagnostics.UtxoDiagnostics.Verdict;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ZD216: the persisted overlay point is read with {@code NOFOLLOW_LINKS}, and a point file that
 * parses to a slot but is truncated (no hash) or has trailing bytes is corrupt, not valid.
 */
final class Regression_zd216_overlay_point_symlink_and_truncation {

  private static final String POINT = "utxo-overlay-lsm-point";

  private static byte[] point(long slot, boolean withHash, boolean trailing) {
    CborWriter w = new CborWriter().writeArrayHeader(2).writeUInt(1).writeArrayHeader(2);
    w.writeUInt(slot);
    if (withHash) {
      w.writeBytes(new byte[32]);
    }
    byte[] out = w.toByteArray();
    if (trailing) {
      byte[] more = java.util.Arrays.copyOf(out, out.length + 1);
      more[out.length] = 0x00;
      return more;
    }
    return out;
  }

  /** (-) A symlinked point file is refused, not followed. */
  @Test
  void aSymlinkedPointFileIsUnreadable(@TempDir Path dbDir) throws Exception {
    Path target = Files.write(dbDir.resolve("elsewhere"), point(12_345L, true, false));
    Files.createSymbolicLink(dbDir.resolve(POINT), target);
    assertEquals(Verdict.UNREADABLE, UtxoDiagnostics.inspect(dbDir).verdict());
  }

  /** (-) A truncated point (slot but no hash) is corrupt, not a valid slot. */
  @Test
  void aTruncatedPointIsUnreadable(@TempDir Path dbDir) throws Exception {
    Files.write(dbDir.resolve(POINT), point(12_345L, false, false));
    assertEquals(Verdict.UNREADABLE, UtxoDiagnostics.inspect(dbDir).verdict());
  }

  /** (-) Trailing bytes after the point are corrupt. */
  @Test
  void aPointWithTrailingBytesIsUnreadable(@TempDir Path dbDir) throws Exception {
    Files.write(dbDir.resolve(POINT), point(12_345L, true, true));
    assertEquals(Verdict.UNREADABLE, UtxoDiagnostics.inspect(dbDir).verdict());
  }

  /** (+) A complete point file is still read. */
  @Test
  void aCompletePointStillReads(@TempDir Path dbDir) throws Exception {
    Files.write(dbDir.resolve(POINT), point(12_345L, true, false));
    UtxoDiagnostics inspected = UtxoDiagnostics.inspect(dbDir);
    assertEquals(Verdict.OK, inspected.verdict());
    assertEquals(12_345L, inspected.overlaySlot().getAsLong());
  }
}
