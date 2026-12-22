#
# 智汇数工坊（DataForge）双 JRE 生产后端 + ETL Worker 一体化镜像
# - 主控制面（sql-manager-backend）：Eclipse Temurin JRE 8
# - 隔离数据面（sql-manager-etl-worker）：Eclipse Temurin JRE 21（/opt/java21）
#

ARG BACKEND_BUILD_IMAGE=maven:3.9-eclipse-temurin-8
ARG WORKER_BUILD_IMAGE=maven:3.9-eclipse-temurin-21
ARG JRE21_IMAGE=eclipse-temurin:21-jre
ARG JRE8_IMAGE=eclipse-temurin:8-jre

# ===== 阶段 1：构建 Backend（JDK 8） =====
FROM ${BACKEND_BUILD_IMAGE} AS build-backend
WORKDIR /build-backend
COPY sql-manager-backend/pom.xml ./
RUN mvn -B -ntp dependency:go-offline
COPY sql-manager-backend/src ./src
RUN mvn -B -ntp -DskipTests package

# ===== 阶段 2：构建 ETL Worker（JDK 21） =====
FROM ${WORKER_BUILD_IMAGE} AS build-worker
WORKDIR /build-worker
COPY sql-manager-etl-worker/pom.xml ./
RUN mvn -B -ntp dependency:go-offline
COPY sql-manager-etl-worker/src ./src
RUN mvn -B -ntp -DskipTests package

# ===== 阶段 3：提取独立 JRE 21 运行时 =====
FROM ${JRE21_IMAGE} AS jre21

# ===== 阶段 4：最终运行镜像（JRE 8 主进程 + JRE 21 Worker 子进程） =====
FROM ${JRE8_IMAGE}

LABEL org.opencontainers.image.title="DataForge Backend + ETL Worker" \
      org.opencontainers.image.description="智汇数工坊（DataForge）跨库迁移管理后端与 JDK 21 ETL Worker" \
      org.opencontainers.image.licenses="Apache-2.0"

RUN groupadd --system --gid 10001 sqlmanager \
 && useradd --system --uid 10001 --gid sqlmanager --create-home --home-dir /app \
      --shell /usr/sbin/nologin sqlmanager \
 && mkdir -p /app/data/etl-files /app/data/etl-artifacts \
 && chmod 700 /app/data/etl-files /app/data/etl-artifacts \
 && chown -R sqlmanager:sqlmanager /app/data

WORKDIR /app
COPY --from=jre21 /opt/java/openjdk /opt/java21
COPY --from=build-backend --chown=sqlmanager:sqlmanager /build-backend/target/*.jar /app/app.jar
COPY --from=build-worker --chown=sqlmanager:sqlmanager /build-worker/target/sql-manager-etl-worker-*.jar /app/worker/sql-manager-etl-worker.jar

ENV SERVER_ADDRESS=0.0.0.0 \
    JAVA_OPTS="" \
    APP_ETL_JAVA_EXECUTABLE=/opt/java21/bin/java \
    APP_ETL_WORKER_JAR=/app/worker/sql-manager-etl-worker.jar

USER sqlmanager
EXPOSE 9080

HEALTHCHECK --interval=30s --timeout=5s --start-period=60s --retries=3 \
  CMD /bin/bash -c 'exec 3<>/dev/tcp/127.0.0.1/9080 && printf "GET /sql-manager/api/health/ready HTTP/1.0\r\nHost: 127.0.0.1\r\n\r\n" >&3 && head -n 1 <&3 | grep -q "200"' || exit 1

# Keep maintenance flags as distinct argv entries. The shell consumes the label as $0.
ENTRYPOINT ["/bin/sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar \"$@\"", "dataforge"]
