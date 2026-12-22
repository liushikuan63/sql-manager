# 智汇数工坊（DataForge）前端生产构建与 Nginx 反向代理镜像

ARG NODE_BUILD_IMAGE=node:24-alpine
ARG NGINX_IMAGE=nginx:1.27-alpine

FROM ${NODE_BUILD_IMAGE} AS build-frontend
# Lockfile native dependencies require 24.12+ (or 22.20+ for explicit rollback).
ARG NODE_COMPAT_22=false
RUN node -e "const [major,minor]=process.versions.node.split('.').map(Number); if (!((major===24 && minor>=12) || (major===22 && minor>=20 && process.env.NODE_COMPAT_22==='true'))) throw Error('Expected Node 24.12+ LTS or explicit Node 22.20+ compatibility build')"
WORKDIR /app
COPY sql-manager-frontend/package.json sql-manager-frontend/package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY sql-manager-frontend/ ./
RUN npm run build

FROM ${NGINX_IMAGE}
COPY sql-manager-frontend/nginx.conf /etc/nginx/conf.d/default.conf
COPY --from=build-frontend /app/dist /usr/share/nginx/html
EXPOSE 80
HEALTHCHECK --interval=30s --timeout=3s --retries=3 \
  CMD wget -q -O - http://127.0.0.1/sql-manager/ >/dev/null 2>&1 || exit 1
