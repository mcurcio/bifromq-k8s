#!/usr/bin/env bash
# Smoke test of a built plugin image (usage: scripts/smoke.sh <image>), run by CI on every build
# and runnable locally:
#   - the image holds exactly two files, /plugin.properties and /lib/bifromq-k8s.jar (pf4j's
#     plugin-directory layout);
#   - the jar's manifest names the plugin (Plugin-Id, Plugin-Class), and the descriptor names the
#     same one (id, class, version, provider);
#   - META-INF/extensions.idx names all three extensions;
#   - no package the broker supplies (or that must not load twice) is bundled;
#   - no example or README line pins a concrete plugin version (they go stale: write <version>);
#   - wherever the README says to mount a folder of your own over the broker's plugins folder, it says
#     read-only and names the subfolder it must hold: without that one the container does not start.
set -euo pipefail

image=${1:?usage: smoke.sh <image>}
want_id=bifromq-k8s
want_class=io.github.mcurcio.bifromq.k8s.MqttLoginPlugin
want_extensions=(
  io.github.mcurcio.bifromq.k8s.MqttLoginAuthProvider
  io.github.mcurcio.bifromq.k8s.MqttLoginClientBalancer
  io.github.mcurcio.bifromq.k8s.MqttLoginSettingProvider
)
# The broker's own (or not needed): slf4j, pf4j, the BifroMQ API, protobuf, micrometer, netty.
forbidden='^(org/slf4j/|org/pf4j/|org/apache/bifromq/|com/google/protobuf/|io/micrometer/|io/netty/)'
# Native libraries: one loaded by two class loaders fails.
native='\.(so|jnilib|dll|dylib)$|^META-INF/native/'

root=$(cd "$(dirname "$0")/.." && pwd)
pins=$(grep -rnE 'ghcr\.io/[^[:space:]]+/bifromq-k8s[:@]' "$root/examples" "$root/README.md" |
  grep -vE 'bifromq-k8s:<version>([^@]|$)' || true)
if [ -n "$pins" ]; then
  echo "FAIL: write <version>, not a concrete plugin version:" >&2
  echo "$pins" >&2
  exit 1
fi

# One line per paragraph, list item or table row: an indented line continues the one before it.
folder_steps=$(awk '/^ +[^ ]/ { sub(/^ +/, " "); printf "%s", $0; next } { printf "\n%s", $0 } END { print "" }' "$root/README.md" |
  grep -F "\`/home/bifromq/plugins\`" | grep -F 'folder of your own' || true)
incomplete=$(grep -vE "read-only folder of your own.*holding only an empty folder \`bifromq-k8s\`" <<<"$folder_steps" || true)
if [ -z "$folder_steps" ] || [ -n "$incomplete" ]; then
  echo "FAIL: the README must ask for a read-only folder of your own, holding only an empty folder \`bifromq-k8s\`:" >&2
  echo "${incomplete:-(no such instruction found)}" >&2
  exit 1
fi

work=$(mktemp -d)
container=""
cleanup() {
  if [ -n "$container" ]; then docker rm -f "$container" >/dev/null 2>&1 || true; fi
  rm -rf "$work"
}
trap cleanup EXIT

# A scratch image has no shell: list its files from an export of a created container.
container=$(docker create "$image" /none)
docker export "$container" > "$work/fs.tar"
files=$(tar -tf "$work/fs.tar" | grep -v -E '^(\./)?$|/$' | grep -v -E '^(\./)?(\.dockerenv|dev/|proc/|sys/|etc/(hostname|hosts|resolv\.conf|mtab))' | sort || true)
echo "image files:"
echo "$files"
if [ "$files" != "$(printf 'lib/bifromq-k8s.jar\nplugin.properties')" ]; then
  echo "FAIL: the image must hold exactly plugin.properties and lib/bifromq-k8s.jar" >&2
  exit 1
fi
tar -xf "$work/fs.tar" -C "$work" plugin.properties lib/bifromq-k8s.jar
jar="$work/lib/bifromq-k8s.jar"

manifest=$(unzip -p "$jar" META-INF/MANIFEST.MF | tr -d '\r')
descriptor=$(tr -d '\r' <"$work/plugin.properties")
echo "$manifest"
echo "$descriptor"
manifest_value() { awk -v k="$1: " 'index($0, k) == 1 { print substr($0, length(k) + 1) }' <<<"$manifest"; }
descriptor_value() { awk -v k="$1=" 'index($0, k) == 1 { print substr($0, length(k) + 1) }' <<<"$descriptor"; }
test "$(manifest_value Plugin-Id)" = "$want_id" || { echo "FAIL: Plugin-Id is not $want_id" >&2; exit 1; }
test "$(manifest_value Plugin-Class)" = "$want_class" || { echo "FAIL: Plugin-Class is not $want_class" >&2; exit 1; }
for pair in Plugin-Id:plugin.id Plugin-Class:plugin.class Plugin-Version:plugin.version Plugin-Provider:plugin.provider; do
  m=$(manifest_value "${pair%%:*}")
  d=$(descriptor_value "${pair##*:}")
  if [ -z "$m" ] || [ "$m" != "$d" ]; then
    echo "FAIL: the manifest's ${pair%%:*} ($m) and plugin.properties' ${pair##*:} ($d) differ" >&2
    exit 1
  fi
done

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

echo "OK: $image holds only the plugin directory for $want_id: its descriptor and its jar, with three extensions and no forbidden package"
