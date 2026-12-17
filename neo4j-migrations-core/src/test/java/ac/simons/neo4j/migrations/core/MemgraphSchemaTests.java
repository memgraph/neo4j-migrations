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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.neo4j.driver.Record;
import org.neo4j.driver.Result;
import org.neo4j.driver.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

class MemgraphSchemaTests {

	// Rows as Memgraph master returns them (SHOW INDEX INFO, SHOW CONSTRAINT INFO).
	static Map<String, Object> indexRow(String type, String label, Object property) {
		Map<String, Object> row = new HashMap<>();
		row.put("index type", type);
		row.put("label", label);
		row.put("property", property);
		row.put("count", 0L);
		return row;
	}

	static Map<String, Object> constraintRow(String type, String label, Object properties, String dataType) {
		return Map.of("constraint type", type, "label", label, "properties", properties, "data_type", dataType);
	}

	@Test
	void rendersSingleIndex() {
		SchemaObject o = SchemaObject.ofIndexRow(indexRow("label+property", "A", List.of("p")));
		assertThat(o.renderDrop()).hasValue("DROP INDEX ON :A(p)");
		assertThat(o.describe()).isEqualTo("index :A(p)");
	}

	@Test
	void rendersCompositeIndexWithQuotedProperty() {
		SchemaObject o = SchemaObject.ofIndexRow(indexRow("label+property", "A", List.of("p", "q r")));
		assertThat(o.renderDrop()).hasValue("DROP INDEX ON :A(p, `q r`)");
		assertThat(o.describe()).isEqualTo("index :A(p, `q r`)");
	}

	@Test
	void rendersSingleUnique() {
		SchemaObject o = SchemaObject.ofConstraintRow(constraintRow("unique", "A", List.of("u"), ""));
		assertThat(o.renderDrop()).hasValue("DROP CONSTRAINT ON (n:A) ASSERT n.u IS UNIQUE");
		assertThat(o.describe()).isEqualTo("unique constraint :A(u)");
	}

	@Test
	void rendersCompositeUnique() {
		SchemaObject o = SchemaObject.ofConstraintRow(constraintRow("unique", "A", List.of("u", "v"), ""));
		assertThat(o.renderDrop()).hasValue("DROP CONSTRAINT ON (n:A) ASSERT n.u, n.v IS UNIQUE");
		assertThat(o.describe()).isEqualTo("unique constraint :A(u, v)");
	}

	@Test
	void rendersExistenceWhosePropertyIsAString() {
		SchemaObject o = SchemaObject.ofConstraintRow(constraintRow("exists", "A", "e", ""));
		assertThat(o.renderDrop()).hasValue("DROP CONSTRAINT ON (n:A) ASSERT EXISTS (n.e)");
		assertThat(o.describe()).isEqualTo("existence constraint :A(e)");
	}

	@Test
	void quotesLabelsAndBackticks() {
		SchemaObject o = SchemaObject.ofConstraintRow(constraintRow("unique", "L x", List.of("a`b"), ""));
		assertThat(o.renderDrop()).hasValue("DROP CONSTRAINT ON (n:`L x`) ASSERT n.`a``b` IS UNIQUE");
	}

