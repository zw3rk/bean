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

/**
 * The 3-state result of looking a key up in one LSM layer (the {@link MemTable} or a {@link
 * UtxoRun}). The distinction between {@link Tombstone} and {@link Absent} is what lets {@link
 * LsmUtxoStore} merge layers correctly: searching newest-first, a {@code Present} returns the value
 * and a {@code Tombstone} stops the search (the key was deleted in this layer, so older layers must
 * not be consulted), whereas {@code Absent} means "not here — keep looking in older layers".
 */
public sealed interface UtxoLookup
    permits UtxoLookup.Present, UtxoLookup.Tombstone, UtxoLookup.Absent {

  /** Shared singleton: the key is deleted in this layer. */
  Tombstone TOMBSTONE = new Tombstone();

  /** Shared singleton: the key is not in this layer (an older layer may still have it). */
  Absent ABSENT = new Absent();

  /**
   * The value is present in this layer. The array is owned by the result; treat it as read-only.
   * The constructor does NOT copy: whoever builds a {@code Present} hands the array over and must
   * not mutate it afterwards (AD146; see {@link LedgerHandle#apply}).
   */
  record Present(byte[] value) implements UtxoLookup {}

  /** The key was deleted in this layer — older layers must not be consulted. */
  final class Tombstone implements UtxoLookup {
    private Tombstone() {}
  }

  /** The key is not in this layer. */
  final class Absent implements UtxoLookup {
    private Absent() {}
  }
}
