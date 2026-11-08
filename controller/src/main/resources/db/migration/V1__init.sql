CREATE TABLE users (
    username TEXT PRIMARY KEY,
    password_hash TEXT NOT NULL,
    created_at TEXT NOT NULL
);

CREATE TABLE sessions (
    token TEXT PRIMARY KEY,
    username TEXT NOT NULL,
    expires_at TEXT NOT NULL
);

CREATE TABLE audit (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    ts TEXT,
    username TEXT,
    action TEXT,
    object TEXT
);

CREATE TABLE drift (
    service TEXT,
    node TEXT,
    detected_at TEXT,
    diff TEXT,
    PRIMARY KEY (service, node)
);
