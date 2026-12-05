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
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;

/**
 * A Conway transaction certificate, modelled to the detail the Plutus V3 {@code
 * TxInfo.txInfoTxCerts} needs (B4). The on-chain {@code certificate} is a CBOR array {@code [tag,
 * fields…]}; this captures the fields each Plutus {@code TxCert} carries, and also keeps the
 * on-chain anchors ({@code StrictMaybe Anchor} of tags 15, 16 and 18) that the Plutus translation
 * drops ({@code transTxCert} in {@code Cardano.Ledger.Conway.TxInfo}): {@link
 * ConwayEncoders#certificate} needs them to write the certificate back. The anchors are not kept in
 * the ledger state. The Plutus constructor index is fixed by upstream {@code
 * makeIsDataSchemaIndexed ''TxCert} and is the value in {@code @code} below; {@link
 * ScriptContextBuilder} encodes each variant at that index.
 *
 * <p>Certificates appear in the {@code TxInfo} list in <em>transaction order</em> (insertion, not
 * sorted); a certificate's position is the index used by the V3 {@code Certifying} script purpose.
 *
 * <p>The {@code (Un)RegStaking} deposit is a {@code Maybe Lovelace}: present for the
 * deposit-carrying Conway certs (on-chain tags 7/8) on post-bootstrap protocol versions, absent for
 * the bare Shelley registration/deregistration certs (tags 0/1). bean targets post-bootstrap
 * Conway, so it emits the deposit as present for tags 7/8 (the PV9 bootstrap phase omitted it — not
 * relevant on current chains).
 */
public sealed interface Cert {

  /** {@code TxCertRegStaking cred (Maybe deposit)} — Plutus tag 0 (on-chain tags 0 and 7). */
  record RegStaking(Credential stake, OptionalLong deposit) implements Cert {}

  /** {@code TxCertUnRegStaking cred (Maybe refund)} — Plutus tag 1 (on-chain tags 1 and 8). */
  record UnRegStaking(Credential stake, OptionalLong refund) implements Cert {}

  /** {@code TxCertDelegStaking cred delegatee} — Plutus tag 2 (on-chain tags 2/9/10). */
  record DelegStaking(Credential stake, Delegatee delegatee) implements Cert {}

  /** {@code TxCertRegDeleg cred delegatee deposit} — Plutus tag 3 (on-chain tags 11/12/13). */
  record RegDeleg(Credential stake, Delegatee delegatee, long deposit) implements Cert {}

  /**
   * {@code TxCertRegDRep drepCred deposit} — Plutus tag 4 (on-chain tag 16). {@code anchor} is the
   * registration's optional off-chain metadata anchor ({@code [url, hash]} / nil) — what the
   * metadata archive (Workstream E) fetches + verifies. Plutus's {@code TxCert} omits it.
   */
  record RegDRep(Credential drep, long deposit, Optional<Anchor> anchor) implements Cert {
    public RegDRep {
      anchor = anchor == null ? Optional.empty() : anchor;
    }

    /** Without an anchor — the form used wherever the metadata pointer is irrelevant. */
    public RegDRep(Credential drep, long deposit) {
      this(drep, deposit, Optional.empty());
    }
  }

  /**
   * A Conway off-chain metadata anchor: a {@code url} and the {@code Blake2b-256 hash} of the
   * document at it (the {@code anchor} of DRep registrations and governance actions). {@code hash}
   * is defensively copied.
   */
  record Anchor(String url, byte[] hash) {
    public Anchor {
      hash = hash.clone();
    }

    /**
     * The canonical on-wire encoding, {@code [url, hash]} (cardano-ledger {@code a8202cd7f3}
     * {@code BaseTypes.hs:1013-1018}: {@code encode (Rec Anchor !> To url !> To dataHash)} — a
     * fixed 2-list with no version gate; {@code Url} is text, {@code SafeHash} the raw digest
     * bytes). DEBUG-EPOCHSTATE gate 2 re-emits this for committee resignation anchors; the
     * DebugEpochState encoder re-emits retained DRep anchor bytes verbatim, so this canonical
     * form is only needed where bean holds the typed value.
     */
    public byte[] toCbor() {
      return new com.zw3rk.bean.cbor.CborWriter()
          .writeArrayHeader(2)
          .writeText(url)
          .writeBytes(hash)
          .toByteArray();
    }

    /** The anchor hash. <b>Returns a copy.</b> */
    @Override
    public byte[] hash() {
      return hash.clone();
    }

