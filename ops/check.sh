#!/bin/sh
# Checks the Collector and Prometheus settings, and runs the alert rule tests. Needs Docker.
set -eu

ops=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)

# Uses the same versions as docker-compose.yml.
image() { sed -n "s|^ *image: \($1:.*\)|\1|p" "$ops/docker-compose.yml"; }

echo "Compose file"
docker compose -f "$ops/docker-compose.yml" config --quiet

echo "Collector settings"
docker run --rm -v "$ops/otel-collector:/conf:ro" "$(image otel/opentelemetry-collector-contrib)" \
    validate --config=/conf/config.yaml

promtool() {
    docker run --rm -v "$ops/prometheus:/conf:ro" -w /conf --entrypoint promtool "$(image prom/prometheus)" "$@"
}
echo "Prometheus settings and alert rules"
promtool check config prometheus.yml
echo "Alert rule tests"
promtool test rules alerts_test.yml

echo "All monitoring checks passed"
