---
type: Research
title: "Conway transaction construction surface (fuzzer mutation catalog)"
status: reference
---

# Conway transaction construction surface — the fuzzer mutation catalog

Verified live against `conway.cddl @ master`
(`IntersectMBO/cardano-ledger`, `eras/conway/impl/cddl/data/conway.cddl`; the path moved
from the old `cddl-files/` to `cddl/data/`). Every key/tag/type below is from that file.
This is the field-by-field surface a structure-aware generator must cover; each row's
"→ fuzz" lists the mutations that **must be rejected** by a strict mempool.

Top level: `transaction = [transaction_body, transaction_witness_set, bool is_valid, auxiliary_data / nil]`.

## transaction_body keys

| Key | Field | Type | → fuzz (must reject unless noted) |
|---|---|---|---|
| 0 | inputs (REQUIRED) | `set<transaction_input>` | empty set (`TxInsEmpty`); dup element |
| 1 | outputs (REQUIRED) | `[* transaction_output]` | — |
| 2 | fee (REQUIRED) | `coin` | absent; wrong type |
| 3 | ttl | `slot` | — |
| 4 | certs | `nonempty_oset<certificate>` | empty; dup |
| 5 | withdrawals | `{+ reward_account => coin}` | — |
| 7 | auxiliary_data_hash | `hash32` | 31/33 B (**C2**) |
| 8 | validity interval start | `slot` | — |
| 9 | mint | `{+ policy_id => {+ asset_name => nonzero_int64}}` | quantity = 0; 2⁶³ |
| 11 | script_data_hash | `hash32` | 31/33 B; re-encode-equal inner (must change hash) |
| 13 | collateral | `nonempty_set<transaction_input>` | empty |
| 14 | required_signers | `nonempty_set<addr_keyhash>` | empty; 27/29 B hash |
| 15 | network_id | `0 / 1` | 2 (`TxWrongNetworkID`) |
| 16 | collateral return | `transaction_output` | — |
| 17 | total collateral | `coin` | — |
| 18 | reference inputs | `nonempty_set<transaction_input>` | empty |
| 19 | voting_procedures | `{+ voter => {+ gov_action_id => voting_procedure}}` | — |
| 20 | proposal_procedures | `nonempty_oset<proposal_procedure>` | empty; dup |
| 21 | current treasury value | `coin` | — |
| 22 | donation | `positive_coin (1..max_word64)` | 0 (violates positive_coin) |

**Gaps at keys 6, 10, 12** (6 = old `update`, removed) → "unknown key 6/10/12 present"
must reject. Cross-cutting per-key: wrong type at key, duplicate map key, non-canonical
key order.

## Component types

- `transaction_input = [transaction_id : hash32, index : uint .size 2]` → 31/33-B id; index > 65535.
- `set<a> = #6.258([* a]) / [* a]`; `nonempty_set` / `nonempty_oset` = `[+ a]` forms.
  → tag-258 present vs absent (must be all-or-nothing per CIP-21); dup element; empty where nonempty.
- `transaction_output = alonzo (array) / babbage (map)`:
  - alonzo `[address, value, ? datum_hash : hash32]`
  - babbage `{0:address, 1:value, ?2:datum_option, ?3:script_ref}`
  → mix both forms in one tx; babbage unknown key 4.
- `address = bytes` (header nibble: payment/stake cred, base/pointer/enterprise/reward/byron;
  network nibble) → bad header nibble (future formats 1001–1101); wrong network; truncated; Byron 1000.
- `value = coin / [coin, multiasset<positive_coin>]`; `multiasset<a> = {* policy_id => {+ asset_name => a}}`;
  `policy_id = hash28`; `asset_name = bytes .size (0..32)` → asset_name 33 B; empty inner map; zero quantity.
- `mint = {+ policy_id => {+ asset_name => nonzero_int64}}`; `nonzero_int64 = (min..-1)/(1..max)` → 0; 2⁶³.
- `datum_option = [0, hash32 // 1, data]`; `data = #6.24(bytes .cbor plutus_data)` → tag-0 with inline shape;
  tag-24 wrapping non-CBOR; wrong-length hash.
- `script_ref = #6.24(bytes .cbor script)`; `script = [0,native // 1,v1 // 2,v2 // 3,v3]` → out-of-range tag;
  tag-24 wrapping garbage.
- `plutus_data = constr / map / array / big_int / bounded_bytes`. constr tags `#6.121..127`,
  `#6.102([uint,[*]])`, `#6.1280..1400`; `bounded_bytes = bytes .size (0..64)` (or indefinite, chunks ≤64).
  → constr tag in the 127–1280 gap; 65-B definite bytestring; indefinite chunk > 64.

## transaction_witness_set keys

| Key | Field | → fuzz |
|---|---|---|
| 0 | `nonempty_set<vkeywitness>` | see below |
| 1 | `nonempty_set<native_script>` | — |
| 2 | `nonempty_set<bootstrap_witness>` | missing chain_code; oversized attributes |
| 3 | `nonempty_set<plutus_v1_script>` | empty/garbage script (decoder must not crash) |
| 4 | `nonempty_set<plutus_data>` | — |
| 5 | `redeemers` | see below |
| 6 | `nonempty_set<plutus_v2_script>` | — |
| 7 | `nonempty_set<plutus_v3_script>` | — |

- `vkeywitness = [vkey : bytes .size 32, signature : bytes .size 64]` →
  **wrong-length key/sig (C1 — the Dugite bug); sig over wrong body (C3).**
