'use strict';
const { createApp } = require('./app');

async function main() {
  const app = createApp();
  const addr = await app.listen();
  app.log('info', 'CloudDesk backend listening', {
    address: addr.address, port: addr.port, tls: !!app.cfg.tls,
    ice: { stun: app.cfg.ice.stunUrls.length > 0, turn: app.cfg.ice.turnUrls.length > 0 && !!app.cfg.ice.turnSecret },
  });
  if (!app.cfg.tls && !app.cfg.trustProxy) {
    app.log('warn', 'Serving plain HTTP/WS. Put a TLS-terminating reverse proxy in front (see Documentation/DEPLOYMENT.md) or set CLOUDDESK_TLS_CERT/KEY.');
  }
  let stopping = false;
  const stop = async (sig) => {
    if (stopping) return;
    stopping = true;
    app.log('info', 'shutting down', { sig });
    await app.close();
    process.exit(0);
  };
  process.on('SIGTERM', () => stop('SIGTERM'));
  process.on('SIGINT', () => stop('SIGINT'));
}

main().catch((e) => {
  console.error(e);
  process.exit(1);
});
