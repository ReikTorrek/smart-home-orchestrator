#!/usr/bin/env bash
set -euo pipefail

jar=$1
digest=$2

restart_and_check() {
    sudo -n /usr/bin/systemctl restart smart-home-orchestrator.service || return 1
    for attempt in {1..30}; do
        if curl --fail --silent --max-time 2 http://127.0.0.1:8082/actuator/health |
                jq -e '.status == "UP"' >/dev/null; then
            return 0
        fi
        sleep 2
    done
    return 1
}

command -v curl >/dev/null
command -v jq >/dev/null
test -s "$jar"
test -s "$jar.new"
printf '%s  %s\n' "$digest" "$jar.new" | sha256sum --check -
chmod --reference="$jar" "$jar.new"
cp --preserve=mode --remove-destination "$jar" "$jar.previous"
mv -fT "$jar.new" "$jar"
if restart_and_check; then
    echo "Deployment healthy"
    exit 0
fi

echo "Deployment failed, restoring previous JAR" >&2
mv -fT "$jar.previous" "$jar"
if restart_and_check; then
    echo "Previous version healthy" >&2
else
    echo "Rollback health check failed, check the service on the server" >&2
fi
exit 1
