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
package com.zw3rk.bean.node.wallet;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.leios.LeiosPopDst;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.PoolRegistrationCert;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.leios.LeiosKeyRegistrationMain;
import com.zw3rk.bean.node.leios.LeiosOperatorBlsKey;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * {@code bean-wallet}: the offline certificate builder for (re-)registering the operator's pools on
 * a Dijkstra network.
 *
 * <pre>
 *   bean-wallet bls-registration-certificate (--pool-cert FILE | --pool-state-file FILE --pool-id HEX)
 *       [--current-params | --pending-params] --bls-skey-file FILE --out-file FILE
 *   bean-wallet pool-registration --cold-verification-key-file FILE --vrf-verification-key-file FILE
 *       --pledge LOVELACE --cost LOVELACE --margin NUM/DEN --reward-account HEX29
 *       --pool-owner HEX28 ... [--single-host-address IP PORT | --single-host-name DNS PORT] ...
 *       [--metadata-url URL --metadata-hash HEX32] [--bls-skey-file FILE] --out-file FILE
 *   bean-wallet stake-registration --stake-verification-key-file FILE --deposit LOVELACE --out-file FILE
 *   bean-wallet stake-delegation --stake-verification-key-file FILE --pool-id HEX --out-file FILE
 *   bean-wallet pool-registration-transaction --pool-cert-file FILE --tx-in TXID#IX=LOVELACE ...
 *       --funding-addr ADDR --min-fee-a N --min-fee-b N --ttl SLOT --payment-skey FILE
 *       --cold-skey FILE (--owner-skey FILE ... | --no-owner-witnesses) --out-file FILE
 *   bean-wallet verify --cert-file FILE
 *   bean-wallet pq-keygen --alg ALG [--kind payment|stake|cold|vote] [--seed-hex HEX |
 *       --entropy-hex HEX | --mnemonic-phrase PHRASE | --mnemonic-file FILE
 *       [--mnemonic-password PW]] [--account N] [--index N]] [--vrf-seed-hex HEX]
 *       --skey-out FILE --vkey-out FILE
 *   bean-wallet pq-address --type base|enterprise|reward [--payment-vkey-file FILE]
 *       [--stake-vkey-file FILE] [--network-id 0|1]
 *   bean-wallet pq-sign --tx-hash HEX32 --skey FILE ... --out-file FILE
 *   bean-wallet pq-opcert --cold-skey FILE (--kes-vkey-hex HEX32 | --kes-vkey-file FILE)
 *       --issue-counter N --kes-period N --out-file FILE
 * </pre>
 *
 * <p>The {@code pq-*} verbs accept {@code --profile iog|dingo} (default {@code dingo}): the
 * Dingo profile writes bursa CIP-0206 objects; the IOG profile writes raw ML-DSA-44 keys,
 * witnesses and certificates (and keys for {@code HashedCompactSum6KES(ML-DSA-44)} via {@code
 * pq-keygen --alg hashed-compact-sum6-kes-ml-dsa-44}).
 *
 * <p>Global flags, accepted anywhere: {@code --dijkstra-genesis FILE} or {@code --prototype
 * w49|w42} arm the Leios generation (the stock {@code main} otherwise runs as a NONE network).
 *
 * <p><b>What this builds.</b> Certificates — the parts of a transaction whose bytes are fixed by
 * the CDDL and whose BLS proof of possession only this operator's BLS key can generate. It does
 * <b>not</b> build or sign the surrounding transaction: those verbs print a certificate only (see
 * {@link LeiosKeyRegistrationMain} for the same boundary). {@code pool-registration-transaction}
 * is the separate step that wraps a finished certificate into a signed Dijkstra transaction from
 * explicit inputs and signing-key files ({@link PoolRegistrationTransactionVerb}). Splice the printed certificate into
 * a transaction whose witness set signs with the cold key.
 *
 * <p><b>Which generation.</b> The BLS key encoding is the network's: {@code [bstr96, bstr48]} below
 * W49, {@code [bstr192, bstr96]} at W49 (cardano-ledger <a
 * href="https://github.com/IntersectMBO/cardano-ledger/pull/6290">#6290</a>). The generation comes
 * from the armed {@link LeiosPrototype} (a {@code --leios} boot arms it from the network's {@code
 * dijkstra-genesis.json}); the stake/pool subcommands take no {@code --prototype} flag because they
 * only ever run against the armed node. {@code verify} reads the certificate's own shapes and names
 * the generation they belong to.
 *
 * <p><b>{@code bls-registration-certificate}.</b> The W49 counterpart of the tag-19 tool ({@code
 * bean-leios-key-cert}): upstream's {@code leios-main} line has no tag-19 certificate, so BLS
 * (re-)registration is a {@code pool_registration_cert} carrying the verified uncompressed {@code
 * bls_key} — mirroring {@code cardano-cli transaction bls-registration-certificate} (cardano-cli <a
 * href="https://github.com/IntersectMBO/cardano-cli/pull/1478">#1478</a>), which keeps the pool's
 * parameters and replaces only its BLS key. {@code --pool-cert} reads the pool's current
 * registration certificate (the offline path); {@code --pool-state-file} reads a {@code query
 * pool-state} JSON dump and takes the {@code current} (default) or {@code pending} parameters (the
 * online path, cardano-cli <a
 * href="https://github.com/IntersectMBO/cardano-cli/pull/1490">#1490</a>).
 */
public final class WalletCliMain {

  private WalletCliMain() {}

  private static final HexFormat HEX = HexFormat.of();

  public static void main(String[] args) throws IOException {
    int status = run(args, System.out, System.err);
    if (status != 0) {
      System.exit(status);
    }
  }

  /** The whole command, with its streams injected so a test can read what an operator would see. */
  public static int run(String[] args, PrintStream out, PrintStream err) throws IOException {
    if (args.length == 0) {
      return usage(err, "a subcommand is required");
    }
    try {
      args = armGeneration(args);
      if (args.length == 0) {
        return usage(err, "a subcommand is required");
      }
      return switch (args[0]) {
        case "bls-registration-certificate" ->
            blsRegistrationCertificate(List.of(args).subList(1, args.length), out, err);
        case "pool-registration" ->
            poolRegistration(List.of(args).subList(1, args.length), out, err);
        case "stake-registration" ->
            stakeRegistration(List.of(args).subList(1, args.length), out, err);
        case "stake-delegation" -> stakeDelegation(List.of(args).subList(1, args.length), out, err);
        case "pool-registration-transaction" ->
            PoolRegistrationTransactionVerb.run(List.of(args).subList(1, args.length), out, err);
        case "verify" -> verify(List.of(args).subList(1, args.length), out, err);
        case "pq-keygen" -> PqWalletKeys.keygen(List.of(args).subList(1, args.length), out, err);
        case "pq-address" -> PqWalletKeys.address(List.of(args).subList(1, args.length), out, err);
        case "pq-sign" -> PqWalletKeys.sign(List.of(args).subList(1, args.length), out, err);
        case "pq-opcert" -> PqWalletKeys.opcert(List.of(args).subList(1, args.length), out, err);
        default -> usage(err, "unknown subcommand: " + args[0]);
      };
    } catch (FlagSyntaxException badFlag) {
      return usage(err, badFlag.getMessage());
    } catch (IllegalStateException conflictingGeneration) {
      // LeiosPrototype.arm refuses to re-arm a different generation: report, do not trace.
      err.println("error: " + conflictingGeneration.getMessage());
      return 2;
    }
  }

  /**
   * Arm the Leios generation from the global flags and return the remaining arguments. The stock
   * {@code main} never armed one, so {@code pool-registration} / {@code
   * bls-registration-certificate} / {@code verify} answered as a NONE network ("arm W49 first").
   * {@code --dijkstra-genesis FILE} arms what the network's own genesis declares; {@code
   * --prototype w49|w42} arms it by name. Both are optional: an already armed process (a test, an
   * embedding node) is left as it is, and a conflicting request is refused by {@code arm}.
   */
  private static String[] armGeneration(String[] args) throws IOException {
    List<String> rest = new ArrayList<>();
    for (int i = 0; i < args.length; i++) {
      switch (args[i]) {
        case "--dijkstra-genesis" -> {
          if (++i >= args.length) {
            throw new FlagSyntaxException("--dijkstra-genesis needs a file");
          }
          LeiosPrototype.arm(
              com.zw3rk.bean.node.genesis.DijkstraGenesis.parse(
                      Files.readString(Path.of(args[i]), StandardCharsets.UTF_8))
                  .prototype());
        }
        case "--prototype" -> {
          if (++i >= args.length) {
            throw new FlagSyntaxException("--prototype needs w49 or w42");
          }
          switch (args[i].toLowerCase(Locale.ROOT)) {
            case "w49" -> LeiosPrototype.arm(LeiosPrototype.W49);
            case "w42" -> LeiosPrototype.arm(LeiosPrototype.W42);
            default -> throw new FlagSyntaxException("--prototype needs w49 or w42");
          }
        }
        default -> rest.add(args[i]);
      }
    }
    return rest.toArray(new String[0]);
  }

  // ---- bls-registration-certificate ---------------------------------------------------

  /**
   * Build a W49 pool re-registration certificate carrying the operator's verified uncompressed
   * {@code bls_key}. The base parameters come from {@code --pool-cert} (the pool's current
   * registration certificate, the offline path) or from {@code --pool-state-file} (a {@code query
   * pool-state} JSON dump, the online path) with {@code --pool-id} selecting the pool and {@code
   * --pending-params} selecting its future parameters instead of its current ones.
   */
  static int blsRegistrationCertificate(List<String> args, PrintStream out, PrintStream err)
      throws IOException {
    Path poolCert = null;
    Path poolStateFile = null;
    String poolIdHex = null;
    boolean pendingParams = false;
    Path blsSkeyFile = null;
    Path outFile = null;
    int networkId = 0;
    for (int i = 0; i < args.size(); i++) {
      switch (args.get(i)) {
        case "--pool-cert" -> poolCert = nextPath(args, ++i, "--pool-cert");
        case "--pool-state-file" -> poolStateFile = nextPath(args, ++i, "--pool-state-file");
        case "--pool-id" -> {
          if (++i >= args.size()) {
            return usage(err, "--pool-id needs a 28-byte pool key hash in hex");
          }
          poolIdHex = args.get(i);
        }
        case "--current-params" -> pendingParams = false;
        case "--pending-params" -> pendingParams = true;
        case "--bls-skey-file" -> blsSkeyFile = nextPath(args, ++i, "--bls-skey-file");
        case "--out-file" -> outFile = nextPath(args, ++i, "--out-file");
        case "--network-id" -> {
          if (++i >= args.size()) {
            return usage(err, "--network-id needs 0 (testnet) or 1 (mainnet)");
          }
          if (!args.get(i).equals("0") && !args.get(i).equals("1")) {
            return usage(err, "--network-id needs 0 (testnet) or 1 (mainnet)");
          }
          networkId = Integer.parseInt(args.get(i));
        }
        default -> {
          return usage(err, "unknown bls-registration-certificate flag: " + args.get(i));
        }
      }
    }
    if (blsSkeyFile == null) {
      return usage(err, "--bls-skey-file is required");
    }
    if (outFile == null) {
      return usage(err, "--out-file is required");
    }
    PoolRegistrationCert base;
    if (poolCert != null && poolStateFile == null) {
      base = readPoolCertFile(poolCert, networkId, err);
      if (base == null) {
        return 2;
      }
      if (poolIdHex != null) {
        byte[] want = parseHex(err, poolIdHex, 28, "--pool-id");
        if (want == null) {
          return 2;
        }
        if (!java.util.Arrays.equals(want, base.poolId())) {
          return usage(
              err,
              "--pool-id does not match the pool of --pool-cert ("
                  + HEX.formatHex(base.poolId())
                  + ")");
        }
      }
    } else if (poolStateFile != null && poolCert == null) {
      if (poolIdHex == null) {
        return usage(err, "--pool-state-file needs --pool-id to select the pool");
      }
      base = poolParamsFromStateFile(poolStateFile, poolIdHex, pendingParams, networkId, err);
      if (base == null) {
        return 2;
      }
    } else {
      return usage(err, "exactly one of --pool-cert and --pool-state-file is required");
    }
    LeiosOperatorBlsKey operator = LeiosOperatorBlsKey.loadFile(blsSkeyFile);
    LeiosPrototype generation = LeiosPrototype.active();
    PoolRegistrationCert reRegistration;
    if (generation.atLeast(LeiosPrototype.W49)) {
      // The proof is verified before encoding (verifiedBlsSlotW49 throws on a bad proof), so an
      // unverifiable key cannot reach the certificate.
      reRegistration = operator.poolReRegistrationW49(base);
    } else {
      return usage(
          err,
          "the armed generation is "
              + generation
              + ": bls-registration-certificate builds the W49 pool re-registration"
              + " (uncompressed bls_key). For a W42 network use bean-leios-key-cert (tag 19).");
    }
    byte[] encoded = reRegistration.encode();
    writeCertEnvelope(outFile, encoded, "W49 pool re-registration with uncompressed bls_key");
    out.println("pool " + HEX.formatHex(reRegistration.poolId()));
    out.println("bls_pubkey " + HEX.formatHex(operator.verificationKeyW49()));
    out.println("certificate " + HEX.formatHex(encoded));
    return 0;
  }

  /**
   * Decode a pool registration certificate file: a {@code Certificate} TextEnvelope holding the
   * {@code pool_registration_cert} CBOR (what {@code cardano-cli} and this wallet write), of the
   * network's generation. The single cert is wrapped in a one-element array so the ledger's own
   * {@code decodeCertificates} reads it — the wallet never re-parses {@code pool_params}.
   */
  static PoolRegistrationCert readPoolCertFile(Path poolCert, int networkId, PrintStream err) {
    byte[] cert;
    try {
      cert = TextEnvelopes.certBytes(poolCert);
    } catch (IOException unreadable) {
      err.println("error: " + unreadable.getMessage());
      return null;
    }
    byte[] wrapped = new byte[cert.length + 1];
    wrapped[0] = (byte) 0x81;
    System.arraycopy(cert, 0, wrapped, 1, cert.length);
    com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts certs;
    try {
      certs =
          com.zw3rk.bean.ledger.conway.StakeDelegationCerts.decodeCertificates(
              new CborReader(java.lang.foreign.MemorySegment.ofArray(wrapped)));
    } catch (RuntimeException malformed) {
      err.println("error: --pool-cert does not decode: " + malformed.getMessage());
      return null;
    }
    if (certs.poolRegistrations().size() != 1) {
      err.println("error: --pool-cert holds no pool_registration_cert");
      return null;
    }
    try {
      return PoolRegistrationCert.from(certs.poolRegistrations().get(0), networkId);
    } catch (RuntimeException malformed) {
      err.println("error: --pool-cert parameters do not decode: " + malformed.getMessage());
      return null;
    }
  }

  /**
   * Read {@code base} pool parameters from a {@code cardano-cli query pool-state} JSON dump
   * (cardano-cli #1490): {@code {"<poolIdHex>": {cost, pledge, margin, vrf, owners, relays,
   * metadata, accountId, blsKey(state), futureStakePoolParams: {... | null}, ...}}}. The current
   * set is the pool object's own fields; the pending set is {@code futureStakePoolParams} (with its
   * {@code accountAddress} reward account and its own {@code blsKey}, which the wallet replaces and
   * otherwise ignores).
   *
   * @param defaultNetworkId the reward-account network nibble when the dump does not name one (the
   *     current set's {@code accountId} carries no network; the future set's {@code accountAddress}
   *     does)
   */
  static PoolRegistrationCert poolParamsFromStateFile(
      Path poolStateFile,
      String poolIdHex,
      boolean pendingParams,
      int defaultNetworkId,
      PrintStream err) {
    String json;
    try {
      json = Files.readString(poolStateFile, StandardCharsets.UTF_8);
    } catch (IOException unreadable) {
      err.println("error: cannot read --pool-state-file: " + unreadable.getMessage());
      return null;
    }
    Map<String, Object> pool;
    try {
      pool =
          Json.object(
              Json.object(Json.parse(json), "pool-state").get(poolIdHex.toLowerCase(Locale.ROOT)),
              "pool " + poolIdHex);
    } catch (RuntimeException malformed) {
      err.println("error: --pool-state-file has no pool " + poolIdHex + ": " + malformed);
      return null;
    }
    if (pool == null) {
      err.println("error: --pool-state-file has no pool " + poolIdHex);
      return null;
    }
    try {
      return poolParamsFromStateJson(poolIdHex, pool, pendingParams, defaultNetworkId);
    } catch (RuntimeException malformed) {
      err.println("error: --pool-state-file parameters do not decode: " + malformed.getMessage());
      return null;
    }
  }

  private static PoolRegistrationCert poolParamsFromStateJson(
      String poolIdHex, Map<String, Object> pool, boolean pendingParams, int defaultNetworkId) {
    Object future = pool.get("futureStakePoolParams");
    if (pendingParams && future == null) {
      throw new IllegalArgumentException("pool has no futureStakePoolParams");
    }
    Map<String, Object> params =
        pendingParams ? Json.object(future, "futureStakePoolParams") : pool;
    byte[] poolId = HEX.parseHex(poolIdHex.toLowerCase(Locale.ROOT));
    if (poolId.length != 28) {
      throw new IllegalArgumentException("--pool-id must be a 28-byte pool key hash in hex");
    }
    byte[] vrfKeyHash = HEX.parseHex(Json.string(params.get("vrf"), "vrf"));
    long pledge = Json.number(params.get("pledge"), "pledge").longValueExact();
    long cost = Json.number(params.get("cost"), "cost").longValueExact();
    Ratio margin = decimalMargin(Json.number(params.get("margin"), "margin"));
    Credential rewardAccount;
    int networkId = defaultNetworkId;
    if (pendingParams) {
      Map<String, Object> accountAddress =
          Json.object(params.get("accountAddress"), "accountAddress");
      Map<String, Object> credential = Json.object(accountAddress.get("credential"), "credential");
      byte[] hash = HEX.parseHex(Json.string(credential.get("keyHash"), "keyHash"));
      rewardAccount = Credential.keyHash(hash);
      networkId = networkName(Json.string(accountAddress.get("network"), "network"));
    } else {
      Map<String, Object> accountId = Json.object(pool.get("accountId"), "accountId");
      byte[] hash = HEX.parseHex(Json.string(accountId.get("keyHash"), "keyHash"));
      rewardAccount = Credential.keyHash(hash);
    }
    List<Credential> owners = new ArrayList<>();
    for (Object owner : Json.array(params.get("owners"), "owners")) {
      owners.add(Credential.keyHash(HEX.parseHex(Json.string(owner, "owner"))));
    }
    byte[] relays = relaysFromStateJson(Json.array(params.get("relays"), "relays"));
    Optional<byte[]> metadata = metadataFromStateJson(params.get("metadata"));
    return new PoolRegistrationCert(
        poolId,
        vrfKeyHash,
        Optional.empty(),
        pledge,
        cost,
        margin,
        rewardAccount,
        networkId,
        owners,
        relays,
        metadata);
  }

  private static Ratio decimalMargin(java.math.BigDecimal margin) {
    if (margin.signum() < 0 || margin.compareTo(java.math.BigDecimal.ONE) > 0) {
      throw new IllegalArgumentException("margin must be a unit interval, not " + margin);
    }
    // Exact decimal (0.05, not 0.05000000000000000277): unscaled / 10^scale, reduced.
    java.math.BigInteger num = margin.unscaledValue();
    java.math.BigInteger den = java.math.BigInteger.TEN.pow(margin.scale());
    java.math.BigInteger gcd = num.gcd(den);
    return new Ratio(num.divide(gcd), den.divide(gcd));
  }

  private static int networkName(String network) {
    return switch (network) {
      case "Testnet" -> 0;
      case "Mainnet" -> 1;
      default -> throw new IllegalArgumentException("unknown network: " + network);
    };
  }

  private static byte[] relaysFromStateJson(List<Object> relays) {
    CborWriter w = new CborWriter().writeArrayHeader(relays.size());
    for (Object relay : relays) {
      Map<String, Object> entry = Json.object(relay, "relay");
      if (entry.size() != 1) {
        throw new IllegalArgumentException("relay has one variant, not " + entry.keySet());
      }
      String variant = entry.keySet().iterator().next();
      Map<String, Object> fields = Json.object(entry.get(variant), variant);
      switch (variant) {
        case "single host address" -> {
          Object v4 = fields.get("IPv4");
          Object v6 = fields.get("IPv6");
          // dijkstra.cddl:504 single_host_addr = (0, port / nil, ipv4 / nil, ipv6 / nil).
          // A dual-stack entry is emitted as written (both halves); single-stack as one half.
          long port = port(fields.get("port"));
          w.writeArrayHeader(4).writeUInt(0).writeUInt(port);
          if (v4 == null) {
            w.writeNull();
          } else {
            w.writeBytes(ipv4(v4.toString()));
          }
          if (v6 == null) {
            w.writeNull();
          } else {
            w.writeBytes(ipv6(v6.toString()));
          }
        }
        case "single host name" ->
            w.writeArrayHeader(3)
                .writeUInt(1)
                .writeUInt(port(fields.get("port")))
                .writeText(Json.string(fields.get("dnsName"), "dnsName"));
        case "multi host name" ->
            w.writeArrayHeader(2)
                .writeUInt(2)
                .writeText(Json.string(fields.get("dnsName"), "dnsName"));
        default -> throw new IllegalArgumentException("unknown relay variant: " + variant);
      }
    }
    return w.toByteArray();
  }

  private static long port(Object port) {
    if (port == null) {
      throw new IllegalArgumentException("relay port is missing (port / nil)");
    }
    long value = Json.number(port, "port").longValueExact();
    if (value < 0 || value > 65535) {
      throw new IllegalArgumentException("relay port is 0..65535, not " + value);
    }
    return value;
  }

  private static byte[] ipv4(String address) {
    String[] parts = address.split("\\.", -1);
    if (parts.length != 4) {
      throw new IllegalArgumentException("not an IPv4 address: " + address);
    }
    byte[] out = new byte[4];
    for (int i = 0; i < 4; i++) {
      int octet = Integer.parseInt(parts[i]);
      if (octet < 0 || octet > 255) {
        throw new IllegalArgumentException("not an IPv4 address: " + address);
      }
      out[i] = (byte) octet;
    }
    return out;
  }

  private static byte[] ipv6(String address) {
    try {
      byte[] raw = java.net.InetAddress.getByName(address).getAddress();
      if (raw.length != 16) {
        throw new IllegalArgumentException("not an IPv6 address: " + address);
      }
      return raw;
    } catch (java.net.UnknownHostException unknown) {
      throw new IllegalArgumentException("not an IPv6 address: " + address);
    }
  }

  private static Optional<byte[]> metadataFromStateJson(Object metadata) {
    if (metadata == null) {
      return Optional.empty();
    }
    Map<String, Object> meta = Json.object(metadata, "metadata");
    byte[] hash = HEX.parseHex(Json.string(meta.get("hash"), "hash"));
    if (hash.length != 32) {
      throw new IllegalArgumentException("metadata hash must be 32 bytes");
    }
    String url = Json.string(meta.get("url"), "url");
    return Optional.of(
        new CborWriter().writeArrayHeader(2).writeText(url).writeBytes(hash).toByteArray());
  }

  // ---- pool-registration --------------------------------------------------------------

  /**
   * Build a fresh {@code pool_registration_cert} (tag 3, {@code dijkstra.cddl:469} {@code
   * pool_registration_cert = (3, pool_params)}). The BLS slot is the verified W49 {@code bls_key}
   * when {@code --bls-skey-file} is given (W49 only); without it the registration carries no key
   * and the pool is seated keyless. The cold and VRF keys are read from cardano-cli verification
   * key envelopes and hashed (pool id = blake2b-224, VRF key hash = blake2b-256).
   */
  static int poolRegistration(List<String> args, PrintStream out, PrintStream err)
      throws IOException {
    Path coldVkeyFile = null;
    String poolIdHex = null;
    Path vrfVkeyFile = null;
    String vrfKeyHashHex = null;
    Long pledge = null;
    Long cost = null;
    String margin = null;
    String rewardAccountHex = null;
    List<String> ownerHexes = new ArrayList<>();
    List<String> relaySpecs = new ArrayList<>();
    String metadataUrl = null;
    String metadataHashHex = null;
    Path blsSkeyFile = null;
    Path outFile = null;
    for (int i = 0; i < args.size(); i++) {
      switch (args.get(i)) {
        case "--cold-verification-key-file" ->
            coldVkeyFile = nextPath(args, ++i, "--cold-verification-key-file");
        case "--pool-id" -> {
          if (++i >= args.size()) {
            return usage(err, "--pool-id needs a 28-byte pool key hash in hex");
          }
          poolIdHex = args.get(i);
        }
        case "--vrf-verification-key-file" ->
            vrfVkeyFile = nextPath(args, ++i, "--vrf-verification-key-file");
        case "--vrf-key-hash" -> {
          if (++i >= args.size()) {
            return usage(err, "--vrf-key-hash needs a 32-byte VRF key hash in hex");
          }
          vrfKeyHashHex = args.get(i);
        }
        case "--pledge" -> pledge = nextCoin(args, ++i, "--pledge", err);
        case "--cost" -> cost = nextCoin(args, ++i, "--cost", err);
        case "--margin" -> {
          if (++i >= args.size()) {
            return usage(err, "--margin needs NUM/DEN");
          }
          margin = args.get(i);
        }
        case "--reward-account" -> {
          if (++i >= args.size()) {
            return usage(err, "--reward-account needs a 29-byte reward account in hex");
          }
          rewardAccountHex = args.get(i);
        }
        case "--pool-owner" -> {
          if (++i >= args.size()) {
            return usage(err, "--pool-owner needs a 28-byte owner key hash in hex");
          }
          ownerHexes.add(args.get(i));
        }
        case "--single-host-address", "--single-host-name" -> {
          if (++i >= args.size()) {
            return usage(err, args.get(i - 1) + " needs HOST PORT");
          }
          relaySpecs.add(args.get(i - 1) + " " + args.get(i));
        }
        case "--metadata-url" -> {
          if (++i >= args.size()) {
            return usage(err, "--metadata-url needs a URL");
          }
          metadataUrl = args.get(i);
        }
        case "--metadata-hash" -> {
          if (++i >= args.size()) {
            return usage(err, "--metadata-hash needs a 32-byte hash in hex");
          }
          metadataHashHex = args.get(i);
        }
        case "--bls-skey-file" -> blsSkeyFile = nextPath(args, ++i, "--bls-skey-file");
        case "--out-file" -> outFile = nextPath(args, ++i, "--out-file");
        default -> {
          return usage(err, "unknown pool-registration flag: " + args.get(i));
        }
      }
      if (pledge != null && pledge < 0) {
        return usage(err, "--pledge is coin (non-negative)");
      }
      if (cost != null && cost < 0) {
        return usage(err, "--cost is coin (non-negative)");
      }
    }
    byte[] poolId = resolvePoolId(coldVkeyFile, poolIdHex, err);
    if (poolId == null) {
      return 2;
    }
    byte[] vrfKeyHash = resolveVrfKeyHash(vrfVkeyFile, vrfKeyHashHex, err);
    if (vrfKeyHash == null) {
      return 2;
    }
    if (pledge == null) {
      return usage(err, "--pledge is required");
    }
    if (cost == null) {
      return usage(err, "--cost is required");
    }
    Ratio marginRatio = parseMargin(margin, err);
    if (marginRatio == null) {
      return 2;
    }
    if (rewardAccountHex == null) {
      return usage(err, "--reward-account is required");
    }
    byte[] rewardAccount = parseHex(err, rewardAccountHex, 29, "--reward-account");
    if (rewardAccount == null) {
      return 2;
    }
    List<Credential> owners = new ArrayList<>();
    for (String ownerHex : ownerHexes) {
      byte[] ownerHash = parseHex(err, ownerHex, 28, "--pool-owner");
      if (ownerHash == null) {
        return 2;
      }
      owners.add(Credential.keyHash(ownerHash));
    }
    byte[] relays = encodeRelays(relaySpecs, err);
    if (relays == null) {
      return 2;
    }
    Optional<byte[]> metadata = encodeMetadata(metadataUrl, metadataHashHex, err);
    if (metadata == null && (metadataUrl != null || metadataHashHex != null)) {
      return 2;
    }
    if (outFile == null) {
      return usage(err, "--out-file is required");
    }
    Optional<byte[]> leiosKey = Optional.empty();
    if (blsSkeyFile != null) {
      if (!LeiosPrototype.active().atLeast(LeiosPrototype.W49)) {
        return usage(
            err,
            "--bls-skey-file on a "
                + LeiosPrototype.active()
                + " network: fresh W49 pool registrations carry the uncompressed bls_key;"
                + " arm W49 first.");
      }
      LeiosOperatorBlsKey operator = LeiosOperatorBlsKey.loadFile(blsSkeyFile);
      leiosKey = Optional.of(operator.blsKeyRegistrationSlotW49());
    }
    Credential rewardCredential = parseRewardAccount(rewardAccount, err);
    if (rewardCredential == null) {
      return 2;
    }
    PoolRegistrationCert cert =
        new PoolRegistrationCert(
            poolId,
            vrfKeyHash,
            leiosKey,
            pledge,
            cost,
            marginRatio,
            rewardCredential,
            rewardAccount[0] & 0x0F,
            owners,
            relays,
            metadata);
    byte[] encoded = cert.encode();
    writeCertEnvelope(outFile, encoded, "Pool registration certificate");
    out.println("pool " + HEX.formatHex(poolId));
    out.println("certificate " + HEX.formatHex(encoded));
    return 0;
  }

  // ---- stake-registration / stake-delegation --------------------------------------------

  /**
   * Build a {@code account_registration_deposit_cert} (tag 7, {@code (7, stake_credential, coin)},
   * {@code dijkstra.cddl:528}) from a cardano-cli stake verification key envelope. The credential
   * is the key hash (blake2b-224 of the 32-byte ed25519 verification key), which is what the
   * envelope's raw bytes hash to — never a script.
   */
  static int stakeRegistration(List<String> args, PrintStream out, PrintStream err)
      throws IOException {
    Path stakeVkeyFile = null;
    Long deposit = null;
    Path outFile = null;
    for (int i = 0; i < args.size(); i++) {
      switch (args.get(i)) {
        case "--stake-verification-key-file" ->
            stakeVkeyFile = nextPath(args, ++i, "--stake-verification-key-file");
        case "--deposit" -> deposit = nextCoin(args, ++i, "--deposit", err);
        case "--out-file" -> outFile = nextPath(args, ++i, "--out-file");
        default -> {
          return usage(err, "unknown stake-registration flag: " + args.get(i));
        }
      }
    }
    if (stakeVkeyFile == null) {
      return usage(err, "--stake-verification-key-file is required");
    }
    if (deposit == null) {
      return usage(err, "--deposit is required");
    }
    if (deposit < 0) {
      return usage(err, "--deposit is coin (non-negative)");
    }
    if (outFile == null) {
      return usage(err, "--out-file is required");
    }
    byte[] stakeKeyHash = stakeKeyHash(stakeVkeyFile, err);
    if (stakeKeyHash == null) {
      return 2;
    }
    byte[] encoded =
        new CborWriter()
            .writeArrayHeader(3)
            .writeUInt(7)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(stakeKeyHash)
            .writeInteger(java.math.BigInteger.valueOf(deposit))
            .toByteArray();
    writeCertEnvelope(outFile, encoded, "Stake address registration certificate");
    out.println("stake " + HEX.formatHex(stakeKeyHash));
    out.println("certificate " + HEX.formatHex(encoded));
    return 0;
  }

  /**
   * Build a {@code delegation_to_stake_pool_cert} (tag 2, {@code (2, stake_credential,
   * pool_keyhash)}, {@code dijkstra.cddl} {@code delegation_to_stake_pool_cert}).
   */
  static int stakeDelegation(List<String> args, PrintStream out, PrintStream err)
      throws IOException {
    Path stakeVkeyFile = null;
    String poolIdHex = null;
    Path outFile = null;
    for (int i = 0; i < args.size(); i++) {
      switch (args.get(i)) {
        case "--stake-verification-key-file" ->
            stakeVkeyFile = nextPath(args, ++i, "--stake-verification-key-file");
        case "--pool-id" -> {
          if (++i >= args.size()) {
            return usage(err, "--pool-id needs a 28-byte pool key hash in hex");
          }
          poolIdHex = args.get(i);
        }
        case "--out-file" -> outFile = nextPath(args, ++i, "--out-file");
        default -> {
          return usage(err, "unknown stake-delegation flag: " + args.get(i));
        }
      }
    }
    if (stakeVkeyFile == null) {
      return usage(err, "--stake-verification-key-file is required");
    }
    if (poolIdHex == null) {
      return usage(err, "--pool-id is required");
    }
    if (outFile == null) {
      return usage(err, "--out-file is required");
    }
    byte[] stakeKeyHash = stakeKeyHash(stakeVkeyFile, err);
    if (stakeKeyHash == null) {
      return 2;
    }
    byte[] poolId = parseHex(err, poolIdHex, 28, "--pool-id");
    if (poolId == null) {
      return 2;
    }
    byte[] encoded =
        new CborWriter()
            .writeArrayHeader(3)
            .writeUInt(2)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(stakeKeyHash)
            .writeBytes(poolId)
            .toByteArray();
    writeCertEnvelope(outFile, encoded, "Stake address delegation certificate");
    out.println("stake " + HEX.formatHex(stakeKeyHash));
    out.println("pool " + HEX.formatHex(poolId));
    out.println("certificate " + HEX.formatHex(encoded));
    return 0;
  }

  // ---- verify ---------------------------------------------------------------------------

  /**
   * Check a certificate file (a {@code Certificate} TextEnvelope): structural decode, then — for a
   * pool registration carrying a {@code bls_key} — the proof of possession against the key, in the
   * certificate's own generation shapes. Prints the pool, the key, and whether the proof verifies.
   * Never writes.
   */
  static int verify(List<String> args, PrintStream out, PrintStream err) throws IOException {
    Path certFile = null;
    for (int i = 0; i < args.size(); i++) {
      switch (args.get(i)) {
        case "--cert-file" -> certFile = nextPath(args, ++i, "--cert-file");
        default -> {
          return usage(err, "unknown verify flag: " + args.get(i));
        }
      }
    }
    if (certFile == null) {
      return usage(err, "--cert-file is required");
    }
    byte[] cert;
    try {
      cert = TextEnvelopes.certBytes(certFile);
    } catch (IOException unreadable) {
      err.println("error: " + unreadable.getMessage());
      return 2;
    }
    byte[] wrapped = new byte[cert.length + 1];
    wrapped[0] = (byte) 0x81;
    System.arraycopy(cert, 0, wrapped, 1, cert.length);
    com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts certs;
    try {
      certs =
          com.zw3rk.bean.ledger.conway.StakeDelegationCerts.decodeCertificates(
              new CborReader(MemorySegment.ofArray(wrapped)));
    } catch (RuntimeException malformed) {
      err.println("error: not a pool_registration_cert: " + malformed.getMessage());
      return 2;
    }
    if (certs.poolRegistrations().size() != 1) {
      err.println("error: not a pool_registration_cert");
      return 2;
    }
    com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration registration =
        certs.poolRegistrations().get(0);
    out.println("pool " + HEX.formatHex(registration.poolId()));
    Optional<PoolParameters.BlsKey> key = registration.params().blsKey();
    if (key.isEmpty()) {
      out.println("bls_key absent (keyless seat)");
      return 0;
    }
    byte[] pub = key.get().publicKey();
    byte[] proof = key.get().possessionProof();
    out.println("bls_pubkey " + HEX.formatHex(pub));
    boolean w49 =
        pub.length == PoolParameters.W49_BLS_PUBKEY_SIZE
            && proof.length == PoolParameters.W49_BLS_POSSESSION_PROOF_SIZE;
    BlsVote.PopDst dst = LeiosPopDst.forPrototype(LeiosPrototype.active());
    boolean verifies =
        w49
            ? BlsVote.verifyPossessionProofW49(pub, proof, dst)
            : BlsVote.verifyPossessionProof(pub, proof, dst);
    out.println(w49 ? "generation W49 (uncompressed bls_key)" : "generation W42 (compressed key)");
    out.println(
        verifies ? "proof VERIFIES" : "proof DOES NOT VERIFY (BlsKeyInvalidProofOfPossession)");
    return verifies ? 0 : 3;
  }

  // ---- helpers ----------------------------------------------------------------------------

  private static int usage(PrintStream err, String problem) {
    err.println("error: " + problem);
    err.println(
        "usage: bean-wallet <bls-registration-certificate|pool-registration|"
            + "stake-registration|stake-delegation|pool-registration-transaction|verify|"
            + "pq-keygen|pq-address|pq-sign|pq-opcert> [flags]"
            + " (global: --dijkstra-genesis FILE | --prototype w49|w42)");
    return 2;
  }

  private static Path nextPath(List<String> args, int i, String flag) {
    if (i >= args.size()) {
      throw new FlagSyntaxException(flag + " needs a file");
    }
    return Path.of(args.get(i));
  }

  /** A flag without its argument: reported as usage, never as a stack trace. */
  private static final class FlagSyntaxException extends RuntimeException {
    FlagSyntaxException(String message) {
      super(message);
    }
  }

  private static Long nextCoin(List<String> args, int i, String flag, PrintStream err) {
    if (i >= args.size()) {
      err.println("error: " + flag + " needs a lovelace amount");
      return null;
    }
    try {
      return Long.parseUnsignedLong(args.get(i));
    } catch (NumberFormatException notCoin) {
      err.println("error: " + flag + " is coin (non-negative integer), not " + args.get(i));
      return -1L;
    }
  }

  private static byte[] parseHex(PrintStream err, String hex, int expected, String flag) {
    byte[] bytes;
    try {
      bytes = HEX.parseHex(hex.trim().toLowerCase(Locale.ROOT));
    } catch (IllegalArgumentException notHex) {
      err.println("error: " + flag + " is not hex: " + hex);
      return null;
    }
    if (bytes.length != expected) {
      err.println("error: " + flag + " must be " + expected + " bytes, got " + bytes.length);
      return null;
    }
    return bytes;
  }

  private static Ratio parseMargin(String margin, PrintStream err) {
    if (margin == null) {
      err.println("error: --margin is required (NUM/DEN, a unit interval)");
      return null;
    }
    String[] parts = margin.split("/", -1);
    if (parts.length != 2) {
      err.println("error: --margin needs NUM/DEN, not " + margin);
      return null;
    }
    try {
      long num = Long.parseLong(parts[0].trim());
      long den = Long.parseLong(parts[1].trim());
      if (num < 0 || den <= 0 || num > den) {
        err.println("error: --margin must be a unit interval 0 <= NUM <= DEN, not " + margin);
        return null;
      }
      return new Ratio(java.math.BigInteger.valueOf(num), java.math.BigInteger.valueOf(den));
    } catch (NumberFormatException notNumbers) {
      err.println("error: --margin needs NUM/DEN, not " + margin);
      return null;
    }
  }

  private static Credential parseRewardAccount(byte[] rewardAccount, PrintStream err) {
    int header = rewardAccount[0] & 0xFF;
    int type = header >> 4;
    byte[] hash = java.util.Arrays.copyOfRange(rewardAccount, 1, 29);
    return switch (type) {
      case 0xE -> Credential.keyHash(hash);
      case 0xF -> Credential.scriptHash(hash);
      default -> {
        err.println(
            "error: --reward-account must be a keyhash (0xEe...) or scripthash (0xFe...)"
                + " reward account, not header 0x"
                + Integer.toHexString(header));
        yield null;
      }
    };
  }

  private static byte[] resolvePoolId(Path coldVkeyFile, String poolIdHex, PrintStream err)
      throws IOException {
    if (coldVkeyFile != null && poolIdHex != null) {
      err.println("error: --cold-verification-key-file and --pool-id are exclusive");
      return null;
    }
    if (coldVkeyFile != null) {
      byte[] coldVkey = TextEnvelopes.keyBytes(coldVkeyFile, "cold-verification-key", 32);
      return Blake2b.hash224(coldVkey);
    }
    if (poolIdHex != null) {
      return parseHex(err, poolIdHex, 28, "--pool-id");
    }
    err.println("error: one of --cold-verification-key-file and --pool-id is required");
    return null;
  }

  private static byte[] resolveVrfKeyHash(Path vrfVkeyFile, String vrfKeyHashHex, PrintStream err)
      throws IOException {
    if (vrfVkeyFile != null && vrfKeyHashHex != null) {
      err.println("error: --vrf-verification-key-file and --vrf-key-hash are exclusive");
      return null;
    }
    if (vrfVkeyFile != null) {
      byte[] vrfVkey = TextEnvelopes.keyBytes(vrfVkeyFile, "vrf-verification-key", 32);
      return Blake2b.hash256(vrfVkey);
    }
    if (vrfKeyHashHex != null) {
      return parseHex(err, vrfKeyHashHex, 32, "--vrf-key-hash");
    }
    err.println("error: one of --vrf-verification-key-file and --vrf-key-hash is required");
    return null;
  }

  private static byte[] stakeKeyHash(Path stakeVkeyFile, PrintStream err) throws IOException {
    byte[] stakeVkey = TextEnvelopes.keyBytes(stakeVkeyFile, "stake-verification-key", 32);
    return Blake2b.hash224(stakeVkey);
  }

  /**
   * Encode {@code [* relay]} from {@code --single-host-address IP PORT} and {@code
   * --single-host-name DNS PORT} specs ({@code dijkstra.cddl:502-518}: {@code single_host_addr =
   * (0, port / nil, ipv4 / nil, ipv6 / nil)}, {@code single_host_name = (1, port / nil,
   * dns_name)}). Only the single-entry forms the operator's pools use; anything else is refused
   * rather than guessed.
   */
  static byte[] encodeRelays(List<String> relaySpecs, PrintStream err) {
    CborWriter w = new CborWriter().writeArrayHeader(relaySpecs.size());
    for (String spec : relaySpecs) {
      String[] parts = spec.split(" ", 3);
      String kind = parts[0];
      String host = parts[1];
      int port;
      try {
        port = Integer.parseInt(parts[2]);
      } catch (NumberFormatException notPort) {
        err.println("error: relay port is a number 0..65535, not " + parts[2]);
        return null;
      }
      if (port < 0 || port > 65535) {
        err.println("error: relay port is a number 0..65535, not " + parts[2]);
        return null;
      }
      switch (kind) {
        case "--single-host-address" -> {
          byte[] ip;
          try {
            ip = java.net.InetAddress.getByName(host).getAddress();
          } catch (java.net.UnknownHostException unknown) {
            err.println("error: relay address does not resolve: " + host);
            return null;
          }
          if (ip.length == 4) {
            w.writeArrayHeader(4).writeUInt(0).writeUInt(port).writeBytes(ip).writeNull();
          } else if (ip.length == 16) {
            w.writeArrayHeader(4).writeUInt(0).writeUInt(port).writeNull().writeBytes(ip);
          } else {
            err.println("error: relay address is neither IPv4 nor IPv6: " + host);
            return null;
          }
        }
        case "--single-host-name" -> {
          if (host.isEmpty() || host.length() > 128) {
            err.println("error: relay dns_name is text .size (0 .. 128): " + host);
            return null;
          }
          w.writeArrayHeader(3).writeUInt(1).writeUInt(port).writeText(host);
        }
        default -> {
          err.println("error: unknown relay kind: " + kind);
          return null;
        }
      }
    }
    return w.toByteArray();
  }

  private static Optional<byte[]> encodeMetadata(
      String metadataUrl, String metadataHashHex, PrintStream err) {
    if (metadataUrl == null && metadataHashHex == null) {
      return Optional.empty();
    }
    if (metadataUrl == null || metadataHashHex == null) {
      err.println("error: --metadata-url and --metadata-hash go together (or neither, for nil)");
      return null;
    }
    byte[] hash = parseHex(err, metadataHashHex, 32, "--metadata-hash");
    if (hash == null) {
      return null;
    }
    byte[] encoded =
        new CborWriter().writeArrayHeader(2).writeText(metadataUrl).writeBytes(hash).toByteArray();
    return Optional.of(encoded);
  }

  /**
   * Write a certificate as a {@code Certificate} TextEnvelope (what {@code cardano-cli} writes and
   * {@code --pool-cert} / {@code verify} read): JSON {@code {"type": "Certificate", "description":
   * ..., "cborHex": HEX}}.
   */
  static void writeCertEnvelope(Path outFile, byte[] cert, String description) throws IOException {
    String json =
        "{\n    \"type\": \"Certificate\",\n    \"description\": \""
            + description
            + "\",\n    \"cborHex\": \""
            + HEX.formatHex(cert)
            + "\"\n}\n";
    Files.writeString(outFile, json, StandardCharsets.UTF_8);
  }
}
