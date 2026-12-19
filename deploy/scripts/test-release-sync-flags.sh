#!/usr/bin/env bash
# Unit tests for release.sh product-sync switch display (delivery acceptance support).
# Sources release.sh and stubs Docker/container lookups; never touches a real host.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
RELEASE="$ROOT/deploy/scripts/release.sh"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

# shellcheck disable=SC1090
source "$RELEASE"

ENV_FILE="$WORK/env"
DEPLOY_DIR="$WORK/deploy"
mkdir -p "$DEPLOY_DIR"

fail() { echo "FAIL: $*" >&2; exit 1; }

cat > "$ENV_FILE" <<'EOF'
TCRM_DOMAIN=example.com
TCRM_PRODUCT_SYNC_ENABLED=true
TCRM_WEIDIAN_PUSH_ENABLED=false
EOF
: > "$DEPLOY_DIR/product-sync.enabled.yml"

# Stub container lookup and docker inspect for the status display only.
container_any_id() { printf 'cid-%s' "$1"; }
docker() {
  case "${1:-}" in
    inspect)
      printf 'PATH=/usr/local/bin:/usr/bin\nTCRM_PRODUCT_SYNC_ENABLED=true\nTCRM_WEIDIAN_PUSH_ENABLED=false\n'
      ;;
    *) return 1 ;;
  esac
}

out="$(show_sync_switches)"
case "$out" in
  *"TCRM_PRODUCT_SYNC_ENABLED：.env=true 容器=true"*) ;;
  *) fail "product sync switch not shown from .env/container: $out" ;;
esac
case "$out" in
  *"TCRM_WEIDIAN_PUSH_ENABLED：.env=false 容器=false"*) ;;
  *) fail "push switch not shown from .env/container: $out" ;;
esac
case "$out" in
  *"product-sync.enabled.yml"*) ;;
  *) fail "stale override file warning missing: $out" ;;
esac
echo "release-sync-flags: switches and stale override warning shown OK"

# Unset .env keys fall back to Compose default false; missing container is explicit.
cat > "$ENV_FILE" <<'EOF'
TCRM_DOMAIN=example.com
EOF
rm -f "$DEPLOY_DIR/product-sync.enabled.yml"
container_any_id() { return 0; }
out="$(show_sync_switches)"
case "$out" in
  *"TCRM_PRODUCT_SYNC_ENABLED：.env=<未设置，Compose 默认 false> 容器=<没有容器>"*) ;;
  *) fail "unset switch display wrong: $out" ;;
esac
case "$out" in
  *"product-sync.enabled.yml"*) fail "stale warning should not appear when file is absent" ;;
esac
echo "release-sync-flags: unset default and absent stale file OK"
echo "release-sync-flags: all tests passed"
