#!/usr/bin/env bash
# ============================================================
# HelloAI - one-shot .env bootstrap for server deployment
# Generates the 8 variables required by deploy/app/docker-compose.yml
# into a .env file in the current directory (idempotent / safe to re-run).
#
# Generated values:
#   RABBITMQ_ADMIN_USER=helloaiadmin          (fixed)
#   RABBITMQ_ADMIN_PASSWORD=<random hex 16B>  (manual pre-step: must be created on the broker)
#   HELLOAI_RABBIT_USER=helloai               (fixed)
#   HELLOAI_RABBIT_PASSWORD=<random hex 16B>
#   HELLOAI_CREDENTIAL_AES_KEY_BASE64=<random base64 32B>
#   HELLOAI_AGENT_REGISTRATION_TOKEN=<random hex 32B>   (2026-10-19)
#   OPEN_SANDBOX_API_KEY=<random hex 32B>               (2026-10-19)
#   REDIS_PASSWORD=<random hex 16B>                     (2026-11-26)
#
# NOTE - REDIS_PASSWORD (2026-11-26): Redis is no longer open. The compose file
#   runs `redis-server --requirepass $REDIS_PASSWORD` and marks the variable `:?`,
#   so a missing value aborts `docker compose up` at parse time. This script
#   generates it, and it is SAFE to regenerate on a fresh .env (nothing is stored
#   under it that depends on the old secret) -- but it must stay stable across
#   restarts of the same stack, because the app and the redis healthcheck both
#   read it. Deleting the line and re-running rotates the password; the app picks
#   it up on the next `up -d`, no data migration needed (Redis holds no
#   authoritative state here).
#
# IMPORTANT - AES key is NOT regenerated on re-run (it must match the ciphertext
#   already in the database). If .env already has HELLOAI_CREDENTIAL_AES_KEY_BASE64,
#   that existing value is kept. Only variables that are MISSING are appended.
#   To rotate deliberately: delete the line(s) from .env, then re-run.
#
# Usage:
#   bash deploy/init-env.sh            # from the repo/deploy dir (writes ./env to CWD)
#   bash deploy/init-env.sh /path      # explicit output directory
#   bash deploy/init-env.sh --print    # print values, do NOT write a file
#
# After running, do the RabbitMQ admin pre-step (README Quick Start):
#   docker compose up -d rabbitmq
#   docker exec helloai-rabbitmq rabbitmqctl add_user helloaiadmin '<RABBITMQ_ADMIN_PASSWORD>'
#   docker exec helloai-rabbitmq rabbitmqctl set_user_tags helloaiadmin administrator
#   docker compose up -d
#
# NOTE: NO `--build` on the last command. Server releases are jar + dist bind
#   mounts (deploy/app/docker-compose.yml); the server never builds images and has
#   no Dockerfile in the deploy dir. `--build` would fail there.
#
# NOTE: ASCII-only file (repo convention for deploy artifacts).
# ============================================================
set -euo pipefail

PRINT_ONLY=0
TARGET_DIR=""
for a in "$@"; do
  case "$a" in
    --print) PRINT_ONLY=1 ;;
    *) TARGET_DIR="$a" ;;
  esac
done

if [ -z "$TARGET_DIR" ]; then
  TARGET_DIR="$(pwd)"
fi

ENV_FILE="${TARGET_DIR}/.env"

# --- Randomness helpers ------------------------------------------------------
# RABBITMQ_ADMIN_PASSWORD / HELLOAI_RABBIT_PASSWORD: hex 16 bytes = 32 chars.
# No ':' possible (hex alphabet only), which matters because init-rabbitmq.sh
# rejects ':' in the admin credentials (curl -u parses it as user/password sep).
gen_hex() {
  openssl rand -hex 16
}

# HELLOAI_CREDENTIAL_AES_KEY_BASE64: 32 random bytes base64-encoded (44 chars).
# This is a 256-bit AES key, matching the CredentialCryptoService default size.
gen_b64() {
  openssl rand -base64 32 | tr -d '\n'
}

# --- Existing .env handling ---------------------------------------------------
if [ -f "$ENV_FILE" ]; then
  # shellcheck disable=SC1090
  set +u
  # shellcheck disable=SC1090
  . "$ENV_FILE"
  set -u
fi

