-- What a write reaches beyond its table: the tables a view reads and those a trigger names. Tables whose engine cannot
-- take a write back stand beside harmless triggers and views, in this database and in another one.

CREATE TABLE isam_base (id INT PRIMARY KEY, label VARCHAR(50)) ENGINE = MyISAM;
CREATE VIEW isam_view AS SELECT id, label FROM isam_base;
CREATE VIEW isam_view_view AS SELECT id, label FROM isam_view;

CREATE TABLE inno_base (id INT PRIMARY KEY, label VARCHAR(50)) ENGINE = InnoDB;
CREATE VIEW inno_view AS SELECT id, label FROM inno_base;

-- A trigger that writes into a MEMORY table.
CREATE TABLE audit (id INT AUTO_INCREMENT PRIMARY KEY, what VARCHAR(50)) ENGINE = MEMORY;
CREATE TABLE logged (id INT PRIMARY KEY, label VARCHAR(50)) ENGINE = InnoDB;
CREATE TRIGGER logged_audit AFTER INSERT ON logged FOR EACH ROW INSERT INTO audit (what) VALUES (NEW.label);

-- A name with $ in it, in another database: other.cash$ cannot undo, other.cash can.
CREATE DATABASE other;
CREATE TABLE other.cash$ (id INT AUTO_INCREMENT PRIMARY KEY, what VARCHAR(50)) ENGINE = MEMORY;
CREATE TABLE other.cash (id INT AUTO_INCREMENT PRIMARY KEY, what VARCHAR(50)) ENGINE = InnoDB;
CREATE TABLE pay (id INT PRIMARY KEY, label VARCHAR(50)) ENGINE = InnoDB;
CREATE TRIGGER pay_cash AFTER INSERT ON pay FOR EACH ROW INSERT INTO other.cash$ (what) VALUES (NEW.label);
CREATE TABLE till (id INT PRIMARY KEY, label VARCHAR(50)) ENGINE = InnoDB;
CREATE TRIGGER till_cash AFTER INSERT ON till FOR EACH ROW INSERT INTO other.cash (what) VALUES (NEW.label);

-- Harmless triggers: one sets a column, one names its own table, two name each other.
CREATE TABLE stamped (id INT PRIMARY KEY, label VARCHAR(50), updated_at DATETIME) ENGINE = InnoDB;
CREATE TRIGGER stamped_at BEFORE INSERT ON stamped FOR EACH ROW SET NEW.updated_at = NOW();
CREATE TABLE note (id INT PRIMARY KEY, label VARCHAR(50), note VARCHAR(50)) ENGINE = InnoDB;
CREATE TRIGGER note_self BEFORE INSERT ON note FOR EACH ROW SET NEW.note = CONCAT('note ', NEW.label);
CREATE TABLE ping (id INT PRIMARY KEY, label VARCHAR(50)) ENGINE = InnoDB;
CREATE TABLE pong (id INT PRIMARY KEY, label VARCHAR(50)) ENGINE = InnoDB;
CREATE TRIGGER ping_reads BEFORE INSERT ON ping FOR EACH ROW SET @seen = (SELECT COUNT(*) FROM pong);
CREATE TRIGGER pong_reads BEFORE INSERT ON pong FOR EACH ROW SET @seen = (SELECT COUNT(*) FROM ping);

-- A trigger into an InnoDB table whose name a MEMORY table in another database shares, and a MEMORY table named log
-- beside a trigger whose body only says login.
CREATE TABLE audit_ok (id INT AUTO_INCREMENT PRIMARY KEY, what VARCHAR(50)) ENGINE = InnoDB;
CREATE TABLE `log` (id INT PRIMARY KEY) ENGINE = MEMORY;
CREATE TABLE login (id INT PRIMARY KEY, label VARCHAR(50)) ENGINE = InnoDB;
CREATE TRIGGER login_audit AFTER INSERT ON login FOR EACH ROW INSERT INTO audit_ok (what) VALUES ('login');
CREATE TABLE other.audit_ok (id INT PRIMARY KEY) ENGINE = MEMORY;
CREATE TABLE other.sess (id INT PRIMARY KEY) ENGINE = MEMORY;
