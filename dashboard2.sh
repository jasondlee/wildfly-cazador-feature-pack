#!/usr/bin/env bash
set -euo pipefail

# Print usage without requiring a Java or Galleon installation.
usage() {
    cat <<'EOF'
Usage: ./dashboard.sh [--build] [--no-open]

Provision Cazador and halOP with local Micrometer and OpenTelemetry capture,
start WildFly, and open Observability. An existing installation is reused.
On first launch, create a Management User when prompted.

Options
  --build    Build and install the snapshot feature packs before provisioning.
             Use a new server directory if one is already installed.
  --no-open  Print the dashboard URL without launching a browser.
  --help     Show this help.

Environment
  DASHBOARD_SERVER_DIR   Server directory (default: target/cazador-server)
  DASHBOARD_PORT_OFFSET  Offset for all server ports (default: 0, management: 9990)
  GALLEON                Galleon CLI command or path (default: galleon.sh)
  WILDFLY_SOURCE         Checkout with Cazador hooks (required for --build if
                         the sibling wildfly-full/wildfly-cazador is absent)
  JDK25_HOME             JDK 25 for halOP (defaults to JAVA_HOME or PATH)
EOF
}

# Report a setup failure with the action needed to recover.
die() {
    printf '%s\n' "$*" >&2
    exit 1
}

build=false
open_browser=true
for option in "$@"; do
    case "$option" in
        --build) build=true ;;
        --no-open) open_browser=false ;;
        -h|--help) usage; exit 0 ;;
        *) die "Unknown option: $option. Run ./dashboard.sh --help." ;;
    esac
done

