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
package com.zw3rk.bean.ledger.byron;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * AD179 evidence: no {@link ByronAddress} instance can be built from bytes whose outer arity or
 * tail differs from what {@code decode} checks, because the instance only ever keeps bytes that
 * passed those checks. So {@code crcValid()} holding "as an invariant of decode" is true for
 * {@code decodeStructure} instances too.
 */
final class Regression_w3_j4_crc_valid_invariant {

  private static final String YOROI = "Ae2tdPwUPEZFRbyhz3cpfC2CumGzNkFBN2L42rcUc2yjQpEkxDbkPodpMAi";

  // (+) a decodeStructure instance is crc-valid.
  @Test
  void decodeStructureInstanceIsCrcValid() {
    byte[] cbor = ByronAddress.fromBase58(YOROI).toCbor();
    assertTrue(ByronAddress.decodeStructure(cbor).crcValid());
  }

  // (-) trailing junk never yields an instance on either path.
  @Test
  void trailingJunkYieldsNoInstance() {
    byte[] cbor = ByronAddress.fromBase58(YOROI).toCbor();
    byte[] junk = Arrays.copyOf(cbor, cbor.length + 1);
    assertThrows(IllegalArgumentException.class, () -> ByronAddress.decodeStructure(junk));
    assertThrows(IllegalArgumentException.class, () -> ByronAddress.decode(junk));
  }
}
