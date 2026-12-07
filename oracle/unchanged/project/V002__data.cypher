CREATE (:Person {name: 'a', age: 1});
CREATE (:Book {isbn: '1'});
MATCH (p:Person {name: 'a'}), (b:Book {isbn: '1'}) CREATE (p)-[:READ]->(b);
