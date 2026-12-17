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

import java.lang.reflect.Method;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import ac.simons.neo4j.migrations.core.DefaultMigrationContext.ExtendedResultSummary;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.neo4j.driver.AccessMode;
import org.neo4j.driver.Driver;
import org.neo4j.driver.Record;
import org.neo4j.driver.Session;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.TransactionCallback;
import org.neo4j.driver.TransactionConfig;
import org.neo4j.driver.Values;
import org.neo4j.driver.exceptions.ClientException;
import org.neo4j.driver.summary.ResultSummary;
import org.neo4j.driver.summary.ServerInfo;
import org.powermock.reflect.Whitebox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * @author Michael J. Simons
 */
class DefaultMigrationContextTests {

	@Test
	void shouldCatchNonExistingShowProcedures() {

		MigrationsConfig config = MigrationsConfig.defaultConfig();

		ResultSummary resultSummary = mock(ResultSummary.class);
		ServerInfo serverInfo = mock(ServerInfo.class);
		given(serverInfo.address()).willReturn("whatever");
		given(resultSummary.server()).willReturn(serverInfo);

		ExtendedResultSummary extendedResultSummary = new ExtendedResultSummary(false, "Neo4j/dev", "Enterprise",
				resultSummary);

		Session session = mock(Session.class);
		given(session.run("SHOW VERSION"))
			.willThrow(new ClientException("Neo.ClientError.Statement.SyntaxError", "Invalid input 'VERSION'"));
		given(session.run("EXPLAIN CALL dbms.procedures() YIELD name RETURN count(*)"))
			.willThrow(new ClientException(Neo4jCodes.PROCEDURE_NOT_FOUND, "n/a"));
		var record = mock(Record.class);
		given(record.get("value")).willReturn(Values.value("foobar"));
		given(session.executeRead(any())).willReturn(extendedResultSummary, List.of(record));

		Driver driver = mock(Driver.class);
		given(driver.session()).willReturn(session);
		given(driver.session(any(SessionConfig.class))).willReturn(session);

		DefaultMigrationContext ctx = new DefaultMigrationContext(config, driver);
		assertThatNoException().isThrownBy(ctx::getConnectionDetails);
		assertThat(ctx.getConnectionDetails().getDefaultDatabaseName()).isEqualTo("foobar");

		verify(session).run("EXPLAIN CALL dbms.procedures() YIELD name RETURN count(*)");
	}

	@Test
	void shouldRequireSupportedDriverForImpersonationAndFailOtherwise() {

		MigrationsConfig migrationConfig = MigrationsConfig.builder().withImpersonatedUser("foo").build();

		String fieldName = "WITH_IMPERSONATED_USER";
		Method originalValue = Whitebox.getInternalState(DefaultMigrationContext.class, fieldName);
		try {
			Whitebox.setInternalState(DefaultMigrationContext.class, fieldName, (Method) null);
			assertThatIllegalArgumentException().isThrownBy(() -> new DefaultMigrationContext(migrationConfig, null))
				.withMessage("User impersonation requires a driver that supports `withImpersonatedUser`.");
		}
		finally {
			Whitebox.setInternalState(DefaultMigrationContext.class, fieldName, originalValue);
		}
	}

	@Test
	void shouldCatchReflectiveCallIssues() {

		SessionConfig.Builder sessionConfigBuilder = mock(SessionConfig.Builder.class, Answers.RETURNS_SELF);
		given(sessionConfigBuilder.withImpersonatedUser(anyString())).willThrow(new RuntimeException("Boom"));

		MigrationsConfig migrationConfig = MigrationsConfig.builder().withImpersonatedUser("foo").build();

		try (MockedStatic<SessionConfig> utilities = Mockito.mockStatic(SessionConfig.class)) {
			MigrationContext ctx = new DefaultMigrationContext(migrationConfig, null);
			utilities.when(SessionConfig::builder).thenReturn(sessionConfigBuilder);
			assertThatExceptionOfType(MigrationsException.class).isThrownBy(ctx::getSessionConfig)
				.withMessage("Could not impersonate a user on the driver level");
		}
	}

	@Test
	void shouldApplyCustomizer() {

		MigrationContext ctx = new DefaultMigrationContext(MigrationsConfig.defaultConfig(), null);

		SessionConfig config = ctx.getSessionConfig(builder -> builder.withDatabase("aDatabase"));
		assertThat(config.database()).hasValue("aDatabase");
	}

