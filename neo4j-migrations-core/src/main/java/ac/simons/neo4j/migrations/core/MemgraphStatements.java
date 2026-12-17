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
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.jspecify.annotations.Nullable;
import org.neo4j.driver.exceptions.Neo4jException;

/**
 * Text-level checks on the statements of a Cypher script and the messages of the Memgraph
 * script rules. The checks never parse a statement; Memgraph's own rejections catch what
 * they miss.
 *
 * @author Memgraph Team
 */
final class MemgraphStatements {

	/**
	 * Words between {@code CREATE} or {@code DROP} and {@code INDEX} or
	 * {@code CONSTRAINT}. A closed set: a trigger or user named {@code index} is no
	 * index.
	 */
	private static final Set<String> KIND_WORDS = Set.of("EDGE", "GLOBAL", "POINT", "TEXT", "VECTOR", "RANGE", "BTREE",
			"LOOKUP", "FULLTEXT");

	/**
	 * Tokens enough for any statement head this class reads.
	 */
	private static final int HEAD_TOKENS = 16;

	private static final String MEMGRAPH_CODE_PREFIX = "Memgraph.";

	private static final Set<String> ALREADY_EXISTS_CODES = Set.of("IndexAlreadyExists", "ConstraintAlreadyExists");

	private static final Set<String> DOES_NOT_EXIST_CODES = Set.of("IndexDoesNotExist", "ConstraintDoesNotExist");

	private static final String CREATE_ERROR_TITLE_PREFIX = "Error while creating";

	private static final String ALREADY_EXISTS_SUFFIX = " already exists.";

	private static final String MULTICOMMAND_SUFFIX = " is not allowed in multicommand transactions";

	private MemgraphStatements() {
	}

	/**
	 * Index and constraint statements: {@code CREATE} or {@code DROP}, kind words, then
	 * {@code INDEX} or {@code CONSTRAINT}; or {@code DROP ALL INDEXES|CONSTRAINTS}.
	 * Memgraph runs them only in auto-commit transactions; other such statements are
	 * caught by {@link HBD#isMemgraphAutoCommitOnly}.
	 * @param statement the statement
	 * @return true for an index or constraint statement
	 */
	static boolean isSchema(String statement) {
		List<Token> t = head(statement);
		if (!isWord(t, 0, "CREATE") && !isWord(t, 0, "DROP")) {
			return false;
		}
		int i = 1;
		while (isWord(t, i) && KIND_WORDS.contains(t.get(i).text().toUpperCase(Locale.ROOT))) {
			++i;
		}
		// CREATE index = (a)-[:R]->(b) names a path.
		boolean assigned = i + 1 < t.size() && "=".equals(t.get(i + 1).text());
		return (isWord(t, i, "INDEX") || isWord(t, i, "CONSTRAINT")) && !assigned || dropAll(statement).isPresent();
	}

	/**
	 * Whether a statement is a DROP, after comments.
	 * @param statement the statement
	 * @return true for a DROP statement
	 */
	static boolean isDrop(String statement) {
		return isWord(head(statement), 0, "DROP");
	}

	// Possessive quantifiers: a long literal does not grow the stack. Identifiers and
	// whitespace as Memgraph's lexer reads them (CypherLexer.g4).
	private static final Pattern TOKEN = Pattern
		.compile("`((?:[^`]++|``)*+)`|\"(?:[^\"\\\\]++|\\\\.)*+\"|'(?:[^'\\\\]++|\\\\.)*+'|(?s://[^\\n]*+|/\\*.*?\\*/)"
				+ "|([\\p{L}\\p{Nl}\\p{Pc}][\\p{L}\\p{Nl}\\p{Mn}\\p{Mc}\\p{Nd}\\p{Pc}\\p{Sc}\\u00B7]*+)"
				+ "|([^\\u0009-\\u000D\\u001C-\\u0020\\u00A0\\u1680\\u180E\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000])");

	// Index kinds come before INDEX or CONSTRAINT, constraint kinds after ASSERT or
	// REQUIRE:
	// a property named text or unique is no keyword.
	private static final Set<String> HEAD_KEYWORDS = Set.of("INDEX", "CONSTRAINT", "EDGE", "GLOBAL", "POINT", "TEXT",
			"VECTOR");

