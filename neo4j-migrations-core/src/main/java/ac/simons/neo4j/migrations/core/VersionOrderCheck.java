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
import java.util.Optional;

/**
 * Compares the order of migration versions under both version sort orders. Tool 2.x
 * sorted lexicographically, 4.x sorts semantically; unpadded versions swap.
 *
 * @author Memgraph Team
 */
final class VersionOrderCheck {

	private VersionOrderCheck() {
	}

	static Optional<String> conflict(List<MigrationVersion> versions) {
		List<MigrationVersion> semantic = versions.stream()
			.sorted(MigrationVersion.getComparator(MigrationsConfig.VersionSortOrder.SEMANTIC))
			.toList();
		List<MigrationVersion> lexicographic = versions.stream()
			.sorted(MigrationVersion.getComparator(MigrationsConfig.VersionSortOrder.LEXICOGRAPHIC))
			.toList();
		for (int i = 0; i < semantic.size(); ++i) {
			String first = semantic.get(i).getValue();
			String other = lexicographic.get(i).getValue();
			if (!first.equals(other)) {
				return Optional.of(String.format(
						"Migrations %s and %s run in a different order with --version-sort-order SEMANTIC (%s first, the default of this tool) and LEXICOGRAPHIC (%s first, the default of tool 2.x). Give --version-sort-order explicitly, on the command line or in .migrations.properties.",
						first, other, first, other));
			}
		}
		return Optional.empty();
	}

}