    /**
     * Content equality: the url and the hash bytes (a record's default compares the array by
     * reference).
     */
    @Override
    public boolean equals(Object o) {
      return o instanceof Anchor a && url.equals(a.url) && Arrays.equals(hash, a.hash);
    }

    @Override
    public int hashCode() {
      return 31 * url.hashCode() + Arrays.hashCode(hash);
    }
  }

  /**
   * {@code TxCertUpdateDRep drepCred} — Plutus tag 5 (on-chain tag 18). {@code anchor} is the
   * update's {@code StrictMaybe Anchor} ({@code [url, hash]} / nil), kept so the certificate can be
   * written back (Plutus's {@code TxCert} omits it).
   */
  record UpdateDRep(Credential drep, Optional<Anchor> anchor) implements Cert {
    public UpdateDRep {
      anchor = anchor == null ? Optional.empty() : anchor;
    }

    /** Without an anchor — the form used wherever the metadata pointer is irrelevant. */
    public UpdateDRep(Credential drep) {
      this(drep, Optional.empty());
    }
  }

  /** {@code TxCertUnRegDRep drepCred refund} — Plutus tag 6 (on-chain tag 17). */
  record UnRegDRep(Credential drep, long refund) implements Cert {}

  /**
   * {@code DCertGenesis} — the pre-Conway {@code genesis_key_delegation} certificate (on-chain tag
   * 5, {@code Cardano/Ledger/Alonzo/Plutus/TxInfo.hs:359-366}): {@code [genesishash,
   * genesis_delegate_hash, vrf_keyhash]}. Removed in Conway; carried only by Shelley→Babbage
   * transactions. The decoder keeps the fields' bytes out of the model (as it does for the MIR
   * payload beyond the pot) and records the certificate's <em>position</em> so Plutus V1/V2 {@code
   * txInfoDCert} keeps its 1:1 transaction order ({@code DCertGenesis} is Plutus {@code Constr 5
   * []}).
   */
  record GenesisDelegCert() implements Cert {}

  /**
   * {@code DCertMir} — the pre-Conway {@code move_instantaneous_rewards} certificate (on-chain tag
   * 6, {@code Cardano/Ledger/Alonzo/Plutus/TxInfo.hs:423-432}): {@code [pot, distribution]}.
   * Removed in Conway; carried only by Shelley→Babbage transactions. Like {@link GenesisDelegCert}
   * only its position is modelled ({@code DCertMir} is Plutus {@code Constr 6 []}).
   */
  record MirCert() implements Cert {}

