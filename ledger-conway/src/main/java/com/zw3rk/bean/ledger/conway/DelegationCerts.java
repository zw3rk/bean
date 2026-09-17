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

import static com.zw3rk.bean.ledger.conway.ConwayCbor.readCredential;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.StrictCborReader;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;

/**
 * Conway vote-delegation + DRep-lifecycle certificate decoders — the {@code stake→DRep} bindings
 * needed to build a <b>DRep stake distribution</b>. Increment 3a of the live-pparams enactment
 * milestone ({@code lode/plan/conway-governance-pparam-enactment.md}): bean's existing {@link
 * ConwayTx} certificate pass summarises deposits/witnesses and <em>skips</em> the DRep targets
 * (deferred); this is a separate, focused, independently-tested pass that extracts only the
 * delegation content, leaving the consensus-critical deposit path untouched.
 *
 * <p>Grounded in the upstream Conway CDDL ({@code eras/conway/impl/cddl/data/conway.cddl}). The
 * certificate forms that bind a stake credential to a DRep:
 *
 * <pre>
 *   (9,  stake_credential, drep)                          delegation_to_drep
 *   (10, stake_credential, pool_keyhash, drep)            delegation_to_stake_pool_and_drep
 *   (12, stake_credential, drep, coin)                    account_registration_delegation_to_drep
 *   (13, stake_credential, pool_keyhash, drep, coin)      account_registration_delegation_to_pool_and_drep
 * </pre>
 *
 * and the DRep-set lifecycle: {@code (16, drep_credential, coin, anchor/nil)} register, {@code (17,
 * drep_credential, coin)} unregister, {@code (18, drep_credential, anchor/nil)} update (metadata
 * only — no membership or delegation change, so ignored here). {@code credential = [0, addr_keyhash
 * // 1, script_hash]}; {@code drep = [0, addr_keyhash // 1, script_hash // 2 // 3]} (2 =
 * always-abstain, 3 = always-no-confidence). All other certificate tags are consumed but not
 * modelled (they carry no DRep delegation).
 */
public final class DelegationCerts {

  private DelegationCerts() {}

  /** The target of a vote-delegation: {@code drep}. */
  public sealed interface DRep {
    /**
     * A registered DRep identified by its key- or script-credential ({@code [0,kh]}/{@code
     * [1,sh]}).
     */
    record Credentialed(Credential credential) implements DRep {}

    /** The {@code always-abstain} pseudo-DRep ({@code [2]}). */
    record Abstain() implements DRep {}

    /** The {@code always-no-confidence} pseudo-DRep ({@code [3]}). */
    record NoConfidence() implements DRep {}
  }

  /** A single {@code stake_credential → drep} vote delegation cast by a certificate. */
  public record VoteDelegation(Credential staker, DRep target) {}

  /**
   * The DRep-relevant certificate content of one transaction body: the vote delegations it casts
   * and the DRep registrations/unregistrations it performs (in certificate order).
   */
  public record TxDelegations(
      List<VoteDelegation> voteDelegations,
      List<Credential> dRepRegistrations,
      List<Credential> dRepUnregistrations) {
    public static final TxDelegations EMPTY = new TxDelegations(List.of(), List.of(), List.of());

    public boolean isEmpty() {
      return voteDelegations.isEmpty()
          && dRepRegistrations.isEmpty()
          && dRepUnregistrations.isEmpty();
    }
  }

  // ---- decoders ------------------------------------------------------------------------------

  /**
   * Extract the delegation certificates (tx body key 4) from a raw Conway {@code transaction_body},
   * ignoring all other keys. The wire is preserved for hashing elsewhere; this only reads key 4.
   */
  public static TxDelegations fromTxBody(byte[] rawTxBody) {
    CborReader r = new CborReader(MemorySegment.ofArray(rawTxBody));
    TxDelegations[] out = {TxDelegations.EMPTY};
    forEachMapEntry(
        r,
        () -> {
          long key = r.readUInt();
          if (key == 4) {
            out[0] = decodeCertificates(r);
          } else {
            r.skipValue();
          }
        });
    return out[0];
  }

