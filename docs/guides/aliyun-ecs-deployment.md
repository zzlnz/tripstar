# 织途（TripStar）阿里云 ECS 部署与运维指南

本文档记录 **织途（TripStar）** 在阿里云 ECS（Ubuntu 22.04，2 核 2 GiB）上的完整部署架构、配置明细、日常更新发布流程与运维排障手册，方便后续维护与二次迁移。

> **安全提示**：本文档位于代码仓库中，**不包含**任何真实服务器密码、数据库密码或第三方 API Key。所有敏感凭证均仅存放在服务器 `/opt/tripstar/.env`（权限 `600`）与 `/opt/tripstar/runtime_settings.json` 中。

---

## 1. 当前线上环境概览

| 项目 | 配置 / 说明 |
| --- | --- |
| **访问入口** | `http://<YOUR_ECS_IP>` |
| **健康检查** | `http://<YOUR_ECS_IP>/health` |
| **云服务商 / 地域** | 阿里云 ECS · 华东 1（杭州） |
| **实例 ID** | `<YOUR_INSTANCE_ID>` |
| **实例规格** | 2 vCPU / 2 GiB 内存 + **4 GiB Swap** / 40 GiB 系统盘 |
| **操作系统** | Ubuntu 22.04 LTS（64 位，x86_64） |
| **免费试用额度** | ¥300 实例与系统盘额度（`0.123 元/小时`）+ 20 GiB/月中国内地公网流量 |
| **试用有效期** | **2026-12-27 08:00 ~ 2027-03-27 08:00**（到期前务必处理续费或释放） |
| **运行栈** | OpenJDK 21 · MySQL 8.0 · Nginx 1.18 · systemd |

### 部署架构

```mermaid
flowchart LR
    U[浏览器用户] -->|HTTP :80| NG[Nginx 1.18]
    NG -->|静态资源 /| WEB[/opt/tripstar/web<br/>React 19 + Vite dist]
    NG -->|/api/* SSE & WS 反代<br/>/health| APP[Spring Boot 4<br/>127.0.0.1:8081<br/>JDK 21 / -Xmx768m]
    APP -->|JDBC :3306| DB[(MySQL 8.0<br/>tripstar 库<br/>128M Buffer Pool)]
    APP -.->|按需外呼| EXT[阿里云百炼 Qwen / 高德地图 API]
```

---

## 2. 安全组规则

在阿里云控制台 **「云服务器 ECS → 实例 → 网络与安全组」** 中已配置如下入方向规则：

| 端口 / 协议 | 授权对象 | 用途 |
| --- | --- | --- |
| `TCP 80` | `0.0.0.0/0` | 公网 HTTP 访问前端页面与 `/api` 反代入口 |
| `TCP 443` | `0.0.0.0/0` | 预留 HTTPS（绑定域名并配置 SSL 证书后使用） |
| `TCP 22` | `0.0.0.0/0` | SSH 远程管理（建议后续收紧为常用 IP） |
| `TCP 8081` | **不对外放行** | 后端仅监听本地由 Nginx 反代，降低攻击面 |

---

## 3. 服务器目录与核心配置

### 3.1 目录结构

```text
/opt/tripstar/
├── app-0.0.1-SNAPSHOT.jar     # Spring Boot 后端可执行 JAR（约 87 MB）
├── web/                       # 前端生产构建产物（TripStar-Web/dist/）
│   ├── index.html
│   └── assets/
├── .env                       # 生产环境变量（chmod 600，不入库）
├── runtime_settings.json      # 运行时 AI / 地图配置（不入库）
├── schema.sql                 # 数据库表结构 DDL（8 张表）
├── data.sql                   # 初始化演示种子数据
└── logs/                      # 应用运行日志目录
```

### 3.2 低内存稳跑调优（2 GiB RAM）

为避免 2 核 2 GiB 实例运行 Java 21 + MySQL 8.0 时触发 OOM，已做三项关键优化：

1. **开启 4 GiB Swap**：`/swapfile`（已写入 `/etc/fstab`，`vm.swappiness=20`）
2. **MySQL 内存限制**（`/etc/mysql/mysql.conf.d/99-tripstar-lowmem.cnf`）：
   ```ini
   [mysqld]
   innodb_buffer_pool_size = 128M
   performance_schema = OFF
   max_connections = 64
   ```
3. **JVM 堆内存限制**（`/etc/systemd/system/tripstar.service`）：
   ```ini
   ExecStart=/usr/bin/java -Xms256m -Xmx768m -XX:+UseG1GC -Dfile.encoding=UTF-8 \
     -jar /opt/tripstar/app-0.0.1-SNAPSHOT.jar \
     --spring.profiles.active=prod --server.port=8081
   ```

> 实测全栈启动后物理内存占用约 `915 MiB / 1.7 GiB`，仍保留 `650+ MiB` 可用内存。

### 3.3 Nginx 反向代理（含 SSE / WebSocket 支持）

配置文件位于 `/etc/nginx/sites-available/tripstar`（已软链至 `sites-enabled/`），核心要点：
- **SPA 路由回退**：`try_files $uri $uri/ /index.html;`
- **SSE 流式规划不缓冲**：`proxy_buffering off;`、`proxy_cache off;`、`proxy_read_timeout 600s;`
- **WebSocket 透传**：配合 `/etc/nginx/conf.d/ws-map.conf` 设置 `Upgrade` 与 `Connection` 头

### 3.4 环境变量文件（`/opt/tripstar/.env`）

