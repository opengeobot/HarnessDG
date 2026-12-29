#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
umask 077
if [ ! -f .env ]; then
  python3 - <<'PY'
import secrets
with open('.env', 'x') as f:
    print('DG_PASSWORD=' + secrets.token_hex(24), file=f)
    print('DG_KEYS=' + ','.join(f'{role}:{role}:{secrets.token_hex(24)}'
                              for role in ['editor', 'reviewer', 'reader']), file=f)
PY
  echo '已在 .env 生成本地账号，请使用 DG_KEYS 各项最后一段的密钥登录。'
fi
mkdir -p data
set -a
source .env
set +a
if docker compose version >/dev/null 2>&1; then
  COMPOSE=(docker compose)
else
  COMPOSE=(docker-compose)
fi
if ! "${COMPOSE[@]}" up -d --build --wait; then
  echo 'compose build 不可用，改用 docker build 构建镜像后启动…'
  PROXY_ARGS=()
  [ -n "${http_proxy:-}" ] && PROXY_ARGS+=(--build-arg "http_proxy=${http_proxy}")
  [ -n "${https_proxy:-}" ] && PROXY_ARGS+=(--build-arg "https_proxy=${https_proxy}")
  docker build --network=host "${PROXY_ARGS[@]}" -t harnessdg-backend:0.1.0 -f Dockerfile.backend .
  docker build --network=host "${PROXY_ARGS[@]}" -t harnessdg-web:0.1.0 -f Dockerfile.web .
  "${COMPOSE[@]}" up -d --no-build --wait
fi
"${COMPOSE[@]}" ps
echo "请打开 http://127.0.0.1:${DG_PORT:-52023}"
