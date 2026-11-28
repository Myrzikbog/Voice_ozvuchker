#!/usr/bin/env bash
# Установка сервера «Озвучкер» на чистую виртуалку (Debian 12 / Ubuntu 22.04+).
#
#   curl -fsSL https://raw.githubusercontent.com/Myrzikbog/Voice_ozvuchker/HEAD/server/deploy/gcp-setup.sh | sudo bash
#
# Повторный запуск обновляет код и перезапускает сервер.
set -euo pipefail

REPO_URL="${REPO_URL:-https://github.com/Myrzikbog/Voice_ozvuchker.git}"
BRANCH="${BRANCH:-}"
DIR="${DIR:-/opt/ozvuchker}"
SWAP_GB="${SWAP_GB:-4}"

if [ "$(id -u)" -ne 0 ]; then
  echo "Запусти через sudo" >&2
  exit 1
fi

echo "==> Подкачка ${SWAP_GB} ГБ (чтобы удалению голосов хватило памяти)"
if ! swapon --show | grep -q /swapfile; then
  fallocate -l "${SWAP_GB}G" /swapfile
  chmod 600 /swapfile
  mkswap /swapfile >/dev/null
  swapon /swapfile
  grep -q '^/swapfile' /etc/fstab || echo '/swapfile none swap sw 0 0' >> /etc/fstab
fi

echo "==> Docker"
if ! command -v docker >/dev/null 2>&1; then
  apt-get update -y
  apt-get install -y ca-certificates curl git
  curl -fsSL https://get.docker.com | sh
fi
command -v git >/dev/null 2>&1 || { apt-get update -y && apt-get install -y git; }

echo "==> Код"
if [ -d "$DIR/.git" ]; then
  git -C "$DIR" fetch --depth 1 origin ${BRANCH:+"$BRANCH"}
  git -C "$DIR" reset --hard FETCH_HEAD
else
  git clone --depth 1 ${BRANCH:+-b "$BRANCH"} "$REPO_URL" "$DIR"
fi

echo "==> Сборка и запуск (первый раз ~10–15 минут: качаются модели)"
cd "$DIR/server"
docker compose up -d --build

echo "==> Жду, пока сервер ответит"
for _ in $(seq 1 60); do
  if curl -fsS http://localhost/api/health >/dev/null 2>&1; then
    break
  fi
  sleep 2
done
curl -fsS http://localhost/api/health && echo

IP="$(curl -fsS -H 'Metadata-Flavor: Google' \
  http://metadata.google.internal/computeMetadata/v1/instance/network-interfaces/0/access-configs/0/external-ip 2>/dev/null || true)"
echo
echo "Готово! В приложении укажи адрес сервера:  http://${IP:-<внешний IP виртуалки>}"
