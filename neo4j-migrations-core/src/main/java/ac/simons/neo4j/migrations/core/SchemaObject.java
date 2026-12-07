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

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.jspecify.annotations.Nullable;

/**
 * One row of Memgraph's {@code SHOW INDEX INFO} or {@code SHOW CONSTRAINT INFO}. The
 * identity is (source, type, label, properties, data type): Memgraph keeps no names, and
 * the row's count is data, not schema.
 *
 * @param source the SHOW query the row came from
 * @param type the {@code index type} or {@code constraint type} column
 * @param label the label, or null
 * @param properties the properties, empty for a label index
 * @param dataType the data type of a type constraint, or null
 */
record SchemaObject(Source source, String type, @Nullable String label, List<String> properties,
		@Nullable String dataType) {

	private static final Pattern PLAIN_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

	/**
	 * The SHOW query a row came from.
	 */
	enum Source {

		/**
		 * {@code SHOW INDEX INFO}.
		 */
		INDEX,
		/**
		 * {@code SHOW CONSTRAINT INFO}.
		 */
		CONSTRAINT

	}

	static SchemaObject ofIndexRow(Map<String, Object> row) {
		return new SchemaObject(Source.INDEX, String.valueOf(row.get("index type")), string(row.get("label")),
				properties(row.get("property")), null);
	}

	static SchemaObject ofConstraintRow(Map<String, Object> row) {
		Object dataType = row.get("data_type");
		return new SchemaObject(Source.CONSTRAINT, String.valueOf(row.get("constraint type")),
				string(row.get("label")), properties(row.get("properties")),
				dataType == null || dataType.toString().isEmpty() ? null : dataType.toString());
	}

	private static @Nullable String string(@Nullable Object value) {
		return (value != null) ? value.toString() : null;
	}

	// An existence constraint lists its one property as a string, other rows as a list.
	private static List<String> properties(@Nullable Object value) {
		if (value == null) {
			return List.of();
		}
		if (value instanceof Collection<?> values) {
			return values.stream().map(String::valueOf).toList();
		}
		return List.of(value.toString());
	}

	/**
	 * Returns the statement that drops this object, for the kinds the revert handles:
	 * label-property index, unique constraint, existence constraint.
	 * @return the DROP statement, or empty for any other kind (a leftover)
	 */
	Optional<String> renderDrop() {
		if (this.label == null || this.properties.isEmpty()) {
			return Optional.empty();
		}
		String label = quote(this.label);
		if (this.source == Source.INDEX && "label+property".equals(this.type)) {
			return Optional.of("DROP INDEX ON :%s(%s)".formatted(label,
					this.properties.stream().map(SchemaObject::quote).collect(Collectors.joining(", "))));
		}
		if (this.source == Source.CONSTRAINT && "unique".equals(this.type)) {
			return Optional.of("DROP CONSTRAINT ON (n:%s) ASSERT %s IS UNIQUE".formatted(label,
					this.properties.stream().map(p -> "n." + quote(p)).collect(Collectors.joining(", "))));
		}
		if (this.source == Source.CONSTRAINT && "exists".equals(this.type) && this.properties.size() == 1) {
			return Optional.of("DROP CONSTRAINT ON (n:%s) ASSERT EXISTS (n.%s)".formatted(label,
					quote(this.properties.get(0))));
		}
		return Optional.empty();
	}

	/**
	 * Returns the object as error messages name it, for example {@code index :A(p)}.
	 * @return the description
	 */
	String describe() {
		String kind;
		if (this.source == Source.INDEX && "label+property".equals(this.type)) {
			kind = "index";
		}
		else if (this.source == Source.CONSTRAINT && "unique".equals(this.type)) {
			kind = "unique constraint";
		}
		else if (this.source == Source.CONSTRAINT && "exists".equals(this.type)) {
			kind = "existence constraint";
		}
		else {
			kind = this.type + (this.source == Source.INDEX ? " index" : " constraint");
		}
		StringBuilder sb = new StringBuilder(kind);
		if (this.label != null) {
			sb.append(" :").append(quote(this.label));
		}
		if (!this.properties.isEmpty()) {
			sb.append(this.properties.stream().map(SchemaObject::quote).collect(Collectors.joining(", ", "(", ")")));
		}
		if (this.dataType != null) {
			sb.append(' ').append(this.dataType);
		}
		return sb.toString();
	}

	private static String quote(String name) {
		return PLAIN_NAME.matcher(name).matches() ? name : "`" + name.replace("`", "``") + "`";
	}

}
