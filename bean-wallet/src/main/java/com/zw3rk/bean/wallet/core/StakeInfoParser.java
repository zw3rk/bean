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
package com.zw3rk.bean.wallet.core;

import com.zw3rk.bean.cbor.CborReader;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Parses a {@code GetFilteredDelegationsAndRewardAccounts} (LocalStateQuery tag 10) result into a
 * per-credential {@link StakeInfo} lookup, keyed by the 28-byte stake-credential hash (hex).
 *
 * <p>The envelope is {@code [result]} where {@code result = [delegations, rewards]} — the same two
 * maps {@code StakingQueryCodec.encodeDelegationsAndRewards} writes on the node side
 * (node-app/.../localclient/StakingQueryCodec.java): {@code delegations} maps a credential {@code
 * [credType, hash28]} to its delegated pool's 28-byte key hash (present iff the credential
 * delegates to a pool); {@code rewards} maps a credential to its reward balance (present iff the
 * credential is a <em>registered</em> staking credential — cardano-ledger {@code
 * filterStakePoolDelegsAndRewards} domain-restricts to exactly those, so registration is "present
 * in the rewards map", not "reward &gt; 0"). A credential in neither map is unregistered.
 *
 * <p>Only key-hash credentials are recognised on the wire ({@code credType} is read and discarded)
 * — {@link AddressBuilder#decodeStakeKeyHash} only ever extracts key-hash credentials, so this is
 * the only shape the wallet queries with.
 */
public final class StakeInfoParser {

  private static final HexFormat HEX = HexFormat.of();
  private static final ValueLayout.OfByte BYTE = ValueLayout.JAVA_BYTE;

  private StakeInfoParser() {}

  /**
   * Parse the result into a {@code hex28 -> StakeInfo} map. A hash absent from the returned map is
   * unregistered and undelegated ({@link StakeInfo#UNREGISTERED}) — callers look up each queried
   * hash and fall back to that constant rather than treating a miss as an error.
   */
  public static Map<String, StakeInfo> parse(byte[] result) {
    if (result.length == 0) {
      return Map.of();
    }
    CborReader r = new CborReader(MemorySegment.ofArray(result));
    r.readArrayHeader(); // QueryIfCurrent envelope [result]
    r.readArrayHeader(); // [delegations, rewards]
    Map<String, byte[]> delegations = readCredentialMapBytes(r);
    Map<String, Long> rewards = readCredentialMapCoins(r);

    Set<String> allHashes = new LinkedHashSet<>(delegations.keySet());
    allHashes.addAll(rewards.keySet());

    Map<String, StakeInfo> out = new LinkedHashMap<>();
    for (String hashHex : allHashes) {
      boolean registered = rewards.containsKey(hashHex);
      long reward = rewards.getOrDefault(hashHex, 0L);
      Optional<String> pool = Optional.ofNullable(delegations.get(hashHex)).map(HEX::formatHex);
      out.put(hashHex, new StakeInfo(registered, reward, pool));
    }
    return out;
  }

  /**
   * Read a {@code map<credential, bytes28>} (the delegations map), keyed by hex credential hash.
   */
  private static Map<String, byte[]> readCredentialMapBytes(CborReader r) {
    Map<String, byte[]> m = new LinkedHashMap<>();
    long n = r.readMapHeader();
    boolean indef = n < 0;
    for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
      String key = readCredentialKeyHex(r);
      m.put(key, r.readByteString().toArray(BYTE));
    }
    return m;
  }

  /** Read a {@code map<credential, coin>} (the rewards map), keyed by hex credential hash. */
  private static Map<String, Long> readCredentialMapCoins(CborReader r) {
    Map<String, Long> m = new LinkedHashMap<>();
    long n = r.readMapHeader();
    boolean indef = n < 0;
    for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
      String key = readCredentialKeyHex(r);
      m.put(key, r.readUInt());
    }
    return m;
  }

  /** Read a {@code [credType, hash28]} credential key, discarding {@code credType}. */
  private static String readCredentialKeyHex(CborReader r) {
    r.readArrayHeader(); // [credType, hash]
    r.readUInt(); // credType — 0 key hash / 1 script hash; not distinguished here (see class doc)
    return HEX.formatHex(r.readByteString().toArray(BYTE));
  }
}
