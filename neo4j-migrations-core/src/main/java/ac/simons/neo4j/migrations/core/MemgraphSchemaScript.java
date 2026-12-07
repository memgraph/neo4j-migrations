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
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Stream;

import ac.simons.neo4j.migrations.core.MemgraphStatements.Duplicate;
import ac.simons.neo4j.migrations.core.MigrationsConfig.CypherVersion;
import org.jspecify.annotations.Nullable;
import org.neo4j.driver.Session;
import org.neo4j.driver.TransactionConfig;
import org.neo4j.driver.exceptions.Neo4jException;
import org.neo4j.driver.summary.Notification;
import org.neo4j.driver.summary.ResultSummary;

/**
 * Memgraph, PER_MIGRATION, phase 2: one script with schema statements. Schema
 * statements run in auto-commit, every other statement in a read transaction, so a
 * data write is refused before it runs.
 */
final class MemgraphSchemaScript {

	private static final Logger LOGGER = Logger.getLogger(MemgraphSchemaScript.class.getName());

	private final MemgraphStatements.Subject subject;

	private final Session session;

	private final TransactionConfig transactionConfig;

	private final CypherVersion cypherVersion;

	private final Duration maxWait;

	// Revert state of the one execute() call: snapshots, created objects, foreign drops.
	private final List<SchemaObject> created = new ArrayList<>();

	private final Set<SchemaObject> foreignDrops = new LinkedHashSet<>();

	private @Nullable Set<SchemaObject> last;

	private Set<SchemaObject> before = Set.of();

	private boolean readSinceSnapshot;

	private boolean inSchemaStatement;

	private boolean alreadyExists;

	private int current;

	MemgraphSchemaScript(MemgraphStatements.Subject subject, Session session, TransactionConfig transactionConfig,
			CypherVersion cypherVersion) {
		this(subject, session, transactionConfig, cypherVersion, HBD.STORAGE_ACCESS_MAX_WAIT);
	}

	MemgraphSchemaScript(MemgraphStatements.Subject subject, Session session, TransactionConfig transactionConfig,
			CypherVersion cypherVersion, Duration maxWait) {
		this.subject = subject;
		this.session = session;
		this.transactionConfig = transactionConfig;
		this.cypherVersion = cypherVersion;
		this.maxWait = maxWait;
	}

	/**
	 * Runs the script. On a failure, drops the objects its schema statements created, in
	 * reverse order, and throws one error that names what was dropped and what was not.
	 * @param statements the statements of the script
	 * @return the number of statements
	 */
	int execute(List<String> statements) {
		try {
			return runStatements(statements);
		}
		catch (RuntimeException ex) {
			throw revert(ex);
		}
	}

	private int runStatements(List<String> statements) {

		boolean hasSchema = statements.stream().anyMatch(MemgraphStatements::isSchema);
		// Leading statements Memgraph runs only on their own (trigger, enum, TTL, ...);
		// allowed only when the whole script consists of them.
		List<Integer> memgraphOnly = new ArrayList<>();
		for (int i = 0; i < statements.size(); ++i) {
			String statement = statements.get(i);
			int number = i + 1;
			this.current = number;
			if (MemgraphStatements.isSchema(statement)) {
				runSchemaStatement(number, statement);
				continue;
			}
			this.readSinceSnapshot = true;
			try {
				this.session.executeRead(t -> DefaultCypherResource.run(this.cypherVersion, t, statement),
						this.transactionConfig);
			}
			catch (Neo4jException ex) {
				boolean schemaRejection = MemgraphStatements.isSchemaRejection(ex);
				boolean memgraphOnlyRejection = HBD.isMemgraphAutoCommitOnly(ex) && !schemaRejection;
				if (memgraphOnlyRejection && !hasSchema && memgraphOnly.size() == i) {
					memgraphOnly.add(number);
					continue;
				}
				if (!memgraphOnly.isEmpty()) {
					throw new MemgraphScriptException(MemgraphStatements.memgraphOnly(this.subject, memgraphOnly.get(0)),
							ex);
				}
				if (schemaRejection) {
					hasSchema = true;
					runSchemaStatement(number, statement);
					continue;
				}
				if (memgraphOnlyRejection) {
					throw new MemgraphScriptException(MemgraphStatements.memgraphOnly(this.subject, number), ex);
				}
				if (MemgraphStatements.isReadModeRefusal(ex)) {
					throw new MemgraphScriptException(MemgraphStatements.mixesSchemaAndData(this.subject, number), ex);
				}
				throw ex;
			}
			if (!memgraphOnly.isEmpty()) {
				throw new MemgraphScriptException(MemgraphStatements.memgraphOnly(this.subject, memgraphOnly.get(0)));
			}
		}
		for (int number : memgraphOnly) {
			HBD.retryOnMemgraphStorageAccess(
					() -> DefaultCypherResource.run(this.cypherVersion, this.session, statements.get(number - 1)),
					this.maxWait);
		}
		return statements.size();
	}