	private static final Set<String> ASSERT_KEYWORDS = Set.of("UNIQUE", "EXISTS", "NULL", "TYPED");

	/**
	 * Reads what an index or constraint statement names, without parsing it: the first
	 * {@code :label}, the properties after a variable ({@code n.p}) or in the list after
	 * the label, and the name between {@code INDEX} and {@code ON}.
	 * @param statement a schema statement
	 * @return the target, or empty when the statement has no index or constraint keyword
	 */
	static Optional<Target> target(String statement) {
		return target(tokens(statement));
	}

	/**
	 * The tokens of a statement outside map literals, without comments: identifiers
	 * (backticks removed), string literals dropped, punctuation one character each.
	 * @param statement a statement
	 * @return the tokens
	 */
	private static List<Token> tokens(String statement) {
		List<Token> tokens = new ArrayList<>();
		int depth = 0;
		Matcher m = TOKEN.matcher(statement);
		while (m.find()) {
			String punct = m.group(3);
			if ("{".equals(punct)) {
				++depth;
			}
			else if ("}".equals(punct)) {
				--depth;
			}
			else if (depth == 0 && m.group(1) != null) {
				tokens.add(new Token(m.group(1).replace("``", "`"), true, true));
			}
			else if (depth == 0 && m.group(2) != null) {
				tokens.add(new Token(m.group(2), true, false));
			}
			else if (depth == 0 && punct != null) {
				tokens.add(new Token(punct, false, false));
			}
		}
		return tokens;
	}

	// The first tokens of a statement, outside comments, map literals included.
	private static List<Token> head(String statement) {
		List<Token> tokens = new ArrayList<>();
		Matcher m = TOKEN.matcher(statement);
		while (tokens.size() < HEAD_TOKENS && m.find()) {
			if (m.group(1) != null) {
				tokens.add(new Token(m.group(1).replace("``", "`"), true, true));
			}
			else if (m.group(2) != null) {
				tokens.add(new Token(m.group(2), true, false));
			}
			else if (m.group(3) != null) {
				tokens.add(new Token(m.group(3), false, false));
			}
		}
		return tokens;
	}

