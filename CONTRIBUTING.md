# Contributing

Issues and pull requests are welcome.

## Building

Everything builds in Docker (Engine 28 or later for the live test); no Java, Maven or Node is
needed on the host. See the README's "Building and testing":

```bash
docker buildx build -t bifromq-k8s .   # compiles and runs every unit test
scripts/smoke.sh bifromq-k8s
scripts/release-build.sh 0.0.0-dev
livetest/run.sh
```

CI (`.github/workflows/ci.yml`) runs the same on every pull request, plus actionlint and
shellcheck.

## The type definition

`deploy/mqttlogin-crd.yaml` is the type's one definition, edited by hand, and each release
attaches it byte for byte. A change to it changes `LoginValidator` too (the plugin applies the
type's rules again); `SchemaContractTest` fails when the two disagree. A change that existing
objects would break is a breaking change (below) and gets a new version name in the type.

## Commits and releases

Releases are automatic: every merge to `main` runs
[semantic-release](https://semantic-release.gitbook.io/), which reads the
[Conventional Commits](https://www.conventionalcommits.org/) since the last release, tags the
version, writes the GitHub Release with its assets and notes (the release notes are the
changelog), and publishes the image. Nobody tags or edits a version by hand; the version
lives only in the tag.

| Commit type | Release |
|---|---|
| `fix:` | patch |
| `feat:` | minor |
| `feat!:`, `fix!:` or a `BREAKING CHANGE:` footer | major |
| `build(deps):` (a dependency the jar bundles) | patch |
| `docs:`, `test:`, `ci:`, `chore:`, `refactor:` | none |

Pull requests are merged with a merge commit, which keeps every commit of the branch. So write each
commit as a Conventional Commit: the highest type among them decides the release, and the notes
list each. The pull request's title decides nothing.
