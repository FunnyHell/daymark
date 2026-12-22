#!/usr/bin/env bash
# One-time server setup (Debian / Ubuntu / Linux Mint). Run from the folder that holds this script,
# docker-compose.yml and .env:   bash setup.sh
set -euo pipefail
cd "$(dirname "$0")"

if ! command -v docker >/dev/null; then
  echo "== Installing Docker"
  sudo apt-get update
  sudo apt-get install -y docker.io docker-compose-v2
  sudo systemctl enable --now docker
  sudo usermod -aG docker "$USER"
fi
DOCKER="docker"; docker info >/dev/null 2>&1 || DOCKER="sudo docker"

if [ ! -f .env ]; then
  cp .env.example .env
  key=$(openssl rand -hex 24)
  sed -i "s/^REGISTRATION_KEY=.*/REGISTRATION_KEY=$key/" .env
  echo "== Created .env with a new REGISTRATION_KEY: $key"
  echo "   (type it into the app when you create the account; edit .env if GH_OWNER is not funnyhell)"
fi
grep -q '^GH_OWNER=..*' .env || { echo "Set GH_OWNER=<github user> in .env"; exit 1; }
owner=$(grep '^GH_OWNER=' .env | cut -d= -f2 | tr 'A-Z' 'a-z')
mkdir -p data "$HOME/.docker"
[ -f "$HOME/.docker/config.json" ] || echo '{}' > "$HOME/.docker/config.json"

image="ghcr.io/$owner/daymark-server:latest"
if ! $DOCKER pull -q "$image" >/dev/null 2>&1; then
  echo "== The image is private. Log in to ghcr.io (GitHub user: $owner)."
  echo "   Paste a token with only the read:packages scope (or make the package public in GitHub -> Packages):"
  read -rs GHCR_TOKEN
  echo "$GHCR_TOKEN" | $DOCKER login ghcr.io -u "$owner" --password-stdin
  # the updater container reads this file; sudo writes it to /root
  if [ "$DOCKER" = "sudo docker" ]; then sudo cat /root/.docker/config.json > "$HOME/.docker/config.json"; fi
fi

# paths the compose file needs (sudo drops $PWD/$HOME, so store them explicitly)
sed -i '/^DEPLOY_DIR=/d; /^DOCKER_AUTH=/d' .env
printf 'DEPLOY_DIR=%s\nDOCKER_AUTH=%s\n' "$(pwd)" "$HOME/.docker/config.json" >> .env

profile=()
if grep -q '^DOMAIN=..*' .env; then profile=(--profile tls); fi

echo "== Starting"
$DOCKER compose "${profile[@]}" pull
$DOCKER compose "${profile[@]}" up -d
$DOCKER compose ps
echo "Done. Logs: docker compose logs -f daymark   (new versions are installed automatically every ~5 min)"
echo "Check:     curl http://localhost:\${PORT:-8080}/v1/info"
