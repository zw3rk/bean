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
package com.zw3rk.bean.ledger.conway;

/**
 * The MemPack {@code Language} tag of a Plutus reference script, which is era-dependent upstream
 * (ZD127 follow-up). Conway's {@code MemPack PlutusScript} unpacker accepts tags 0..2 (V1..V3) and
 * fails any other with {@code unknownTagM} (cardano-ledger {@code 9df9f98c}, {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Scripts.hs:193-200}); Dijkstra's accepts 0..3, adding
 * V4 ({@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Scripts.hs:446-462}). Both snapshot
 * readers ({@link MemPackTxOut} and the {@code api} snapshot codec) call this one helper.
 */
public final class PlutusLanguageTag {

  /** The ledger era a snapshot value was written in. */
  public enum SnapshotEra {
    CONWAY(2),
    DIJKSTRA(3);

    private final int maxTag;

    SnapshotEra(int maxTag) {
      this.maxTag = maxTag;
    }

    /** The largest Language tag the era's reference unpacker accepts. */
    public int maxTag() {
      return maxTag;
    }
  }

  private PlutusLanguageTag() {}

  /**
   * Return {@code tag}, which must be a Language of {@code era}.
   *
   * @throws IllegalStateException if the era's unpacker would fail on it
   */
  public static int require(SnapshotEra era, int tag) {
    if (tag < 0 || tag > era.maxTag()) {
      throw new IllegalStateException(
          "unknown MemPack Plutus Language tag " + tag + " for " + era);
    }
    return tag;
  }
}
