#!/usr/bin/env bash
# Live test of bifromq-k8s: the official BifroMQ image with the plugin image mounted as
# a subfolder of a plugins folder of our own, a real Kubernetes API server (k3s) holding the MqttLogin type and objects,
# and real MQTT clients (mosquitto). Needs only Docker; CI runs it on every pull request. See
# README.md for what each check proves and how to read the results.
#
# Usage: livetest/run.sh        (from anywhere)
#   PLUGIN_IMAGE=<ref>  test that image instead of building one from this checkout
#   LIVETEST_DIR=<dir>  where results and logs go (default: livetest/.work, gitignored)
#   STATUS_PORT=<port>  host port for the plugin's status server (default 19180; part 8's second
#                       broker takes the next port, part 10's fourth the one after; part 9's third
#                       broker serves none)
#   KEEP=1              leave the containers running afterwards (remove with: run.sh clean)
set -euo pipefail

here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/.." && pwd)
work=${LIVETEST_DIR:-$here/.work}
status_port=${STATUS_PORT:-19180}
broken_port=$((status_port + 1))
unsafe_port=$((status_port + 2))

# Pinned images: the broker release the plugin is built for; k3s stands in for a cluster's API.
k3s_image=rancher/k3s:v1.36.7-k3s1@sha256:554a006738a9a290295ac4bcd3c14ec850e75da3bec7b112da4131d5f9ab202f
broker_image=apache/bifromq:4.0.1-incubating@sha256:4f1e0f617d7666e4c218e8dfc9de4ca36fd6cd674c372017b5ec75e6b9fdfe95
mqtt_image=eclipse-mosquitto:2.0.23@sha256:6a332cc7a8dbe011cbc076180cbb76b37c6f0f55809682ea08e7980ef0112ad9
plugin_image=${PLUGIN_IMAGE:-bifromq-k8s:livetest}

# The plugins folder, as the README's "The plugins folder" gives it: a read-only folder of our own over
# the image's (which hides the demo plugin there), holding one empty folder for the plugin image to
# be mounted on.
plugins_dir=/home/bifromq/plugins
plugin_mounts=(
  -v "$work/plugins:$plugins_dir:ro"
  --mount "type=image,source=$plugin_image,target=$plugins_dir/bifromq-k8s"
)

net=bifromq-livetest
k3s=livetest-k3s
broker=livetest-bifromq
broken=livetest-broken
empty=livetest-empty
unsafe=livetest-unsafe
tools=livetest-mqtt
knocker=livetest-knocker
namespace=livetest
# The type is installed under a group other than the default, the way the README says, and the
# plugin is told that group: this tests the configurable group end to end.
default_group=mqtt.mcurcio.github.io
group=mqtt.example.com
# The broker JVM options under test, as the README's broker settings give them: every protocol off
# until the plugin's setting provider switches it on, the disconnect-check interval, and no grant on error.
check_interval=5
protocols_off="-DMQTT3Enabled=false -DMQTT4Enabled=false -DMQTT5Enabled=false -Dsetting_provide_init_value=true"
extra_jvm_opts="$protocols_off -Dclient_redirect_check_interval_seconds=$check_interval -DByPassPermCheckError=false"
heap_opts="-Xms256m -Xmx512m -XX:MaxDirectMemorySize=256m"
# mosquitto_sub retries a lost connection after 1 s (libmosquitto's default reconnect delay).
reconnect_delay=1
# "Within about 5 s": the check interval plus 2 s for the watch event and the close.
close_budget=$((check_interval + 2))

passed=0
failed=0
results=$work/results.txt

# ---------------------------------------------------------------- helpers

log() { printf '%s\n' "$*" | tee -a "$results"; }
evidence() { sed 's/^/      | /' | tee -a "$results"; }
pass() { passed=$((passed + 1)); log "  PASS $*"; }
fail() { failed=$((failed + 1)); log "  FAIL $*"; }
# check <description> <command...>: one PASS or FAIL line.
check() {
  local what=$1
  shift
  if "$@"; then pass "$what"; else fail "$what"; fi
}
has() { grep -q -E -- "$2" <<<"$1"; }
lacks() { ! grep -q -i -E -- "$2" <<<"$1"; }
count() { grep -c -E -- "$2" <<<"$1" || true; }
hms() { python3 -c 'import sys, time; print(time.strftime("%H:%M:%S", time.gmtime(float(sys.argv[1]))))' "$1"; }

kc() { docker exec -i "$k3s" kubectl "$@"; }
mq() { docker exec "$tools" "$@"; }
now() { python3 -c 'import time; print(f"{time.time():.3f}")'; }
secs() { awk -v a="$1" -v b="$2" 'BEGIN { printf "%.1f", b - a }'; }
le() { awk -v a="$1" -v b="$2" 'BEGIN { exit !(a <= b) }'; }

sha256() {
  if command -v sha256sum >/dev/null; then
    printf %s "$1" | sha256sum | cut -d' ' -f1
  else
    printf %s "$1" | shasum -a 256 | cut -d' ' -f1
  fi
}

# Every login's password is pw-<client id>-<generation>; a rotation bumps the generation.
password() { printf 'pw-%s-%s' "$1" "${2:-1}"; }

# acl <effect>:<action>[,<action>]:<filter> ...: an acl JSON list, one entry per argument
# (acl allow:publish,subscribe:a/# deny:publish:a/b).
acl() {
  local entry effect actions filter list='' sep=''
  for entry in "$@"; do
    IFS=: read -r effect actions filter <<<"$entry"
    list+="$sep{\"filter\":\"$filter\",\"actions\":[\"${actions//,/\",\"}\"],\"effect\":\"$effect\"}"
    sep=,
  done
  printf '[%s]' "$list"
}

# login_json <client id> <generation> <acl JSON list>: one MqttLogin object. A new generation is a
# new password, so a new passwordHash.
login_json() {
  printf '{"apiVersion":"%s/v2","kind":"MqttLogin",' "$group"
  printf '"metadata":{"name":"%s","namespace":"%s"},' "$1" "$namespace"
  printf '"spec":{"clientId":"%s","passwordHash":"sha256:%s","acl":%s}}' \
    "$1" "$(sha256 "$(password "$1" "$2")")" "$3"
}
create_login() { login_json "$@" | kc create -f - >/dev/null; }
replace_login() { login_json "$@" | kc replace -f - >/dev/null; }

# wait_until <seconds> <command...>: retries once a second.
wait_until() {
  local limit=$1 i
  shift
  for ((i = 0; i < limit; i++)); do
    if "$@" >/dev/null 2>&1; then return 0; fi
    sleep 1
  done
  return 1
}

metric() { curl -fsS "http://127.0.0.1:$status_port/metrics" | awk -v m="$1" '$1 == m { print $2 }'; }
metric_is() { [ "$(metric "$1")" = "$2" ]; }
ready_code() { curl -s -o /dev/null -w '%{http_code}' "http://127.0.0.1:$status_port/ready" || true; }
is_ready() { [ "$(ready_code)" = 200 ]; }