	// Rows as Memgraph 3.15 lists them; each kind drops and, except vector indexes, is
	// created again with the statement Memgraph accepts for it.
	@ParameterizedTest
	@CsvSource(delimiter = '|',
			textBlock = """
					label                       | L x | -       | DROP INDEX ON :`L x`               | CREATE INDEX ON :`L x`                    | label index :`L x`
					label+property              | E   | x.y     | DROP INDEX ON :E(x.y)              | CREATE INDEX ON :E(x.y)                   | index :E(x.y)
					edge-type                   | T   | -       | DROP EDGE INDEX ON :T              | CREATE EDGE INDEX ON :T                   | edge index :T
					edge-type+property          | T   | p       | DROP EDGE INDEX ON :T(p)           | CREATE EDGE INDEX ON :T(p)                | edge index :T(p)
					edge-property               | -   | gp      | DROP GLOBAL EDGE INDEX ON :(gp)    | CREATE GLOBAL EDGE INDEX ON :(gp)         | global edge index :(gp)
					point                       | P   | loc     | DROP POINT INDEX ON :P(loc)        | CREATE POINT INDEX ON :P(loc)             | point index :P(loc)
					label_text (name: txt)      | D   | []      | DROP TEXT INDEX txt                | CREATE TEXT INDEX txt ON :D               | text index txt :D
					label_text (name: t2)       | D   | [a,b]   | DROP TEXT INDEX t2                 | CREATE TEXT INDEX t2 ON :D(a, b)          | text index t2 :D(a, b)
					edge-type_text (name: te)   | R   | [a]     | DROP TEXT INDEX te                 | CREATE TEXT EDGE INDEX te ON :R(a)        | edge text index te :R(a)
					vertex-property             | -   | gp      | DROP GLOBAL INDEX ON :(gp)         | CREATE GLOBAL INDEX ON :(gp)              | global index :(gp)
					label+property (DESC)       | L   | [a,b]   | DROP INDEX ON :L(a, b) WITH CONFIG {"order": "DESC"} | CREATE INDEX ON :L(a, b) WITH CONFIG {"order": "DESC"} | descending index :L(a, b)
					""")
	void rendersEveryIndexKind(String type, String label, String property, String drop, String create,
			String description) {
		Object properties = switch (property) {
			case "-" -> null;
			case "[]" -> List.of();
			default ->
				property.startsWith("[") ? List.of(property.substring(1, property.length() - 1).split(",")) : property;
		};
		SchemaObject o = SchemaObject.ofIndexRow(indexRow(type, "-".equals(label) ? null : label, properties));
		assertThat(o.renderDrop()).hasValue(drop);
		assertThat(o.renderCreate()).hasValue(create);
		assertThat(o.describe()).isEqualTo(description);
	}

	// Without an order, DROP INDEX ON :L(p) drops both orders.
	@Test
	void ascendingIndexWithADescendingTwinDropsOnlyItself() {
		SchemaObject asc = SchemaObject.ofIndexRow(indexRow("label+property", "L", List.of("p")));
		SchemaObject desc = SchemaObject.ofIndexRow(indexRow("label+property (DESC)", "L", List.of("p")));
		SchemaObject other = SchemaObject.ofIndexRow(indexRow("label+property (DESC)", "L", List.of("q")));
		assertThat(asc.renderDrop(Set.of(asc, other))).hasValue("DROP INDEX ON :L(p)");
		assertThat(asc.renderDrop(Set.of(asc, desc))).hasValue("DROP INDEX ON :L(p) WITH CONFIG {\"order\": \"ASC\"}");
	}

	@Test
	void vectorIndexDropsByNameAndIsNotCreatedAgain() {
		Map<String, Object> row = indexRow("label+property_vector", ":E", "emb");
		SchemaObject o = SchemaObject.ofIndexRow(row,
				Map.of(SchemaObject.vectorKey("label+property_vector", "E", List.of("emb")), vectorInfo("vec", 2)));
		assertThat(o.renderDrop()).hasValue("DROP VECTOR INDEX vec");
		assertThat(o.renderCreate()).isEmpty();
		assertThat(o.describe()).isEqualTo("vector index vec :E(emb) (dimension 2, metric l2sq, scalar kind f32)");
		assertThat(SchemaObject.ofIndexRow(row).renderDrop()).as("name unknown").isEmpty();
	}

	@Test
	void vectorIndexWithAnotherConfigurationIsAnotherObject() {
		Map<String, Object> row = indexRow("label+property_vector", ":E", "emb");
		String key = SchemaObject.vectorKey("label+property_vector", "E", List.of("emb"));
		assertThat(SchemaObject.ofIndexRow(row, Map.of(key, vectorInfo("vec", 2))))
			.isNotEqualTo(SchemaObject.ofIndexRow(row, Map.of(key, vectorInfo("vec", 3))));
	}

	static Map<String, Object> vectorInfo(String name, int dimension) {
		return Map.of("index_name", name, "label", ":E", "property", "emb", "index_type", "label+property_vector",
				"dimension", dimension, "metric", "l2sq", "capacity", 64, "scalar_kind", "f32");
	}

	@Test
	void typeConstraintDropsAndIsCreatedAgain() {
		SchemaObject o = SchemaObject.ofConstraintRow(constraintRow("data_type", "A", "t", "INTEGER"));
		assertThat(o.renderDrop()).hasValue("DROP CONSTRAINT ON (n:A) ASSERT n.t IS TYPED INTEGER");
		assertThat(o.renderCreate()).hasValue("CREATE CONSTRAINT ON (n:A) ASSERT n.t IS TYPED INTEGER");
		assertThat(o.describe()).isEqualTo("type constraint :A(t) IS TYPED INTEGER");
	}

