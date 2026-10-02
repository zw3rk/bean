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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * WS96 (b) — a WS92 from-genesis refold's "fast-restart" UTxO-overlay replay ({@code
 * SettledSinkReplay.rebuild}) stopped at slot 631817 with {@code StorageException: reading EB tx
 * bodies at slot 631799}, falling back to a full network re-follow of the remaining ~480,000 slots
 * to the tip. An independent, out-of-band scan of the store's data file ({@code
 * data/ws92/db/eb-txs/eb-txs.dat}, 2,389,515,360 bytes) PROVED the record for (slot 631799, EB
 * {@code 1f7d8335a20e…}) is present, complete, CRC-valid, at a clean EOF with 7346 total records
 * and no torn tail — so the EB body was <b>not</b> absent from the store. {@link EbTxStore#get}
 * throws {@code StorageException} only when its index already has a hit for the key ({@code loc !=
 * null} — a miss returns {@link Optional#empty()} silently), so the only way to reproduce the
 * logged failure against data proven present and intact is a read against a channel that died for a
 * reason {@link EbTxStore#read} did not expect: a {@link java.nio.channels.ClosedChannelException}
 * with {@code current == snapshot} — i.e., nothing had already republished a fresh snapshot (no
 * concurrent {@code pruneBelow}/{@code pruneUncertifiedBelow} was racing it; see {@link
 * EbTxStoreTest#anInterruptedCallerDoesNotDestroyTheStore} for the documented cause of a dead
 * channel: {@code FileChannel} is an {@code InterruptibleChannel}, closed for every caller the
 * moment ANY caller's thread is interrupted mid-operation on it).
 *
 * <p>{@link EbTxStore#put} already self-heals that exact situation (reopen the file, rescan, retry
 * once — {@link EbTxStoreTest#aClosedChannelIsReopenedRatherThanFailingForever}, the fix for the
 * measured magic-164 2026-09-03 cost: 587 failed appends over 7.5 hours). {@link EbTxStore#get}
 * (via {@link EbTxStore#read}) does not: it retries a {@code ClosedChannelException} only while it
 * believes a concurrent writer has <em>already</em> published a new {@code Snapshot} ({@code
 * current != snapshot}); when nothing else has done that yet — the common case for a reader whose
 * own channel just died, or a writer's reopen still mid-scan — it gives up on the very first
 * attempt, for data proven to be perfectly fine on disk. {@code SettledSinkReplay.rebuild} treats
 * ANY {@code RuntimeException} while re-folding a settled block as "never wedge the boot" and stops
 * the ENTIRE local replay there, handing everything from that point to the chain tip back to the
 * network follow — the fast-restart shortcut (#157) degrading to a full re-follow over one
 * transient read failure on intact local data.
 *
 * <p><b>Not proven</b>: the exact external event that closed the channel in the historical WS92 run
 * (the log records only the exception's message, not a cause chain, so the precise trigger cannot
 * be reconstructed after the fact). <b>Proven</b>: the data was present and intact, and {@code
 * EbTxStore.read} has no comparable self-heal to {@code EbTxStore.put}'s for a channel that dies
 * without a concurrent prune already in flight — an asymmetry this fixes by giving {@code read} the
 * same reopen-and-retry {@code put} already has.
 */
final class Regression_ws96_b_ebtxstore_read_heals_a_closed_channel {

  /** Close the live {@link EbTxStore}'s channel out from under it, exactly as an interrupt does. */
  private static void killChannel(EbTxStore store) throws Exception {
    Field f = EbTxStore.class.getDeclaredField("snapshot");
    f.setAccessible(true);
    Object snap = f.get(store);
    Method chan = snap.getClass().getDeclaredMethod("channel");
    chan.setAccessible(true);
    ((FileChannel) chan.invoke(snap)).close();
  }

  /**
   * (+) The reproduction: a record is durably stored, its channel dies with no concurrent prune in
   * flight (so {@code current == snapshot} at the moment of the read), and the VERY NEXT operation
   * on the store is a {@link EbTxStore#get} — the from-genesis boot replay's only operation on this
   * store, with no write ever in between. Before the fix this throws {@link StorageException} for a
   * record that is completely intact; after the fix {@code get} self-heals and returns it.
   */
  @Test
  @DisplayName("(+) get() heals a closed channel instead of refusing data that is on disk")
  void getHealsAClosedChannelInsteadOfThrowing(@TempDir Path dir) throws Exception {
    byte[] ebHash = new byte[] {0x1f, 0x7d, (byte) 0x83, 0x35};
    byte[] txBody = {1, 2, 3, 4, 5};
    EbTxStore store = new EbTxStore(dir);
    store.put(631_799L, ebHash, List.of(txBody));

    killChannel(store);

    Optional<List<byte[]>> recovered = store.get(631_799L, ebHash);
    assertTrue(
        recovered.isPresent(),
        "the record was durably written and never pruned -- a dead channel must not make it"
            + " disappear");
    assertArrayEquals(txBody, recovered.get().get(0));
  }

  /** (-) Same setup, but for a slot that genuinely never existed: still correctly empty. */
  @Test
  @DisplayName("(-) a genuinely absent record stays empty even once the channel has healed")
  void aGenuineMissStaysEmptyAfterTheChannelHeals(@TempDir Path dir) throws Exception {
    byte[] ebHash = new byte[] {0x1f, 0x7d, (byte) 0x83, 0x35};
    EbTxStore store = new EbTxStore(dir);
    store.put(631_799L, ebHash, List.of(new byte[] {9}));

    killChannel(store);

    assertTrue(
        store.get(999_999L, ebHash).isEmpty(),
        "a slot that was never stored stays genuinely empty");
  }
}
