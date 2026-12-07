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
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.neo4j.driver.Record;
import org.neo4j.driver.Result;
import org.neo4j.driver.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MemgraphSchemaTests {

	// Rows as Memgraph master returns them (SHOW INDEX INFO, SHOW CONSTRAINT INFO).
	static Map<String, Object> indexRow(String type, String label, List<String> property) {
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

	@Test
	void labelIndexIsALeftover() {
		SchemaObject o = SchemaObject.ofIndexRow(indexRow("label", "L x", null));
		assertThat(o.renderDrop()).isEmpty();
		assertThat(o.describe()).isEqualTo("label index :`L x`");
	}

	@Test
	void typeConstraintIsALeftover() {
		SchemaObject o = SchemaObject.ofConstraintRow(constraintRow("data_type", "A", "t", "INTEGER"));
		assertThat(o.renderDrop()).isEmpty();
		assertThat(o.describe()).isEqualTo("data_type constraint :A(t) INTEGER");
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
		assertThat(MemgraphSchema.minus(new LinkedHashSet<>(List.of(c, a, b)), Set.of(a))).containsExactly(c,
				b);
	}

	/**
	 * A session double that answers the two SHOW queries in auto-commit and fails the test
	 * on any transaction: Memgraph refuses SHOW INDEX INFO and SHOW CONSTRAINT INFO there.
	 */
	@SuppressWarnings("unchecked")
	static Session sessionWithSchema(List<String> queries, List<Map<String, Object>> indexes,
			List<Map<String, Object>> constraints) {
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
					default -> throw new AssertionError("unexpected query " + query);
				};
				Result result = mock(Result.class);
				when(result.list(ArgumentMatchers.<Function<Record, Object>>any()))
					.thenAnswer(i -> rows.stream().map(row -> {
						Record record = mock(Record.class);
						when(record.asMap()).thenReturn(row);
						return ((Function<Record, Object>) i.getArgument(0)).apply(record);
					}).toList());
				return result;
			}
			throw new AssertionError("schema snapshot used " + method + ": SHOW must run in auto-commit");
		});
	}

}
