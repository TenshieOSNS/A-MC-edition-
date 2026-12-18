'use strict';
// Usage: node src/migrate-cli.js   (uses CLOUDDESK_DATA_DIR, default ./data)
const { loadConfig } = require('./config');
const { Db, migrate } = require('./db');

const cfg = loadConfig();
const db = new Db(cfg.dbPath);
const applied = migrate(db);
console.log(applied.length ? `Applied: ${applied.join(', ')}` : 'Database is up to date');
db.close();
