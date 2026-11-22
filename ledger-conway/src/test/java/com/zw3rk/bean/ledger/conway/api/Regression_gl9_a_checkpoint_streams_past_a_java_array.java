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
package com.zw3rk.bean.ledger.conway.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * GL9: a mainnet fold from genesis outgrew {@link LedgerAccountingProvider#checkpoint()}: its
 * payload is one byte array, and at epoch 320 (5.6 M live outputs, 1.2 M credentials) the writer
 * asked for more than a Java array holds ({@code OutOfMemoryError: Requested array size exceeds VM
 * limit}, full1 run 2026-11-22 12:16Z; the e310 checkpoint was already 1,067,594,528 bytes). {@link
 * LedgerAccountingProvider#checkpointTo} writes the same bytes section by section and {@link
 * LedgerAccountingProvider#restore(LedgerAccountingProvider.ChainIdentity, Path)} maps the file.
 *
 * <p>A 2 GiB state is not built here; the tests pin that the streamed file is byte-for-byte the
 * array checkpoint, that it restores to the same state, and that the byte-string head the stream
 * writes for its payload is the canonical one for every length class, including the 9-byte head of
 * a payload of 2^32 bytes or more.
 */
final class Regression_gl9_a_checkpoint_streams_past_a_java_array {

  private static final long EPOCH_SLOTS = 86_400L;

  @TempDir Path dir;

  private static LedgerAccountingProvider.ChainIdentity identity;

  private static LedgerAccountingProvider folded() {
    LedgerAccountingProvider.GenesisInputs inputs =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(
            new LedgerAccountingProvider.EpochSchedule(0L, 0L, EPOCH_SLOTS, EPOCH_SLOTS));
    identity = LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, inputs);
    LedgerAccountingProvider provider =
        LedgerAccountingProvider.fromGenesis(
            identity, LedgerAccountingGenesisSeedCodecTest.providerConfiguration(8), inputs);
    LedgerAccountingProvider.Point tip = null;
    long[] slots = {10L, 20L, EPOCH_SLOTS + 5L};
    for (int i = 0; i < slots.length; i++) {
      byte[] hash = new byte[32];
      Arrays.fill(hash, (byte) (0x30 + i));
      LedgerAccountingProvider.Block block =
          new LedgerAccountingProvider.Block(
              identity,
              i,
              Optional.ofNullable(tip),
              new LedgerAccountingProvider.Point(slots[i], hash),
              slots[i] / EPOCH_SLOTS,
              2,
              0,
              null,
              List.of());
      provider.apply(block);
      tip = block.point();
    }
    return provider;
  }

  // ---- fails before the fix ------------------------------------------------------------------

  /** The streamed file is the array checkpoint, byte for byte. */
  @Test
  void theStreamedCheckpointIsTheArrayCheckpoint() throws Exception {
    LedgerAccountingProvider provider = folded();
    Path file = dir.resolve("a.ckpt");
    provider.checkpointTo(file);
    assertArrayEquals(provider.checkpoint(), Files.readAllBytes(file));
  }

  /** A mapped restore is the restored state of the bytes, and checkpoints to the same bytes. */
  @Test
  void aMappedRestoreIsTheSameState() throws Exception {
    LedgerAccountingProvider provider = folded();
    Path file = dir.resolve("b.ckpt");
    provider.checkpointTo(file);
    LedgerAccountingProvider mapped = LedgerAccountingProvider.restore(identity, file);
    LedgerAccountingProvider fromBytes =
        LedgerAccountingProvider.restore(identity, Files.readAllBytes(file));
    assertArrayEquals(fromBytes.checkpoint(), mapped.checkpoint());
    assertArrayEquals(provider.checkpoint(), mapped.checkpoint());
  }

  /** The stream's payload head equals the writer's canonical head at every length class. */
  @Test
  void thePayloadHeadIsCanonical() {
    for (int length : new int[] {0, 23, 24, 255, 256, 65_535, 65_536, 1 << 20}) {
      byte[] viaWriter = new CborWriter(length + 16).writeBytes(new byte[length]).toByteArray();
      byte[] head = LedgerAccountingCheckpointCodec.byteStringHeader(length);
      assertArrayEquals(Arrays.copyOf(viaWriter, head.length), head, "length " + length);
      assertEquals(viaWriter.length, head.length + length, "length " + length);
    }
    byte[] big = LedgerAccountingCheckpointCodec.byteStringHeader(0x1_0000_0000L);
    assertArrayEquals(new byte[] {0x5B, 0, 0, 0, 1, 0, 0, 0, 0}, big);
    byte[] last32 = LedgerAccountingCheckpointCodec.byteStringHeader(0xFFFF_FFFFL);
    assertArrayEquals(
        new byte[] {0x5A, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF}, last32);
  }

  // ---- the neighbour -------------------------------------------------------------------------

  /** A tampered file is refused by the mapped restore, as the array restore refuses it. */
  @Test
  void aTamperedFileIsRefused() throws Exception {
    LedgerAccountingProvider provider = folded();
    Path file = dir.resolve("c.ckpt");
    provider.checkpointTo(file);
    byte[] bytes = Files.readAllBytes(file);
    bytes[bytes.length / 2] ^= 0x01;
    Path tampered = dir.resolve("d.ckpt");
    Files.write(tampered, bytes);
    assertThrows(
        IllegalStateException.class, () -> LedgerAccountingProvider.restore(identity, tampered));
    assertThrows(
        IllegalStateException.class, () -> LedgerAccountingProvider.restore(identity, bytes));
  }
}