```dotenv
DB_URL=jdbc:mysql://localhost:3306/tripstar?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai&allowPublicKeyRetrieval=true&useSSL=false
DB_USERNAME=tripstar
DB_PASSWORD=<由部署脚本自动生成的随机强密码>
CORS_ALLOWED_ORIGINS=http://<YOUR_ECS_IP>,http://127.0.0.1,http://localhost:5174
AI_TRACE_ENABLED=false

# 如需通过环境变量注入 AI / 地图 Key，可按需追加：
# AI_DASHSCOPE_ENABLED=true
# AI_DASHSCOPE_API_KEY=<your_dashscope_key>
# AMAP_ENABLED=true
# AMAP_KEY=<your_amap_key>
```

---

## 4. 代码更新与重新部署流程

采用 **「本地 Mac 编译打包 → 上传产物 → 远程重启」** 模式，避免在 2 GiB 服务器上直接编译导致卡顿或 OOM。

### 4.1 仅更新前端（`TripStar-Web`）

```bash
cd TripStar-Web
npm run build
rsync -az --delete -e "ssh -i ~/.ssh/id_ed25519_aliyun" dist/ root@<YOUR_ECS_IP>:/opt/tripstar/web/
```

前端静态文件替换后立即生效，无需重启 Nginx。

### 4.2 仅更新后端（`TripStar-Java`）

> 注意：本地编译必须指定 **JDK 21**。

```bash
JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home \
  mvn -f TripStar-Java/pom.xml package -DskipTests

scp -i ~/.ssh/id_ed25519_aliyun \
  TripStar-Java/app/target/app-0.0.1-SNAPSHOT.jar \
  root@<YOUR_ECS_IP>:/opt/tripstar/app-0.0.1-SNAPSHOT.jar

ssh -i ~/.ssh/id_ed25519_aliyun root@<YOUR_ECS_IP> 'systemctl restart tripstar'
```

等待约 20~40 秒后验证健康检查：

```bash
curl -sS http://<YOUR_ECS_IP>/health
```

---

## 5. 日常运维与常用排障命令

### 5.1 SSH 免密登录

本机已生成专用密钥 `~/.ssh/id_ed25519_aliyun` 并写入服务器 `~/.ssh/authorized_keys`：

```bash
ssh -i ~/.ssh/id_ed25519_aliyun root@<YOUR_ECS_IP>
```

### 5.2 服务状态与日志排查

```bash
# 查看核心服务状态（应全为 active）
ssh -i ~/.ssh/id_ed25519_aliyun root@<YOUR_ECS_IP> 'systemctl is-active tripstar nginx mysql'

# 实时查看后端日志
ssh -i ~/.ssh/id_ed25519_aliyun root@<YOUR_ECS_IP> 'journalctl -u tripstar -f'

# 查看最近 100 行后端日志
ssh -i ~/.ssh/id_ed25519_aliyun root@<YOUR_ECS_IP> 'journalctl -u tripstar -n 100 --no-pager'

# 查看 Nginx 错误日志
ssh -i ~/.ssh/id_ed25519_aliyun root@<YOUR_ECS_IP> 'tail -n 50 /var/log/nginx/error.log'

# 查看服务器内存、Swap 与磁盘使用率
ssh -i ~/.ssh/id_ed25519_aliyun root@<YOUR_ECS_IP> 'free -h && df -h /'
```

### 5.3 常见问题速查

| 现象 | 排查与处理 |
| --- | --- |
| 访问 `/health` 返回 `502 Bad Gateway` | 后端正在启动（约 30~40s）或已崩溃；用 `journalctl -u tripstar -n 80` 查看具体报错 |
| 页面能打开但接口跨域报错 | 检查 `/opt/tripstar/.env` 中 `CORS_ALLOWED_ORIGINS` 是否包含当前访问域名/IP，改完执行 `systemctl restart tripstar` |
| SSE 流式规划卡住一次性返回 | 确认 `/etc/nginx/sites-available/tripstar` 中 `/api/` 已配置 `proxy_buffering off;` |
| 规划提示缺少 AI / 地图配置 | 在管理后台配置或在 `/opt/tripstar/.env`、`runtime_settings.json` 填入有效的百炼与高德 Key 后重启后端 |

---

## 6. 后续安全加固与到期提醒

1. **重置 root 密码 / 禁用密码登录**：当前已配好 SSH 公钥免密登录，建议在阿里云控制台重新修改一次 `root` 密码，或在 `/etc/ssh/sshd_config` 中设置 `PasswordAuthentication no` 后执行 `systemctl reload ssh`。
2. **数据库定期备份**：重要演示或迭代前可导出备份：
   ```bash
   ssh -i ~/.ssh/id_ed25519_aliyun root@<YOUR_ECS_IP> 'mysqldump tripstar > /opt/tripstar/backup_$(date +%F).sql'
   ```
3. **免费试用到期处理（2027-03-27 前）**：
   - 如不再继续使用：提前备份数据并在阿里云 ECS 控制台**释放实例**，避免转按量付费产生额外费用。
   - 如需继续运行：可使用账号内剩余的 **阿里云高校计划学生代金券**（在「费用与成本 → 卡券」查看）续费或新开包年包月实例。
4. **绑定域名与 HTTPS（可选）**：如后续购买域名并完成备案，将域名 A 记录解析至 `<YOUR_ECS_IP>`，使用 `certbot --nginx` 即可免费自动签发并续期 Let's Encrypt SSL 证书。
