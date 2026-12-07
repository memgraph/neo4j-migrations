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
		return false;
	}

	static boolean hasIfNotExists(String statement) {
		return false;
	}

	static Duplicate checkNotification(String statement, @Nullable String code, @Nullable String title) {
		return Duplicate.NONE;
	}

	static boolean isReadModeRefusal(Neo4jException ex) {
		return false;
	}

	static boolean isSchemaRejection(Neo4jException ex) {
		return false;
	}

	static String alreadyExists(String version, int statement, String title) {
		return "";
	}

	static String alreadyExistsWarning(String version, int statement, String title) {
		return "";
	}

	static String createFailed(String version, int statement, String title) {
		return "";
	}

	static String mixesSchemaAndData(String version, int statement) {
		return "";
	}

	static String memgraphOnly(String version, int statement) {
		return "";
	}

}
