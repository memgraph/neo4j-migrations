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

import org.junit.jupiter.api.Test;
import org.neo4j.driver.exceptions.ClientException;

import static org.assertj.core.api.Assertions.assertThat;

class CallbackFailureTests {

	@Test
	void memgraphScriptErrorIsShownInTheCallbackError() {
		MemgraphScriptException cause = new MemgraphScriptException("Migration afterMigrate.cypher, statement 2: boom");

		assertThat(Migrations.callbackFailure("afterMigrate callback", cause)).hasCause(cause)
			.hasMessage("Could not invoke afterMigrate callback.\nMigration afterMigrate.cypher, statement 2: boom");
	}

	@Test
	void otherErrorsKeepTheUpstreamText() {
		ClientException cause = new ClientException("Neo.ClientError.Statement.SyntaxError", "boom");

		assertThat(Migrations.callbackFailure("afterMigrate callback", cause)).hasCause(cause)
			.hasMessage("Could not invoke afterMigrate callback.");
		MigrationsException upstream = new MigrationsException("Invalid statement");
		assertThat(Migrations.callbackFailure("afterMigrate callback", upstream))
			.hasMessage("Could not invoke afterMigrate callback.");
	}

}
