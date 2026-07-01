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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Deterministic CBOR (de)serialization of a {@link LedgerState.Snapshot} — the settled
 * ledger-accounting checkpoint (plan {@code from-genesis-accounting-and-checkpoint.md} §W2a). It
 * lets a persistent bean-index backend restore the σ / rewards / pots / pool state at (near) the
 * tip on restart instead of re-folding it from genesis; the incremental UTxO stake is deliberately
 * <em>not</em> here (bean-index re-derives it from the persisted UTxO, §W2b).
 *
 * <p><b>Byte-exact contract.</b> Encoding is order-independent: every map is emitted with its keys
 * sorted (credentials by {@code (isScript, hash)}, pool ids by their hex string), so the same
 * logical state always produces the identical byte string regardless of the live {@link HashMap}
 * iteration order. {@code decode(encode(s))} restored and re-encoded is byte-identical to the
 * original encoding — the property {@link LedgerState#snapshot()} / {@link LedgerState#restore}
 * round-trips are verified against.
 *
 * <p>Uses the in-repo {@code cbor} codec (the same {@code CborWriter}/{@code CborReader} the
 * bean-index {@code ProjectionBundleStore} uses). This is pure (de)serialization: it takes /
 * returns the public {@link LedgerState.Snapshot} value and never touches {@link LedgerState}'s
 * internals.
 *
 * <p><b>Size.</b> The three frozen σ snapshots dominate — on mainnet the mark/set/go triple is
 * ~1.3M stake credentials ×3, so the raw CBOR is ≈400–500 MB (preview/preprod tens of MB). The
 * caller (W2c) is responsible for the atomic write + integrity check.
 */
public final class LedgerStateCheckpointCodec {

  /** File/blob magic — guards against decoding an unrelated CBOR blob as a checkpoint. */
  private static final String MAGIC = "bean-ledger-checkpoint";

  /** Bump when the wire layout changes incompatibly; decode rejects any other version. */
  public static final int FORMAT_VERSION = 1;

  /** Top-level array arity: {@code [magic, version, <11 payload fields>]}. */
  private static final int TOP_ARITY = 13;

  /** Total order over credentials: script flag first, then unsigned-lexicographic hash. */
  private static final Comparator<Credential> CRED_ORDER =
      Comparator.comparing(Credential::isScript)
          .thenComparing(Credential::hash, Arrays::compareUnsigned);

  private LedgerStateCheckpointCodec() {}

  // ---- encode ---------------------------------------------------------------------------------

  /** Serialize a checkpoint to a self-describing, deterministically-ordered CBOR byte string. */
  public static byte[] encode(LedgerState.Snapshot s) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(TOP_ARITY).writeText(MAGIC).writeUInt(FORMAT_VERSION);
    writeSnapshots(w, s.snapshots());
    writeCredLongMap(w, s.rewardBalances());
    writeOptionalPots(w, s.pots());
    writeOptionalRewardParams(w, s.rewardParams());
    writePoolParamsMap(w, s.poolParams());
    writeStrBytesMap(w, s.registeredPools());
    writeCredBytesMap(w, s.delegations());
    writeCredSet(w, s.registeredStake());
    writeStrLongMap(w, s.blocksThisEpoch());
    writeStrLongMap(w, s.blocksPrevEpoch());
    writeStrLongMap(w, s.pendingRetirements());
    return w.toByteArray();
  }

  private static void writeSnapshots(CborWriter w, Optional<LedgerState.Snapshot.Snapshots> snaps) {
    if (snaps.isEmpty()) {
      w.writeNull();
      return;
    }
    LedgerState.Snapshot.Snapshots s = snaps.get();
    w.writeArrayHeader(4);
    writeStakeSnapshot(w, s.mark());
    writeStakeSnapshot(w, s.set());
    writeStakeSnapshot(w, s.go());
    w.writeUInt(s.currentEpoch());
  }

  private static void writeStakeSnapshot(CborWriter w, StakeSnapshot s) {
    w.writeArrayHeader(2);
    writeCredLongMap(w, s.stake());
    writeCredBytesMap(w, s.delegations());
  }

  private static void writeOptionalPots(CborWriter w, Optional<Pots> pots) {
    if (pots.isEmpty()) {
      w.writeNull();
      return;
    }
    Pots p = pots.get();
    w.writeArrayHeader(3).writeUInt(p.treasury()).writeUInt(p.reserves()).writeUInt(p.fees());
  }

  private static void writeOptionalRewardParams(CborWriter w, Optional<RewardParams> rp) {
    if (rp.isEmpty()) {
      w.writeNull();
      return;
    }
    RewardParams p = rp.get();
    w.writeArrayHeader(5);
    writeRatio(w, p.rho());
    writeRatio(w, p.tau());
    writeRatio(w, p.a0());
    w.writeUInt(p.nOpt());
    writeRatio(w, p.d());
  }

  private static void writeRatio(CborWriter w, Ratio r) {
    w.writeArrayHeader(2).writeInteger(r.numerator()).writeInteger(r.denominator());
  }

  private static void writePoolParamsMap(CborWriter w, Map<String, PoolParameters> m) {
    List<String> keys = sortedKeys(m);
    w.writeMapHeader(keys.size());
    for (String k : keys) {
      w.writeText(k);
      writePoolParameters(w, m.get(k));
    }
  }

  private static void writePoolParameters(CborWriter w, PoolParameters p) {
    w.writeArrayHeader(8).writeUInt(p.pledge()).writeUInt(p.cost());
    writeRatio(w, p.margin());
    writeCredential(w, p.rewardAccount());
    w.writeArrayHeader(p.owners().size());
    for (Credential o : p.owners()) {
      writeCredential(w, o);
    }
    w.writeArrayHeader(p.relays().size());
    for (Relay r : p.relays()) {
      writeRelay(w, r);
    }
    writeOptionalBytes(w, p.rawRelays());
    writeOptionalBytes(w, p.rawMetadata());
  }

  private static void writeRelay(CborWriter w, Relay r) {
    switch (r) {
      case Relay.Address a ->
          w.writeArrayHeader(3).writeUInt(0).writeBytes(a.ip()).writeUInt(a.port());
      case Relay.Host h ->
          w.writeArrayHeader(3).writeUInt(1).writeText(h.dnsName()).writeUInt(h.port());
      case Relay.Srv s -> w.writeArrayHeader(2).writeUInt(2).writeText(s.dnsName());
    }
  }

  private static void writeCredential(CborWriter w, Credential c) {
    w.writeArrayHeader(2).writeBool(c.isScript()).writeBytes(c.hash());
  }

  private static void writeCredLongMap(CborWriter w, Map<Credential, Long> m) {
    List<Credential> keys = new ArrayList<>(m.keySet());
    keys.sort(CRED_ORDER);
    w.writeMapHeader(keys.size());
    for (Credential c : keys) {
      writeCredential(w, c);
      w.writeUInt(m.get(c));
    }
  }

  private static void writeCredBytesMap(CborWriter w, Map<Credential, byte[]> m) {
    List<Credential> keys = new ArrayList<>(m.keySet());
    keys.sort(CRED_ORDER);
    w.writeMapHeader(keys.size());
    for (Credential c : keys) {
      writeCredential(w, c);
      w.writeBytes(m.get(c));
    }
  }

  private static void writeCredSet(CborWriter w, Set<Credential> set) {
    List<Credential> creds = new ArrayList<>(set);
    creds.sort(CRED_ORDER);
    w.writeArrayHeader(creds.size());
    for (Credential c : creds) {
      writeCredential(w, c);
    }
  }

  private static void writeStrLongMap(CborWriter w, Map<String, Long> m) {
    List<String> keys = sortedKeys(m);
    w.writeMapHeader(keys.size());
    for (String k : keys) {
      w.writeText(k).writeUInt(m.get(k));
    }
  }

  private static void writeStrBytesMap(CborWriter w, Map<String, byte[]> m) {
    List<String> keys = sortedKeys(m);
    w.writeMapHeader(keys.size());
    for (String k : keys) {
      w.writeText(k).writeBytes(m.get(k));
    }
  }

  private static void writeOptionalBytes(CborWriter w, Optional<byte[]> bytes) {
    if (bytes.isEmpty()) {
      w.writeNull();
    } else {
      w.writeBytes(bytes.get());
    }
  }

  private static List<String> sortedKeys(Map<String, ?> m) {
    List<String> keys = new ArrayList<>(m.keySet());
    keys.sort(Comparator.naturalOrder());
    return keys;
  }

  // ---- decode ---------------------------------------------------------------------------------

  /**
   * Parse a checkpoint. Fails loudly (an unchecked exception) on a wrong magic/version, a malformed
   * or truncated stream, or trailing data — never returns a partially-restored state.
   */
  public static LedgerState.Snapshot decode(byte[] bytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(bytes));
    requireArray(r, TOP_ARITY, "ledger checkpoint");
    String magic = r.readTextString();
    if (!MAGIC.equals(magic)) {
      throw new IllegalStateException("unsupported ledger checkpoint magic: " + magic);
    }
    int version = Math.toIntExact(r.readUInt());
    if (version != FORMAT_VERSION) {
      throw new IllegalStateException("unsupported ledger checkpoint version: " + version);
    }
    Optional<LedgerState.Snapshot.Snapshots> snapshots = readSnapshots(r);
    Map<Credential, Long> rewardBalances = readCredLongMap(r);
    Optional<Pots> pots = readOptionalPots(r);
    Optional<RewardParams> rewardParams = readOptionalRewardParams(r);
    Map<String, PoolParameters> poolParams = readPoolParamsMap(r);
    Map<String, byte[]> registeredPools = readStrBytesMap(r);
    Map<Credential, byte[]> delegations = readCredBytesMap(r);
    Set<Credential> registeredStake = readCredSet(r);
    Map<String, Long> blocksThisEpoch = readStrLongMap(r);
    Map<String, Long> blocksPrevEpoch = readStrLongMap(r);
    Map<String, Long> pendingRetirements = readStrLongMap(r);
    requireConsumed(r);
    return new LedgerState.Snapshot(
        snapshots,
        rewardBalances,
        pots,
        rewardParams,
        poolParams,
        registeredPools,
        delegations,
        registeredStake,
        blocksThisEpoch,
        blocksPrevEpoch,
        pendingRetirements);
  }

  private static Optional<LedgerState.Snapshot.Snapshots> readSnapshots(CborReader r) {
    if (readNullIfPresent(r)) {
      return Optional.empty();
    }
    requireArray(r, 4, "stake snapshots");
    StakeSnapshot mark = readStakeSnapshot(r);
    StakeSnapshot set = readStakeSnapshot(r);
    StakeSnapshot go = readStakeSnapshot(r);
    long currentEpoch = r.readUInt();
    return Optional.of(new LedgerState.Snapshot.Snapshots(mark, set, go, currentEpoch));
  }

  private static StakeSnapshot readStakeSnapshot(CborReader r) {
    requireArray(r, 2, "stake snapshot");
    Map<Credential, Long> stake = readCredLongMap(r);
    Map<Credential, byte[]> delegations = readCredBytesMap(r);
    return new StakeSnapshot(stake, delegations);
  }

  private static Optional<Pots> readOptionalPots(CborReader r) {
    if (readNullIfPresent(r)) {
      return Optional.empty();
    }
    requireArray(r, 3, "pots");
    return Optional.of(new Pots(r.readUInt(), r.readUInt(), r.readUInt()));
  }

  private static Optional<RewardParams> readOptionalRewardParams(CborReader r) {
    if (readNullIfPresent(r)) {
      return Optional.empty();
    }
    requireArray(r, 5, "reward params");
    Ratio rho = readRatio(r);
    Ratio tau = readRatio(r);
    Ratio a0 = readRatio(r);
    long nOpt = r.readUInt();
    Ratio d = readRatio(r);
    return Optional.of(new RewardParams(rho, tau, a0, nOpt, d));
  }

  private static Ratio readRatio(CborReader r) {
    requireArray(r, 2, "ratio");
    return new Ratio(r.readBigInteger(), r.readBigInteger());
  }

  private static Map<String, PoolParameters> readPoolParamsMap(CborReader r) {
    long n = requireMap(r, "pool params map");
    Map<String, PoolParameters> out = new HashMap<>(Math.max(16, (int) (n * 2)));
    for (long i = 0; i < n; i++) {
      String key = r.readTextString();
      out.put(key, readPoolParameters(r));
    }
    return out;
  }

  private static PoolParameters readPoolParameters(CborReader r) {
    requireArray(r, 8, "pool parameters");
    long pledge = r.readUInt();
    long cost = r.readUInt();
    Ratio margin = readRatio(r);
    Credential rewardAccount = readCredential(r);
    List<Credential> owners = new ArrayList<>();
    long nOwners = requireArrayNonNeg(r, "pool owners");
    for (long i = 0; i < nOwners; i++) {
      owners.add(readCredential(r));
    }
    List<Relay> relays = new ArrayList<>();
    long nRelays = requireArrayNonNeg(r, "pool relays");
    for (long i = 0; i < nRelays; i++) {
      relays.add(readRelay(r));
    }
    Optional<byte[]> rawRelays = readOptionalBytes(r);
    Optional<byte[]> rawMetadata = readOptionalBytes(r);
    return new PoolParameters(
        pledge, cost, margin, rewardAccount, owners, relays, rawRelays, rawMetadata);
  }

  private static Relay readRelay(CborReader r) {
    long len = requireArrayNonNeg(r, "relay");
    long tag = r.readUInt();
    int consumed = 1;
    Relay relay;
    switch ((int) tag) {
      case 0 -> {
        byte[] ip = readBytes(r);
        int port = Math.toIntExact(r.readUInt());
        consumed += 2;
        relay = new Relay.Address(ip, port);
      }
      case 1 -> {
        String dns = r.readTextString();
        int port = Math.toIntExact(r.readUInt());
        consumed += 2;
        relay = new Relay.Host(dns, port);
      }
      case 2 -> {
        String dns = r.readTextString();
        consumed += 1;
        relay = new Relay.Srv(dns);
      }
      default -> throw new IllegalStateException("unknown relay tag: " + tag);
    }
    for (long i = consumed; i < len; i++) {
      r.skipValue();
    }
    return relay;
  }

  private static Credential readCredential(CborReader r) {
    requireArray(r, 2, "credential");
    boolean isScript = r.readBool();
    return new Credential(isScript, readBytes(r));
  }

  private static Map<Credential, Long> readCredLongMap(CborReader r) {
    long n = requireMap(r, "credential->long map");
    Map<Credential, Long> out = new HashMap<>(Math.max(16, (int) (n * 2)));
    for (long i = 0; i < n; i++) {
      Credential c = readCredential(r);
      out.put(c, r.readUInt());
    }
    return out;
  }

  private static Map<Credential, byte[]> readCredBytesMap(CborReader r) {
    long n = requireMap(r, "credential->bytes map");
    Map<Credential, byte[]> out = new HashMap<>(Math.max(16, (int) (n * 2)));
    for (long i = 0; i < n; i++) {
      Credential c = readCredential(r);
      out.put(c, readBytes(r));
    }
    return out;
  }

  private static Set<Credential> readCredSet(CborReader r) {
    long n = requireArrayNonNeg(r, "credential set");
    Set<Credential> out = new HashSet<>(Math.max(16, (int) (n * 2)));
    for (long i = 0; i < n; i++) {
      out.add(readCredential(r));
    }
    return out;
  }

  private static Map<String, Long> readStrLongMap(CborReader r) {
    long n = requireMap(r, "string->long map");
    Map<String, Long> out = new HashMap<>(Math.max(16, (int) (n * 2)));
    for (long i = 0; i < n; i++) {
      String key = r.readTextString();
      out.put(key, r.readUInt());
    }
    return out;
  }

  private static Map<String, byte[]> readStrBytesMap(CborReader r) {
    long n = requireMap(r, "string->bytes map");
    Map<String, byte[]> out = new HashMap<>(Math.max(16, (int) (n * 2)));
    for (long i = 0; i < n; i++) {
      String key = r.readTextString();
      out.put(key, readBytes(r));
    }
    return out;
  }

  private static Optional<byte[]> readOptionalBytes(CborReader r) {
    if (readNullIfPresent(r)) {
      return Optional.empty();
    }
    return Optional.of(readBytes(r));
  }

  private static byte[] readBytes(CborReader r) {
    return r.readByteString().toArray(ValueLayout.JAVA_BYTE);
  }

  private static boolean readNullIfPresent(CborReader r) {
    if (r.peekMajorType() == 7) {
      r.readNull();
      return true;
    }
    return false;
  }

  private static long requireArray(CborReader r, long expected, String what) {
    long n = r.readArrayHeader();
    if (n != expected) {
      throw new IllegalStateException(what + " expected " + expected + " entries but found " + n);
    }
    return n;
  }

  private static long requireArrayNonNeg(CborReader r, String what) {
    long n = r.readArrayHeader();
    if (n < 0) {
      throw new IllegalStateException(what + " must be definite-length");
    }
    return n;
  }

  private static long requireMap(CborReader r, String what) {
    long n = r.readMapHeader();
    if (n < 0) {
      throw new IllegalStateException(what + " must be definite-length");
    }
    return n;
  }

  private static void requireConsumed(CborReader r) {
    if (r.hasRemaining()) {
      throw new IllegalStateException("trailing data after ledger checkpoint");
    }
  }
}
