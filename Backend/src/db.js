'use strict';
const fs = require('node:fs');
const path = require('node:path');
const crypto = require('node:crypto');
const { DatabaseSync } = require('node:sqlite');

const MIGRATIONS_DIR = path.join(__dirname, '..', 'migrations');

class Db {
  constructor(file) {
    this.raw = new DatabaseSync(file);
    this.raw.exec('PRAGMA journal_mode = WAL; PRAGMA foreign_keys = ON; PRAGMA busy_timeout = 5000;');
  }
  get(sql, ...p) { return this.raw.prepare(sql).get(...p); }
  all(sql, ...p) { return this.raw.prepare(sql).all(...p); }
  run(sql, ...p) { return this.raw.prepare(sql).run(...p); }
  tx(fn) {
    this.raw.exec('BEGIN IMMEDIATE');
    try {
      const r = fn();
      this.raw.exec('COMMIT');
      return r;
    } catch (e) {
      this.raw.exec('ROLLBACK');
      throw e;
    }
  }
  close() { this.raw.close(); }
}

/** Apply pending migrations in filename order. Refuses to run if an applied migration was edited. */
function migrate(db, dir = MIGRATIONS_DIR) {
  db.raw.exec(`CREATE TABLE IF NOT EXISTS schema_migrations (
    version TEXT PRIMARY KEY, checksum TEXT NOT NULL, applied_at INTEGER NOT NULL)`);
  const files = fs.readdirSync(dir).filter((f) => /^\d+_.+\.sql$/.test(f)).sort();
  const applied = [];
  for (const f of files) {
    const sql = fs.readFileSync(path.join(dir, f), 'utf8');
    const checksum = crypto.createHash('sha256').update(sql).digest('hex');
    const row = db.get('SELECT checksum FROM schema_migrations WHERE version = ?', f);
    if (row) {
      if (row.checksum !== checksum) throw new Error(`Migration ${f} was modified after being applied`);
      continue;
    }
    db.tx(() => {
      db.raw.exec(sql);
      db.run('INSERT INTO schema_migrations(version, checksum, applied_at) VALUES (?,?,?)', f, checksum, Date.now());
    });
    applied.push(f);
  }
  return applied;
}

function openDb(file) {
  const db = new Db(file);
  migrate(db);
  return db;
}

module.exports = { Db, openDb, migrate };
