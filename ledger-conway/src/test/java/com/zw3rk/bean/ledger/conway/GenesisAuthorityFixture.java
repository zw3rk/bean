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

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Test fixture: genesis delegations whose delegates are the numbered keys of {@link
 * GenesisKeysFixture}, and the witnesses of a transaction those keys signed.
 *
 * <p>For a test that folds a synthetic {@code Update} and is not about who signed it: it declares
 * its proposers as genesis keys and has all their delegates sign one fixed transaction id.
 */
public final class GenesisAuthorityFixture {

  /** The id of the transaction the fixture's witnesses sign: any 32 bytes. */
  public static final byte[] TRANSACTION_ID = transactionId();

  private GenesisAuthorityFixture() {}

  private static byte[] transactionId() {
    byte[] id = new byte[32];
    Arrays.fill(id, (byte) 0x7d);
    return id;
  }

  /**
   * Genesis delegations of {@code genesisKeys}: key {@code i} delegates to key number {@code
   * firstDelegate + i}.
   */
  public static GenesisDelegations delegations(int firstDelegate, String... genesisKeys) {
    Map<String, GenesisDelegations.Delegate> delegates = new LinkedHashMap<>();
    for (int index = 0; index < genesisKeys.length; index++) {
      int number = firstDelegate + index;
      delegates.put(
          genesisKeys[index],
          new GenesisDelegations.Delegate(
              GenesisKeysFixture.keyHash(number), GenesisKeysFixture.vrfHash(number)));
    }
    return GenesisDelegations.of(delegates);
  }

  /**
   * The witnesses of {@link #TRANSACTION_ID}, signed by key numbers {@code first} to {@code last}.
   */
  public static GenesisDelegations.Witnesses signedByKeys(int first, int last) {
    int[] numbers = new int[last - first + 1];
    for (int index = 0; index < numbers.length; index++) {
      numbers[index] = first + index;
    }
    return signedBy(TRANSACTION_ID, numbers);
  }

  /** The witnesses of {@code transactionId}, signed by the given key numbers. */
  public static GenesisDelegations.Witnesses signedBy(byte[] transactionId, int... keyNumbers) {
    return GenesisDelegations.Witnesses.of(
        transactionId, GenesisKeysFixture.witnessSet(transactionId, keyNumbers), 2);
  }
}