- `bootstrap_witness = [vkey, signature, chain_code : bytes, attributes : bytes]`.

## redeemers — Conway dual format (critical)

```
redeemers = [+ redeemer]                                       ; legacy array (deprecated, valid)
          / {+ [tag : redeemer_tag, index : uint .size 4]      ; preferred map
               => [data : plutus_data, ex_units]}
redeemer_tag = 0..5   ; 0 spend, 1 mint, 2 cert, 3 reward, 4 voting, 5 proposing
ex_units = [mem : 0..max_int64, steps : 0..max_int64]
```
→ empty redeemers (both forms require `+`); tag = 6; index > 2³²; map+array mix; dup map key; negative ex_units.

## Certificates — 17 Conway variants by leading tag

`certificate = [<tag>, …]`:

| Tag | Cert | Shape |
|---|---|---|
| 0 | account_registration *(deprecating)* | `(0, stake_credential)` |
| 1 | account_unregistration *(deprecating)* | `(1, stake_credential)` |
| 2 | stake delegation | `(2, stake_credential, pool_keyhash)` |
| 3 | pool registration | `(3, pool_params)` |
| 4 | pool retirement | `(4, pool_keyhash, epoch)` |
| 7 | reg deposit | `(7, stake_credential, coin)` |
| 8 | unreg deposit | `(8, stake_credential, coin)` |
| 9 | vote deleg | `(9, stake_credential, drep)` |
| 10 | stake+vote deleg | `(10, stake_credential, pool_keyhash, drep)` |
| 11 | reg + stake deleg | `(11, stake_credential, pool_keyhash, coin)` |
| 12 | reg + vote deleg | `(12, stake_credential, drep, coin)` |
| 13 | reg + stake + vote deleg | `(13, stake_credential, pool_keyhash, drep, coin)` |
| 14 | committee auth (hot) | `(14, cold_cred, hot_cred)` |
| 15 | committee resign | `(15, cold_cred, anchor/nil)` |
| 16 | DRep registration | `(16, drep_credential, coin, anchor/nil)` — **historically tripped bean's witness logic** |
| 17 | DRep unregistration | `(17, drep_credential, coin)` |
| 18 | DRep update | `(18, drep_credential, anchor/nil)` |

**Gaps at tags 5, 6, 19** (legacy genesis/MIR removed) → "cert tag 5/6/19 present" must reject.

Supporting: `credential = [0,addr_keyhash // 1,script_hash]`;
`drep = [0,addr_keyhash // 1,script_hash // 2 // 3]` (2 abstain, 3 no-confidence);
`anchor = [url(text ≤128), hash32]`;
`pool_params = (operator, vrf_keyhash:hash32, pledge, cost, margin:unit_interval, reward_account,
pool_owners:set<addr_keyhash>, relays:[* relay], pool_metadata/nil)`;
`unit_interval = #6.30([uint, uint])` (num ≤ denom, denom > 0); `port = uint .le 65535`;
`ipv4 = bytes .size 4`; `ipv6 = bytes .size 16`; `dns_name = text .size (0..128)`.
→ credential tag 2; drep tag 4; num > denom or denom 0; port > 65535; ipv4/ipv6 wrong length; dns > 128.

## Governance (keys 19/20)

- `voter = [0,addr_keyhash // 1,script_hash // 2,addr_keyhash // 3,script_hash // 4,addr_keyhash]`
  (0/1 committee hot, 2/3 DRep, 4 SPO) → voter tag 5.
- `voting_procedure = [vote, anchor/nil]`; `vote = 0..2` → vote = 3.
- `gov_action_id = [transaction_id, index : uint .size 2]`.
- `proposal_procedure = [deposit:coin, reward_account, gov_action, anchor]`.
- `gov_action` arms:
  `(0, gov_action_id/nil, protocol_param_update, guardrails_hash/nil)`;
  `(1, gov_action_id/nil, protocol_version)`;
  `(2, {* reward_account => coin}, guardrails_hash/nil)`;
  `(3, gov_action_id/nil)`;
  `(4, gov_action_id/nil, set<cold_cred>, {* cold_cred => epoch}, unit_interval)`;
  `(5, gov_action_id/nil, constitution)`;
  `6` info_action (bare uint, **not** an array) → gov_action tag 7.
- `protocol_param_update` map keys `0–11, 16–33` (gaps 12–15);
  `cost_models = {?0:[*int64], ?1:[*int64], ?2:[*int64], * 3..255 => [*int64]}`.

## is_valid / auxiliary_data / encoding-level

- `is_valid = bool` → integer/null in its place.
- `auxiliary_data = metadata / array / map(#6.259{?0:metadata,?1:[*native],?2:[*v1],?3:[*v2],?4:[*v3]})`;
  `metadatum_label = uint .size 8`; leaf `bytes/text .size (0..64)` → 65-B leaf; deep nesting (depth bomb);
  tag-259 wrong shape.
- Cross-cutting encoding: tag-258 all-or-nothing (CIP-21); map vs array forms; definite vs indefinite
  (oracle must match ledger leniency, not literal CDDL — e.g. empty multiasset `[coin,{}]` is accepted
  on-chain); canonical vs non-canonical key order / minimal-int (RFC 8949 §4.2); tag-24 hashing over the
  original bytes; bignum tags 2/3; tag 30.

## Could not confirm from a primary source

- Exact `MsgRejectTx` reason CBOR (ledger-defined `Any`; compare error *classes*, not bytes).
- TxSubmission2 numeric window/ack caps (read from bean's `TxSubmission2` constants / network-spec PDF).
