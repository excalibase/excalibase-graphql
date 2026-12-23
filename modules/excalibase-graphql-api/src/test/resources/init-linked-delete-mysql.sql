-- What a delete does to linked rows (EXC-242): one parent/child pair for every ON DELETE rule.
CREATE TABLE cparent (id INT PRIMARY KEY);
CREATE TABLE cchild (id INT PRIMARY KEY, parent_id INT,
    CONSTRAINT cchild_fk FOREIGN KEY (parent_id) REFERENCES cparent (id) ON DELETE CASCADE);
CREATE TABLE rparent (id INT PRIMARY KEY);
CREATE TABLE rchild (id INT PRIMARY KEY, parent_id INT,
    CONSTRAINT rchild_fk FOREIGN KEY (parent_id) REFERENCES rparent (id) ON DELETE RESTRICT);
CREATE TABLE nparent (id INT PRIMARY KEY);
CREATE TABLE nchild (id INT PRIMARY KEY, parent_id INT,
    CONSTRAINT nchild_fk FOREIGN KEY (parent_id) REFERENCES nparent (id) ON DELETE NO ACTION);
CREATE TABLE sparent (id INT PRIMARY KEY);
CREATE TABLE schild (id INT PRIMARY KEY, parent_id INT,
    CONSTRAINT schild_fk FOREIGN KEY (parent_id) REFERENCES sparent (id) ON DELETE SET NULL);
CREATE TABLE tree (id INT PRIMARY KEY, parent_id INT,
    CONSTRAINT tree_fk FOREIGN KEY (parent_id) REFERENCES tree (id) ON DELETE CASCADE);
CREATE TABLE grand (id INT PRIMARY KEY);
CREATE TABLE mid (id INT PRIMARY KEY, parent_id INT,
    CONSTRAINT mid_fk FOREIGN KEY (parent_id) REFERENCES grand (id) ON DELETE CASCADE);
CREATE TABLE leaf (id INT PRIMARY KEY, parent_id INT,
    CONSTRAINT leaf_fk FOREIGN KEY (parent_id) REFERENCES mid (id) ON DELETE CASCADE);
-- A cascade that a RESTRICT one level further down refuses.
CREATE TABLE bparent (id INT PRIMARY KEY);
CREATE TABLE bmid (id INT PRIMARY KEY, parent_id INT,
    CONSTRAINT bmid_fk FOREIGN KEY (parent_id) REFERENCES bparent (id) ON DELETE CASCADE);
CREATE TABLE bleaf (id INT PRIMARY KEY, parent_id INT,
    CONSTRAINT bleaf_fk FOREIGN KEY (parent_id) REFERENCES bmid (id) ON DELETE RESTRICT);
-- Permission rules and row security: rows with an owner.
CREATE TABLE oparent (id INT PRIMARY KEY, owner_id VARCHAR(20) NOT NULL);
CREATE TABLE ochild (id INT PRIMARY KEY, parent_id INT, owner_id VARCHAR(20) NOT NULL,
    CONSTRAINT ochild_fk FOREIGN KEY (parent_id) REFERENCES oparent (id) ON DELETE CASCADE);
CREATE TABLE kparent (id INT PRIMARY KEY, owner_id VARCHAR(20) NOT NULL);
CREATE TABLE kchild (id INT PRIMARY KEY, parent_id INT, owner_id VARCHAR(20) NOT NULL,
    CONSTRAINT kchild_fk FOREIGN KEY (parent_id) REFERENCES kparent (id) ON DELETE RESTRICT);
