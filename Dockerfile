# syntax=docker/dockerfile:1
#
# 后端镜像。
#
# 说明：前端是 Vite 静态产物（sql-manager-frontend/dist），后端不提供静态资源服务，
# 按 README 的拓扑由反向代理托管，因此不并入本镜像。
#
# 构建（在仓库根目录执行）：
#   docker build -t sql-manager-backend:1.0.0 .
# 运行（管理库连接与密钥全部来自环境变量，镜像内不保存任何凭据）：
#   docker run --rm -p 127.0.0.1:9080:9080 \
#     -e APP_MANAGEMENT_DATABASE_PLATFORM=MYSQL \
#     -e APP_DB_URL=jdbc:mysql://<host>:3306/<database>?useUnicode=true&characterEncoding=utf8 \
#     -e APP_DB_USERNAME=<user> -e APP_DB_PASSWORD=<password> \
#     -e JWT_SECRET=<>=32 字节随机值> \
#     -e DATA_SOURCE_ENCRYPTION_KEY=<Base64 32 字节 AES 密钥> \
#     -e APP_ALLOWED_ORIGINS=http://localhost:3010 \
#     sql-manager-backend:1.0.0

# ===== 构建阶段 =====
FROM maven:3.8-eclipse-temurin-8 AS build
WORKDIR /build
# 先只复制 POM 预热依赖缓存，源码变化不会失效该层
COPY sql-manager-backend/pom.xml ./
RUN mvn -B -ntp dependency:go-offline
COPY sql-manager-backend/src ./src
RUN mvn -B -ntp -DskipTests package

# ===== 运行阶段 =====
FROM eclipse-temurin:8-jre

LABEL org.opencontainers.image.title="SQL Manager Backend" \
      org.opencontainers.image.description="跨库迁移管理后端（Spring Boot）" \
      org.opencontainers.image.licenses="Apache-2.0"

# 不以 root 运行：迁移任务会写临时文件，避免容器内提权后影响宿主机
RUN groupadd --system --gid 10001 sqlmanager \
 && useradd --system --uid 10001 --gid sqlmanager --create-home --home-dir /app \
      --shell /usr/sbin/nologin sqlmanager

WORKDIR /app
COPY --from=build --chown=sqlmanager:sqlmanager /build/target/*.jar /app/app.jar

# 容器内必须监听 0.0.0.0 才能被同网络的代理访问；对外暴露由端口发布与网络策略控制，
# 不要把该端口直接发布到公网（详见 docs/wiki/反向代理-API-WebSocket.md）。
ENV SERVER_ADDRESS=0.0.0.0 \
    JAVA_OPTS=""

USER sqlmanager
EXPOSE 9080

# 就绪探针复用 /health/ready：管理库不可应答时返回 503，供编排层摘流。
HEALTHCHECK --interval=30s --timeout=5s --start-period=60s --retries=3 \
  CMD /bin/sh -c 'wget -q -O - http://127.0.0.1:9080/sql-manager/api/health/ready >/dev/null 2>&1 || exit 1'

ENTRYPOINT ["/bin/sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
