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
package com.zw3rk.bean.node.genesis;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The three <em>injected</em> blocks of a {@code shelley-genesis.json} — the pre-funded outputs and
 * the pre-delegated staking a {@code create-testnet-data} network starts with. This is the single
 * reader for them; both consumers (the off-heap UTxO seed in {@code StorageWiring} and the σ/pots
 * seed in {@link GenesisStakeDistribution}) go through it, so one file can never be understood two
 * ways.
 *
 * <p>cardano-ledger accepts <b>two layouts</b> and this reader accepts exactly the same two:
 *
 * <ul>
 *   <li><b>legacy</b> — top-level {@code initialFunds}, {@code staking.stake}, {@code
 *       staking.pools}.
 *   <li><b>injection</b> — {@code extraConfig.initialFunds}, {@code extraConfig.stakeCredentials},
 *       {@code extraConfig.stakePools}, each an {@code InjectionData} object holding the map under
 *       a {@code "data"} key.
 * </ul>
 *
 * <p>The injection layout is what upstream {@code input-output-hk/ouroboros-leios} re-pinned the
 * magic-164 genesis to in commit {@code 91b9a643f} (2026-08-11): the top-level blocks are emptied
 * to {@code {}} / {@code {"pools":{},"stake":{}}} and the real data moves under {@code
 * extraConfig}. bean previously read only the top level and had no else-branch, so such a file gave
 * a silent 0-entry genesis UTxO, an empty σ, and {@code reserves = maxLovelaceSupply − 0}.
 *
 * <p><b>Resolution mirrors {@code Cardano.Ledger.Shelley.Transition.resolveInjectionSource}</b>,
 * per block and independently:
 *
 * <ol>
 *   <li>no {@code extraConfig} object at all ⇒ the legacy block is the source (so every
 *       pre-injection genesis, including one that is legitimately empty, reads exactly as before);
 *   <li>{@code extraConfig} present but this block absent, {@code null}, or carrying neither {@code
 *       "data"} nor {@code "file"} ({@code NoInjection}) ⇒ the legacy block is the source;
 *   <li>{@code extraConfig.<block>.data} present and the legacy block empty ⇒ the injected data is
 *       the source;
 *   <li>the legacy block non-empty ⇒ the legacy block, whatever {@code extraConfig.<block>} holds.
 *       cardano-ledger {@code a8202cd7f3} throws {@code InjectionConflictingSources} when the
 *       injection names data or a file ({@code Transition.hs:496-516}); {@code
 *       cardano-ledger-conway-1.22.1.0}, which the relays run, never reads {@code extraConfig} and
 *       registers the legacy block ({@code Genesis.hs:391-409}, {@code Transition.hs:275-279,
 *       :482-523}). The owner ruled (2026-10-13) that bean accepts what either revision accepts, so
 *       it reads what the release reads (X17).
 * </ol>
 *
 * <p>Everything else that does not match either layout <b>throws</b> rather than degrading to an
 * empty map: a non-object root, a block that is not a JSON object, an {@code InjectionData} that is
 * not a JSON object, a coin that is not an exact integer, a delegation target that is not a string,
 * or pool parameters without a string {@code vrf}. What stays <em>allowed</em> is a genuinely empty
 * genesis: absent or {@code {}} blocks with no {@code extraConfig} to contradict them are a real
 * configuration (a relay-only or fund-less net), not a parse failure.
 *
 * <p>{@code InjectionData}'s third form — {@code {"file": [...], "hash": "..."}}, an external
 * hash-verified sidecar streamed by upstream's {@code foldInjectionData} — is read for {@code
 * initialFunds} when the caller names the genesis directory ({@link #parse(String, Path)}), exactly
 * as {@code LedgerAccountingGenesisSeed} reads it (X17 b): the segments resolve under that
 * directory (one that leaves it is refused), the file's Blake2b-256 must equal {@code "hash"}
 * ({@code InjectionHashMismatch}), and its content is the {@code address: coin} object {@code
 * "data"} would hold. Without a directory ({@link #parse(String)}), and for {@code
 * stakeCredentials} and {@code stakePools}, the form is rejected with a named error: silently
 * treating an unread sidecar as "no funds" is the exact failure mode this class exists to prevent.
 *
 * <p>{@link #parse} consumes only the {@code vrf} field of a genesis pool (the VRF key hash that
 * keeps the pool in {@code StakeSnapshots.distributionOf}). {@link #stakePoolParameters} also reads
 * {@code blsKey} when it is an object {@code {"blsPubKey": hex, "blsPossessionProof": hex}} and
 * stores the registration slot {@code [bstr96, bstr48]}. That object is {@code instance ToJSON
 * BlsKey} at cardano-ledger {@code 9df9f98c} {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/State/StakePool.hs:505-515}. The same instance is at
 * the w41 pin {@code 505fa722} {@code StakePool.hs:490-500}. {@code StakePoolParams}'s {@code
 * ToJSON} writes it under {@code "blsKey"} ({@code 9df9f98c} {@code :594}; {@code FromJSON} is
 * {@code obj .:? "blsKey" .!= SNothing} at {@code :612}; w41 {@code :579} and {@code :597}). An
 * absent or JSON {@code null} {@code blsKey} stays empty, upstream's {@code SNothing}. Any other
 * optional field is ignored.
 *
 * <p>No pinned revision emits {@code leiosKey}. ouroboros-leios {@code
 * demo/proto-devnet/config/genesis/shelley-genesis.json} at {@code 1ec0d368} (rc-2026w41) and
 * {@code 49f7c4a2} (rc-2026w42) uses {@code staking.pools.&lt;id&gt;.blsKey}. The names {@code
 * leiosKey}, {@code leiosPubKey} and {@code leiosPossessionProof} were bean's: {@code
 * W42Dev3GenesisLeiosKeyTest} (9616f7cff) invented them while copying pubkey bytes from that
 * proto-devnet file, and the differential run mirrored Haskell's {@code blsKey} into a sibling
 * {@code leiosKey} on the genesis that run loaded. This reader does not accept that sibling.
 *
 * @param initialFunds {@code addressHex → coin}, in genesis order (the raw {@code serialiseAddr}
 *     hex, the key {@code GenesisUtxo.fromShelleyInitialFunds} hashes into the pseudo TxIn)
 * @param stakeCredentials {@code stakeKeyHashHex → poolIdHex}, the pre-delegation map
 * @param stakePoolVrfKeyHashes {@code poolIdHex → vrfKeyHashHex} for every registered genesis pool
 * @param poolParameters {@code poolIdHex → PoolParameters} for every registered genesis pool with
 *     readable pledge/cost/margin and reward account (the same entries {@link
 *     #stakePoolParameters(String)} returns, resolved from the same pools block, so a single
 *     {@link #parse} serves both the VRF-key seed and the pool-parameter seed without re-reading
 *     the document)
 */
public record ShelleyGenesisInjection(
    Map<String, Long> initialFunds,
    Map<String, String> stakeCredentials,
    Map<String, String> stakePoolVrfKeyHashes,
    Map<String, PoolParameters> poolParameters) {

  public ShelleyGenesisInjection {
    initialFunds = ordered(initialFunds);
    stakeCredentials = ordered(stakeCredentials);
    stakePoolVrfKeyHashes = ordered(stakePoolVrfKeyHashes);
    poolParameters = ordered(poolParameters);
  }

  /**
   * Read the funding and staking blocks of a {@code shelley-genesis.json}, from whichever of the
   * two layouts the document uses.
   *
   * @throws IllegalArgumentException if the document matches neither layout, or populates one block
   *     twice
   */
  public static ShelleyGenesisInjection parse(String shelleyGenesisJson) {
    return parse(shelleyGenesisJson, null);
  }

  /**
   * As {@link #parse(String)}, reading an {@code extraConfig.initialFunds} {@code "file"} injection
   * from beneath {@code genesisDirectory} (the directory holding the genesis file). A {@code null}
   * directory refuses that form, as {@link #parse(String)} does.
   *
   * @throws IllegalArgumentException as {@link #parse(String)}, and for a file that is missing, whose
   *     Blake2b-256 differs from its {@code "hash"}, or whose path leaves the directory
   */
  public static ShelleyGenesisInjection parse(String shelleyGenesisJson, Path genesisDirectory) {
    Object root = DiagnosticsJson.parse(shelleyGenesisJson);
    if (!(root instanceof Map<?, ?> genesis)) {
      throw new IllegalArgumentException("shelley-genesis must be a JSON object");
    }
    Map<?, ?> staking = objectOrEmpty(genesis, "staking", "staking");
    Map<?, ?> extraConfig = optionalObject(genesis, "extraConfig", "extraConfig");
    Map<?, ?> pools =
        resolve(extraConfig, "stakePools", objectOrEmpty(staking, "pools", "staking.pools"));
    return new ShelleyGenesisInjection(
        coins(
            resolve(
                extraConfig,
                "initialFunds",
                objectOrEmpty(genesis, "initialFunds", "initialFunds"),
                genesisDirectory)),
        poolIds(
            resolve(
                extraConfig, "stakeCredentials", objectOrEmpty(staking, "stake", "staking.stake"))),
        vrfKeyHashes(pools),
        poolParametersOf(pools));
  }

  /**
   * WS92: the {@link PoolParameters} of every genesis stake pool, from whichever layout the
   * document uses ({@code staking.pools} or {@code extraConfig.stakePools.data}). Upstream
   * registers these pools in {@code psStakePools} and its genesis snapshots carry them, so the
   * first reward updates pay them like any other pool (cardano-ledger {@code d93c6546} {@code
   * Shelley/Genesis.hs} {@code sgsPools :: ListMap (KeyHash StakePool) StakePoolParams}; the w38a
   * oracle's epoch-0 {@code stakePoolsSnapShot}). Without them {@code RewardsCalculator} skips the
   * pool and its members.
   *
   * <p>A present {@code blsKey} object is that pool's BLS verification key and proof of possession,
   * stored as {@link PoolParameters#rawLeiosKey()}. The JSON shape is {@code instance ToJSON
   * BlsKey} at cardano-ledger {@code 9df9f98c} {@code StakePool.hs:505-515}: string members {@code
   * blsPubKey} and {@code blsPossessionProof}. Absent or JSON {@code null} leaves the slot empty. A
   * present value with the wrong shape or the wrong lengths throws: dropping it would seat the pool
   * with no key. {@code leiosKey} is not read. No pinned revision emits it.
   *
   * <p>Lenient per pool: an entry without a readable {@code pledge}, {@code cost}, {@code margin}
   * and reward account ({@code accountAddress}, or the older {@code rewardAccount}, each {@code
   * {credential: {keyHash | "key hash" | scriptHash | "script hash": hex}}}) is left out — it
   * cannot be paid, and the reward calculation then skips it exactly as before. {@code owners}
   * defaults to none.
   */
  public static Map<String, PoolParameters> stakePoolParameters(String shelleyGenesisJson) {
    Object root = DiagnosticsJson.parse(shelleyGenesisJson);
    if (!(root instanceof Map<?, ?> genesis)) {
      throw new IllegalArgumentException("shelley-genesis must be a JSON object");
    }
    Map<?, ?> staking = objectOrEmpty(genesis, "staking", "staking");
    Map<?, ?> pools =
        resolve(
            optionalObject(genesis, "extraConfig", "extraConfig"),
            "stakePools",
            objectOrEmpty(staking, "pools", "staking.pools"));
    return poolParametersOf(pools);
  }

  /**
   * The readable pool parameters of a resolved pools block, in block order. Shared by {@link
   * #parse(String, Path)} (which retains them on the injection so the seed sites need no second
   * read) and {@link #stakePoolParameters(String)} (which keeps its exact standalone contract).
   */
  private static Map<String, PoolParameters> poolParametersOf(Map<?, ?> pools) {
    Map<String, PoolParameters> out = new LinkedHashMap<>(pools.size());
    for (Map.Entry<?, ?> e : pools.entrySet()) {
      if (e.getValue() instanceof Map<?, ?> params) {
        poolParameters(params).ifPresent(pp -> out.put(String.valueOf(e.getKey()), pp));
      }
    }
    return Collections.unmodifiableMap(out);
  }

  private static Optional<PoolParameters> poolParameters(Map<?, ?> params) {
    if (!(params.get("pledge") instanceof Long pledge)
        || !(params.get("cost") instanceof Long cost)) {
      return Optional.empty();
    }
    Ratio margin;
    if (params.get("margin") instanceof Long whole) {
      margin = Ratio.of(whole, 1);
    } else if (params.get("margin") instanceof Number fraction) {
      // GEN14-1: DiagnosticsJson.number() returns BigDecimal for fractional JSON numbers.
      BigDecimal d = fraction instanceof BigDecimal bd ? bd : new BigDecimal(fraction.toString());
      try {
        margin =
            Ratio.of(
                d.unscaledValue().longValueExact(),
                BigInteger.TEN.pow(d.scale()).longValueExact());
      } catch (ArithmeticException ex) {
        // AD139: keep the class's IllegalArgumentException contract (a scale of 19 or more, or a
        // negative scale, overflows a long) and name the field.
        throw new IllegalArgumentException(
            "shelley-genesis pool margin is not representable as a ratio of longs: " + fraction,
            ex);
      }
    } else {
      return Optional.empty();
    }
    // ZD79: a negative pledge or cost is refused on purpose. Upstream Coin is an Integer
    // (Coin.hs:93-101), so bean is stricter than upstream here; the margin is a UnitInterval
    // upstream. Seeding either would put an impossible pool into the from-genesis reward state.
    if (pledge < 0 || cost < 0) {
      throw new IllegalArgumentException(
          "shelley-genesis pool has a negative pledge or cost: pledge=" + pledge + " cost=" + cost);
    }
    if (margin.numerator().signum() < 0 || margin.compareTo(Ratio.ONE) > 0) {
      throw new IllegalArgumentException(
          "shelley-genesis pool margin outside [0, 1]: " + params.get("margin"));
    }
    Object account = params.get("accountAddress");
    if (account == null) {
      account = params.get("rewardAccount");
    }
    Optional<Credential> rewardAccount = credentialOf(account);
    if (rewardAccount.isEmpty()) {
      return Optional.empty();
    }
    List<Credential> owners = new ArrayList<>();
    if (params.get("owners") instanceof List<?> list) {
      for (Object owner : list) {
        if (!(owner instanceof String hex)) {
          return Optional.empty();
        }
        owners.add(Credential.keyHash(HexFormat.of().parseHex(hex)));
      }
    }
    return Optional.of(
        new PoolParameters(
            pledge,
            cost,
            margin,
            rewardAccount.orElseThrow(),
            owners,
            List.of(),
            Optional.empty(),
            Optional.empty(),
            blsKeyOf(params.get("blsKey"))));
  }

  /**
   * The genesis {@code blsKey} object as the on-chain slot — {@code [bstr96, bstr48]}, or the
   * rc-2026w49 uncompressed {@code [bstr192, bstr96]} (cardano-ledger #6290) — or empty when the
   * field is absent or JSON {@code null}.
   *
   * <p>Shape: {@code instance ToJSON BlsKey} at cardano-ledger {@code 9df9f98c} {@code
   * StakePool.hs:505-515} ({@code blsPubKey}, {@code blsPossessionProof}).
   */
  private static Optional<byte[]> blsKeyOf(Object blsKey) {
    if (blsKey == null) {
      return Optional.empty();
    }
    if (!(blsKey instanceof Map<?, ?> key)) {
      throw new IllegalArgumentException("shelley-genesis: blsKey must be an object or null");
    }
    if (!(key.get("blsPubKey") instanceof String pubHex)
        || !(key.get("blsPossessionProof") instanceof String proofHex)) {
      throw new IllegalArgumentException(
          "shelley-genesis: blsKey needs string blsPubKey and blsPossessionProof");
    }
    return Optional.of(
        PoolParameters.encodeGenesisBlsKey(
            HexFormat.of().parseHex(pubHex), HexFormat.of().parseHex(proofHex)));
  }

  /** {@code {credential: {keyHash: hex}}} (or the spaced / script spellings), else empty. */
  private static Optional<Credential> credentialOf(Object account) {
    if (!(account instanceof Map<?, ?> a) || !(a.get("credential") instanceof Map<?, ?> c)) {
      return Optional.empty();
    }
    for (String key : List.of("keyHash", "key hash")) {
      if (c.get(key) instanceof String hex) {
        return Optional.of(Credential.keyHash(HexFormat.of().parseHex(hex)));
      }
    }
    for (String key : List.of("scriptHash", "script hash")) {
      if (c.get(key) instanceof String hex) {
        return Optional.of(Credential.scriptHash(HexFormat.of().parseHex(hex)));
      }
    }
    return Optional.empty();
  }

  /**
   * Total lovelace this genesis puts into circulation — {@code maxLovelaceSupply} minus the genesis
   * reserves.
   */
  public long totalInitialFunds() {
    long total = 0L;
    for (long coin : initialFunds.values()) {
      total = Math.addExact(total, coin);
    }
    return total;
  }

  /**
   * Pick the source for one block: the {@code extraConfig} injection when it carries data, else the
   * legacy block. See the class doc — this is {@code resolveInjectionSource} verbatim.
   */
  private static Map<?, ?> resolve(Map<?, ?> extraConfig, String name, Map<?, ?> legacy) {
    return resolve(extraConfig, name, legacy, null);
  }

  private static Map<?, ?> resolve(
      Map<?, ?> extraConfig, String name, Map<?, ?> legacy, Path genesisDirectory) {
    if (extraConfig == null || !legacy.isEmpty()) {
      return legacy; // X17: a populated legacy block is what the relays' release reads
    }
    String path = "extraConfig." + name;
    Map<?, ?> injection = optionalObject(extraConfig, name, path);
    if (injection == null) {
      return legacy; // NoInjection: the block is simply not declared under extraConfig
    }
    boolean fromFile = injection.get("file") != null;
    Map<?, ?> data = optionalObject(injection, "data", path + ".data");
    if (fromFile && data != null) {
      throw new IllegalArgumentException(
          "shelley-genesis: " + path + " cannot specify both \"file\" and \"data\"");
    }
    if (fromFile && genesisDirectory != null && name.equals("initialFunds")) {
      return injectedFundsFile(injection, injection.get("file"), genesisDirectory);
    }
    if (fromFile) {
      throw new IllegalArgumentException(
          "shelley-genesis: "
              + path
              + " uses external \"file\" injection, which bean does not read; inline the block"
              + " under \"data\" instead");
    }
    if (data == null) {
      return legacy; // NoInjection: an InjectionData object with neither "data" nor "file"
    }
    return data;
  }

  /**
   * The funds of an {@code InjectionFromFile} ({@code {"file": [segment, ...], "hash": "..."}}):
   * read beneath {@code genesisDirectory} and checked against the Blake2b-256 {@code "hash"}. The
   * same rules as {@code LedgerAccountingGenesisSeed.injectedFundsFile}, which this must stay in
   * step with: a path segment that is empty, {@code .}, {@code ..} or holds a separator is
   * refused, so the path cannot leave the directory.
   *
   * <p>Symlinks are not resolved or refused: the genesis directory and its entries are
   * operator-controlled input, so a link inside it is the operator's own choice. The Blake2b-256
   * {@code "hash"} still has to match the bytes read.
   */
  private static Map<?, ?> injectedFundsFile(
      Map<?, ?> injection, Object file, Path genesisDirectory) {
    String path = "extraConfig.initialFunds";
    if (!(file instanceof List<?> segments) || segments.isEmpty()) {
      throw new IllegalArgumentException(
          "shelley-genesis: " + path + ".file must be a list of path segments");
    }
    Path resolved = genesisDirectory;
    for (Object segment : segments) {
      if (!(segment instanceof String name)
          || name.isEmpty()
          || name.equals("..")
          || name.equals(".")
          || name.indexOf('/') >= 0
          || name.indexOf('\\') >= 0) {
        throw new IllegalArgumentException(
            "shelley-genesis: " + path + ".file has an unusable path segment: " + segment);
      }
      resolved = resolved.resolve(name);
    }
    if (!(injection.get("hash") instanceof String hashText)) {
      throw new IllegalArgumentException("shelley-genesis: " + path + ".file needs a \"hash\"");
    }
    byte[] expected;
    try {
      expected = HexFormat.of().parseHex(hashText);
    } catch (IllegalArgumentException notHex) {
      throw new IllegalArgumentException(
          "shelley-genesis: " + path + ".hash is not hexadecimal: " + hashText, notHex);
    }
    if (expected.length != 32) {
      throw new IllegalArgumentException(
          "shelley-genesis: " + path + ".hash is not 32 bytes: " + hashText);
    }
    byte[] content;
    try {
      content = Files.readAllBytes(resolved);
    } catch (IOException unreadable) {
      throw new IllegalArgumentException(
          "shelley-genesis: cannot read the initial funds file " + resolved, unreadable);
    }
    if (!Arrays.equals(expected, Blake2b.hash256(content))) {
      throw new IllegalArgumentException(
          "shelley-genesis: hash mismatch for the initial funds file " + resolved);
    }
    if (!(DiagnosticsJson.parse(new String(content, StandardCharsets.UTF_8))
        instanceof Map<?, ?> funds)) {
      throw new IllegalArgumentException(
          "shelley-genesis: initial funds file " + resolved + " must be a JSON object");
    }
    return funds;
  }

  /** {@code addressHex → coin}. A coin must be an exact integer; a float would round lovelace. */
  private static Map<String, Long> coins(Map<?, ?> funds) {
    Map<String, Long> out = new LinkedHashMap<>(funds.size());
    for (Map.Entry<?, ?> e : funds.entrySet()) {
      String address = String.valueOf(e.getKey());
      if (!(e.getValue() instanceof Long coin)) {
        throw new IllegalArgumentException(
            "shelley-genesis: initialFunds['" + address + "'] must be an exact integer coin");
      }
      out.put(address, coin);
    }
    return out;
  }

  /** {@code stakeKeyHashHex → poolIdHex}. */
  private static Map<String, String> poolIds(Map<?, ?> delegations) {
    Map<String, String> out = new LinkedHashMap<>(delegations.size());
    for (Map.Entry<?, ?> e : delegations.entrySet()) {
      String credential = String.valueOf(e.getKey());
      if (!(e.getValue() instanceof String poolId)) {
        throw new IllegalArgumentException(
            "shelley-genesis: the stake delegation of '" + credential + "' must be a pool id hex");
      }
      out.put(credential, poolId);
    }
    return out;
  }

  /**
   * {@code poolIdHex → vrfKeyHashHex}. A genesis pool without a readable {@code vrf} cannot be
   * leader-validated and would be dropped from the distribution — silently losing its σ — so it is
   * rejected here instead (upstream's {@code StakePoolParams} likewise requires the field). Every
   * other field is ignored here. {@link #stakePoolParameters} reads {@code blsKey}.
   */
  private static Map<String, String> vrfKeyHashes(Map<?, ?> pools) {
    Map<String, String> out = new LinkedHashMap<>(pools.size());
    for (Map.Entry<?, ?> e : pools.entrySet()) {
      String poolId = String.valueOf(e.getKey());
      if (!(e.getValue() instanceof Map<?, ?> params)) {
        throw new IllegalArgumentException(
            "shelley-genesis: the parameters of genesis pool '" + poolId + "' must be an object");
      }
      if (!(params.get("vrf") instanceof String vrfKeyHash)) {
        throw new IllegalArgumentException(
            "shelley-genesis: genesis pool '" + poolId + "' has no string 'vrf' key hash");
      }
      out.put(poolId, vrfKeyHash);
    }
    return out;
  }

  /** A JSON object at {@code key}, or {@code null} when absent/{@code null}; never a wrong type. */
  private static Map<?, ?> optionalObject(Map<?, ?> parent, String key, String path) {
    Object value = parent.get(key);
    if (value == null) {
      return null;
    }
    if (!(value instanceof Map<?, ?> object)) {
      throw new IllegalArgumentException("shelley-genesis: " + path + " must be a JSON object");
    }
    return object;
  }

  /** As {@link #optionalObject} but an absent block reads as empty — a legitimate genesis. */
  private static Map<?, ?> objectOrEmpty(Map<?, ?> parent, String key, String path) {
    Map<?, ?> object = optionalObject(parent, key, path);
    return object == null ? Map.of() : object;
  }

  private static <V> Map<String, V> ordered(Map<String, V> source) {
    return Collections.unmodifiableMap(new LinkedHashMap<>(source));
  }
}
