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

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.neo4j.driver.Record;
import org.neo4j.driver.Session;

/**
 * Schema snapshots of a Memgraph database: the rows of {@code SHOW INDEX INFO} and
 * {@code SHOW CONSTRAINT INFO}.
 *
 * @author Memgraph Team
 */
final class MemgraphSchema {

	private MemgraphSchema() {
	}

	/**
	 * Takes a schema snapshot. Each SHOW query runs in auto-commit: Memgraph refuses them
	 * inside a transaction. {@code SHOW VECTOR INDEX INFO} runs only when a vector index
	 * exists: the index rows lack its name and configuration.
	 * @param session the session to run the SHOW queries in
	 * @return the schema objects in SHOW order, indexes first
	 */
	static Set<SchemaObject> snapshot(Session session) {
		List<Map<String, Object>> indexRows = session.run("SHOW INDEX INFO").list(Record::asMap);
		Map<String, Map<String, Object>> vectorRows = new HashMap<>();
		if (indexRows.stream().anyMatch(row -> String.valueOf(row.get("index type")).endsWith("_vector"))) {
			for (Map<String, Object> row : session.run("SHOW VECTOR INDEX INFO").list(Record::asMap)) {
				String label = String.valueOf(row.get("label"));
				vectorRows.put(SchemaObject.vectorKey(String.valueOf(row.get("index_type")),
						label.startsWith(":") ? label.substring(1) : label,
						SchemaObject.properties(row.get("property"))), row);
			}
		}
		Set<SchemaObject> objects = new LinkedHashSet<>();
		indexRows.forEach(row -> objects.add(SchemaObject.ofIndexRow(row, vectorRows)));
		objects.addAll(session.run("SHOW CONSTRAINT INFO").list(r -> SchemaObject.ofConstraintRow(r.asMap())));
		return objects;
	}

	/**
	 * Returns the objects in {@code after} that are not in {@code before}.
	 * @param after the later snapshot
	 * @param before the earlier snapshot
	 * @return the difference, in the order of {@code after}
	 */
	static List<SchemaObject> minus(Set<SchemaObject> after, Set<SchemaObject> before) {
		return after.stream().filter(o -> !before.contains(o)).toList();
	}

}
