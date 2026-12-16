# neo4j-migrations for Memgraph

This fork of [neo4j-migrations](https://github.com/michael-simons/neo4j-migrations) also migrates Memgraph.
Releases are named `<upstream release>-memgraph.<n>`: `4.4.0-memgraph.1` is upstream 4.4.0 plus the Memgraph support.

## Install the Linux binary

The release has a native, statically linked binary for Linux x86_64. It needs no Java and no system libraries;
it runs on Debian Bookworm and Trixie and other x86_64 Linux distributions.

```bash
V=4.4.0-memgraph.1
gh release download "$V" -R memgraph/neo4j-migrations -p "neo4j-migrations-$V-linux-x86_64.zip" -p checksums_sha256.txt
sha256sum -c --ignore-missing checksums_sha256.txt
gh attestation verify "neo4j-migrations-$V-linux-x86_64.zip" -R memgraph/neo4j-migrations
unzip "neo4j-migrations-$V-linux-x86_64.zip"
"neo4j-migrations-$V-linux-x86_64/bin/neo4j-migrations" -V
```

If your extractor drops the executable bit, run `chmod +x bin/neo4j-migrations`.
The release also has the JVM zip `neo4j-migrations-$V.zip` (Java 17 or later) for other platforms.

## Connect

- Standalone: `-a bolt://host:7687`.
- High availability: `-a neo4j://<coordinator>:7687`. The tool runs its own reads and writes on the main instance.
  The non-schema statements of a schema script run in a read transaction and can go to a replica. With no replica up,
  such a script fails and is reverted: enable reads on main on the coordinators.
  After a failover, run the tool again.
- Give `-p` even when Memgraph has no authentication; any value works.
- Leave out `-d` and `--cypher-version`.
- Start Memgraph with `--storage-properties-on-edges=true`: the migration history stores properties on edges.

## TLS with a private CA

The native binary carries the CA certificates of the JDK it was built with. It does not read `/etc/ssl/certs`.
For a server certificate from a private CA, pass a truststore that contains the CA:

```bash
keytool -importcert -noprompt -alias my-ca -file ca.crt -keystore trust.p12 -storetype PKCS12 -storepass changeit
bin/neo4j-migrations -Djavax.net.ssl.trustStore=trust.p12 -Djavax.net.ssl.trustStorePassword=changeit \
  -a bolt+s://host:7687 -u user -p '...' migrate
```

The JVM zip reads the same options from `JAVA_OPTS`.

## Name resolution

The native binary uses the musl resolver: it reads `/etc/hosts` and `/etc/resolv.conf` and ignores
`/etc/nsswitch.conf`. Use a host name that DNS or `/etc/hosts` resolves.

## Migration scripts on Memgraph

- Put data writes and schema statements (indexes, constraints) in separate files.
- A failed migration is reverted: its data writes roll back, and its schema statements are undone.
- Version preconditions (`// assume that version is ...`) stop the run on Memgraph: they compare Neo4j versions.
  Use edition or query preconditions.
- Give `--version-sort-order` explicitly when the order of your versions depends on it (for example 1.9 and 1.10):
  upstream 2.x sorted lexicographically by default, this release sorts semantically. `migrate`, `validate` and
  `repair` refuse such a set of versions without the option. Do not run `init` again on a migrated database.
- A unique constraint creates no index on Memgraph. Add `CREATE INDEX` on the same label and property when
  lookups or `MERGE` use it.
- Memgraph does not parse these Neo4j 5 forms; the migration fails with a line on what to write instead:

  | Neo4j form | Write instead |
  |---|---|
  | `REQUIRE (n.p) IS NOT NULL` | `REQUIRE n.p IS NOT NULL` |
  | `IS NODE KEY`, `IS KEY`, `IS RELATIONSHIP KEY` | a unique constraint on the properties and `IS NOT NULL` for each property |
  | `OPTIONS { … }` on an index or a constraint | the statement without `OPTIONS` |
  | `CALL db.awaitIndexes()` | nothing: Memgraph builds an index before `CREATE INDEX` returns |
  | `CREATE POINT INDEX … FOR`, `FULLTEXT`, `CREATE INDEX FOR ()-[r:T]-()` | Memgraph's syntax for that index kind |

  To find them: `grep -nEi 'REQUIRE *\([^,)]*\) *IS NOT NULL|IS (NODE |RELATIONSHIP )?KEY|OPTIONS *\{|awaitIndexes|FULLTEXT|POINT INDEX|FOR *\(\) *-' *.cypher`

## Third-party software in the native binary

The native binary contains the GraalVM Community native-image runtime (GPLv2 with the Classpath Exception),
the musl C library (MIT) and zlib (zlib license), in addition to the Java libraries in the JVM zip.
