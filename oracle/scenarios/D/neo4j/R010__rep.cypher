MERGE (c:DCounter {id: 1}) ON CREATE SET c.n = 1 ON MATCH SET c.n = c.n + 1;
