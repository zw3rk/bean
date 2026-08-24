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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * CLEAN-3: {@link NodeFollower#dumpBadBlock} must honour the directory it is handed (ultimately
 * {@code --db-dir}, via {@link FollowParams#dumpDir()}) rather than always writing into a
 * cwd-relative {@code db/} that may not exist — and {@link FollowParams}'s default must stay
 * byte-identical to the old hardcoded {@code Path.of("db")} for any caller that never calls {@code
 * withDumpDir}.
 */
final class NodeFollowerDumpBadBlockTest {

  private static final BooleanSupplier RUNNING = () -> true;

  @Test
  void dumpsIntoAMissingDirectoryCreatingItFirst(@TempDir Path tmp) throws IOException {
    Path dumpDir = tmp.resolve("nested/not-yet-created");
    assertTrue(Files.notExists(dumpDir), "precondition: the dump dir does not exist yet");

    byte[] raw = {0x01, 0x02, (byte) 0xAB, (byte) 0xCD};
    Point badPoint = Point.at(123_456L, new byte[32]);

    NodeFollower.dumpBadBlock(dumpDir, badPoint, raw);

    Path expected = dumpDir.resolve("bad-block-123456.hex");
    assertTrue(Files.exists(expected), "the dump file was created, and the missing dir with it");
    assertEquals(HexFormat.of().formatHex(raw), Files.readString(expected));
  }

  @Test
  void followParamsDefaultsDumpDirToTheHistoricalCwdRelativeDb(@TempDir Path tmp) {
    try (ChainDb chainDb = new ChainDb(new ImmutableDb(tmp.resolve("immutable")), 2160)) {
      FollowParams p =
          FollowParams.builder("relay.example", 3001, 2L, chainDb, RUNNING, 5_000L).build();

      // Byte-identical to the pre-CLEAN-3 hardcoded Path.of("db", ...) for any caller (e.g. Main)
      // that never wires --db-dir through withDumpDir.
      assertEquals(Path.of("db"), p.dumpDir());
    }
  }
}
