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
 * Memgraph, PER_MIGRATION, phase 2: one script with schema statements. Schema statements
 * run in auto-commit, every other statement in a read transaction, so a data write is
 * refused before it runs.
 *
 * @author Memgraph Team
 */
final class MemgraphSchemaScript {

	private static final Logger LOGGER = Logger.getLogger(MemgraphSchemaScript.class.getName());

	private final MemgraphStatements.Subject subject;

	private final Session session;

	private final TransactionConfig transactionConfig;

	private final CypherVersion cypherVersion;

	private final Duration maxWait;

	// Revert state of the one execute() call: snapshots, created objects, own and foreign
	// drops.
	private final Set<SchemaObject> created = new LinkedHashSet<>();

	private final Set<SchemaObject> ownDrops = new LinkedHashSet<>();

	private final Set<SchemaObject> foreignDrops = new LinkedHashSet<>();

	// New objects after a successful CREATE that the statement does not name and that are
	// not the only new object: the statement's own or another session's.
	private final List<String> unattributed = new ArrayList<>();

	private Set<SchemaObject> initial = Set.of();

	private @Nullable Set<SchemaObject> last;

	private Set<SchemaObject> before = Set.of();

	private String schemaStatement = "";

	private boolean readSinceSnapshot;

	private boolean inSchemaStatement;

	// The statement reported that it changed nothing: AlreadyExists on a CREATE,
	// DoesNotExist on a DROP.
	private boolean noEffect;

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
				// A read transaction rejects writes, so it stays one even where the
				// tool's own reads run on main.
				Session reads = (this.session instanceof DefaultMigrationContext.ReadsOnWriterSession wrapped)
						? wrapped.original() : this.session;
				reads.executeRead(t -> DefaultCypherResource.run(this.cypherVersion, t, statement),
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
					// Any other error (a parse error) is the statement's own; nothing ran
					// yet.
					if (!(schemaRejection || MemgraphStatements.isReadModeRefusal(ex))) {
						throw ex;
					}
					throw new MemgraphScriptException(
							MemgraphStatements.memgraphOnly(this.subject, memgraphOnly.get(0)), ex);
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
		List<String> committed = new ArrayList<>();
		for (int number : memgraphOnly) {
			this.current = number;
			try {
				HBD.retryOnMemgraphStorageAccess(
						() -> DefaultCypherResource.run(this.cypherVersion, this.session, statements.get(number - 1)),
						this.maxWait);
			}
			catch (RuntimeException ex) {
				if (committed.isEmpty()) {
					throw ex;
				}
				throw new MemgraphScriptException(MemgraphStatements.revertReport(this.subject,
						MemgraphStatements.causeLine(this.subject, number, ex), new MemgraphStatements.Revert(List.of(),
								List.of(), List.of(), List.of(), committed, List.of(), List.of(), List.of())),
						ex);
			}
			committed.add("statement " + number);
		}
		return statements.size();
	}

	/**
	 * Runs one schema statement between two schema snapshots. The snapshot after the
	 * previous schema statement is the one before this statement unless another statement
	 * ran since or this one is a DROP. Only the object the statement names counts as its
	 * own; another session's change between the two snapshots counts as that session's.
	 * @param number the number of the statement in the script
	 * @param statement the schema statement
	 */
	@SuppressWarnings("deprecation")
	private void runSchemaStatement(int number, String statement) {
		Set<SchemaObject> snapshot = this.last;
		if (snapshot == null || this.readSinceSnapshot || MemgraphStatements.isDrop(statement)) {
			snapshot = takeSnapshot();
		}
		this.before = snapshot;
		this.schemaStatement = statement;
		this.inSchemaStatement = true;
		this.noEffect = false;
		ResultSummary summary = HBD.retryOnMemgraphStorageAccess(
				() -> DefaultCypherResource.runForSummary(this.cypherVersion, this.session, statement), this.maxWait);
		List<String> warnings = new ArrayList<>();
		for (Notification notification : summary.notifications()) {
			String title = notification.title();
			Duplicate duplicate = MemgraphStatements.checkNotification(statement, notification.code(), title);
			this.noEffect |= duplicate == Duplicate.FAIL || duplicate == Duplicate.WARN || duplicate == Duplicate.NO_OP
					|| MemgraphStatements.isDoesNotExist(notification.code());
			switch (duplicate) {
				case FAIL ->
					throw new MemgraphScriptException(MemgraphStatements.alreadyExists(this.subject, number, title));
				case ERROR ->
					throw new MemgraphScriptException(MemgraphStatements.createFailed(this.subject, number, title));
				case WARN -> warnings.add(MemgraphStatements.alreadyExistsWarning(this.subject, number, title));
				case NO_OP, NONE -> {
				}
			}
		}
		Set<SchemaObject> after = takeSnapshot();
		afterSchemaStatement(after, true);
		checkNameInUse(number, statement, after);
		warnings.forEach(w -> LOGGER.log(Level.WARNING, w));
	}

