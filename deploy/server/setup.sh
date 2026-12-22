#!/usr/bin/env bash
# One-time server setup (Debian / Ubuntu / Linux Mint). Only this folder is needed.
#   bash setup.sh 203.0.113.10       HTTPS on a public IP
#   bash setup.sh sync.example.com   HTTPS on a domain
#   bash setup.sh                    keep the previous address, or plain http on the local network
# Safe to run again; new images are installed automatically.
set -euo pipefail
cd "$(dirname "$0")"

if ! command -v docker >/dev/null || ! docker compose version >/dev/null 2>&1; then
  echo "== Installing Docker"
  sudo apt-get update
  command -v docker >/dev/null || sudo apt-get install -y docker.io
  sudo apt-get install -y docker-compose-v2
  sudo systemctl enable --now docker
  sudo usermod -aG docker "$USER"
fi
DOCKER="docker"; docker info >/dev/null 2>&1 || DOCKER="sudo docker"

get() { sed -n "s/^$1=//p" .env | tail -n 1; }
put() { sed -i "/^$1=/d" .env; [ -z "$(tail -c1 .env)" ] || echo >> .env; printf '%s=%s\n' "$1" "$2" >> .env; }

if [ ! -f .env ]; then
  cp .env.example .env
  key=$(openssl rand -hex 24)
  put REGISTRATION_KEY "$key"
  echo "== Created .env with a new REGISTRATION_KEY: $key"
  echo "   (type it into the app when you create the account)"
fi
chmod 600 .env
owner=$(get GH_OWNER | tr 'A-Z' 'a-z')
[ -n "$owner" ] || { echo "Set GH_OWNER=<github user> in .env"; exit 1; }

# an older .env has DOMAIN instead of PUBLIC_HOST and may use port 8080
host="${1:-$(get PUBLIC_HOST)}"
[ -n "$host" ] || host="$(get DOMAIN)"
port="$(get PORT)"
if [ -z "$port" ] || [ "$port" = 8080 ]; then port=8081; fi
https="$(get HTTPS_PORT)"; https="${https:-8445}"

mkdir -p data "$HOME/.docker"
[ -f "$HOME/.docker/config.json" ] || echo '{}' > "$HOME/.docker/config.json"
image="ghcr.io/$owner/daymark-server:latest"
if ! $DOCKER pull -q "$image" >/dev/null 2>&1; then
  echo "== Cannot pull $image. If the package is private, paste a token with the read:packages scope"
  echo "   (or make the package public in GitHub -> Packages):"
  read -rs GHCR_TOKEN
  echo "$GHCR_TOKEN" | $DOCKER login ghcr.io -u "$owner" --password-stdin
  # the updater container reads this file; sudo writes it to /root
  if [ "$DOCKER" = "sudo docker" ]; then sudo cat /root/.docker/config.json > "$HOME/.docker/config.json"; fi
fi

put PORT "$port"
put HTTPS_PORT "$https"
put PUBLIC_HOST "$host"
if [ -n "$host" ]; then
  put BIND_ADDRESS 127.0.0.1
  put TRUST_PROXY true # the gateway passes the real client address
else
  put BIND_ADDRESS 0.0.0.0
  put TRUST_PROXY false
fi
# paths the compose file needs (sudo drops $PWD/$HOME, so store them explicitly)
put DEPLOY_DIR "$(pwd)"
put DOCKER_AUTH "$HOME/.docker/config.json"

echo "== Starting"
$DOCKER compose pull
$DOCKER compose up -d --remove-orphans
ok=""
for _ in $(seq 30); do
  if curl -fsS "http://127.0.0.1:$port/healthz" >/dev/null 2>&1; then ok=1; break; fi
  sleep 2
done
[ -n "$ok" ] || { echo "The server does not answer:"; $DOCKER compose logs --tail 40 daymark; exit 1; }

if [ -n "$host" ]; then
  bash gateway.sh daymark "$https" "$port" "$host"
  echo "Address for the app: https://$host:$https"
  echo "Ports 80 and $https must be open on the router and firewall."
else
  echo "Address for the app (local network only): http://$(hostname -I | awk '{print $1}'):$port"
fi
