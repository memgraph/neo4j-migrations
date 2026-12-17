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

import ac.simons.neo4j.migrations.core.MemgraphStatements.Duplicate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.neo4j.driver.exceptions.ClientException;

import static org.assertj.core.api.Assertions.assertThat;

class MemgraphStatementsTests {

	private static final String MEMGRAPH_CODE = "Memgraph.ClientError.MemgraphError.MemgraphError";

	private static final MemgraphStatements.Subject MIGRATION_001 = MemgraphStatements.Subject.migration("001");

	private static final String INDEX_EXISTS = "Index on label A on properties p already exists.";

	@ParameterizedTest
	@ValueSource(strings = { "CREATE INDEX FOR (n:L) ON (n.p)", "CREATE INDEX idx FOR (n:L) ON (n.p)",
			"CREATE INDEX IF NOT EXISTS FOR (n:L) ON (n.p)", "create index on :L(p)",
			"CREATE CONSTRAINT c FOR (n:L) REQUIRE n.u IS UNIQUE", "CREATE CONSTRAINT ON (n:L) ASSERT n.u IS UNIQUE",
			"DROP INDEX ON :L(p)", "DROP CONSTRAINT ON (n:L) ASSERT EXISTS (n.p)",
			"// a comment\nCREATE INDEX ON :L(p)", "/* schema */ CREATE INDEX FOR (n:L) ON (n.p)",
			"/* a\n b */ // c\nCREATE INDEX ON :L(p)", "CREATE TEXT INDEX t ON :L",
			"CREATE VECTOR INDEX v ON :L(p) WITH CONFIG {'dimension': 2, 'capacity': 10}" })
	void isSchema(String statement) {
		assertThat(MemgraphStatements.isSchema(statement)).isTrue();
	}

	// Each of these is either no schema statement or a classifier miss that Memgraph's
	// multicommand rejection catches (D29).
	@ParameterizedTest
	@ValueSource(strings = { "/* CREATE INDEX ON :L(p) */ RETURN 1",
			"/* seed */ CREATE (:Doc {t: 'x */ create index on :X(y)'})", "RETURN 'CREATE INDEX ON :L(p)'",
			"CREATE (:Index {p: 1})", "CREATE TRIGGER t ON () CREATE BEFORE COMMIT EXECUTE RETURN 1",
			"MATCH (n) RETURN n" })
	void isNotSchema(String statement) {
		assertThat(MemgraphStatements.isSchema(statement)).isFalse();
	}

	@ParameterizedTest
	@ValueSource(strings = { "UNWIND range(1, 3) AS i CALL (i) { CREATE (:T {p: i}) } IN TRANSACTIONS OF 2 ROWS",
			"MATCH (n) CALL { WITH n DELETE n } IN TRANSACTIONS",
			"USING PERIODIC COMMIT 500 LOAD CSV FROM 'file:///x.csv' AS l CREATE (:L)" })
	void isBatched(String statement) {
		assertThat(MemgraphStatements.isBatched(statement)).isTrue();
	}

	@ParameterizedTest
	@ValueSource(strings = { "MATCH (n) CALL { WITH n RETURN n.p AS p } RETURN p", "CREATE INDEX FOR (n:L) ON (n.p)",
			"CREATE (:L {p: 1})" })
	void isNotBatched(String statement) {
		assertThat(MemgraphStatements.isBatched(statement)).isFalse();
	}

	@Test
	void callbackTexts() {
		MemgraphStatements.Subject callback = MemgraphStatements.Subject.callback("afterMigrate.cypher");
		assertThat(MemgraphStatements.causeLine(callback, 2, new ClientException(MEMGRAPH_CODE, "boom")))
			.isEqualTo("Callback afterMigrate.cypher, statement 2: boom");
		assertThat(MemgraphStatements.mixesSchemaAndData(callback, 2))
			.startsWith("Callback afterMigrate.cypher mixes schema statements and data writes (statement 2).");
		assertThat(MemgraphStatements.alreadyExists(callback, 1, INDEX_EXISTS)).isEqualTo(
				"Callback afterMigrate.cypher, statement 1: Index on label A on properties p already exists and the statement has no IF NOT EXISTS. A callback runs every time its phase runs: add IF NOT EXISTS to statement 1.");
		assertThat(MemgraphStatements.memgraphOnly(callback, 2)).isEqualTo(
				"Callback afterMigrate.cypher, statement 2: Memgraph runs this statement only on its own, not in a callback with schema statements. Move it to a callback of its own.");
		assertThat(MemgraphStatements.revertReport(callback, "Callback afterMigrate.cypher, statement 2: boom", 2,
				revert(List.of("index :A(p)"), List.of(), List.of(), List.of())))
			.isEqualTo("""
					Callback afterMigrate.cypher, statement 2: boom
					Statement 1 ran before statement 2 failed.
					Revert: dropped index :A(p).""");
	}

