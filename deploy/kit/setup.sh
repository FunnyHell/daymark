#!/usr/bin/env bash
# Установка сервера Daymark одной командой (Debian / Ubuntu / Linux Mint): bash setup.sh
# Без аргументов и вопросов. Повторный запуск безопасен: данные остаются в ./data, .env приводится к новому виду.
set -euo pipefail
cd "$(dirname "$0")"

DEFAULT_PORT=8083

if ! command -v docker >/dev/null || ! docker compose version >/dev/null 2>&1; then
  command -v apt-get >/dev/null || { echo "Нет Docker, а автоустановка есть только для Debian/Ubuntu/Mint. Поставьте Docker с плагином compose и запустите скрипт снова."; exit 1; }
  echo "== Ставлю Docker (понадобится пароль от компьютера)"
  sudo apt-get update
  command -v docker >/dev/null || sudo apt-get install -y docker.io
  sudo apt-get install -y docker-compose-v2
  sudo systemctl enable --now docker
  sudo usermod -aG docker "$USER"
fi
DOCKER="docker"
docker info >/dev/null 2>&1 || DOCKER="sudo docker"

if [ ! -f .env ]; then
  printf 'GH_OWNER=funnyhell\nMAX_ACCOUNTS=20\nMAX_SNAPSHOT_BYTES=33554432\n' > .env
fi
get() { sed -n "s/^$1=//p" .env | tail -n 1; }
put() { sed -i "/^$1=/d" .env; [ -z "$(tail -c1 .env)" ] || echo >> .env; printf '%s=%s\n' "$1" "$2" >> .env; }
drop() { sed -i "/^$1=/d" .env; }

# Старый .env (HTTPS через шлюз, ключ регистрации): убираем всё лишнее, порт и привязка - как в новой схеме.
for old in PUBLIC_HOST DOMAIN HTTPS_PORT TRUST_PROXY REGISTRATION_KEY DOCKER_AUTH ACME_DIR; do drop "$old"; done
port="$(get PORT)"
case "$port" in ""|8080|8081) port=$DEFAULT_PORT ;; esac
[[ $port =~ ^[0-9]+$ ]] || { echo "PORT в .env должен быть числом, а там: $port"; exit 1; }
put PORT "$port"
put BIND_ADDRESS 0.0.0.0
put DEPLOY_DIR "$(pwd)"  # sudo не сохраняет $PWD, поэтому путь записан явно
put DEPLOY_UID "$(id -u)"
put DEPLOY_GID "$(id -g)"
chmod 600 .env
mkdir -p data

# Общий шлюз прежних версий (nginx и certbot на HTTPS): больше не нужен, порт 80 освобождается.
edge="$HOME/edge-gateway"
if [ -d "$edge" ] || [ -n "$($DOCKER ps -aq -f name='^edge-(nginx|certbot)$' 2>/dev/null)" ]; then
  echo "== Останавливаю и удаляю старый шлюз $edge"
  [ ! -f "$edge/docker-compose.yml" ] || (cd "$edge" && $DOCKER compose down -v --remove-orphans) || true
  $DOCKER rm -f edge-nginx edge-certbot >/dev/null 2>&1 || true
  rm -rf "$edge" 2>/dev/null || sudo rm -rf "$edge"
fi

owner="$(get GH_OWNER | tr '[:upper:]' '[:lower:]')"
image="ghcr.io/${owner:-funnyhell}/daymark-server:$(get DAYMARK_TAG | sed 's/^$/latest/')"
echo "== Скачиваю и запускаю"
# Образ уже на машине (повторная установка без интернета, проверка в CI) - тоже годится.
if ! $DOCKER compose pull && ! $DOCKER image inspect "$image" >/dev/null 2>&1; then
  echo "Не удалось скачать образ $image."
  echo "Проверьте интернет; если пакет приватный, владелец должен сделать его публичным (GitHub -> Packages -> daymark-server)."
  exit 1
fi
$DOCKER compose up -d --remove-orphans

echo "== Жду ответа сервера"
ok=""
for _ in $(seq 30); do
  if $DOCKER compose exec -T daymark wget -qO- http://127.0.0.1:8080/healthz >/dev/null 2>&1; then ok=1; break; fi
  sleep 2
done
if [ -z "$ok" ]; then
  echo "Сервер не ответил. Последние строки лога:"
  $DOCKER compose logs --tail 40 daymark
  exit 1
fi

# Публичный адрес узнаём у внешнего сервиса; без интернета печатаем подсказку.
public_ip=""
for url in https://api.ipify.org https://ifconfig.me/ip https://icanhazip.com; do
  ip="$(curl -fsS --max-time 5 "$url" 2>/dev/null | tr -d '[:space:]' || true)"
  if [[ $ip =~ ^[0-9]+(\.[0-9]+){3}$ ]]; then public_ip="$ip"; break; fi
done
echo
echo "Готово: сервер работает, запускается вместе с компьютером и обновляется сам."
echo "Адрес для приложения: http://${public_ip:-<публичный IP этого сервера>}:$port"
echo "Порт для проброса на роутере и в фаерволе: $port (TCP)"
echo "Соединение не шифруется (http): данные в снимке зашифрованы приложением, но токен доступа идёт открытым текстом."
lan="$(hostname -I 2>/dev/null | awk '{print $1}' || true)"
[ -z "$lan" ] || [ "$lan" = "$public_ip" ] || echo "В локальной сети: http://$lan:$port"
