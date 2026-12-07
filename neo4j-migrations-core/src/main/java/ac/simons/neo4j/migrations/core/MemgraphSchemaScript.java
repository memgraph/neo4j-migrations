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
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;

import ac.simons.neo4j.migrations.core.MigrationsConfig.CypherVersion;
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

	int execute(List<String> statements) {

		boolean hasSchema = statements.stream().anyMatch(MemgraphStatements::isSchema);
		// Leading statements Memgraph runs only on their own (trigger, enum, TTL, ...);
		// allowed only when the whole script consists of them.
		List<Integer> memgraphOnly = new ArrayList<>();
		for (int i = 0; i < statements.size(); ++i) {
			String statement = statements.get(i);
			int number = i + 1;
			if (MemgraphStatements.isSchema(statement)) {
				runSchemaStatement(number, statement);
				continue;
			}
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
					throw new MigrationsException(MemgraphStatements.memgraphOnly(this.version, memgraphOnly.get(0)),
							ex);
				}
				if (schemaRejection) {
					hasSchema = true;
					runSchemaStatement(number, statement);
					continue;
				}
				if (memgraphOnlyRejection) {
					throw new MigrationsException(MemgraphStatements.memgraphOnly(this.version, number), ex);
				}
				if (MemgraphStatements.isReadModeRefusal(ex)) {
					throw new MigrationsException(MemgraphStatements.mixesSchemaAndData(this.version, number), ex);
				}
				throw ex;
			}
			if (!memgraphOnly.isEmpty()) {
				throw new MigrationsException(MemgraphStatements.memgraphOnly(this.version, memgraphOnly.get(0)));
			}
		}
		for (int number : memgraphOnly) {
			HBD.retryOnMemgraphStorageAccess(
					() -> DefaultCypherResource.run(this.cypherVersion, this.session, statements.get(number - 1)),
					this.maxWait);
		}
		return statements.size();
	}

	@SuppressWarnings("deprecation")
	private void runSchemaStatement(int number, String statement) {
		ResultSummary summary = HBD.retryOnMemgraphStorageAccess(
				() -> DefaultCypherResource.runForSummary(this.cypherVersion, this.session, statement), this.maxWait);
		for (Notification notification : summary.notifications()) {
			String title = notification.title();
			switch (MemgraphStatements.checkNotification(statement, notification.code(), title)) {
				case FAIL -> throw new MigrationsException(MemgraphStatements.alreadyExists(this.version, number, title));
				case ERROR ->
					throw new MigrationsException(MemgraphStatements.createFailed(this.version, number, title));
				case WARN ->
					LOGGER.log(Level.WARNING, MemgraphStatements.alreadyExistsWarning(this.version, number, title));
				case NO_OP, NONE -> {
				}
			}
		}
	}

}
