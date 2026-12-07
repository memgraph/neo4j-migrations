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

import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class VersionOrderCheckTests {

	private static List<MigrationVersion> versions(String... values) {
		return Arrays.stream(values).map(MigrationVersion::withValue).toList();
	}

	@Test
	void unpaddedVersionsConflict() {
		assertThat(VersionOrderCheck.conflict(versions("1", "2", "10"))).hasValue(
				"Migrations 2 and 10 run in a different order with --version-sort-order SEMANTIC (2 first, the default of this tool) and LEXICOGRAPHIC (10 first, the default of tool 2.x). Give --version-sort-order explicitly, on the command line or in .migrations.properties.");
	}

	@Test
	void inputOrderDoesNotMatter() {
		assertThat(VersionOrderCheck.conflict(versions("10", "1", "2"))).isEqualTo(
				VersionOrderCheck.conflict(versions("1", "2", "10")));
	}

	@Test
	void dottedVersionsConflict() {
		assertThat(VersionOrderCheck.conflict(versions("1.1", "1.10", "1.2")))
			.hasValueSatisfying(m -> assertThat(m).startsWith("Migrations 1.2 and 1.10 run in a different order"));
	}

	@ParameterizedTest
	@ValueSource(strings = { "001,002,010", "1,2,3", "", "7" })
	void sameOrderBothWays(String csv) {
		String[] values = csv.isEmpty() ? new String[0] : csv.split(",");
		assertThat(VersionOrderCheck.conflict(versions(values))).isEmpty();
	}

}