	@ParameterizedTest
	@CsvSource(delimiter = '|', nullValues = "null",
			textBlock = """
					CREATE INDEX FOR (n:A) ON (n.p)                   | IndexAlreadyExists         | Index on label A on properties p already exists.        | FAIL
					CREATE CONSTRAINT FOR (n:A) REQUIRE n.u IS UNIQUE | ConstraintAlreadyExists    | Constraint UNIQUE on label A on properties u already exists. | FAIL
					CREATE INDEX IF NOT EXISTS FOR (n:A) ON (n.p)     | IndexAlreadyExists         | Index on label A on properties p already exists.        | NO_OP
					CREATE CONSTRAINT IF NOT EXISTS FOR (n:A) REQUIRE n.e IS NOT NULL | ConstraintAlreadyExists | Constraint EXISTS on label A on properties e already exists. | NO_OP
					CREATE INDEX ON :A(p)                             | IndexAlreadyExists         | Index on label A on properties p already exists.        | WARN
					CREATE CONSTRAINT ON (n:A) ASSERT n.u IS UNIQUE   | ConstraintAlreadyExists    | Constraint UNIQUE on label A on properties u already exists. | WARN
					CREATE INDEX FOR (n:A) ON (n.p)                   | CreateIndex                | Created index on label A on properties p.               | NONE
					CREATE INDEX IF NOT EXISTS FOR (n:A) ON (n.p)     | CreateIndex                | Created index on label A on properties p.               | NONE
					CREATE INDEX ON :A(p)                             | CreateIndex                | Created index on label A on properties p.               | NONE
					CREATE INDEX a FOR (n:A) ON (n.p)                 | IndexConstraintNameIgnored | Index name 'a' is ignored. Memgraph does not support named indices. | NONE
					CREATE VECTOR INDEX vi ON :V(e) WITH CONFIG {'dimension': 2, 'capacity': 10} | CreateIndex | Error while creating vector index vi, for more information check the logs. | ERROR
					CREATE INDEX FOR (n:A) ON (n.p)                   | null                       | null                                                    | NONE
					""")
	void duplicateTable(String statement, String code, String title, Duplicate expected) {
		assertThat(MemgraphStatements.checkNotification(statement, code, title)).isEqualTo(expected);
	}

	@ParameterizedTest
	@ValueSource(strings = { "Accessor type READ and query type WRITE are misaligned!",
			"Accessor type READ and query type READ-WRITE are misaligned!" })
	void readModeRefusal(String message) {
		assertThat(MemgraphStatements.isReadModeRefusal(new ClientException(MEMGRAPH_CODE, message))).isTrue();
	}

	@Test
	void otherErrorsAreNoReadModeRefusal() {
		assertThat(MemgraphStatements.isReadModeRefusal(
				new ClientException(MEMGRAPH_CODE, "Accessor type WRITE and query type READ are misaligned!")))
			.isFalse();
		assertThat(MemgraphStatements
			.isReadModeRefusal(new ClientException(MEMGRAPH_CODE, "Accessor type READ and query type WRITE")))
			.isFalse();
		assertThat(MemgraphStatements.isReadModeRefusal(new ClientException("Neo.ClientError.Statement.AccessMode",
				"Accessor type READ and query type WRITE are misaligned!")))
			.isFalse();
	}

	@ParameterizedTest
	@CsvSource(delimiter = '|', textBlock = """
			Index manipulation is not allowed in multicommand transactions. A multicommand transaction ...      | true
			Constraint manipulation is not allowed in multicommand transactions. A multicommand transaction ... | true
			Managing triggers is not allowed in multicommand transactions. A multicommand transaction ...       | false
			Creating or modifying enums is not allowed in multicommand transactions.                           | false
			Index manipulation failed.                                                                          | false
			""")
	void schemaRejection(String message, boolean schema) {
		assertThat(MemgraphStatements.isSchemaRejection(new ClientException(MEMGRAPH_CODE, message))).isEqualTo(schema);
	}

