-- Tables whose storage engine cannot take a write back (MEMORY, MyISAM) beside InnoDB ones, for a project with
-- permissions on. *_notes carry an insert and update check; *_plain have none.

CREATE TABLE mem_notes (
    id     INT PRIMARY KEY,
    title  VARCHAR(50),
    status VARCHAR(20) NOT NULL DEFAULT 'open'
) ENGINE = MEMORY;

CREATE TABLE isam_notes (
    id     INT PRIMARY KEY,
    title  VARCHAR(50),
    status VARCHAR(20) NOT NULL DEFAULT 'open'
) ENGINE = MyISAM;

CREATE TABLE inno_notes (
    id     INT PRIMARY KEY,
    title  VARCHAR(50),
    status VARCHAR(20) NOT NULL DEFAULT 'open'
) ENGINE = InnoDB;

CREATE TABLE mem_plain (
    id    INT PRIMARY KEY,
    label VARCHAR(50)
) ENGINE = MEMORY;

CREATE TABLE isam_plain (
    id    INT PRIMARY KEY,
    label VARCHAR(50)
) ENGINE = MyISAM;

CREATE TABLE inno_plain (
    id    INT PRIMARY KEY,
    label VARCHAR(50)
) ENGINE = InnoDB;

-- Changed to MEMORY and back while the engine runs.
CREATE TABLE shifting (
    id    INT PRIMARY KEY,
    label VARCHAR(50)
) ENGINE = InnoDB;
