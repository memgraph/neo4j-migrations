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

import java.time.Duration;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.logging.Level;

import ac.simons.neo4j.migrations.core.internal.Neo4jVersionComparator;
import ac.simons.neo4j.migrations.core.refactorings.Counters;
import org.jspecify.annotations.Nullable;
import org.neo4j.driver.Session;
import org.neo4j.driver.exceptions.ClientException;
import org.neo4j.driver.exceptions.Neo4jException;
import org.neo4j.driver.exceptions.TransientException;
import org.neo4j.driver.summary.SummaryCounters;

/**
 * Some utilities to deal with Neo4j quirks. Stay away, here be dragons.
 *
 * @author Michael J. Simons
 * @since 1.4.0
 */
final class HBD {

	/**
	 * How long a statement waits for storage access before its error is thrown.
	 */
	static final Duration STORAGE_ACCESS_MAX_WAIT = Duration.ofSeconds(30);

	private HBD() {
	}

	static final String MEMGRAPH_PREFIX = "Memgraph/";

	static boolean isMemgraph(ConnectionDetails connectionDetails) {
		return connectionDetails.getServerVersion() != null
				&& connectionDetails.getServerVersion().startsWith(MEMGRAPH_PREFIX);
	}

	/**
	 * The edition of a Memgraph server: {@code enterprise} when {@code SHOW LICENSE INFO}
	 * reports a valid license, else {@code community}. Memgraph's
	 * {@code dbms.components()} always answers {@code community}. Only the
	 * {@code is_valid} row is read: the result also holds the license key.
	 * @param session a session for auto-commit queries
	 * @return the edition
	 */
	static String memgraphEdition(Session session) {
		try {
			boolean valid = session.run("SHOW LICENSE INFO")
				.stream()
				.filter(r -> "is_valid".equals(r.get(0).asString()))
				.anyMatch(r -> r.get(1).asBoolean(false));
			return valid ? "enterprise" : "community";
		}
		catch (Neo4jException ex) {
			// A build without license support.
			return "community";
		}
	}

	/**
	 * Memgraph rejects schema, trigger, enum, TTL and similar statements in explicit
	 * transactions before it executes them, so such a statement can be retried in an
	 * auto-commit transaction.
	 * @param ex the exception to check
	 * @return {@literal true} if Memgraph refused the statement only because it ran in an
	 * explicit transaction
	 */
	static boolean isMemgraphAutoCommitOnly(Neo4jException ex) {
		return ex.code() != null && ex.code().startsWith("Memgraph.") && ex.getMessage() != null
				&& ex.getMessage().contains("is not allowed in multicommand transactions");
	}

	/**
	 * Runs a single schema statement: in a transaction function on Neo4j, in an
	 * auto-commit transaction on Memgraph.
	 * @param connectionDetails the connection details, to tell Memgraph from Neo4j
	 * @param session the session to run the statement in
	 * @param statement the schema statement
	 * @return the counters of the statement
	 */
	static SummaryCounters runSchemaStatement(ConnectionDetails connectionDetails, Session session, String statement) {
		if (isMemgraph(connectionDetails)) {
			return retryOnMemgraphStorageAccess(() -> session.run(statement).consume().counters());
		}
		return session.executeWrite(tx -> tx.run(statement).consume().counters());
	}

	/**
	 * Memgraph refuses a schema statement with a transient error, before running it, when
	 * it cannot get storage access within {@code storage.access_timeout_sec}. Transaction
	 * functions retry this on their own; auto-commit statements must retry here.
	 * @param <T> the result type
	 * @param work the auto-commit statement
	 * @return the result of the statement
	 */
	static <T> T retryOnMemgraphStorageAccess(Supplier<T> work) {
		return retryOnMemgraphStorageAccess(work, STORAGE_ACCESS_MAX_WAIT);
	}

	static <T> T retryOnMemgraphStorageAccess(Supplier<T> work, Duration maxWait) {
		long deadline = System.nanoTime() + maxWait.toNanos();
		long delay = 100;
		while (true) {
			try {
				return work.get();
			}
			catch (TransientException ex) {
				boolean noAccess = ex.getMessage() != null && ex.getMessage().contains("access to the storage");
				if (!noAccess || System.nanoTime() > deadline) {
					throw ex;
				}
				Migrations.LOGGER.log(Level.FINE, "Waiting for storage access: {0}", ex.getMessage());
				try {
					Thread.sleep(delay);
				}
				catch (InterruptedException ie) {
					Thread.currentThread().interrupt();
					throw ex;
				}
				delay = Math.min(delay * 2, 2000);
			}
		}
	}

	static boolean is4xSeries(ConnectionDetails connectionDetails) {
		return connectionDetails.getServerVersion() != null
				&& connectionDetails.getServerVersion().replaceFirst("(?i)^Neo4j/", "").matches("^4\\.?.*");
	}

	static boolean is44OrHigher(ConnectionDetails connectionDetails) {

		if (connectionDetails.getServerVersion() == null) {
			return false;
		}
		if (isMemgraph(connectionDetails)) {
			return true;
		}

		Neo4jVersionComparator versionComparator = new Neo4jVersionComparator();
		return versionComparator.compare(connectionDetails.getServerVersion(), "4.4") >= 0;
	}