	@Test
	void alreadyExistsText() {
		assertThat(MemgraphStatements.alreadyExists(MIGRATION_001, 2, INDEX_EXISTS)).isEqualTo(
				"Migration 001, statement 2: Index on label A on properties p already exists and the statement has no IF NOT EXISTS. It may be left over from an earlier run of 001 (tool killed, history write failed, or its history entry deleted); drop every index and constraint of migration 001 that already exists, then run migrate again.");
	}

	@Test
	void alreadyExistsWarningText() {
		assertThat(MemgraphStatements.alreadyExistsWarning(MIGRATION_001, 2, INDEX_EXISTS)).isEqualTo(
				"Migration 001, statement 2: Index on label A on properties p already exists; Memgraph treats the CREATE as a no-op.");
	}

	@Test
	void createFailedText() {
		assertThat(MemgraphStatements.createFailed(MIGRATION_001, 3,
				"Error while creating vector index vi, for more information check the logs."))
			.isEqualTo(
					"Migration 001, statement 3: Error while creating vector index vi, for more information check the logs.");
	}

	@Test
	void mixesSchemaAndDataText() {
		assertThat(MemgraphStatements.mixesSchemaAndData(MIGRATION_001, 2)).isEqualTo(
				"Migration 001 mixes schema statements and data writes (statement 2). Memgraph cannot revert data writes; split the script, or run it with --transaction-mode PER_STATEMENT (no revert).");
	}

	@Test
	void memgraphOnlyText() {
		assertThat(MemgraphStatements.memgraphOnly(MIGRATION_001, 2)).isEqualTo(
				"Migration 001, statement 2: Memgraph runs this statement only on its own, not in a migration with schema statements. Move it to a migration of its own.");
	}

	@Test
	void leftoversText() {
		assertThat(MemgraphStatements.leftovers(List.of("label+future index :O", "future constraint :A(t)"))).isEqualTo(
				"Not reverted (the tool cannot drop this kind): label+future index :O, future constraint :A(t).");
	}

	@ParameterizedTest
	@CsvSource(delimiter = '|',
			textBlock = """
					CREATE CONSTRAINT k FOR (n:K) REQUIRE (n.a, n.b) IS NODE KEY      | Memgraph has no node key constraint
					CREATE CONSTRAINT ON (n:K) ASSERT n.a IS NODE KEY                | Memgraph has no node key constraint
					CREATE CONSTRAINT k FOR (n:K) REQUIRE n.a IS KEY                 | Memgraph has no key constraint
					CREATE CONSTRAINT k FOR ()-[r:R]-() REQUIRE r.a IS RELATIONSHIP KEY | Memgraph has no key constraint
					CREATE CONSTRAINT k FOR (n:K) REQUIRE (n.a) IS NOT NULL;         | Memgraph takes an existence constraint
					create constraint k for (n:K) require ( n.a ) is not null        | Memgraph takes an existence constraint
					CREATE INDEX i FOR (n:L) ON (n.p) OPTIONS {indexProvider: 'x'}   | Memgraph takes no OPTIONS clause
					CALL db.awaitIndexes()                                           | Memgraph builds an index before CREATE INDEX returns
					CALL db.awaitIndexes(300)                                         | Memgraph builds an index before CREATE INDEX returns
					""")
	void hintsForNeo4jOnlyForms(String statement, String hint) {
		assertThat(MemgraphStatements.neo4jOnlyHint(statement)).hasValueSatisfying(h -> assertThat(h).startsWith(hint));
	}

	@ParameterizedTest
	@ValueSource(strings = { "CREATE CONSTRAINT k FOR (n:K) REQUIRE n.a IS NOT NULL",
			"CREATE CONSTRAINT k FOR (n:K) REQUIRE (n.a) IS UNIQUE", "MATCH (n) WHERE n.key IS NOT NULL RETURN n",
			"MATCH (n {options: 1}) RETURN n" })
	void noHintForFormsMemgraphTakes(String statement) {
		assertThat(MemgraphStatements.neo4jOnlyHint(statement)).isEmpty();
	}

	@Test
	void causeLineKeepsForkMessages() {
		assertThat(MemgraphStatements.causeLine(MIGRATION_001, 2,
				new MigrationsException(MemgraphStatements.mixesSchemaAndData(MIGRATION_001, 2))))
			.isEqualTo(MemgraphStatements.mixesSchemaAndData(MIGRATION_001, 2));
	}