	@Test
	void copyIntoBuilderShouldWork() {

		SessionConfig sessionConfig = SessionConfig.builder()
			.withBookmarks(Collections.emptyList())
			.withDatabase("f")
			.withDefaultAccessMode(AccessMode.READ)
			.withFetchSize(42711)
			.withImpersonatedUser("Helge")
			.build();

		SessionConfig newConfig = DefaultMigrationContext.copyIntoBuilder(sessionConfig).build();
		assertThat(newConfig).isEqualTo(sessionConfig);
	}

	// SHOW VERSION decides, whatever the Bolt agent says.
	@Test
	void readTransactionsRunAsWriteTransactionsOnceMemgraphIsDetected() {

		Session session = mock(Session.class, Answers.RETURNS_DEEP_STUBS);
		given(session.run(anyString()).consume().server().agent()).willReturn("Neo4j/5.11.0");
		given(session.run("SHOW VERSION").single().get(0).asString()).willReturn("3.17.0");
		Driver driver = mock(Driver.class);
		given(driver.session(any(SessionConfig.class))).willReturn(session);
		TransactionCallback<Integer> callback = tx -> 1;

		MigrationContext ctx = new DefaultMigrationContext(MigrationsConfig.defaultConfig(), driver);
		try (Session before = ctx.getSchemaSession()) {
			before.executeRead(callback);
		}
		verify(session).executeRead(callback);
		verify(session, never()).executeWrite(callback);

		assertThat(ctx.getConnectionDetails().getServerVersion()).isEqualTo("Memgraph/3.17.0");
		try (Session after = ctx.getSchemaSession()) {
			after.executeRead(callback);
		}
		verify(session).executeWrite(callback);
		verify(session).executeRead(callback);
	}

	@Test
	@SuppressWarnings("unchecked")
	void memgraphDetectionReadsTheTargetDatabaseOnMain() {

		Session session = mock(Session.class, Answers.RETURNS_DEEP_STUBS);
		given(session.run("SHOW VERSION").single().get(0).asString()).willReturn("3.17.0");
		given(session.executeWrite(any(TransactionCallback.class))).willReturn("memgraph");
		Driver driver = mock(Driver.class);
		given(driver.session(any(SessionConfig.class))).willReturn(session);

		MigrationContext ctx = new DefaultMigrationContext(
				MigrationsConfig.builder().withSchemaDatabase("schema").build(), driver);
		assertThat(ctx.getConnectionDetails().getOptionalDatabaseName()).hasValue("memgraph");
		verify(session, never()).executeRead(any(TransactionCallback.class));
	}

	// A Memgraph that refuses SHOW VERSION is no Neo4j: its error stands.
	@Test
	void memgraphErrorOnShowVersionIsThrown() {

		Session session = mock(Session.class);
		ClientException denied = new ClientException("Memgraph.ClientError.MemgraphError.MemgraphError", "denied");
		given(session.run("SHOW VERSION")).willThrow(denied);
		Driver driver = mock(Driver.class);
		given(driver.session(any(SessionConfig.class))).willReturn(session);

		MigrationContext ctx = new DefaultMigrationContext(MigrationsConfig.defaultConfig(), driver);
		assertThatExceptionOfType(ClientException.class).isThrownBy(ctx::getConnectionDetails).isSameAs(denied);
		verify(session, never()).run("EXPLAIN CALL dbms.procedures() YIELD name RETURN count(*)");
	}

	@Test
	void readsOnWriterMapsTheConfiguredOverloadAndKeepsExceptions() {

		Session session = mock(Session.class);
		TransactionCallback<Integer> callback = tx -> 1;
		TransactionConfig config = TransactionConfig.builder().withMetadata(Map.of("k", "v")).build();
		ClientException failure = new ClientException("Memgraph.ClientError.MemgraphError.MemgraphError", "boom");
		given(session.executeWrite(callback, config)).willThrow(failure);

		Session wrapped = DefaultMigrationContext.DriverProxy.readsOnWriter(session);
		assertThatExceptionOfType(ClientException.class).isThrownBy(() -> wrapped.executeRead(callback, config))
			.isSameAs(failure);
		verify(session).executeWrite(callback, config);
		verify(session, never()).executeRead(callback, config);
		assertThat(((DefaultMigrationContext.ReadsOnWriterSession) wrapped).original()).isSameAs(session);
	}

}