	// Memgraph answers CREATE TEXT INDEX with a name another index holds with
	// IndexAlreadyExists and creates nothing: no object the statement names exists.
	private void checkNameInUse(int number, String statement, Set<SchemaObject> after) {
		Optional<MemgraphStatements.Target> target = MemgraphStatements.target(statement);
		if (!this.noEffect || target.isEmpty() || target.get().name() == null
				|| !target.get().keywords().contains("TEXT") || MemgraphStatements.isDrop(statement)
				|| after.stream().anyMatch(o -> o.matches(target.get()))) {
			return;
		}
		String name = target.get().name();
		String holder = after.stream()
			.filter(o -> name.equals(o.name()))
			.map(SchemaObject::describe)
			.findFirst()
			.orElse(null);
		throw new MemgraphScriptException(MemgraphStatements.nameInUse(this.subject, number, name, holder));
	}

	// Snapshot S(i) after statement i. Of what appeared, it created the object it names,
	// unless it reported AlreadyExists (D2) or is a DROP; of what vanished, a DROP
	// dropped
	// the object it names. Everything else is another session's.
	private void afterSchemaStatement(Set<SchemaObject> after, boolean succeeded) {
		List<SchemaObject> appeared = MemgraphSchema.minus(after, this.before);
		List<SchemaObject> vanished = MemgraphSchema.minus(this.before, after);
		boolean drop = MemgraphStatements.isDrop(this.schemaStatement);
		appeared.forEach(this.ownDrops::remove);
		if (!this.noEffect && !drop) {
			List<SchemaObject> own = named(appeared, succeeded);
			this.created.addAll(own);
			if (own.isEmpty() && succeeded && !appeared.isEmpty()) {
				appeared.stream().map(SchemaObject::describe).forEach(this.unattributed::add);
			}
		}
		// A DROP that found nothing dropped nothing; a failed DROP can have committed
		// before its error, so it owns the object it names (also one another session
		// dropped in that window: the commit-then-error case is the likelier one).
		List<SchemaObject> dropped = (drop && !this.noEffect) ? droppedBy(vanished, succeeded) : List.of();
		this.ownDrops.addAll(dropped);
		vanished.stream().filter(o -> !dropped.contains(o)).forEach(this.foreignDrops::add);
		this.inSchemaStatement = false;
	}

	// DROP ALL INDEXES or DROP ALL CONSTRAINTS names every object of its family.
	private List<SchemaObject> droppedBy(List<SchemaObject> vanished, boolean succeeded) {
		return MemgraphStatements.dropAll(this.schemaStatement)
			.map(family -> vanished.stream()
				.filter(o -> o.isConstraint() == (family == MemgraphStatements.DropAll.CONSTRAINTS))
				.toList())
			.orElseGet(() -> named(vanished, succeeded));
	}

	// The objects the current statement names. When it names none of them, a statement
	// that
	// succeeded and changed exactly one object changed that one.
	private List<SchemaObject> named(List<SchemaObject> changed, boolean succeeded) {
		Optional<MemgraphStatements.Target> target = MemgraphStatements.target(this.schemaStatement);
		List<SchemaObject> named = target.map(t -> changed.stream().filter(o -> o.matches(t)).toList())
			.orElse(List.of());
		if (!named.isEmpty()) {
			return named;
		}
		return (succeeded && changed.size() == 1) ? changed : List.of();
	}