	private static Optional<Target> target(List<Token> tokens) {
		Set<String> keywords = new HashSet<>();
		String label = null;
		String variable = null;
		String name = null;
		int labelAt = -1;
		boolean inHead = true;
		boolean inAssert = false;
		for (int i = 0; i < tokens.size(); ++i) {
			Token t = tokens.get(i);
			String word = (t.identifier() && !t.quoted()) ? t.text().toUpperCase(Locale.ROOT) : "";
			boolean afterColon = i > 0 && ":".equals(tokens.get(i - 1).text());
			boolean afterDot = i > 0 && ".".equals(tokens.get(i - 1).text());
			boolean beforeColonOrDot = i + 1 < tokens.size()
					&& (":".equals(tokens.get(i + 1).text()) || ".".equals(tokens.get(i + 1).text()));
			// Labels, variables and properties are names, not keywords.
			if (inHead && HEAD_KEYWORDS.contains(word)) {
				keywords.add(word);
				inHead = !"INDEX".equals(word) && !"CONSTRAINT".equals(word);
			}
			else if (inAssert && !afterColon && !afterDot && !beforeColonOrDot && ASSERT_KEYWORDS.contains(word)) {
				keywords.add(word);
			}
			else if (inAssert && ":".equals(t.text()) && i + 1 < tokens.size()
					&& ":".equals(tokens.get(i + 1).text())) {
				// n.p IS :: INTEGER
				keywords.add("TYPED");
			}
			inAssert |= "ASSERT".equals(word) || "REQUIRE".equals(word);
			if (":".equals(t.text()) && labelAt < 0) {
				labelAt = i;
				if (i + 1 < tokens.size() && tokens.get(i + 1).identifier()) {
					label = tokens.get(i + 1).text();
				}
				if (i > 0 && tokens.get(i - 1).identifier() && i > 1
						&& ("(".equals(tokens.get(i - 2).text()) || "[".equals(tokens.get(i - 2).text()))) {
					variable = tokens.get(i - 1).text();
				}
				// FOR ()-[r:R]-(): a relationship pattern names an edge type.
				if (i > 0 && "[".equals(tokens.get(i - 1).text())
						|| i > 1 && "[".equals(tokens.get(i - 2).text()) && tokens.get(i - 1).identifier()) {
					keywords.add("EDGE");
				}
			}
			if (t.identifier() && "INDEX".equalsIgnoreCase(t.text()) && !t.quoted() && i + 1 < tokens.size()) {
				// The name stands before ON, or ends a DROP: INDEX on ON :L, DROP TEXT
				// INDEX for;
				Token next = tokens.get(i + 1);
				Token after = (i + 2 < tokens.size()) ? tokens.get(i + 2) : null;
				boolean nameSlot = after == null || ";".equals(after.text())
						|| after.identifier() && !after.quoted() && "ON".equalsIgnoreCase(after.text());
				if (next.identifier() && nameSlot) {
					name = next.text();
				}
			}
		}
		if (!keywords.contains("INDEX") && !keywords.contains("CONSTRAINT")) {
			return Optional.empty();
		}
		List<String> properties = new ArrayList<>();
		if (variable != null) {
			for (int i = 0; i + 2 < tokens.size(); ++i) {
				if (tokens.get(i).identifier() && tokens.get(i).text().equals(variable)
						&& ".".equals(tokens.get(i + 1).text()) && (i == 0 || !".".equals(tokens.get(i - 1).text()))) {
					String path = readPath(tokens, i + 2);
					if (!properties.contains(path)) {
						properties.add(path);
					}
				}
			}
		}
		else if (labelAt >= 0) {
			int open = labelAt + ((label != null) ? 2 : 1);
			if (open < tokens.size() && "(".equals(tokens.get(open).text())) {
				for (int i = open + 1; i < tokens.size() && !")".equals(tokens.get(i).text()); ++i) {
					if (tokens.get(i).identifier() && (i == open + 1 || ",".equals(tokens.get(i - 1).text()))) {
						properties.add(readPath(tokens, i));
					}
				}
			}
		}
		return Optional.of(new Target(Set.copyOf(keywords), label, List.copyOf(properties), name));
	}

	// a.b.c from the identifier at start.
	private static String readPath(List<Token> tokens, int start) {
		StringBuilder path = new StringBuilder(tokens.get(start).text());
		int i = start + 1;
		while (i + 1 < tokens.size() && ".".equals(tokens.get(i).text()) && tokens.get(i + 1).identifier()) {
			path.append('.').append(tokens.get(i + 1).text());
			i += 2;
		}
		return path.toString();
	}

	static boolean isBatched(String statement) {
		return DefaultCypherResource.getTransactionMode(statement) == DefaultCypherResource.TransactionMode.IMPLICIT;
	}

	static boolean isNeo4jFormCreate(String statement) {
		return neo4jFormHeader(statement).isPresent();
	}

	static boolean hasIfNotExists(String statement) {
		return neo4jFormHeader(statement).orElse(false);
	}

	/**
	 * Reads a Neo4j 5 CREATE header: {@code CREATE}, kind words, {@code INDEX} or
	 * {@code CONSTRAINT}, an optional name, an optional {@code IF NOT EXISTS}, then
	 * {@code FOR (}. Memgraph forms continue with {@code ON} instead.
	 * @param statement a statement
	 * @return whether the header has {@code IF NOT EXISTS}, or empty when the statement
	 * is no Neo4j-form CREATE
	 */
	private static Optional<Boolean> neo4jFormHeader(String statement) {
		List<Token> t = head(statement);
		if (!isWord(t, 0, "CREATE")) {
			return Optional.empty();
		}
		int i = 1;
		while (i < t.size() && isWord(t, i) && !isWord(t, i, "INDEX") && !isWord(t, i, "CONSTRAINT")) {
			++i;
		}
		if (!isWord(t, i, "INDEX") && !isWord(t, i, "CONSTRAINT")) {
			return Optional.empty();
		}
		++i;
		boolean ifNotExists = isWord(t, i, "IF") && isWord(t, i + 1, "NOT") && isWord(t, i + 2, "EXISTS");
		if (!ifNotExists && i < t.size() && t.get(i).identifier() && !isForPattern(t, i)) {
			++i;
			ifNotExists = isWord(t, i, "IF") && isWord(t, i + 1, "NOT") && isWord(t, i + 2, "EXISTS");
		}
		if (ifNotExists) {
			i += 3;
		}
		return isForPattern(t, i) ? Optional.of(ifNotExists) : Optional.empty();
	}

