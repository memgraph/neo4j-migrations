/*
 * Copyright 2020-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ac.simons.neo4j.migrations.core;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import ac.simons.neo4j.migrations.core.SchemaObject.Kind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class MemgraphDdlTests {

	// One row per form of Memgraph's grammar: drop, kinds, label, properties, name.
	@ParameterizedTest
	@CsvSource(delimiter = '|', nullValues = "-",
			textBlock = """
					CREATE INDEX ON :L                                         | false | LABEL                        | L | []    | -
					DROP INDEX ON :L                                           | true  | LABEL                        | L | []    | -
					CREATE INDEX ON :L(a, b.c)                                 | false | LABEL_PROPERTY               | L | [a,b.c] | -
					CREATE INDEX ON :L(p) WITH CONFIG {"order": "DESC"}        | false | DESC_PROPERTY                | L | [p]   | -
					CREATE INDEX ON :L(p) WITH CONFIG {"order": "ASC"}         | false | LABEL_PROPERTY               | L | [p]   | -
					DROP INDEX ON :L(p)                                        | true  | LABEL_PROPERTY,DESC_PROPERTY | L | [p]   | -
					DROP INDEX ON :L(p) WITH CONFIG {"order": "ASC"}           | true  | LABEL_PROPERTY               | L | [p]   | -
					DROP INDEX ON :L(p) WITH CONFIG {'order': 'DESC'}          | true  | DESC_PROPERTY                | L | [p]   | -
					CREATE GLOBAL INDEX ON :(p)                                | false | GLOBAL_PROPERTY              | - | [p]   | -
					DROP GLOBAL INDEX ON :(p)                                  | true  | GLOBAL_PROPERTY              | - | [p]   | -
					CREATE EDGE INDEX ON :T                                    | false | EDGE_TYPE                    | T | []    | -
					DROP EDGE INDEX ON :T(p)                                   | true  | EDGE_TYPE_PROPERTY           | T | [p]   | -
					CREATE GLOBAL EDGE INDEX ON :(p)                           | false | EDGE_PROPERTY                | - | [p]   | -
					DROP GLOBAL EDGE INDEX ON :(p)                             | true  | EDGE_PROPERTY                | - | [p]   | -
					CREATE POINT INDEX ON :L(loc)                              | false | POINT                        | L | [loc] | -
					DROP POINT INDEX ON :L(loc)                                | true  | POINT                        | L | [loc] | -
					CREATE TEXT INDEX t ON :L                                  | false | TEXT                         | L | []    | t
					CREATE TEXT INDEX t ON :L(a, b)                            | false | TEXT                         | L | [a,b] | t
					CREATE TEXT EDGE INDEX t ON :T(a)                          | false | EDGE_TEXT                    | T | [a]   | t
					DROP TEXT INDEX t                                          | true  | TEXT,EDGE_TEXT               | - | []    | t
					CREATE VECTOR INDEX v ON :L(p) WITH CONFIG {"dimension": 2} | false | VECTOR                      | L | [p]   | v
					CREATE VECTOR INDEX v ON :A&B(p) WITH CONFIG {"dimension": 2} | false | VECTOR                   | - | [p]   | v
					CREATE VECTOR EDGE INDEX v ON :T(p) WITH CONFIG $config    | false | EDGE_VECTOR                  | T | [p]   | v
					DROP VECTOR INDEX v                                        | true  | VECTOR,EDGE_VECTOR           | - | []    | v
					CREATE CONSTRAINT ON (n:K) ASSERT EXISTS (n.p)             | false | EXISTS                       | K | [p]   | -
					DROP CONSTRAINT ON (n:K) ASSERT n.a, n.b IS UNIQUE         | true  | UNIQUE                       | K | [a,b] | -
					CREATE CONSTRAINT ON (n:K) ASSERT n.p IS TYPED INTEGER     | false | TYPED                        | K | [p]   | -
					CREATE INDEX i IF NOT EXISTS FOR (n:L) ON (n.a, n.b)       | false | LABEL_PROPERTY               | L | [a,b] | -
					CREATE INDEX FOR ()-[r:R]-() ON (r.p)                      | false | EDGE_TYPE_PROPERTY           | R | [p]   | -
					CREATE CONSTRAINT FOR (n:K) REQUIRE (n.a, n.b) IS UNIQUE   | false | UNIQUE                       | K | [a,b] | -
					CREATE CONSTRAINT c FOR (n:K) REQUIRE n.p IS NOT NULL      | false | EXISTS                       | K | [p]   | -
					CREATE CONSTRAINT FOR (n:K) REQUIRE n.p IS :: STRING       | false | TYPED                        | K | [p]   | -
					CREATE INDEX ON :L(p) WITH CONFIG {"order": "DE\\u0053C"} | false | DESC_PROPERTY | L | [p] | -
					DROP INDEX ON :L(p) WITH CONFIG {'order': 'A\\u0053C'}   | true  | LABEL_PROPERTY | L | [p] | -
					CREATE INDEX ON :L(p) WITH CONFIG {}                      | false | LABEL_PROPERTY | L | [p] | -
					DROP INDEX ON :L(p) WITH CONFIG {}                        | true  | LABEL_PROPERTY,DESC_PROPERTY | L | [p] | -
					CREATE INDEX FOR ()­[r:R]−() ON (r.p)              | false | EDGE_TYPE_PROPERTY | R | [p] | -
					CREATE INDEX FOR ()－[r:R]‐() ON (r.p)              | false | EDGE_TYPE_PROPERTY | R | [p] | -
					CREATE TEXT INDEX`t`ON :L                                  | false | TEXT                         | L | []    | t
					CREATE TEXT EDGE INDEX`t`ON :T                             | false | EDGE_TEXT                    | T | []    | t
					CREATE VECTOR INDEX`v`ON :L(p)WITH CONFIG {"dimension": 2} | false | VECTOR                       | L | [p]   | v
					DROP TEXT INDEX`t`                                         | true  | TEXT,EDGE_TEXT               | - | []    | t
					CREATE INDEX`i`FOR (n:L) ON (n.p)                          | false | LABEL_PROPERTY               | L | [p]   | -
					CREATE CONSTRAINT ON (`n`:K) ASSERT`n`.p IS UNIQUE         | false | UNIQUE                       | K | [p]   | -
					CREATE INDEX FOR ()—[r:R]—() ON (r.p)          | false | EDGE_TYPE_PROPERTY           | R | [p]   | -
					""")
	void readsEachForm(String statement, boolean drop, String kinds, String label, String properties, String name) {
		MemgraphDdl ddl = MemgraphDdl.parse(statement).orElseThrow();
		assertThat(ddl.drop()).isEqualTo(drop);
		assertThat(ddl.kinds())
			.isEqualTo(Arrays.stream(kinds.split(",")).map(Kind::valueOf).collect(Collectors.toSet()));
		assertThat(ddl.label()).isEqualTo(label);
		assertThat(ddl.properties()).isEqualTo(list(properties));
		assertThat(ddl.name()).isEqualTo(name);
	}

	@ParameterizedTest
	@ValueSource(strings = { "DROP ALL INDEXES", "drop all constraints", "/* c */ DROP ALL INDEXES",
			"/* x */ DROP /* y */ ALL INDEXES", "DROP ALL CONSTRAINTS;", "DROP\u2003ALL\u00a0INDEXES",
			"DROP\u2003ALL\u001cINDEXES" })
	void dropAll(String statement) {
		MemgraphDdl ddl = MemgraphDdl.parse(statement).orElseThrow();
		assertThat(ddl.all()).isTrue();
		assertThat(ddl.drop()).isTrue();
		assertThat(MemgraphDdl.isDrop(statement)).isTrue();
	}

	// Names such as index, indexes or constraints are no schema keywords; forms Memgraph
	// does not accept are no schema statements.
	@ParameterizedTest
	@ValueSource(strings = { "CREATE TRIGGER index ON () CREATE BEFORE COMMIT EXECUTE RETURN 1",
			"CREATE TRIGGER Indexes ON () CREATE BEFORE COMMIT EXECUTE RETURN 1", "DROP TRIGGER constraints",
			"CREATE USER constraints", "CREATE ENUM Index VALUES { A }", "DROP ALL", "DROP ALL INDEXES ON :L",
			"DROP ALL INDEXES 'x'", "CREATE index = (a)-[:R]->(b)", "CREATE constraint = (a)", "CREATE ınDEX ON :L(p)",
			"DROP INDEX idx IF EXISTS", "CREATE CONSTRAINT k FOR (n:L) REQUIRE n.a IS NODE KEY",
			"/* CREATE INDEX ON :L(p) */ RETURN 1", "RETURN 'CREATE INDEX ON :L(p)'", "CREATE (:Index {p: 1})",
			"CREATE INDEX FOR ()-[r:R]->() ON (r.p)" })
	void noSchemaStatement(String statement) {
		assertThat(MemgraphDdl.parse(statement)).isEmpty();
	}

	@ParameterizedTest
	@CsvSource(delimiter = '|', textBlock = """
			CREATE INDEX FOR (n:L) ON (n.p)                                          | true  | false
			CREATE INDEX idx FOR (n:L) ON (n.p)                                      | true  | false
			CREATE INDEX IF NOT EXISTS FOR (n:L) ON (n.p)                            | true  | true
			create range index `my idx` if not exists for (n:L) on (n.p)             | true  | true
			CREATE CONSTRAINT c IF NOT EXISTS FOR (n:L) REQUIRE (n.a, n.b) IS UNIQUE | true  | true
			CREATE CONSTRAINT IF NOT EXISTS FOR (n:L) REQUIRE n.e IS NOT NULL        | true  | true
			CREATE INDEX idx2 // c\\nFOR (n:L) ON (n.p)                              | true  | false
			CREATE /* c */ INDEX FOR (n:L) ON (n.p)                                  | true  | false
			CREATE INDEX `a``b` FOR (n:L) ON (n.p)                                   | true  | false
			CREATE INDEX i /* c */ IF NOT EXISTS FOR (n:L) ON (n.p)                  | true  | true
			/* a\\nb */ CREATE INDEX IF NOT EXISTS FOR (n:A) ON (n.p)                | true  | true
			// the index\\nCREATE INDEX IF NOT EXISTS FOR (n:L) ON (n.p)             | true  | true
			CREATE INDEX for FOR (n:L) ON (n.p)                                      | true  | false
			CREATE INDEX ON :L(p)                                                    | false | false
			CREATE CONSTRAINT ON (n:L) ASSERT n.u IS UNIQUE                          | false | false
			CREATE TEXT INDEX for ON :L(p)                                           | false | false
			""")
	void neo4jFormAndIfNotExists(String statement, boolean neo4jForm, boolean ifNotExists) {
		MemgraphDdl ddl = MemgraphDdl.parse(statement.replace("\\n", "\n")).orElseThrow();
		assertThat(ddl.neo4jForm()).isEqualTo(neo4jForm);
		assertThat(ddl.ifNotExists()).isEqualTo(ifNotExists);
	}

	@ParameterizedTest
	@CsvSource(delimiter = '|', textBlock = """
			CREATE TEXT INDEX `on` ON :L        | on
			CREATE TEXT INDEX on ON :L          | on
			CREATE TEXT INDEX for ON :L(p)      | for
			CREATE TEXT INDEX índice ON :L(p)   | índice
			CREATE TEXT INDEX `=` ON :L         | =
			CREATE TEXT INDEX a゛ ON :L         | a゛
			DROP TEXT INDEX t;                  | t
			DROP TEXT INDEX `for`               | for
			DROP TEXT INDEX t1 // done          | t1
			""")
	void indexNames(String statement, String name) {
		assertThat(MemgraphDdl.parse(statement).orElseThrow().name()).isEqualTo(name);
	}

	// Any character that is no delimiter belongs to a name, as in Memgraph's lexer.
	@Test
	void namesBeyondAscii() {
		String chars = "\u1885\u1886\u2118\u212E\u309B\u309C\u0387\u1369\u1371\u19DA";
		MemgraphDdl ddl = MemgraphDdl.parse("CREATE INDEX ON :Straße(größe, p$" + chars + ")").orElseThrow();
		assertThat(ddl.label()).isEqualTo("Straße");
		assertThat(ddl.properties()).containsExactly("größe", "p$" + chars);
	}

	@Test
	void unicodeSpacesAndQuotedNames() {
		MemgraphDdl ddl = MemgraphDdl.parse("CREATE\u3000INDEX ON :`we ird`(`p q`, `a``b`)").orElseThrow();
		assertThat(ddl.label()).isEqualTo("we ird");
		assertThat(ddl.properties()).containsExactly("p q", "a`b");
	}

	// Memgraph's lexer ends a line comment at CR as well as at LF.
	@Test
	void loneCarriageReturnEndsALineComment() {
		assertThat(MemgraphDdl.parse("// c\rCREATE INDEX ON :L(p)")).isPresent();
	}

	@Test
	void longLiteralsAndCommentRunsDoNotOverflowTheStack() {
		String quoted = "CREATE (:L {p: \"" + "x".repeat(50000) + "\", `" + "y".repeat(50000) + "`: 1})";
		assertThat(MemgraphDdl.parse(quoted)).isEmpty();
		assertThat(MemgraphDdl.parse("CREATE VECTOR INDEX v ON :L(p) WITH CONFIG {'a': '" + "x".repeat(50000) + "'}"))
			.isPresent();
		assertThat(MemgraphDdl.parse("/* c */\n".repeat(30000) + "RETURN 1")).isEmpty();
		assertThat(MemgraphDdl.parse("// c\n".repeat(30000) + "CREATE INDEX ON :A(x)")).isPresent();
	}

	@ParameterizedTest
	@CsvSource(delimiter = '|', textBlock = """
			DROP INDEX ON :L(p)                                    | true
			/* c */ DROP TEXT INDEX t                              | true
			// c\\ndrop constraint on (n:L) assert n.u is unique   | true
			DROP TRIGGER t                                         | true
			/* DROP */ CREATE INDEX ON :L(p)                       | false
			CREATE INDEX ON :L(p)                                  | false
			MATCH (n) DETACH DELETE n                              | false
			""")
	void isDrop(String statement, boolean drop) {
		assertThat(MemgraphDdl.isDrop(statement.replace("\\n", "\n"))).isEqualTo(drop);
	}

	private static List<String> list(String properties) {
		String inner = properties.substring(1, properties.length() - 1);
		return inner.isEmpty() ? List.of() : List.of(inner.split(","));
	}

}
