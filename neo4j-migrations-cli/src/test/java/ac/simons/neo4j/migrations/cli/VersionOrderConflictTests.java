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
package ac.simons.neo4j.migrations.cli;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.logging.Handler;
import java.util.logging.LogRecord;

import ac.simons.neo4j.migrations.core.Migrations;
import ac.simons.neo4j.migrations.core.MigrationsException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import picocli.CommandLine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

class VersionOrderConflictTests {

	private static final String CONFLICT = "Migrations 2 and 10 run in a different order";

	private static ConnectedCommand command(String args) {
		CommandLine commandLine = new CommandLine(new MigrationsCli());
		commandLine.setCaseInsensitiveEnumValuesAllowed(true);
		return (ConnectedCommand) commandLine.parseArgs(args.split(" ")).subcommand().commandSpec().userObject();
	}

	private static Migrations withConflict() {
		Migrations migrations = mock(Migrations.class);
		given(migrations.getVersionOrderConflict()).willReturn(Optional.of(CONFLICT));
		return migrations;
	}

	// A command that would act on the history in the wrong order refuses before it reads
	// the history.
	@ParameterizedTest
	@ValueSource(strings = { "migrate", "validate", "repair" })
	void refusesAnUnresolvedOrder(String name) {
		Migrations migrations = withConflict();
		ConnectedCommand command = command(name);

		assertThatExceptionOfType(MigrationsException.class).isThrownBy(() -> command.withMigrations(migrations))
			.withMessage(CONFLICT);
		verify(migrations).getVersionOrderConflict();
		verifyNoMoreInteractions(migrations);
	}

	@ParameterizedTest
	@ValueSource(strings = { "validate", "repair" })
	void runsWithAnExplicitOrder(String name) {
		Migrations migrations = withConflict();
		given(migrations.validate()).willReturn(mock(ac.simons.neo4j.migrations.core.ValidationResult.class));
		given(migrations.repair()).willReturn(mock(ac.simons.neo4j.migrations.core.RepairmentResult.class));

		command("--version-sort-order SEMANTIC " + name).withMigrations(migrations);

		if ("validate".equals(name)) {
			verify(migrations).validate();
		}
		else {
			verify(migrations).repair();
		}
	}

	// info only reads: it warns and still prints the chain.
	@Test
	void infoWarns() {
		Migrations migrations = withConflict();
		// MigrationChain is sealed: info stops the command once the warning is out.
		given(migrations.info(any())).willThrow(new IllegalStateException("chain"));
		List<LogRecord> records = new ArrayList<>();
		Handler handler = new Handler() {
			@Override
			public void publish(LogRecord logRecord) {
				records.add(logRecord);
			}

			@Override
			public void flush() {
			}

			@Override
			public void close() {
			}
		};
		MigrationsCli.LOGGER.addHandler(handler);
		try {
			ConnectedCommand info = command("info");
			assertThatExceptionOfType(IllegalStateException.class).isThrownBy(() -> info.withMigrations(migrations));
		}
		finally {
			MigrationsCli.LOGGER.removeHandler(handler);
		}

		verify(migrations).info(any());
		assertThat(records).extracting(LogRecord::getMessage).contains(CONFLICT);
	}

}
