# Handoff — 2026-08-18 — Leios orphan RCA, ADR-20260817 remediation, repo cleanup

Written at the end of a long session. Everything below is either verified in this session or
explicitly marked as unverified. Where I was wrong earlier, the correction is recorded rather than
the original claim.

**Authority reminder:** local build/test/commit and owner-gated deploy/restart are fine. Push,
merge to master, remote creation, publication and credential rotation are not covered by anything
in this document.

---

## 0. Superseded — read this before §3, §4 and §5 (added 2026-08-18, later the same day)

The cleanup this document describes is **done**, and three of its claims were wrong when written.

- **§3 "None are merged. There is no single tree where all 28 coexist" was false at the time of
  writing.** All six branches had been merged into `fix/pooltool-test-api-key` eight hours earlier
  (`898b98d08`…`c2fdb2190`, 08-18 00:16–00:30), and this handoff's own commit is a descendant of all
  six. §3 also omits the entire 2026-08-18 full-codebase adversarial review and its remediations,
  which landed after those merges. Verify with `git merge-base --is-ancestor`, not with this prose.
- **§3's open `-10` decision had already been taken** in `10d5dc3e2`, which inverted the
  `LeiosProducerServiceW32Test` assertion and added a 382-line regression. Approved retroactively by
  the owner on 2026-08-18.
- **§4 correction (c) inverted the pins.** Bean Ops pinned **`b10d18f08`**; `efdb9be7b` appears only
  as the ROLLBACK target inside that pin's comment.
- **§7's `ops/darwin-2/Blake2b256.java` no longer exists** — `28fd08ffc` reverted it out as unreviewed
  scope creep. It survives only on `fix/adr-20260817-tx-ingest-bearer-collapse`, which was deleted as
  a merged branch on 2026-08-18; recover it from history if the blake2b helper is needed on darwin-2.

**What is now true.** `master` carries all of it (`9b859c765`), verified green — 90/90 tasks,
1104 classes, 7465 tests, 0 failures, `policy-check` clean. `ops/darwin-2/` and its guard test are
deleted here and live in `bitgongjakso/bean-ops@9b6dffc`. The local directory renames in §5 are done
and all 14 worktrees repaired. The fourth bundle is built and verified
(`0.1.0-cut.b6e24ac6e09e`) but **the pin was deliberately not moved to it** — that belongs to a deploy,
not to this cleanup. See `lode/runbooks/owner-gated-publication-actions.md` §2.

**§1 and §2 stand.** The Leios orphan problem in §2 is untouched and is still the live issue.

---

## 1. Live state — verified

| surface | bundle | state |
|---|---|---|
| mainnet `node-1` | `413557e22` | healthy; forged **and adopted** block 13820477 @ slot 195402301 (2026-08-17 12:09:52Z, 172 s adoption) |
| darwin-2 **leios** | `cardano-bean-549411804-darwin-arm64` | deployed 08-17 ~07:40Z; 0 bearer collapses; **forges but orphans** — see §2 |
| darwin-2 preview/preprod | `b2f3930e1` | untouched; lockstep with leios is already broken and has been for a while |

