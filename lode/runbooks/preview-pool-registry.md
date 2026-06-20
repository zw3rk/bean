---
type: Runbook
title: "Preview pool & wallet registry"
---

# Preview pool & wallet registry

> **Public, on-chain data only** (addresses, pool IDs, relay). The signing keys live under
> `wallet/preview` (BEAN1 + funded wallet), `wallet/preview-pools/BEAN2..BEAN10`, and
> `wallet/preview-pools-java/JAVA0..JAVA9` — all **gitignored**, never committed.
>
> All 20 pools advertise the single relay **`x.zw3rkpool.com:3001`** (single-host-name).
> BEAN1–10 are registered at **margin 100%** with metadata; JAVA0–9 at margin 100%, **no metadata**.
> Each pool's owner stake is self-delegated, so funding a pool's **fund address** gives *that pool*
> active stake (forge-able ~2 epochs later). The static tables (pool ids, addresses) are generated
> from the key files; the **Delegation & funds snapshot** below is a dated live capture (re-runnable).

## Delegation & funds snapshot

> **Last updated 2026-06-20** — Preview **epoch 1334**, Preprod **epoch 295**. Source: Koios
> (`pool_info` + `address_info`; refresh script below). **Preview is growing**: the BEAN5 faucet
> delegation **landed** (1 M live, `active=0` ⇒ activating ~2 epochs), BEAN1 & BEAN2 each picked up a
> 2nd delegator (`live > active` = more pending), and **7 of 10 JAVA pools are now delegated** —
> **JAVA0/1/3 already ACTIVE**, JAVA4/7/8/9 pending; only JAVA2/5/6 still 0. On **Preprod** all 20
> pools remain **registered but 0 stake** (undelegated) — unchanged.

**Wallet funds** (own liquid ADA; pool stake below is faucet-delegated, not held at these addresses)

| network | address | role | balance |
|---|---|---|---|
| Preview | `addr_test1vq06amqep…` (enterprise) | tx-funding wallet | **10,950.21 ADA** |
| Preview | `addr_test1qq06amqep…` (base) | BEAN1 fund / self-delegated | **19,000.00 ADA** |
| Preprod | `addr_test1vq06amqep…` (enterprise) | tx-funding wallet | 458.49 ADA |
| Preprod | `addr_test1qq06amqep…` (base) | funded | 9,497.81 ADA |

Preprod started at 20,000 ADA; **9,956.31 ADA liquid** remains after registering all 20 pools
(**10,040 ADA = 20 × (500 pool + 2 key) deposits** are locked but **refundable** on de-registration).

**Pool stake (Preview)** — `active` drives this epoch's leadership; `live > active` ⇒ pending:

| pool | active stake | live stake | deleg | note |
|---|---|---|---|---|
| BEAN1 | 1,009,005 | 1,019,005 | 2 | +10 k pending |
| BEAN2 | 1,000,006 | 1,000,287 | 2 | 2nd delegator pending |
| BEAN3 | 1,000,008 | = | 1 | |
| BEAN4 | 1,000,015 | = | 1 | |
| BEAN5 | **0** | **1,000,000** | 1 | delegation landed → activating ~2 epochs |
| BEAN6 | 1,000,005 | = | 1 | |
| BEAN7 | 1,000,000 | = | 1 | |
| BEAN8 | 1,000,002 | = | 1 | |
| BEAN9 | 1,116,270 | = | 1 | |
| BEAN10 | 1,000,001 | = | 1 | |
| JAVA0 / 1 / 3 | **1,000,000** | = | 1 | **ACTIVE** |
| JAVA4 / 7 / 8 / 9 | **0** | **1,000,000** | 1 | activating ~2 epochs |
| JAVA2 / 5 / 6 | 0 | 0 | 0 | undelegated |

