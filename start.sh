#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
umask 077
if [ ! -f .env ]; then
  python3 - <<'PY'
import secrets
with open('.env', 'x') as f:
    print('DG_PASSWORD=' + secrets.token_hex(24), file=f)
    print('DG_BOOTSTRAP_ADMIN_USER=admin', file=f)
    print('DG_BOOTSTRAP_ADMIN_PASSWORD=' + secrets.token_urlsafe(18), file=f)
    print('DG_BOOTSTRAP_ADMIN_NAME=平台管理员', file=f)
PY
  echo '已在 .env 生成数据库密码与初始平台管理员配置，请在本机私下查看 .env 后登录。'
elif ! grep -q '^DG_BOOTSTRAP_ADMIN_USER=' .env; then
  python3 - <<'PY'
import secrets
with open('.env', 'a') as f:
    print('\n# V2.0 bootstrap admin (only used when no ACTIVE platform admin exists)', file=f)
    print('DG_BOOTSTRAP_ADMIN_USER=admin', file=f)
    print('DG_BOOTSTRAP_ADMIN_PASSWORD=' + secrets.token_urlsafe(18), file=f)
    print('DG_BOOTSTRAP_ADMIN_NAME=平台管理员', file=f)
PY
  echo '已向现有 .env 补充 V2.0 初始平台管理员配置（保留原有数据库密码）。'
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
  docker build --network=host "${PROXY_ARGS[@]}" -t harnessdg-backend:2.1.0 -f Dockerfile.backend .
  docker build --network=host "${PROXY_ARGS[@]}" -t harnessdg-web:2.1.0 -f Dockerfile.web .
  "${COMPOSE[@]}" up -d --no-build --wait
fi
"${COMPOSE[@]}" ps
echo "请打开 http://127.0.0.1:${DG_PORT:-52023}"
