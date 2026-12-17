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
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Stream;

import ac.simons.neo4j.migrations.core.MigrationsConfig.CypherVersion;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.neo4j.driver.Record;
import org.neo4j.driver.Result;
import org.neo4j.driver.Session;
import org.neo4j.driver.TransactionCallback;
import org.neo4j.driver.TransactionConfig;
import org.neo4j.driver.TransactionContext;
import org.neo4j.driver.exceptions.ClientException;
import org.neo4j.driver.exceptions.ServiceUnavailableException;
import org.neo4j.driver.exceptions.TransientException;
import org.neo4j.driver.summary.Notification;
import org.neo4j.driver.summary.ResultSummary;
import org.neo4j.driver.summary.SummaryCounters;

import static ac.simons.neo4j.migrations.core.MemgraphSchemaTests.constraintRow;
import static ac.simons.neo4j.migrations.core.MemgraphSchemaTests.indexRow;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

@SuppressWarnings("deprecation")
class MemgraphSchemaScriptTests {

	private static final String NO_STORAGE_ACCESS = "Cannot get read-only access to the storage. Try stopping other parallel queries.";

	private static final Map<String, Object> INDEX_DP = indexRow("label+property", "D", List.of("p"));

	private static final Map<String, Object> INDEX_EP = indexRow("label+property", "E", List.of("p"));

	private static final Map<String, Object> INDEX_OTHER = indexRow("label+property", "Other", List.of("z"));

	private static final Map<String, Object> UNIQUE_KA = constraintRow("unique", "K", List.of("a"), "");

	private static final Map<String, Object> EXISTS_KB = constraintRow("exists", "K", "b", "");

	private static final Map<String, Object> VECTOR_EMB = indexRow("label+property_vector", ":E", "emb");

	private static final Map<String, Object> TEXT_OTHER = indexRow("label_text (name: txt)", "Other", List.of());

	private static final ClientException VIOLATION = new ClientException(
			"Memgraph.ClientError.MemgraphError.MemgraphError", "Unable to create unique constraint :Dup(u)");

	@Test
	void nonSchemaStatementStaysInAReadTransactionWhenReadsRunOnMain() {
		Fake fake = new Fake();
		fake.readsOnWriter = true;
		fake.ddl("CREATE INDEX FOR (n:D) ON (n.p)", f -> f.indexes.add(INDEX_DP));
		fake.read("MATCH (n:D) RETURN count(n)", f -> {
		});

		assertThat(fake.run("CREATE INDEX FOR (n:D) ON (n.p)", "MATCH (n:D) RETURN count(n)")).isNull();
		assertThat(fake.indexes).containsExactly(INDEX_DP);
	}

	@Test
	void revertDropsCreatedObjectsInReverseOrder() {
		Fake fake = new Fake();
		fake.ddl("CREATE INDEX FOR (n:D) ON (n.p)", f -> f.indexes.add(INDEX_DP));
		fake.ddl("CREATE CONSTRAINT FOR (n:K) REQUIRE n.b IS NOT NULL", f -> f.constraints.add(EXISTS_KB));
		fake.ddl("CREATE CONSTRAINT FOR (n:Dup) REQUIRE n.u IS UNIQUE", f -> {
			throw VIOLATION;
		});

		Throwable thrown = fake.execute("CREATE INDEX FOR (n:D) ON (n.p)",
				"CREATE CONSTRAINT FOR (n:K) REQUIRE n.b IS NOT NULL",
				"CREATE CONSTRAINT FOR (n:Dup) REQUIRE n.u IS UNIQUE");

		assertThat(fake.drops()).containsExactly("DROP CONSTRAINT ON (n:K) ASSERT EXISTS (n.b)", "DROP INDEX ON :D(p)");
		assertThat(fake.indexes).isEmpty();
		assertThat(fake.constraints).isEmpty();
		assertThat(thrown).isInstanceOf(MigrationsException.class).hasCause(VIOLATION).hasMessage("""
				Migration 001, statement 3: Unable to create unique constraint :Dup(u)
				Statements 1 and 2 ran before statement 3 failed.
				Revert: dropped existence constraint :K(b), index :D(p).
				No history entry was written for 001.""");
	}

	@Test
	void dropConstraintRetry() {
		Fake fake = new Fake();
		fake.ddl("CREATE CONSTRAINT FOR (n:K) REQUIRE n.a IS UNIQUE", f -> f.constraints.add(UNIQUE_KA));
		fake.ddl("CREATE CONSTRAINT FOR (n:Dup) REQUIRE n.u IS UNIQUE", f -> {
			throw VIOLATION;
		});
		int[] calls = { 0 };
		fake.ddl("DROP CONSTRAINT ON (n:K) ASSERT n.a IS UNIQUE", f -> {
			if (++calls[0] <= 2) {
				throw noStorageAccess();
			}
			f.constraints.remove(UNIQUE_KA);
		});

		Throwable thrown = fake.execute("CREATE CONSTRAINT FOR (n:K) REQUIRE n.a IS UNIQUE",
				"CREATE CONSTRAINT FOR (n:Dup) REQUIRE n.u IS UNIQUE");

		assertThat(calls[0]).isEqualTo(3);
		assertThat(fake.constraints).isEmpty();
		assertThat(thrown).hasMessage("""
				Migration 001, statement 2: Unable to create unique constraint :Dup(u)
				Statement 1 ran before statement 2 failed.
				Revert: dropped unique constraint :K(a).
				No history entry was written for 001.""");
	}

	@Test
	void dropConstraintRetryRunsOut() {
		Fake fake = new Fake();
		fake.ddl("CREATE CONSTRAINT FOR (n:K) REQUIRE n.a IS UNIQUE", f -> f.constraints.add(UNIQUE_KA));
		fake.ddl("CREATE CONSTRAINT FOR (n:K) REQUIRE n.b IS NOT NULL", f -> f.constraints.add(EXISTS_KB));
		fake.ddl("CREATE CONSTRAINT FOR (n:Dup) REQUIRE n.u IS UNIQUE", f -> {
			throw VIOLATION;
		});
		fake.ddl("DROP CONSTRAINT ON (n:K) ASSERT EXISTS (n.b)", f -> {
			throw noStorageAccess();
		});
		fake.ddl("DROP CONSTRAINT ON (n:K) ASSERT n.a IS UNIQUE", f -> f.constraints.remove(UNIQUE_KA));

		Throwable thrown = fake.execute("CREATE CONSTRAINT FOR (n:K) REQUIRE n.a IS UNIQUE",
				"CREATE CONSTRAINT FOR (n:K) REQUIRE n.b IS NOT NULL",
				"CREATE CONSTRAINT FOR (n:Dup) REQUIRE n.u IS UNIQUE");

		assertThat(fake.constraints).containsExactly(EXISTS_KB);
		assertThat(thrown).hasMessage("""
				Migration 001, statement 3: Unable to create unique constraint :Dup(u)
				Statements 1 and 2 ran before statement 3 failed.
				Revert: dropped unique constraint :K(a).
				Revert incomplete. Run these by hand before the next migrate:
				  DROP CONSTRAINT ON (n:K) ASSERT EXISTS (n.b);  (DROP failed: %s)
				No history entry was written for 001.""".formatted(NO_STORAGE_ACCESS));
	}

