CREATE (:Person {name: 'b', age: 2});

MATCH (b:Book) SET b.title = 'T' + b.isbn;
