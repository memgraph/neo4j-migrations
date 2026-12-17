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
import java.util.Map;
import java.util.function.Function;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.neo4j.driver.Record;
import org.neo4j.driver.Result;
import org.neo4j.driver.Session;
import org.neo4j.driver.summary.ResultSummary;
import org.neo4j.driver.summary.SummaryCounters;

import static ac.simons.neo4j.migrations.core.MemgraphSchemaTests.constraintRow;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class MigrationsLockMemgraphTests {

	private static Session session(List<Map<String, Object>> constraintRows) {
		Session session = mock(Session.class);
		SummaryCounters counters = mock(SummaryCounters.class);
		given(counters.constraintsAdded()).willReturn(1);
		ResultSummary summary = mock(ResultSummary.class);
		given(summary.counters()).willReturn(counters);
		Result created = mock(Result.class);
		given(created.consume()).willReturn(summary);
		given(session.run(anyString())).willReturn(created);
		Result shown = mock(Result.class);
		given(shown.list(ArgumentMatchers.<Function<Record, Object>>any())).willAnswer(invocation -> {
			Function<Record, Object> mapper = invocation.getArgument(0);
			return constraintRows.stream().map(row -> {
				Record rec = mock(Record.class);
				given(rec.asMap()).willReturn(row);
				return mapper.apply(rec);
			}).toList();
		});
		given(session.run("SHOW CONSTRAINT INFO")).willReturn(shown);
		return session;
	}

	private static MigrationsLock lock(Session session) {
		MigrationContext context = mock(MigrationContext.class);
		given(context.getConfig()).willReturn(MigrationsConfig.defaultConfig());
		given(context.getConnectionDetails())
			.willReturn(ConnectionDetails.of("n/a", "Memgraph/3.15.0", "community", "u", null, null, "memgraph"));
		given(context.getSchemaSession()).willReturn(session);
		return new MigrationsLock(context);
	}

	// Memgraph runs CREATE CONSTRAINT IF NOT EXISTS only when no other transaction is
	// open: an existing lock constraint is not created again.
	@Test
	void existingLockConstraintsAreNotCreatedAgain() {
		Session session = session(List.of(constraintRow("unique", "__Neo4jMigrationsLock", List.of("id"), ""),
				constraintRow("unique", "__Neo4jMigrationsLock", List.of("name"), "")));

		lock(session).createUniqueConstraintIfNecessary();

		verify(session, atLeastOnce()).run("SHOW CONSTRAINT INFO");
		verify(session, never()).run(ArgumentMatchers.startsWith("CREATE"));
	}

	@Test
	void missingLockConstraintIsCreated() {
		Session session = session(List.of(constraintRow("unique", "__Neo4jMigrationsLock", List.of("id"), ""),
				constraintRow("unique", "Other", List.of("name"), "")));

		lock(session).createUniqueConstraintIfNecessary();

		verify(session).run(ArgumentMatchers
			.argThat((String s) -> s.startsWith("CREATE CONSTRAINT") && s.contains(".name IS UNIQUE")));
		verify(session, never()).run(ArgumentMatchers
			.argThat((String s) -> s != null && s.startsWith("CREATE CONSTRAINT") && s.contains(".id IS UNIQUE")));
	}

}
