#!/usr/bin/env bash
# Smoke test of a built plugin image (usage: scripts/smoke.sh <image>), run by CI on every build
# and runnable locally:
#   - the image holds exactly one file, /bifromq-kubernetes-auth.jar;
#   - the jar's manifest names the plugin (Plugin-Id, Plugin-Class);
#   - META-INF/extensions.idx names both extensions;
#   - no package the broker supplies (or that must not load twice) is bundled.
set -euo pipefail

image=${1:?usage: smoke.sh <image>}
want_id=bifromq-kubernetes-auth
want_class=io.github.mcurcio.bifromq.kubernetesauth.MqttLoginPlugin
want_extensions=(
  io.github.mcurcio.bifromq.kubernetesauth.MqttLoginAuthProvider
  io.github.mcurcio.bifromq.kubernetesauth.MqttLoginClientBalancer
)
# The broker's own (or not needed): slf4j, pf4j, the BifroMQ API, protobuf, micrometer, netty.
forbidden='^(org/slf4j/|org/pf4j/|org/apache/bifromq/|com/google/protobuf/|io/micrometer/|io/netty/)'
# Native libraries: one loaded by two class loaders fails.
native='\.(so|jnilib|dll|dylib)$|^META-INF/native/'

work=$(mktemp -d)
container=""
cleanup() {
  [ -n "$container" ] && docker rm -f "$container" >/dev/null 2>&1 || true
  rm -rf "$work"
}
trap cleanup EXIT

# A scratch image has no shell: list its files from an export of a created container.
container=$(docker create "$image" /none)
docker export "$container" > "$work/fs.tar"
files=$(tar -tf "$work/fs.tar" | grep -v -E '^(\./)?$|/$' | grep -v -E '^(\./)?(\.dockerenv|dev/|proc/|sys/|etc/(hostname|hosts|resolv\.conf|mtab))' || true)
echo "image files:"
echo "$files"
if [ "$files" != "bifromq-kubernetes-auth.jar" ]; then
  echo "FAIL: the image must hold exactly bifromq-kubernetes-auth.jar" >&2
  exit 1
fi
tar -xf "$work/fs.tar" -C "$work" bifromq-kubernetes-auth.jar
jar="$work/bifromq-kubernetes-auth.jar"

manifest=$(unzip -p "$jar" META-INF/MANIFEST.MF | tr -d '\r')
echo "$manifest"
grep -qx "Plugin-Id: $want_id" <<<"$manifest" || { echo "FAIL: Plugin-Id is not $want_id" >&2; exit 1; }
grep -qx "Plugin-Class: $want_class" <<<"$manifest" || { echo "FAIL: Plugin-Class is not $want_class" >&2; exit 1; }

extensions=$(unzip -p "$jar" META-INF/extensions.idx | tr -d '\r' | grep -v '^#' | sort)
want=$(printf '%s\n' "${want_extensions[@]}" | sort)
if [ "$extensions" != "$want" ]; then
  echo "FAIL: extensions.idx lists:" >&2
  echo "$extensions" >&2
  exit 1
fi

entries=$(unzip -Z1 "$jar")
bad=$(grep -E "$forbidden|$native" <<<"$entries" || true)
if [ -n "$bad" ]; then
  echo "FAIL: bundled packages the broker supplies, or native libraries:" >&2
  echo "$bad" | head -20 >&2
  exit 1
fi

echo "OK: $image holds only the plugin jar, named $want_id, with both extensions and no forbidden package"