ADMIN_PW="${RABBITMQ_ADMIN_PASSWORD:-$(gen_hex)}"
BIZ_PW="${HELLOAI_RABBIT_PASSWORD:-$(gen_hex)}"
AES_KEY="${HELLOAI_CREDENTIAL_AES_KEY_BASE64:-$(gen_b64)}"
ADMIN_USER="${RABBITMQ_ADMIN_USER:-helloaiadmin}"
BIZ_USER="${HELLOAI_RABBIT_USER:-helloai}"
# Both are plain shared secrets with no stored-ciphertext dependency, so
# regenerating them on a fresh .env is always safe (unlike the AES key).
AGENT_TOKEN="${HELLOAI_AGENT_REGISTRATION_TOKEN:-$(gen_hex)}"
SANDBOX_KEY="${OPEN_SANDBOX_API_KEY:-$(gen_hex)}"
# 2026-11-26: Redis requirepass is now mandatory (`:?` in compose). Same hex
# alphabet as the others -- no ':' / '$' / space, which compose would mangle
# when expanding the value into the redis `command:` array.
REDIS_PW="${REDIS_PASSWORD:-$(gen_hex)}"
# 2026-12-18 HRD-2: database + MinIO credentials are mandatory (no fixed weak
# defaults in deploy/app/docker-compose.yml). Generated values are appended only
# when missing. WARNING: for an EXISTING database initialized with the old
# postgres/postgres password, generating a fresh POSTGRES_PASSWORD here does not
# change the database role password; rotate the role in the same window or set
# POSTGRES_PASSWORD to the current value. For an existing MinIO data volume the
# root credentials only apply on first boot; rotate them via the MinIO console.
DB_PW="${POSTGRES_PASSWORD:-$(gen_hex)}"
MINIO_PW="${MINIO_ROOT_PASSWORD:-$(gen_hex)}"
MINIO_USER="${MINIO_ROOT_USER:-helloai}"

# --- Output -------------------------------------------------------------------
if [ "$PRINT_ONLY" -eq 1 ]; then
  echo "# paste into ${ENV_FILE} (or keep this output)"
  echo "RABBITMQ_ADMIN_USER=${ADMIN_USER}"
  echo "RABBITMQ_ADMIN_PASSWORD=${ADMIN_PW}"
  echo "HELLOAI_RABBIT_USER=${BIZ_USER}"
  echo "HELLOAI_RABBIT_PASSWORD=${BIZ_PW}"
  echo "HELLOAI_CREDENTIAL_AES_KEY_BASE64=${AES_KEY}"
  echo "HELLOAI_AGENT_REGISTRATION_TOKEN=${AGENT_TOKEN}"
  echo "OPEN_SANDBOX_API_KEY=${SANDBOX_KEY}"
  echo "REDIS_PASSWORD=${REDIS_PW}"
  echo "POSTGRES_PASSWORD=${DB_PW}"
  echo "MINIO_ROOT_USER=${MINIO_USER}"
  echo "MINIO_ROOT_PASSWORD=${MINIO_PW}"
  echo
  echo "# NOTE: values already present in ${ENV_FILE} were kept (idempotent)."
  exit 0
fi

mkdir -p "$TARGET_DIR"
touch "$ENV_FILE"
chmod 600 "$ENV_FILE"

append_if_missing() {
  local key="$1" val="$2"
  if grep -q "^${key}=" "$ENV_FILE" 2>/dev/null; then
    echo "[keep] ${key} already in ${ENV_FILE}"
  else
    printf '%s=%s\n' "$key" "$val" >> "$ENV_FILE"
    echo "[set ] ${key}"
  fi
}

echo "Writing/updating ${ENV_FILE} (mode 600):"
append_if_missing RABBITMQ_ADMIN_USER "$ADMIN_USER"
append_if_missing RABBITMQ_ADMIN_PASSWORD "$ADMIN_PW"
append_if_missing HELLOAI_RABBIT_USER "$BIZ_USER"
append_if_missing HELLOAI_RABBIT_PASSWORD "$BIZ_PW"
append_if_missing HELLOAI_CREDENTIAL_AES_KEY_BASE64 "$AES_KEY"
append_if_missing HELLOAI_AGENT_REGISTRATION_TOKEN "$AGENT_TOKEN"
append_if_missing OPEN_SANDBOX_API_KEY "$SANDBOX_KEY"
append_if_missing REDIS_PASSWORD "$REDIS_PW"
append_if_missing POSTGRES_PASSWORD "$DB_PW"
append_if_missing MINIO_ROOT_USER "$MINIO_USER"
append_if_missing MINIO_ROOT_PASSWORD "$MINIO_PW"

echo
echo "DONE. ${ENV_FILE} now contains:"
# [A-Z0-9_] not [A-Z_]: HELLOAI_CREDENTIAL_AES_KEY_BASE64 contains digits and was
# silently dropped from this summary by the narrower class (key was written, just
# never shown -- looked like it had not been generated).
grep -E '^[A-Z0-9_]+=' "$ENV_FILE" | sed -E 's/(PASSWORD|AES_KEY_BASE64|TOKEN|API_KEY)=.*/\1=<hidden>/'
echo
echo "NEXT (RabbitMQ admin pre-step, required before 'docker compose up -d'):"
echo "  docker compose up -d rabbitmq"
echo "  docker exec helloai-rabbitmq rabbitmqctl add_user helloaiadmin \"\${RABBITMQ_ADMIN_PASSWORD}\""
echo "  docker exec helloai-rabbitmq rabbitmqctl set_user_tags helloaiadmin administrator"
echo "  docker compose up -d"
echo
echo "REMINDER: no --build. The server runs prebuilt jar + dist (bind mounts);"
echo "  the deploy dir has no Dockerfile, so --build always fails."