	private static boolean isWord(List<Token> tokens, int i) {
		return i < tokens.size() && tokens.get(i).identifier() && !tokens.get(i).quoted();
	}

	private static boolean isWord(List<Token> tokens, int i, String word) {
		return isWord(tokens, i) && word.equalsIgnoreCase(tokens.get(i).text());
	}

	private static boolean isForPattern(List<Token> tokens, int i) {
		return isWord(tokens, i, "FOR") && i + 1 < tokens.size() && "(".equals(tokens.get(i + 1).text());
	}

	/**
	 * The family of objects a {@code DROP ALL INDEXES} or {@code DROP ALL CONSTRAINTS}
	 * statement drops.
	 * @param statement a statement
	 * @return the family, or empty for any other statement
	 */
	static Optional<DropAll> dropAll(String statement) {
		List<Token> t = head(statement);
		if (t.size() != 3 && !(t.size() == 4 && ";".equals(t.get(3).text())) || !isWord(t, 0, "DROP")
				|| !isWord(t, 1, "ALL")) {
			return Optional.empty();
		}
		if (isWord(t, 2, "INDEXES")) {
			return Optional.of(DropAll.INDEXES);
		}
		return isWord(t, 2, "CONSTRAINTS") ? Optional.of(DropAll.CONSTRAINTS) : Optional.empty();
	}

	/**
	 * What a {@code DROP ALL} statement drops.
	 */
	enum DropAll {

		/**
		 * {@code DROP ALL INDEXES}.
		 */
		INDEXES,
		/**
		 * {@code DROP ALL CONSTRAINTS}.
		 */
		CONSTRAINTS

	}

	/**
	 * Whether a DROP statement's notification says that the object does not exist.
	 * @param code the notification code
	 * @return true for IndexDoesNotExist and ConstraintDoesNotExist
	 */
	static boolean isDoesNotExist(@Nullable String code) {
		return code != null && DOES_NOT_EXIST_CODES.contains(code);
	}

	static Duplicate checkNotification(String statement, @Nullable String code, @Nullable String title) {
		if (code != null && ALREADY_EXISTS_CODES.contains(code)) {
			if (hasIfNotExists(statement)) {
				return Duplicate.NO_OP;
			}
			return isNeo4jFormCreate(statement) ? Duplicate.FAIL : Duplicate.WARN;
		}
		if (title != null && title.startsWith(CREATE_ERROR_TITLE_PREFIX)) {
			return Duplicate.ERROR;
		}
		return Duplicate.NONE;
	}

	/**
	 * A data write sent in a read transaction: {@code Accessor type READ and query type
	 * <type> are misaligned!}, where the type is WRITE or READ-WRITE.
	 * @param ex the error of a statement
	 * @return true for this refusal
	 */
	static boolean isReadModeRefusal(Neo4jException ex) {
		String message = ex.getMessage();
		return isMemgraphError(ex) && message != null && message.startsWith("Accessor type READ and query type ")
				&& message.endsWith(" are misaligned!");
	}

	/**
	 * An index or constraint statement the text check missed, refused in an explicit
	 * transaction.
	 * @param ex the error of a statement
	 * @return true for this refusal
	 */
	static boolean isSchemaRejection(Neo4jException ex) {
		String message = ex.getMessage();
		return isMemgraphError(ex) && message != null && (message.startsWith("Index manipulation" + MULTICOMMAND_SUFFIX)
				|| message.startsWith("Constraint manipulation" + MULTICOMMAND_SUFFIX));
	}

	private static boolean isMemgraphError(Neo4jException ex) {
		return ex.code() != null && ex.code().startsWith(MEMGRAPH_CODE_PREFIX);
	}