	@Test
	void failedStatementThatCommittedIsDropped() {
		Fake fake = new Fake();
		fake.ddl("CREATE INDEX FOR (n:D) ON (n.p)", f -> {
			f.indexes.add(INDEX_DP);
			throw new TransientException("Memgraph.TransientError.MemgraphError.MemgraphError", "connection lost");
		});

		Throwable thrown = fake.execute("CREATE INDEX FOR (n:D) ON (n.p)");

		assertThat(fake.indexes).isEmpty();
		assertThat(thrown).hasMessageContaining("Revert: dropped index :D(p).");
	}

	@Test
	void alreadyExistsStatementCreatedNothing() {
		Fake fake = new Fake();
		// Another session creates the index between the schema snapshot and the CREATE.
		fake.ddl("CREATE INDEX d_p IF NOT EXISTS FOR (n:D) ON (n.p)", f -> {
			f.indexes.add(INDEX_DP);
			f.notify("IndexAlreadyExists", "Index on label D on properties p already exists.");
		});
		fake.ddl("CREATE CONSTRAINT FOR (n:Dup) REQUIRE n.u IS UNIQUE", f -> {
			throw VIOLATION;
		});

		Throwable thrown = fake.execute("CREATE INDEX d_p IF NOT EXISTS FOR (n:D) ON (n.p)",
				"CREATE CONSTRAINT FOR (n:Dup) REQUIRE n.u IS UNIQUE");

		assertThat(fake.drops()).isEmpty();
		assertThat(fake.indexes).containsExactly(INDEX_DP);
		assertThat(thrown).isSameAs(VIOLATION);
	}

	@Test
	void foreignDropIsReportedNotRestored() {
		Fake fake = new Fake();
		fake.indexes.add(INDEX_OTHER);
		fake.ddl("CREATE INDEX FOR (n:D) ON (n.p)", f -> f.indexes.add(INDEX_DP));
		fake.read("MATCH (n:D) RETURN count(n)", f -> f.indexes.remove(INDEX_OTHER));
		fake.ddl("CREATE CONSTRAINT FOR (n:Dup) REQUIRE n.u IS UNIQUE", f -> {
			throw VIOLATION;
		});

		Throwable thrown = fake.execute("CREATE INDEX FOR (n:D) ON (n.p)", "MATCH (n:D) RETURN count(n)",
				"CREATE CONSTRAINT FOR (n:Dup) REQUIRE n.u IS UNIQUE");

		assertThat(fake.sent).noneMatch(q -> q.contains("Other"));
		assertThat(fake.indexes).isEmpty();
		assertThat(thrown).hasMessage("""
				Migration 001, statement 3: Unable to create unique constraint :Dup(u)
				Statements 1 and 2 ran before statement 3 failed.
				Revert: dropped index :D(p).
				Dropped by another session during the migration, not restored: index :Other(z).
				No history entry was written for 001.""");
	}

	@Test
	void createdObjectDroppedByAnotherSessionGetsNoDrop() {
		Fake fake = new Fake();
		fake.ddl("CREATE INDEX FOR (n:D) ON (n.p)", f -> f.indexes.add(INDEX_DP));
		fake.read("MATCH (n:D) RETURN count(n)", f -> f.indexes.remove(INDEX_DP));
		fake.ddl("CREATE CONSTRAINT FOR (n:Dup) REQUIRE n.u IS UNIQUE", f -> {
			throw VIOLATION;
		});

		Throwable thrown = fake.execute("CREATE INDEX FOR (n:D) ON (n.p)", "MATCH (n:D) RETURN count(n)",
				"CREATE CONSTRAINT FOR (n:Dup) REQUIRE n.u IS UNIQUE");

		assertThat(fake.drops()).isEmpty();
		assertThat(thrown).hasMessage("""
				Migration 001, statement 3: Unable to create unique constraint :Dup(u)
				Statements 1 and 2 ran before statement 3 failed.
				Revert: nothing to drop.
				Dropped by another session during the migration, not restored: index :D(p).
				No history entry was written for 001.""");
	}

	@Test
	void foreignCreateDuringAReadIsNotDropped() {
		Fake fake = new Fake();
		fake.ddl("CREATE INDEX FOR (n:D) ON (n.p)", f -> f.indexes.add(INDEX_DP));
		fake.read("MATCH (n:D) RETURN count(n)", f -> f.indexes.add(INDEX_OTHER));
		fake.ddl("CREATE INDEX FOR (n:E) ON (n.p)", f -> f.indexes.add(INDEX_EP));
		fake.ddl("CREATE CONSTRAINT FOR (n:Dup) REQUIRE n.u IS UNIQUE", f -> {
			throw VIOLATION;
		});

		fake.execute("CREATE INDEX FOR (n:D) ON (n.p)", "MATCH (n:D) RETURN count(n)",
				"CREATE INDEX FOR (n:E) ON (n.p)", "CREATE CONSTRAINT FOR (n:Dup) REQUIRE n.u IS UNIQUE");

		assertThat(fake.drops()).containsExactly("DROP INDEX ON :E(p)", "DROP INDEX ON :D(p)");
		assertThat(fake.indexes).containsExactly(INDEX_OTHER);
	}

	@Test
	void leftoverIsNamedNotDropped() {
		Fake fake = new Fake();
		fake.ddl("CREATE INDEX ON :O", f -> f.indexes.add(indexRow("label+future", "O", null)));
		fake.ddl("CREATE INDEX ON :R(p)", f -> f.indexes.add(indexRow("label+property", "R", List.of("p"))));
		fake.ddl("CREATE CONSTRAINT FOR (n:Dup) REQUIRE n.u IS UNIQUE", f -> {
			throw VIOLATION;
		});

		Throwable thrown = fake.execute("CREATE INDEX ON :O", "CREATE INDEX ON :R(p)",
				"CREATE CONSTRAINT FOR (n:Dup) REQUIRE n.u IS UNIQUE");

		assertThat(fake.drops()).containsExactly("DROP INDEX ON :R(p)");
		assertThat(thrown).hasMessage("""
				Migration 001, statement 3: Unable to create unique constraint :Dup(u)
				Statements 1 and 2 ran before statement 3 failed.
				Revert: dropped index :R(p).
				Not reverted (the tool cannot drop this kind): label+future index :O.
				No history entry was written for 001.""");
	}

	@Test
	void forkErrorKeepsItsText() {
		Fake fake = new Fake();
		fake.ddl("CREATE INDEX FOR (n:D) ON (n.p)", f -> f.indexes.add(INDEX_DP));
		fake.read("CREATE (:D {p: 1})", f -> {
			throw new ClientException("Memgraph.ClientError.MemgraphError.MemgraphError",
					"Accessor type READ and query type WRITE are misaligned!");
		});

		Throwable thrown = fake.execute("CREATE INDEX FOR (n:D) ON (n.p)", "CREATE (:D {p: 1})");

		assertThat(thrown)
			.hasMessage(MemgraphStatements.mixesSchemaAndData(MemgraphStatements.Subject.migration("001"), 2) + """

					Statement 1 ran before statement 2 failed.
					Revert: dropped index :D(p).
					No history entry was written for 001.""");
	}