  /**
   * {@code TxCertPoolRegister poolId vrfKeyHash} — Plutus tag 7 (on-chain tag 3). {@code poolId}
   * (28-byte operator key-hash) and {@code vrfKeyHash} (32-byte VRF key-hash) are bare {@code
   * PubKeyHash} on the Plutus side. {@code metadata} is the registration's optional off-chain
   * metadata pointer ({@code pool_metadata = [url, hash]}) — what SMASH resolves — or {@code null}
   * when the pool registered without metadata. (Plutus's {@code TxCert} omits it; it is on-chain
   * registration data, not script-visible.)
   *
   * <p><b>Two views of the same registration.</b> {@code margin} (a {@code double}) and {@code
   * relays} (display strings) are the projection views the event projection and pool_dim read, and
   * they are lossy. The three trailing components keep what the wire carried, so the certificate
   * can be written back by {@link ConwayEncoders#certificate}: {@code marginExact} (the reduced
   * {@code unit_interval}), {@code wireRelays} (every relay with its nil/absent parts) and {@code
   * leiosKeySlot} (the decoder-version-12 {@code leios_key} slot, verbatim). They are {@code null}
   * / empty on a certificate bean built rather than decoded (the compat constructors), which the
   * encoder then refuses: a registration bean forges is written by {@link PoolRegistrationCert}.
   * None of them is read by validation.
   */
  record PoolRegister(
      byte[] poolId,
      byte[] vrfKeyHash,
      MetadataRef metadata,
      long pledge,
      long cost,
      double margin,
      byte[] rewardAccount,
      List<byte[]> owners,
      List<String> relays,
      Ratio marginExact,
      List<PoolRelay> wireRelays,
      Optional<byte[]> leiosKeySlot)
      implements Cert {
    public PoolRegister {
      poolId = poolId.clone();
      vrfKeyHash = vrfKeyHash.clone();
      rewardAccount = rewardAccount == null ? new byte[0] : rewardAccount.clone();
      owners = owners == null ? List.of() : owners.stream().map(owner -> owner.clone()).toList();
      relays = relays == null ? List.of() : List.copyOf(relays);
      wireRelays = wireRelays == null ? null : List.copyOf(wireRelays);
      leiosKeySlot =
          leiosKeySlot == null ? Optional.empty() : leiosKeySlot.map(slot -> slot.clone());
    }

    @Override
    public byte[] poolId() {
      return poolId.clone();
    }

    @Override
    public byte[] vrfKeyHash() {
      return vrfKeyHash.clone();
    }

    @Override
    public byte[] rewardAccount() {
      return rewardAccount.clone();
    }

    @Override
    public List<byte[]> owners() {
      return owners.stream().map(owner -> owner.clone()).toList();
    }

    @Override
    public Optional<byte[]> leiosKeySlot() {
      return leiosKeySlot.map(slot -> slot.clone());
    }

    /**
     * Back-compat: the nine components bean always had; the wire-exact views are absent (the
     * encoder refuses such a certificate).
     */
    public PoolRegister(
        byte[] poolId,
        byte[] vrfKeyHash,
        MetadataRef metadata,
        long pledge,
        long cost,
        double margin,
        byte[] rewardAccount,
        List<byte[]> owners,
        List<String> relays) {
      this(
          poolId,
          vrfKeyHash,
          metadata,
          pledge,
          cost,
          margin,
          rewardAccount,
          owners,
          relays,
          null,
          null,
          Optional.empty());
    }

    /** Back-compat: just the script-visible keys (on-chain params default to empty). */
    public PoolRegister(byte[] poolId, byte[] vrfKeyHash) {
      this(poolId, vrfKeyHash, null);
    }

    /**
     * Back-compat: keys + metadata only (pledge/cost/margin/reward/owners/relays default empty).
     */
    public PoolRegister(byte[] poolId, byte[] vrfKeyHash, MetadataRef metadata) {
      this(poolId, vrfKeyHash, metadata, 0L, 0L, 0.0, new byte[0], List.of(), List.of());
    }

    /**
     * The on-chain pool-metadata anchor: the {@code url} the off-chain JSON lives at and its {@code
     * Blake2b-256 hash}. SMASH fetches {@code url}, checks {@code Blake2b-256(body) == hash}, and
     * serves the {name, ticker, homepage, description}. {@code hash} is defensively copied.
     */
    public record MetadataRef(String url, byte[] hash) {
      public MetadataRef {
        hash = hash.clone();
      }

      /** The metadata hash. <b>Returns a copy.</b> */
      @Override
      public byte[] hash() {
        return hash.clone();
      }
    }
  }

  /**
   * A pool relay as the wire carries it ({@code StakePoolRelay}, cardano-ledger {@code a8202cd7f3}
   * {@code libs/cardano-ledger-core/src/Cardano/Ledger/State/StakePool.hs:419-449}): lossless where
   * the display strings of {@link PoolRegister#relays} are not. A {@code null} component is the
   * wire's {@code nil}.
   */
  sealed interface PoolRelay {
    /** {@code [0, port / nil, ipv4 / nil, ipv6 / nil]}; {@code ipv4} 4 bytes, {@code ipv6} 16. */
    record SingleHostAddr(OptionalInt port, byte[] ipv4, byte[] ipv6) implements PoolRelay {
      public SingleHostAddr {
        ipv4 = ipv4 == null ? null : ipv4.clone();
        ipv6 = ipv6 == null ? null : ipv6.clone();
      }

      @Override
      public byte[] ipv4() {
        return ipv4 == null ? null : ipv4.clone();
      }

      @Override
      public byte[] ipv6() {
        return ipv6 == null ? null : ipv6.clone();
      }
    }

    /** {@code [1, port / nil, dns_name]}. */
    record SingleHostName(OptionalInt port, String dnsName) implements PoolRelay {}

    /** {@code [2, dns_name]}. */
    record MultiHostName(String dnsName) implements PoolRelay {}
  }

