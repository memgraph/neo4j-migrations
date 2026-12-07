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
	 * Index and constraint statements, after leading single line comments. Memgraph runs
	 * them only in auto-commit transactions; other such statements are caught by
	 * {@link HBD#isMemgraphAutoCommitOnly}.
	 */
	private static final Pattern SCHEMA_PATTERN = Pattern
		.compile("(?i)^(?:\\s*//[^\\n]*\\n)*\\s*(?:CREATE|DROP)\\s+(?:\\w+\\s+)*?(?:INDEX|CONSTRAINT)\\b");

	/**
	 * Neo4j 5 CREATE header: optional name, optional {@code IF NOT EXISTS}, then
	 * {@code FOR}. Memgraph forms continue with {@code ON} instead.
	 */
	private static final Pattern NEO4J_FORM_CREATE_PATTERN = Pattern
		.compile("(?i)^(?:\\s*//[^\\n]*\\n)*\\s*CREATE\\s+(?:\\w+\\s+)*?(?:INDEX|CONSTRAINT)"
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
			return "Migration " + this.name;
		}

	}

	static boolean isSchema(String statement) {
		return SCHEMA_PATTERN.matcher(statement).find();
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
				"Migration %s, statement %d: %s already exists and the statement has no IF NOT EXISTS. It may be left over from an interrupted run of %s (tool killed, or history write failed); drop it, then run migrate again.",
				subject.name(), statement, existingObject(title), subject.name());
	}

	static String alreadyExistsWarning(Subject subject, int statement, String title) {
		return String.format("Migration %s, statement %d: %s already exists; Memgraph treats the CREATE as a no-op.",
				subject.name(), statement, existingObject(title));
	}

	static String createFailed(Subject subject, int statement, String title) {
		return String.format("%s, statement %d: %s", subject.heading(), statement, title);
	}

	static String mixesSchemaAndData(Subject subject, int statement) {
		return String.format(
				"Migration %s mixes schema statements and data writes (statement %d). Memgraph cannot revert data writes; split the script, or run it with --transaction-mode PER_STATEMENT (no revert).",
				subject.name(), statement);
	}

	static String memgraphOnly(Subject subject, int statement) {
		return String.format(
				"Migration %s, statement %d: Memgraph runs this statement only on its own, not in a migration with schema statements. Move it to a migration of its own.",
				subject.name(), statement);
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
	 * The error of a failed script after the revert (D20). Empty sections are left out.
	 * @param subject the migration or callback
	 * @param causeLine see {@link #causeLine}
	 * @param dropped the objects the revert dropped, in drop order
	 * @param failedDrops the DROP statements that failed, each with the driver message
	 * @param leftovers objects of kinds the revert cannot drop
	 * @param foreignDrops objects another session dropped during the script
	 * @return the message
	 */
	static String revertReport(Subject subject, String causeLine, List<String> dropped, List<FailedDrop> failedDrops,
			List<String> leftovers, List<String> foreignDrops) {
		StringBuilder sb = new StringBuilder(causeLine).append('\n');
		sb.append(dropped.isEmpty() ? "Revert: nothing to drop." : "Revert: dropped " + String.join(", ", dropped) + ".")
			.append('\n');
		if (!failedDrops.isEmpty()) {
			sb.append("Revert incomplete. Drop these by hand before the next migrate:\n");
			failedDrops.forEach(
					f -> sb.append("  ").append(f.statement()).append(";  (DROP failed: ").append(f.reason()).append(")\n"));
		}
		if (!leftovers.isEmpty()) {
			sb.append(leftovers(leftovers)).append('\n');
		}
		if (!foreignDrops.isEmpty()) {
			sb.append("Dropped by another session during the migration, not restored: ")
				.append(String.join(", ", foreignDrops))
				.append(".\n");
		}
		return sb.append("No history entry was written for ").append(subject.name()).append('.').toString();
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