	private static String existingObject(String title) {
		return title.endsWith(ALREADY_EXISTS_SUFFIX)
				? title.substring(0, title.length() - ALREADY_EXISTS_SUFFIX.length()) : title;
	}

	static String alreadyExists(Subject subject, int statement, String title) {
		if (subject.callback()) {
			// A callback has no history and runs every time its phase runs: the object is
			// its own.
			return String.format(
					"%s, statement %d: %s already exists and the statement has no IF NOT EXISTS. A callback runs every time its phase runs: add IF NOT EXISTS to statement %d.",
					subject.heading(), statement, existingObject(title), statement);
		}
		return String.format(
				"%s, statement %d: %s already exists and the statement has no IF NOT EXISTS. It may be left over from an interrupted run of %s (tool killed, or history write failed); drop every index and constraint of %s that already exists, then run migrate again.",
				subject.heading(), statement, existingObject(title), subject.name(), subject.noun());
	}

	static String alreadyExistsWarning(Subject subject, int statement, String title) {
		return String.format("%s, statement %d: %s already exists; Memgraph treats the CREATE as a no-op.",
				subject.heading(), statement, existingObject(title));
	}

	static String createFailed(Subject subject, int statement, String title) {
		return String.format("%s, statement %d: %s", subject.heading(), statement, title);
	}

	static String mixesSchemaAndData(Subject subject, int statement) {
		return String.format(
				"%s mixes schema statements and data writes (statement %d). Memgraph cannot revert data writes; split the script, or run it with --transaction-mode PER_STATEMENT (no revert).",
				subject.heading(), statement);
	}

	static String memgraphOnly(Subject subject, int statement) {
		return String.format(
				"%s, statement %d: Memgraph runs this statement only on its own, not in a %s with schema statements. Move it to a %s of its own.",
				subject.heading(), statement, subject.kind(), subject.kind());
	}

	/**
	 * The first line of a revert report: the fork's own message, or the database error
	 * with the version and statement number.
	 * @param subject the migration or callback
	 * @param statement the number of the failed statement
	 * @param cause the exception that stopped the script
	 * @return the cause line
	 */
	static String causeLine(Subject subject, int statement, Exception cause) {
		if (cause instanceof MigrationsException) {
			return String.valueOf(cause.getMessage());
		}
		return String.format("%s, statement %d: %s", subject.heading(), statement, cause.getMessage());
	}

	static String leftovers(List<String> objects) {
		return "Not reverted (the tool cannot drop this kind): " + String.join(", ", objects) + ".";
	}

	static String nameInUse(Subject subject, int statement, String name, @Nullable String holder) {
		return String.format(
				"%s, statement %d: the name %s is already used%s, so Memgraph did not create the index. Use another name.",
				subject.heading(), statement, name, (holder != null) ? " by " + holder : "");
	}

	/**
	 * The error of a failed script after the revert. Empty sections are left out; a
	 * callback has no history entry.
	 * @param subject the migration or callback
	 * @param causeLine see {@link #causeLine}
	 * @param revert what the revert did and saw
	 * @return the message
	 */
	static String revertReport(Subject subject, String causeLine, Revert revert) {
		String kind = subject.kind();
		List<String> lines = new ArrayList<>();
		lines.add(causeLine);
		// Committed Memgraph-only statements have nothing a revert could drop.
		if (!revert.dropped().isEmpty()) {
			lines.add("Revert: dropped " + String.join(", ", revert.dropped()) + ".");
		}
		else if (revert.committed().isEmpty() && revert.recreated().isEmpty() && revert.failed().isEmpty()
				&& revert.leftovers().isEmpty()) {
			lines.add("Revert: nothing to drop.");
		}
		if (!revert.recreated().isEmpty()) {
			lines
				.add("Revert: recreated what the " + kind + " dropped: " + String.join(", ", revert.recreated()) + ".");
		}
		if (!revert.failed().isEmpty()) {
			lines.add("Revert incomplete. Run these by hand before the next migrate:");
			revert.failed()
				.forEach(f -> lines.add("  " + f.statement() + ";  (" + f.statement().split(" ", 2)[0] + " failed: "
						+ f.reason() + ")"));
		}
		if (!revert.leftovers().isEmpty()) {
			lines.add(leftovers(revert.leftovers()));
		}
		if (!revert.committed().isEmpty()) {
			lines.add("Committed, not reverted: " + String.join(", ", revert.committed()) + ".");
		}
		if (!revert.ownDrops().isEmpty()) {
			lines.add("Dropped by the " + kind + ", not restored: " + String.join(", ", revert.ownDrops()) + ".");
		}
		if (!revert.foreignDrops().isEmpty()) {
			lines.add("Dropped by another session during the " + kind + ", not restored: "
					+ String.join(", ", revert.foreignDrops()) + ".");
		}
		lines.addAll(revert.notes());
		if (!subject.callback()) {
			lines.add("No history entry was written for " + subject.name() + ".");
		}
		return String.join("\n", lines);
	}

