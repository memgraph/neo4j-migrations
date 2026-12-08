MATCH (n:R) SET n.x = 1;
CREATE INDEX FOR (n:R) ON (n.p);