	@Test
	void nothingToReportPassesTheOriginalException() {
		Fake fake = new Fake();
		fake.ddl("CREATE CONSTRAINT FOR (n:Dup) REQUIRE n.u IS UNIQUE", f -> {
			throw VIOLATION;
		});

		assertThat(fake.execute("CREATE CONSTRAINT FOR (n:Dup) REQUIRE n.u IS UNIQUE")).isSameAs(VIOLATION);
	}

	private static final String DUP = "CREATE CONSTRAINT FOR (n:Dup) REQUIRE n.u IS UNIQUE";

	private static final String TRIGGER_1 = "CREATE TRIGGER t1 ON () CREATE BEFORE COMMIT EXECUTE RETURN 1";

	private static final String TRIGGER_2 = "CREATE TRIGGER t2 ON () CREATE BEFORE COMMIT EXECUTE RETURN 1";

	private static final ClientException TRIGGER_REJECTED = new ClientException(
			"Memgraph.ClientError.MemgraphError.MemgraphError",
			"Managing triggers is not allowed in multicommand transactions.");

	// A form the tool does not know runs on its own once Memgraph refuses it in a
	// transaction; the revert leaves it and names what changed while it ran.
	@Test
	void unknownSchemaStatementIsReportedNotReverted() {
		Fake fake = failingOnDup();
		fake.ddl("CREATE INDEX ON :D(p)", f -> f.indexes.add(INDEX_DP));
		fake.read("CREATE FUTURE INDEX ON :E(p)", f -> {
			throw new ClientException("Memgraph.ClientError.MemgraphError.MemgraphError",
					"Index manipulation is not allowed in multicommand transactions.");
		});
		fake.ddl("CREATE FUTURE INDEX ON :E(p)", f -> f.indexes.add(INDEX_EP));

		Throwable thrown = fake.execute("CREATE INDEX ON :D(p)", "CREATE FUTURE INDEX ON :E(p)", DUP);

		assertThat(fake.drops()).containsExactly("DROP INDEX ON :D(p)");
		assertThat(thrown).hasMessage("""
				Migration 001, statement 3: Unable to create unique constraint :Dup(u)
				Statements 1 and 2 ran before statement 3 failed.
				Revert: dropped index :D(p).
				Statement 2 is no index or constraint statement the tool knows, so the tool did not revert it. \
				Changes seen while it ran (its own or another session's), to revert by hand: \
				created index :E(p) (undo: DROP INDEX ON :E(p)).
				No history entry was written for 001.""");
	}

	// A Neo4j form Memgraph refuses says what to write instead, with or without a revert.
	@Test
	void refusedNeo4jFormGetsAHint() {
		String refused = "CREATE CONSTRAINT c FOR (n:K) REQUIRE (n.p) IS NOT NULL";
		String hint = "mismatched input 'NOT' expecting UNIQUE\nMemgraph takes an existence constraint on one property without parentheses: REQUIRE n.p IS NOT NULL.";
		for (boolean afterIndex : new boolean[] { false, true }) {
			Fake fake = new Fake();
			fake.ddl("CREATE INDEX ON :D(p)", f -> f.indexes.add(INDEX_DP));
			fake.read(refused, f -> {
				throw new ClientException("Memgraph.ClientError.MemgraphError.MemgraphError",
						"mismatched input 'NOT' expecting UNIQUE");
			});

			Throwable thrown = afterIndex ? fake.execute("CREATE INDEX ON :D(p)", refused) : fake.execute(refused);

			assertThat(thrown).hasMessageStartingWith("Migration 001, statement " + (afterIndex ? 2 : 1) + ": " + hint);
		}
	}

	// A script with no schema statement Memgraph knows runs in one transaction; a Neo4j
	// form there still gets its hint.
	@Test
	void refusedNeo4jFormInOneTransactionGetsAHint() {
		Session session = mock(Session.class);
		given(session.executeWrite(ArgumentMatchers.<TransactionCallback<Integer>>any(),
				ArgumentMatchers.any(TransactionConfig.class)))
			.willThrow(new ClientException("Memgraph.ClientError.MemgraphError.MemgraphError",
					"mismatched input 'NODE' expecting UNIQUE"));

		Throwable thrown = catchThrowable(
				() -> DefaultCypherResource.executeOnMemgraph(MemgraphStatements.Subject.migration("001"), session,
						TransactionConfig.empty(), CypherVersion.DATABASE_DEFAULT,
						List.of("MATCH (n) RETURN n", "CREATE CONSTRAINT k FOR (n:K) REQUIRE (n.a, n.b) IS NODE KEY")));

		assertThat(thrown).hasMessageStartingWith(
				"Migration 001, statement 2: mismatched input 'NODE' expecting UNIQUE\nMemgraph has no node key constraint");
	}

	// An unknown statement that recreates an object the script dropped needs no undo.
	@Test
	void unknownStatementGivesNoUndoForAnObjectThatExistedBefore() {
		Fake fake = failingOnDup();
		fake.indexes.add(INDEX_EP);
		fake.ddl("DROP INDEX ON :E(p)", f -> f.indexes.remove(INDEX_EP));
		fake.read("CREATE FUTURE INDEX ON :E(p)", f -> {
			throw new ClientException("Memgraph.ClientError.MemgraphError.MemgraphError",
					"Index manipulation is not allowed in multicommand transactions.");
		});
		fake.ddl("CREATE FUTURE INDEX ON :E(p)", f -> f.indexes.add(INDEX_EP));

		Throwable thrown = fake.execute("DROP INDEX ON :E(p)", "CREATE FUTURE INDEX ON :E(p)", DUP);

		assertThat(fake.sent).noneMatch(q -> q.startsWith("CREATE INDEX"));
		assertThat(thrown)
			.hasMessageContaining("to revert by hand: created index :E(p) (existed before the migration).");
	}

	// An unknown statement that drops an object the script created: no undo, and no
	// other session's drop.
	@Test
	void unknownStatementDroppingAnOwnObjectNeedsNoUndo() {
		Fake fake = failingOnDup();
		fake.ddl("CREATE INDEX ON :E(p)", f -> f.indexes.add(INDEX_EP));
		fake.read("DROP FUTURE INDEX ON :E(p)", f -> {
			throw new ClientException("Memgraph.ClientError.MemgraphError.MemgraphError",
					"Index manipulation is not allowed in multicommand transactions.");
		});
		fake.ddl("DROP FUTURE INDEX ON :E(p)", f -> f.indexes.remove(INDEX_EP));

		Throwable thrown = fake.execute("CREATE INDEX ON :E(p)", "DROP FUTURE INDEX ON :E(p)", DUP);

		assertThat(thrown)
			.hasMessageContaining("to revert by hand: dropped index :E(p) (did not exist before the migration).")
			.message()
			.doesNotContain("Dropped by another session");
	}

	private static Fake failingOnDup() {
		Fake fake = new Fake();
		fake.ddl(DUP, f -> {
			throw VIOLATION;
		});
		return fake;
	}