	// SHOW CONSTRAINT INFO prints BOOL and LOCAL DATE TIME, IS TYPED takes BOOLEAN and
	// LOCALDATETIME.
	@ParameterizedTest
	@CsvSource(delimiter = '|', textBlock = """
			BOOL            | BOOLEAN
			LOCAL TIME      | LOCALTIME
			LOCAL DATE TIME | LOCALDATETIME
			ZONED DATE TIME | ZONEDDATETIME
			DURATION        | DURATION
			""")
	void typeConstraintUsesTheTypeNameOfIsTyped(String shown, String typed) {
		SchemaObject o = SchemaObject.ofConstraintRow(constraintRow("data_type", "A", "t", shown));
		assertThat(o.renderDrop()).hasValue("DROP CONSTRAINT ON (n:A) ASSERT n.t IS TYPED " + typed);
		assertThat(o.renderCreate()).hasValue("CREATE CONSTRAINT ON (n:A) ASSERT n.t IS TYPED " + typed);
	}

	@Test
	void vectorCapacityIsNotPartOfTheIdentity() {
		Map<String, Object> row = indexRow("label+property_vector", ":E", "emb");
		String key = SchemaObject.vectorKey("label+property_vector", "E", List.of("emb"));
		Map<String, Object> grown = new HashMap<>(vectorInfo("vec", 2));
		grown.put("capacity", 256);
		assertThat(SchemaObject.ofIndexRow(row, Map.of(key, grown)))
			.isEqualTo(SchemaObject.ofIndexRow(row, Map.of(key, vectorInfo("vec", 2))));
	}

	@Test
	void unknownKindHasNoStatement() {
		SchemaObject o = SchemaObject.ofIndexRow(indexRow("label+property_hnsw", "A", "p"));
		assertThat(o.renderDrop()).isEmpty();
		assertThat(o.renderCreate()).isEmpty();
		assertThat(o.describe()).isEqualTo("label+property_hnsw index :A(p)");
	}

	// The object a statement names: kind, label, properties and name must match.
	@ParameterizedTest
	@CsvSource(delimiter = '|',
			textBlock = """
					CREATE INDEX ON :C(a, b)                                        | label+property     | C   | [a,b] | true
					CREATE INDEX ON :C(a, b)                                        | label              | C   | -     | false
					CREATE INDEX ON :C(a, b)                                        | label+property     | C   | [b,a] | false
					CREATE INDEX ON :C(a, b)                                        | label+property     | O5  | o     | false
					CREATE INDEX ON :C(a, b)                                        | label+property     | C   | a     | false
					CREATE INDEX FOR (n:D) ON (n.p)                                 | label+property     | D   | p     | true
					CREATE INDEX d_p IF NOT EXISTS FOR (n:D) ON (n.p)               | label+property     | D   | p     | true
					// a comment\\nCREATE INDEX ON :`we ird`(`p q`)                 | label+property     | we ird | p q | true
					CREATE INDEX ON :E(x.y)                                         | label+property     | E   | x.y   | true
					CREATE INDEX ON :L                                              | label              | L   | -     | true
					DROP INDEX ON :L                                                | label              | L   | -     | true
					CREATE EDGE INDEX ON :T(p)                                      | edge-type+property | T   | p     | true
					CREATE EDGE INDEX ON :T(p)                                      | edge-type          | T   | -     | false
					CREATE EDGE INDEX ON :T(p)                                      | label+property     | T   | p     | false
					CREATE GLOBAL EDGE INDEX ON :(gp)                               | edge-property      | -   | gp    | true
					CREATE GLOBAL EDGE INDEX ON :(gp)                               | edge-type+property | -   | gp    | false
					CREATE POINT INDEX ON :P(loc)                                   | point              | P   | loc   | true
					CREATE POINT INDEX ON :P(loc)                                   | label+property     | P   | loc   | false
					CREATE TEXT INDEX txt ON :D                                     | label_text (name: txt) | D | [] | true
					CREATE TEXT INDEX txt ON :D                                     | label_text (name: txt) | Other | [] | false
					CREATE TEXT INDEX txt ON :D                                     | label_text (name: t2) | D | [] | false
					DROP TEXT INDEX txt                                             | label_text (name: txt) | Other | [] | true
					CREATE TEXT EDGE INDEX te ON :R                                 | edge-type_text (name: te) | R | [] | true
					CREATE TEXT EDGE INDEX te ON :R                                 | label_text (name: te) | R | [] | false
					DROP TEXT INDEX te                                              | edge-type_text (name: te) | R | [] | true
					CREATE INDEX ON :Doc(text)                                      | label+property     | Doc | text  | true
					CREATE INDEX ON :Doc(point, edge, unique)                       | label+property     | Doc | [point,edge,unique] | true
					CREATE TEXT INDEX edge ON :Doc                                  | label_text (name: edge) | Doc | [] | true
					CREATE INDEX ON :D(p) // vector :Other(q) n.zzz                 | label+property     | D   | p     | true
					CREATE INDEX ON /* :Other(q) */ :D(p)                           | label+property     | D   | p     | true
					DROP TEXT INDEX t1 // done                                      | label_text (name: t1) | D | [] | true
					DROP TEXT INDEX t1 // done                                      | label_text (name: t2) | D | [] | false
					""")
	void matchesTheIndexTheStatementNames(String statement, String type, String label, String property,
			boolean matches) {
		Object properties = switch (property) {
			case "-" -> null;
			case "[]" -> List.of();
			default ->
				property.startsWith("[") ? List.of(property.substring(1, property.length() - 1).split(",")) : property;
		};
		SchemaObject o = SchemaObject.ofIndexRow(indexRow(type, "-".equals(label) ? null : label, properties));
		assertThat(MemgraphDdl.parse(statement.replace("\\n", "\n")))
			.hasValueSatisfying(t -> assertThat(t.matches(o)).isEqualTo(matches));
	}

