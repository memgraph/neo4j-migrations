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
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.jspecify.annotations.Nullable;
import org.neo4j.driver.exceptions.Neo4jException;

/**
 * Text-level checks on the statements of a Cypher script and the messages of the
 * Memgraph script rules. The checks never parse a statement; Memgraph's own rejections
 * catch what they miss.
 */
final class MemgraphStatements {

	/**
	 * Leading line and block comments. Atomic and possessive: a block comment ends at its
	 * first {@code *}{@code /}, and long comment runs do not grow the stack.
	 */
	private static final String COMMENTS = "(?:\\s*+(?://[^\\n]*+(?:\\n|$)|/\\*(?>.*?\\*/)))*+";

	/**
	 * Index and constraint statements, after leading comments. Memgraph runs them only in
	 * auto-commit transactions; other such statements are caught by
	 * {@link HBD#isMemgraphAutoCommitOnly}.
	 */
	private static final Pattern SCHEMA_PATTERN = Pattern
		.compile("(?is)^" + COMMENTS + "\\s*(?:CREATE|DROP)\\s+(?:\\w+\\s+)*?(?:INDEX|CONSTRAINT)\\b");

	private static final Pattern DROP_PATTERN = Pattern.compile("(?is)^" + COMMENTS + "\\s*DROP\\b");

	/**
	 * Neo4j 5 CREATE header: optional name, optional {@code IF NOT EXISTS}, then
	 * {@code FOR}. Memgraph forms continue with {@code ON} instead.
	 */
	private static final Pattern NEO4J_FORM_CREATE_PATTERN = Pattern
		.compile("(?is)^" + COMMENTS + "\\s*CREATE\\s+(?:\\w+\\s+)*?(?:INDEX|CONSTRAINT)"
				+ "(?:\\s+(?:`[^`]*`|\\w+))??(?<ifNotExists>\\s+IF\\s+NOT\\s+EXISTS)?\\s+FOR\\b");

	private static final String MEMGRAPH_CODE_PREFIX = "Memgraph.";

	private static final Set<String> ALREADY_EXISTS_CODES = Set.of("IndexAlreadyExists", "ConstraintAlreadyExists");

	private static final String CREATE_ERROR_TITLE_PREFIX = "Error while creating";

	private static final String ALREADY_EXISTS_SUFFIX = " already exists.";

	private static final String MULTICOMMAND_SUFFIX = " is not allowed in multicommand transactions";

	private MemgraphStatements() {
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
			return (this.callback ? "callback " : "migration ") + this.name;
		}

	}

	static boolean isSchema(String statement) {
		return SCHEMA_PATTERN.matcher(statement).find();
	}

	/**
	 * {@return true for a DROP statement after leading comments: what vanishes across it
	 * was dropped by the script}
	 */
	static boolean isDrop(String statement) {
		return DROP_PATTERN.matcher(statement).find();
	}

	static boolean isBatched(String statement) {
		return DefaultCypherResource.getTransactionMode(statement) == DefaultCypherResource.TransactionMode.IMPLICIT;
	}

	static boolean isNeo4jFormCreate(String statement) {
		return NEO4J_FORM_CREATE_PATTERN.matcher(statement).find();
	}

	static boolean hasIfNotExists(String statement) {
		Matcher matcher = NEO4J_FORM_CREATE_PATTERN.matcher(statement);
		return matcher.find() && matcher.group("ifNotExists") != null;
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
	 */
	static boolean isReadModeRefusal(Neo4jException ex) {
		String message = ex.getMessage();
		return isMemgraphError(ex) && message != null && message.startsWith("Accessor type READ and query type ")
				&& message.endsWith(" are misaligned!");
	}

	/**
	 * An index or constraint statement the text check missed, refused in an explicit
	 * transaction.
	 */
	static boolean isSchemaRejection(Neo4jException ex) {
		String message = ex.getMessage();
		return isMemgraphError(ex) && message != null
				&& (message.startsWith("Index manipulation" + MULTICOMMAND_SUFFIX)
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
				"%s, statement %d: Memgraph runs this statement only on its own, not in a migration with schema statements. Move it to a migration of its own.",
				subject.heading(), statement);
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
		return "Not reverted (Memgraph cannot undo it): " + String.join(", ", objects) + ".";
	}

	/**
	 * The error of a failed script after the revert (D20), with the usual sections only.
	 * @param subject the migration or callback
	 * @param causeLine see {@link #causeLine}
	 * @param dropped the objects the revert dropped, in drop order
	 * @param failedDrops the DROP statements that failed, each with the reason
	 * @param leftovers objects of kinds the revert cannot drop
	 * @param foreignDrops objects another session dropped during the script
	 * @return the message
	 */
	static String revertReport(Subject subject, String causeLine, List<String> dropped, List<FailedDrop> failedDrops,
			List<String> leftovers, List<String> foreignDrops) {
		return revertReport(subject, causeLine,
				new Revert(dropped, failedDrops, leftovers, List.of(), List.of(), foreignDrops, List.of()));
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
		String kind = subject.callback() ? "callback" : "migration";
		List<String> lines = new ArrayList<>();
		lines.add(causeLine);
		lines.add(revert.dropped().isEmpty() ? "Revert: nothing to drop."
				: "Revert: dropped " + String.join(", ", revert.dropped()) + ".");
		if (!revert.failedDrops().isEmpty()) {
			lines.add("Revert incomplete. Drop these by hand before the next migrate:");
			revert.failedDrops().forEach(f -> lines.add("  " + f.statement() + ";  (DROP failed: " + f.reason() + ")"));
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
	 * What a revert did and saw, each list in report order.
	 *
	 * @param dropped objects the revert dropped
	 * @param failedDrops DROP statements that failed or left their object
	 * @param leftovers objects of kinds the revert cannot drop
	 * @param committed Memgraph-only statements that ran before the failure
	 * @param ownDrops objects that existed before the script and that it dropped
	 * @param foreignDrops objects another session dropped during the script
	 * @param notes what the revert could not read
	 */
	record Revert(List<String> dropped, List<FailedDrop> failedDrops, List<String> leftovers, List<String> committed,
			List<String> ownDrops, List<String> foreignDrops, List<String> notes) {

		boolean isEmpty() {
			return this.dropped.isEmpty() && this.failedDrops.isEmpty() && this.leftovers.isEmpty()
					&& this.committed.isEmpty() && this.ownDrops.isEmpty() && this.foreignDrops.isEmpty()
					&& this.notes.isEmpty();
		}

	}

	/**
	 * A revert DROP that failed.
	 *
	 * @param statement the DROP statement
	 * @param reason the driver message
	 */
	record FailedDrop(String statement, String reason) {
	}

}
