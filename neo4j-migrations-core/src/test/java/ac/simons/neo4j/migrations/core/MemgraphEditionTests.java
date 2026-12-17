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

import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.neo4j.driver.Record;
import org.neo4j.driver.Result;
import org.neo4j.driver.Session;
import org.neo4j.driver.Value;
import org.neo4j.driver.Values;
import org.neo4j.driver.exceptions.ClientException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

/**
 * Memgraph's {@code dbms.components()} always answers community; the edition comes from
 * {@code SHOW LICENSE INFO}.
 */
class MemgraphEditionTests {

	@Test
	void validLicenseIsEnterprise() {
		assertThat(HBD.memgraphEdition(session(true))).isEqualTo("enterprise");
	}

	@Test
	void invalidLicenseIsCommunity() {
		assertThat(HBD.memgraphEdition(session(false))).isEqualTo("community");
	}

	@Test
	void buildWithoutLicenseSupportIsCommunity() {
		Session session = mock(Session.class);
		given(session.run("SHOW LICENSE INFO"))
			.willThrow(new ClientException("Memgraph.ClientError.MemgraphError.MemgraphError", "unsupported"));
		assertThat(HBD.memgraphEdition(session)).isEqualTo("community");
	}

	// The license_key row fails the test if its value is read.
	private static Session session(boolean valid) {
		Record key = row("license_key", null);
		Record isValid = row("is_valid", Values.value(valid));
		Result result = mock(Result.class);
		given(result.stream()).willAnswer(i -> Stream.of(key, isValid));
		Session session = mock(Session.class);
		given(session.run("SHOW LICENSE INFO")).willReturn(result);
		return session;
	}

	private static Record row(String name, Value value) {
		Record record = mock(Record.class);
		given(record.get(0)).willReturn(Values.value(name));
		if (value != null) {
			given(record.get(1)).willReturn(value);
		}
		else {
			given(record.get(1)).willThrow(new AssertionError("read the value of " + name));
		}
		return record;
	}

}