	// Memgraph runs even CREATE ... IF NOT EXISTS only when no other transaction is open;
	// SHOW INDEX INFO and SHOW CONSTRAINT INFO need no such wait.
	private static boolean memgraphHasObject(Session session, String statement) {
		return MemgraphDdl.parse(statement)
			.filter(ddl -> !ddl.drop())
			.map(ddl -> MemgraphSchema.snapshot(session).stream().anyMatch(ddl::matches))
			.orElse(false);
	}

	static Integer silentCreateConstraintOrIndex(ConnectionDetails connectionDetails, Session session, String statement,
			@Nullable String name, Supplier<String> failureMessage) {

		String finalStatement;
		String replacement = "";
		if ((is4xSeries(connectionDetails) || Neo4jVersion.of(connectionDetails.getServerVersion()).is5OrHigher())
				&& name != null && !name.trim().isEmpty()) {
			replacement = name.trim() + " ";
		}
		finalStatement = statement.replace("$name ", replacement);
		if (isMemgraph(connectionDetails) && memgraphHasObject(session, finalStatement)) {
			return 0;
		}

		try {
			return runSchemaStatement(connectionDetails, session, finalStatement).constraintsAdded();
		}
		catch (Neo4jException ex) {
			var expectedMessages = Set.of("Invalid constraint syntax, ON and ASSERT should not be used",
					"Invalid input 'ON'", "Invalid input '(': expected 'IF NOT EXISTS' or 'FOR'");
			if (Neo4jCodes.SYNTAX_ERROR.equals(ex.code()) && ex.getMessage() != null
					&& expectedMessages.stream().anyMatch(m -> ex.getMessage().startsWith(m))) {
				// This should by all means not happen, since this method is used outside
				// testing only with proper rendered constraints
				return silentCreateConstraintOrIndex(connectionDetails, session,
						statement.replaceAll("(?i) ON ", " FOR ").replaceAll("(?i) ASSERT ", " REQUIRE "), name,
						failureMessage);
			}
			if (!Neo4jCodes.CODES_FOR_EXISTING_CONSTRAINT.contains(ex.code())) {
				throw new MigrationsException(failureMessage.get(), ex);
			}
		}

		return 0;
	}

	static Integer silentDropConstraint(ConnectionDetails connectionDetails, Session session, String statement,
			@Nullable String name) {

		String finalStatement;
		if ((is4xSeries(connectionDetails) || Neo4jVersion.of(connectionDetails.getServerVersion()).is5OrHigher())
				&& name != null && !name.trim().isEmpty()) {
			finalStatement = "DROP CONSTRAINT " + name.trim();
		}
		else {
			finalStatement = statement;
		}

		try {
			return runSchemaStatement(connectionDetails, session, finalStatement).constraintsRemoved();
		}
		catch (Neo4jException ex) {
			if (!Neo4jCodes.CONSTRAINT_DROP_FAILED.equals(ex.code())) {
				throw new MigrationsException("Could not remove locks", ex);
			}
		}

		return 0;
	}

	static boolean constraintWithNameAlreadyExists(MigrationsException e) {
		return e != null && e.getCause() instanceof ClientException ce
				&& Neo4jCodes.CONSTRAINT_WITH_NAME_ALREADY_EXISTS_CODE.equals(ce.code());
	}

	/**
	 * Checks whether the constraint creation might have failed because wrong edition.
	 * @param rawException the exception to check for specific indicators that the wrong
	 * edition has been used
	 * @param connectionDetails the connection details being used
	 * @return {@literal true} when we are relatively sure that a constraint couldn't be
	 * created due to the wrong edition being used
	 */
	static boolean constraintProbablyRequiredEnterpriseEdition(Exception rawException,
			ConnectionDetails connectionDetails) {

		Neo4jException e;
		if (rawException instanceof Neo4jException ne) {
			e = ne;
		}
		else if (rawException.getCause() instanceof Neo4jException ne) {
			e = ne;
		}
		else {
			return false;
		}

		if (!Neo4jCodes.CONSTRAINT_CREATION_FAILED.equals(e.code())) {
			return false;
		}

		if (Neo4jEdition.of(connectionDetails.getServerEdition()) == Neo4jEdition.ENTERPRISE) {
			return false;
		}

		return Objects.requireNonNullElse(e.getMessage(), "")
			.toLowerCase(Locale.ROOT)
			.contains("constraint requires Neo4j Enterprise Edition".toLowerCase(Locale.ROOT));
	}

	/**
	 * This will call {@code db.awaitIndexes()} if the result summary from any previous
	 * statement indicates that indexes or constraints have been added.
	 * @param session the session to wait in
	 * @param counters relevant counters from one or more queries
	 */
	static void vladimirAndEstragonMayWait(Session session, Counters counters) {

		if (counters.indexesAdded() == 0 && counters.constraintsAdded() == 0) {
			return;
		}

		Migrations.LOGGER.log(Level.FINE, "Waiting for new indexes to come online.");
		session.run("CALL db.awaitIndexes()").consume();
		Migrations.LOGGER.log(Level.FINE, "Done.");
	}

}