project_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)
server_dir=${DASHBOARD_SERVER_DIR:-"$project_dir/target/cazador-server"}
offset=${DASHBOARD_PORT_OFFSET:-0}
[[ $offset =~ ^[0-9]{1,5}$ ]] && (( 10#$offset <= 55542 )) \
    || die 'DASHBOARD_PORT_OFFSET must be an integer from 0 through 55542.'
offset=$((10#$offset))
controller="127.0.0.1:$((9990 + offset))"
url="http://$controller/halop/observability"
command -v curl >/dev/null || die 'Install curl to check that WildFly is ready.'

# Build the custom WildFly snapshot and both feature packs in dependency order.
build_feature_packs() {
    local wildfly_source=${WILDFLY_SOURCE:-"$project_dir/../wildfly-full/wildfly-cazador"}
    local hal_dir="$project_dir/tmp/hal-foundation"
    local hal_java=${JDK25_HOME:-${JAVA_HOME:-}}

    command -v mvn >/dev/null || die 'Install Maven and add mvn to PATH for --build.'
    [[ -f $wildfly_source/pom.xml ]] || die 'Set WILDFLY_SOURCE to the wildfly-cazador checkout.'
    [[ -f $hal_dir/pom.xml ]] || die "Place the modified HAL checkout in $hal_dir."
    (
        cd -- "$wildfly_source"
        mvn -B -DskipTests install
    )
    mvn -B -f "$project_dir/pom.xml" install
    (
        cd -- "$hal_dir"
        export JAVA_HOME="$hal_java"
        mvn -B -N install
        mvn -B -f bom/pom.xml install
        mvn -B -P op,feature-pack \
            -Dversion.org.wildfly=43.0.0.Final-SNAPSHOT \
            -Dversion.org.wildfly.core=35.0.0.Beta5 install
    )
    mvn -B -f "$project_dir/feature-pack/pom.xml" install
}

mkdir -p -- "$(dirname -- "$server_dir")"
server_parent=$(cd -- "$(dirname -- "$server_dir")" && pwd -P)
server_dir="$server_parent/$(basename -- "$server_dir")"
lock_dir="$server_dir.dashboard-lock"
mkdir -- "$lock_dir" 2>/dev/null || die "Could not lock $server_dir. Check for another dashboard setup or a stale lock at $lock_dir."

# Release the setup lock and discard only the staging directory we created.
cleanup() {
    if [[ -n ${stage_dir:-} ]]; then
        rm -rf -- "$stage_dir"
    fi
    rmdir -- "$lock_dir"
}

trap cleanup EXIT

if [[ -e $server_dir || -L $server_dir ]]; then
    $build && die "To build and provision afresh, set DASHBOARD_SERVER_DIR to a new directory. Existing installation: $server_dir"
else
    galleon=${GALLEON:-galleon.sh}
    command -v "$galleon" >/dev/null || die 'Add galleon.sh to PATH or set GALLEON to its path.'
    if $build; then
        build_feature_packs
    fi
    printf 'Provisioning %s\n' "$server_dir"
    stage_dir=$(mktemp -d "$server_parent/.cazador-provision.XXXXXXXX")
    "$galleon" provision "$project_dir/feature-pack/provision.xml" --dir="$stage_dir/server" \
        || die 'Galleon could not provision WildFly. If snapshot artifacts are missing, rerun with --build.'
    [[ -x $stage_dir/server/bin/standalone.sh ]] || die 'Galleon did not produce a standalone server.'
    [[ ! -e $server_dir && ! -L $server_dir ]] || die "Server directory appeared during provisioning: $server_dir"
    mv -- "$stage_dir/server" "$server_dir"
fi

server_dir=$(cd -- "$server_dir" && pwd -P)
config_dir="$server_dir/standalone/configuration"
config="$config_dir/standalone.xml"
[[ -x $server_dir/bin/standalone.sh ]] \
    && grep -qF 'urn:jboss:domain:halop:' "$config" \
    && grep -qF 'urn:wildfly:local-observability:' "$config" \
    || die "Set DASHBOARD_SERVER_DIR to a Cazador installation or a new directory. Missing halOP or local capture in $server_dir."
export JBOSS_HOME="$server_dir"

# Probe the loopback management endpoint without using a configured HTTP proxy.
http_probe() {
    curl --noproxy '*' --silent --max-time 2 --output /dev/null "$@"
}

# Run a management check with WildFly's local CLI authentication.
management() {
    "$server_dir/bin/jboss-cli.sh" --connect --controller="$controller" \
        --timeout=5000 --command-timeout=5 --no-color-output --command="$1" </dev/null
}

# Check the management listener belongs to this installation before reusing it.
verify_server_home() {
    local running_home
    running_home=$(management '/core-service=server-environment:read-attribute(name=home-dir)') \
        || die "Cannot query WildFly at $controller. Check the management port or set DASHBOARD_PORT_OFFSET."
    [[ $running_home == *"\"result\" => \"$server_dir\""* ]] \
        || die "Another WildFly installation is using $controller. Set DASHBOARD_PORT_OFFSET for this installation."
}

running=false
pid_file="$server_dir/standalone/dashboard.pid"
if http_probe "http://$controller/management"; then
    verify_server_home
    running=true
elif [[ -f $pid_file ]] && read -r existing_pid <"$pid_file" \
    && [[ $existing_pid =~ ^[0-9]+$ ]] \
    && ps -ww -p "$existing_pid" -o command= | grep -Fq -- "$server_dir/bin/standalone.sh"; then
    die "WildFly is already running from $server_dir. Use its current DASHBOARD_PORT_OFFSET."
fi

if ! grep -qE '^[^#![:space:]][^=]*=' "$config_dir/mgmt-users.properties"; then
    [[ -t 0 ]] || die "Run \"$server_dir/bin/add-user.sh\" interactively, choose Management User, then rerun dashboard.sh."
    printf 'Create a Management User for the browser login.\n'
    "$server_dir/bin/add-user.sh"
    grep -qE '^[^#![:space:]][^=]*=' "$config_dir/mgmt-users.properties" || die 'No management user was created.'
fi

if ! $running; then
    log="$server_dir/standalone/dashboard.log"
    printf 'Starting WildFly. Startup log: %s\n' "$log"
    nohup "$server_dir/bin/standalone.sh" --stability=preview -b 127.0.0.1 -bmanagement 127.0.0.1 \
        "-Djboss.socket.binding.port-offset=$offset" \
        -Dotel.metrics.exporter=none -Dotel.traces.exporter=none -Dotel.logs.exporter=none \
        </dev/null >>"$log" 2>&1 &
    server_pid=$!
    printf '%s\n' "$server_pid" >"$pid_file"
    deadline=$((SECONDS + 60))
    until http_probe --fail "$url"; do
        if ! kill -0 "$server_pid" 2>/dev/null || (( SECONDS >= deadline )); then
            die "WildFly did not become ready at $controller. Check $log."
        fi
        sleep 1
    done
    verify_server_home
fi

management '/subsystem=local-observability:read-telemetry(signal=metrics,limit=1)' >/dev/null \
    || die "WildFly is running at $controller, but the local telemetry check failed."
http_probe --fail "$url" || die "WildFly is running at $controller, but halOP is unavailable."
printf 'Open %s and sign in as your Management User.\n' "$url"
if $open_browser; then
    if [[ $(uname -s) == Darwin ]]; then
        open "$url" || true
    elif [[ -n ${DISPLAY:-}${WAYLAND_DISPLAY:-} ]] && command -v xdg-open >/dev/null; then
        xdg-open "$url" >/dev/null 2>&1 || true
    fi
fi