	@Test
	void dropThenCreateOfAnExistingObjectKeepsIt() {
		Fake fake = failingOnDup();
		fake.indexes.add(INDEX_DP);
		fake.ddl("CREATE INDEX ON :D(p)", f -> f.indexes.add(INDEX_DP));
		fake.ddl("CREATE INDEX ON :E(p)", f -> f.indexes.add(INDEX_EP));

		Throwable thrown = fake.execute("DROP INDEX ON :D(p)", "CREATE INDEX ON :D(p)", "CREATE INDEX ON :E(p)", DUP);

		assertThat(fake.sent).filteredOn("DROP INDEX ON :D(p)"::equals).hasSize(1);
		assertThat(fake.indexes).containsExactly(INDEX_DP);
		assertThat(thrown).hasMessage("""
				Migration 001, statement 4: Unable to create unique constraint :Dup(u)
				Statements 1 to 3 ran before statement 4 failed.
				Revert: dropped index :E(p).
				No history entry was written for 001.""");
	}

	@Test
	void ownDropOfAnExistingObjectIsRecreated() {
		Fake fake = failingOnDup();
		fake.indexes.add(INDEX_DP);
		fake.ddl("CREATE INDEX ON :E(p)", f -> f.indexes.add(INDEX_EP));

		Throwable thrown = fake.execute("DROP INDEX ON :D(p)", "CREATE INDEX ON :E(p)", DUP);

		assertThat(fake.indexes).containsExactly(INDEX_DP);
		assertThat(thrown).hasMessage("""
				Migration 001, statement 3: Unable to create unique constraint :Dup(u)
				Statements 1 and 2 ran before statement 3 failed.
				Revert: dropped index :E(p).
				Revert: recreated what the migration dropped: index :D(p).
				No history entry was written for 001.""");
	}

	@Test
	void revertOfAnAscendingIndexKeepsTheDescendingTwin() {
		Fake fake = failingOnDup();
		Map<String, Object> desc = indexRow("label+property (DESC)", "D", List.of("p"));
		fake.indexes.add(desc);
		fake.ddl("CREATE INDEX ON :D(p)", f -> f.indexes.add(INDEX_DP));
		// Memgraph: without an order the DROP removes both orders.
		fake.ddl("DROP INDEX ON :D(p)", f -> f.indexes.removeAll(List.of(INDEX_DP, desc)));
		fake.ddl("DROP INDEX ON :D(p) WITH CONFIG {\"order\": \"ASC\"}", f -> f.indexes.remove(INDEX_DP));

		fake.execute("CREATE INDEX ON :D(p)", DUP);

		assertThat(fake.indexes).containsExactly(desc);
	}

	@Test
	void dropAllIndexesOfAFailedScriptIsRecreated() {
		Fake fake = failingOnDup();
		fake.indexes.add(INDEX_DP);
		fake.indexes.add(INDEX_EP);
		fake.constraints.add(UNIQUE_KA);
		fake.ddl("DROP ALL INDEXES", f -> f.indexes.clear());

		Throwable thrown = fake.execute("DROP ALL INDEXES", DUP);

		assertThat(fake.indexes).containsExactlyInAnyOrder(INDEX_DP, INDEX_EP);
		assertThat(fake.constraints).containsExactly(UNIQUE_KA);
		assertThat(thrown).hasMessageContaining("Revert: recreated what the migration dropped:")
			.hasMessageNotContaining("another session");
	}

	@Test
	void dropAllConstraintsOwnsOnlyConstraints() {
		Fake fake = failingOnDup();
		fake.indexes.add(INDEX_OTHER);
		fake.constraints.add(UNIQUE_KA);
		fake.constraints.add(EXISTS_KB);
		// Another session drops an index while the migration drops all constraints.
		fake.ddl("DROP ALL CONSTRAINTS", f -> {
			f.constraints.clear();
			f.indexes.remove(INDEX_OTHER);
		});

		Throwable thrown = fake.execute("DROP ALL CONSTRAINTS", DUP);

		assertThat(fake.constraints).containsExactlyInAnyOrder(UNIQUE_KA, EXISTS_KB);
		assertThat(fake.indexes).isEmpty();
		assertThat(thrown).hasMessageContaining("another session");
	}

	@Test
	void failedDropThatCommittedIsRecreated() {
		Fake fake = new Fake();
		fake.indexes.add(INDEX_DP);
		fake.ddl("DROP INDEX ON :D(p)", f -> {
			f.indexes.remove(INDEX_DP);
			throw new TransientException("Memgraph.TransientError.MemgraphError.MemgraphError", "connection lost");
		});

		Throwable thrown = fake.execute("DROP INDEX ON :D(p)");

		assertThat(fake.indexes).containsExactly(INDEX_DP);
		assertThat(thrown).hasMessageContaining("Revert: recreated what the migration dropped: index :D(p).");
	}

	@Test
	void relationshipIndexInNeo4jFormIsOwnedDespiteAForeignCreate() {
		Fake fake = failingOnDup();
		Map<String, Object> edgeRp = indexRow("edge-type+property", "R", "p");
		// Another session creates an index in the same window.
		fake.ddl("CREATE INDEX FOR ()-[r:R]-() ON (r.p)", f -> {
			f.indexes.add(edgeRp);
			f.indexes.add(INDEX_OTHER);
		});

		fake.execute("CREATE INDEX FOR ()-[r:R]-() ON (r.p)", DUP);

		assertThat(fake.indexes).containsExactly(INDEX_OTHER);
	}

	@Test
	void createThenDropIsNotReported() {
		Fake fake = failingOnDup();
		fake.ddl("CREATE INDEX ON :D(p)", f -> f.indexes.add(INDEX_DP));
		fake.ddl("CREATE INDEX ON :E(p)", f -> f.indexes.add(INDEX_EP));

		Throwable thrown = fake.execute("CREATE INDEX ON :D(p)", "DROP INDEX ON :D(p)", "CREATE INDEX ON :E(p)", DUP);

		assertThat(fake.sent).filteredOn("DROP INDEX ON :D(p)"::equals).hasSize(1);
		assertThat(thrown).hasMessage("""
				Migration 001, statement 4: Unable to create unique constraint :Dup(u)
				Statements 1 to 3 ran before statement 4 failed.
				Revert: dropped index :E(p).
				No history entry was written for 001.""");
	}

	@Test
	void createDropCreateIsDroppedOnce() {
		Fake fake = failingOnDup();
		fake.ddl("CREATE INDEX ON :D(p)", f -> f.indexes.add(INDEX_DP));

		Throwable thrown = fake.execute("CREATE INDEX ON :D(p)", "DROP INDEX ON :D(p)", "CREATE INDEX ON :D(p)", DUP);

		assertThat(fake.sent).filteredOn("DROP INDEX ON :D(p)"::equals).hasSize(2);
		assertThat(fake.indexes).isEmpty();
		assertThat(thrown).hasMessage("""
				Migration 001, statement 4: Unable to create unique constraint :Dup(u)
				Statements 1 to 3 ran before statement 4 failed.
				Revert: dropped index :D(p).
				No history entry was written for 001.""");
	}

