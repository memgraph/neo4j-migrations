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

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import picocli.CommandLine;

import static org.assertj.core.api.Assertions.assertThat;

class VersionSortOrderOptionTests {

	// SEMANTIC is the default value: given explicitly, it still counts as explicit.
	@ParameterizedTest
	@CsvSource(delimiter = '|', textBlock = """
			migrate                                          | false
			--version-sort-order SEMANTIC migrate            | true
			--version-sort-order LEXICOGRAPHIC migrate       | true
			--version-sort-order=semantic migrate            | true
			--transaction-mode PER_MIGRATION migrate         | false
			""")
	void explicitOption(String args, boolean explicit) {
		MigrationsCli cli = new MigrationsCli();
		CommandLine commandLine = new CommandLine(cli);
		commandLine.setCaseInsensitiveEnumValuesAllowed(true);
		commandLine.parseArgs(args.split(" "));
		assertThat(cli.isVersionSortOrderExplicit()).isEqualTo(explicit);
	}

}
