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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** E46 nit: a CSV with another header is moved aside without overwriting an earlier backup. */
final class RatifyShadowCsvTest {

  @Test
  void aForeignHeaderIsMovedToTheFirstFreeBackup(@TempDir Path dir) throws IOException {
    Path csv = dir.resolve("ratify-enact-shadow.csv");
    Files.writeString(csv, "old-header-1\n1,a\n");
    RatifyShadowCsv.upsert(csv, "epoch,x", 5, "5,new");
    assertEquals("old-header-1\n1,a\n", Files.readString(dir.resolve("ratify-enact-shadow.csv.1")));

    // The header changes again: the first backup must survive, the second goes to .2.
    Files.writeString(csv, "old-header-2\n2,b\n");
    RatifyShadowCsv.upsert(csv, "epoch,x", 6, "6,newer");
    assertEquals(
        "old-header-1\n1,a\n",
        Files.readString(dir.resolve("ratify-enact-shadow.csv.1")),
        "an earlier backup is never overwritten");
    assertEquals("old-header-2\n2,b\n", Files.readString(dir.resolve("ratify-enact-shadow.csv.2")));
    assertTrue(Files.readString(csv).startsWith("epoch,x\n"), "a fresh file was started");
  }

  @Test
  void aMatchingHeaderReplacesTheEpochRowAndMakesNoBackup(@TempDir Path dir) throws IOException {
    Path csv = dir.resolve("s.csv");
    RatifyShadowCsv.upsert(csv, "epoch,x", 5, "5,a");
    RatifyShadowCsv.upsert(csv, "epoch,x", 5, "5,b");
    assertEquals("epoch,x\n5,b\n", Files.readString(csv));
    assertTrue(Files.notExists(dir.resolve("s.csv.1")));
  }
}