	@Test
	void dropThatLeavesTheObjectIsIncomplete() {
		Fake fake = failingOnDup();
		fake.ddl("CREATE INDEX ON :D(p)", f -> f.indexes.add(INDEX_DP));
		fake.ddl("DROP INDEX ON :D(p)",
				f -> f.notify("IndexDoesNotExist", "Index on label D on properties p doesn't exist."));

		Throwable thrown = fake.execute("CREATE INDEX ON :D(p)", DUP);

		assertThat(fake.indexes).containsExactly(INDEX_DP);
		assertThat(thrown).hasMessage("""
				Migration 001, statement 2: Unable to create unique constraint :Dup(u)
				Statement 1 ran before statement 2 failed.
				Revert incomplete. Run these by hand before the next migrate:
				  DROP INDEX ON :D(p);  (DROP failed: still present after the DROP)
				No history entry was written for 001.""");
	}

	@Test
	void revertGoesOnWhenTheEndSnapshotFails() {
		Fake fake = new Fake();
		fake.ddl("CREATE INDEX ON :D(p)", f -> f.indexes.add(INDEX_DP));
		fake.ddl(DUP, f -> {
			f.showFails = true;
			throw VIOLATION;
		});

		Throwable thrown = fake.execute("CREATE INDEX ON :D(p)", DUP);

		assertThat(fake.indexes).isEmpty();
		assertThat(thrown).hasCause(VIOLATION)
			.hasMessage(
					"""
							Migration 001, statement 2: Unable to create unique constraint :Dup(u)
							Statement 1 ran before statement 2 failed.
							Revert: dropped index :D(p).
							Schema not read after statement 2 (connection lost): the lines above reflect the schema before it; objects statement 2 created were not dropped.
							Revert not confirmed: the schema could not be read after the revert (connection lost).
							No history entry was written for 001.""");
	}

	@Test
	void memgraphOnlyScriptNamesTheStatementsThatRan() {
		Fake fake = new Fake();
		fake.read(TRIGGER_1, f -> {
			throw TRIGGER_REJECTED;
		});
		fake.read(TRIGGER_2, f -> {
			throw TRIGGER_REJECTED;
		});
		fake.ddl(TRIGGER_1, f -> {
		});
		ClientException exists = new ClientException("Memgraph.ClientError.MemgraphError.MemgraphError",
				"Trigger with the same name already exists.");
		fake.ddl(TRIGGER_2, f -> {
			throw exists;
		});

		Throwable thrown = fake.execute(TRIGGER_1, TRIGGER_2);

		assertThat(thrown).hasCause(exists).hasMessage("""
				Migration 001, statement 2: Trigger with the same name already exists.
				Statement 1 ran before statement 2 failed.
				Committed, not reverted: statement 1.
				No history entry was written for 001.""");
	}

	@Test
	void laterErrorIsNotHiddenByTheMemgraphOnlyText() {
		Fake fake = new Fake();
		fake.read(TRIGGER_1, f -> {
			throw TRIGGER_REJECTED;
		});
		ClientException parse = new ClientException("Memgraph.ClientError.MemgraphError.MemgraphError",
				"Error on line 1 position 50. The underlying parsing error is mismatched input 'EXECUT'");
		fake.read("CREATE TRIGGER t2 ON () CREATE BEFORE COMMIT EXECUT RETURN 1", f -> {
			throw parse;
		});

		Throwable thrown = fake.execute(TRIGGER_1, "CREATE TRIGGER t2 ON () CREATE BEFORE COMMIT EXECUT RETURN 1");

		assertThat(thrown).isSameAs(parse);
		assertThat(fake.sent).noneMatch(q -> q.startsWith("CREATE TRIGGER"));
	}

	@Test
	void foreignDropDuringASchemaStatementIsAnotherSessions() {
		Fake fake = failingOnDup();
		fake.indexes.add(INDEX_OTHER);
		fake.ddl("CREATE INDEX ON :D(p)", f -> f.indexes.add(INDEX_DP));
		fake.ddl("CREATE INDEX ON :E(p)", f -> {
			f.indexes.add(INDEX_EP);
			f.indexes.remove(INDEX_OTHER);
		});

		Throwable thrown = fake.execute("CREATE INDEX ON :D(p)", "CREATE INDEX ON :E(p)", DUP);

		assertThat(thrown).hasMessage("""
				Migration 001, statement 3: Unable to create unique constraint :Dup(u)
				Statements 1 and 2 ran before statement 3 failed.
				Revert: dropped index :E(p), index :D(p).
				Dropped by another session during the migration, not restored: index :Other(z).
				No history entry was written for 001.""");
	}

	@Test
	void foreignDropOfACreatedObjectDuringASchemaStatementIsAnotherSessions() {
		Fake fake = failingOnDup();
		fake.ddl("CREATE INDEX ON :D(p)", f -> f.indexes.add(INDEX_DP));
		fake.ddl("CREATE INDEX ON :E(p)", f -> {
			f.indexes.add(INDEX_EP);
			f.indexes.remove(INDEX_DP);
		});

		Throwable thrown = fake.execute("CREATE INDEX ON :D(p)", "CREATE INDEX ON :E(p)", DUP);

		assertThat(thrown).hasMessage("""
				Migration 001, statement 3: Unable to create unique constraint :Dup(u)
				Statements 1 and 2 ran before statement 3 failed.
				Revert: dropped index :E(p).
				Dropped by another session during the migration, not restored: index :D(p).
				No history entry was written for 001.""");
	}

	@Test
	void foreignDropAfterAnOwnRecreateOfAnExistingObjectIsAnotherSessions() {
		Fake fake = failingOnDup();
		fake.indexes.add(INDEX_DP);
		fake.ddl("CREATE INDEX ON :D(p)", f -> f.indexes.add(INDEX_DP));
		fake.read("MATCH (n) RETURN count(n)", f -> f.indexes.remove(INDEX_DP));

		Throwable thrown = fake.execute("DROP INDEX ON :D(p)", "CREATE INDEX ON :D(p)", "MATCH (n) RETURN count(n)",
				DUP);

		assertThat(thrown).hasMessage("""
				Migration 001, statement 4: Unable to create unique constraint :Dup(u)
				Statements 1 to 3 ran before statement 4 failed.
				Revert: nothing to drop.
				Dropped by another session during the migration, not restored: index :D(p).
				No history entry was written for 001.""");
	}

	@Test
	void foreignDropAfterCreateDropCreateIsAnotherSessions() {
		Fake fake = failingOnDup();
		fake.ddl("CREATE INDEX ON :D(p)", f -> f.indexes.add(INDEX_DP));
		fake.read("MATCH (n) RETURN count(n)", f -> f.indexes.remove(INDEX_DP));

		Throwable thrown = fake.execute("CREATE INDEX ON :D(p)", "DROP INDEX ON :D(p)", "CREATE INDEX ON :D(p)",
				"MATCH (n) RETURN count(n)", DUP);

		assertThat(thrown).hasMessage("""
				Migration 001, statement 5: Unable to create unique constraint :Dup(u)
				Statements 1 to 4 ran before statement 5 failed.
				Revert: nothing to drop.
				Dropped by another session during the migration, not restored: index :D(p).
				No history entry was written for 001.""");
	}