	/**
	 * What a CREATE statement's notification means for the script.
	 */
	enum Duplicate {

		/**
		 * No duplicate and no error.
		 */
		NONE,
		/**
		 * The object existed and the statement has {@code IF NOT EXISTS}.
		 */
		NO_OP,
		/**
		 * The object existed and the statement is in Memgraph form, which has no
		 * {@code IF NOT EXISTS}.
		 */
		WARN,
		/**
		 * The object existed and the statement is in Neo4j form without
		 * {@code IF NOT EXISTS}.
		 */
		FAIL,
		/**
		 * Memgraph reported an error in a notification instead of an exception.
		 */
		ERROR

	}

	/**
	 * What a script belongs to: a migration, which gets a history entry, or a callback.
	 *
	 * @param name the migration version or the callback identifier
	 * @param callback whether the script is a callback
	 */
	record Subject(String name, boolean callback) {

		static Subject migration(String version) {
			return new Subject(version, false);
		}

		static Subject callback(String identifier) {
			return new Subject(identifier, true);
		}

		/**
		 * {@return the subject at the start of a message}
		 */
		String heading() {
			return (this.callback ? "Callback " : "Migration ") + this.name;
		}

		/**
		 * {@return the subject inside a sentence}
		 */
		String noun() {
			return kind() + " " + this.name;
		}

		/**
		 * {@return "migration" or "callback"}
		 */
		String kind() {
			return this.callback ? "callback" : "migration";
		}

	}

	/**
	 * What a CREATE or DROP statement names.
	 *
	 * @param keywords the kind keywords in the statement, upper case
	 * @param label the label or edge type, or null
	 * @param properties the properties; nested paths joined with dots
	 * @param name the name of a text or vector index, or null
	 */
	record Target(Set<String> keywords, @Nullable String label, List<String> properties, @Nullable String name) {
	}

	private record Token(String text, boolean identifier, boolean quoted) {
	}

	/**
	 * What a revert did and saw, each list in report order.
	 *
	 * @param dropped objects the revert dropped
	 * @param recreated objects the script dropped and the revert created again
	 * @param failed DROP and CREATE statements of the revert that failed or had no effect
	 * @param leftovers objects of kinds the revert cannot drop
	 * @param committed Memgraph-only statements that ran before the failure
	 * @param ownDrops objects that existed before the script, that it dropped, and that
	 * the revert cannot create again
	 * @param foreignDrops objects another session dropped during the script
	 * @param notes what the revert could not read
	 */
	record Revert(List<String> dropped, List<String> recreated, List<FailedStatement> failed, List<String> leftovers,
			List<String> committed, List<String> ownDrops, List<String> foreignDrops, List<String> notes) {

		boolean isEmpty() {
			return this.dropped.isEmpty() && this.recreated.isEmpty() && this.failed.isEmpty()
					&& this.leftovers.isEmpty() && this.committed.isEmpty() && this.ownDrops.isEmpty()
					&& this.foreignDrops.isEmpty() && this.notes.isEmpty();
		}

	}

	/**
	 * A revert statement that failed.
	 *
	 * @param statement the DROP or CREATE statement
	 * @param reason the driver message
	 */
	record FailedStatement(String statement, String reason) {
	}

}
