CREATE INDEX person_name FOR (n:Person) ON (n.name);
CREATE CONSTRAINT book_isbn FOR (b:Book) REQUIRE b.isbn IS UNIQUE;
