-- Realtime on MySQL (EXC-829). No database-level enforcement: the engine decides who sees which change.

CREATE TABLE notes (
    id       INT PRIMARY KEY,
    owner_id CHAR(36) NOT NULL,
    title    VARCHAR(100) NOT NULL
);

CREATE TABLE ledger (
    id         INT PRIMARY KEY,
    amount     DECIMAL(10, 2) NOT NULL,
    created_at DATETIME NULL
);

-- Whoever is listed here may see every change of `gated`: a rule only the database can judge.
CREATE TABLE members (
    member_user CHAR(36) PRIMARY KEY
);

CREATE TABLE gated (
    id    INT PRIMARY KEY,
    title VARCHAR(100) NOT NULL
);

INSERT INTO members (member_user) VALUES ('11111111-1111-1111-1111-111111111111');
