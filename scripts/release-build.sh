#!/usr/bin/env bash
# Builds the release assets for one version into dist/ (usage: scripts/release-build.sh <version>):
#   dist/bifromq-k8s-<version>.jar  the plugin jar (every unit test runs first)
#   dist/mqttlogin-crd.yaml         deploy/mqttlogin-crd.yaml, byte for byte
#   dist/SHA256SUMS                 sha256 of both
#   dist/plugin.properties          the jar's pf4j descriptor, for the release image
#                                   (--build-context jar=dist); not a release asset
# semantic-release runs it as its prepare step; CI runs it on every pull request with a made-up
# version, so a broken release build fails before it reaches main. Needs Docker with buildx.
set -euo pipefail

version=${1:?usage: scripts/release-build.sh <version>}
root=$(cd "$(dirname "$0")/.." && pwd)
dist=$root/dist

rm -rf "$dist"
mkdir -p "$dist"
# BUILDX_CACHE_FROM (optional): a buildx --cache-from value, e.g. CI's shared cache, so the
# dependency layer is not downloaded again.
cache=()
if [ -n "${BUILDX_CACHE_FROM:-}" ]; then cache=(--cache-from "$BUILDX_CACHE_FROM"); fi
docker buildx build ${cache[@]+"${cache[@]}"} --target jar --build-arg "VERSION=$version" --output "type=local,dest=$dist" "$root"
cp "$root/deploy/mqttlogin-crd.yaml" "$dist/mqttlogin-crd.yaml"

jar="bifromq-k8s-$version.jar"
test -f "$dist/$jar" || { echo "release-build: $dist/$jar was not built" >&2; exit 1; }
test -f "$dist/plugin.properties" || { echo "release-build: $dist/plugin.properties was not built" >&2; exit 1; }
grep -qxF "plugin.version=$version" "$dist/plugin.properties" ||
  { echo "release-build: plugin.properties does not name version $version" >&2; exit 1; }
cd "$dist"
if command -v sha256sum >/dev/null; then
  sha256sum "$jar" mqttlogin-crd.yaml >SHA256SUMS
else
  shasum -a 256 "$jar" mqttlogin-crd.yaml >SHA256SUMS
fi
cat SHA256SUMS
