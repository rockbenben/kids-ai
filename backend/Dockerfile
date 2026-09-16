# 参考 Backend 的容器镜像。
#
# 为什么需要它：客户端要连的是一个 **wss://** 地址，而 wss 需要 TLS。
# 在云服务器上从零搭一套（Node + 反向代理 + 证书 + 开机自启 + 日志轮转）
# 是个不小的工作量，而且很容易在「证书没配对」这一步卡住 ——
# 表现和「后端没起来」一模一样。
#
# 这个镜像只打包应用本身，TLS 交给前面的反向代理
# （见 docker-compose.yml 里的 Caddy，它会自动申请并续期证书）。
#
# 构建：
#   docker build -t kidsai-backend ./backend
#
# 单独跑（本地调试用，明文）：
#   docker run --rm -p 8080:8080 kidsai-backend
#
# 带真实 AI 供应商：
#   docker run --rm -p 8080:8080 \
#     -e ASR_PROVIDER=siliconflow -e ASR_API_KEY=sk-... \
#     -e LLM_PROVIDER=deepseek -e LLM_API_KEY=sk-... \
#     kidsai-backend

FROM node:22-alpine

# 以非 root 运行。这个进程会持有 API 密钥，跑在 root 下没有必要。
WORKDIR /app

# 先只拷依赖清单：源码改动不会让依赖层失效，重建快很多
COPY package.json package-lock.json ./

# npm ci 而不是 install：它会校验 lock 文件与 package.json 一致，不一致就失败。
# --omit=dev：这个服务不需要任何开发依赖。
RUN npm ci --omit=dev

COPY src ./src

# 健康检查用 /health，它同时会报出当前的降级项 ——
# 容器编排系统据此判断「活着」，而人据此判断「配好了没」。
HEALTHCHECK --interval=30s --timeout=3s --start-period=5s --retries=3 \
  CMD node -e "fetch('http://127.0.0.1:'+(process.env.PORT||8080)+'/health').then(r=>process.exit(r.ok?0:1)).catch(()=>process.exit(1))"

USER node

ENV NODE_ENV=production
ENV HOST=0.0.0.0
ENV PORT=8080

EXPOSE 8080

CMD ["node", "src/index.js"]
