# 反向代理、API 与 WebSocket

## 默认路径约定

| 用途 | 默认路径 |
| --- | --- |
| 前端静态站点 | `/sql-manager/` |
| REST API | `/sql-manager/api/` |
| 健康检查 | `/sql-manager/api/health` |
| WebSocket | `/sql-manager/api/ws` |

前端的 Vite 基址、路由、Axios 基址和 WebSocket 路径目前都固定为 `/sql-manager`。后端可以通过 `APP_CONTEXT_PATH` 和 `API_SERVLET_PATH` 改路径，但只有在同步修改前端并重新构建后才可部署。

## Nginx 示例

将前端 `dist/` 中的内容部署到 `/srv/www/sql-manager/` 后，以下示例可保留请求 URI 并将 API 与 WebSocket 转发给默认后端。请按组织规范补充证书、访问日志、限流、网络 ACL 和安全头。这个示例假定 Nginx 是公网边缘，并依赖默认 `SERVER_ADDRESS=127.0.0.1` 使后端 `9080` 只接受本机 Nginx。

```nginx
# 放在 http {} 范围内
map $http_upgrade $connection_upgrade {
    default upgrade;
    ''      close;
}

# Only raw binary POSTs and bodyless CORS preflights may use the upload location.
map "$request_method:$http_content_type:$content_length:$http_transfer_encoding" $etl_upload_allowed {
    default 0;
    ~*^POST:application/octet-stream:[0-9]*:(?:chunked)?$ 1;
    ~^OPTIONS::0?:$ 1;
}

server {
    listen 443 ssl http2;
    server_name sql.example.internal;

    # ssl_certificate / ssl_certificate_key 由部署平台安全注入。
    root /srv/www;

    location = /sql-manager {
        return 308 /sql-manager/;
    }

    location /sql-manager/ {
        try_files $uri $uri/ /sql-manager/index.html;
    }

    location = /sql-manager/api/etl/files {
        if ($etl_upload_allowed = 0) { return 415; }
        client_max_body_size 64m;
        client_body_timeout 120s;
        # Buffer before dispatch so slow or truncated uploads never start a partial write.
        proxy_request_buffering on;
        proxy_send_timeout 120s;
        proxy_read_timeout 150s;
        proxy_next_upstream off;
        proxy_intercept_errors off;
        error_page 413 = @etl_too_large;
        error_page 408 = @etl_read_timeout;
        error_page 504 = @etl_upstream_timeout;
        proxy_pass http://127.0.0.1:9080;
        proxy_http_version 1.1;
        proxy_set_header Host $host;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_set_header X-Forwarded-For $remote_addr;
    }

    # Application errors (including 413/408) pass through unchanged.
    location @etl_too_large {
        default_type application/json;
        return 413 '{"code":413,"messageKey":"dfDeploy.proxyTooLarge"}';
    }
    location @etl_read_timeout {
        default_type application/json;
        return 408 '{"code":408,"messageKey":"dfDeploy.proxyReadTimeout"}';
    }
    location @etl_upstream_timeout {
        default_type application/json;
        return 504 '{"code":504,"messageKey":"dfDeploy.proxyUpstreamTimeout"}';
    }

    location /sql-manager/api/ {
        # 没有尾随斜杠，保留 /sql-manager/api/... 原始路径给后端。
        proxy_pass http://127.0.0.1:9080;
        proxy_http_version 1.1;
        proxy_set_header Host $host;
        # 覆盖而非拼接客户端提交的 X-Forwarded-For，避免把可伪造值传给后端。
        proxy_set_header X-Real-IP $remote_addr;
        proxy_set_header X-Forwarded-For $remote_addr;
        proxy_set_header X-Forwarded-Proto $scheme;
        proxy_set_header Authorization $http_authorization;
        proxy_set_header Upgrade $http_upgrade;
        proxy_set_header Connection $connection_upgrade;
        proxy_read_timeout 90s;
    }
}
```

示例没有提供可直接用于互联网的完整安全策略。生产部署至少应使用 HTTPS/WSS、限制入口网络、设置合理请求体限制和超时、记录脱敏日志，并将后端端口限制在反向代理或可信网络可达范围内。若 Nginx 与后端不在同一宿主机或使用容器网络，必须显式设置 `SERVER_ADDRESS`，同时用安全组、NetworkPolicy 或主机防火墙拒绝任何绕过受信代理直接访问后端端口的流量；仅改变监听地址不是安全边界。

## 二进制上传与故障定位

镜像使用 `sql-manager-frontend/nginx.conf`，上例针对独立边缘改用本机 upstream。多层代理每一层都要检查相同的精确路径，不能全站调大，也不能只改最内层。`POST /sql-manager/api/etl/files` 仅接收 `application/octet-stream` 原始字节，不是 multipart；透传 `Authorization`、`Idempotency-Key`、`X-File-Size`（十进制字节数）、`X-File-SHA256`（64 位小写十六进制）。查询使用 `GET /sql-manager/api/etl/files/upload` 和同一键，其他 API、SSE、WebSocket 不获得 64 MiB 上传配额。