	@Test
	void createDropCreateIsDroppedWhenTheEndSnapshotFails() {
		Fake fake = new Fake();
		fake.ddl("CREATE INDEX ON :D(p)", f -> f.indexes.add(INDEX_DP));
		fake.ddl(DUP, f -> {
			f.showFails = true;
			throw VIOLATION;
		});

		Throwable thrown = fake.execute("CREATE INDEX ON :D(p)", "DROP INDEX ON :D(p)", "CREATE INDEX ON :D(p)", DUP);

		assertThat(fake.indexes).isEmpty();
		assertThat(thrown).hasMessageContaining("Revert: dropped index :D(p).")
			.hasMessageContaining("Schema not read after statement 4");
	}

	@Test
	void vectorIndexCreatedAgainWithAnotherConfigurationIsDropped() {
		Fake fake = failingOnDup();
		fake.indexes.add(VECTOR_EMB);
		Map<String, Object> wider = new HashMap<>(VECTOR_EMB);
		wider.put("dimension", 3);
		fake.ddl("DROP VECTOR INDEX vec",
				f -> f.indexes.removeIf(row -> row.get("index type").equals("label+property_vector")));
		fake.ddl("CREATE VECTOR INDEX vec ON :E(emb) WITH CONFIG {\"dimension\": 3, \"capacity\": 10}",
				f -> f.indexes.add(wider));

		Throwable thrown = fake.execute("DROP VECTOR INDEX vec",
				"CREATE VECTOR INDEX vec ON :E(emb) WITH CONFIG {\"dimension\": 3, \"capacity\": 10}", DUP);

		assertThat(fake.indexes).isEmpty();
		assertThat(thrown).hasMessage(
				"""
						Migration 001, statement 3: Unable to create unique constraint :Dup(u)
						Statements 1 and 2 ran before statement 3 failed.
						Revert: dropped vector index vec :E(emb) (dimension 3, metric l2sq, scalar kind f32).
						Dropped by the migration, not restored: vector index vec :E(emb) (dimension 2, metric l2sq, scalar kind f32).
						No history entry was written for 001.""");
	}

	// Another session drops D(p) just before the script's DROP: Memgraph answers the
	// script's DROP with IndexDoesNotExist.
	@Test
	void dropThatFindsNothingOwnsNoDrop() {
		Fake fake = failingOnDup();
		fake.indexes.add(INDEX_DP);
		fake.ddl("DROP INDEX ON :D(p)", f -> {
			f.indexes.remove(INDEX_DP);
			f.notify("IndexDoesNotExist", "Index on label D on properties p doesn't exist.");
		});

		Throwable thrown = fake.execute("DROP INDEX ON :D(p)", DUP);

		assertThat(fake.sent).noneMatch(q -> q.startsWith("CREATE INDEX"));
		assertThat(thrown).hasMessage("""
				Migration 001, statement 2: Unable to create unique constraint :Dup(u)
				Statement 1 ran before statement 2 failed.
				Revert: nothing to drop.
				Dropped by another session during the migration, not restored: index :D(p).
				No history entry was written for 001.""");
	}

	@Test
	void ownDropOfAVectorIndexIsNotRestored() {
		Fake fake = failingOnDup();
		fake.indexes.add(VECTOR_EMB);
		fake.ddl("DROP VECTOR INDEX vec", f -> f.indexes.remove(VECTOR_EMB));
		fake.ddl("CREATE INDEX ON :E(p)", f -> f.indexes.add(INDEX_EP));

		Throwable thrown = fake.execute("DROP VECTOR INDEX vec", "CREATE INDEX ON :E(p)", DUP);

		assertThat(fake.sent).noneMatch(q -> q.startsWith("CREATE VECTOR"));
		assertThat(thrown).hasMessage(
				"""
						Migration 001, statement 3: Unable to create unique constraint :Dup(u)
						Statements 1 and 2 ran before statement 3 failed.
						Revert: dropped index :E(p).
						Dropped by the migration, not restored: vector index vec :E(emb) (dimension 2, metric l2sq, scalar kind f32).
						No history entry was written for 001.""");
	}

	// Another session drops Other(z) after the snapshot that follows CREATE E, before the
	// script's own DROP: the 3rd SHOW INDEX INFO is the one before the DROP.
	@Test
	void foreignDropBeforeAnOwnDropIsAnotherSessions() {
		Fake fake = failingOnDup();
		fake.indexes.add(INDEX_DP);
		fake.indexes.add(INDEX_OTHER);
		fake.ddl("CREATE INDEX ON :E(p)", f -> f.indexes.add(INDEX_EP));
		fake.atShow(3, f -> f.indexes.remove(INDEX_OTHER));

		Throwable thrown = fake.execute("CREATE INDEX ON :E(p)", "DROP INDEX ON :D(p)", DUP);

		assertThat(thrown).hasMessage("""
				Migration 001, statement 3: Unable to create unique constraint :Dup(u)
				Statements 1 and 2 ran before statement 3 failed.
				Revert: dropped index :E(p).
				Revert: recreated what the migration dropped: index :D(p).
				Dropped by another session during the migration, not restored: index :Other(z).
				No history entry was written for 001.""");
	}

	@Test
	void foreignDropOfACreatedObjectBeforeAnOwnDropIsNamed() {
		Fake fake = failingOnDup();
		fake.indexes.add(INDEX_EP);
		fake.ddl("CREATE INDEX ON :D(p)", f -> f.indexes.add(INDEX_DP));
		fake.atShow(3, f -> f.indexes.remove(INDEX_DP));

		Throwable thrown = fake.execute("CREATE INDEX ON :D(p)", "DROP INDEX ON :E(p)", DUP);

		assertThat(thrown).hasMessage("""
				Migration 001, statement 3: Unable to create unique constraint :Dup(u)
				Statements 1 and 2 ran before statement 3 failed.
				Revert: recreated what the migration dropped: index :E(p).
				Dropped by another session during the migration, not restored: index :D(p).
				No history entry was written for 001.""");
	}

	@Test
	void schemaNotReadAfterAReadSaysNothingAboutCreatedObjects() {
		Fake fake = new Fake();
		fake.ddl("CREATE INDEX ON :D(p)", f -> f.indexes.add(INDEX_DP));
		ClientException boom = new ClientException("Memgraph.ClientError.MemgraphError.MemgraphError", "boom");
		fake.read("MATCH (n) RETURN count(n)", f -> {
			f.showFails = true;
			throw boom;
		});

		Throwable thrown = fake.execute("CREATE INDEX ON :D(p)", "MATCH (n) RETURN count(n)");

		assertThat(thrown).hasCause(boom).hasMessage("""
				Migration 001, statement 2: boom
				Statement 1 ran before statement 2 failed.
				Revert: dropped index :D(p).
				Schema not read after statement 2 (connection lost): the lines above reflect the schema before it.
				Revert not confirmed: the schema could not be read after the revert (connection lost).
				No history entry was written for 001.""");
	}

