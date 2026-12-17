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
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import ac.simons.neo4j.migrations.core.SchemaObject.Kind;
import org.jspecify.annotations.Nullable;

/**
 * An index or constraint statement Memgraph accepts, matched against one pattern per form
 * of Memgraph's grammar. A statement no pattern matches is no known schema statement;
 * Memgraph's refusal of it in a transaction catches the rest.
 *
 * @param drop whether the statement drops
 * @param kinds the kinds of the objects it creates or drops
 * @param label the label or edge type, or null
 * @param properties the properties; nested paths joined with dots
 * @param name the name of a text or vector index, or null
 * @param all whether it is {@code DROP ALL INDEXES} or {@code DROP ALL CONSTRAINTS}
 * @param neo4jForm whether it is a Neo4j 5 form ({@code FOR ... ON} or
 * {@code FOR ... REQUIRE})
 * @param ifNotExists whether a Neo4j 5 form has {@code IF NOT EXISTS}
 * @author Memgraph Team
 */
record MemgraphDdl(boolean drop, Set<Kind> kinds, @Nullable String label, List<String> properties,
		@Nullable String name, boolean all, boolean neo4jForm, boolean ifNotExists) {

	private static final String ID = "(?:`(?:[^`]|``)++`|[^\\s`'\"():\\[\\],.;{}|&=<>\\-+*/%^!?]++)";

	private static final String PATH = ID + "(?:\\." + ID + ")*+";

	private static final String LIST = PATH + "(?:," + PATH + ")*+";

	private static final Pattern PATH_PATTERN = Pattern.compile(PATH);

	private static final Pattern ID_PATTERN = Pattern.compile(ID);

	private static final Pattern STRING = Pattern.compile("'((?:[^'\\\\]|\\\\.)*+)'|\"((?:[^\"\\\\]|\\\\.)*+)\"");

	private static final Set<Kind> INDEX_KINDS = EnumSet.of(Kind.LABEL, Kind.LABEL_PROPERTY, Kind.DESC_PROPERTY,
			Kind.GLOBAL_PROPERTY, Kind.EDGE_TYPE, Kind.EDGE_TYPE_PROPERTY, Kind.EDGE_PROPERTY, Kind.POINT, Kind.TEXT,
			Kind.EDGE_TEXT, Kind.VECTOR, Kind.EDGE_VECTOR);

	private static final Set<Kind> CONSTRAINT_KINDS = EnumSet.of(Kind.UNIQUE, Kind.EXISTS, Kind.TYPED);

	private static final Set<Kind> NAMED_KINDS = EnumSet.of(Kind.TEXT, Kind.EDGE_TEXT, Kind.VECTOR, Kind.EDGE_VECTOR);

	/**
	 * The forms, written in the canonical spelling of {@link #canonical}. Group 1 is
	 * {@code CREATE} or {@code DROP} where a form has both.
	 */
	private static final List<Form> FORMS = List.of(
			// CREATE|DROP INDEX ON :L[(p, ...)] [WITH CONFIG {"order": ...}]
			form("(CREATE|DROP) INDEX ON:(" + ID + ")(?:\\((" + LIST + ")\\))?(?: ?WITH CONFIG(\\{.*\\}))?",
					m -> ddl(m, labelIndexKinds(m), 2, 3, -1)),
			form("(CREATE|DROP) GLOBAL INDEX ON:\\((" + ID + ")\\)",
					m -> ddl(m, EnumSet.of(Kind.GLOBAL_PROPERTY), -1, 2, -1)),
			form("(CREATE|DROP) EDGE INDEX ON:(" + ID + ")(?:\\((" + LIST + ")\\))?",
					m -> ddl(m, EnumSet.of((m.group(3) != null) ? Kind.EDGE_TYPE_PROPERTY : Kind.EDGE_TYPE), 2, 3, -1)),
			form("(CREATE|DROP) GLOBAL EDGE INDEX ON:\\((" + ID + ")\\)",
					m -> ddl(m, EnumSet.of(Kind.EDGE_PROPERTY), -1, 2, -1)),
			form("(CREATE|DROP) POINT INDEX ON:(" + ID + ")\\((" + ID + ")\\)",
					m -> ddl(m, EnumSet.of(Kind.POINT), 2, 3, -1)),
			form("(CREATE) TEXT( EDGE)? INDEX (" + ID + ") ON:(" + ID + ")((?:\\(" + LIST + "\\))*+)",
					m -> ddl(m, EnumSet.of((m.group(2) != null) ? Kind.EDGE_TEXT : Kind.TEXT), 4, 5, 3)),
			form("(DROP) TEXT INDEX (" + ID + ")", m -> ddl(m, EnumSet.of(Kind.TEXT, Kind.EDGE_TEXT), -1, -1, 2)),
			// One label, several labels (no label read) or none.
			form("(CREATE) VECTOR( EDGE)? INDEX (" + ID + ") ON(?::(" + ID + ")|:" + ID + "(?:[|&]:?" + ID + ")++)?\\(("
					+ ID + ")\\) ?WITH CONFIG.++",
					m -> ddl(m, EnumSet.of((m.group(2) != null) ? Kind.EDGE_VECTOR : Kind.VECTOR), 4, 5, 3)),
			form("(DROP) VECTOR INDEX (" + ID + ")", m -> ddl(m, EnumSet.of(Kind.VECTOR, Kind.EDGE_VECTOR), -1, -1, 2)),
			form("(CREATE|DROP) CONSTRAINT ON\\(" + ID + ":(" + ID + ")\\)ASSERT EXISTS\\((" + LIST + ")\\)",
					m -> variableDdl(m, Kind.EXISTS, 2, 3)),
			form("(CREATE|DROP) CONSTRAINT ON\\(" + ID + ":(" + ID + ")\\)ASSERT (" + LIST + ") IS UNIQUE",
					m -> variableDdl(m, Kind.UNIQUE, 2, 3)),
			form("(CREATE|DROP) CONSTRAINT ON\\(" + ID + ":(" + ID + ")\\)ASSERT (" + PATH + ") IS TYPED " + ID,
					m -> variableDdl(m, Kind.TYPED, 2, 3)),
			// Neo4j 5 forms: CREATE [RANGE] INDEX [name] [IF NOT EXISTS] FOR ... ON (...)
			form("(CREATE)(?: RANGE)? INDEX(?: " + ID + ")?( IF NOT EXISTS)? FOR\\(" + ID + ":(" + ID + ")\\)ON\\(("
					+ LIST + ")\\)", m -> neo4jDdl(m, Kind.LABEL_PROPERTY)),
			form("(CREATE)(?: RANGE)? INDEX(?: " + ID + ")?( IF NOT EXISTS)? FOR\\(\\)-\\[" + ID + ":(" + ID
					+ ")\\]-\\(\\)ON\\((" + LIST + ")\\)", m -> neo4jDdl(m, Kind.EDGE_TYPE_PROPERTY)),
			form("(CREATE) CONSTRAINT(?: " + ID + ")?( IF NOT EXISTS)? FOR\\(" + ID + ":(" + ID + ")\\)REQUIRE(?: ("
					+ LIST + ") |\\((" + LIST + ")\\))IS UNIQUE", m -> neo4jDdl(m, Kind.UNIQUE)),
			form("(CREATE) CONSTRAINT(?: " + ID + ")?( IF NOT EXISTS)? FOR\\(" + ID + ":(" + ID + ")\\)REQUIRE (" + PATH
					+ ") IS NOT NULL", m -> neo4jDdl(m, Kind.EXISTS)),
			form("(CREATE) CONSTRAINT(?: " + ID + ")?( IF NOT EXISTS)? FOR\\(" + ID + ":(" + ID + ")\\)REQUIRE (" + PATH
					+ ") IS::" + ID, m -> neo4jDdl(m, Kind.TYPED)),
			form("(DROP) ALL INDEXES",
					m -> new MemgraphDdl(true, INDEX_KINDS, null, List.of(), null, true, false, false)),
			form("(DROP) ALL CONSTRAINTS",
					m -> new MemgraphDdl(true, CONSTRAINT_KINDS, null, List.of(), null, true, false, false)));

	MemgraphDdl {
		kinds = Set.copyOf(kinds);
		properties = List.copyOf(properties);
	}

	/**
	 * Matches a statement against the forms.
	 * @param statement a statement
	 * @return the statement's index or constraint, or empty when no form matches
	 */
	static Optional<MemgraphDdl> parse(String statement) {
		String canonical = canonical(statement);
		for (Form form : FORMS) {
			Matcher m = form.pattern().matcher(canonical);
			if (m.matches()) {
				return Optional.of(form.read().apply(m));
			}
		}
		return Optional.empty();
	}

	/**
	 * Whether a statement starts with {@code DROP}, after comments; also for statements
	 * no form matches.
	 * @param statement a statement
	 * @return true for a DROP statement
	 */
	static boolean isDrop(String statement) {
		return canonical(statement).regionMatches(true, 0, "DROP ", 0, 5);
	}

	/**
	 * Whether this statement creates or drops the given object.
	 * @param object an object of a schema snapshot
	 * @return true if this statement names it
	 */
	boolean matches(SchemaObject object) {
		if (!this.kinds.contains(object.kind())) {
			return false;
		}
		if (this.all) {
			return true;
		}
		if (NAMED_KINDS.contains(object.kind()) && this.name != null) {
			// DROP TEXT|VECTOR INDEX name, or a vector index on several labels.
			if (!this.name.equals(object.name())) {
				return false;
			}
			if (this.label == null) {
				return true;
			}
		}
		if (!Objects.equals(this.label, object.label())) {
			return false;
		}
		// Memgraph keeps :L(a, b) and :L(b, a) apart, but lists a unique constraint's
		// properties in its own order.
		return (object.kind() == Kind.UNIQUE)
				? new HashSet<>(this.properties).equals(new HashSet<>(object.properties()))
				: this.properties.equals(object.properties());
	}

	/**
	 * The statement without comments, with Memgraph's whitespace characters read as
	 * whitespace and its dash characters as {@code -}, without whitespace next to
	 * punctuation, one space between words and quoted tokens, and no trailing semicolon.
	 * Quoted names and strings stay as they are.
	 * @param statement a statement
	 * @return the canonical spelling
	 */
	static String canonical(String statement) {
		StringBuilder out = new StringBuilder(statement.length());
		int n = statement.length();
		boolean gap = false;
		boolean afterQuoted = false;
		int i = 0;
		while (i < n) {
			char c = statement.charAt(i);
			if (c == '/' && i + 1 < n && statement.charAt(i + 1) == '/') {
				while (i < n && statement.charAt(i) != '\n' && statement.charAt(i) != '\r') {
					++i;
				}
				gap = true;
				continue;
			}
			if (c == '/' && i + 1 < n && statement.charAt(i + 1) == '*') {
				int end = statement.indexOf("*/", i + 2);
				i = (end < 0) ? n : end + 2;
				gap = true;
				continue;
			}
			if (isWhitespace(c)) {
				gap = true;
				++i;
				continue;
			}
			c = isDash(c) ? '-' : c;
			boolean quoted = c == '`' || c == '\'' || c == '"';
			// INDEX`t`ON is three tokens to Memgraph's lexer.
			if ((gap || quoted || afterQuoted) && !out.isEmpty() && isWordChar(out.charAt(out.length() - 1))
					&& isWordChar(c)) {
				out.append(' ');
			}
			gap = false;
			afterQuoted = quoted;
			int end = quoted ? endOfQuoted(statement, i) : i + 1;
			if (quoted) {
				out.append(statement, i, end);
			}
			else {
				out.append(c);
			}
			i = end;
		}
		while (!out.isEmpty() && out.charAt(out.length() - 1) == ';') {
			out.setLength(out.length() - 1);
		}
		return out.toString();
	}

	// Memgraph's lexer: SPACE, TAB, LF, VT, FF, CR, FS-US, and the Unicode spaces.
	private static boolean isWhitespace(char c) {
		return c >= '\u0009' && c <= '\r' || c >= '\u001C' && c <= ' ' || c == '\u00A0' || c == '\u1680'
				|| c == '\u180E' || c >= '\u2000' && c <= '\u200A' || c == '\u2028' || c == '\u2029' || c == '\u202F'
				|| c == '\u205F' || c == '\u3000';
	}

	// DashPart of Memgraph's lexer.
	private static boolean isDash(char c) {
		return c == '\u00AD' || c >= '\u2010' && c <= '\u2015' || c == '\u2212' || c == '\uFE58' || c == '\uFE63'
				|| c == '\uFF0D';
	}

	private static boolean isWordChar(char c) {
		return "():[],.;{}|&=<>-+*/%^!?".indexOf(c) < 0;
	}

	// The index after the closing quote; a backtick doubles to escape, strings escape
	// with a backslash.
	private static int endOfQuoted(String s, int start) {
		char quote = s.charAt(start);
		int i = start + 1;
		while (i < s.length()) {
			char c = s.charAt(i);
			if (quote != '`' && c == '\\') {
				i += 2;
			}
			else if (c == quote && quote == '`' && i + 1 < s.length() && s.charAt(i + 1) == '`') {
				i += 2;
			}
			else if (c == quote) {
				return i + 1;
			}
			else {
				++i;
			}
		}
		return s.length();
	}

	private static Set<Kind> labelIndexKinds(Matcher m) {
		if (m.group(3) == null) {
			return EnumSet.of(Kind.LABEL);
		}
		boolean drop = "DROP".equalsIgnoreCase(m.group(1));
		// Memgraph takes string literal keys and values, escapes decoded.
		String config = (m.group(4) != null) ? decodeStrings(m.group(4)) : "{}";
		return switch (config) {
			case "{\"order\":\"DESC\"}" -> EnumSet.of(Kind.DESC_PROPERTY);
			case "{\"order\":\"ASC\"}" -> EnumSet.of(Kind.LABEL_PROPERTY);
			// No order: a CREATE is ascending, a DROP drops both.
			case "{}" -> drop ? EnumSet.of(Kind.LABEL_PROPERTY, Kind.DESC_PROPERTY) : EnumSet.of(Kind.LABEL_PROPERTY);
			default -> EnumSet.of(Kind.LABEL_PROPERTY, Kind.DESC_PROPERTY);
		};
	}

	// Each string literal decoded and written with double quotes.
	private static String decodeStrings(String text) {
		Matcher m = STRING.matcher(text);
		StringBuilder out = new StringBuilder();
		while (m.find()) {
			String raw = (m.group(1) != null) ? m.group(1) : m.group(2);
			StringBuilder value = new StringBuilder();
			for (int i = 0; i < raw.length(); ++i) {
				char c = raw.charAt(i);
				if (c != '\\' || i + 1 == raw.length()) {
					value.append(c);
					continue;
				}
				char e = raw.charAt(++i);
				if ((e == 'u' || e == 'U') && i + 4 < raw.length()) {
					value.append((char) Integer.parseInt(raw.substring(i + 1, i + 5), 16));
					i += 4;
				}
				else {
					value.append(e);
				}
			}
			m.appendReplacement(out, Matcher.quoteReplacement("\"" + value + "\""));
		}
		m.appendTail(out);
		return out.toString();
	}

	private static MemgraphDdl ddl(Matcher m, Set<Kind> kinds, int label, int properties, int name) {
		return new MemgraphDdl("DROP".equalsIgnoreCase(m.group(1)), kinds, (label > 0) ? unquote(m.group(label)) : null,
				(properties > 0) ? paths(m.group(properties), false) : List.of(),
				(name > 0) ? unquote(m.group(name)) : null, false, false, false);
	}

	// Properties written as n.p.
	private static MemgraphDdl variableDdl(Matcher m, Kind kind, int label, int properties) {
		return new MemgraphDdl("DROP".equalsIgnoreCase(m.group(1)), EnumSet.of(kind), unquote(m.group(label)),
				paths(m.group(properties), true), null, false, false, false);
	}

	// Group 2 is IF NOT EXISTS, 3 the label, 4 (or 5) the properties.
	private static MemgraphDdl neo4jDdl(Matcher m, Kind kind) {
		String properties = (m.groupCount() >= 5 && m.group(4) == null) ? m.group(5) : m.group(4);
		return new MemgraphDdl(false, EnumSet.of(kind), unquote(m.group(3)), paths(properties, true), null, false, true,
				m.group(2) != null);
	}

	// The paths of a list; with variables, n.a.b reads as a.b.
	private static List<String> paths(@Nullable String list, boolean variables) {
		List<String> paths = new ArrayList<>();
		if (list == null) {
			return paths;
		}
		Matcher path = PATH_PATTERN.matcher(list);
		while (path.find()) {
			List<String> parts = new ArrayList<>();
			Matcher id = ID_PATTERN.matcher(path.group());
			while (id.find()) {
				parts.add(unquote(id.group()));
			}
			String joined = String.join(".", variables ? parts.subList(1, parts.size()) : parts);
			if (!paths.contains(joined)) {
				paths.add(joined);
			}
		}
		return paths;
	}

	private static @Nullable String unquote(@Nullable String id) {
		if (id == null) {
			return null;
		}
		return id.startsWith("`") ? id.substring(1, id.length() - 1).replace("``", "`") : id;
	}

	private static Form form(String regex, Function<Matcher, MemgraphDdl> read) {
		// Keywords ignore ASCII case only, as Memgraph's lexer does.
		return new Form(Pattern.compile(regex, Pattern.CASE_INSENSITIVE), read);
	}

	private record Form(Pattern pattern, Function<Matcher, MemgraphDdl> read) {
	}

}
