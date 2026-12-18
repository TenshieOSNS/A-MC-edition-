# Build from the repository root:  docker build -f Backend/Dockerfile -t clouddesk-backend .
# Zero runtime dependencies: the server uses only Node built-ins (node:sqlite needs Node >= 22.13,
# so the base image is pinned to an exact 22.x that satisfies that).
FROM node:22.14.0-bookworm-slim
# No CLOUDDESK_PORT here on purpose: hosts like Render inject PORT and the server falls back to it
# (CLOUDDESK_PORT still wins if you set it). Locally, with neither set, it listens on 8080.
ENV NODE_ENV=production CLOUDDESK_DATA_DIR=/data CLOUDDESK_HOST=0.0.0.0
WORKDIR /app
COPY Backend/package.json Backend/package.json
COPY Backend/src Backend/src
COPY Backend/migrations Backend/migrations
COPY SignalingServer/src SignalingServer/src
RUN mkdir /data && chown node:node /data
USER node
VOLUME /data
EXPOSE 8080
HEALTHCHECK --interval=30s --timeout=4s --start-period=10s CMD node -e "const p=process.env.CLOUDDESK_PORT||process.env.PORT||8080;fetch('http://127.0.0.1:'+p+'/healthz').then(r=>process.exit(r.ok?0:1)).catch(()=>process.exit(1))"
WORKDIR /app/Backend
CMD ["node", "--disable-warning=ExperimentalWarning", "src/server.js"]
