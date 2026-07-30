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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.backend.AccountingCheckpointStore;
import com.zw3rk.bean.index.ingest.IndexIngestor;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.Point;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Integration boundary for the one-shot, provider-opaque accounting bootstrap decision. */
final class AccountingProviderBootstrapTest {

  private static final long EPOCH_LENGTH = 100L;

  @TempDir Path dir;

  @Test
  void exactProviderCheckpointRestoresWithoutCatchup() throws Exception {
    IngestBlock block0 = block(10, 0x11, 0);
    InMemoryIndex index = index(block0);
    writeCheckpoint(block0);

    AccountingProviderBootstrap.Result result = choose(index);

    assertFalse(result.catchupNeeded());
    assertNull(result.resumeAfter());
    assertEquals(
        new Point(block0.point().slot(), block0.point().hash()),
        result.provider().state().tip().orElseThrow());
    assertTrue(result.source().contains("at index tip"), result.source());
  }

  @Test
  void laggingProviderCheckpointRestoresAndReplaysOnlyTheDelta() throws Exception {
    IngestBlock block0 = block(10, 0x11, 0);
    IngestBlock block1 = block(120, 0x22, 1);
    InMemoryIndex index = index(block0, block1);
    writeCheckpoint(block0);

    AccountingProviderBootstrap.Result result = choose(index);

    assertTrue(result.catchupNeeded());
    assertEquals(block0.point(), result.resumeAfter());
    assertEquals(
        new Point(block0.point().slot(), block0.point().hash()),
        result.provider().state().tip().orElseThrow());
    assertTrue(result.source().contains("behind index tip"), result.source());
  }

  @Test
  void aheadOrCorruptCheckpointReplaysFromGenesis() throws Exception {
    IngestBlock block0 = block(10, 0x11, 0);
    IngestBlock block1 = block(120, 0x22, 1);
    InMemoryIndex index = index(block0);
    writeCheckpoint(block0, block1);

    AccountingProviderBootstrap.Result ahead = choose(index);

    assertTrue(ahead.catchupNeeded());
    assertNull(ahead.resumeAfter());
    assertTrue(ahead.provider().state().frontier().atOrigin());
    assertTrue(ahead.source().contains("AHEAD"), ahead.source());

    Files.write(
        dir.resolve("accounting.cbor"),
        "not a checkpoint".getBytes(StandardCharsets.UTF_8));
    AccountingProviderBootstrap.Result corrupt = choose(index);

    assertTrue(corrupt.catchupNeeded());
    assertNull(corrupt.resumeAfter());
    assertTrue(corrupt.provider().state().frontier().atOrigin());
    assertTrue(corrupt.source().contains("no usable checkpoint"), corrupt.source());
  }

  private AccountingProviderBootstrap.Result choose(InMemoryIndex index) throws Exception {
    return AccountingProviderBootstrap.choose(
        Map.of(),
        "preview",
        index,
        AccountingProviderTestFixture.context(EPOCH_LENGTH),
        Optional.of(dir));
  }

  private void writeCheckpoint(IngestBlock... blocks) throws Exception {
    LedgerAccountingProjection accounting =
        AccountingProviderTestFixture.accounting(EPOCH_LENGTH);
    Arrays.stream(blocks).forEach(accounting::apply);
    IngestBlock tip = blocks[blocks.length - 1];
    AccountingCheckpointStore.write(dir, tip.point(), accounting.checkpoint());
  }

  private static InMemoryIndex index(IngestBlock... blocks) {
    InMemoryIndex index = new InMemoryIndex();
    IndexIngestor ingestor = new IndexIngestor(index);
    List.of(blocks).forEach(ingestor::ingestBackfill);
    ingestor.finishBackfill();
    return index;
  }

  private static IngestBlock block(long slot, int hashByte, long blockNo) {
    byte[] hash = new byte[32];
    Arrays.fill(hash, (byte) hashByte);
    byte[] issuer = new byte[28];
    Arrays.fill(issuer, (byte) 0x44);
    return new IngestBlock(
        new IndexPoint(slot, hash), blockNo, List.of(), 6, 0, issuer);
  }
}