	@ParameterizedTest
	@CsvSource(delimiter = '|', textBlock = """
			CREATE CONSTRAINT FOR (n:K) REQUIRE n.b IS NOT NULL             | exists    | K | b     | true
			CREATE CONSTRAINT FOR (n:K) REQUIRE n.b IS NOT NULL             | unique    | K | b     | false
			CREATE CONSTRAINT IF NOT EXISTS FOR (n:K) REQUIRE n.a IS UNIQUE | unique    | K | a     | true
			CREATE CONSTRAINT IF NOT EXISTS FOR (n:K) REQUIRE n.a IS UNIQUE | exists    | K | a     | false
			CREATE CONSTRAINT ON (n:K) ASSERT n.a, n.b IS UNIQUE            | unique    | K | [a,b] | true
			CREATE CONSTRAINT ON (n:K) ASSERT n.a, n.b IS UNIQUE            | unique    | K | [a]   | false
			CREATE CONSTRAINT ON (n:K) ASSERT n.a, n.b IS UNIQUE            | unique    | K | [b,a] | true
			CREATE CONSTRAINT ON (n:K) ASSERT EXISTS (n.c)                  | exists    | K | c     | true
			CREATE CONSTRAINT ON (n:K) ASSERT n.d IS TYPED INTEGER          | data_type | K | d     | true
			CREATE CONSTRAINT ON (n:K) ASSERT n.d IS TYPED INTEGER          | exists    | K | d     | false
			CREATE CONSTRAINT FOR (n:K) REQUIRE n.d IS :: INTEGER           | data_type | K | d     | true
			CREATE CONSTRAINT FOR (n:K) REQUIRE n.d IS :: INTEGER           | exists    | K | d     | false
			CREATE CONSTRAINT ON (n:K) ASSERT n.n.x IS UNIQUE               | unique    | K | n.x   | true
			CREATE CONSTRAINT ON (n:K) ASSERT n.text IS UNIQUE              | unique    | K | text  | true
			""")
	void matchesTheConstraintTheStatementNames(String statement, String type, String label, String property,
			boolean matches) {
		Object properties = property.startsWith("[") ? List.of(property.substring(1, property.length() - 1).split(","))
				: property;
		SchemaObject o = SchemaObject
			.ofConstraintRow(constraintRow(type, label, properties, "data_type".equals(type) ? "INTEGER" : ""));
		assertThat(MemgraphDdl.parse(statement)).hasValueSatisfying(t -> assertThat(t.matches(o)).isEqualTo(matches));
	}

	@Test
	void vectorIndexMatchesByName() {
		Map<String, Map<String, Object>> names = Map
			.of(SchemaObject.vectorKey("label+property_vector", "E", List.of("emb")), vectorInfo("vec", 2));
		SchemaObject o = SchemaObject.ofIndexRow(indexRow("label+property_vector", ":E", "emb"), names);
		assertThat(
				MemgraphDdl.parse("CREATE VECTOR INDEX vec ON :E(emb) WITH CONFIG {\"dimension\": 2, \"capacity\": 10}")
					.orElseThrow()
					.matches(o))
			.isTrue();
		assertThat(MemgraphDdl.parse("DROP VECTOR INDEX vec").orElseThrow().matches(o)).isTrue();
		assertThat(MemgraphDdl.parse("DROP VECTOR INDEX other").orElseThrow().matches(o)).isFalse();
	}