**Mainnet forge schedule** (from the node's own `leadership-650.ics`, never re-derive):

- slot **195582921** → **2026-08-19 14:20:12Z**
- slot **195739866** → **2026-08-21 09:55:57Z**

σ ≈ 0.0000855 ⇒ ~1–2 slots per 5-day epoch. **Do not deploy or restart node-1 near either slot.**
Adoption verdicts on record: 4 ADOPTED, 1 ORPHANED (Aug 8, reorg depth 6). Eleven scheduled slots
have no forge line, but the journal only retains back to **2026-07-25T14:30**, so absence there is
missing evidence, not a proven miss. ~3 of them fall inside the retained window and are worth
checking against KleioScan mainnet pool history.

**Deploy tags.** `deploy/darwin2-leios/20260817T073327Z` → `9816c8b1a` (cut retroactively; it had
run untagged since 08-13). The `549411804` deploy is **deliberately untagged** — nothing has been
proven on it yet (§2). Rollback is one line: `BUNDLE=…9816c8b1a…`, retained unmodified on the box,
plus `~/bean/leios/leios-supervisor.sh.pre-549411804`.

---

## 2. PRIORITY 1 — Leios forges, blocks orphan (task #66)

This is the live problem and the only thing costing us anything right now.

**What is true:**

- bean **is** elected, and increasingly: `leadership-41.ics` 35 slots → `-42` 67 → `-43` 58; `-44` exists.
- bean **sees its stake**: all three seated pools report `liveStake=1000000000000 delegators=1`.
- bean **is following**: at block 44286 / slot 947955, ahead of an explorer snapshot taken minutes earlier.
- bean **does forge**: blocks **43362** (slot 925702) and **43419** (slot 927271) after the deploy.
- **Neither landed.** Chain still reports `blocks_total=7` for BEAN1/2/4 (4/1/2). Both orphaned.
- **89 recent skips**, all the same shape:
  `not leading slot N: bean tip block X is behind a validated peer chain at block X+1 — provably behind the network by height, skipping`
  — consistently **exactly one block behind** at decision time.

**Reading:** this is not KES (fixed, `LED but skipped` = 0), not the bearer collapse (fixed, 0 since
boot), not election, not stake. It is a **~1-block lag at forge-decision time**: bean forges on a
tip one short of the best validated peer chain, so the block orphans. Closest existing item is
**task #41** ("adoption collapsed 98% → 12% — diffusion, not Leios").

**Next steps:** determine whether bean's adoption of the peer's latest block lags its own forge
decision by a beat, or whether the settled-frontier gate compares against a chain it has not
finished validating. Instrument the gap between "peer chain validated at X+1" and "our tip reaches
X+1". Consider whether `--forge-spin-to-boundary` / `--forge-spin-pre-boundary-ms 25` interacts.

**Also consider BEAN-ADR-20260817-05** (undeployed, §3): it poisons the genesis UTxO base, and its
own analysis says σ and reserves become correct against an **empty** UTxO base — "strictly more
inconsistent than before the fix". A seated pool producing orphans is a plausible downstream shape.
Related: task #55.

---

## 3. PRIORITY 2 — the six ADR-20260817 branches: merge, integrate, pin

All 28 findings from `lode/reports/2026-08-17-adversarial-review-post-e39230ff2.md` are remediated
across six branches off `85340483d`. **None are merged. There is no single tree where all 28
coexist with a full `make check` green.** That integration is the gate for everything downstream.

| branch | findings | commits |
|---|---|---|
| `fix/adr-20260817-tx-ingest-bearer-collapse` | -01 -02 -03 -04 -15 -16 | 10 (incl. supervisor pin `d0e1bc8e4`) — **DEPLOYED** |
| `fix/adr-20260817-genesis-snapshot` | -05 -06 -18 | 3 |
| `fix/adr-20260817-watchdogs` | -07 -08 -17 -20 | 5 |
| `fix/adr-20260817-leios-bls-cbor` | -10 -13 -14 -19 -23 -25 -26 | 7 |
| `fix/adr-20260817-ops-supervisor` | -11 -12 -21 -27 -28 | 5 (`0f9b9c1a9`) |
| `fix/adr-20260817-metrics-evidence` | -09 -22 -24 | 3 |

**Decisions the agents made that you should know about** (each disagreed with the report and gave
evidence; I concur with all five):

- **-08 remedy REJECTED.** The proposed "mempool non-empty and growing" corroboration does not
  discriminate — only an adopted block removes txs, so it is true on every frozen-tip tick.
  Measured: **96 fires/day vs the shipped gate's 0**, i.e. restoring the ~100/day plateau of task
  #48. Also corrected the in-source record: the founding incident was **~305 s and needed no
  restart**, not "~90 s, restart needed".
- **-14 fix REJECTED** — capturing `pool_owners` verbatim would make bean the only node emitting
  untagged sets (Conway `encodeSet` emits tag 258 at encoding version ≥ 9). The javadoc was
  overstated; normalisation is correct. Consequence: **-14 has no fail-without-fix test**, it is
  documentation plus characterization, recorded as such.
- **-18 fix REJECTED** — gating on `hasByronPrefix()` would reinstate the follow/forge schedule skew
  that `8a19231de` removed. Chose fail-closed instead.
- **-11 fix impossible as written** — `flock(1)` does not exist on macOS; `O_EXCL` via `noclobber`
  is the only option.
- **-17 arm NOT deleted** (against my stated lean) — it is dormant, not dead: load-bearing at
  f ≥ 0.08, with two existing regressions pinning it. The *log* was made honest instead.

**Open decision — needs you:** `LeiosProducerServiceW32Test.gateOnWithoutW32DataFallsBackToLegacy`
**asserts the -10 fail-open as correct**. The fix makes that path unreachable, so making
`buildCommitteeState` fail closed as defence-in-depth requires editing that test. Parked awaiting
explicit approval; the -10 fix itself is complete without it.

**After merging:** build a **fourth** bundle from post-merge master with `-PbeanCutSha` and pin
that. None of the three existing pin values is right (§4).

**-05 needs its own deploy window.** It invalidates every `db/<net>/utxo` genesis generation *by
construction* — that is the point, it discards the poisoned base — so first boot re-seeds and the
node re-folds (~24 min). No manual `rm -rf` needed. **Do not bundle it with anything urgent, and do
not deploy it near an elected slot.** Today's `549411804` deploy carried no genesis-reader change,
which is why it restarted clean with no re-fold — the hazard is `-05` specifically, not "anything at
`9816c8b1a` or later".

---

## 4. PRIORITY 3 — one authoritative `leios-supervisor.sh`, in Bean Ops

**Verified facts** (the earlier briefing was wrong on three counts, corrected here):

| location | tracked copy | lines | pin |
|---|---|---|---|
| `zw3rk/cardano-bean` | `ops/darwin-2/leios-supervisor.sh` | **642** | `549411804` |
| `bitgongjakso/cardano-bean` (remote: `bitgongjakso/bean-ops`) | `ops/darwin-2/leios-supervisor.sh` | **285** | **`efdb9be7b`** |
| `zw3rk/bean-pool-ops` | **none** | — | — |
| `kalxas/cardano-bean` | **none** | — | — |
| darwin-2, running | — | — | **`549411804`**, sha `5c2cee93…`, inode 6778885 |

Corrections to the earlier briefing: (a) the Bean Ops tree **is** on this machine; (b) it pins
`efdb9be7b`, **not** `b10d18f08` — and `efdb9be7b` appears in this repo's own comments as a rollback
target *older* than `b10d18f08`, so the "oldest surviving pin" hazard is worse than described;
(c) the box no longer runs `9816c8b1a` — it runs `549411804` as of 08-17.

**463 differing lines**, and Bean Ops is **less than half the size** (285 vs 642). This is a real
semantic merge, not a copy — Bean Ops is missing most of the operational history, RCA notes and
rollback pins. **This repo is the accurate side.**

**`zw3rk/bean-pool-ops` is not a third home.** It is a local-only staging repo (`0fc8240`, 11 signed
commits, 53 files, no remotes) holding the Dijkstra pool registration/submission tooling. Deliverable
14 already decided it is reconciled *into* Bean Ops, not kept — task #62. It contains no supervisor.

**Order (do not reorder):**

1. Merge the six branches; build and pin the fourth bundle from post-merge master.
2. Semantic-merge the 642-line version into Bean Ops, taking this repo's content as the base.
3. Confirm the deploy path reads from Bean Ops.
4. **Then** delete `ops/darwin-2/` from `zw3rk/cardano-bean`.

Deleting first strands the accurate copy and leaves `efdb9be7b` as the surviving tracked source.
Note also: the ops-supervisor branch moved the single-instance lock to a directory, so an old-script
and a new-script supervisor cannot see each other — **that changeover is stop-then-start, never
rolling.**

---

## 5. PRIORITY 4 — repo directory renames

The **remotes are already correct**; only the local directories are stale.

```
bitgongjakso/cardano-bean → git@github.com:bitgongjakso/bean-ops.git
kalxas/cardano-bean       → git@github.com:bitgongjakso/kalxas.git
```

So `bitgongjakso/kalxas` is not a boundary change — it is already the remote. (I objected to this
on a false premise; withdrawn.)

**Hazard:** these are real repos with **8 and 6 registered worktrees**. Git stores absolute paths in
`.git/worktrees/<name>/gitdir` and in each worktree's `.git` file, so a plain `mv` breaks all 14.

```bash
mv ~/Projects/bitgongjakso/cardano-bean ~/Projects/bitgongjakso/bean-ops
git -C ~/Projects/bitgongjakso/bean-ops worktree repair
git -C ~/Projects/bitgongjakso/bean-ops worktree list      # verify all 8 resolve

mv ~/Projects/kalxas/cardano-bean ~/Projects/bitgongjakso/kalxas
git -C ~/Projects/bitgongjakso/kalxas worktree repair
git -C ~/Projects/bitgongjakso/kalxas worktree list        # verify all 6
```

`worktree repair` may also need running *from* individual worktrees. **One file under
`zw3rk/cardano-bean` references the old absolute paths** and needs updating; no memory file does.
Nothing live depends on the directory names.

---

## 6. Corrections to the record — mistakes I made this session

Recorded so the next session does not inherit them as fact.

1. **I reported commit `4d889f559` clean having run only one test class.** The full
   `network-protocols` module was **red** — `Regression_txsub2_ingest_idle_deadline` pinned the old
   behaviour. Repaired on-branch; module now 130 classes / **737 tests / 0 failures**, which I re-ran
   myself. Lesson: module scope, not `--tests` scope, and read the XML.
2. **"0 of 35 elected slots landed in epoch 41" was unsupported.** It came from the explorer's
   `blocks_epoch`, which flipped 0 → 7 with no new blocks, so it is not a per-epoch counter. The
   claim is baked into `d0e1bc8e4`'s message and the supervisor comment — **both overstate it**.
   The 7 blocks were epoch 40 (slots < the 882070 epoch-40 tip). What does stand: 34 behind-skips
   and a ~2.3 h forge gap, from the node's own log.
3. **"The deploy did not restore forging" was wrong.** It forges — 2 blocks — they orphan. Different
   problem (§2).
4. **I launched four agents into one shared working tree**; one ran `git checkout -b` and reverted
   files under the others. No commits were lost. Always give each agent its own `git worktree`.
   (`make check`'s `find … -delete` also did not prune `.claude`; the metrics branch fixes that.)
5. **I objected to the kalxas rename on a false premise** — the remote was already
   `bitgongjakso/kalxas`.

---

## 7. Environment gotchas that cost time today

- **The SSH agent drops its identities repeatedly** (3× today). All keys are passphrase-protected,
  so nothing works until `ssh-add`. darwin-2 is reachable only as `ssh -J 10.0.0.33 darwin-2` — its
  own `.lan` name resolves to `10.1.0.4`, which has no route from this host.
- **darwin-2 has no python3** (`xcode-select` has no GUI session) and macOS `shasum`/LibreSSL cannot
  do blake2b-256. Use the BouncyCastle helper at `ops/darwin-2/Blake2b256.java`.
- **darwin-2 runs zsh**, which does not word-split unquoted variables — `$DIRS` arrives as one arg.
- **`installDist` without `-PbeanCutSha` produces `0.0.0-unpublished` jars**, destroying
  deployed-commit traceability. Always pass it; jars should read `0.1.0-cut.<12hex>`.
- **`BUNDLE` is set at supervisor script top, outside the `while` loop.** Killing only the JVM
  relaunches the *old* bundle — the deploy silently does nothing. Stop supervisor **and** JVM.
- Never `pkill -f FullNodeMain` — all three darwin-2 producers share that string. Kill by PID.
- The review report lives on branch `review/adversarial-post-e39230ff2`, not on master.

---

## 8. Everything else still open

Unchanged from the task list; not touched today: #14 (P5 Gate B), #17 (sentry fleet), #24 (voter_id
poisoning), #26 (#156 leader-stake check disabled on two producers), #29–#32 (swallow sites),
#33 (σ-7), #35 (#202), #36/#37/#40 (watchers), #38 (flaky test — surfaced again today),
#45, #47, #53, #54, #55, #56, #57 (live secrets — owner-only), #60 (publication policy),
#62 (bean-pool-ops reconciliation), #64 (LeiosFollowMain on the BouncyCastle Ed25519 fallback).

Two new findings from today worth their own items if they are not already tracked:

- **Capture sessions register in the shared `TxIngestActivity`**, so an observer session can hold
  the production hard backstop shut process-wide and act as evidence in `anotherSessionFedWithin`
  for unrelated peers. Latent today.
- **`responseNanos <= 0`** still permits the unbounded park that `-15` closed for `pollNanos`.