	/**
	 * Runs one schema statement between two schema snapshots. A new snapshot before it is
	 * needed only when another statement ran since the last one: another session can
	 * change the schema only while this one runs no statement.
	 */
	@SuppressWarnings("deprecation")
	private void runSchemaStatement(int number, String statement) {
		Set<SchemaObject> snapshot = this.last;
		if (snapshot == null || this.readSinceSnapshot) {
			snapshot = takeSnapshot();
		}
		this.before = snapshot;
		this.inSchemaStatement = true;
		this.alreadyExists = false;
		ResultSummary summary = HBD.retryOnMemgraphStorageAccess(
				() -> DefaultCypherResource.runForSummary(this.cypherVersion, this.session, statement), this.maxWait);
		for (Notification notification : summary.notifications()) {
			String title = notification.title();
			Duplicate duplicate = MemgraphStatements.checkNotification(statement, notification.code(), title);
			this.alreadyExists |= duplicate == Duplicate.FAIL || duplicate == Duplicate.WARN
					|| duplicate == Duplicate.NO_OP;
			switch (duplicate) {
				case FAIL -> throw new MemgraphScriptException(MemgraphStatements.alreadyExists(this.subject, number, title));
				case ERROR ->
					throw new MemgraphScriptException(MemgraphStatements.createFailed(this.subject, number, title));
				case WARN ->
					LOGGER.log(Level.WARNING, MemgraphStatements.alreadyExistsWarning(this.subject, number, title));
				case NO_OP, NONE -> {
				}
			}
		}
		afterSchemaStatement(takeSnapshot());
	}

	// Snapshot S(i) after statement i: what appeared since the snapshot before it was
	// created by it, unless it reported AlreadyExists (D2).
	private void afterSchemaStatement(Set<SchemaObject> after) {
		if (!this.alreadyExists) {
			this.created.addAll(MemgraphSchema.minus(after, this.before));
		}
		this.inSchemaStatement = false;
	}

	// Objects missing from a new snapshot were dropped by another session: migrations
	// never drop (D5).
	private Set<SchemaObject> takeSnapshot() {
		Set<SchemaObject> snapshot = MemgraphSchema.snapshot(this.session);
		if (this.last != null) {
			this.foreignDrops.addAll(MemgraphSchema.minus(this.last, snapshot));
		}
		this.last = snapshot;
		this.readSinceSnapshot = false;
		return snapshot;
	}

	private RuntimeException revert(RuntimeException cause) {
		if (this.last == null) {
			return cause;
		}
		Set<SchemaObject> end;
		try {
			// The failed statement can have committed before its error arrived.
			end = takeSnapshot();
			if (this.inSchemaStatement) {
				afterSchemaStatement(end);
			}
		}
		catch (RuntimeException ex) {
			cause.addSuppressed(ex);
			return cause;
		}
		List<String> dropped = new ArrayList<>();
		List<MemgraphStatements.FailedDrop> failedDrops = new ArrayList<>();
		List<String> leftovers = new ArrayList<>();
		List<SchemaObject> toDrop = new ArrayList<>(this.created);
		Collections.reverse(toDrop);
		for (SchemaObject object : toDrop) {
			if (!end.contains(object)) {
				continue;
			}
			Optional<String> drop = object.renderDrop();
			if (drop.isEmpty()) {
				leftovers.add(object.describe());
				continue;
			}
			try {
				HBD.retryOnMemgraphStorageAccess(() -> this.session.run(drop.get()).consume(), this.maxWait);
				dropped.add(object.describe());
			}
			catch (Neo4jException ex) {
				failedDrops.add(new MemgraphStatements.FailedDrop(drop.get(), String.valueOf(ex.getMessage())));
			}
		}
		List<String> foreign = Stream.concat(this.foreignDrops.stream(), this.created.stream())
			.filter(o -> !end.contains(o))
			.distinct()
			.map(SchemaObject::describe)
			.toList();
		if (dropped.isEmpty() && failedDrops.isEmpty() && leftovers.isEmpty() && foreign.isEmpty()) {
			return cause;
		}
		return new MemgraphScriptException(
				MemgraphStatements.revertReport(this.subject,
						MemgraphStatements.causeLine(this.subject, this.current, cause), dropped, failedDrops,
						leftovers, foreign),
				cause);
	}

}