Totals: **Preview ≈ 12.1 M ADA active stake** across 9 BEAN + 3 JAVA pools, with BEAN5 + 4 JAVA
activating; **Preprod 0** (all 20 registered, none delegated — faucet-delegate their fund address,
[[#44]]).

> **What the live node forges for:** the running producer loads `--pool-keys BEAN1..BEAN10` only.
> So it forges for the **9 active BEAN pools today**; **BEAN5 joins automatically** once its stake
> activates (~2 epochs — its key is already loaded) ⇒ **10/10 BEAN**. The newly-active **JAVA pools
> have stake but are NOT in `--pool-keys`** — to forge for them too, add their keys and redeploy.

### Refreshing this snapshot

```bash
# pool delegation (per network); pool ids are the bech32 in the tables below
IDS=$(grep -oE 'pool1[0-9a-z]+' lode/runbooks/preview-pool-registry.md | sort -u | sed 's/.*/"&"/' | paste -sd, -)
for NET in preview preprod; do
  curl -s -X POST "https://$NET.koios.rest/api/v1/pool_info" -H 'content-type: application/json' \
    -d "{\"_pool_bech32_ids\":[$IDS]}" | python3 -m json.tool | grep -E 'pool_id_bech32|live_stake|active_stake|live_delegators'
done
# wallet funds (enterprise + base addr, both networks)
for NET in preview preprod; do for A in <enterprise_addr> <base_addr>; do
  curl -s -X POST "https://$NET.koios.rest/api/v1/address_info" -H 'content-type: application/json' \
    -d "{\"_addresses\":[\"$A\"]}" | python3 -c 'import json,sys;d=json.load(sys.stdin);print(d[0]["balance"] if d else 0)'
done; done
```

## Funded wallet (= BEAN1)
| field | value |
|---|---|
| payment.addr (enterprise) | `addr_test1vq06amqepfyc70ulay23rj08dvfvqltafuj3sn2nvvzrj7g96tj2v` |
| base.addr (payment+stake) | `addr_test1qq06amqepfyc70ulay23rj08dvfvqltafuj3sn2nvvzrj7dznmmr5m4m055lcmv54wxjx7r90jszz8mdu9v76k6k6adsh6qrr5` |
| stake.addr | `stake_test1uz3faa36d6ah620udk22hrfr0pjhegpprak7zk0dtdtdwkckf8ycn` |

## BEAN pools (margin 100%, with metadata)
| pool | ticker | pool id | fund address | stake address |
|---|---|---|---|---|
| BEAN1 | BEAN1 | `pool1f888ynxw7n6vnehhjdv0r4hehp2dqdyzemyczercgxuq5xz3d5l` | `addr_test1qq06amqepfyc70ulay23rj08dvfvqltafuj3sn2nvvzrj7dznmmr5m4m055lcmv54wxjx7r90jszz8mdu9v76k6k6adsh6qrr5` | `stake_test1uz3faa36d6ah620udk22hrfr0pjhegpprak7zk0dtdtdwkckf8ycn` |
| BEAN2 | BEAN2 | `pool1sv3j5vd87d5kyrtpqtctf24sdf7s2lm9tu8xpkzrejsqknxrs7g` | `addr_test1qpuvk43naj9ty7qaynd205574u498tgz6rg6rwe6fza9zl02f8cagcdzm3mlhlxqc8qcsxh2a677l0sv8yr53v0qa2xqk3kkqz` | `stake_test1ur4ynuw5vx3dcalmlnqvrsvgrt4wa000hcxrjp6gk8sw4rqwedegv` |
| BEAN3 | BEAN3 | `pool17x2ys46gnfqypzhvcynujc2ujlrzddtd3tnqg0xhk6qhqd5pw62` | `addr_test1qql4zc0jt5uf8wsnuaeyhgnjjudlu3pd67ac7mnz3jlkr5uajpg0ahnrf0je80v8jkmc30ayfut0n6rrdddluqlx08rqvesmk0` | `stake_test1uzweq587me35hevnhkretdugh7jy79heap3kkkl7q0n8n3s59m6jz` |
| BEAN4 | BEAN4 | `pool1u56yc0xzsntf4846nuz8uwtv4c0hzsufpltm0pletpv2kmea6tm` | `addr_test1qzeh0y5n7h5me3jzxmtt44x7ky4mpzjm5qmaqfdmzxx2u4w4ermf9fn8r3gv72uneeqtanz4hryltx62df29wtmhkfqscuz8hq` | `stake_test1ur2u3a5j5en3c5x09wfuus97e32m3j04nd9x54zh9ammysgwfhpzv` |
| BEAN5 | BEAN5 | `pool1nry2hvk5hshj6rpdlv2z3gzdn2tjy3gsjm5uf4k2k0s8cvtyj0f` | `addr_test1qrr5qs9uncq6lztcz6xp4spqpjfy38tn7fflgxu6ah28wfaz0nzrz04day38p0jsvzluh6hmkkzkte094ssrwjtyj3gsdxqxe4` | `stake_test1uz38e3p386k7jgnshegxp07tatamtpt9uhj6cgphf9jfg5g00akdy` |
| BEAN6 | BEAN6 | `pool16kz5677zuhxq8zd9qtdmhv04d0j34372uhysw3ehfn43s9uhelk` | `addr_test1qzp64pd2y760f47xzxfnspgqwwjgh8p662k84kr43sszy7yawhm0qc2nccxxwnd9vdjfmneaaput3z5sra4quajd83gszjknq7` | `stake_test1uzwhtahsv9fuvrr8fkjkxeyaeu77s79c32gp76swwexnc5gvfjcgp` |
| BEAN7 | BEAN7 | `pool1y5n8q4fprhjg8mxje4aa8f7h6wsq92c4rqhlk082mmmw6u5u869` | `addr_test1qr5n8ywheqr6627202ze6hjpgr6mzahs5ds69qfy80n7s5khlgfyrjcx4gtmy34ndw7g95mtavr3sf495a5plsgs84cqcld7v9` | `stake_test1urtl5yjpevr259ajg6ekh0yz6d47kpccy6j6w6qlcygr6uqdf6rnm` |
| BEAN8 | BEAN8 | `pool1q5z3wmkfr30x4qzvnu2rx6cpc9hp4zulyw2dc0gpyemtjc249tj` | `addr_test1qqx2rvr4knjkchjdpdn8yf3d083s9uxkewt7jy0whzc346h86ertpnjvawclgf02elyeuykz9yce0ez4uttjc6suap3s5keyt6` | `stake_test1urnav34seexwhv05yh4vljv7ztpzjvvhu32794evdgwwsccnmfedz` |
| BEAN9 | BEAN9 | `pool1u28t8qsykksa0ecm4fyga00nu34mymez5kzrqw2zytwjq04l0ku` | `addr_test1qr376m8mmdqrrlnavw8ma9ft7ar8a0hmagwnrw038m5kfvs7q78vkjvemvr0le9gcdxmyt20yhxnrxxp63c73vjne2qq078644` | `stake_test1uq0q0rktfxvakphluj5vxndj948jtnf3nrqagu0gkffu4qqjn4yxp` |
| BEAN10 | BEAN0 | `pool1vv5yh0c72m9f6sxyfwwc28gldz9dkjz7hg6hmn8na9yzceuj0ag` | `addr_test1qzxm4vn3kru7vrhkfr35kdlpt5wqpe4u0td9tfcc5e0yxpeckcvnc5dz99dqrh4xc99y4tzm7deaz06fkxu2aqpnhcxsw3r3ja` | `stake_test1uqutvxfu2x3zjkspm6nvzjj243dlxu738aymrw9wsqemurgs6wmmc` |

## JAVA pools (margin 100%, no on-chain metadata)
| pool | pool id | fund address | stake address |
|---|---|---|---|
| JAVA0 | `pool1yumu74tzv5jn4peg6f3f7ahnr4yna8jktv42st6t3vhrup2va9q` | `addr_test1qp2y2zu6t8s0c2ps24lwftujj7d4c263k3jpx6vlvnppsv3499v70effzjekj5jyvl8csq2psncp3ld45fzvee266eyqq944ud` | `stake_test1uq6jjk08u553fvmf2fzx0nugq9qcfuqclk66y3xvu4ddvjq5jytnq` |
| JAVA1 | `pool1lwrn4mr7vdxvspyvepz8uqk4nlhrj9kcf7hh0scvxwrswjmwfpz` | `addr_test1qzy7k9qr5vtmkuqs9395jm796ffyuqtgukntuems2963xkmlqafssstk6qxmf0ywralyga4pu5rxedf3340mfygar9jsjmng28` | `stake_test1uplsw5cgg9mdqrd5hj8p7ljyw6s72pnvk5cc6ha5jyw3jegh7thul` |
| JAVA2 | `pool1l7urf2jqv43qke0fpzdxnlvl9unygtuvkj8l8lprr5px2fc07l6` | `addr_test1qp32hvl25amtqvwstj8gnlamt3v2mprxvlurp0ect749apg6q8g0wxgzngvnvrna6hzy5mzln2d6srtmgajzzy8kdqxqz73nzz` | `stake_test1uqdqr58hrypf5xfkpe7at3z2d30e4xagp4a5weppzrmxsrqlvnv9q` |
| JAVA3 | `pool1dnsnvd56ypvp88ewvzn7klewy8yapdh25qqjkxqny7w0xgzuzju` | `addr_test1qzxjn69s7wp9e6lwxhq0tga05n4h5f5h47zwlc6ge04w9g95588hr2z87mtrffkzhvgjdx5073v8g838tdq45846lu0qv02a26` | `stake_test1uz62rnm34prld4355mptkyfxn28lgkr5rcn4ks26r6a078svtj6gv` |
| JAVA4 | `pool1x3hzk3nmj44eny3eyzahdvps99ra0xyd5v7yu77met33qxkr764` | `addr_test1qryhqd35rwc6098eekmhu940qgcwv56tvxf69dh42sh4y5saw2gkne8cq7rnlt6uxex04409d6vepxq3lfyzw7l8zwvszpssry` | `stake_test1uqwh9ytfunuq0pel4awrvn866hjkaxvsnqgl5jp800n38xg9yxrpf` |
| JAVA5 | `pool1flvudhwluljclpq4p4wwd9nmz7nluusgt4qt4cs69qf9597nlx7` | `addr_test1qrgnw602mg57l2e3epqmjwllsy9rwvq5faec84d5w0sk96vmmql8g9pa38vdrlcqsra736yc906muls4jv4ewarsxw6sm34aaz` | `stake_test1uzdas0n5zs7cnkx3luqgp7lgazvzhad70c2ex2uhw3cr8dgnu60te` |
| JAVA6 | `pool1jw2pqc8e565y9h825yd6qr3fe4cxvtdthf3vs79k6kua27pkdl3` | `addr_test1qqsvlr9lhsrhvnef989s0zdkuajdatx3af86ny3246d7jl3yerl3f8fmzaxxs5m09s0fhzdjssphqynk0ldx9zl0lxkske76x6` | `stake_test1uqjv3lc5n5a3wnrg2dhjc85m3xeggqmszfm8lknz30hlntgnql82h` |
| JAVA7 | `pool1vyqy7rcqf5knejny4yta4flpwc0vrcx599f3ztqg6nye60682mz` | `addr_test1qqtm7pge04qs9yq45w9d4dl8tw03gjx283eylcdd8ypu62tvnmnt9qpswyl6vwecj0zka78kv6se6kwx6gfcww33du6q3xcr33` | `stake_test1upkfae4jsqc8z0ax8vuf83twlrmxdgvat8rdyyu88gck7dqm9q4ly` |
| JAVA8 | `pool1m0l8cdz6yywsjmvcerv7sczz69pdmf5ayk6z7yw8qg39y4k5v0l` | `addr_test1qzn3hmqmm9mz840wjqg2z5qsq8zdzx74xagfs94levc2tawd2qljz9z5mhaykgvxtprud2s2knac9f4ct2v945wf3cvsl0rhy8` | `stake_test1urx4q0epz32dm7jtyxr9s37x4g9tf7uz56u94xz668ycuxgv46yjg` |
| JAVA9 | `pool1f6zck3zr0lcj3tdl9szlyrw3g8vng5ykjrpsegge77eaxv3ytd9` | `addr_test1qzykudzr6wr52s2hjzpvpvyzd4jjn08lw906635qwq98wv87sfqn0c4r5v75qy0jy996564l78ue90gl9vazgksdznyssheaze` | `stake_test1urlgysfhu236x02qz8ezzja2d2llr7vjh50jkw3ytgx3fjgaw9vet` |
