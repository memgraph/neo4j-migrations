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
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.jspecify.annotations.Nullable;

/**
 * One row of Memgraph's {@code SHOW INDEX INFO} or {@code SHOW CONSTRAINT INFO}. The
 * identity is (kind, type, label, properties, data type, name); the row's count is data,
 * not schema. Only text and vector indexes have names.
 *
 * @param kind the kind of object
 * @param type the {@code index type} or {@code constraint type} column
 * @param label the label or edge type, or null
 * @param properties the properties, empty for a label or edge-type index
 * @param dataType the data type of a type constraint, or null
 * @param name the name of a text or vector index, or null
 * @param config the configuration of a vector index, or null: a vector index created
 * again with another configuration is another object
 * @author Memgraph Team
 */
record SchemaObject(Kind kind, String type, @Nullable String label, List<String> properties, @Nullable String dataType,
		@Nullable String name, @Nullable String config) {

	private static final Pattern PLAIN_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

	private static final Pattern TEXT_TYPE = Pattern.compile("(label|edge-type)_text \\(name: (.*)\\)");

	/**
	 * The kinds of index and constraint Memgraph lists.
	 */
	enum Kind {

		/**
		 * {@code CREATE INDEX ON :L}.
		 */
		LABEL,
		/**
		 * {@code CREATE INDEX ON :L(p, ...)}.
		 */
		LABEL_PROPERTY,
		/**
		 * {@code CREATE EDGE INDEX ON :T}.
		 */
		EDGE_TYPE,
		/**
		 * {@code CREATE EDGE INDEX ON :T(p)}.
		 */
		EDGE_TYPE_PROPERTY,
		/**
		 * {@code CREATE GLOBAL EDGE INDEX ON :(p)}.
		 */
		EDGE_PROPERTY,
		/**
		 * {@code CREATE GLOBAL INDEX ON :(p)}.
		 */
		GLOBAL_PROPERTY,
		/**
		 * {@code CREATE INDEX ON :L(p) WITH CONFIG {"order": "DESC"}}.
		 */
		DESC_PROPERTY,
		/**
		 * {@code CREATE POINT INDEX ON :L(p)}.
		 */
		POINT,
		/**
		 * {@code CREATE TEXT INDEX name ON :L}.
		 */
		TEXT,
		/**
		 * {@code CREATE TEXT EDGE INDEX name ON :T}.
		 */
		EDGE_TEXT,
		/**
		 * {@code CREATE VECTOR INDEX name ON :L(p) WITH CONFIG ...}.
		 */
		VECTOR,
		/**
		 * {@code CREATE VECTOR EDGE INDEX name ON :T(p) WITH CONFIG ...}.
		 */
		EDGE_VECTOR,
		/**
		 * {@code CREATE CONSTRAINT ON (n:L) ASSERT n.p IS UNIQUE}.
		 */
		UNIQUE,
		/**
		 * {@code CREATE CONSTRAINT ON (n:L) ASSERT EXISTS (n.p)}.
		 */
		EXISTS,
		/**
		 * {@code CREATE CONSTRAINT ON (n:L) ASSERT n.p IS TYPED INTEGER}.
		 */
		TYPED,
		/**
		 * A row this class does not know.
		 */
		UNKNOWN

	}

	static SchemaObject ofIndexRow(Map<String, Object> row) {
		return ofIndexRow(row, Map.of());
	}

	/**
	 * Reads a {@code SHOW INDEX INFO} row.
	 * @param row the row
	 * @param vectorRows the rows of {@code SHOW VECTOR INDEX INFO} by {@link #vectorKey}:
	 * the index row has no name and no configuration; Memgraph allows one vector index
	 * per label and property
	 * @return the object
	 */
	static SchemaObject ofIndexRow(Map<String, Object> row, Map<String, Map<String, Object>> vectorRows) {
		String type = String.valueOf(row.get("index type"));
		String label = string(row.get("label"));
		List<String> properties = properties(row.get("property"));
		Matcher text = TEXT_TYPE.matcher(type);
		if (text.matches()) {
			Kind kind = "label".equals(text.group(1)) ? Kind.TEXT : Kind.EDGE_TEXT;
			return new SchemaObject(kind, text.group(1) + "_text", label, properties, null, text.group(2), null);
		}
		Kind kind = switch (type) {
			case "label" -> Kind.LABEL;
			case "label+property" -> Kind.LABEL_PROPERTY;
			case "edge-type" -> Kind.EDGE_TYPE;
			case "edge-type+property" -> Kind.EDGE_TYPE_PROPERTY;
			case "edge-property" -> Kind.EDGE_PROPERTY;
			case "vertex-property" -> Kind.GLOBAL_PROPERTY;
			case "label+property (DESC)" -> Kind.DESC_PROPERTY;
			case "point" -> Kind.POINT;
			case "label+property_vector" -> Kind.VECTOR;
			case "edge-type+property_vector" -> Kind.EDGE_VECTOR;
			default -> Kind.UNKNOWN;
		};
		String name = null;
		String config = null;
		if (kind == Kind.VECTOR || kind == Kind.EDGE_VECTOR) {
			// The vector rows list the label with a leading colon.
			label = (label != null && label.startsWith(":")) ? label.substring(1) : label;
			Map<String, Object> vector = vectorRows.get(vectorKey(type, label, properties));
			if (vector != null) {
				name = string(vector.get("index_name"));
				// Not the capacity: Memgraph grows it with the data.
				config = "dimension %s, metric %s, scalar kind %s".formatted(vector.get("dimension"),
						vector.get("metric"), vector.get("scalar_kind"));
			}
		}
		return new SchemaObject(kind, type, label, properties, null, name, config);
	}

	static SchemaObject ofConstraintRow(Map<String, Object> row) {
		String type = String.valueOf(row.get("constraint type"));
		Object dataType = row.get("data_type");
		Kind kind = switch (type) {
			case "unique" -> Kind.UNIQUE;
			case "exists" -> Kind.EXISTS;
			case "data_type" -> Kind.TYPED;
			default -> Kind.UNKNOWN;
		};
		return new SchemaObject(kind, type, string(row.get("label")), properties(row.get("properties")),
				(dataType == null || dataType.toString().isEmpty()) ? null : typeName(dataType.toString()), null, null);
	}

	// SHOW CONSTRAINT INFO prints BOOL and LOCAL DATE TIME; IS TYPED takes BOOLEAN and
	// LOCALDATETIME.
	private static String typeName(String shown) {
		String name = shown.replace(" ", "");
		return "BOOL".equals(name) ? "BOOLEAN" : name;
	}

	/**
	 * The key that joins a {@code SHOW VECTOR INDEX INFO} row to its index row.
	 * @param type the index type
	 * @param label the label without its leading colon
	 * @param properties the properties
	 * @return the key
	 */
	static String vectorKey(String type, @Nullable String label, List<String> properties) {
		return type + "|" + label + "|" + String.join(",", properties);
	}

	private static @Nullable String string(@Nullable Object value) {
		return (value != null) ? value.toString() : null;
	}

	// Single properties come as a string, several as a list.
	static List<String> properties(@Nullable Object value) {
		if (value == null) {
			return List.of();
		}
		if (value instanceof Collection<?> values) {
			return values.stream().map(String::valueOf).toList();
		}
		return List.of(value.toString());
	}

	/**
	 * Returns the statement that drops this object.
	 * @return the DROP statement, or empty for an unknown kind and a vector index whose
	 * name is not known
	 */
	Optional<String> renderDrop() {
		return render("DROP");
	}

	/**
	 * Returns the statement that drops this object and nothing else from a schema:
	 * without an order, {@code DROP INDEX ON :L(p)} drops a descending twin too.
	 * @param schema the objects that exist
	 * @return the DROP statement, or empty
	 */
	Optional<String> renderDrop(Collection<SchemaObject> schema) {
		boolean twin = this.kind == Kind.LABEL_PROPERTY && schema.stream()
			.anyMatch(o -> o.kind == Kind.DESC_PROPERTY && Objects.equals(o.label, this.label)
					&& o.properties.equals(this.properties));
		return twin ? renderDrop().map(drop -> drop + " WITH CONFIG {\"order\": \"ASC\"}") : renderDrop();
	}

	/**
	 * Returns the statement that creates this object again. A vector index has none: its
	 * configuration cannot be read back as it was given.
	 * @return the CREATE statement, or empty
	 */
	Optional<String> renderCreate() {
		if (this.kind == Kind.VECTOR || this.kind == Kind.EDGE_VECTOR) {
			return Optional.empty();
		}
		return render("CREATE");
	}

	private Optional<String> render(String verb) {
		String target = target();
		String statement = switch (this.kind) {
			case LABEL, LABEL_PROPERTY -> verb + " INDEX ON " + target;
			case EDGE_TYPE, EDGE_TYPE_PROPERTY -> verb + " EDGE INDEX ON " + target;
			case EDGE_PROPERTY -> verb + " GLOBAL EDGE INDEX ON " + target;
			case GLOBAL_PROPERTY -> verb + " GLOBAL INDEX ON " + target;
			case DESC_PROPERTY -> verb + " INDEX ON " + target + " WITH CONFIG {\"order\": \"DESC\"}";
			case POINT -> verb + " POINT INDEX ON " + target;
			case TEXT -> "DROP".equals(verb) ? "DROP TEXT INDEX " + quoteName()
					: "CREATE TEXT INDEX " + quoteName() + " ON " + target;
			case EDGE_TEXT -> "DROP".equals(verb) ? "DROP TEXT INDEX " + quoteName()
					: "CREATE TEXT EDGE INDEX " + quoteName() + " ON " + target;
			case VECTOR, EDGE_VECTOR -> (this.name != null) ? "DROP VECTOR INDEX " + quoteName() : null;
			case UNIQUE -> verb + " CONSTRAINT ON " + node() + " ASSERT "
					+ this.properties.stream().map(p -> "n." + quotePath(p)).collect(Collectors.joining(", "))
					+ " IS UNIQUE";
			case EXISTS -> (this.properties.size() != 1) ? null : verb + " CONSTRAINT ON " + node()
					+ " ASSERT EXISTS (n." + quotePath(this.properties.get(0)) + ")";
			case TYPED -> (this.properties.size() != 1 || this.dataType == null) ? null : verb + " CONSTRAINT ON "
					+ node() + " ASSERT n." + quotePath(this.properties.get(0)) + " IS TYPED " + this.dataType;
			case UNKNOWN -> null;
		};
		boolean labelMissing = this.label == null && this.kind != Kind.EDGE_PROPERTY
				&& this.kind != Kind.GLOBAL_PROPERTY && this.kind != Kind.UNKNOWN;
		boolean nameMissing = (this.kind == Kind.TEXT || this.kind == Kind.EDGE_TEXT) && this.name == null;
		return (labelMissing || nameMissing) ? Optional.empty() : Optional.ofNullable(statement);
	}

	// ":L", ":L(p, q)" or, for a global edge index, ":(p)".
	private String target() {
		String label = (this.label != null) ? quote(this.label) : "";
		return ":" + label + (this.properties.isEmpty() ? ""
				: this.properties.stream().map(SchemaObject::quotePath).collect(Collectors.joining(", ", "(", ")")));
	}

	private String node() {
		return "(n:" + quote(Objects.requireNonNullElse(this.label, "")) + ")";
	}

	private String quoteName() {
		return quote(Objects.requireNonNullElse(this.name, ""));
	}

	/**
	 * Returns the object as error messages name it, for example {@code index :A(p)}.
	 * @return the description
	 */
	String describe() {
		String kind = switch (this.kind) {
			case LABEL -> "label index";
			case LABEL_PROPERTY -> "index";
			case EDGE_TYPE, EDGE_TYPE_PROPERTY -> "edge index";
			case EDGE_PROPERTY -> "global edge index";
			case GLOBAL_PROPERTY -> "global index";
			case DESC_PROPERTY -> "descending index";
			case POINT -> "point index";
			case TEXT -> "text index";
			case EDGE_TEXT -> "edge text index";
			case VECTOR -> "vector index";
			case EDGE_VECTOR -> "edge vector index";
			case UNIQUE -> "unique constraint";
			case EXISTS -> "existence constraint";
			case TYPED -> "type constraint";
			case UNKNOWN -> this.type + (isConstraint() ? " constraint" : " index");
		};
		StringBuilder sb = new StringBuilder(kind);
		if (this.name != null) {
			sb.append(' ').append(quote(this.name));
		}
		sb.append(' ').append(target());
		if (this.dataType != null) {
			sb.append(" IS TYPED ").append(this.dataType);
		}
		if (this.config != null) {
			sb.append(" (").append(this.config).append(')');
		}
		return sb.toString();
	}

	boolean isConstraint() {
		return this.kind == Kind.UNIQUE || this.kind == Kind.EXISTS || this.kind == Kind.TYPED
				|| (this.kind == Kind.UNKNOWN && this.dataType != null);
	}

	/**
	 * Whether this object is the one a CREATE or DROP statement names. The statement's
	 * keywords decide the kind; label, properties and, for a named kind, the name must
	 * match.
	 * @param target what the statement names
	 * @return true if the statement creates or drops this object
	 */
	boolean matches(MemgraphStatements.Target target) {
		Set<String> k = target.keywords();
		boolean edge = k.contains("EDGE");
		boolean special = edge || k.contains("POINT") || k.contains("TEXT") || k.contains("VECTOR");
		boolean kindMatches = switch (this.kind) {
			case LABEL, LABEL_PROPERTY, DESC_PROPERTY -> k.contains("INDEX") && !special && !k.contains("GLOBAL");
			case GLOBAL_PROPERTY -> k.contains("INDEX") && k.contains("GLOBAL") && !edge;
			case EDGE_TYPE, EDGE_TYPE_PROPERTY ->
				k.contains("INDEX") && edge && !k.contains("GLOBAL") && !k.contains("TEXT") && !k.contains("VECTOR");
			case EDGE_PROPERTY -> k.contains("INDEX") && edge && k.contains("GLOBAL");
			case POINT -> k.contains("POINT");
			case TEXT -> k.contains("TEXT") && !edge;
			// DROP TEXT INDEX name and DROP VECTOR INDEX name have no EDGE.
			case EDGE_TEXT -> k.contains("TEXT") && (edge || target.label() == null);
			case VECTOR -> k.contains("VECTOR") && !edge;
			case EDGE_VECTOR -> k.contains("VECTOR") && (edge || target.label() == null);
			case UNIQUE -> k.contains("CONSTRAINT") && k.contains("UNIQUE");
			case EXISTS -> k.contains("CONSTRAINT") && (k.contains("EXISTS") || k.contains("NULL"))
					&& !k.contains("UNIQUE") && !k.contains("TYPED");
			case TYPED -> k.contains("CONSTRAINT") && k.contains("TYPED");
			case UNKNOWN -> false;
		};
		if (!kindMatches) {
			return false;
		}
		boolean named = this.kind == Kind.TEXT || this.kind == Kind.EDGE_TEXT || this.kind == Kind.VECTOR
				|| this.kind == Kind.EDGE_VECTOR;
		if (named && target.name() != null && !target.name().equals(this.name)) {
			return false;
		}
		if (named && target.label() == null) {
			// DROP TEXT INDEX name, DROP VECTOR INDEX name.
			return target.name() != null;
		}
		return Objects.equals(this.label, target.label()) && this.properties.size() == target.properties().size()
				&& new HashSet<>(this.properties).equals(new HashSet<>(target.properties()));
	}

	private static String quote(String name) {
		return PLAIN_NAME.matcher(name).matches() ? name : "`" + name.replace("`", "``") + "`";
	}

	// A nested property path such as a.b quotes each part.
	private static String quotePath(String path) {
		return Arrays.stream(path.split("\\.", -1)).map(SchemaObject::quote).collect(Collectors.joining("."));
	}

}
