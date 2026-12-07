MERGE (c:CallbackLog {phase: 'beforeMigrate'}) ON CREATE SET c.n = 1 ON MATCH SET c.n = c.n + 1;
