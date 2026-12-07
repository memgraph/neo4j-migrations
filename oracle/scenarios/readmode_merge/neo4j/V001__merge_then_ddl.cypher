MERGE (n:RM {k: 1}) SET n.v = 1;
CREATE INDEX FOR (n:RM) ON (n.p);