  /**
   * Decode the {@code certificates} array (tolerating the optional set tag 258), extracting the
   * vote-delegation and DRep-lifecycle certificates and consuming the rest.
   */
  public static TxDelegations decodeCertificates(CborReader r) {
    List<VoteDelegation> delegations = new ArrayList<>();
    List<Credential> registrations = new ArrayList<>();
    List<Credential> unregistrations = new ArrayList<>();
    forEachItem(
        r,
        () -> {
          long n = r.readArrayHeader(); // [tag, ...fields]
          int tag = new StrictCborReader(r).readWord32();
          int read = 1; // the discriminant
          switch (tag) {
            case 9 -> { // (9, stake_credential, drep)
              Credential staker = readCredential(r);
              DRep drep = decodeDRep(r);
              delegations.add(new VoteDelegation(staker, drep));
              read += 2;
            }
            case 10 -> { // (10, stake_credential, pool_keyhash, drep)
              Credential staker = readCredential(r);
              r.skipValue(); // pool_keyhash
              DRep drep = decodeDRep(r);
              delegations.add(new VoteDelegation(staker, drep));
              read += 3;
            }
            case 12 -> { // (12, stake_credential, drep, coin)
              Credential staker = readCredential(r);
              DRep drep = decodeDRep(r);
              delegations.add(new VoteDelegation(staker, drep));
              read += 2; // coin consumed by the trailing skip
            }
            case 13 -> { // (13, stake_credential, pool_keyhash, drep, coin)
              Credential staker = readCredential(r);
              r.skipValue(); // pool_keyhash
              DRep drep = decodeDRep(r);
              delegations.add(new VoteDelegation(staker, drep));
              read += 3; // coin consumed by the trailing skip
            }
            case 16 -> { // (16, drep_credential, coin, anchor/nil)
              registrations.add(readCredential(r));
              read += 1; // coin + anchor consumed by the trailing skip
            }
            case 17 -> { // (17, drep_credential, coin)
              unregistrations.add(readCredential(r));
              read += 1; // coin consumed by the trailing skip
            }
            // tag 18 (drep_update) and every other certificate carry no DRep delegation: skip
            // whole.
            default -> {}
          }
          // Consume any fields of this certificate we did not read, to leave the reader aligned.
          for (long i = read; i < n; i++) {
            r.skipValue();
          }
        });
    return new TxDelegations(delegations, registrations, unregistrations);
  }

  /** {@code drep = [0, addr_keyhash // 1, script_hash // 2 // 3]}. */
  private static DRep decodeDRep(CborReader r) {
    long n = r.readArrayHeader();
    int tag = new StrictCborReader(r).readWord32();
    int read = 1;
    DRep drep =
        switch (tag) {
          case 0 -> {
            DRep d =
                new DRep.Credentialed(Credential.keyHash(CborSegments.bytes(r.readByteString())));
            read = 2;
            yield d;
          }
          case 1 -> {
            DRep d =
                new DRep.Credentialed(
                    Credential.scriptHash(CborSegments.bytes(r.readByteString())));
            read = 2;
            yield d;
          }
          case 2 -> new DRep.Abstain();
          case 3 -> new DRep.NoConfidence();
          default -> throw new IllegalStateException("unknown drep tag " + tag);
        };
    for (long i = read; i < n; i++) {
      r.skipValue();
    }
    return drep;
  }

  // ---- small CBOR helpers (mirroring Governance's / ConwayTx's private conventions) -----------

  /**
   * Iterate a CBOR array (definite or indefinite), tolerating an optional set tag — which, when
   * present, must be exactly 258 (BEAN-AR2-23; upstream {@code allowTag setTag}, cardano-ledger
   * 9edd1c66 {@code Binary/Decoding/Decoder.hs:872-873, 1357-1364}). The {@code certificates} field
   * this reads (tx body key 4) is an {@code OSet TxCert} upstream, so a non-258 tag fails the whole
   * transaction decode; {@link ConwayTx#decodeCertificates} on the validation path already enforced
   * it, this monitor-side copy did not.
   */
  private static void forEachItem(CborReader r, Runnable item) {
    if (r.peekMajorType() == 6) {
      ConwayCbor.requireSetTag258(r); // optional set tag — if present must be 258
    }
    long n = r.readArrayHeader();
    if (n < 0) {
      while (!r.tryReadBreak()) {
        item.run();
      }
    } else {
      for (long i = 0; i < n; i++) {
        item.run();
      }
    }
  }

  /** Iterate a CBOR map's entries (definite or indefinite); {@code entry} reads key then value. */
  private static void forEachMapEntry(CborReader r, Runnable entry) {
    long n = r.readMapHeader();
    if (n < 0) {
      while (!r.tryReadBreak()) {
        entry.run();
      }
    } else {
      for (long i = 0; i < n; i++) {
        entry.run();
      }
    }
  }
}