	@Test
	void everyKindTheScriptCreatedIsDropped() {
		Fake fake = failingOnDup();
		Map<String, Map<String, Object>> created = new LinkedHashMap<>();
		created.put("CREATE INDEX ON :L", indexRow("label", "L", null));
		created.put("CREATE EDGE INDEX ON :T", indexRow("edge-type", "T", null));
		created.put("CREATE EDGE INDEX ON :T(p)", indexRow("edge-type+property", "T", "p"));
		created.put("CREATE GLOBAL EDGE INDEX ON :(gp)", indexRow("edge-property", null, "gp"));
		created.put("CREATE POINT INDEX ON :P(loc)", indexRow("point", "P", "loc"));
		created.put("CREATE TEXT INDEX txt ON :D", indexRow("label_text (name: txt)", "D", List.of()));
		created.put("CREATE VECTOR INDEX vec ON :E(emb) WITH CONFIG {\"dimension\": 2, \"capacity\": 10}", VECTOR_EMB);
		created.forEach((statement, row) -> fake.ddl(statement, f -> f.indexes.add(row)));
		Map<String, Object> typed = constraintRow("data_type", "K", "d", "INTEGER");
		fake.ddl("CREATE CONSTRAINT ON (n:K) ASSERT n.d IS TYPED INTEGER", f -> f.constraints.add(typed));
		List<String> statements = new ArrayList<>(created.keySet());
		statements.add("CREATE CONSTRAINT ON (n:K) ASSERT n.d IS TYPED INTEGER");
		statements.add(DUP);

		Throwable thrown = fake.execute(statements.toArray(String[]::new));

		assertThat(fake.indexes).isEmpty();
		assertThat(fake.constraints).isEmpty();
		assertThat(thrown).hasMessage(
				"""
						Migration 001, statement 9: Unable to create unique constraint :Dup(u)
						Statements 1 to 8 ran before statement 9 failed.
						Revert: dropped type constraint :K(d) IS TYPED INTEGER, vector index vec :E(emb) (dimension 2, metric l2sq, scalar kind f32), text index txt :D, \
						point index :P(loc), global edge index :(gp), edge index :T(p), edge index :T, label index :L.
						No history entry was written for 001.""");
	}

	@Test
	void foreignCreateDuringASchemaStatementIsNotDropped() {
		Fake fake = failingOnDup();
		fake.ddl("CREATE INDEX ON :D(p)", f -> {
			f.indexes.add(INDEX_OTHER);
			f.indexes.add(INDEX_DP);
		});

		Throwable thrown = fake.execute("CREATE INDEX ON :D(p)", DUP);

		assertThat(fake.drops()).containsExactly("DROP INDEX ON :D(p)");
		assertThat(fake.indexes).containsExactly(INDEX_OTHER);
		assertThat(thrown).hasMessage("""
				Migration 001, statement 2: Unable to create unique constraint :Dup(u)
				Statement 1 ran before statement 2 failed.
				Revert: dropped index :D(p).
				Created by another session during the migration, not dropped: index :Other(z).
				No history entry was written for 001.""");
	}

	@Test
	void newObjectsTheStatementDoesNotNameAreNamedNotDropped() {
		Fake fake = failingOnDup();
		fake.ddl("CREATE INDEX ON :D(p)", f -> {
			f.indexes.add(INDEX_OTHER);
			f.indexes.add(INDEX_EP);
		});

		Throwable thrown = fake.execute("CREATE INDEX ON :D(p)", DUP);

		assertThat(fake.drops()).isEmpty();
		assertThat(thrown).hasMessage("""
				Migration 001, statement 2: Unable to create unique constraint :Dup(u)
				Statement 1 ran before statement 2 failed.
				Revert: nothing to drop.
				Created by another session during the migration, not dropped: index :Other(z), \
				index :E(p).
				No history entry was written for 001.""");
	}

	@Test
	void foreignDropDuringAnOwnDropIsNotRecreated() {
		Fake fake = failingOnDup();
		fake.indexes.add(INDEX_DP);
		fake.indexes.add(INDEX_OTHER);
		fake.ddl("DROP INDEX ON :D(p)", f -> {
			f.indexes.remove(INDEX_OTHER);
			f.indexes.remove(INDEX_DP);
		});

		Throwable thrown = fake.execute("DROP INDEX ON :D(p)", DUP);

		assertThat(fake.sent).noneMatch(q -> q.startsWith("CREATE INDEX ON :Other"));
		assertThat(fake.indexes).containsExactly(INDEX_DP);
		assertThat(thrown).hasMessage("""
				Migration 001, statement 2: Unable to create unique constraint :Dup(u)
				Statement 1 ran before statement 2 failed.
				Revert: recreated what the migration dropped: index :D(p).
				Dropped by another session during the migration, not restored: index :Other(z).
				No history entry was written for 001.""");
	}

	@Test
	void recreateThatFailsIsIncomplete() {
		Fake fake = failingOnDup();
		fake.constraints.add(UNIQUE_KA);
		ClientException violated = new ClientException("Memgraph.ClientError.MemgraphError.MemgraphError",
				"Unable to create unique constraint :K(a), because an existing node violates it.");
		fake.ddl("CREATE CONSTRAINT ON (n:K) ASSERT n.a IS UNIQUE", f -> {
			throw violated;
		});

		Throwable thrown = fake.execute("DROP CONSTRAINT ON (n:K) ASSERT n.a IS UNIQUE", DUP);

		assertThat(fake.constraints).isEmpty();
		assertThat(thrown).hasMessage("""
				Migration 001, statement 2: Unable to create unique constraint :Dup(u)
				Statement 1 ran before statement 2 failed.
				Revert incomplete. Run these by hand before the next migrate:
				  CREATE CONSTRAINT ON (n:K) ASSERT n.a IS UNIQUE;  (CREATE failed: %s)
				No history entry was written for 001.""".formatted(violated.getMessage()));
	}

	@Test
	void textIndexNameHeldByAnotherIndexFails() {
		Fake fake = new Fake();
		fake.indexes.add(TEXT_OTHER);
		fake.ddl("CREATE TEXT INDEX txt ON :D",
				f -> f.notify("IndexAlreadyExists", "Text index on label D with name txt already exists."));

		Throwable thrown = fake.execute("CREATE TEXT INDEX txt ON :D");

		assertThat(thrown).isInstanceOf(MigrationsException.class)
			.hasMessage(
					"Migration 001, statement 1: the name txt is already used by text index txt :Other, so Memgraph did not create the index. Use another name.");
	}

	@Test
	void edgeTextIndexNameHeldByAnotherIndexFails() {
		Fake fake = new Fake();
		fake.indexes.add(TEXT_OTHER);
		fake.ddl("CREATE TEXT EDGE INDEX `txt`ON :R",
				f -> f.notify("IndexAlreadyExists", "Text index on edge type R with name txt already exists."));

		Throwable thrown = fake.execute("CREATE TEXT EDGE INDEX `txt`ON :R");

		assertThat(thrown).isInstanceOf(MigrationsException.class)
			.hasMessageStartingWith(
					"Migration 001, statement 1: the name txt is already used by text index txt :Other");
	}

	@Test
	void textIndexThatExistsWarnsAndPasses() {
		Fake fake = new Fake();
		Map<String, Object> textD = indexRow("label_text (name: txt)", "D", List.of());
		fake.indexes.add(textD);
		fake.ddl("CREATE TEXT INDEX txt ON :D",
				f -> f.notify("IndexAlreadyExists", "Text index on label D with name txt already exists."));

		assertThat(fake.run("CREATE TEXT INDEX txt ON :D")).isNull();
		assertThat(fake.indexes).containsExactly(textD);
	}