- 入口先缓存请求，给临时目录按并发数乘 64 MiB 预留受限磁盘并限制并发。`client_body_timeout 120s` 约束相邻读间隔，不是整体时长；上游写/读空闲分别 120/150 秒。应用读取另有 120 秒期限；前端只给二进制 POST 300 秒总预算。禁止代理自动重放 POST。
- 网关本地产生的 413、408、504 分别使用 `dfDeploy.proxyTooLarge`、`dfDeploy.proxyReadTimeout`、`dfDeploy.proxyUpstreamTimeout`；断连时可能没有响应体。上游 413 `ETL_FILE_SIZE_INVALID`、408 `ETL_FILE_UPLOAD_TIMEOUT`、422 长度/摘要不符原样透传。收到 504、客户端超时或连接中断不意味着未提交；先查同一键，404 也不能证明原请求永远不会成功。只有显式重试才能重发原文件和原键。
- 在隔离环境用授权身份从前端端口发包（不是直连后端），每个样本用新键和匹配摘要：1,048,576、1,048,577、67,108,864 字节均应 201，同键查询返回一致的资产、长度、摘要；67,108,865 字节应为网关 413，不能只用会提前拒绝超限文件的页面模拟。再用小请求谎报超长、错误摘要，分别应为应用 413、422。对比请求前后资产目录、临时文件及同键查询，超限或校验失败不得新增文件；不要删除未知文件来让检查通过。
- 保持连续发送、总用时超过 30 秒但在预算内应成功；另测中途停发超过 120 秒、响应超时和主动取消，区分未到上游与结果未知。负对照：同路径非二进制 POST 被拒，普通 API 的 1 MiB + 1 请求仍受默认限制，伪造 API 路径不得返回成功业务 JSON。

## 登录限速的可信代理边界

后端通过 Spring Boot 2.7 的内嵌 Tomcat `RemoteIpValve` 处理转发头。它仅在 TCP 对端匹配 `APP_TRUSTED_PROXY_IP_REGEX` 时才会从右向左处理 `X-Forwarded-For`，剥离受信代理并把第一个非受信地址写入 `request.getRemoteAddr()`；登录限速使用的正是这个容器已验证后的地址。

默认正则是精确的 IPv4 loopback `127[.]0[.]0[.]1`，与上面的单机 Nginx `proxy_pass http://127.0.0.1:9080` 对应。Nginx 通过 IPv6 loopback、容器网络或多级负载均衡部署时，必须由受控外部配置将 `APP_TRUSTED_PROXY_IP_REGEX` 改为实际最后一跳代理的精确正则，例如 `127[.]0[.]0[.]1|0:0:0:0:0:0:0:1|::1`。不要使用 `.*`、宽泛私网段或 Tomcat 的默认内部代理范围，也不要向后端公开 `9080`。

单跳公网 Nginx 应覆写 `X-Forwarded-For` 为 `$remote_addr`，如示例所示。若 Nginx 前还有受信 CDN/LB，只有先在 Nginx 用精确 `set_real_ip_from`、`real_ip_header` 和受控网络入口验证该上游后，才能按该拓扑保留可信链；绝不能把公网请求自带的转发头原样传给后端。

## CORS 与浏览器来源

后端通过 `APP_ALLOWED_ORIGINS` 同时限制 HTTP CORS 和 WebSocket 握手来源。该变量应是逗号分隔的精确 Origin，例如：

```text
APP_ALLOWED_ORIGINS=https://sql.example.internal
```

不要使用 `*`，不要包含 URL 路径，也不要将未经控制的开发域名加入生产列表。若前端和 API 通过同一 Origin 的反向代理提供，仍应保留明确来源配置以避免部署漂移。

## REST API

- `GET /sql-manager/api/health` 用于探活，不需要 JWT。
- `POST /sql-manager/api/auth/login` 用于登录。
- 除登录、探活及受控文档资源外，API 使用 `Authorization: Bearer <JWT>` 鉴权。
- 当前角色策略默认允许已登录 `VIEWER` 读取；写操作要求 `DBA` 或 `ADMIN`，带有更窄角色标记的端点会进一步限制。

Knife4j 默认由 `KNIFE4J_ENABLED=false` 关闭。即使在受控环境中开启，也只应通过管理网络或反向代理 ACL 暴露。访问地址受上下文和 API 路径影响；在默认路径下应从 `/sql-manager/api/doc.html` 开始验证，而不是将接口文档公开到互联网。

## WebSocket 流程

浏览器不在 WebSocket URL 中携带 JWT。当前流程是：

1. 用户通过 REST 登录取得 JWT。
2. 前端带 JWT 调用不可缓存的 `POST /sql-manager/api/auth/ws-ticket`。
3. 后端签发短期、一次性的随机握手票据。
4. 前端连接 `/sql-manager/api/ws?ticket=<票据>`。
5. 后端在握手时消费票据；票据不能再次使用。
6. 已建立连接不会超过签发票据时 JWT 的到期时间；后端定期清理到期会话，前端在收到 REST `401` 时也会立即关闭本地实时通道。

反向代理仍可能记录 URL，因此日志应对查询参数实施脱敏或最小化保存。票据降低 JWT 暴露和重放风险，但不替代 TLS、来源白名单、访问控制和日志治理。

默认情况下，待消费票据最多 1024 个、全局在线会话最多 200 个、同一用户最多 3 个。待消费票据池已满时，`POST /auth/ws-ticket` 返回 REST `429`；全局或单用户在线会话已满时，服务端以 WebSocket 策略关闭拒绝新连接。应按实际并发和浏览器多标签使用情况，通过配置变量在受控环境调优，而不是取消上限。
