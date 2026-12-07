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
package com.zw3rk.bean.crypto;

import static org.junit.jupiter.api.Assertions.assertFalse;

import java.util.List;
import org.junit.jupiter.api.Test;

/** AD186/AD187: the Leios aggregate verifiers fail closed on null arguments (no backend needed). */
final class BlsVoteNullGuardTest {

  private static final byte[] B = new byte[1];

  /** AD186 (-): every null argument yields false, not an NPE. */
  @Test
  void ad186_fastAggregateVerifyLeiosIsFalseOnNull() {
    List<byte[]> keys = List.of(new byte[192]);
    assertFalse(BlsVote.fastAggregateVerifyLeios(null, B, B, new byte[48]));
    assertFalse(BlsVote.fastAggregateVerifyLeios(keys, null, B, new byte[48]));
    assertFalse(BlsVote.fastAggregateVerifyLeios(keys, B, null, new byte[48]));
    assertFalse(BlsVote.fastAggregateVerifyLeios(keys, B, B, null));
    // (+) the pre-existing empty-key-set refusal is unchanged.
    assertFalse(BlsVote.fastAggregateVerifyLeios(List.of(), B, B, new byte[48]));
  }

  /** AD187 (-): every null argument yields false, not an NPE. */
  @Test
  void ad187_verifyCertFaIsFalseOnNull() {
    List<byte[]> keys = List.of(new byte[192]);
    assertFalse(BlsVote.verifyCertFa(null, keys, keys, B, B, B));
    assertFalse(BlsVote.verifyCertFa(keys, null, keys, B, B, B));
    assertFalse(BlsVote.verifyCertFa(keys, keys, null, B, B, B));
    assertFalse(BlsVote.verifyCertFa(keys, keys, keys, null, B, B));
    assertFalse(BlsVote.verifyCertFa(keys, keys, keys, B, null, B));
    assertFalse(BlsVote.verifyCertFa(keys, keys, keys, B, B, null));
  }
}
