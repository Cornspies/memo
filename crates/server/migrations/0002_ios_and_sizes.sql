-- Schema v2. Devices can be 'ios', and the quota check reads sizes from an index.

CREATE TABLE devices_v2 (
  id           BLOB PRIMARY KEY,
  user_id      BLOB NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  name         TEXT NOT NULL,
  kind         TEXT NOT NULL CHECK (kind IN ('web', 'desktop', 'android', 'ios')),
  token_hash   BLOB NOT NULL UNIQUE,
  created_at   INTEGER NOT NULL,
  last_seen_at INTEGER NOT NULL,
  revoked_at   INTEGER
);
INSERT INTO devices_v2 SELECT id, user_id, name, kind, token_hash, created_at, last_seen_at, revoked_at FROM devices;
DROP TABLE devices;
ALTER TABLE devices_v2 RENAME TO devices;
CREATE INDEX devices_user ON devices(user_id);

CREATE INDEX memo_revisions_size ON memo_revisions(memo_id, LENGTH(ciphertext));
