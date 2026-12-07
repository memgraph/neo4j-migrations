CREATE INDEX c_idx IF NOT EXISTS FOR (n:CallbackLog) ON (n.phase);
MERGE (c:CallbackLog {phase: 'afterMigrate'}) ON CREATE SET c.n = 1 ON MATCH SET c.n = c.n + 1;