	@Test
	void snapshotReadsVectorNamesOnlyWhenAVectorIndexExists() {
		List<String> queries = new ArrayList<>();
		Session session = sessionWithSchema(queries, List.of(indexRow("label+property_vector", ":E", "emb")), List.of(),
				List.of(vectorInfo("vec", 2)));

		Set<SchemaObject> snapshot = MemgraphSchema.snapshot(session);

		assertThat(queries).containsExactly("SHOW INDEX INFO", "SHOW VECTOR INDEX INFO", "SHOW CONSTRAINT INFO");
		assertThat(snapshot).extracting(SchemaObject::describe)
			.containsExactly("vector index vec :E(emb) (dimension 2, metric l2sq, scalar kind f32)");
	}

	@Test
	void identityIgnoresCount() {
		Map<String, Object> other = indexRow("label+property", "A", List.of("p"));
		other.put("count", 42L);
		assertThat(SchemaObject.ofIndexRow(other))
			.isEqualTo(SchemaObject.ofIndexRow(indexRow("label+property", "A", List.of("p"))));
		assertThat(SchemaObject.ofIndexRow(other))
			.isNotEqualTo(SchemaObject.ofIndexRow(indexRow("label+property", "A", List.of("p", "q"))));
	}

	@Test
	void snapshotRunsInAutoCommitOnly() {
		List<String> queries = new ArrayList<>();
		Session session = sessionWithSchema(queries, List.of(indexRow("label+property", "A", List.of("p"))),
				List.of(constraintRow("exists", "A", "e", "")));

		Set<SchemaObject> snapshot = MemgraphSchema.snapshot(session);

		assertThat(queries).containsExactly("SHOW INDEX INFO", "SHOW CONSTRAINT INFO");
		assertThat(snapshot).extracting(SchemaObject::describe)
			.containsExactly("index :A(p)", "existence constraint :A(e)");
	}

	@Test
	void minusKeepsTheLaterOrder() {
		SchemaObject a = SchemaObject.ofIndexRow(indexRow("label+property", "A", List.of("p")));
		SchemaObject b = SchemaObject.ofIndexRow(indexRow("label+property", "B", List.of("p")));
		SchemaObject c = SchemaObject.ofIndexRow(indexRow("label+property", "C", List.of("p")));
		assertThat(MemgraphSchema.minus(new LinkedHashSet<>(List.of(c, a, b)), Set.of(a))).containsExactly(c, b);
	}

	/**
	 * A session double that answers the two SHOW queries in auto-commit and fails the
	 * test on any transaction: Memgraph refuses SHOW INDEX INFO and SHOW CONSTRAINT INFO
	 * there.
	 */
	@SuppressWarnings("unchecked")
	static Session sessionWithSchema(List<String> queries, List<Map<String, Object>> indexes,
			List<Map<String, Object>> constraints) {
		return sessionWithSchema(queries, indexes, constraints, List.of());
	}

	@SuppressWarnings("unchecked")
	static Session sessionWithSchema(List<String> queries, List<Map<String, Object>> indexes,
			List<Map<String, Object>> constraints, List<Map<String, Object>> vectorIndexes) {
		return mock(Session.class, invocation -> {
			if (invocation.getMethod().getDeclaringClass() == Object.class) {
				return Mockito.RETURNS_DEFAULTS.answer(invocation);
			}
			String method = invocation.getMethod().getName();
			if (method.equals("run") && invocation.getArguments().length == 1
					&& invocation.getArgument(0) instanceof String query) {
				queries.add(query);
				List<Map<String, Object>> rows = switch (query) {
					case "SHOW INDEX INFO" -> indexes;
					case "SHOW CONSTRAINT INFO" -> constraints;
					case "SHOW VECTOR INDEX INFO" -> vectorIndexes;
					default -> throw new AssertionError("unexpected query " + query);
				};
				Result result = mock(Result.class);
				given(result.list(ArgumentMatchers.<Function<Record, Object>>any()))
					.willAnswer(i -> rows.stream().map(row -> {
						Record record = mock(Record.class);
						given(record.asMap()).willReturn(row);
						return ((Function<Record, Object>) i.getArgument(0)).apply(record);
					}).toList());
				return result;
			}
			throw new AssertionError("schema snapshot used " + method + ": SHOW must run in auto-commit");
		});
	}

}
