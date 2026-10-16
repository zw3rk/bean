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
package com.zw3rk.bean.crypto.regression;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.BlsVote;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Regression test for {@code Z-DEMOKEYS}: {@link BlsVote#demoVoteSecretKeyFromPoolId(byte[])} must
 * reject {@code null}, empty, and any non-28-byte {@code poolId} (a Cardano pool ID is a 28-byte
 * Blake2b-224 cold-key hash).
 */
final class Regression_z_demokeys_pool_id_length {

  @Test
  void demoVoteSecretKeyFromPoolIdRequiresNonNull28BytePoolId() {
    assertThrows(IllegalArgumentException.class, () -> BlsVote.demoVoteSecretKeyFromPoolId(null));
    assertThrows(
        IllegalArgumentException.class, () -> BlsVote.demoVoteSecretKeyFromPoolId(new byte[0]));
    assertThrows(
        IllegalArgumentException.class,
        () -> BlsVote.demoVoteSecretKeyFromPoolId(new byte[] {1, 2, 3, 4}));

    byte[] len27 = new byte[27];
    Arrays.fill(len27, (byte) 1);
    assertThrows(IllegalArgumentException.class, () -> BlsVote.demoVoteSecretKeyFromPoolId(len27));

    byte[] len29 = new byte[29];
    Arrays.fill(len29, (byte) 1);
    assertThrows(IllegalArgumentException.class, () -> BlsVote.demoVoteSecretKeyFromPoolId(len29));

    byte[] len32 = new byte[32];
    Arrays.fill(len32, (byte) 1);
    assertThrows(IllegalArgumentException.class, () -> BlsVote.demoVoteSecretKeyFromPoolId(len32));

    byte[] valid28 = new byte[28];
    Arrays.fill(valid28, (byte) 1);
    assertTrue(BlsVote.demoVoteSecretKeyFromPoolId(valid28).signum() > 0);
  }
}
