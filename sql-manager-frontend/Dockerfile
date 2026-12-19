# syntax=docker/dockerfile:1
# 智汇数工坊（DataForge）前端生产构建与 Nginx 反向代理镜像

FROM node:20-alpine AS build-frontend
WORKDIR /app
COPY sql-manager-frontend/package.json sql-manager-frontend/package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY sql-manager-frontend/ ./
RUN npm run build

FROM nginx:1.27-alpine
COPY sql-manager-frontend/nginx.conf /etc/nginx/conf.d/default.conf
COPY --from=build-frontend /app/dist /usr/share/nginx/html
EXPOSE 80
HEALTHCHECK --interval=30s --timeout=3s --retries=3 \
  CMD wget -q -O - http://127.0.0.1/sql-manager/ >/dev/null 2>&1 || exit 1
