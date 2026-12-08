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

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

import org.neo4j.driver.Record;
import org.neo4j.driver.Session;

/**
 * Schema snapshots of a Memgraph database: the rows of {@code SHOW INDEX INFO} and
 * {@code SHOW CONSTRAINT INFO}.
 */
final class MemgraphSchema {

	private MemgraphSchema() {
	}

	/**
	 * Takes a schema snapshot. Each SHOW query runs in auto-commit: Memgraph refuses them
	 * inside a transaction.
	 * @param session the session to run the SHOW queries in
	 * @return the schema objects in SHOW order, indexes first
	 */
	static Set<SchemaObject> snapshot(Session session) {
		Set<SchemaObject> objects = new LinkedHashSet<>();
		Function<Record, SchemaObject> index = r -> SchemaObject.ofIndexRow(r.asMap());
		Function<Record, SchemaObject> constraint = r -> SchemaObject.ofConstraintRow(r.asMap());
		objects.addAll(session.run("SHOW INDEX INFO").list(index));
		objects.addAll(session.run("SHOW CONSTRAINT INFO").list(constraint));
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