  /**
   * {@code DijkstraTxCertRegBlsKey poolId blsKey} — the dedicated <b>Leios voting-key
   * registration</b>, on-chain tag <b>19</b>. New in Dijkstra with cardano-ledger <a
   * href="https://github.com/IntersectMBO/cardano-ledger/pull/6048">#6048</a>, which also deletes
   * the {@code ? bls_key} slot the w30 prototype squeezed into {@code pool_params}:
   *
   * <pre>{@code
   * bls_key_registration_cert = (19, pool_keyhash, bls_pubkey, bls_possession_proof)
   * bls_pubkey                = bytes .size 96
   * bls_possession_proof      = bytes .size 48
   * }</pre>
   *
   * <p>Registering again <em>renews</em> the key (rotation is re-registration). The pool cold key
   * is the only witness — {@code getVKeyWitnessDijkstraTxCert} yields {@code Just (asWitness
   * poolId)} and {@code getScriptWitnessDijkstraTxCert} yields {@code Nothing}, so a script
   * credential can never authorise one. The certificate carries no deposit.
   *
   * <p><b>#6048 is still OPEN</b> (surveyed at head {@code 5d7a541b…}); the wire shape above is
   * what bean decodes, and the field layout is the part most likely to move before the release is
   * cut. There is deliberately <em>no</em> Plutus constructor index here: upstream marks the
   * certificate script-witness-free and whether it appears in the Dijkstra {@code TxInfo} certs
   * list at all is unresolved (plan §8-U6), so the script-context arms refuse rather than guess an
   * index that would silently feed a script the wrong data.
   */
  record LeiosKeyRegister(byte[] poolId, byte[] blsPubKey, byte[] blsPop) implements Cert {
    public LeiosKeyRegister {
      poolId = poolId.clone();
      blsPubKey = blsPubKey.clone();
      blsPop = blsPop.clone();
    }

    /** The registering pool's 28-byte cold-key hash. <b>Returns a copy.</b> */
    @Override
    public byte[] poolId() {
      return poolId.clone();
    }

    /** The 96-byte compressed G2 Leios verification key. <b>Returns a copy.</b> */
    @Override
    public byte[] blsPubKey() {
      return blsPubKey.clone();
    }

    /** The 48-byte compressed G1 proof of possession. <b>Returns a copy.</b> */
    @Override
    public byte[] blsPop() {
      return blsPop.clone();
    }
  }

  /** {@code TxCertPoolRetire poolId epoch} — Plutus tag 8 (on-chain tag 4). */
  record PoolRetire(byte[] poolId, long epoch) implements Cert {
    public PoolRetire {
      poolId = poolId.clone();
    }

    @Override
    public byte[] poolId() {
      return poolId.clone();
    }
  }

  /** {@code TxCertAuthHotCommittee coldCred hotCred} — Plutus tag 9 (on-chain tag 14). */
  record AuthHotCommittee(Credential cold, Credential hot) implements Cert {}

  /**
   * {@code TxCertResignColdCommittee coldCred} — Plutus tag 10 (on-chain tag 15). {@code anchor} is
   * the resignation's {@code StrictMaybe Anchor} ({@code [url, hash]} / nil), kept so the
   * certificate can be written back (Plutus's {@code TxCert} omits it).
   */
  record ResignColdCommittee(Credential cold, Optional<Anchor> anchor) implements Cert {
    public ResignColdCommittee {
      anchor = anchor == null ? Optional.empty() : anchor;
    }

    /** Without an anchor — the form used wherever the metadata pointer is irrelevant. */
    public ResignColdCommittee(Credential cold) {
      this(cold, Optional.empty());
    }
  }

  /**
   * A delegation target ({@code Delegatee}), upstream-indexed: {@code DelegStake}=0, {@code
   * DelegVote}=1, {@code DelegStakeVote}=2.
   */
  sealed interface Delegatee {
    /** Delegate stake to a pool (its 28-byte key-hash). */
    record Stake(byte[] poolId) implements Delegatee {
      public Stake {
        poolId = poolId.clone();
      }

      @Override
      public byte[] poolId() {
        return poolId.clone();
      }
    }

    /** Delegate voting power to a {@link DRep}. */
    record Vote(DRep drep) implements Delegatee {}

    /** Delegate both stake (to a pool) and vote (to a DRep). */
    record StakeVote(byte[] poolId, DRep drep) implements Delegatee {
      public StakeVote {
        poolId = poolId.clone();
      }

      @Override
      public byte[] poolId() {
        return poolId.clone();
      }
    }
  }

  /**
   * A delegate representative ({@code DRep}), upstream-indexed: {@code DRep cred}=0, {@code
   * AlwaysAbstain}=1, {@code AlwaysNoConfidence}=2.
   */
  sealed interface DRep {
    /** A registered DRep identified by a credential. */
    record Cred(Credential credential) implements DRep {}

    /** The predefined "always abstain" DRep. */
    record AlwaysAbstain() implements DRep {}

    /** The predefined "always vote no-confidence" DRep. */
    record AlwaysNoConfidence() implements DRep {}
  }
}
