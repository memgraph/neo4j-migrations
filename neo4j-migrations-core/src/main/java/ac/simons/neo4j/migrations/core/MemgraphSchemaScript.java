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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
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

	private final String version;

	private final Session session;

	private final TransactionConfig transactionConfig;

	private final CypherVersion cypherVersion;

	private final Duration maxWait;

	// Revert state of the one execute() call: snapshots, created objects, own and foreign drops.
	private final Set<SchemaObject> created = new LinkedHashSet<>();

	private final Set<SchemaObject> ownDrops = new LinkedHashSet<>();

	private final Set<SchemaObject> foreignDrops = new LinkedHashSet<>();

	private Set<SchemaObject> initial = Set.of();

	private @Nullable Set<SchemaObject> last;

	private Set<SchemaObject> before = Set.of();

	private boolean readSinceSnapshot;

	private boolean inSchemaStatement;

	private boolean alreadyExists;

	private int current;

	MemgraphSchemaScript(String version, Session session, TransactionConfig transactionConfig,
			CypherVersion cypherVersion) {
		this(version, session, transactionConfig, cypherVersion, HBD.STORAGE_ACCESS_MAX_WAIT);
	}

	MemgraphSchemaScript(String version, Session session, TransactionConfig transactionConfig,
			CypherVersion cypherVersion, Duration maxWait) {
		this.version = version;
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
					if (!(schemaRejection || memgraphOnlyRejection || MemgraphStatements.isReadModeRefusal(ex))) {
						throw ex;
					}
					throw new MemgraphScriptException(MemgraphStatements.memgraphOnly(this.version, memgraphOnly.get(0)),
							ex);
				}
				if (schemaRejection) {
					hasSchema = true;
					runSchemaStatement(number, statement);
					continue;
				}
				if (memgraphOnlyRejection) {
					throw new MemgraphScriptException(MemgraphStatements.memgraphOnly(this.version, number), ex);
				}
				if (MemgraphStatements.isReadModeRefusal(ex)) {
					throw new MemgraphScriptException(MemgraphStatements.mixesSchemaAndData(this.version, number), ex);
				}
				throw ex;
			}
			if (!memgraphOnly.isEmpty()) {
				throw new MemgraphScriptException(MemgraphStatements.memgraphOnly(this.version, memgraphOnly.get(0)));
			}
		}
		List<String> ran = new ArrayList<>();
		for (int number : memgraphOnly) {
			this.current = number;
			try {
				HBD.retryOnMemgraphStorageAccess(
						() -> DefaultCypherResource.run(this.cypherVersion, this.session, statements.get(number - 1)),
						this.maxWait);
			}
			catch (RuntimeException ex) {
				if (ran.isEmpty()) {
					throw ex;
				}
				throw new MemgraphScriptException(MemgraphStatements.revertReport(this.version,
						MemgraphStatements.causeLine(this.version, number, ex), List.of(), List.of(), ran, List.of()), ex);
			}
			ran.add("statement " + number);
		}
		return statements.size();
	}

	/**
	 * Runs one schema statement between two schema snapshots. The snapshot after the
	 * previous schema statement is the one before this statement unless another statement
	 * ran since. A change by another session between the two snapshots counts as this
	 * statement's (inherent in the snapshot diff).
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
				case FAIL -> throw new MemgraphScriptException(MemgraphStatements.alreadyExists(this.version, number, title));
				case ERROR ->
					throw new MemgraphScriptException(MemgraphStatements.createFailed(this.version, number, title));
				case WARN ->
					LOGGER.log(Level.WARNING, MemgraphStatements.alreadyExistsWarning(this.version, number, title));
				case NO_OP, NONE -> {
				}
			}
		}
		afterSchemaStatement(takeSnapshot());
	}

	// Snapshot S(i) after statement i: what appeared since the snapshot before it was
	// created by it, unless it reported AlreadyExists (D2); what vanished, it dropped.
	private void afterSchemaStatement(Set<SchemaObject> after) {
		if (!this.alreadyExists) {
			this.created.addAll(MemgraphSchema.minus(after, this.before));
		}
		this.ownDrops.addAll(MemgraphSchema.minus(this.before, after));
		this.inSchemaStatement = false;
	}

	// Outside a schema statement, an object missing from a new snapshot was dropped by
	// another session.
	private Set<SchemaObject> takeSnapshot() {
		Set<SchemaObject> snapshot = MemgraphSchema.snapshot(this.session);
		if (this.last == null) {
			this.initial = snapshot;
		}
		else if (!this.inSchemaStatement) {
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
		boolean endKnown = true;
		try {
			// The failed statement can have committed before its error arrived.
			end = takeSnapshot();
			if (this.inSchemaStatement) {
				afterSchemaStatement(end);
			}
		}
		catch (RuntimeException ex) {
			// Without an end snapshot, drop every created object the script did not drop.
			cause.addSuppressed(ex);
			end = new LinkedHashSet<>(this.created);
			end.removeAll(this.ownDrops);
			endKnown = false;
		}
		// Objects that existed before the script are never dropped (D5: drop only).
		Map<SchemaObject, String> sent = new LinkedHashMap<>();
		List<MemgraphStatements.FailedDrop> failedDrops = new ArrayList<>();
		List<String> leftovers = new ArrayList<>();
		List<SchemaObject> toDrop = new ArrayList<>(this.created);
		Collections.reverse(toDrop);
		for (SchemaObject object : toDrop) {
			if (!end.contains(object) || this.initial.contains(object)) {
				continue;
			}
			Optional<String> drop = object.renderDrop();
			if (drop.isEmpty()) {
				leftovers.add(object.describe());
				continue;
			}
			try {
				HBD.retryOnMemgraphStorageAccess(() -> this.session.run(drop.get()).consume(), this.maxWait);
				sent.put(object, drop.get());
			}
			catch (Neo4jException ex) {
				failedDrops.add(new MemgraphStatements.FailedDrop(drop.get(), String.valueOf(ex.getMessage())));
			}
		}
		checkDropped(sent, failedDrops, cause);
		List<String> dropped = sent.keySet().stream().map(SchemaObject::describe).toList();
		Set<SchemaObject> endState = end;
		List<String> own = !endKnown ? List.of()
				: this.ownDrops.stream()
					.filter(o -> this.initial.contains(o) && !endState.contains(o))
					.map(SchemaObject::describe)
					.toList();
		List<String> foreign = !endKnown ? List.of()
				: Stream.concat(this.foreignDrops.stream(), this.created.stream())
					.filter(o -> !endState.contains(o) && !this.ownDrops.contains(o))
					.distinct()
					.map(SchemaObject::describe)
					.toList();
		if (dropped.isEmpty() && failedDrops.isEmpty() && leftovers.isEmpty() && own.isEmpty() && foreign.isEmpty()) {
			return cause;
		}
		return new MemgraphScriptException(MemgraphStatements.revertReport(this.version,
				MemgraphStatements.causeLine(this.version, this.current, cause), dropped, failedDrops, leftovers, own,
				foreign), cause);
	}

	// Memgraph answers a DROP of a missing object with a notification, not an error: an
	// object still present after its DROP moves to the failed drops.
	private void checkDropped(Map<SchemaObject, String> sent, List<MemgraphStatements.FailedDrop> failedDrops,
			RuntimeException cause) {
		if (sent.isEmpty()) {
			return;
		}
		Set<SchemaObject> after;
		try {
			after = MemgraphSchema.snapshot(this.session);
		}
		catch (RuntimeException ex) {
			cause.addSuppressed(ex);
			return;
		}
		sent.entrySet().removeIf(entry -> {
			if (!after.contains(entry.getKey())) {
				return false;
			}
			failedDrops.add(new MemgraphStatements.FailedDrop(entry.getValue(), "still present after the DROP"));
			return true;
		});
	}

}
