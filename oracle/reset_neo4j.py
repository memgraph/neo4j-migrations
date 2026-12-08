"""Empty a Neo4j database: drop constraints and indexes, delete nodes, then assert it is empty."""
import sys

import neo4j

driver = neo4j.GraphDatabase.driver(f"bolt://localhost:{sys.argv[1]}", auth=None, notifications_min_severity="OFF")


def run(q):
    with driver.session() as s:
        return s.run(q).data()


for r in run("SHOW CONSTRAINTS YIELD name RETURN name"):
    run(f"DROP CONSTRAINT `{r['name']}`")
for r in run("SHOW INDEXES YIELD name, type, owningConstraint WHERE type <> 'LOOKUP' AND owningConstraint IS NULL "
             "RETURN name"):
    run(f"DROP INDEX `{r['name']}`")
run("MATCH (n) CALL (n) { DETACH DELETE n } IN TRANSACTIONS OF 10000 ROWS")
left = (run("SHOW CONSTRAINTS YIELD name RETURN count(*) AS c")[0]["c"],
        run("SHOW INDEXES YIELD type WHERE type <> 'LOOKUP' RETURN count(*) AS c")[0]["c"],
        run("MATCH (n) RETURN count(n) AS c")[0]["c"])
if any(left):
    sys.exit(f"neo4j reset left constraints/indexes/nodes {left}")