	@Test
	void causeLineNamesStatementOfDatabaseErrors() {
		assertThat(MemgraphStatements.causeLine(MIGRATION_001, 2, new ClientException(MEMGRAPH_CODE, "boom")))
			.isEqualTo("Migration 001, statement 2: boom");
	}

	@Test
	void revertReportFullRevert() {
		assertThat(MemgraphStatements.revertReport(MIGRATION_001, "Migration 001, statement 2: boom", 2,
				revert(List.of("index :A(p)"), List.of(), List.of(), List.of())))
			.isEqualTo("""
					Migration 001, statement 2: boom
					Statement 1 ran before statement 2 failed.
					Revert: dropped index :A(p).
					No history entry was written for 001.""");
	}

	@Test
	void revertReportAllSections() {
		assertThat(MemgraphStatements.revertReport(MIGRATION_001, "Migration 001, statement 3: boom", 3,
				revert(List.of("unique constraint :K(a)", "index :R(p)"),
						List.of(new MemgraphStatements.FailedStatement("DROP CONSTRAINT ON (n:K) ASSERT EXISTS (n.b)",
								"Cannot get read-only access to the storage. Try stopping other parallel queries.")),
						List.of("label+future index :O"), List.of("index :Other(z)"))))
			.isEqualTo(
					"""
							Migration 001, statement 3: boom
							Statements 1 and 2 ran before statement 3 failed.
							Revert: dropped unique constraint :K(a), index :R(p).
							Revert incomplete. Run these by hand before the next migrate:
							  DROP CONSTRAINT ON (n:K) ASSERT EXISTS (n.b);  (DROP failed: Cannot get read-only access to the storage. Try stopping other parallel queries.)
							Not reverted (the tool cannot drop this kind): label+future index :O.
							Dropped by another session during the migration, not restored: index :Other(z).
							No history entry was written for 001.""");
	}

	@Test
	void revertReportNothingDropped() {
		assertThat(MemgraphStatements.revertReport(MIGRATION_001, "Migration 001, statement 2: boom", 2,
				revert(List.of(), List.of(), List.of(), List.of("index :Other(z)"))))
			.isEqualTo("""
					Migration 001, statement 2: boom
					Statement 1 ran before statement 2 failed.
					Revert: nothing to drop.
					Dropped by another session during the migration, not restored: index :Other(z).
					No history entry was written for 001.""");
	}

	@Test
	void revertReportFailedDropIsNotNothingToDrop() {
		assertThat(MemgraphStatements.revertReport(MIGRATION_001, "Migration 001, statement 2: boom", 2,
				revert(List.of(), List.of(new MemgraphStatements.FailedStatement("DROP INDEX ON :D(p)", "nope")),
						List.of(), List.of())))
			.isEqualTo("""
					Migration 001, statement 2: boom
					Statement 1 ran before statement 2 failed.
					Revert incomplete. Run these by hand before the next migrate:
					  DROP INDEX ON :D(p);  (DROP failed: nope)
					No history entry was written for 001.""");
	}

	private static MemgraphStatements.Revert revert(List<String> dropped,
			List<MemgraphStatements.FailedStatement> failed, List<String> leftovers, List<String> foreignDrops) {
		return new MemgraphStatements.Revert(dropped, List.of(), failed, leftovers, List.of(), List.of(), foreignDrops,
				List.of());
	}

	@Test
	void revertReportRecreatedAndFailedCreate() {
		assertThat(MemgraphStatements.revertReport(MIGRATION_001, "Migration 001, statement 3: boom", 3,
				new MemgraphStatements.Revert(List.of(), List.of("index :D(p)"),
						List.of(new MemgraphStatements.FailedStatement(
								"CREATE CONSTRAINT ON (n:K) ASSERT n.a IS UNIQUE", "violated")),
						List.of(), List.of(), List.of("vector index vec :E(emb)"), List.of(), List.of())))
			.isEqualTo("""
					Migration 001, statement 3: boom
					Statements 1 and 2 ran before statement 3 failed.
					Revert: recreated what the migration dropped: index :D(p).
					Revert incomplete. Run these by hand before the next migrate:
					  CREATE CONSTRAINT ON (n:K) ASSERT n.a IS UNIQUE;  (CREATE failed: violated)
					Dropped by the migration, not restored: vector index vec :E(emb).
					No history entry was written for 001.""");
	}

}
