#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
cd web && npm ci && npm run typecheck && npm run lint && npm test && npm run build
