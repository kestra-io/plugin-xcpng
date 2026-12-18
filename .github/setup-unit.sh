#!/usr/bin/env bash
set -euo pipefail

# Starts the Vates Xen Orchestra API simulator used by the XoSimTest suite (http://127.0.0.1:3001).
docker compose -p plugin-xcpng-xo-sim -f docker-compose-ci.yml up -d --wait
