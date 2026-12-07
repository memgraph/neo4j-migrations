CREATE INDEX r_index_composite FOR (n:R) ON (n.p, n.q);
CREATE CONSTRAINT FOR (n:Dup) REQUIRE n.u IS UNIQUE;
