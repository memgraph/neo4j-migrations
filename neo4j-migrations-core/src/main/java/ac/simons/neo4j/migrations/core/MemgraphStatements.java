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

	static String alreadyExists(String version, int statement, String title) {
		return String.format(
				"Migration %s, statement %d: %s already exists and the statement has no IF NOT EXISTS. It may be left over from an interrupted run of %s (tool killed, or history write failed); drop it, then run migrate again.",
				version, statement, existingObject(title), version);
	}

	static String alreadyExistsWarning(String version, int statement, String title) {
		return String.format("Migration %s, statement %d: %s already exists; Memgraph treats the CREATE as a no-op.",
				version, statement, existingObject(title));
	}

	static String createFailed(String version, int statement, String title) {
		return String.format("Migration %s, statement %d: %s", version, statement, title);
	}

	static String mixesSchemaAndData(String version, int statement) {
		return String.format(
				"Migration %s mixes schema statements and data writes (statement %d). Memgraph cannot revert data writes; split the script, or run it with --transaction-mode PER_STATEMENT (no revert).",
				version, statement);
	}

	static String memgraphOnly(String version, int statement) {
		return String.format(
				"Migration %s, statement %d: Memgraph runs this statement only on its own, not in a migration with schema statements. Move it to a migration of its own.",
				version, statement);
	}

}
