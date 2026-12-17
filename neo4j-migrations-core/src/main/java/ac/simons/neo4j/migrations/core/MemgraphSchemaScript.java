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

	// New objects after a CREATE that the statement does not name: another session's.
	private final List<String> unattributed = new ArrayList<>();

	private final List<String> unrecognised = new ArrayList<>();

	private final List<String> unknownKinds = new ArrayList<>();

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
		catch (Neo4jException ex) {
			throw revert(withHint(statements, ex));
		}
		catch (RuntimeException ex) {
			throw revert(ex);
		}
	}

	private RuntimeException withHint(List<String> statements, Neo4jException ex) {
		return (this.current < 1) ? ex : MemgraphStatements.withNeo4jOnlyHint(this.subject, this.current,
				statements.get(this.current - 1), ex);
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
					// Any other error (a parse error) is the statement's own; nothing
					// ran.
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
						MemgraphStatements.causeLine(this.subject, number, ex), number,
						new MemgraphStatements.Revert(List.of(), List.of(), List.of(), List.of(), committed, List.of(),
								List.of(), List.of())),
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
		if (snapshot == null || this.readSinceSnapshot || MemgraphDdl.isDrop(statement)) {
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
		afterSchemaStatement(after);
		checkNameInUse(number, statement, after);
		warnings.forEach(w -> LOGGER.log(Level.WARNING, w));
	}

	// Memgraph answers CREATE TEXT INDEX with a name another index holds with
	// IndexAlreadyExists and creates nothing: no object the statement names exists.
	private void checkNameInUse(int number, String statement, Set<SchemaObject> after) {
		Optional<MemgraphDdl> ddl = MemgraphDdl.parse(statement);
		if (!this.noEffect || ddl.isEmpty() || ddl.get().drop() || ddl.get().name() == null
				|| !ddl.get().kinds().contains(SchemaObject.Kind.TEXT)
						&& !ddl.get().kinds().contains(SchemaObject.Kind.EDGE_TEXT)
				|| after.stream().anyMatch(ddl.get()::matches)) {
			return;
		}
		String name = ddl.get().name();
		String holder = after.stream()
			.filter(o -> name.equals(o.name()))
			.map(SchemaObject::describe)
			.findFirst()
			.orElse(null);
		throw new MemgraphScriptException(MemgraphStatements.nameInUse(this.subject, number, name, holder));
	}

	// Of what appeared since the last snapshot, a CREATE owns the objects it names unless
	// it was a no-op; of what vanished, a DROP owns them. The rest is another session's.
	private void afterSchemaStatement(Set<SchemaObject> after) {
		List<SchemaObject> appeared = MemgraphSchema.minus(after, this.before);
		List<SchemaObject> vanished = MemgraphSchema.minus(this.before, after);
		Optional<MemgraphDdl> ddl = MemgraphDdl.parse(this.schemaStatement);
		appeared.forEach(this.ownDrops::remove);
		this.inSchemaStatement = false;
		if (ddl.isEmpty()) {
			this.unrecognised.add(unrecognised(appeared, vanished, after));
			// Its report names them; they are no other session's.
			vanished.forEach(this.created::remove);
			return;
		}
		if (!this.noEffect && !ddl.get().drop()) {
			List<SchemaObject> own = appeared.stream().filter(ddl.get()::matches).toList();
			this.created.addAll(own);
			// A kind the tool does not know matches no statement.
			appeared.stream()
				.filter(o -> !own.contains(o))
				.forEach(o -> ((o.kind() == SchemaObject.Kind.UNKNOWN) ? this.unknownKinds : this.unattributed)
					.add(o.describe()));
		}
		// A DROP that found nothing dropped nothing; a failed DROP can have committed
		// before its error, so it owns the objects it names.
		List<SchemaObject> dropped = (ddl.get().drop() && !this.noEffect)
				? vanished.stream().filter(ddl.get()::matches).toList() : List.of();
		this.ownDrops.addAll(dropped);
		vanished.stream().filter(o -> !dropped.contains(o)).forEach(this.foreignDrops::add);
	}

	// A statement no form matches owns nothing: the report lists what changed while it
	// ran and the statements that undo each change.
	private String unrecognised(List<SchemaObject> appeared, List<SchemaObject> vanished, Set<SchemaObject> after) {
		List<String> changes = new ArrayList<>();
		// Only what the migration changed needs an undo: an object that existed before it
		// is back, one it created is gone.
		appeared.forEach(o -> changes.add("created " + o.describe() + (this.initial.contains(o)
				? " (existed before the " + this.subject.kind() + ")" : undo(o.renderDrop(after)))));
		vanished.forEach(o -> changes.add("dropped " + o.describe() + (this.initial.contains(o) ? undo(o.renderCreate())
				: " (did not exist before the " + this.subject.kind() + ")")));
		String head = String.format(
				"Statement %d is no index or constraint statement the tool knows, so the tool did not revert it.",
				this.current);
		if (changes.isEmpty()) {
			return head + " No schema change was seen while it ran.";
		}
		return head + " Changes seen while it ran (its own or another session's), to revert by hand: "
				+ String.join("; ", changes) + ".";
	}

	private static String undo(Optional<String> statement) {
		return statement.map(s -> " (undo: " + s + ")").orElse(" (no statement undoes it)");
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
				afterSchemaStatement(end);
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
		List<String> leftovers = new ArrayList<>(this.unknownKinds);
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
		notes.addAll(this.unrecognised);
		if (!this.unattributed.isEmpty()) {
			notes.add("Created by another session during the " + this.subject.kind() + ", not dropped: "
					+ String.join(", ", this.unattributed) + ".");
		}
		MemgraphStatements.Revert revert = new MemgraphStatements.Revert(
				sent.keySet().stream().map(SchemaObject::describe).toList(),
				recreated.keySet().stream().map(SchemaObject::describe).toList(), failed, leftovers, List.of(), own,
				foreign, notes);
		if (revert.isEmpty()) {
			return cause;
		}
		return new MemgraphScriptException(MemgraphStatements.revertReport(this.subject,
				MemgraphStatements.causeLine(this.subject, this.current, cause), this.current, revert), cause);
	}

	// Memgraph answers some failed revert statements with a notification, not an error:
	// an object still present after its DROP, or missing after its CREATE, failed.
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
