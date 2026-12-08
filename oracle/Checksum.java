import java.nio.file.Files;
import java.nio.file.Path;

import ac.simons.neo4j.migrations.core.CypherResource;

/**
 * Prints "<file> <checksum>" per argument, computed by the CLI's own core jar (the checksum the tool stores).
 */
public final class Checksum {

	public static void main(String... files) throws Exception {
		for (String file : files) {
			var name = Path.of(file).getFileName().toString();
			var resource = CypherResource.withContent(Files.readString(Path.of(file))).identifiedBy(name);
			System.out.println(file + " " + resource.getChecksum());
		}
	}

	private Checksum() {
	}

}
