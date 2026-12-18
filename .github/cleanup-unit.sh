#!/usr/bin/env bash
set -euo pipefail

docker compose -p plugin-xcpng-xo-sim -f docker-compose-ci.yml down -v
