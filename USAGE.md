# USAGE — invocations & arguments

Quick reference so we never re-guess commands. All real work runs in the nix
dev shell; `make` is the entrypoint.

## Dev shell & build

```sh
nix develop                       # JDK 25, Gradle 9, jextract, libsodium-vrf
make                              # task menu (self-documenting)
make build                       # compile all modules
make test                        # unit + property tests (all modules)
make test MODULE=cbor            # restrict to one module
make test-unit MODULE=cbor       # JUnit 5 only
make test-property MODULE=cbor   # jqwik only
make test-watch MODULE=cbor      # TDD loop (continuous)
make verify-rules                # license + trailers + tech-debt + docs gates
make format                      # google-java-format + nixpkgs-fmt
```

Direct Gradle (inside `nix develop -c`): `gradle :cbor:test --tests '*Integer*'`.

## Network config (Preview / Preprod / Mainnet)

```sh
nix develop -c ./scripts/fetch-network-config.sh preview
# -> config/preview/{config,topology,*-genesis}.json   (gitignored)
# magic: preview=2, preprod=1, mainnet=764824073
```

## Git / GitHub

- Remote: `github:angerman/cardano-bean` (private), default branch `master`.
- Commits: no attribution/co-author trailers (enforced by the commit-msg hook).
- **Pushing changes under `.github/workflows/` needs a `workflow`-scoped
  credential.** git's macOS keychain helper may serve a stale `repo`-only PAT
  and the push is rejected. Workaround (gh's token has `workflow` scope):

  ```sh
  git push "https://x-access-token:$(gh auth token)@github.com/angerman/cardano-bean.git" master
  ```

  Ordinary (non-workflow) pushes work with a plain `git push`.

## Tech-debt ritual (rule 7)

`make tech-debt-check` warns at ≥50 commits since the last sweep. After a sweep,
`git rev-list --count HEAD > .tech-debt-baseline` and commit it.
See `lode/runbooks/tech-debt-ritual.md`.