	// Outside a schema statement, an object missing from a new snapshot was dropped by
	// another session; inside one, afterSchemaStatement decides.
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
		List<String> notes = new ArrayList<>();
		boolean failedInSchemaStatement = this.inSchemaStatement;
		Set<SchemaObject> end;
		try {
			// The failed statement can have committed before its error arrived.
			end = takeSnapshot();
			if (this.inSchemaStatement) {
				afterSchemaStatement(end, false);
			}
		}
		catch (RuntimeException ex) {
			cause.addSuppressed(ex);
			end = this.last;
			notes.add(String.format(
					"Schema not read after statement %d (%s): the lines above reflect the schema before it%s",
					this.current, ex.getMessage(), failedInSchemaStatement
							? String.format("; objects statement %d created were not dropped.", this.current) : "."));
		}
		// Objects that existed before the script are never dropped (D5: drop only).
		Map<SchemaObject, String> sent = new LinkedHashMap<>();
		List<MemgraphStatements.FailedStatement> failed = new ArrayList<>();
		List<String> leftovers = new ArrayList<>();
		List<SchemaObject> toDrop = new ArrayList<>(this.created);
		Collections.reverse(toDrop);
		for (SchemaObject object : toDrop) {
			if (!end.contains(object) || this.initial.contains(object)) {
				continue;
			}
			Optional<String> drop = object.renderDrop(end);
			if (drop.isEmpty()) {
				leftovers.add(object.describe());
				continue;
			}
			try {
				HBD.retryOnMemgraphStorageAccess(() -> this.session.run(drop.get()).consume(), this.maxWait);
				sent.put(object, drop.get());
			}
			catch (Neo4jException ex) {
				failed.add(new MemgraphStatements.FailedStatement(drop.get(), String.valueOf(ex.getMessage())));
			}
		}
		// Objects that existed before the script and that it dropped are created again,
		// except kinds without a CREATE (vector indexes).
		Set<SchemaObject> endState = end;
		Map<SchemaObject, String> recreated = new LinkedHashMap<>();
		List<String> own = new ArrayList<>();
		for (SchemaObject object : this.ownDrops) {
			if (!this.initial.contains(object) || endState.contains(object)) {
				continue;
			}
			Optional<String> create = object.renderCreate();
			if (create.isEmpty()) {
				own.add(object.describe());
				continue;
			}
			try {
				HBD.retryOnMemgraphStorageAccess(() -> this.session.run(create.get()).consume(), this.maxWait);
				recreated.put(object, create.get());
			}
			catch (Neo4jException ex) {
				failed.add(new MemgraphStatements.FailedStatement(create.get(), String.valueOf(ex.getMessage())));
			}
		}
		checkReverted(sent, recreated, failed, notes, cause);
		List<String> foreign = Stream.concat(this.foreignDrops.stream(), this.created.stream())
			.filter(o -> !endState.contains(o) && !this.ownDrops.contains(o))
			.distinct()
			.map(SchemaObject::describe)
			.toList();
		if (!this.unattributed.isEmpty()) {
			notes.add("Created during the " + this.subject.kind()
					+ " and not dropped (the statement's or another session's): " + String.join(", ", this.unattributed)
					+ ".");
		}
		MemgraphStatements.Revert revert = new MemgraphStatements.Revert(
				sent.keySet().stream().map(SchemaObject::describe).toList(),
				recreated.keySet().stream().map(SchemaObject::describe).toList(), failed, leftovers, List.of(), own,
				foreign, notes);
		if (revert.isEmpty()) {
			return cause;
		}
		return new MemgraphScriptException(MemgraphStatements.revertReport(this.subject,
				MemgraphStatements.causeLine(this.subject, this.current, cause), revert), cause);
	}

	// Memgraph answers a DROP of a missing object and some failed CREATEs with a
	// notification, not an error: an object still present after its DROP, or missing
	// after
	// its CREATE, moves to the failed statements.
	private void checkReverted(Map<SchemaObject, String> sent, Map<SchemaObject, String> recreated,
			List<MemgraphStatements.FailedStatement> failed, List<String> notes, RuntimeException cause) {
		if (sent.isEmpty() && recreated.isEmpty()) {
			return;
		}
		Set<SchemaObject> after;
		try {
			after = MemgraphSchema.snapshot(this.session);
		}
		catch (RuntimeException ex) {
			cause.addSuppressed(ex);
			notes.add("Revert not confirmed: the schema could not be read after the revert (" + ex.getMessage() + ").");
			return;
		}
		sent.entrySet().removeIf(entry -> {
			if (!after.contains(entry.getKey())) {
				return false;
			}
			failed.add(new MemgraphStatements.FailedStatement(entry.getValue(), "still present after the DROP"));
			return true;
		});
		recreated.entrySet().removeIf(entry -> {
			if (after.contains(entry.getKey())) {
				return false;
			}
			failed.add(new MemgraphStatements.FailedStatement(entry.getValue(), "missing after the CREATE"));
			return true;
		});
	}

}