# sub <container suffix> <client id> <3|5> <topic...> [-- extra mosquitto_sub args]: a long-lived
# subscriber in its own container. -t gives it a terminal, so its debug lines are written (and
# time-stamped by docker logs -t) as they happen.
sub() {
  local name=$1 id=$2 version=$3
  shift 3
  local args=() topics=()
  while [ $# -gt 0 ] && [ "$1" != "--" ]; do topics+=(-t "$1"); shift; done
  if [ $# -gt 0 ]; then
    shift
    args=("$@")
  fi
  if [ "$version" = 3 ]; then version=mqttv311; fi
  docker run -d -t --name "livetest-sub-$name" --network "$net" "$mqtt_image" \
    mosquitto_sub -d -v -V "$version" -h "$broker" -i "$id" -u "$id" -P "$(password "$id")" \
    "${topics[@]}" ${args[@]+"${args[@]}"} >/dev/null
}
sub_logs() { docker logs -t "livetest-sub-$1" 2>&1; }
subscribed() { sub_logs "$1" | grep -q -E 'Subscribed \(mid: 1\): 0'; }
running() { [ "$(docker inspect -f '{{.State.Running}}' "$1" 2>/dev/null)" = true ]; }
stopped() { ! running "$1"; }

# log_time <container> <regex> [occurrence]: epoch seconds of the n-th matching docker log line.
log_time() {
  docker logs -t "$1" 2>&1 | python3 -c '
import datetime, re, sys
pattern, want = re.compile(sys.argv[1]), int(sys.argv[2])
for line in sys.stdin:
    stamp, _, rest = line.partition(" ")
    if pattern.search(rest):
        want -= 1
        if want == 0:
            whole, _, frac = stamp.rstrip("Z").partition(".")
            at = datetime.datetime.fromisoformat(whole).replace(tzinfo=datetime.timezone.utc)
            print("%.3f" % (at.timestamp() + float("0." + (frac or "0"))))
            break
' "$2" "${3:-1}"
}

# One connect-and-go client; prints its debug output and returns its exit status.
pub() { mq mosquitto_pub -d -h "$broker" "$@" 2>&1; }

clean() {
  local c
  for c in $(docker ps -aq --filter "name=^livetest-"); do docker rm -f "$c" >/dev/null 2>&1 || true; done
  docker network rm "$net" >/dev/null 2>&1 || true
}

save_logs() {
  mkdir -p "$work/logs"
  docker exec "$broker" sh -c 'cat logs/info.log' >"$work/logs/broker-info.log" 2>/dev/null || true
  docker exec "$broker" sh -c 'cat logs/plugin.log logs/warn.log logs/error.log' \
    >"$work/logs/broker-plugin-warn-error.log" 2>/dev/null || true
  curl -fsS "http://127.0.0.1:$status_port/metrics" >"$work/logs/metrics.txt" 2>/dev/null || true
  local c
  for c in "$broker" "$broken" "$empty" "$unsafe" "$knocker"; do docker logs -t "$c" >"$work/logs/$c.log" 2>&1 || true; done
  docker exec "$broken" sh -c 'cat logs/plugin.log' >"$work/logs/$broken-plugin.log" 2>/dev/null || true
  docker exec "$empty" sh -c 'cat logs/plugin.log logs/info.log' >"$work/logs/$empty-plugin-info.log" 2>/dev/null || true
  docker exec "$unsafe" sh -c 'cat logs/plugin.log' >"$work/logs/$unsafe-plugin.log" 2>/dev/null || true
  for c in $(docker ps -a --format '{{.Names}}' --filter 'name=^livetest-sub-'); do
    docker logs -t "$c" >"$work/logs/$c.log" 2>&1 || true
  done
}

finish() {
  local status=$?
  save_logs
  if [ "${KEEP:-}" != 1 ]; then
    clean
    # The service-account token: never left behind, so the work folder holds only results and logs.
    rm -rf "$work/sa"
  fi
  log ""
  log "passed=$passed failed=$failed (results: $results, logs: $work/logs)"
  if [ "$failed" -gt 0 ] || [ "$status" -ne 0 ]; then exit 1; fi
}

if [ "${1:-}" = clean ]; then
  clean
  exit 0
fi

# ---------------------------------------------------------------- setup

clean
rm -rf "$work/plugins"
mkdir -p "$work/sa" "$work/crd" "$work/plugins/bifromq-k8s"
: >"$results"
trap finish EXIT

log "== setup"
server=$(docker version --format '{{.Server.Version}}')
if [ "${server%%.*}" -lt 28 ]; then
  log "Docker Engine $server: image mounts (--mount type=image) need 28 or later"
  exit 1
fi
if [ -z "${PLUGIN_IMAGE:-}" ]; then
  log "building $plugin_image from $repo (runs the plugin's unit tests)"
  # BUILDX_CACHE_FROM (optional): a buildx --cache-from value, as in scripts/release-build.sh.
  cache=()
  if [ -n "${BUILDX_CACHE_FROM:-}" ]; then cache=(--cache-from "$BUILDX_CACHE_FROM"); fi
  docker buildx build -q ${cache[@]+"${cache[@]}"} --load -t "$plugin_image" "$repo" >/dev/null
fi
docker pull -q "$k3s_image" >/dev/null
docker pull -q "$broker_image" >/dev/null
docker pull -q "$mqtt_image" >/dev/null
docker network create "$net" >/dev/null

# The type, regrouped with the README's kustomize patch ("Installing under another group").
cp "$repo/deploy/mqttlogin-crd.yaml" "$work/crd/mqttlogin-crd.yaml"
cat >"$work/crd/kustomization.yaml" <<KUSTOMIZATION
apiVersion: kustomize.config.k8s.io/v1beta1
kind: Kustomization
resources:
  - mqttlogin-crd.yaml
patches:
  - target:
      kind: CustomResourceDefinition
      name: mqttlogins.$default_group
    patch: |-
      - op: replace
        path: /spec/group
        value: $group
      - op: replace
        path: /metadata/name
        value: mqttlogins.$group
KUSTOMIZATION

docker run -d --name "$k3s" --hostname k3s --network "$net" --privileged \
  -v "$work/crd:/livetest-crd:ro" \
  --tmpfs /run --tmpfs /var/run "$k3s_image" server --tls-san k3s \
  --disable traefik,servicelb,metrics-server,local-storage,coredns >/dev/null
wait_until 120 kc get --raw /readyz || { log "the API server never became ready"; exit 1; }
log "API server: $(kc version 2>/dev/null | grep Server)"

kc apply -k /livetest-crd >/dev/null
kc wait --for=condition=Established "crd/mqttlogins.$group" --timeout=60s >/dev/null
log "type installed as: $(kc get crd -o name | grep mqttlogins | tr '\n' ' ')"
kc create namespace "$namespace" >/dev/null
# The broker's service account may only read the type (examples/rbac.yaml), never Secrets.
kc -n "$namespace" create serviceaccount bifromq >/dev/null
# examples/rbac.yaml and examples/mqttlogin.yaml, moved to this run's group and namespace.
example() { sed -e "s/$default_group/$group/g" -e "s/namespace: mqtt\$/namespace: $namespace/" "$repo/examples/$1"; }
example rbac.yaml | kc apply -f - >/dev/null
as_broker="--as=system:serviceaccount:$namespace:bifromq"
log "service account may watch mqttlogins: $(kc auth can-i watch "mqttlogins.$group" -n "$namespace" "$as_broker" || true)"
log "service account may list secrets: $(kc auth can-i list secrets -n "$namespace" "$as_broker" || true)"

# What Kubernetes mounts in a pod: the token, the API server's CA and the pod's namespace.
kc -n "$namespace" create token bifromq --duration=2h >"$work/sa/token"
docker exec "$k3s" cat /var/lib/rancher/k3s/server/tls/server-ca.crt >"$work/sa/ca.crt"
printf %s "$namespace" >"$work/sa/namespace"

create_login canary 1 "$(acl allow:publish,subscribe:canary/#)"
create_login reader 1 "$(acl allow:subscribe:w1/# allow:subscribe:w2/#)"
create_login writer 1 "$(acl allow:publish,subscribe:w1/#)"
for id in rot3 rot5 del3 del5; do create_login "$id" 1 "$(acl "allow:publish,subscribe:$id/#")"; done
create_login monitor 1 "$(acl allow:subscribe:rot3/# allow:subscribe:rot5/# allow:subscribe:del3/# allow:subscribe:del5/#)"
# A bridge publishing into a shared discovery tree, kept off its status topic by a deny entry.
create_login bridge 1 "$(acl allow:publish:disc/# deny:publish:disc/status allow:subscribe:disc/status)"
# A listener allowed everything but one branch, which a deny entry takes out.
create_login watcher 1 "$(acl allow:subscribe:# deny:subscribe:disc/private/#)"
# A login whose object a finalizer holds back when it is deleted.
create_login held 1 "$(acl allow:publish,subscribe:held/#)"
kc -n "$namespace" patch mqttlogin held --type merge -p '{"metadata":{"finalizers":["example.com/hold"]}}' >/dev/null
create_login sharer 1 "$(acl allow:subscribe:canary/#)"
log "logins: $(kc -n "$namespace" get mqttlogins -o name | tr '\n' ' ')"

docker run -d --name "$tools" --network "$net" --entrypoint sleep "$mqtt_image" infinity >/dev/null
# Two bad logins, a made-up one and the canary's with a wrong password, keep trying the broker one
# after the other, over MQTT 5 and 3.1.1, from before it starts until after it has accepted a real
# login. Part 1 judges every answer. -t, as in sub: each line is written, and time-stamped, as it happens.
# shellcheck disable=SC2016 # $1 is the inner shell's.
docker run -d -t --name "$knocker" --network "$net" --entrypoint sh "$mqtt_image" -c '
  while true; do
    for version in 5 mqttv311; do
      for login in intruder canary; do
        timeout 10 mosquitto_pub -d -h "$1" -V "$version" -q 1 -i "$login" -u "$login" -P wrong -t canary/x -m hi
      done
    done
    sleep 1
  done' knocker "$broker" >/dev/null
docker run -d --name "$broker" --hostname bifromq --network "$net" \
  -p "127.0.0.1:$status_port:9180" \
  "${plugin_mounts[@]}" \
  -v "$here/standalone.yml:/home/bifromq/conf/standalone.yml:ro" \
  -v "$work/sa:/var/run/secrets/kubernetes.io/serviceaccount:ro" \
  -e KUBERNETES_SERVICE_HOST=k3s -e KUBERNETES_SERVICE_PORT=6443 \
  -e MQTTLOGIN_API_GROUP="$group" \
  -e EXTRA_JVM_OPTS="$extra_jvm_opts" -e JVM_HEAP_OPTS="$heap_opts" \
  "$broker_image" >/dev/null
started=$(now)
wait_until 120 is_ready || { log "the plugin never became ready"; exit 1; }
log "plugin /ready answered 200 after $(secs "$started" "$(now)") s"
canary_ok() { pub -V mqttv311 -i canary -u canary -P "$(password canary)" -t canary/up -m up; }
wait_until 120 canary_ok || { log "the broker never accepted the canary's login"; exit 1; }
log "first accepted login after $(secs "$started" "$(now)") s (broker warm-up)"
broker_started=$(docker inspect -f '{{.State.StartedAt}}' "$broker")
accepted_at=$(now)
# Go on until each bad login has had two more answers (one per version). A broker still warming up
# refuses a valid login too, so only answers from now on show that the bad ones alone are refused.
answered_since() {
  [ "$(docker logs --since "$accepted_at" "$knocker" 2>&1 | grep -c "Client $1 received CONNACK")" -ge 2 ]
}
knocked_after() { answered_since intruder && answered_since canary; }
wait_until 90 knocked_after || true
docker stop -t 1 "$knocker" >/dev/null

# ---------------------------------------------------------------- 1. the plugin loads

log ""
log "== 1. the plugin loads, and the demo plugin is not used"
demo=$(docker run --rm --entrypoint ls "$broker_image" "$plugins_dir" | grep '^demo-plugin-.*\.jar$' || true)
plugins=$(docker exec "$broker" sh -c 'cd "$1" && find . -type f | sort' find "$plugins_dir")
loaded=$(docker exec "$broker" sh -c 'grep -h -E "Loaded plugin|Auth provider plugin type|Client balancer loaded|Setting provider plugin|demo" logs/info.log logs/plugin.log' || true)
printf 'in the broker image: %s\nplugins folder:\n%s\n%s\n' "$demo" "$plugins" "$loaded" | evidence
check "the broker image ships a demo plugin in its plugins folder (so hiding it matters)" test -n "$demo"
check "the plugins folder holds only the plugin's directory (the demo plugin is hidden)" \
  test "$plugins" = "$(printf './bifromq-k8s/lib/bifromq-k8s.jar\n./bifromq-k8s/plugin.properties')"
check "the plugins folder is read-only to the broker" \
  bash -c "! docker exec '$broker' touch '$plugins_dir/x' 2>/dev/null"
# Why the README asks for the empty subfolder: a read-only folder without it gives the image no place.
mkdir -p "$work/no-subfolder"
no_subfolder=0
out=$(docker run --rm --network none --entrypoint true -v "$work/no-subfolder:$plugins_dir:ro" \
  --mount "type=image,source=$plugin_image,target=$plugins_dir/bifromq-k8s" "$broker_image" 2>&1) || no_subfolder=$?
evidence <<<"$out"
check "with a read-only folder that lacks the subfolder, the container does not start" test "$no_subfolder" = 125
check "because the subfolder cannot be created" has "$out" "$plugins_dir/bifromq-k8s.*read-only file system"
check "exactly one plugin loaded" test "$(count "$loaded" 'Loaded plugin:')" = 1
check "the plugin loaded is bifromq-k8s" has "$loaded" 'Loaded plugin: bifromq-k8s@'
check "the auth provider is MqttLoginAuthProvider" \
  has "$loaded" 'Auth provider plugin type: io\.github\.mcurcio\.bifromq\.k8s\.MqttLoginAuthProvider'
check "the client balancer is MqttLoginClientBalancer" \
  has "$loaded" 'Client balancer loaded: io\.github\.mcurcio\.bifromq\.k8s\.MqttLoginClientBalancer'
check "the setting provider is MqttLoginSettingProvider" \
  has "$loaded" 'Setting provider plugin type: io\.github\.mcurcio\.bifromq\.k8s\.MqttLoginSettingProvider'
check "nothing from the demo plugin is named" lacks "$loaded" demo
out=$(mq wget -O - "http://$broker:9090/metrics" 2>&1) || true
head -5 <<<"$out" | evidence
check "the demo plugin's open metrics server (port 9090) is not running" has "$out" 'Connection refused'

# The bad logins that ran from before the broker started.
bad=$(docker logs "$knocker" 2>&1)
bad_after=$(docker logs --since "$accepted_at" "$knocker" 2>&1)
first_refused=$(log_time "$knocker" 'received CONNACK')
{ grep -o -E 'received CONNACK \([0-9]+\)' <<<"$bad" | sort | uniq -c; } | evidence
log "  measured: bad logins from before the start; first answered $(secs "$started" "${first_refused:-$started}") s after it, a real login accepted after $(secs "$started" "$accepted_at") s"
check "bad logins reached the broker while it was starting, before it accepted a real one" \
  le "${first_refused:-9999999999}" "$accepted_at"
check "a bad login was never accepted, from the broker's first answer on" lacks "$bad" 'CONNACK \(0\)'
check "and none published a message" lacks "$bad" 'received PUBACK'
for login in intruder canary; do
  for code in 134 4; do
    check "once a real login is accepted, the bad login as $login is refused by the plugin ($code)" \
      has "$bad_after" "Client $login received CONNACK \($code\)"
  done
done
check "the type is installed only under the configured group $group" \
  test "$(kc get crd -o name | grep -c mqttlogins)" = 1
check "the first full read went through the service account" metric_is mqtt_login_full_reads_total'{result="success"}' 1.0
check "the table holds the 12 logins" metric_is mqtt_login_logins 12.0

# ---------------------------------------------------------------- 5. JVM options

log ""
log "== 5. the JVM options set through the official start script reach the JVM"
cmdline=$(docker exec "$broker" sh -c 'tr "\0" " " </proc/1/cmdline')
props=$(docker exec "$broker" sh -c 'grep -h -E "BifroMQSysProp: client_redirect_check_interval_seconds|Setting: (ByPassPermCheckError|MQTT[345]Enabled)=" logs/info.log' || true)
printf 'pid 1: %s\n%s\n' "$cmdline" "$props" | evidence
for opt in $extra_jvm_opts $heap_opts; do
  check "the JVM command line holds $opt" has "$cmdline" " $opt( |$)"
done
check "the broker read client_redirect_check_interval_seconds=$check_interval" \
  has "$props" "BifroMQSysProp: client_redirect_check_interval_seconds=$check_interval"
check "the broker's grant-on-error setting is off" has "$props" 'Setting: ByPassPermCheckError=false'
for protocol in 3 4 5; do
  check "the broker's own MQTT${protocol}Enabled is off (the plugin switches it on)" has "$props" "Setting: MQTT${protocol}Enabled=false"
done
# The broker's HTTP API asks for no login. With it on, this same request answers 200.
out=$(mq wget -S -O - --post-data=x --header='tenant_id: default' --header='topic: canary/x' \
  --header='client_type: x' --header='qos: 0' "http://$broker:8091/pub" 2>&1) || true
evidence <<<"$out"
check "the broker's HTTP API, which would publish without a login, is off" has "$out" 'Connection refused'

# ---------------------------------------------------------------- 2. logins and rights

log ""
log "== 2. logins and rights"
out=$(pub -V mqttv311 -i canary -u canary -P "$(password canary)" -t canary/x -m hi) || true
check "MQTT 3.1.1, right password: accepted" has "$out" 'received CONNACK \(0\)'
out=$(pub -V 5 -i canary -u canary -P "$(password canary)" -t canary/x -m hi) || true
check "MQTT 5, right password: accepted" has "$out" 'received CONNACK \(0\)'
# All three protocols are off in the broker's own settings: these logins prove the plugin's setting
# provider switched each on for the plugin's tenant.
out=$(pub -V mqttv31 -i canary -u canary -P "$(password canary)" -t canary/x -m hi) || true
check "MQTT 3.1, right password: accepted" has "$out" 'received CONNACK \(0\)'
out=$(pub -V mqttv311 -i nobody -u nobody -P x -t canary/x -m hi) || true
evidence <<<"$out"
check "MQTT 3.1.1, unknown login: refused, bad user name or password (4)" has "$out" 'received CONNACK \(4\)'
out=$(pub -V 5 -i nobody -u nobody -P x -t canary/x -m hi) || true
check "MQTT 5, unknown login: refused, bad user name or password (134)" has "$out" 'received CONNACK \(134\)'
t0=$(now)
out=$(pub -V mqttv311 -i canary -u canary -P wrong -t canary/x -m hi) || true
log "  observed (not a check): the refusal took $(secs "$t0" "$(now)") s, docker exec included"
evidence <<<"$out"
check "MQTT 3.1.1, wrong password: refused, bad user name or password (4)" has "$out" 'received CONNACK \(4\)'
out=$(pub -V 5 -i canary -u canary -P wrong -t canary/x -m hi) || true
check "MQTT 5, wrong password: refused, bad user name or password (134)" has "$out" 'received CONNACK \(134\)'
out=$(pub -V mqttv311 -i writer -u canary -P "$(password canary)" -t canary/x -m hi) || true
check "client id other than the user name: refused, not authorized (5)" has "$out" 'received CONNACK \(5\)'

out=$(pub -V 5 -q 1 -i canary -u canary -P "$(password canary)" -t w1/x -m hi) || true
evidence <<<"$out"
check "MQTT 5, publish no entry allows: refused, not authorized (PUBACK 135)" \
  has "$out" 'received PUBACK \(Mid: 1, RC:135\)'
out=$(pub -V mqttv311 -q 1 -i canary -u canary -P "$(password canary)" -t w1/x -m hi) || true
evidence <<<"$out"
check "MQTT 3.1.1, publish no entry allows: the broker closes the connection" \
  has "$out" 'connection was lost'

sub reader-w1 reader 3 'w1/#' -- -C 1 -W 15
wait_until 10 subscribed reader-w1
out=$(pub -V mqttv311 -q 1 -i writer -u writer -P "$(password writer)" -t w1/a -m granted-read) || true
wait_until 10 stopped livetest-sub-reader-w1 || true
sub_logs reader-w1 | evidence
check "a granted read arrives (writer may publish to w1/#, reader subscribe to it)" \
  has "$(sub_logs reader-w1)" 'w1/a granted-read'

for version in 3 5; do
  if [ "$version" = 3 ]; then protocol=mqttv311; else protocol=5; fi
  # shellcheck disable=SC2016 # '$SYS/#' is a topic, not an expansion.
  out=$(mq mosquitto_sub -d -h "$broker" -V "$protocol" \
    -i reader -u reader -P "$(password reader)" -t '#' -t '$SYS/#' -t 'w1x/#' -W 3 2>&1) || true
  evidence <<<"$out"
  check "MQTT $version, listening on #, \$SYS/# and the sibling prefix w1x/# is refused" \
    has "$out" '^Subscribed \(mid: 1\): (128|135), (128|135), (128|135)$'
done

# The type's own rules hold at the API server: a malformed filter or an unknown action is refused
# there, before the plugin ever sees the object.
out=$(login_json badfilter 1 "$(acl 'allow:subscribe:a/#/b')" | kc create -f - 2>&1) || true
evidence <<<"$out"
check "the API server refuses a malformed filter (a/#/b)" has "$out" 'spec\.acl\[0\]\.filter'
check "the refused object was not stored" \
  bash -c "! docker exec $k3s kubectl -n $namespace get mqttlogin badfilter >/dev/null 2>&1"
out=$(login_json badaction 1 "$(acl allow:read:a)" | kc create --dry-run=server -f - 2>&1) || true
evidence <<<"$out"
check "the API server refuses an action other than publish or subscribe" has "$out" 'spec\.acl\[0\]\.actions\[0\]'
# A server-side dry run: validated in full, never stored, so the table and its counts stay as they are.
# shellcheck disable=SC2016 # '$SYS/#' is a topic, not an expansion.
out=$(login_json goodfilter 1 "$(acl 'allow:publish:+/x/#' 'deny:subscribe:$SYS/#')" |
  kc create --dry-run=server -f - 2>&1) || true
evidence <<<"$out"
check "the API server accepts well-formed filters" has "$out" 'created \(server dry run\)'

# shellcheck disable=SC2016 # '$share' is a topic prefix, not an expansion.
out=$(login_json sharefilter 1 "$(acl 'deny:subscribe:$share/g/a')" | kc create --dry-run=server -f - 2>&1) || true
evidence <<<"$out"
check "the API server refuses a filter that names a shared subscription" has "$out" 'spec\.acl\[0\]\.filter.*after the group'
# with_client_id <JSON string>: a login object with that client id.
with_client_id() { login_json clientid 1 '[]' | sed "s/\"clientId\":\"clientid\"/\"clientId\":$1/"; }
out=$(with_client_id '"a\\u0007b"' | kc create --dry-run=server -f - 2>&1) || true
evidence <<<"$out"
check "the API server refuses a client id with a control character" has "$out" 'spec\.clientId'
out=$(with_client_id '"a+b#c"' | kc create --dry-run=server -f - 2>&1) || true
check "the API server accepts a client id with + and #" has "$out" 'created \(server dry run\)'

out=$(example mqttlogin.yaml | kc create --dry-run=server -f - 2>&1) || true
evidence <<<"$out"
check "the example login (examples/mqttlogin.yaml) is valid" has "$out" 'created \(server dry run\)'

# passwordHash accepts only sha256: and 64 lowercase hex digits, at the API server too.
other_hash=$(login_json otherhash 1 '[]' |
  python3 -c 'import json, sys; o = json.load(sys.stdin); o["spec"]["passwordHash"] = "sha512:" + "a" * 64; print(json.dumps(o))')
out=$(kc create --dry-run=server -f - <<<"$other_hash" 2>&1) || true
evidence <<<"$out"
check "the API server refuses a passwordHash other than sha256:<64 hex>" has "$out" 'spec.passwordHash'

# Deny wins. The bridge publishes anywhere in disc/ but its status topic.
publish5() { pub -V 5 -q 1 -i "$1" -u "$1" -P "$(password "$1")" -t "$2" -m "$3"; }
# Accepted: 0, or 16 (accepted, no matching subscribers: nobody listens on disc here).
accepted='received PUBACK \(Mid: 1, RC:(0|16)\)'
refused='received PUBACK \(Mid: 1, RC:135\)'
out=$(publish5 bridge disc/light/lamp-1/config entry) || true
evidence <<<"$out"
check "an allow entry grants a publish (disc/light/lamp-1/config under disc/#)" has "$out" "$accepted"
out=$(publish5 bridge disc/status online) || true
evidence <<<"$out"
check "a deny entry wins over an allow entry (disc/status: PUBACK 135)" has "$out" "$refused"
# subscribe5 <id> <filter...>: one subscription request; prints the SUBACK line.
subscribe5() {
  local id=$1
  shift
  local topics=() filter
  for filter in "$@"; do topics+=(-t "$filter"); done
  mq mosquitto_sub -d -h "$broker" -V 5 -i "$id" -u "$id" -P "$(password "$id")" "${topics[@]}" -W 3 2>&1
}
out=$(subscribe5 bridge disc/status disc/#) || true
evidence <<<"$out"
check "a subscription an allow entry covers is granted, one it does not cover is refused" \
  has "$out" '^Subscribed \(mid: 1\): 0, (128|135)$'
# shellcheck disable=SC2016 # '$SYS/#' is a topic, not an expansion.
out=$(subscribe5 watcher disc/light/# disc/private/x '#' disc/# '$SYS/#') || true
evidence <<<"$out"
check "allow # with deny disc/private/#: disc/light/# granted; disc/private/x, #, disc/# and \$SYS/# refused" \
  has "$out" '^Subscribed \(mid: 1\): 0, (128|135), (128|135), (128|135), (128|135)$'

# A will is authorized when the client connects.
out=$(pub -V 5 -i canary -u canary -P "$(password canary)" -t canary/x -m hi --will-topic w1/will --will-payload w) || true
evidence <<<"$out"
check "a last will no entry allows: the login is refused, not authorized (135)" has "$out" 'received CONNACK \(135\)'

# ---------------------------------------------------------------- 7. shared subscriptions

log ""
log "== 7. shared subscriptions are decided on the filter after the group"
# shellcheck disable=SC2016 # '$share' is a topic prefix, not an expansion.
out=$(subscribe5 sharer '$share/g/canary/#' '$share/g/w1/#' '$oshare/g/canary/x' '$oshare/g/w1/#' '$share/g/#') || true
evidence <<<"$out"
check "shared subscriptions inside the right are granted, outside it refused" \
  has "$out" '^Subscribed \(mid: 1\): 0, (128|135), 0, (128|135), (128|135)$'
# shellcheck disable=SC2016 # '$share' is a topic prefix, not an expansion.
sub sharer sharer 5 '$share/g/canary/#'
wait_until 10 subscribed sharer
shared_pub() { pub -V 5 -q 1 -i canary -u canary -P "$(password canary)" -t canary/shared -m "$1" >/dev/null || true; }
# Retried: a subscription takes a moment to reach the broker's routing after its SUBACK.
shared_arrives() { shared_pub s1-granted; sleep 1; sub_logs sharer | grep -q s1-granted; }
wait_until 10 shared_arrives || true
check "a message arrives through the shared subscription" has "$(sub_logs sharer)" 'canary/shared s1-granted'
replace_login sharer 1 "$(acl allow:subscribe:canary/other)"
sleep 2
shared_pub s2-after-right-lost
sleep 3
sub_logs sharer | evidence
check "after the login loses the right, nothing more is delivered to it" lacks "$(sub_logs sharer)" s2-after
check "its connection stayed open" test "$(count "$(sub_logs sharer)" 'sending CONNECT')" = 1

# ---------------------------------------------------------------- 4. rights change live

log ""
log "== 4. a rights change applies without a reconnect"
# A writer that stays connected and publishes each line appended to /tmp/lines to w2/x (QoS 1).
docker run -d -t --name livetest-sub-writer --network "$net" --entrypoint sh "$mqtt_image" -c \
  "touch /tmp/lines; tail -f /tmp/lines | mosquitto_pub -d -V 5 -q 1 -h $broker -i writer -u writer -P $(password writer) -t w2/x -l" >/dev/null
sub reader-w2 reader 5 'w2/#'
wait_until 10 subscribed reader-w2
writer_says() { docker exec livetest-sub-writer sh -c "echo $1 >>/tmp/lines"; }
wait_until 10 bash -c "docker logs livetest-sub-writer 2>&1 | grep -q 'CONNACK (0)'"
writer_says m1-before-grant
sleep 2
replace_login writer 1 "$(acl allow:publish,subscribe:w1/# allow:publish,subscribe:w2/#)"
sleep 2
writer_says m2-after-grant
sleep 2
replace_login reader 1 "$(acl allow:subscribe:w1/#)"
sleep 2
writer_says m3-after-read-revoked
sleep 3
{ echo "writer:"; docker logs -t livetest-sub-writer 2>&1; echo "reader:"; sub_logs reader-w2; } | evidence
wlog=$(docker logs livetest-sub-writer 2>&1)
rlog=$(sub_logs reader-w2)
check "before the grant, the writer's publish to w2 is refused (PUBACK 135)" has "$wlog" 'PUBACK \(Mid: 1, RC:135\)'
check "after the grant, the same connection's publish to w2 is accepted (PUBACK 0)" has "$wlog" 'PUBACK \(Mid: 2, RC:0\)'
check "the reader receives the message sent after the grant" has "$rlog" 'w2/x m2-after-grant'
check "after the reader loses w2, the message is not delivered to it" lacks "$rlog" m3-after
check "the writer never reconnected" test "$(count "$wlog" 'sending CONNECT')" = 1
check "the reader never reconnected" test "$(count "$rlog" 'sending CONNECT')" = 1
check "neither was disconnected by the check" \
  test "$(metric 'mqtt_login_disconnects_total{reason="rotated"}')" = 0.0
replace_login reader 1 "$(acl allow:subscribe:w1/# allow:subscribe:w2/#)"

# ---------------------------------------------------------------- 3. rotation and removal

log ""
log "== 3. rotation and removal close open MQTT 3.1.1 and MQTT 5 connections"
sub monitor monitor 5 rot3/will rot5/will del3/will del5/will
for id in rot3 del3; do sub "$id" "$id" 3 "$id/#" -- --will-topic "$id/will" --will-payload "will-of-$id"; done
for id in rot5 del5; do sub "$id" "$id" 5 "$id/#" -- --will-topic "$id/will" --will-payload "will-of-$id"; done
for name in monitor rot3 rot5 del3 del5; do wait_until 10 subscribed "$name"; done
sleep 3

# close_seconds <id> <3|5> <change time>: seconds from the object change to the close.
close_seconds() {
  local at
  if [ "$2" = 5 ]; then
    at=$(log_time "livetest-sub-$1" 'Received DISCONNECT')
  else
    # MQTT 3.1.1 has no server DISCONNECT: the close is one reconnect delay before the retry.
    at=$(log_time "livetest-sub-$1" 'sending CONNECT' 2)
    if [ -n "$at" ]; then at=$(awk -v a="$at" -v d="$reconnect_delay" 'BEGIN { printf "%.3f", a - d }'); fi
  fi
  if [ -n "$at" ]; then secs "$3" "$at"; fi
}

# exercise <what> <id3> <id5> <command that changes both>
exercise() {
  local what=$1 id3=$2 id5=$3
  shift 3
  local t0
  t0=$(now)
  "$@"
  wait_until 30 stopped "livetest-sub-$id3" || true
  wait_until 30 stopped "livetest-sub-$id5" || true
  { echo "$what at $(hms "$t0") UTC"; sub_logs "$id3"; sub_logs "$id5"; } | evidence
  local s3 s5
  s3=$(close_seconds "$id3" 3 "$t0")
  s5=$(close_seconds "$id5" 5 "$t0")
  log "  measured: MQTT 3.1.1 closed ${s3:-never} s after the change, MQTT 5 ${s5:-never} s"
  check "$what: the MQTT 3.1.1 connection is closed within $close_budget s" le "${s3:-999}" "$close_budget"
  check "$what: the MQTT 5 connection is closed within $close_budget s (DISCONNECT 156, use another server)" \
    le "${s5:-999}" "$close_budget"
  check "$what: the MQTT 3.1.1 client's retry with the old password is refused (4)" \
    has "$(sub_logs "$id3")" 'CONNACK \(4\)'
  check "$what: the MQTT 5 client's retry with the old password is refused (134)" \
    has "$(sub_logs "$id5")" 'CONNACK \(134\)'
}
rotate() { for id in rot3 rot5; do replace_login "$id" 2 "$(acl "allow:publish,subscribe:$id/#")"; done; }
remove() { kc -n "$namespace" delete mqttlogin del3 del5 >/dev/null; }
exercise "rotation (new password hash)" rot3 rot5 rotate
exercise "removal (object deleted)" del3 del5 remove
check "two disconnects counted as rotated" metric_is 'mqtt_login_disconnects_total{reason="rotated"}' 2.0
check "two disconnects counted as removed" metric_is 'mqtt_login_disconnects_total{reason="removed"}' 2.0
check "both deleted logins left the table at once (10 of 12 remain)" metric_is mqtt_login_logins 10.0
check "the broker was not restarted" \
  test "$(docker inspect -f '{{.State.StartedAt}} {{.RestartCount}}' "$broker")" = "$broker_started 0"
check "the disconnect check never failed" metric_is mqtt_login_disconnect_check_errors_total 0.0
sleep 2
wills=$(sub_logs monitor | grep -E '/will ' | awk '{ print $3 }' | tr -d '\r' | sort | tr '\n' ' ' || true)
log "  wills the monitor received: ${wills:-none}"
# The README's Security section: BifroMQ checks a will only at connect. If a broker release changes
# this, the check fails and the README must follow.
check "the closed sessions' wills are still published, although their logins were deleted or rotated" \
  test "$wills" = "will-of-del3 will-of-del5 will-of-rot3 will-of-rot5 "

sub held held 5 'held/#'
wait_until 10 subscribed held
sleep 2
t0=$(now)
kc -n "$namespace" delete mqttlogin held --wait=false >/dev/null
wait_until 30 stopped livetest-sub-held || true
sub_logs held | evidence
closed=$(close_seconds held 5 "$t0")
check "an object its finalizer holds back: the connection is closed within $close_budget s" le "${closed:-999}" "$close_budget"
check "and the client's retry is refused (134)" has "$(sub_logs held)" 'CONNACK \(134\)'
check "while the object is still there" \
  test -n "$(kc -n "$namespace" get mqttlogin held -o 'jsonpath={.metadata.deletionTimestamp}')"
kc -n "$namespace" patch mqttlogin held --type merge -p '{"metadata":{"finalizers":null}}' >/dev/null

# The plugin logs to the broker's standard output, not to the broker's log files. It names each object
# that gives no rights: once when that starts, once when it ends.
login_json sharer-copy 1 '[]' | sed 's/"clientId":"sharer-copy"/"clientId":"sharer"/' | kc create -f - >/dev/null
wait_until 10 metric_is mqtt_login_conflicting_objects 2.0 || true
kc -n "$namespace" delete mqttlogin sharer-copy >/dev/null
wait_until 10 metric_is mqtt_login_conflicting_objects 0.0 || true
sleep 1
out=$(docker logs "$broker" 2>&1 | grep 'MqttLogin livetest/sharer ' || true)
evidence <<<"$out"
check "a client id conflict is logged with the object's name and the other claim" \
  has "$out" 'WARN.*MqttLogin livetest/sharer gives no rights: its clientId is also claimed by livetest/sharer-copy'
check "and so is its end" has "$out" 'INFO.*MqttLogin livetest/sharer now gives its rights'
check "each once" test "$(count "$out" MqttLogin)" = 2

# ---------------------------------------------------------------- 6. the API server goes away

log ""
log "== 6. the cluster API goes away and comes back (a cut watch)"
# The monitor's connection has been open since part 3; it must outlive the outage untouched.
docker stop -t 2 "$k3s" >/dev/null
wait_until 30 metric_is mqtt_login_table_confirmed 0.0 || true
check "the cut watch makes the table stale" metric_is mqtt_login_table_confirmed 0.0
check "the table is kept, not emptied (9 logins)" metric_is mqtt_login_logins 9.0
check "/ready stays 200 while stale" is_ready
check "a login is still accepted while stale" canary_ok
sleep $((check_interval * 2 + 1))
check "an open connection survives two check intervals while stale" running livetest-sub-monitor
docker start "$k3s" >/dev/null
wait_until 90 metric_is mqtt_login_table_confirmed 1.0 || true
check "after the API returns the table is confirmed again" metric_is mqtt_login_table_confirmed 1.0
check "the open connection was never closed" test "$(count "$(sub_logs monitor)" 'sending CONNECT')" = 1
curl -fsS "http://127.0.0.1:$status_port/metrics" | grep -E '^mqtt_login_(full_reads|table|logins|disconnect)' | evidence

# ---------------------------------------------------------------- 8. a plugin that cannot start

log ""
log "== 8. a plugin that cannot start refuses every login"
# The same broker with no MQTTLOGIN_NAMESPACE and no service account's namespace file. Failing the
# plugin here would open the broker: without an auth provider it accepts everyone.
docker run -d --name "$broken" --hostname bifromq-broken --network "$net" \
  -p "127.0.0.1:$broken_port:9180" \
  "${plugin_mounts[@]}" \
  -v "$here/standalone.yml:/home/bifromq/conf/standalone.yml:ro" \
  -e EXTRA_JVM_OPTS="$extra_jvm_opts" -e JVM_HEAP_OPTS="$heap_opts" \
  "$broker_image" >/dev/null
intrude() { mq mosquitto_pub -d -h "$broken" -V "$1" -q 1 -i intruder -u intruder -P x -t any/topic -m hi 2>&1; }
broken_metrics() { curl -s "http://127.0.0.1:$broken_port/metrics" || true; }
# The broker refuses everyone while it warms up too, so wait for refusals the plugin itself counts,
# and count any login accepted on the way.
attempts=''
for ((i = 0; i < 120; i++)); do
  attempts+=$(intrude 5 || true)$'\n'
  if has "$(broken_metrics)" '^mqtt_login_auth_refusals_total\{reason="broken"\} [1-9]'; then break; fi
  sleep 1
done
out=$(intrude 5; intrude mqttv311) || true
evidence <<<"$out"
out=$(broken_metrics | grep -E '^mqtt_login_(broken|auth_refusals_total\{reason="broken"\})' || true)
evidence <<<"$out"
check "the plugin, not the warming-up broker, refused logins" has "$out" 'reason="broken"\} ([3-9]|[1-9][0-9]+)\.0'
check "mqtt_login_broken is 1" has "$out" '^mqtt_login_broken 1\.0$'
last=$(intrude 5; intrude mqttv311) || true
check "a made-up login is refused over MQTT 5 (128) and 3.1.1 (3)" \
  test "$(count "$last" 'received CONNACK \((128|3)\)')" = 2
check "no attempt was ever accepted" lacks "$attempts$last" 'CONNACK \(0\)'
out=$(curl -s -w ' %{http_code}' "http://127.0.0.1:$broken_port/ready" || true)
evidence <<<"$out"
check "/ready says why" has "$out" 'broken: MQTTLOGIN_NAMESPACE is not set'
check "/ready answers 503" has "$out" ' 503$'
out=$({ docker logs "$broken" 2>&1; docker exec "$broken" sh -c 'cat logs/plugin.log'; } |
  grep -E 'bifromq-k8s could not start|[Aa]uth provider plugin' || true)
evidence <<<"$out"
check "the reason is logged as an error" has "$out" 'ERROR.*could not start.*MQTTLOGIN_NAMESPACE is not set'
check "the broker runs the plugin's auth provider" has "$out" 'Auth provider plugin type: .*MqttLoginAuthProvider'
check "not its development one" lacks "$out" 'DEV ONLY'

# ---------------------------------------------------------------- 9. no plugin at all

log ""
log "== 9. with no plugin at all, every connection is refused"
# The same broker settings over an empty plugins folder (a plugin image that did not mount, say). The
# broker falls back to its development login check, which admits every login, and to its built-in
# settings, which the -D options turn off: it refuses every connection on the protocol version, which it
# checks after the login. Nothing of the plugin runs here.
docker run -d --name "$empty" --hostname bifromq-empty --network "$net" \
  --tmpfs "$plugins_dir" \
  -v "$here/standalone.yml:/home/bifromq/conf/standalone.yml:ro" \
  -e EXTRA_JVM_OPTS="$extra_jvm_opts" -e JVM_HEAP_OPTS="$heap_opts" \
  "$broker_image" >/dev/null
# knock <protocol> <username> [password]: one CONNECT and a publish, as any login.
knock() { mq mosquitto_pub -d -h "$empty" -V "$1" -q 1 -i "$2" -u "$2" -P "${3:-x}" -t any/topic -m hi 2>&1; }
# The broker refuses everyone while it warms up too, so wait for the refusal on the protocol version
# (MQTT 5: 132, unsupported protocol version), and keep every attempt on the way.
attempts=''
for ((i = 0; i < 120; i++)); do
  attempts+=$(knock 5 intruder || true)$'\n'
  if has "$attempts" 'received CONNACK \(132\)'; then break; fi
  sleep 1
done
logins=(intruder default/intruder "$namespace/canary" canary)
out=''
for login in "${logins[@]}"; do
  for protocol in mqttv31 mqttv311 5; do
    out+="[$protocol as $login] $(knock "$protocol" "$login" "$(password canary)" || true)"$'\n'
  done
done
evidence <<<"$out"
plugin_log=$(docker exec "$empty" sh -c 'cat logs/plugin.log logs/info.log' | grep -E 'DEV ONLY|Loaded plugin' || true)
evidence <<<"$plugin_log"
check "the plugins folder is empty" test -z "$(docker exec "$empty" ls -A "$plugins_dir")"
check "the broker runs its development login check, which admits every login" \
  has "$plugin_log" 'No auth provider plugin available, use DEV ONLY'
check "and its built-in settings" has "$plugin_log" 'No setting provider plugin available, use DEV ONLY'
check "MQTT 3.1 and 3.1.1, any login: refused, unacceptable protocol version (1)" \
  test "$(count "$out" 'received CONNACK \(1\)')" = $((${#logins[@]} * 2))
check "MQTT 5, any login: refused, unsupported protocol version (132)" \
  test "$(count "$out" 'received CONNACK \(132\)')" = "${#logins[@]}"
check "no attempt was ever accepted" lacks "$attempts$out" 'CONNACK \(0\)'
check "no message was ever sent" lacks "$attempts$out" 'received PUBACK'

# ---------------------------------------------------------------- 10. a protocol switch left on

log ""
log "== 10. a broker with a protocol switch left on: the plugin refuses every login and says why"
# The first broker's setup with -DMQTT5Enabled=false left out. Had the login check not loaded, this
# broker would admit anyone over MQTT 5; the plugin cannot close that, so it refuses its own logins,
# even a real one, and keeps the pod out of its Service with /ready 503.
docker run -d --name "$unsafe" --hostname bifromq-unsafe --network "$net" \
  -p "127.0.0.1:$unsafe_port:9180" \
  "${plugin_mounts[@]}" \
  -v "$here/standalone.yml:/home/bifromq/conf/standalone.yml:ro" \
  -v "$work/sa:/var/run/secrets/kubernetes.io/serviceaccount:ro" \
  -e KUBERNETES_SERVICE_HOST=k3s -e KUBERNETES_SERVICE_PORT=6443 \
  -e MQTTLOGIN_API_GROUP="$group" \
  -e EXTRA_JVM_OPTS="${extra_jvm_opts/ -DMQTT5Enabled=false/}" -e JVM_HEAP_OPTS="$heap_opts" \
  "$broker_image" >/dev/null
# login_as <protocol>: the canary's real login against this broker.
login_as() {
  mq mosquitto_pub -d -h "$unsafe" -V "$1" -q 1 -i canary -u canary -P "$(password canary)" -t canary/up -m up 2>&1
}
unsafe_metrics() { curl -s "http://127.0.0.1:$unsafe_port/metrics" || true; }
attempts=''
for ((i = 0; i < 120; i++)); do
  attempts+=$(login_as 5 || true)$'\n'
  if has "$(unsafe_metrics)" '^mqtt_login_auth_refusals_total\{reason="broken"\} [1-9]'; then break; fi
  sleep 1
done
last=$(login_as 5; login_as mqttv311) || true
evidence <<<"$last"
opts=$(docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' "$unsafe" | grep '^EXTRA_JVM_OPTS=' || true)
evidence <<<"$opts"
only_mqtt5_on() { has "$opts" '-DMQTT3Enabled=false -DMQTT4Enabled=false' && lacks "$opts" MQTT5Enabled; }
check "its JVM options turn MQTT 3.1 and 3.1.1 off but leave MQTT5Enabled out" only_mqtt5_on
out=$(unsafe_metrics | grep -E '^mqtt_login_(broken|auth_refusals_total\{reason="broken"\})' || true)
evidence <<<"$out"
check "the plugin refused the logins" has "$out" 'reason="broken"\} [1-9]'
check "mqtt_login_broken is 1" has "$out" '^mqtt_login_broken 1\.0$'
check "a real login is refused over MQTT 5 (128) and 3.1.1 (3)" \
  test "$(count "$last" 'received CONNACK \((128|3)\)')" = 2
check "no attempt was ever accepted" lacks "$attempts$last" 'CONNACK \(0\)'
out=$(curl -s -w ' %{http_code}' "http://127.0.0.1:$unsafe_port/ready" || true)
evidence <<<"$out"
check "/ready names the missing option" has "$out" 'broken: .*add -DMQTT5Enabled=false to'
check "/ready answers 503" has "$out" ' 503$'
out=$({ docker logs "$unsafe" 2>&1; docker exec "$unsafe" sh -c 'cat logs/plugin.log'; } |
  grep -E 'bifromq-k8s could not start|[Aa]uth provider plugin' || true)
evidence <<<"$out"
check "the reason is logged as an error" has "$out" 'ERROR.*could not start.*-DMQTT5Enabled=false'
check "the broker runs the plugin's auth provider" has "$out" 'Auth provider plugin type: .*MqttLoginAuthProvider'
