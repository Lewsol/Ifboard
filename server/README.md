# Ifboard 自建中继

在一台 Linux 主机上部署一个实例。Android、Windows 和 iPhone / iPad 共用原有配对与加密协议。中继只接收消息和文件密文，能看到房间标识、设备号、时间和大小。它不会自动迁移 Cloudflare 上的数据。

## 启动

在本目录操作。首次部署用 OpenSSL 生成实例访问密钥，保管好 `.env`。更新时沿用原文件。容器以 UID/GID 65532 运行，首次启动前用有权限的账号创建专用数据目录。

```sh
umask 077
test -e .env || printf 'IFBOARD_KEY=%s\n' "$(openssl rand -hex 32)" > .env
test -d data || install -d -m 700 -o 65532 -g 65532 data
docker compose up -d --build
docker compose ps
```

Compose 只向宿主机开放 `127.0.0.1:9854`，直接把宿主机的 `./data/` 目录挂到容器的 `/data`。数据库文件是 `./data/relay.db`。已有反向代理应运行在能访问这个回环地址的网络环境中。容器内的 `127.0.0.1` 通常指向容器自身。

也可在装有 Go 1.26 的环境中编译单个可执行文件。以下命令和 Compose 二选一，使用独立、可写的工作目录，数据库默认为该目录下的 `relay.db`。

```sh
CGO_ENABLED=0 go build -trimpath -o ifboard-relay .
export IFBOARD_KEY="$(sed -n 's/^IFBOARD_KEY=//p' .env)"
./ifboard-relay -listen 127.0.0.1:9854 -db ./relay.db
```

## 配置现有反向代理

将域名的 HTTPS 和 WSS 请求原样转发给 `http://127.0.0.1:9854`。保留完整路径、查询参数、Authorization 和 X-Ifb-* 请求头。关闭此站点的请求日志，错误日志、监控与上游代理也应隐藏包含密钥的 URL。禁止缓存响应。

例如，在已有 Nginx HTTPS 站点中添加以下配置。`proxy_pass` 末尾不要加斜杠。

```nginx
location /ifboard/ {
    access_log off;
    client_max_body_size 20m;
    proxy_pass http://127.0.0.1:9854;
    proxy_http_version 1.1;
    proxy_set_header Upgrade $http_upgrade;
    proxy_set_header Connection "upgrade";
    proxy_read_timeout 300s;
    proxy_cache off;
}
```

使用 Caddy 时，在现有站点中添加 `reverse_proxy /ifboard/* 127.0.0.1:9854`，保留路径前缀。

## 验证与配对

向导只需填写服务器域名，例如 `relay.example.com` 或 `https://relay.example.com`。省略协议时默认使用 HTTPS。访问密钥是 `.env` 中 `IFBOARD_KEY` 的值，由 64 位小写十六进制字符组成。配对码另由客户端生成。

先检查公开的 `GET /ifboard/health`，预期返回 `ifboard relay ready`。再检查带密钥的地址，预期返回 `ifboard relay ok`。访问同步接口仍需密钥。用公网域名检查时请使用 HTTPS。

```sh
curl -fsS http://127.0.0.1:9854/ifboard/health
key=$(sed -n 's/^IFBOARD_KEY=//p' .env)
printf 'url = "http://127.0.0.1:9854/ifboard/%s/health"\n' "$key" | curl -fsS -K -
```

1. 在第一台设备打开「同步设置向导」，选择「自建中继服务器」，输入域名并验证。通过后单独输入访问密钥，验证通过才保存。
2. 复制配对信息，在其他设备的向导中选择加入已有设备。配对信息包含密钥，只交给受信任设备。核对指纹，使用不同网络双向复制文本。
3. 验证固定条目、词库和设置同步。发送一个大于 4 MiB 的文件，确认接收后不再显示为待收。原 Cloudflare 地址单独保留，可在向导中切回。

## 存储与维护

- 每个房间最多 16 个同时在线的设备。剪贴板密文上限 1 MiB，每台设备最近一条可补发 30 分钟。
- 词库与设置单项上限 16 MiB，房间合计 50 MiB。文件传输最多 25 块，每块明文 4 MiB，待收密文合计 300 MiB。未完成上传保留 24 小时，完成后最多保留 7 天。连续 180 天未访问存储的房间会清理存储数据。
- 升级前用 `docker compose stop relay` 停写，备份整个 `./data/` 文件夹（包含 SQLite 的 WAL 文件）及单独保存的 `.env`。恢复时停服，恢复同一份目录和密钥，核对目录和数据库文件的所有者为 `65532:65532`，再用 `docker compose up -d --build` 启动。
- 实例地址泄漏时更换 `.env` 内的密钥并重建容器，所有设备更新地址。若配对信息也泄漏，还需在客户端重新生成配对码并重新配对。
- 在 `server/` 执行 `go test ./...`。使用 Node.js 24 对临时测试实例执行 `node ../cloudflare/relay/test/relay-test.mjs "<测试实例基址>"`，覆盖剪贴板、云存储及文件传输。仅使用临时密钥，命令行参数可能被记录。
