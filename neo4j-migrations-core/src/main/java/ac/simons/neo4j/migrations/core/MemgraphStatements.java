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
import java.util.Map;
import java.util.Optional;
import java.util.Set;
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

	private static final String MEMGRAPH_CODE_PREFIX = "Memgraph.";

	private static final Set<String> ALREADY_EXISTS_CODES = Set.of("IndexAlreadyExists", "ConstraintAlreadyExists");

	private static final Set<String> DOES_NOT_EXIST_CODES = Set.of("IndexDoesNotExist", "ConstraintDoesNotExist");

	private static final String CREATE_ERROR_TITLE_PREFIX = "Error while creating";

	private static final String ALREADY_EXISTS_SUFFIX = " already exists.";

	private static final String MULTICOMMAND_SUFFIX = " is not allowed in multicommand transactions";

	private MemgraphStatements() {
	}

	/**
	 * Index and constraint statements: a form {@link MemgraphDdl} knows. Memgraph runs
	 * them only in auto-commit transactions; it refuses the others in a transaction.
	 * @param statement the statement
	 * @return true for an index or constraint statement
	 */
	static boolean isSchema(String statement) {
		return MemgraphDdl.parse(statement).isPresent();
	}

	static boolean isBatched(String statement) {
		return DefaultCypherResource.getTransactionMode(statement) == DefaultCypherResource.TransactionMode.IMPLICIT;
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
			Optional<MemgraphDdl> ddl = MemgraphDdl.parse(statement);
			if (ddl.map(MemgraphDdl::ifNotExists).orElse(false)) {
				return Duplicate.NO_OP;
			}
			return ddl.map(MemgraphDdl::neo4jForm).orElse(false) ? Duplicate.FAIL : Duplicate.WARN;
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

	// Neo4j forms Memgraph refuses, with what to write instead; NODE KEY before KEY.
	private static final List<Map.Entry<Pattern, String>> NEO4J_ONLY_FORMS = List.of(Map.entry(
			Pattern.compile("(?i)\\bIS NODE KEY$"),
			"Memgraph has no node key constraint: write a unique constraint on the properties and an IS NOT NULL constraint for each property."),
			Map.entry(Pattern.compile("(?i)\\bIS (?:REL(?:ATIONSHIP)? )?KEY$"),
					"Memgraph has no key constraint: write a unique constraint on the properties and an IS NOT NULL constraint for each property."),
			Map.entry(Pattern.compile("(?i)\\bREQUIRE\\(.*\\)IS NOT NULL$"),
					"Memgraph takes an existence constraint on one property without parentheses: REQUIRE n.p IS NOT NULL."),
			Map.entry(Pattern.compile("(?i)\\bOPTIONS\\{"), "Memgraph takes no OPTIONS clause: remove it."),
			Map.entry(Pattern.compile("(?i)^CALL db\\.awaitIndexes\\("),
					"Memgraph builds an index before CREATE INDEX returns, so there is nothing to await: remove the call."));

	/**
	 * Says what to write instead of a Neo4j form Memgraph refuses.
	 * @param statement the statement Memgraph refused
	 * @return the hint, or empty when the statement has no known Neo4j-only form
	 */
	static Optional<String> neo4jOnlyHint(String statement) {
		String canonical = MemgraphDdl.canonical(statement);
		return NEO4J_ONLY_FORMS.stream()
			.filter(form -> form.getKey().matcher(canonical).find())
			.map(Map.Entry::getValue)
			.findFirst();
	}

	/**
	 * Adds a line on what to write instead when the failed statement is a Neo4j form
	 * Memgraph refuses.
	 * @param subject the migration or callback
	 * @param number the number of the failed statement
	 * @param statement the failed statement
	 * @param ex the error Memgraph gave
	 * @return the error with the hint, or {@code ex} itself
	 */
	static RuntimeException withNeo4jOnlyHint(Subject subject, int number, String statement, Neo4jException ex) {
		return neo4jOnlyHint(statement)
			.<RuntimeException>map(
					hint -> new MemgraphScriptException(causeLine(subject, number, ex) + "\n" + hint, ex))
			.orElse(ex);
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
				"%s, statement %d: %s already exists and the statement has no IF NOT EXISTS. It may be left over from an earlier run of %s (tool killed, history write failed, or its history entry deleted); drop every index and constraint of %s that already exists, then run migrate again.",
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
	 * @param failed the number of the failed statement
	 * @param revert what the revert did and saw
	 * @return the message
	 */
	static String revertReport(Subject subject, String causeLine, int failed, Revert revert) {
		String kind = subject.kind();
		List<String> lines = new ArrayList<>();
		lines.add(causeLine);
		if (failed > 1) {
			lines.add(switch (failed) {
				case 2 -> "Statement 1 ran before statement 2 failed.";
				case 3 -> "Statements 1 and 2 ran before statement 3 failed.";
				default -> String.format("Statements 1 to %d ran before statement %d failed.", failed - 1, failed);
			});
		}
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