	private static TransientException noStorageAccess() {
		return new TransientException("Memgraph.TransientError.MemgraphError.MemgraphError", NO_STORAGE_ACCESS);
	}

	interface Action {

		void apply(Fake fake);

	}

	/**
	 * A Memgraph session double with a schema model. SHOW queries and DDL run in
	 * auto-commit; any other statement runs in a read transaction. Explicit transactions
	 * fail the test.
	 */
	static final class Fake {

		final List<Map<String, Object>> indexes = new ArrayList<>();

		final List<Map<String, Object>> constraints = new ArrayList<>();

		final List<String> sent = new ArrayList<>();

		// Every row a SHOW listed: a CREATE without its own action brings back the row it
		// renders.
		private final List<Map<String, Object>> seen = new ArrayList<>();

		private final Map<String, Action> ddl = new HashMap<>();

		private final Map<String, Action> reads = new HashMap<>();

		private List<Notification> notifications = new ArrayList<>();

		boolean showFails;

		boolean readsOnWriter;

		private final Map<Integer, Action> atShow = new HashMap<>();

		private int showIndexCalls;

		void atShow(int call, Action action) {
			this.atShow.put(call, action);
		}

		void ddl(String statement, Action action) {
			this.ddl.put(statement, action);
		}

		void read(String statement, Action action) {
			this.reads.put(statement, action);
		}

		void notify(String code, String title) {
			Notification notification = mock(Notification.class);
			given(notification.code()).willReturn(code);
			given(notification.title()).willReturn(title);
			this.notifications.add(notification);
		}

		List<String> drops() {
			return this.sent.stream().filter(q -> q.startsWith("DROP")).distinct().toList();
		}

		Throwable execute(String... statements) {
			Throwable thrown = run(statements);
			assertThat(thrown).as("the script must fail").isNotNull();
			return thrown;
		}

		@Nullable Throwable run(String... statements) {
			Session session = mock(Session.class, invocation -> {
				if (invocation.getMethod().getDeclaringClass() == Object.class) {
					return Mockito.RETURNS_DEFAULTS.answer(invocation);
				}
				String method = invocation.getMethod().getName();
				if (method.equals("run") && invocation.getArguments().length == 1
						&& invocation.getArgument(0) instanceof String query) {
					return autoCommit(query);
				}
				if (method.equals("executeRead")) {
					TransactionCallback<?> callback = invocation.getArgument(0);
					TransactionContext tx = mock(TransactionContext.class);
					given(tx.run(ArgumentMatchers.anyString())).willAnswer(i -> inRead(i.getArgument(0)));
					return callback.execute(tx);
				}
				throw new AssertionError("unexpected session call " + method);
			});
			Session used = this.readsOnWriter ? DefaultMigrationContext.DriverProxy.readsOnWriter(session) : session;
			MemgraphSchemaScript script = new MemgraphSchemaScript(MemgraphStatements.Subject.migration("001"), used,
					TransactionConfig.builder().build(), CypherVersion.DATABASE_DEFAULT, Duration.ofMillis(200));
			return catchThrowable(() -> script.execute(List.of(statements)));
		}

		private Result autoCommit(String query) {
			this.sent.add(query);
			if (this.showFails && query.startsWith("SHOW ")) {
				throw new ServiceUnavailableException("connection lost");
			}
			if (query.equals("SHOW INDEX INFO")) {
				Action foreign = this.atShow.get(++this.showIndexCalls);
				if (foreign != null) {
					foreign.apply(this);
				}
				Stream.concat(this.indexes.stream(), this.constraints.stream())
					.filter(row -> !this.seen.contains(row))
					.forEach(this.seen::add);
				return rows(this.indexes);
			}
			if (query.equals("SHOW CONSTRAINT INFO")) {
				return rows(this.constraints);
			}
			if (query.equals("SHOW VECTOR INDEX INFO")) {
				return rows(this.indexes.stream()
					.filter(row -> String.valueOf(row.get("index type")).endsWith("_vector"))
					.map(Fake::vectorInfo)
					.toList());
			}
			Action action = this.ddl.get(query);
			if (action == null && query.startsWith("DROP ")) {
				// A DROP without its own action removes the row it renders from.
				action = f -> {
					f.indexes.removeIf(row -> object(row).renderDrop().orElse("").equals(query));
					f.constraints.removeIf(row -> object(row).renderDrop().orElse("").equals(query));
				};
			}
			if (action == null && query.startsWith("CREATE ")) {
				action = f -> f.seen.stream()
					.filter(row -> object(row).renderCreate().orElse("").equals(query))
					.findFirst()
					.ifPresent(row -> (row.containsKey("index type") ? f.indexes : f.constraints).add(row));
			}
			if (action == null) {
				throw new AssertionError("unexpected auto-commit statement " + query);
			}
			this.notifications = new ArrayList<>();
			action.apply(this);
			return summary(this.notifications);
		}

		// Vector indexes are all named vec; a row's "dimension" entry (default 2) is its
		// configuration.
		private static Map<String, Object> vectorInfo(Map<String, Object> row) {
			return Map.of("index_name", "vec", "label", row.get("label"), "property", row.get("property"), "index_type",
					row.get("index type"), "dimension", row.getOrDefault("dimension", 2), "metric", "l2sq", "capacity",
					64, "scalar_kind", "f32");
		}

		private static SchemaObject object(Map<String, Object> row) {
			if (!row.containsKey("index type")) {
				return SchemaObject.ofConstraintRow(row);
			}
			if (!String.valueOf(row.get("index type")).endsWith("_vector")) {
				return SchemaObject.ofIndexRow(row);
			}
			String label = String.valueOf(row.get("label"));
			return SchemaObject.ofIndexRow(row,
					Map.of(SchemaObject.vectorKey(String.valueOf(row.get("index type")),
							label.startsWith(":") ? label.substring(1) : label,
							SchemaObject.properties(row.get("property"))), vectorInfo(row)));
		}

		private Result inRead(String query) {
			this.sent.add("read: " + query);
			Action action = this.reads.get(query);
			if (action == null) {
				throw new AssertionError("unexpected read " + query);
			}
			action.apply(this);
			return summary(List.of());
		}

		@SuppressWarnings("unchecked")
		private static Result rows(List<Map<String, Object>> rows) {
			List<Map<String, Object>> copy = List.copyOf(rows);
			Result result = mock(Result.class);
			given(result.list(ArgumentMatchers.<Function<Record, Object>>any()))
				.willAnswer(i -> copy.stream().map(row -> {
					Record record = mock(Record.class);
					given(record.asMap()).willReturn(row);
					return ((Function<Record, Object>) i.getArgument(0)).apply(record);
				}).toList());
			return result;
		}

		private static Result summary(List<Notification> notifications) {
			ResultSummary summary = mock(ResultSummary.class);
			given(summary.notifications()).willReturn(notifications);
			given(summary.counters()).willReturn(mock(SummaryCounters.class));
			Result result = mock(Result.class);
			given(result.consume()).willReturn(summary);
			return result;
		}

	}

}
